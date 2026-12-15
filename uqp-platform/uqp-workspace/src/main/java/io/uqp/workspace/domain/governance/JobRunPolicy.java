package io.uqp.workspace.domain.governance;

import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.engineering.JobTaskPreflight;

import java.util.List;
import java.util.Map;

import static io.uqp.workspace.support.StoreSupport.nonBlank;
import static io.uqp.workspace.support.StoreSupport.str;

/** Only an executed, tenant-bound release can be dispatched without a personal table check. */
public final class JobRunPolicy
{
    private final JobTaskPreflight preflight;
    private final ApprovalService approvals;

    public JobRunPolicy(JobTaskPreflight preflight, ApprovalService approvals)
    {
        this.preflight = preflight;
        this.approvals = approvals;
    }

    public boolean gitEnabled()
    {
        return approvals != null && approvals.gitReleases() != null;
    }

    public boolean enterprise()
    {
        return gitEnabled() || preflight.hostedDags() || !preflight.releaseDagId().isEmpty();
    }

    public boolean hosted()
    {
        return preflight.hostedDags() && !gitEnabled();
    }

    public record Plan(EtlRelease dispatch, JobTaskPreflight.CheckedTasks personal)
    {
        public List<Map<String, Object>> tasks()
        {
            return dispatch == null ? personal.tasks() : dispatch.tasks();
        }

        public String ssoToken()
        {
            return dispatch == null ? personal.ssoToken() : null;
        }
    }

    public Plan authorize(AuthenticatedUser user, String clientIp, Map<String, Object> job)
    {
        if (hosted() && (approvals == null || preflight.releaseDagId().isBlank()
                || str(job.get("approvedApprovalId")).isBlank() || str(job.get("approvedPayloadSha256")).isBlank()
                || str(job.get("servicePrincipalId")).isBlank())) {
            throw EtlRelease.approvalRequired();
        }
        boolean hasBinding = job.get("approvedApprovalId") != null || job.get("approvedPayloadSha256") != null;
        if ((hasBinding && approvals == null) || (gitEnabled() && !hasBinding)) {
            throw EtlRelease.approvalRequired();
        }
        EtlRelease release = hasBinding ? approvals.verifiedJobRelease(job) : null;
        if (release != null && enterprise()) {
            if (hosted()) preflight.requireHostedTarget(job, release.clientId(), release.tasks());
            return new Plan(release, null);
        }

        JobTaskPreflight.CheckedTasks checked = preflight.check(user, clientIp, job, gitEnabled());
        if (release != null && !release.tasks().equals(checked.tasks())) {
            throw EtlRelease.approvalRequired();
        }
        if (release == null && approvals != null && approvals.config().requireEtlApproval()) {
            for (Map<String, Object> task : checked.tasks()) {
                if (!Boolean.TRUE.equals(task.get("readOnly"))) {
                    String schema = str(task.get("schema"));
                    String target = approvals.classifyDdl(str(task.get("sql")), schema).targetSchema();
                    if (!approvals.config().isSandboxSchema(nonBlank(target, schema))) {
                        throw EtlRelease.approvalRequired();
                    }
                }
            }
        }
        return new Plan(null, checked);
    }
}
