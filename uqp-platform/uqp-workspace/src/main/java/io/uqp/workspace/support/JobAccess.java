package io.uqp.workspace.support;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.statement.Query;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static io.uqp.workspace.support.StoreSupport.toInstant;

/** Jobs and their runs share a single SQL scope. Only explicit grants give access beyond the owner. */
public final class JobAccess
{
    public enum Action { VIEW, EDIT, RUN, DISPATCH, MANAGE }

    private final Jdbi db;

    public JobAccess(Jdbi db)
    {
        this.db = db;
    }

    // Aggregate USER and TENANT grants before pagination. Membership limits even inherited ownership.
    private static final String RIGHTS = """
            CROSS JOIN LATERAL (
                SELECT COALESCE(MAX(CASE
                         WHEN role_name IN ('OWNER','MANAGE','ADMIN') AND grantee_kind='USER' THEN 3
                         WHEN role_name IN ('EDITOR','EDIT','WRITE') THEN 2
                         WHEN role_name IN ('VIEWER','VIEW','READ') THEN 1 ELSE 0 END), 0) AS level,
                       COALESCE(BOOL_OR(job_run AND role_name IN ('EDITOR','EDIT','WRITE')), false) AS run_granted,
                       COALESCE(BOOL_OR(job_log AND role_name IN ('EDITOR','EDIT','WRITE','VIEWER','VIEW','READ')), false) AS log_granted
                FROM (SELECT a.*, UPPER(TRIM(a.permission)) AS role_name
                      FROM ws_acl a WHERE a.tenant=j.tenant AND a.resource_kind='job' AND a.resource_id=j.id
                        AND ((a.grantee_kind='USER' AND a.grantee_id=:actor)
                          OR (a.grantee_kind='TENANT' AND a.grantee_id=j.tenant))) grants
            ) rights
            CROSS JOIN LATERAL (
                SELECT NOT EXISTS (
                    SELECT 1 FROM jsonb_array_elements(CAST(j.tasks_json AS jsonb)) task
                    WHERE NULLIF(TRIM(task->>'queryId'), '') IS NOT NULL
                      AND NOT EXISTS (
                        SELECT 1 FROM ws_query q
                        WHERE q.tenant=j.tenant AND q.id=TRIM(task->>'queryId')
                          AND (:queryAdmin OR q.owner=:actor OR EXISTS (
                              SELECT 1 FROM ws_acl qa WHERE qa.tenant=q.tenant
                                AND qa.resource_kind='query' AND qa.resource_id=q.id
                                AND ((qa.grantee_kind='USER' AND qa.grantee_id=:actor)
                                  OR (qa.grantee_kind='TENANT' AND qa.grantee_id=q.tenant))))
                      )
                ) AS readable
            ) refs
            WHERE j.tenant=:tenant AND (j.owner=:actor OR rights.level>0)
              AND (j.project_id IS NULL OR EXISTS (
                  SELECT 1 FROM ws_job_project_member m WHERE m.tenant=j.tenant
                    AND m.project_id=j.project_id AND m.account=:actor))
            """;

    private static final String EDITABLE = "refs.readable AND (j.owner=:actor OR rights.level>=2)";
    private static final String FLAGS = """
            , j.owner=:actor AS creator, (j.owner=:actor OR rights.level=3) AS manage_allowed,
              (%s) AS edit_allowed,
              (refs.readable AND (j.owner=:actor OR rights.level=3 OR rights.run_granted)) AS run_allowed,
              (j.approved_approval_id IS NOT NULL AND (j.owner=:actor OR rights.level=3 OR rights.run_granted)) AS release_run_allowed,
              (j.owner=:actor OR rights.level=3 OR rights.log_granted) AS log_allowed
            """.formatted(EDITABLE);

