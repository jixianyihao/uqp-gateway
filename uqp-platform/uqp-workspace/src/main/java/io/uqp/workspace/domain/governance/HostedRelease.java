package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.uqp.workspace.support.StoreSupport.str;

/** Allowlisted metadata plus the preflight-resolved tasks from a verified shared-runner approval. */
public record HostedRelease(String tenant, String jobId, String approvalId, String payloadSha256,
        String servicePrincipalId, String servicePrincipalClientId, String dagId, boolean enabled,
        String scheduleCron, String timezone, int maxRetries, int timeoutSec, int maxConcurrentRuns,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> parameters,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> triggerConfig,
        List<Map<String, Object>> tasks)
{
    public boolean hasAssetTrigger()
    {
        return triggerConfig != null && triggerConfig.get("assetInputs") instanceof List<?> list && !list.isEmpty();
    }

    public static Optional<HostedRelease> verify(Map<String, Object> job, String raw, String client, String dag)
    {
        String sha = str(job.get("approvedPayloadSha256"));
        if (!ApprovalStore.sha256Hex(raw).equals(sha)) return Optional.empty();
        var payload = WorkspaceJson.tryParse(raw);
        if (payload == null || payload.has("repositoryId")) return Optional.empty();
        String principal = str(job.get("servicePrincipalId"));
        try {
            var release = EtlRelease.verify(str(job.get("approvedApprovalId")), sha, payload, job,
                    Map.of("id", principal, "oauthClientId", client), dag);
            String cron = str(job.get("scheduleCron"));
            GitDagFile.validateSchedule(cron, release.timezone());
            return Optional.of(new HostedRelease(str(job.get("tenantId")), str(job.get("id")), release.approvalId(),
                    sha, principal, release.clientId(), release.dagId(), Boolean.TRUE.equals(job.get("enabled")),
                    cron, release.timezone(), payload.get("maxRetries").intValue(), payload.get("timeoutSec").intValue(),
                    release.maxConcurrentRuns(), release.parameters(),
                    release.assets().hasAssets() ? release.assets().toMap() : Map.of(),
                    release.tasks()));
        }
        catch (WorkspaceApiException | IllegalArgumentException invalid) {
            // Never fall back to a previous approval or publish an unrelated draft.
            return Optional.empty();
        }
    }
}
