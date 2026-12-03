package io.uqp.console.api;

import io.uqp.console.db.Rows;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Request;
import io.uqp.console.http.Router;
import io.uqp.console.validation.Validation;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.jdbi.v3.core.Jdbi;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import static io.uqp.console.http.Router.Access.PLATFORM_ADMIN;

/**
 * 按人吊销: the gateway rejects a person's tokens that it first verified at or before {@code revoked_before}
 * (UqpAuthService#authenticatePersonToken); tokens the person gets afterwards work as usual.
 */
public final class PersonRevocationHandler
{
    private record RevokeInput(
            @NotBlank(message = "账号不能为空")
            @Size(max = 128, message = "账号最多 128 个字符")
            String account,
            @Size(max = 255, message = "原因最多 255 个字符")
            String reason) {}
    private final Jdbi jdbi;
    private final AuditLog audit;

    public PersonRevocationHandler(Jdbi jdbi, AuditLog audit)
    {
        this.jdbi = jdbi;
        this.audit = audit;
    }

    public void register(Router router)
    {
        router.get("/api/v1/person-revocations", PLATFORM_ADMIN, this::list)
                .post("/api/v1/person-revocations", PLATFORM_ADMIN, this::revoke)
                .delete("/api/v1/person-revocations/{account}", PLATFORM_ADMIN, this::remove);
    }

    private Object list(Request req)
    {
        return jdbi.withHandle(h -> Map.of("revocations",
                h.createQuery("SELECT account, revoked_before FROM uqp_person_revocation ORDER BY revoked_before DESC, account")
                        .mapToMap()
                        .map(r -> json(r.get("account").toString(), Rows.instant(r.get("revoked_before"))))
                        .list()));
    }

    private Object revoke(Request req)
            throws IOException
    {
        RevokeInput in = Validation.bind(req.json(), RevokeInput.class);
        String account = in.account();
        String reason = in.reason();
        return jdbi.inTransaction(h -> {
            if (Governance.exists(h, "uqp_service_account", "account", account)) {
                throw ApiException.invalid("account", account + " 是服务账号；服务账号请到「服务账号」里吊销它的 token");
            }
            boolean existed = Governance.exists(h, "uqp_person_revocation", "account", account);
            h.createUpdate("""
                            INSERT INTO uqp_person_revocation (account, revoked_before) VALUES (:a, CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
                            ON CONFLICT (account) DO UPDATE SET revoked_before = CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC'
                            """)
                    .bind("a", account)
                    .execute();
            Instant revokedBefore = Rows.instant(h.createQuery("SELECT revoked_before FROM uqp_person_revocation WHERE account = :a")
                    .bind("a", account)
                    .mapToMap()
                    .one()
                    .get("revoked_before"));
            Map<String, Object> detail = new LinkedHashMap<>(json(account, revokedBefore));
            detail.put("reason", reason);
            audit.record(h, req.operator(), existed ? "UPDATE" : "CREATE", "person-revocation", account, detail);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "ok");
            out.putAll(json(account, revokedBefore));
            return out;
        });
    }

    private Object remove(Request req)
    {
        String account = req.path("account");
        return jdbi.inTransaction(h -> {
            Map<String, Object> current = h.createQuery("SELECT account, revoked_before FROM uqp_person_revocation WHERE account = :a FOR UPDATE")
                    .bind("a", account)
                    .mapToMap()
                    .findOne()
                    .orElseThrow(() -> ApiException.notFound("没有对 " + account + " 的按人吊销"));
            h.createUpdate("DELETE FROM uqp_person_revocation WHERE account = :a").bind("a", account).execute();
            audit.record(h, req.operator(), "DELETE", "person-revocation", account,
                    AuditLog.change(json(account, Rows.instant(current.get("revoked_before"))), null));
            return Map.of("status", "ok", "account", account);
        });
    }

    private static Map<String, Object> json(String account, Instant revokedBefore)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("account", account);
        m.put("revokedBefore", revokedBefore);
        return m;
    }
}
