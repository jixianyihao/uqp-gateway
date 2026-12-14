package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static io.uqp.workspace.support.StoreSupport.str;

/** The deployment owns Git endpoints, protected refs and approvers. A job may select only its tenant's roots. */
record GitTarget(String id, String tenant, String label, String project, String branch, String root,
        String bundle, String runnerDagId, List<String> reviewers)
{
    private static final Pattern PART = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._-]{0,62}");

    static Map<String, GitTarget> parse(JsonNode config)
    {
        Map<String, GitTarget> targets = new LinkedHashMap<>();
        for (JsonNode entry : config.path("repositories")) {
            String id = required(entry, "id");
            String tenant = required(entry, "tenant");
            String project = required(entry, "project");
            String branch = required(entry, "branch");
            String runner = required(entry, "runnerDagId");
            if (!PART.matcher(id).matches() || !runner.matches("[a-zA-Z0-9_.-]{1,250}") ||
                    branch.startsWith("uqp/") || branch.startsWith("/") || branch.contains("..")) {
                throw new IllegalArgumentException("Invalid Git repository id, protected ref or runnerDagId");
            }
            List<String> ids = new ArrayList<>();
            for (JsonNode item : entry.path("reviewers")) {
                String account = item.isTextual() ? item.asText().trim() : "";
                if (!account.matches("[A-Za-z0-9_@.-]{1,128}")) {
                    throw new IllegalArgumentException("Invalid Git reviewer account");
                }
                if (!ids.contains(account)) ids.add(account);
            }
            if (ids.isEmpty()) throw new IllegalArgumentException("Git release needs a designated reviewer");
            GitTarget target = new GitTarget(id, tenant, entry.path("label").asText(id), project, branch,
                    directory(entry.path("root").asText("")), required(entry, "bundle"), runner, List.copyOf(ids));
            if (targets.putIfAbsent(id, target) != null) throw new IllegalArgumentException("Duplicate Git repository id");
        }
        if (targets.isEmpty()) throw new IllegalArgumentException("Git release requires repositories");
        return Map.copyOf(targets);
    }

    static String required(JsonNode source, String key)
    {
        String value = source.path(key).asText("").trim();
        if (value.isEmpty()) throw new IllegalArgumentException("Missing Git release setting " + key);
        return value;
    }

    static String directory(String value)
    {
        if (value.isEmpty()) return "";
        if (value.length() > 240 || !java.util.Arrays.stream(value.split("/", -1)).allMatch(part ->
                PART.matcher(part).matches() && !part.endsWith(".") && !part.contains(".."))) {
            throw WorkspaceApiException.badRequest("INVALID_GIT_DIRECTORY", "请选择仓库根目录下的相对目录");
        }
        return value;
    }

    Map<String, Object> view()
    {
        return Map.of("id", id, "label", label, "project", project, "branch", branch, "root", root,
                "bundle", bundle, "reviewers", reviewers);
    }

    String dagId(String job)
    {
        return "uqp_" + ApprovalStore.sha256Hex(tenant + "/" + job).substring(0, 32);
    }

    String path(String folder, String job)
    {
        return (root.isEmpty() ? "" : root + "/") + (folder.isEmpty() ? "" : directory(folder) + "/") + dagId(job) + ".py";
    }

    void bind(Map<String, Object> data, String folder)
    {
        data.put("repositoryId", id);
        data.put("directory", directory(folder));
        data.put("path", path(folder, str(data.get("jobId"))));
        data.put("project", project);
        data.put("branch", branch);
        data.put("runnerDagId", runnerDagId);
        data.put("bundle", bundle);
        data.put("reviewers", reviewers);
    }

    void check(JsonNode snapshot, boolean reviewing)
    {
        String job = required(snapshot, "jobId");
        Map<String, Object> bound = new LinkedHashMap<>();
        bound.put("jobId", job);
        bound.put("tenant", tenant);
        bound.put("dagId", dagId(job));
        bind(bound, snapshot.path("directory").asText(""));
        // Rotating the approver roster must not invalidate the published schedule.
        if (!reviewing) bound.remove("reviewers");
        for (var field : bound.entrySet()) {
            if (!ApprovalStore.canonicalJson(field.getValue()).equals(ApprovalStore.canonicalJson(snapshot.path(field.getKey())))) {
                throw new WorkspaceApiException(409, "GIT_TARGET_CHANGED", "仓库、审核或调度配置与提交版本不一致，请先核对发布目标");
            }
        }
    }
}
