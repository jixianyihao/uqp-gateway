package io.uqp.console.api;

import com.fasterxml.jackson.core.type.TypeReference;
import io.uqp.console.SecretCrypto;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import io.uqp.console.http.Request;
import io.uqp.console.http.Response;
import io.uqp.console.http.Router;
import org.jdbi.v3.core.Jdbi;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import static io.uqp.console.http.Router.Access.ADAPTER_TOKEN;
import static io.uqp.console.http.Router.Access.SERVING_TOKEN;

/**
 * Read-only endpoints for platform services, each guarded by its caller's own internal token: the serving gateway's
 * configuration snapshot ({@code serving} token) and the db-adapters' decrypted connection lookup ({@code adapter}
 * token). Both answer with an ETag and 304 to an unchanged {@code If-None-Match}.
 */
public final class InternalHandler
{
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    private record Stored(String engine, int keyVersion, int secretVersion, byte[] ciphertext) {}

    private final Jdbi jdbi;
    private final SecretCrypto crypto;

    public InternalHandler(Jdbi jdbi, SecretCrypto crypto)
    {
        this.jdbi = jdbi;
        this.crypto = crypto;
    }

    public void register(Router router)
    {
        router.get("/internal/v1/serving/snapshot", SERVING_TOKEN, this::snapshot)
                .get("/internal/v1/datasources/{cid}/connection", ADAPTER_TOKEN, this::connection);
    }

    /**
     * The version and ETag are a hash of the content, so an unchanged configuration answers 304 and the serving
     * gateway skips the download and the cache-file write.
     */
    private Object snapshot(Request req)
    {
        Map<String, Object> content = ServingSnapshot.content(jdbi.withHandle(ServingSnapshot::load));
        String hash = sha256Hex(Json.write(content).getBytes(StandardCharsets.UTF_8)).substring(0, 16);
        String etag = "\"" + hash + "\"";
        if (notModified(req.header("If-None-Match"), etag)) {
            return new Response(304, null, null).header("ETag", etag);
        }
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("version", "live-" + hash);
        snapshot.putAll(content);
        return Response.json(200, snapshot).header("ETag", etag);
    }

    /**
     * {@code {...stored credential, cid, usage, engine, version, secretVersion}} with an ETag. The adapter polls with
     * {@code If-None-Match}; an unchanged credential answers 304 without being decrypted. {@code version} (and the
     * older name {@code secretVersion}) goes up by one on every change of the credential.
     */
    private Object connection(Request req)
    {
        String cid = req.path("cid");
        String usageParam = req.query("usage");
        String usage = usageParam == null ? "analytic" : usageParam.toLowerCase(Locale.ROOT);
        if (!"analytic".equals(usage) && !"serving".equals(usage)) {
            throw new ApiException(400, "INVALID_USAGE", "usage 只能是 analytic 或 serving");
        }
        Stored stored = jdbi.withHandle(h -> h.createQuery("""
                        SELECT d.engine, s.key_version, s.secret_version, s.ciphertext
                        FROM uqp_datasource d JOIN uqp_datasource_secret s ON d.cid = s.cid
                        WHERE d.cid = :cid AND d.status = 'ACTIVE' AND s.usage_type = :usage
                        """)
                .bind("cid", cid)
                .bind("usage", usage)
                .map((rs, _) -> new Stored(rs.getString("engine"), rs.getInt("key_version"), rs.getInt("secret_version"), rs.getBytes("ciphertext")))
                .findOne()
                .orElse(null));
        if (stored == null) {
            throw new ApiException(404, "CONNECTION_NOT_FOUND", "数据源 " + cid + " 没有启用，或没有 " + usage + " 用的连接凭据");
        }
        String etag = connectionEtag(stored.engine(), stored.keyVersion(), stored.secretVersion(), stored.ciphertext());
        if (notModified(req.header("If-None-Match"), etag)) {
            return new Response(304, null, null).header("ETag", etag);
        }
        Map<String, Object> out;
        try {
            out = new LinkedHashMap<>(Json.MAPPER.readValue(crypto.decrypt(stored.ciphertext(), stored.keyVersion()), MAP));
        }
        catch (Exception e) {
            throw new IllegalStateException("Stored credential of cid=" + cid + " usage=" + usage + " cannot be read", e);
        }
        out.put("cid", cid);
        out.put("usage", usage);
        out.put("engine", stored.engine());
        out.put("version", stored.secretVersion());
        out.put("secretVersion", stored.secretVersion());
        return Response.json(200, out).header("ETag", etag).header("Cache-Control", "no-store");
    }

    /**
     * Changes whenever the stored credential does: a new secret version, a re-encryption under another master key
     * (new ciphertext) or another engine.
     */
    static String connectionEtag(String engine, int keyVersion, int secretVersion, byte[] ciphertext)
    {
        byte[] head = (engine + "|" + keyVersion + "|" + secretVersion + "|").getBytes(StandardCharsets.UTF_8);
        byte[] all = ByteBuffer.allocate(head.length + ciphertext.length).put(head).put(ciphertext).array();
        return "\"" + sha256Hex(all).substring(0, 24) + "\"";
    }

    /** True when an {@code If-None-Match} value (one or more ETags, possibly weak, or *) names this ETag. */
    static boolean notModified(String ifNoneMatch, String etag)
    {
        if (ifNoneMatch == null || ifNoneMatch.isBlank()) {
            return false;
        }
        for (String part : ifNoneMatch.split(",")) {
            String tag = part.trim();
            if (tag.startsWith("W/")) {
                tag = tag.substring(2);
            }
            if (tag.equals("*") || tag.equals(etag)) {
                return true;
            }
        }
        return false;
    }

    static String sha256Hex(byte[] bytes)
    {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        }
        catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
