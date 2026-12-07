package io.uqp.console.api;

import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link ApprovalHandler#deliver} with dedicated per-tenant gateway delivery enforcement
 * and unchanged behavior for non-gateway isolation / scaling approvals.
 */
class ApprovalHandlerTest
{
    private static final ConsoleUser ROOT = new ConsoleUser("root", true, Set.of());
    private static final ConsoleUser LI = new ConsoleUser("li", false, Set.of("bi"));

    private record Fixture(FakeConsoleDb db, Jdbi jdbi, ApprovalHandler approvals) {}

    private static Fixture fixture()
    {
        FakeConsoleDb db = new FakeConsoleDb();
        db.addTenant("bi", "商业智能", 20, 5, List.of("adhoc"), List.of("pool-a"), List.of("li"), "P1", "{}");
        Jdbi jdbi = db.jdbi();
        AuditLog audit = new AuditLog();
        ResourceGroupHandler rgs = new ResourceGroupHandler(jdbi, audit);
        TenantHandler tenants = new TenantHandler(jdbi, audit, rgs);
        QuotaOverrideHandler overrides = new QuotaOverrideHandler(jdbi, audit);
        ProtectionHandler protection = new ProtectionHandler(jdbi, audit);
        ApprovalHandler approvals = new ApprovalHandler(jdbi, audit, tenants, rgs, overrides, protection);
        return new Fixture(db, jdbi, approvals);
    }

    @Test
    void deliverDedicatedAnalyticGatewayRequiresEndpointUrlAndCreatesGatewayRow()
    {
        Fixture f = fixture();
        long reqId = f.jdbi().inTransaction(h -> {
            Map<String, Object> submitted = f.approvals().submit(h, LI, Json.tryParse("""
                    {"tenant":"bi","kind":"RESOURCE_ISOLATION",
                     "payload":{"dimension":"gatewayAnalytic","targetMode":"DEDICATED"},
                     "reason":"核心分析业务独占网关"}
                    """));
            return ((Number) submitted.get("id")).longValue();
        });

        // Approve moves isolation to DEDICATED and status to DELIVERY_PENDING, without binding uqp_tenant_gateway yet.
        Map<String, Object> approved = f.jdbi().inTransaction(h -> f.approvals().approve(h, ROOT, reqId, Json.tryParse("{}")));
        assertEquals("DELIVERY_PENDING", approved.get("requestStatus"));
        assertTrue(f.db().tenantGateways.isEmpty(), "shared gateway must not reject tenant before Ops delivery");

        // Delivering without endpointUrl fails with field=endpointUrl and leaves request DELIVERY_PENDING.
        ApiException missingUrl = assertThrows(ApiException.class, () -> f.jdbi().inTransaction(h ->
                f.approvals().deliver(h, ROOT, reqId, Json.tryParse("{\"deliveryRef\":\"PR-201\",\"note\":\"done\"}"))));
        assertEquals(400, missingUrl.status());
        assertEquals("endpointUrl", missingUrl.field());
        assertEquals("DELIVERY_PENDING", f.db().approvals.get(reqId).get("status"));
        assertTrue(f.db().tenantGateways.isEmpty());

        // Delivering with invalid endpointUrl fails cleanly.
        ApiException badUrl = assertThrows(ApiException.class, () -> f.jdbi().inTransaction(h ->
                f.approvals().deliver(h, ROOT, reqId, Json.tryParse("{\"endpointUrl\":\"ftp://bi-gw.internal\"}"))));
        assertEquals(400, badUrl.status());
        assertEquals("endpointUrl", badUrl.field());
        assertEquals("DELIVERY_PENDING", f.db().approvals.get(reqId).get("status"));

        // Delivering with valid endpointUrl + gatewayName registers uqp_tenant_gateway and marks request APPROVED.
        Map<String, Object> delivered = f.jdbi().inTransaction(h -> f.approvals().deliver(h, ROOT, reqId, Json.tryParse("""
                {"deliveryRef":"PR-202","note":"Helm 已交付","endpointUrl":"https://bi-uqp.internal:8443","gatewayName":"uqp-gw-bi"}
                """)));
        assertEquals("ok", delivered.get("status"));
        assertEquals("APPROVED", delivered.get("requestStatus"));
        assertEquals("PR-202", delivered.get("deliveryRef"));

        @SuppressWarnings("unchecked")
        Map<String, Object> gw = (Map<String, Object>) delivered.get("gateway");
        assertNotNull(gw);
        assertEquals("analytic", gw.get("mode"));
        assertEquals("uqp-gw-bi", gw.get("gatewayName"));
        assertEquals("https://bi-uqp.internal:8443", gw.get("endpointUrl"));
        assertEquals("PR-202", gw.get("deliveryRef"));
        assertEquals("root", gw.get("updatedBy"));

        assertTrue(f.db().tenantGateways.containsKey("bi:analytic"));
        assertTrue(f.db().audits.stream().anyMatch(a -> "UPSERT".equals(a.get("action"))
                && TenantHandler.GATEWAY_TARGET.equals(a.get("target_type"))
                && "bi:analytic".equals(a.get("target_id"))));
        assertTrue(f.db().audits.stream().anyMatch(a -> "DELIVER".equals(a.get("action"))
                && ApprovalHandler.TARGET.equals(a.get("target_type"))
                && String.valueOf(reqId).equals(a.get("target_id"))));
    }

