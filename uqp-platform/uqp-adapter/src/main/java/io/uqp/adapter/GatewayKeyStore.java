package io.uqp.adapter;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.auth0.jwt.interfaces.JWTVerifier;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyException;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Public keys of the gateway's forward-JWT signer, read from {@code <dir>/<kid>.pem}. Each reload
 * replaces the whole key set, so a key removed from the mounted secret stops being trusted.
 */
final class GatewayKeyStore
{
    private static final Logger log = LoggerFactory.getLogger(GatewayKeyStore.class);
    private static final long ON_DEMAND_RELOAD_GAP_MS = 5_000L;
    private static final long CLOCK_LEEWAY_SECONDS = 30L;
    private static final int MAX_VERIFIED_TOKEN_CACHE = 4_096;

    private record KeyVerifier(RSAPublicKey publicKey, JWTVerifier verifier) {}

    private record CachedJwt(String kid, RSAPublicKey publicKey, DecodedJWT jwt, Instant expiresAt, Instant notBefore, Instant issuedAt) {}

    private final Path dir;
    private final AtomicLong lastOnDemandReload = new AtomicLong();
    private volatile Map<String, KeyVerifier> keys = Map.of();
    private final ConcurrentHashMap<String, CachedJwt> verifiedCache = new ConcurrentHashMap<>();

    GatewayKeyStore(Path dir)
    {
        this.dir = dir;
    }

    /** Rebuilds the key set from the directory and returns its size; keeps the old set if the directory cannot be read. */
    synchronized int reload()
    {
        List<Path> files;
        try (var stream = Files.list(dir)) {
            files = stream
                    .filter(p -> p.getFileName().toString().endsWith(".pem") && !p.getFileName().toString().startsWith("."))
                    .filter(Files::isRegularFile)
                    .toList();
        }
        catch (Exception e) {
            log.warn("Cannot read gateway key directory {}; keeping {} keys: {}", dir, keys.size(), e.toString());
            return keys.size();
        }
        Map<String, KeyVerifier> fresh = new HashMap<>();
        for (Path p : files) {
            String name = p.getFileName().toString();
            try {
                RSAPublicKey key = readPublicKey(p);
                JWTVerifier verifier = JWT.require(Algorithm.RSA256(key, null))
                        .withIssuer("uqp-gateway")
                        .withAudience("uqp-backend")
                        .withClaimPresence("exp")
                        .acceptLeeway(CLOCK_LEEWAY_SECONDS)
                        .build();
                fresh.put(name.substring(0, name.length() - 4), new KeyVerifier(key, verifier));
            }
            catch (Exception e) {
                log.warn("Skipping unreadable gateway public key {}: {}", p, e.toString());
            }
        }
        if (!fresh.keySet().equals(keys.keySet())) {
            log.info("Gateway forward-JWT keys now {} (were {})", fresh.keySet(), keys.keySet());
        }
        keys = Map.copyOf(fresh);
        verifiedCache.clear();
        return fresh.size();
    }

    /** Verifies a forward JWT (RS256, known kid, iss, aud, exp). Returns null when it is not valid. */
    DecodedJWT verify(String token)
    {
        if (token == null || token.isBlank()) {
            return null;
        }
        CachedJwt cached = verifiedCache.get(token);
        if (cached != null) {
            KeyVerifier current = keys.get(cached.kid());
            if (current != null && current.publicKey() == cached.publicKey()) {
                Instant now = Instant.now();
                long safeLeeway = CLOCK_LEEWAY_SECONDS - 2;
                boolean expOk = cached.expiresAt() != null && cached.expiresAt().plusSeconds(safeLeeway).isAfter(now);
                boolean nbfOk = cached.notBefore() == null || !cached.notBefore().isAfter(now.plusSeconds(safeLeeway));
                boolean iatOk = cached.issuedAt() == null || !cached.issuedAt().isAfter(now.plusSeconds(safeLeeway));
                if (expOk && nbfOk && iatOk) {
                    return cached.jwt();
                }
            }
            verifiedCache.remove(token, cached);
        }
        try {
            DecodedJWT decoded = JWT.decode(token);
            String kid = decoded.getKeyId();
            if (kid == null || kid.isBlank()) {
                return null;
            }
            KeyVerifier kv = keys.get(kid);
            if (kv == null && reloadAllowed()) {
                reload();
                kv = keys.get(kid);
            }
            if (kv == null) {
                return null;
            }
            DecodedJWT verified = kv.verifier().verify(decoded);
            if (verifiedCache.size() >= MAX_VERIFIED_TOKEN_CACHE) {
                verifiedCache.clear();
            }
            verifiedCache.put(token, new CachedJwt(
                    kid,
                    kv.publicKey(),
                    verified,
                    verified.getExpiresAtAsInstant(),
                    verified.getNotBeforeAsInstant(),
                    verified.getIssuedAtAsInstant()));
            return verified;
        }
        catch (Exception e) {
            log.debug("Gateway JWT rejected: {}", e.getMessage());
            return null;
        }
    }

    private boolean reloadAllowed()
    {
        long now = System.currentTimeMillis();
        long last = lastOnDemandReload.get();
        return now - last >= ON_DEMAND_RELOAD_GAP_MS && lastOnDemandReload.compareAndSet(last, now);
    }

    /**
     * The first public key in a PEM file, X.509 ({@code PUBLIC KEY}) or PKCS#1 ({@code RSA PUBLIC KEY}); other sections
     * are skipped. Private keys are not read: the adapter holds only the gateway's public keys.
     */
    static RSAPublicKey readPublicKey(Path pemFile)
            throws IOException, KeyException
    {
        try (Reader reader = Files.newBufferedReader(pemFile, StandardCharsets.UTF_8);
                PEMParser parser = new PEMParser(reader)) {
            for (Object item = parser.readObject(); item != null; item = parser.readObject()) {
                if (item instanceof SubjectPublicKeyInfo info) {
                    if (new JcaPEMKeyConverter().getPublicKey(info) instanceof RSAPublicKey key) {
                        return key;
                    }
                    throw new KeyException("Not an RSA public key; forward JWTs are signed RS256");
                }
            }
        }
        throw new KeyException("No public key in the file");
    }
}
