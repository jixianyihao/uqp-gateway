package io.uqp.workspace.domain.governance;

import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceConfig.AirflowConfig;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.engineering.AirflowClient;
import io.uqp.workspace.domain.engineering.JobTaskPreflight;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JobRunPolicyTest
{
    @Test
    void incompleteReleaseBindingsCannotFallBackToPersonalExecution()
    {
        JobTaskPreflight preflight = new JobTaskPreflight(null, null, null, null, null, "");
        JobRunPolicy policy = new JobRunPolicy(preflight, null);
        for (String field : List.of("approvedApprovalId", "approvedPayloadSha256")) {
            WorkspaceApiException denied = assertThrows(WorkspaceApiException.class,
                    () -> policy.authorize(null, "127.0.0.1", Map.of(field, "bound")));
            assertEquals("ETL_APPROVAL_REQUIRED", denied.code());
        }
    }

    @Test
    void onlyEnterpriseDispatchCanSkipPersonalChecksAndGitCanBeEnabledAfterConstruction()
    {
        String url = "http://127.0.0.1:8080";
        String config = """
                {"airflowUrl":"%s","repositories":[{"id":"sales","tenant":"sales","project":"42",
                 "branch":"main","bundle":"sales","runnerDagId":"shared","reviewers":["lead"]}]}
                """.formatted(url);
        try (HttpClient http = HttpClient.newHttpClient();
                GitReleaseService git = new GitReleaseService(null, null, null, null, null, http, config, null, "fixture")) {
            AirflowClient airflow = new AirflowClient(new AirflowConfig(url, "", "", "shared", ""), http);
            JobTaskPreflight demo = new JobTaskPreflight(null, null, null, airflow, null, "http://localhost/demo/");
            assertEquals("", demo.releaseDagId());
            assertEquals("shared", new JobTaskPreflight(null, null, null, airflow, null, "").releaseDagId());

            ApprovalService approvals = new ApprovalService(
                    null, null, null, null, demo, null, null, null, http, null, "");
            JobRunPolicy policy = new JobRunPolicy(demo, approvals);
            assertFalse(policy.enterprise());
            approvals.enableGitReleases(git);
            assertTrue(policy.enterprise());
            WorkspaceApiException denied = assertThrows(WorkspaceApiException.class,
                    () -> policy.authorize(null, "127.0.0.1", Map.of("tasks", List.of(Map.of("readOnly", true)))));
            assertEquals("ETL_APPROVAL_REQUIRED", denied.code());
        }
    }

    @Test
    void personalCredentialsStayOutOfLogsAndSerializedPlans()
    {
        var checked = new JobTaskPreflight.CheckedTasks(List.of(Map.of("sql", "SELECT 1")), "personal-token");
        var plan = new JobRunPolicy.Plan(null, checked);
        assertEquals("personal-token", plan.ssoToken());
        assertFalse(plan.toString().contains("personal-token"));
        assertFalse(WorkspaceJson.write(plan).contains("personal-token"));
    }
}
