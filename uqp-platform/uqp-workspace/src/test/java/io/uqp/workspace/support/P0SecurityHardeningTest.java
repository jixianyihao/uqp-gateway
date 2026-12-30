package io.uqp.workspace.support;

import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceConfig.GovernanceConfig;
import io.uqp.workspace.domain.governance.ApprovalService;
import io.uqp.workspace.domain.governance.ApprovalService.DdlClassification;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class P0SecurityHardeningTest
{
    @Test
    void sandboxSchemaMatchesExactOrUnderscorePrefixOnly()
    {
        GovernanceConfig cfg = GovernanceConfig.DEFAULT; // sandbox, tmp, temp, dev
        for (String allowed : List.of("sandbox", "sandbox_alice", "tmp", "tmp_etl", "temp_bi", "dev", "dev_01")) {
            assertTrue(cfg.isSandboxSchema(allowed), "Expected sandbox schema: " + allowed);
        }
        for (String prod : List.of("devices", "device_metrics", "devops_prod", "templates", "temporal_billing", "tmpsales", "prod")) {
            assertFalse(cfg.isSandboxSchema(prod), "Production schema must NOT be classified as sandbox: " + prod);
        }
    }

    @Test
    void ddlClassificationBlocksWhitespaceTricksAndSchemaViewDdl()
    {
        ApprovalService svc = new ApprovalService(null, null, null, null, null, null, null, null, null,
                new GovernanceConfig(true, true, 1000L, true, 24, Set.of("sandbox", "tmp", "dev"), "", ""),
                "corp-oidc");

        // Multi-space, newline, tab and comment tricks must never bypass DDL gate
        for (String bypassAttempt : List.of(
                "DROP  TABLE prod.orders",
                "DROP\nTABLE\tprod.orders",
                "TRUNCATE   TABLE lake.prod.events",
                "ALTER\n  TABLE prod.orders ADD COLUMN x BIGINT",
                "CREATE  OR  REPLACE  VIEW prod.v_orders AS SELECT 1",
                "DROP SCHEMA prod",
                "CREATE SCHEMA lake.devices",
                "CREATE MATERIALIZED VIEW prod.mv_daily AS SELECT 1",
                "DROP MATERIALIZED VIEW prod.mv_daily")) {
            DdlClassification c = svc.classifyDdl(bypassAttempt, "prod");
            assertTrue(c.isDdl(), "Expected DDL: " + bypassAttempt);
            assertFalse(c.sandbox(), "Expected non-sandbox DDL: " + bypassAttempt);
            WorkspaceApiException ex = assertThrows(WorkspaceApiException.class, () -> svc.enforceDdlGate(bypassAttempt, "prod"));
            assertEquals("DDL_APPROVAL_REQUIRED", ex.body().get("code"));
        }

        // Plain SELECT remains non-DDL; sandbox_alice DDL remains allowed
        assertFalse(svc.classifyDdl("SELECT * FROM prod.orders", "prod").isDdl());
        DdlClassification sb = svc.classifyDdl("CREATE  TABLE lake.sandbox_alice.t1 (id BIGINT)", "sandbox_alice");
        assertTrue(sb.isDdl());
        assertTrue(sb.sandbox());
    }

    @Test
    void outboundUrlGuardBlocksCloudMetadataEvenWhenAllowlisted()
            throws Exception
    {
        // Trailing dot, GCP metadata.goog, AWS instance-data, and IPv6 metadata are always blocked
        for (String metaUrl : List.of(
                "http://metadata.google.internal./computeMetadata/v1/",
                "http://metadata.goog/computeMetadata/v1/",
                "http://instance-data/latest/meta-data",
                "http://instance-data.ec2.internal/latest/meta-data",
                "http://[fd00:ec2::254]/latest/meta-data",
                "http://[::ffff:169.254.169.254]/latest/meta-data")) {
            WorkspaceApiException ex = assertThrows(WorkspaceApiException.class,
                    () -> OutboundUrlGuard.validate(metaUrl, Set.of(".google.internal", "metadata.goog", "instance-data", ".ec2.internal")));
            assertEquals("SSRF_BLOCKED", ex.body().get("code"), "Should block " + metaUrl);
        }

        // Allowlisted corp host whose DNS resolves to 169.254.169.254 or fd00:ec2::254 MUST be blocked
        InetAddress imdsV4 = InetAddress.getByAddress("evil.corp.local", new byte[]{(byte) 169, (byte) 254, (byte) 169, (byte) 254});
        WorkspaceApiException dnsV4 = assertThrows(WorkspaceApiException.class,
                () -> OutboundUrlGuard.validate("https://evil.corp.local/hook", Set.of(".corp.local"), _ -> new InetAddress[]{imdsV4}));
        assertEquals("SSRF_BLOCKED", dnsV4.body().get("code"));

        InetAddress imdsV6 = InetAddress.getByName("fd00:ec2::254");
        WorkspaceApiException dnsV6 = assertThrows(WorkspaceApiException.class,
                () -> OutboundUrlGuard.validate("https://evil6.corp.local/hook", Set.of(".corp.local"), _ -> new InetAddress[]{imdsV6}));
        assertEquals("SSRF_BLOCKED", dnsV6.body().get("code"));

        // Allowlisted internal RFC1918 service still passes
        InetAddress corpIp = InetAddress.getByAddress("hook.corp.local", new byte[]{10, 20, 30, 40});
        assertEquals("hook.corp.local",
                OutboundUrlGuard.validate("https://hook.corp.local/notify", Set.of(".corp.local"), _ -> new InetAddress[]{corpIp}).getHost());
    }

    @Test
    void approvalCallAstAndDmlSandboxEnforcementWork()
    {
        ApprovalService svc = new ApprovalService(null, null, null, null, null, null, null, null, null,
                new GovernanceConfig(true, true, 1000L, true, 24, Set.of("sandbox", "tmp", "dev"), "", ""),
                "corp-oidc");

        // 2-part CALL system.* and named arguments where another arg precedes table =>
        DdlClassification twoPart = svc.classifyDdl(
                "CALL system.rollback_to_snapshot(schema_name => 'prod', table_name => 'orders')", "sandbox");
        assertTrue(twoPart.isDdl());
        assertFalse(twoPart.sandbox());
        assertEquals("prod", twoPart.targetSchema());

        DdlClassification spoofedArg = svc.classifyDdl(
                "CALL lake.system.rewrite_data_files(where => 'sandbox.fake', table => 'prod.orders')", "sandbox");
        assertTrue(spoofedArg.isDdl());
        assertFalse(spoofedArg.sandbox());
        assertEquals("prod", spoofedArg.targetSchema());

        // Non-sandbox DML targets cannot bypass requireEtlApproval
        assertFalse(svc.allWriteTargetsInSandbox("INSERT INTO prod.orders SELECT * FROM sandbox.src", "sandbox"));
        assertFalse(svc.allWriteTargetsInSandbox("DELETE FROM prod.orders WHERE id = 1", "sandbox"));
        assertFalse(svc.allWriteTargetsInSandbox("UPDATE prod.orders SET x = 1", "sandbox"));
        assertFalse(svc.allWriteTargetsInSandbox(
                "MERGE INTO prod.orders t USING sandbox.src s ON t.id = s.id WHEN MATCHED THEN DELETE", "sandbox"));
        assertTrue(svc.allWriteTargetsInSandbox("INSERT INTO sandbox_alice.orders SELECT * FROM prod.orders", "prod"));
    }

    @Test
    void sqlSafetyGuardAstAllowsKeywordStringLiteralsAndBlocksExplainAnalyzeWrites()
    {
        assertTrue(SqlSafetyGuard.isReadOnlySql("SELECT * FROM orders WHERE action = 'DELETE' AND note = 'a;b'"));
        assertTrue(SqlSafetyGuard.isReadOnlySql("EXPLAIN SELECT * FROM orders WHERE note = 'DROP TABLE'"));
        assertFalse(SqlSafetyGuard.isReadOnlySql("EXPLAIN ANALYZE DELETE FROM prod.orders"));
        assertFalse(SqlSafetyGuard.isReadOnlySql("EXPLAIN ANALYZE INSERT INTO prod.orders VALUES (1)"));
        assertFalse(SqlSafetyGuard.isReadOnlySql("SELECT 1; DROP TABLE prod.orders"));
    }
}
