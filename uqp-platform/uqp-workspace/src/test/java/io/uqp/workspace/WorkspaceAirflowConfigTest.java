package io.uqp.workspace;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WorkspaceAirflowConfigTest
{
    @Test
    void sharedRunnerIsOptionalAndRequiresCredentialsWhenEnabled() throws Exception
    {
        var env = new HashMap<>(Map.of(
                "UQP_WORKSPACE_DB_URL", "jdbc:postgresql://localhost/workspace",
                "UQP_WORKSPACE_DB_USER", "workspace",
                "UQP_WORKSPACE_DB_PASSWORD", "fixture",
                "UQP_REDIS_URI", "redis://localhost:6379",
                "UQP_CONSOLE_URL", "https://console.internal",
                "UQP_GATEWAY_ANALYTIC_URL", "https://gateway.internal",
                "UQP_SSO_INTROSPECT_URL", "https://sso.internal"));
        assertEquals(false, WorkspaceConfig.from(env::get).airflow().enabled());
        env.put("UQP_AIRFLOW_URL", "http://airflow.internal:8080/");
        assertThrows(IllegalArgumentException.class, () -> WorkspaceConfig.from(env::get));
        env.put("UQP_AIRFLOW_USER", "scheduler");
        env.put("UQP_AIRFLOW_PASSWORD", "fixture");
        var config = WorkspaceConfig.from(env::get).airflow();
        assertEquals(true, config.enabled());
        assertEquals("scheduler", config.user());
        assertEquals("http://airflow.internal:8080", config.url());
        assertThrows(IllegalArgumentException.class, () ->
                new WorkspaceConfig.AirflowConfig(config.url(), "", "fixture", "shared", ""));
    }
}
