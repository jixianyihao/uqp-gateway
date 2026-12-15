package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.engineering.EngineeringStore;
import io.uqp.workspace.support.RouteSupport;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.transaction.TransactionIsolationLevel;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static io.uqp.workspace.support.StoreSupport.*;

/**
 * Tenant-isolated unified approval repository for {@code ws_approval}.
 * Enforces SHA-256 payload immutability, separation of duties (SoD), expiration, and atomic claim-on-execute.
 */
public final class ApprovalStore
{
    public static final String KIND_TABLE_DDL = "TABLE_DDL";
    public static final String KIND_DATA_INGESTION = "DATA_INGESTION";
    public static final String KIND_DATA_EXPORT = "DATA_EXPORT";
    public static final String KIND_ETL_RELEASE = "ETL_RELEASE";
    public static final Set<String> VALID_KINDS = Set.of(
            KIND_TABLE_DDL, KIND_DATA_INGESTION, KIND_DATA_EXPORT, KIND_ETL_RELEASE);

    private static final JsonMapper CANONICAL_MAPPER = JsonMapper.builder()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .build();

    private final Jdbi jdbi;

    public ApprovalStore(Jdbi jdbi)
    {
        this.jdbi = jdbi;
    }

    public static String canonicalJson(Object payload)
    {
        try {
            Object normalized = payload instanceof JsonNode n
                    ? CANONICAL_MAPPER.treeToValue(n, Object.class)
                    : payload;
            return CANONICAL_MAPPER.writeValueAsString(normalized == null ? Map.of() : normalized);
        }
        catch (Exception e) {
            throw new IllegalStateException("Failed to canonicalize approval payload", e);
        }
    }

    public static String sha256Hex(String text)
    {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        }
        catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public Map<String, Object> create(
            AuthenticatedUser user,
            String kind,
            String title,
            String reason,
            String riskLevel,
            String requesterPrincipalId,
            String targetSummary,
            String canonicalPayloadJson,
            String payloadSha256,
            Map<String, Object> checkedJob)
    {
        String id = newId("apr");
        Instant now = Instant.now();
        String tenant = user.tenant();
        jdbi.useTransaction(h -> {
            if (KIND_ETL_RELEASE.equals(kind)) {
                EngineeringStore.lockReleaseCandidate(h, user, checkedJob);
            }
            h.createUpdate("""
                            INSERT INTO ws_approval
                              (id, tenant, kind, title, reason, risk_level, status,
                               requester_principal_id, requester_account, target_summary,
                               payload_json, payload_sha256, created_at, updated_at)
                            VALUES
                              (:id, :t, :kind, :title, :reason, :risk, 'PENDING',
                               :reqPid, :reqAcct, :summary,
                               :payload, :sha, :now, :now)
                            """)
                    .bind("id", id)
                    .bind("t", tenant)
                    .bind("kind", kind)
                    .bind("title", title)
                    .bind("reason", reason == null ? "" : reason.trim())
                    .bind("risk", nonBlank(riskLevel, "MEDIUM"))
                    .bind("reqPid", requesterPrincipalId)
                    .bind("reqAcct", user.account())
                    .bind("summary", targetSummary == null ? "" : targetSummary.substring(0, Math.min(targetSummary.length(), 500)))
                    .bind("payload", canonicalPayloadJson)
                    .bind("sha", payloadSha256)
                    .bind("now", ts(now))
                    .execute();
        });
        return getByIdUnchecked(tenant, id);
    }

    // Reflect expiry on read without mutating tickets or waiting for an execution attempt.
    private static final String EFFECTIVE_STATUS =
            "CASE WHEN a.status = 'APPROVED' AND a.expires_at <= statement_timestamp() THEN 'EXPIRED' ELSE a.status END";
    private static final String READ_APPROVAL = """
            SELECT a.*, %s AS effective_status,
                   rp.oauth_sub AS requester_oauth_sub, rp.display_name AS requester_display_name,
                   ap.oauth_sub AS approver_oauth_sub, ap.display_name AS approver_display_name
            FROM ws_approval a
            LEFT JOIN ws_principal rp ON rp.id = a.requester_principal_id AND rp.tenant = a.tenant
            LEFT JOIN ws_principal ap ON ap.id = a.approver_principal_id AND ap.tenant = a.tenant
            WHERE a.tenant = :t
            """.formatted(EFFECTIVE_STATUS);

