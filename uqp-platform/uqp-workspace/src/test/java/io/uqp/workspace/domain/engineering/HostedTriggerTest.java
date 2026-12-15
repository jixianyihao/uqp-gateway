package io.uqp.workspace.domain.engineering;

import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceConfig.AirflowConfig;
import io.uqp.workspace.domain.governance.ApprovalService;
import io.uqp.workspace.domain.governance.EtlRelease;
import io.uqp.workspace.domain.governance.JobRunPolicy;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HostedTriggerTest
{
    @Test
    void onlyApprovedIdsAndOptionalBusinessDateReachAirflow()
    {
        var job = Map.<String, Object>of("tenantId", "ops", "id", "job", "servicePrincipalId", "sp",
                "owner", "operator", "name", "internal", "tasks", List.of("draft"));
        var release = new EtlRelease("approved", "a".repeat(64), "svc", List.of(Map.of("sql", "SELECT 1")),
                "shared", "", "Asia/Shanghai");
        var expected = Map.of("tenant", "ops", "jobId", "job", "runId", "run", "approvalId", "approved",
                "payloadSha256", "a".repeat(64), "servicePrincipalId", "sp", "servicePrincipalClientId", "svc");
        assertEquals(expected, EngineeringService.releaseTrigger(job, "run", null, release));
        var dated = EngineeringService.releaseTrigger(job, "run", LocalDate.of(2026, 12, 7), release);
        assertEquals("2026-12-07", dated.remove("businessDate"));
        assertEquals(expected, dated);
    }

    @Test
    void requireValidScheduleBoundPrincipalAndSupportedTaskBeforePublishing()
    {
        var credentials = new RunnerCredentials("""
                [{"tenant":"ops","servicePrincipalClientId":"svc","tokenSha256":"%s"}]
                """.formatted("a".repeat(64)));
        try (var http = HttpClient.newHttpClient()) {
            var airflow = new AirflowClient(new AirflowConfig("http://127.0.0.1:8080", "runner", "fixture", "shared", ""), http);
            var local = new JobTaskPreflight(null, null, null, airflow, null, null, credentials, true);
            var enterprise = new JobTaskPreflight(null, null, null, airflow, null, null, credentials, false);
            var job = Map.<String, Object>of("tenantId", "ops", "timezone", "Asia/Shanghai", "scheduleCron", "0 6 * * *");
            var trino = List.of(Map.<String, Object>of("engine", "TRINO"));
            local.requireHostedTarget(job, "svc", trino);
            assertEquals("HOSTED_RUNNER_NOT_CONFIGURED", assertThrows(WorkspaceApiException.class,
                    () -> local.requireHostedTarget(job, "unknown", trino)).code());
            assertThrows(WorkspaceApiException.class, () -> local.requireHostedTarget(
                    Map.of("tenantId", "ops", "timezone", "UTC", "scheduleCron", "invalid"), "svc", trino));
            for (var task : List.of(Map.<String, Object>of("engine", "SPARK"),
                    Map.<String, Object>of("engine", "TRINO", "quality", Map.of("name", "test")))) {
                assertEquals("LOCAL_AIRFLOW_UNSUPPORTED_TASK", assertThrows(WorkspaceApiException.class,
                        () -> local.requireHostedTarget(job, "svc", List.of(task))).code());
                enterprise.requireHostedTarget(job, "svc", List.of(task));
            }
        }
    }

    @Test
    void noPersonalFallbackForUnapprovedReadOnlyTasksOrMissingServicePrincipal()
    {
        try (var http = HttpClient.newHttpClient()) {
            var airflow = new AirflowClient(new AirflowConfig("http://127.0.0.1:8080", "runner", "fixture", "shared", ""), http);
            var preflight = new JobTaskPreflight(null, null, null, airflow, null, null, new RunnerCredentials(null), true);
            var approvals = new ApprovalService(null, null, null, null, preflight, null, null, null, http, null, "");
            var policy = new JobRunPolicy(preflight, approvals);
            assertTrue(policy.hosted());
            for (var job : List.of(Map.<String, Object>of("tasks", List.of(Map.of("readOnly", true))),
                    Map.<String, Object>of("approvedApprovalId", "approved", "approvedPayloadSha256", "a".repeat(64)))) {
                var denied = assertThrows(WorkspaceApiException.class, () -> policy.authorize(null, "127.0.0.1", job));
                assertEquals("ETL_APPROVAL_REQUIRED", denied.code());
            }
        }
    }
}