    // The legacy editor emitted a single tagged task with embedded SQL. Never infer
    // ownership of a schedule from a display name or a node in a larger workflow.
    private static final String QUERY_ID = "CAST(j.tasks_json AS jsonb)->0->>'queryId'";
    private static final String SCHEDULE_FILTER = """
              AND (%s)
              AND TRIM(j.schedule_cron) <> ''
              AND CAST(j.tags_json AS jsonb) @> '["SQL调度"]'
              AND jsonb_array_length(CAST(j.tasks_json AS jsonb)) = 1
              AND jsonb_typeof(CAST(j.tasks_json AS jsonb)->0->'queryId') = 'string'
              AND TRIM(%s) <> ''
            """.formatted(EDITABLE, QUERY_ID);
    private static final String SCHEDULE_LOCKED = """
            , (j.approved_approval_id IS NOT NULL OR EXISTS (
                SELECT 1 FROM ws_approval a WHERE a.tenant=j.tenant AND a.kind='ETL_RELEASE'
                  AND ((a.git_job_id=j.id AND a.status IN ('GIT_PENDING','EXECUTED'))
                    OR (a.git_job_id IS NULL AND a.status IN ('PENDING','APPROVED','EXECUTING')
                        AND (a.status <> 'APPROVED' OR a.expires_at IS NULL OR a.expires_at > statement_timestamp())
                        AND CAST(a.payload_json AS jsonb)->>'jobId'=j.id))
              )) AS schedule_locked
            """;

    public static List<String> scheduledQueryIds(Handle h, AuthenticatedUser user)
    {
        return scopedJobs(h, user, "DISTINCT " + QUERY_ID, SCHEDULE_FILTER + " ORDER BY 1")
                .mapTo(String.class).list();
    }

    public static Query querySchedules(Handle h, AuthenticatedUser user, String queryId, String jobId)
    {
        Query query = scopedJobs(h, user, "j.* " + FLAGS + SCHEDULE_LOCKED,
                SCHEDULE_FILTER + " AND " + QUERY_ID + "=:qid" +
                        (jobId == null ? " ORDER BY j.updated_at DESC, j.id DESC" : " AND j.id=:jid"))
                .bind("qid", queryId);
        return jobId == null ? query : query.bind("jid", jobId);
    }

    public static Query jobs(Handle h, AuthenticatedUser user, String suffix)
    {
        // The latest editable draft can differ from the active Git release. Project only the
        // calendar needed by the Run dialog, never the approval SQL or its query references.
        return scopedJobs(h, user, "j.* " + FLAGS + """
                , (SELECT CAST(jsonb_build_object(
                        'timezone', CAST(a.payload_json AS jsonb)->'timezone',
                        'businessDateOffsetDays', CAST(a.payload_json AS jsonb)->'tasks'->0->'businessDateOffsetDays'
                    ) AS text)
                   FROM ws_approval a
                   WHERE a.id=j.approved_approval_id AND a.tenant=j.tenant AND a.git_job_id=j.id
                     AND a.kind='ETL_RELEASE' AND a.status='EXECUTED'
                     AND a.payload_sha256=j.approved_payload_sha256) AS run_calendar
                """, suffix);
    }

    private static Query scopedJobs(Handle h, AuthenticatedUser user, String projection, String suffix)
    {
        return h.createQuery("SELECT " + projection + " FROM ws_job j " + RIGHTS + suffix)
                .bind("actor", user.account()).bind("tenant", user.tenant()).bind("queryAdmin", RouteSupport.isTenantAdmin(user));
    }

    public static Query runs(Handle h, AuthenticatedUser user, String suffix)
    {
        return h.createQuery("SELECT r.* " + FLAGS +
                        " FROM ws_job_run r JOIN ws_job j ON j.tenant=r.tenant AND j.id=r.job_id " + RIGHTS + suffix)
                .bind("actor", user.account()).bind("tenant", user.tenant()).bind("queryAdmin", RouteSupport.isTenantAdmin(user));
    }