    public List<Map<String, Object>> list(AuthenticatedUser user, String scope, String kind, String status)
    {
        boolean admin = RouteSupport.isTenantAdmin(user);
        String sc = scope == null ? "mine" : scope.trim().toLowerCase(Locale.ROOT);
        String k = kind == null ? "" : kind.trim().toUpperCase(Locale.ROOT);
        String st = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);

        return jdbi.withHandle(h -> {
            StringBuilder sql = new StringBuilder(READ_APPROVAL);
            if (!admin || "mine".equals(sc)) {
                sql.append(" AND a.requester_account = :acct");
            }
            else if ("pending".equals(sc)) {
                sql.append(" AND a.status IN ('PENDING', 'GIT_PENDING')");
            }
            if (!k.isEmpty() && VALID_KINDS.contains(k)) {
                sql.append(" AND a.kind = :kind");
            }
            if (!st.isEmpty() && !"pending".equals(sc)) {
                sql.append(" AND ").append(EFFECTIVE_STATUS).append(" = :status");
            }
            sql.append(" ORDER BY a.created_at DESC, a.id DESC LIMIT 200");
            var q = h.createQuery(sql.toString()).bind("t", user.tenant());
            if (!admin || "mine".equals(sc)) {
                q.bind("acct", user.account());
            }
            if (!k.isEmpty() && VALID_KINDS.contains(k)) {
                q.bind("kind", k);
            }
            if (!st.isEmpty() && !"pending".equals(sc)) {
                q.bind("status", st);
            }
            return q.mapToMap().map(ApprovalStore::row).list();
        });
    }

    public Map<String, Object> get(AuthenticatedUser user, String id)
    {
        Map<String, Object> m = getByIdUnchecked(user.tenant(), id);
        requireDetailAccess(user, m.get("requesterAccount"));
        return m;
    }

    private static void requireDetailAccess(AuthenticatedUser user, Object requester)
    {
        if (!RouteSupport.isTenantAdmin(user) && !user.account().equals(requester)) {
            throw WorkspaceApiException.forbidden("APPROVAL_FORBIDDEN", "无权查看他人的审批申请单");
        }
    }

    /** Read the approval, job ACL and query ACLs from one consistent snapshot. No release claim or external calls. */
    Map<String, Object> etlReview(AuthenticatedUser user, String id)
    {
        return jdbi.inTransaction(TransactionIsolationLevel.REPEATABLE_READ, h -> {
            var row = h.createQuery("""
                            SELECT id, tenant, kind, status, requester_account, payload_json, payload_sha256, git_job_id, created_at
                            FROM ws_approval WHERE tenant=:tenant AND id=:id
                            """)
                    .bind("tenant", user.tenant()).bind("id", id).mapToMap().findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("审批单不存在或不属于当前租户"));
            requireDetailAccess(user, row.get("requester_account"));
            if (!KIND_ETL_RELEASE.equals(row.get("kind"))) {
                throw WorkspaceApiException.badRequest("NOT_ETL_RELEASE", "仅支持核对 ETL 发布审批单");
            }
            return EtlReview.read(h, user, row);
        });
    }

    public Map<String, Object> decide(
            AuthenticatedUser admin,
            String approverPrincipalId,
            String id,
            boolean approve,
            String comment,
            boolean enforceSoD,
            int ttlHours)
    {
        if (!RouteSupport.isTenantAdmin(admin)) {
            throw WorkspaceApiException.forbidden("APPROVAL_ADMIN_REQUIRED", "仅平台或本租户管理员可审批数据变更申请");
        }
        Instant now = Instant.now();
        Instant expiresAt = approve ? now.plus(Math.max(1, ttlHours), ChronoUnit.HOURS) : null;
        String nextStatus = approve ? "APPROVED" : "REJECTED";
        return jdbi.inTransaction(h -> {
            Map<String, Object> existing = h.createQuery("SELECT * FROM ws_approval WHERE tenant = :t AND id = :id FOR UPDATE")
                    .bind("t", admin.tenant()).bind("id", id)
                    .mapToMap().findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("审批单不存在或不属于当前租户"));
            String curStatus = str(existing.get("status"));
            if (!"PENDING".equals(curStatus)) {
                throw new WorkspaceApiException(409, "APPROVAL_NOT_PENDING", "审批单当前状态为 " + curStatus + "，无法再次审批");
            }
            String requester = str(existing.get("requester_account"));
            if (approve && enforceSoD && admin.account().equals(requester)) {
                throw WorkspaceApiException.forbidden("SELF_APPROVAL_DENIED", "生产职责分离（SoD）禁止自申自批，请由其他管理员审批");
            }
            if (approve && KIND_ETL_RELEASE.equals(existing.get("kind"))) {
                EtlReview.requireApprovable(h, admin.tenant(), existing);
            }
            h.createUpdate("""
                            UPDATE ws_approval SET
                              status = :st,
                              approver_principal_id = :appPid,
                              approver_account = :appAcct,
                              decision_comment = :cmt,
                              expires_at = :exp,
                              decided_at = :now,
                              updated_at = :now
                            WHERE tenant = :t AND id = :id AND status = 'PENDING'
                            """)
                    .bind("st", nextStatus)
                    .bind("appPid", approverPrincipalId)
                    .bind("appAcct", admin.account())
                    .bind("cmt", comment == null ? "" : comment.trim())
                    .bind("exp", expiresAt == null ? null : ts(expiresAt))
                    .bind("now", ts(now))
                    .bind("t", admin.tenant())
                    .bind("id", id)
                    .execute();
            return getByIdInHandle(h, admin.tenant(), id);
        });
    }

    public Map<String, Object> decideFromExternalOa(
            String approvalId,
            String externalOaId,
            String approverAccount,
            boolean approve,
            String comment,
            int ttlHours)
    {
        Instant now = Instant.now();
        Instant expiresAt = approve ? now.plus(Math.max(1, ttlHours), ChronoUnit.HOURS) : null;
        String nextStatus = approve ? "APPROVED" : "REJECTED";
        return jdbi.inTransaction(h -> {
            Map<String, Object> existing = h.createQuery("SELECT * FROM ws_approval WHERE id = :id FOR UPDATE")
                    .bind("id", approvalId).mapToMap().findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("审批单不存在"));
            String tenant = str(existing.get("tenant"));
            String curStatus = str(existing.get("status"));
            if (nextStatus.equals(curStatus) && externalOaId != null && externalOaId.equals(existing.get("external_oa_id"))) {
                return getByIdInHandle(h, tenant, approvalId);
            }
            if (!"PENDING".equals(curStatus)) {
                throw new WorkspaceApiException(409, "APPROVAL_NOT_PENDING", "审批单已处理，当前状态：" + curStatus);
            }
            if (approve && KIND_ETL_RELEASE.equals(existing.get("kind"))) {
                EtlReview.requireApprovable(h, tenant, existing);
            }
            h.createUpdate("""
                            UPDATE ws_approval SET
                              status = :st,
                              approver_account = :appAcct,
                              decision_comment = :cmt,
                              external_oa_id = :oaId,
                              expires_at = :exp,
                              decided_at = :now,
                              updated_at = :now
                            WHERE id = :id AND status = 'PENDING'
                            """)
                    .bind("st", nextStatus)
                    .bind("appAcct", nonBlank(approverAccount, "external-oa"))
                    .bind("cmt", comment == null ? "" : comment.trim())
                    .bind("oaId", externalOaId)
                    .bind("exp", expiresAt == null ? null : ts(expiresAt))
                    .bind("now", ts(now))
                    .bind("id", approvalId)
                    .execute();
            return getByIdInHandle(h, tenant, approvalId);
        });
    }

    public Map<String, Object> withdraw(AuthenticatedUser user, String id)
    {
        Instant now = Instant.now();
        return jdbi.inTransaction(h -> {
            Map<String, Object> existing = h.createQuery("SELECT * FROM ws_approval WHERE tenant = :t AND id = :id FOR UPDATE")
                    .bind("t", user.tenant()).bind("id", id)
                    .mapToMap().findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("审批单不存在或不属于当前租户"));
            if (!user.account().equals(existing.get("requester_account")) && !RouteSupport.isTenantAdmin(user)) {
                throw WorkspaceApiException.forbidden("APPROVAL_FORBIDDEN", "仅申请人或管理员可撤回审批单");
            }
            if (!"PENDING".equals(str(existing.get("status")))) {
                throw new WorkspaceApiException(409, "APPROVAL_NOT_PENDING", "仅待审批状态的申请可撤回");
            }
            h.createUpdate("UPDATE ws_approval SET status = 'WITHDRAWN', updated_at = :now WHERE tenant = :t AND id = :id")
                    .bind("now", ts(now)).bind("t", user.tenant()).bind("id", id).execute();
            return getByIdInHandle(h, user.tenant(), id);
        });
    }

    /**
     * Atomically verifies and claims an {@code APPROVED} ticket ({@code APPROVED -> EXECUTING}).
     * Checks tenant isolation, kind, caller authorization, expiry, and exact SHA-256 payload match.
     */
    public Map<String, Object> claimForExecution(
            AuthenticatedUser user,
            String id,
            String expectedKind,
            String expectedPayloadSha256,
            boolean requesterOnly)
    {
        Map<String, Object> result = jdbi.inTransaction(h -> {
            Map<String, Object> existing = h.createQuery("SELECT * FROM ws_approval WHERE tenant = :t AND id = :id FOR UPDATE")
                    .bind("t", user.tenant()).bind("id", id)
                    .mapToMap().findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("审批单不存在或不属于当前租户"));
            String kind = str(existing.get("kind"));
            if (expectedKind != null && !expectedKind.equals(kind)) {
                throw WorkspaceApiException.badRequest("APPROVAL_KIND_MISMATCH", "审批单类型不匹配，期望 " + expectedKind + " 实际为 " + kind);
            }
            String requester = str(existing.get("requester_account"));
            if (requesterOnly) {
                if (!user.account().equals(requester)) {
                    throw WorkspaceApiException.forbidden("APPROVAL_FORBIDDEN", "该审批票据仅限原申请人本人使用");
                }
            }
            else if (!user.account().equals(requester) && !RouteSupport.isTenantAdmin(user)) {
                throw WorkspaceApiException.forbidden("APPROVAL_FORBIDDEN", "仅原申请人或管理员可执行该已批准申请");
            }
            String status = str(existing.get("status"));
            if ("EXECUTED".equals(status)) {
                throw new WorkspaceApiException(409, "APPROVAL_ALREADY_USED", "该审批票据已执行完毕，不可重复使用");
            }
            if ("EXPIRED".equals(status)) return null;
            if (!"APPROVED".equals(status)) {
                throw WorkspaceApiException.forbidden("APPROVAL_NOT_APPROVED", "审批单尚未通过（当前状态：" + status + "）");
            }
            // Use the database clock after acquiring the row lock. A digest mismatch still rolls back the claim.
            String next = h.createQuery("""
                            UPDATE ws_approval
                            SET status = CASE WHEN expires_at <= statement_timestamp() THEN 'EXPIRED' ELSE 'EXECUTING' END,
                                updated_at = statement_timestamp()
                            WHERE tenant = :t AND id = :id AND status = 'APPROVED'
                            RETURNING status
                            """)
                    .bind("t", user.tenant()).bind("id", id).mapTo(String.class).findOne()
                    .orElseThrow(() -> new WorkspaceApiException(409, "APPROVAL_CONCURRENT_CLAIM", "该审批单正在执行中"));
            if ("EXPIRED".equals(next)) return null;
            String storedSha = str(existing.get("payload_sha256"));
            String recomputed = sha256Hex(str(existing.get("payload_json")));
            if (!MessageDigest.isEqual(storedSha.getBytes(StandardCharsets.UTF_8), recomputed.getBytes(StandardCharsets.UTF_8))) {
                throw WorkspaceApiException.forbidden("PAYLOAD_MISMATCH", "审批单载荷摘要校验异常，拒绝执行");
            }
            if (expectedPayloadSha256 != null && !MessageDigest.isEqual(
                    storedSha.getBytes(StandardCharsets.UTF_8), expectedPayloadSha256.getBytes(StandardCharsets.UTF_8))) {
                throw WorkspaceApiException.forbidden("PAYLOAD_MISMATCH", "执行内容与审批通过时的载荷摘要不一致，禁止越权篡改执行");
            }
            Map<String, Object> claimed = getByIdInHandle(h, user.tenant(), id);
            // The frozen SQL is private to the executor, including for a tenant administrator.
            if (KIND_ETL_RELEASE.equals(kind)) {
                claimed.put("payload", parseJsonOr(existing.get("payload_json"), Map.of()));
            }
            return claimed;
        });
        // Report expiry only after the transaction commits its terminal state.
        if (result == null) throw expired();
        return result;
    }

    static WorkspaceApiException expired()
    {
        return WorkspaceApiException.forbidden("APPROVAL_EXPIRED", "审批票据已过有效期，请重新发起审批");
    }

    public Map<String, Object> markOutcome(String tenant, String id, boolean succeeded, Map<String, Object> result)
    {
        Instant now = Instant.now();
        String status = succeeded ? "EXECUTED" : "FAILED";
        jdbi.useHandle(h -> h.createUpdate("""
                        UPDATE ws_approval SET
                          status = :st,
                          result_json = :res,
                          executed_at = :now,
                          updated_at = :now
                        WHERE tenant = :t AND id = :id
                        """)
                .bind("st", status)
                .bind("res", WorkspaceJson.write(result == null ? Map.of() : result))
                .bind("now", ts(now))
                .bind("t", tenant)
                .bind("id", id)
                .execute());
        return getByIdUnchecked(tenant, id);
    }

    JsonNode executedRelease(String tenant, String id, String sha)
    {
        String raw = jdbi.withHandle(h -> h.createQuery("""
                        SELECT payload_json FROM ws_approval
                        WHERE tenant=:tenant AND id=:id AND kind='ETL_RELEASE'
                          AND status='EXECUTED' AND payload_sha256=:sha
                        """)
                .bind("tenant", tenant).bind("id", id).bind("sha", sha)
                .mapTo(String.class).findOne().orElseThrow(EtlRelease::approvalRequired));
        if (!sha256Hex(raw).equals(sha)) {
            throw WorkspaceApiException.forbidden("PAYLOAD_MISMATCH", "ETL 发布版本摘要校验失败");
        }
        return WorkspaceJson.tryParse(raw);
    }

    public Map<String, Object> getByIdUnchecked(String tenant, String id)
    {
        return jdbi.withHandle(h -> getByIdInHandle(h, tenant, id));
    }

    private static Map<String, Object> getByIdInHandle(org.jdbi.v3.core.Handle h, String tenant, String id)
    {
        return h.createQuery(READ_APPROVAL + " AND a.id = :id")
                .bind("t", tenant).bind("id", id)
                .mapToMap().findOne().map(ApprovalStore::row)
                .orElseThrow(() -> WorkspaceApiException.notFound("审批单不存在或不属于当前租户"));
    }

    private static Map<String, Object> row(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("tenantId", r.get("tenant"));
        m.put("kind", str(r.get("kind")));
        m.put("title", str(r.get("title")));
        m.put("reason", str(r.get("reason")));
        m.put("riskLevel", str(r.get("risk_level")));
        m.put("status", str(r.get("effective_status")));
        m.put("requesterPrincipalId", r.get("requester_principal_id"));
        m.put("requesterAccount", str(r.get("requester_account")));
        m.put("requesterOauthSub", r.get("requester_oauth_sub"));
        m.put("requesterDisplayName", r.get("requester_display_name"));
        m.put("approverPrincipalId", r.get("approver_principal_id"));
        m.put("approverAccount", r.get("approver_account"));
        m.put("approverOauthSub", r.get("approver_oauth_sub"));
        m.put("approverDisplayName", r.get("approver_display_name"));
        m.put("decisionComment", str(r.get("decision_comment")));
        m.put("targetSummary", str(r.get("target_summary")));
        if (KIND_ETL_RELEASE.equals(m.get("kind"))) {
            JsonNode snapshot = WorkspaceJson.tryParse(str(r.get("payload_json")));
            Map<String, Object> summary = new LinkedHashMap<>();
            if (snapshot != null) {
                for (String key : List.of("jobId", "scheduleCron", "servicePrincipalId", "version", "dagId",
                        "repositoryId", "directory", "path", "project", "branch", "bundle")) {
                    if (snapshot.has(key)) summary.put(key, snapshot.path(key).asText(""));
                }
                summary.put("taskCount", snapshot.path("tasks").size());
            }
            m.put("payload", summary);
        }
        else {
            m.put("payload", parseJsonOr(r.get("payload_json"), Map.of()));
        }
        m.put("payloadSha256", str(r.get("payload_sha256")));
        m.put("result", r.get("result_json") == null ? null : parseJsonOr(r.get("result_json"), Map.of()));
        m.put("externalOaId", r.get("external_oa_id"));
        m.put("expiresAt", toInstant(r.get("expires_at")));
        m.put("decidedAt", toInstant(r.get("decided_at")));
        m.put("executedAt", toInstant(r.get("executed_at")));
        m.put("createdAt", toInstant(r.get("created_at")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }
}
