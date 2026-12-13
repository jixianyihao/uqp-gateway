package io.uqp.console.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The static internal tokens, one per calling service (Secret {@code uqp-internal-tokens}, mounted as a directory with
 * the files {@code serving} and {@code adapter}). Files are re-read every few seconds, so a rotated Secret takes effect
 * without a restart. A missing or empty file admits nobody.
 */
public final class InternalTokens
{
    private static final Logger log = LoggerFactory.getLogger(InternalTokens.class);
    private static final Duration REFRESH = Duration.ofSeconds(10);

    /** Who may call the internal endpoints, and the file that holds its token. */
    public enum Caller
    {
        /** The serving gateway: only the configuration snapshot. */
        SERVING("serving"),
        /** The db-adapters: only the decrypted connection lookup. */
        ADAPTER("adapter"),
        /** The workspace service: only read-only tenant identity, revocation, and quota lookup. */
        WORKSPACE("workspace");

        private final String file;

        Caller(String file)
        {
            this.file = file;
        }

        public String file()
        {
            return file;
        }
    }

    private static final String POOL_TOKEN_PREFIX = "adapter-";

    private record Loaded(byte[] expected, Instant readAt) {}

    private record LoadedPools(Map<String, byte[]> poolTokens, Instant readAt) {}

    private final Path dir;
    private final Clock clock;
    private final Map<Caller, Loaded> loaded = new EnumMap<>(Caller.class);
    private LoadedPools loadedPools;

    public InternalTokens(Path dir, Clock clock)
    {
        this.dir = dir;
        this.clock = clock;
    }

    /** The callers whose token is exactly this {@code Authorization} header ({@code Bearer <token>}). */
    public Set<Caller> callersOf(String authorization)
    {
        Set<Caller> out = EnumSet.noneOf(Caller.class);
        if (authorization == null) {
            return out;
        }
        byte[] given = authorization.trim().getBytes(StandardCharsets.UTF_8);
        for (Caller caller : Caller.values()) {
            byte[] expected = expected(caller);
            if (expected != null && MessageDigest.isEqual(given, expected)) {
                out.add(caller);
            }
        }
        if (adapterPoolOf(authorization).isPresent()) {
            out.add(Caller.ADAPTER);
        }
        return out;
    }

    /**
     * When {@code authorization} matches a pool-scoped token file ({@code adapter-<poolName>}), returns that pool name.
     * Shared {@code adapter} token returns empty.
     */
    public Optional<String> adapterPoolOf(String authorization)
    {
        if (authorization == null) {
            return Optional.empty();
        }
        byte[] given = authorization.trim().getBytes(StandardCharsets.UTF_8);
        for (Map.Entry<String, byte[]> entry : poolTokens().entrySet()) {
            if (MessageDigest.isEqual(given, entry.getValue())) {
                return Optional.of(entry.getKey());
            }
        }
        return Optional.empty();
    }

    private synchronized Map<String, byte[]> poolTokens()
    {
        Instant now = clock.instant();
        if (loadedPools == null || !now.isBefore(loadedPools.readAt().plus(REFRESH))) {
            loadedPools = new LoadedPools(readPoolTokens(), now);
        }
        return loadedPools.poolTokens();
    }

    private Map<String, byte[]> readPoolTokens()
    {
        if (!Files.isDirectory(dir)) {
            return Map.of();
        }
        Map<String, byte[]> out = new LinkedHashMap<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.toList()) {
                String name = file.getFileName().toString();
                if (!name.startsWith(POOL_TOKEN_PREFIX) || name.length() <= POOL_TOKEN_PREFIX.length() || !Files.isRegularFile(file)) {
                    continue;
                }
                String pool = name.substring(POOL_TOKEN_PREFIX.length());
                try {
                    String token = Files.readString(file, StandardCharsets.UTF_8).trim();
                    if (!token.isEmpty()) {
                        out.put(pool, ("Bearer " + token).getBytes(StandardCharsets.UTF_8));
                    }
                }
                catch (IOException e) {
                    log.warn("Could not read pool token file {}: {}", file, e.toString());
                }
            }
        }
        catch (IOException e) {
            log.warn("Could not scan internal token directory {}: {}", dir, e.toString());
        }
        return Map.copyOf(out);
    }

    /** True when the caller's token file holds a token (for the startup log; never prints it). */
    public boolean present(Caller caller)
    {
        return expected(caller) != null;
    }

    private synchronized byte[] expected(Caller caller)
    {
        Instant now = clock.instant();
        Loaded current = loaded.get(caller);
        if (current == null || !now.isBefore(current.readAt().plus(REFRESH))) {
            current = new Loaded(read(caller), now);
            loaded.put(caller, current);
        }
        return current.expected();
    }

    private byte[] read(Caller caller)
    {
        Path file = dir.resolve(caller.file());
        try {
            String token = Files.readString(file, StandardCharsets.UTF_8).trim();
            return token.isEmpty() ? null : ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        }
        catch (NoSuchFileException e) {
            return null;
        }
        catch (IOException e) {
            log.warn("Could not read the internal token file {}: {}", file, e.toString());
            return null;
        }
    }
}