    public static Map<String, Object> requireJob(Handle h, AuthenticatedUser user, String id, Action action)
    {
        Map<String, Object> row = jobs(h, user, " AND j.id=:id").bind("id", id).mapToMap().findOne()
                .orElseThrow(() -> WorkspaceApiException.notFound("作业不存在或不可见"));
        boolean allowed = switch (action) {
            case VIEW -> true;
            case EDIT -> Boolean.TRUE.equals(row.get("edit_allowed"));
            case RUN -> Boolean.TRUE.equals(row.get("run_allowed"));
            // Only the enterprise dispatcher can use this permission. Drafts still need readable references.
            case DISPATCH -> Boolean.TRUE.equals(row.get("run_allowed")) || Boolean.TRUE.equals(row.get("release_run_allowed"));
            case MANAGE -> Boolean.TRUE.equals(row.get("manage_allowed"));
        };
        if (!allowed) {
            throw denied();
        }
        return row;
    }

    // Serialize ACL replacement with job mutations. Re-evaluate access after waiting on a competing writer.
    public static Map<String, Object> lockJob(Handle h, AuthenticatedUser user, String id, Action action)
    {
        h.createQuery("SELECT id FROM ws_job WHERE tenant=:t AND id=:id FOR UPDATE")
                .bind("t", user.tenant()).bind("id", id).mapTo(String.class).findOne();
        return requireJob(h, user, id, action);
    }

    public Map<String, Object> list(AuthenticatedUser user, String id)
    {
        return db.inTransaction(h -> {
            Map<String, Object> job = lockJob(h, user, id, Action.MANAGE);
            String project = (String) job.get("project_id");
            return readGrants(h, user.tenant(), id, project, revision(h, job));
        });
    }

    private static String revision(Handle h, Map<String, Object> job)
    {
        // Membership updates may remove direct grants without modifying the job row.
        long projectRevision = job.get("project_id") == null ? 0 :
                h.createQuery("SELECT revision FROM ws_job_project WHERE tenant=:t AND project_id=:p FOR SHARE")
                        .bind("t", job.get("tenant")).bind("p", job.get("project_id")).mapTo(Long.class).one();
        return job.get("acl_revision") + ":" + projectRevision;
    }

    private static void checkRevision(JsonNode body, String current)
    {
        if (body.has("revision") && !current.equals(body.get("revision").textValue())) {
            throw new WorkspaceApiException(409, "JOB_ACCESS_CHANGED", "授权或项目成员已更新，请重新加载后再保存");
        }
    }

    private static Map<String, Object> readGrants(Handle h, String tenant, String id, String project, String revision)
    {
        List<Map<String, Object>> entries = h.createQuery("""
                SELECT * FROM ws_acl WHERE tenant=:t AND resource_kind='job' AND resource_id=:id
                ORDER BY grantee_kind, grantee_id
                """).bind("t", tenant).bind("id", id).mapToMap().map(row -> {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("id", row.get("id"));
                    entry.put("granteeKind", row.get("grantee_kind"));
                    entry.put("granteeId", row.get("grantee_id"));
                    entry.put("permission", ResourceAclService.normalizePermission((String) row.get("permission")));
                    List<String> actions = new ArrayList<>();
                    if (Boolean.TRUE.equals(row.get("job_run"))) actions.add("RUN");
                    if (Boolean.TRUE.equals(row.get("job_log"))) actions.add("LOG");
                    entry.put("actions", actions);
                    entry.put("grantedBy", row.get("granted_by"));
                    entry.put("createdAt", toInstant(row.get("created_at")));
                    return entry;
                }).list();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("revision", revision);
        result.put("projectId", project);
        result.put("entries", entries);
        return result;
    }

    /** Call while holding the job lock. A Git-owned schedule survives draft edits and local config changes. */
    public static void requireNoGitSchedule(Handle h, String tenant, String id)
    {
        if (h.createQuery("""
                        SELECT EXISTS (SELECT 1 FROM ws_approval WHERE tenant=:t AND git_job_id=:id
                            AND status IN ('GIT_PENDING','EXECUTED'))
                        """).bind("t", tenant).bind("id", id).mapTo(Boolean.class).one()) {
            throw new WorkspaceApiException(409, "GIT_RELEASE_ACTIVE", "作业仍有关联的 Git 发布，请先完成审核或下线调度");
        }
    }