    @Test
    void deliverDedicatedServingGatewayRequiresEndpointUrlAndUpsertsServingRow()
    {
        Fixture f = fixture();
        long reqId = f.db().insertApproval(
                "bi",
                "RESOURCE_ISOLATION",
                "li",
                "{\"dimension\":\"gatewayServing\",\"targetMode\":\"DEDICATED\"}",
                "核心在线服务独占网关",
                "DELIVERY_PENDING");

        ApiException missing = assertThrows(ApiException.class, () -> f.jdbi().inTransaction(h ->
                f.approvals().deliver(h, ROOT, reqId, Json.tryParse("{\"deliveryRef\":\"PR-301\"}"))));
        assertEquals("endpointUrl", missing.field());

        Map<String, Object> delivered = f.jdbi().inTransaction(h -> f.approvals().deliver(h, ROOT, reqId, Json.tryParse("""
                {"deliveryRef":"PR-302","endpointUrl":"https://bi-serving.internal:8443"}
                """)));
        assertEquals("APPROVED", delivered.get("requestStatus"));
        @SuppressWarnings("unchecked")
        Map<String, Object> gw = (Map<String, Object>) delivered.get("gateway");
        assertNotNull(gw);
        assertEquals("serving", gw.get("mode"));
        assertNull(gw.get("gatewayName"));
        assertEquals("https://bi-serving.internal:8443", gw.get("endpointUrl"));
        assertTrue(f.db().tenantGateways.containsKey("bi:serving"));
    }

    @Test
    void deliverNonGatewayIsolationAndScaleWorkWithoutEndpointUrl()
    {
        Fixture f = fixture();
        long sparkIsoId = f.db().insertApproval(
                "bi",
                "RESOURCE_ISOLATION",
                "li",
                "{\"dimension\":\"spark\",\"targetMode\":\"DEDICATED\"}",
                "独占 Spark 池",
                "DELIVERY_PENDING");
        long scaleId = f.db().insertApproval(
                "bi",
                "RESOURCE_SCALE",
                "li",
                "{\"engine\":\"TRINO\",\"targetName\":\"bi\",\"desiredSpec\":\"replicas=4\"}",
                "Trino 扩容",
                "DELIVERY_PENDING");

        Map<String, Object> deliveredSpark = f.jdbi().inTransaction(h ->
                f.approvals().deliver(h, ROOT, sparkIsoId, Json.tryParse("{\"deliveryRef\":\"PR-401\",\"note\":\"Spark 池已交付\"}")));
        assertEquals("APPROVED", deliveredSpark.get("requestStatus"));
        assertFalse(deliveredSpark.containsKey("gateway"));

        Map<String, Object> deliveredScale = f.jdbi().inTransaction(h ->
                f.approvals().deliver(h, ROOT, scaleId, Json.tryParse("{}")));
        assertEquals("APPROVED", deliveredScale.get("requestStatus"));
        assertFalse(deliveredScale.containsKey("gateway"));

        assertTrue(f.db().tenantGateways.isEmpty(), "non-gateway deliveries must not create uqp_tenant_gateway rows");
    }
}
