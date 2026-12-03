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
import java.util.Map;
import java.util.Set;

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
        ADAPTER("adapter");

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

    private record Loaded(byte[] expected, Instant readAt) {}

    private final Path dir;
    private final Clock clock;
    private final Map<Caller, Loaded> loaded = new EnumMap<>(Caller.class);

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
        return out;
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