    public Map<String, Object> replace(AuthenticatedUser user, String id, JsonNode body)
    {
        return db.inTransaction(h -> {
            Map<String, Object> job = lockJob(h, user, id, Action.MANAGE);
            checkRevision(body, revision(h, job));
            String project = (String) job.get("project_id");
            if (body.has("projectId")) {
                String requested = body.get("projectId").isNull() ? null : projectId(body.get("projectId").textValue());
                if (!Objects.equals(project, requested)) {
                    if (!Boolean.TRUE.equals(job.get("creator"))) {
                        throw denied();
                    }
                    requireNoGitSchedule(h, user.tenant(), id);
                    project = requested;
                }
            }
            if (!body.path("entries").isArray()) {
                throw invalid("entries 必须为数组，撤销所有共享请显式传入 []");
            }
            if (project != null) {
                h.createQuery("SELECT project_id FROM ws_job_project WHERE tenant=:t AND project_id=:project FOR SHARE")
                        .bind("t", user.tenant()).bind("project", project).mapTo(String.class).findOne().orElseThrow(JobAccess::denied);
            }
            Set<String> members = project == null ? Set.of() : members(h, user.tenant(), project);
            if (project != null && !members.contains(user.account())) {
                throw denied();
            }
            Set<String> seen = new HashSet<>();
            h.createUpdate("DELETE FROM ws_acl WHERE tenant=:t AND resource_kind='job' AND resource_id=:id")
                    .bind("t", user.tenant()).bind("id", id).execute();
            for (JsonNode entry : body.get("entries")) {
                String kind = entry.path("granteeKind").asText("USER");
                String grantee = account(entry.path("granteeId"));
                String role = ResourceAclService.normalizePermission(entry.path("permission").textValue());
                if (!Set.of("TENANT", "USER").contains(kind) || !seen.add(kind + ":" + grantee)) {
                    throw invalid("授权对象类型无效或重复");
                }
                if ("TENANT".equals(kind)) {
                    if (!grantee.equals(user.tenant())) throw denied();
                    if ("OWNER".equals(role)) throw invalid("不能向全体成员授予所有者权限");
                }
                else if (project != null && !members.contains(grantee)) {
                    throw invalid("请先将被授权账号加入本项目");
                }
                Set<String> actions = new HashSet<>();
                if (entry.has("actions")) {
                    if (!entry.get("actions").isArray()) throw invalid("actions 必须为数组");
                    for (JsonNode action : entry.get("actions")) {
                        if (!action.isTextual() || !Set.of("LOG", "RUN").contains(action.textValue())) {
                            throw invalid("仅支持 RUN 和 LOG 操作");
                        }
                        actions.add(action.textValue());
                    }
                }
                if (actions.contains("RUN") && "VIEWER".equals(role)) {
                    throw invalid("运行作业需要编辑者或所有者角色");
                }
                h.createUpdate("""
                        INSERT INTO ws_acl(id,tenant,resource_kind,resource_id,grantee_kind,grantee_id,
                                           permission,granted_by,job_run,job_log)
                        VALUES (:acl,:t,'job',:id,:kind,:grantee,:role,:actor,:run,:log)
                        """)
                        .bind("acl", "acl-" + UUID.randomUUID()).bind("t", user.tenant()).bind("id", id)
                        .bind("kind", kind).bind("grantee", grantee).bind("role", role)
                        .bind("actor", user.account()).bind("run", actions.contains("RUN"))
                        .bind("log", actions.contains("LOG")).execute();
            }
            h.createUpdate("UPDATE ws_job SET project_id=:project, acl_revision=acl_revision+1, updated_at=NOW() WHERE tenant=:t AND id=:id")
                    .bind("project", project).bind("t", user.tenant()).bind("id", id).execute();
            String current = revision(h, requireJob(h, user, id, Action.MANAGE));
            return readGrants(h, user.tenant(), id, project, current);
        });
    }

    public Map<String, Object> listMembers(AuthenticatedUser user, String project)
    {
        requireMembershipAdmin(user);
        String id = projectId(project);
        return db.inTransaction(h -> {
            long revision = h.createQuery("SELECT revision FROM ws_job_project WHERE tenant=:t AND project_id=:project FOR SHARE")
                    .bind("t", user.tenant()).bind("project", id).mapTo(Long.class).findOne().orElse(0L);
            return Map.of("projectId", id, "revision", Long.toString(revision),
                    "members", revision == 0 ? Set.of() : members(h, user.tenant(), id));
        });
    }

    public Map<String, Object> replaceMembers(AuthenticatedUser user, String project, JsonNode body)
    {
        requireMembershipAdmin(user);
        String id = projectId(project);
        String tenant = user.tenant();
        if (!body.path("members").isArray()) throw invalid("members 必须是账号数组");
        Set<String> accounts = new TreeSet<>();
        for (JsonNode node : body.get("members")) {
            accounts.add(account(node));
        }
        return db.inTransaction(h -> {
            h.createUpdate("""
                    INSERT INTO ws_job_project(tenant, project_id) VALUES (:t,:project)
                    ON CONFLICT (tenant,project_id) DO NOTHING
                    """).bind("t", tenant).bind("project", id).execute();
            long revision = h.createQuery("SELECT revision FROM ws_job_project WHERE tenant=:t AND project_id=:project FOR UPDATE")
                    .bind("t", tenant).bind("project", id).mapTo(Long.class).one();
            checkRevision(body, Long.toString(revision));
            h.createUpdate("UPDATE ws_job_project SET revision=revision+1 WHERE tenant=:t AND project_id=:project")
                    .bind("t", tenant).bind("project", id).execute();
            h.createUpdate("DELETE FROM ws_job_project_member WHERE tenant=:t AND project_id=:project")
                    .bind("t", tenant).bind("project", id).execute();
            if (!accounts.isEmpty()) {
                var batch = h.prepareBatch("""
                        INSERT INTO ws_job_project_member(tenant, project_id, account) VALUES (:t,:project,:a)
                        """);
                for (String account : accounts) {
                    batch.bind("t", tenant).bind("project", id).bind("a", account).add();
                }
                batch.execute();
            }
            // Direct grants do not silently reappear when someone rejoins the project.
            h.createUpdate("""
                    DELETE FROM ws_acl a USING ws_job j
                    WHERE j.tenant=:t AND j.project_id=:project AND a.tenant=j.tenant
                      AND a.resource_kind='job' AND a.resource_id=j.id AND a.grantee_kind='USER'
                      AND NOT EXISTS (SELECT 1 FROM ws_job_project_member m
                          WHERE m.tenant=j.tenant AND m.project_id=j.project_id AND m.account=a.grantee_id)
                    """).bind("t", tenant).bind("project", id).execute();
            return Map.of("projectId", id, "revision", Long.toString(revision + 1), "members", accounts);
        });
    }

    private static Set<String> members(Handle h, String tenant, String id)
    {
        return new TreeSet<>(h.createQuery("SELECT account FROM ws_job_project_member WHERE tenant=:t AND project_id=:project")
                .bind("t", tenant).bind("project", id).mapTo(String.class).list());
    }

    private static void requireMembershipAdmin(AuthenticatedUser user)
    {
        if (!RouteSupport.isTenantAdmin(user)) {
            throw WorkspaceApiException.forbidden("PROJECT_ADMIN_REQUIRED", "仅当前租户管理员或平台管理员可维护成员");
        }
    }

    private static String projectId(String id)
    {
        if (id == null || !id.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}")) {
            throw invalid("项目 ID 须以字母或数字开头，最长 64 位，可含下划线、点和短横线");
        }
        return id;
    }

    private static String account(JsonNode node)
    {
        if (!node.isTextual() || node.textValue().isBlank() || node.textValue().length() > 128) {
            throw invalid("授权对象必须填写有效账号或租户");
        }
        return node.textValue().trim();
    }

    private static WorkspaceApiException invalid(String message)
    {
        return WorkspaceApiException.badRequest("INVALID_JOB_ACL", message);
    }

    private static WorkspaceApiException denied()
    {
        return WorkspaceApiException.forbidden("JOB_FORBIDDEN", "无权对该作业执行此操作");
    }
}
