package io.uqp.console.validation;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ValidationTest
{
    private static JsonNode json(String text)
    {
        return Json.tryParse(text);
    }

    private static ApiException rejects(Runnable r)
    {
        ApiException e = assertThrows(ApiException.class, r::run);
        assertEquals(400, e.status());
        assertEquals("VALIDATION_FAILED", e.code());
        return e;
    }

    // ------------------------------------------------------------------ time windows

    @ParameterizedTest
    @ValueSource(strings = {"09:00-18:00", "22:00-06:00", "00:00-23:59", "23:59-00:00"})
    void validTimeWindows(String w)
    {
        assertTrue(Validation.isTimeWindow(w));
        assertEquals(w, Validation.validate(new WindowSample(List.of(w))).timeWindows().getFirst());
    }

    @ParameterizedTest
    @ValueSource(strings = {"9:00-18:00", "24:00-01:00", "09:60-10:00", "09:00-09:00", "09:00~18:00", "09:00 - 18:00",
            " 09:00-18:00", "09:00-18:00-19:00", "", "0900-1800", "ab:cd-ef:gh"})
    void invalidTimeWindows(String w)
    {
        assertFalse(Validation.isTimeWindow(w), w);
        assertFalse(Validation.isTimeWindow(null));
        ApiException e = rejects(() -> Validation.validate(new WindowSample(List.of(w))));
        assertEquals("timeWindows", e.field());
        assertTrue(e.getMessage().contains("09:00-18:00"), e.getMessage());
    }

    private record WindowSample(List<@TimeWindow String> timeWindows) {}

    // ------------------------------------------------------------------ names

    @Test
    void resourceGroupNames()
    {
        assertTrue(Validation.RESOURCE_GROUP_NAME.matcher("rg_default").matches());
        assertTrue(Validation.RESOURCE_GROUP_NAME.matcher("a1").matches());
        assertFalse(Validation.RESOURCE_GROUP_NAME.matcher("a").matches());
        assertFalse(Validation.RESOURCE_GROUP_NAME.matcher("RG_X").matches());
        assertFalse(Validation.RESOURCE_GROUP_NAME.matcher("rg-x").matches());
        assertFalse(Validation.RESOURCE_GROUP_NAME.matcher("rg x").matches());
        assertFalse(Validation.RESOURCE_GROUP_NAME.matcher("r".repeat(65)).matches());
    }

    @Test
    void serviceAccountNames()
    {
        assertTrue(Validation.SERVICE_ACCOUNT_NAME.matcher("svc_web_portal").matches());
        assertTrue(Validation.SERVICE_ACCOUNT_NAME.matcher("svc_abc").matches());
        assertFalse(Validation.SERVICE_ACCOUNT_NAME.matcher("svc_ab").matches());
        assertFalse(Validation.SERVICE_ACCOUNT_NAME.matcher("svc_ABC").matches());
        assertFalse(Validation.SERVICE_ACCOUNT_NAME.matcher("app_abc").matches());
        assertFalse(Validation.SERVICE_ACCOUNT_NAME.matcher("svc_" + "a".repeat(41)).matches());
    }

    @Test
    void otherNames()
    {
        assertTrue(Validation.SPARK_POOL_NAME.matcher("pool-a").matches());
        assertFalse(Validation.SPARK_POOL_NAME.matcher("-pool").matches());
        assertFalse(Validation.SPARK_POOL_NAME.matcher("p").matches());
        assertTrue(Validation.CID.matcher("48").matches());
        assertFalse(Validation.CID.matcher("4 8").matches());
        assertTrue(Validation.BACKEND_NAME.matcher("trino-local-1").matches());
        assertTrue(Validation.BACKEND_NAME.matcher("trino_BI_2").matches());
        assertFalse(Validation.BACKEND_NAME.matcher("trino/1").matches());
        // The name becomes a path segment of /gateway/backend/activate/{name}: nothing that needs encoding, no dots.
        assertFalse(Validation.BACKEND_NAME.matcher("trino.bi").matches());
        assertFalse(Validation.BACKEND_NAME.matcher("trino bi").matches());
        assertFalse(Validation.BACKEND_NAME.matcher("trino%2e").matches());
        assertFalse(Validation.BACKEND_NAME.matcher("-trino").matches());
        assertTrue(Validation.ROUTING_GROUP.matcher("adhoc").matches());
        assertTrue(Validation.ROUTING_GROUP.matcher("bi.v2").matches());
        assertFalse(Validation.ROUTING_GROUP.matcher("ad hoc").matches());
        assertFalse(Validation.ROUTING_GROUP.matcher("").matches());
    }

    @Test
    void choicesFollowWhatTheGatewayAccepts()
    {
        assertEquals(Set.of("ETL", "AGENT", "SERVING"), Validation.SERVICE_WORKLOADS);
        assertEquals(Set.of("ROUND_ROBIN", "RANDOM"), Validation.ADAPTER_STRATEGIES);
        assertTrue(Validation.PREVIEW_WORKLOADS.containsAll(Validation.SERVICE_WORKLOADS));
    }

    // ------------------------------------------------------------------ numbers

    private record NumberSample(
            @NotNull(message = "{uqp.notNull}") @Min(value = 0, message = "{uqp.min}") @Max(value = 10, message = "{uqp.max}") Long required,
            @Min(value = 0, message = "{uqp.min}") @Max(value = 10, message = "{uqp.max}") Long optional) {}

    private record IntSample(@Min(value = 0, message = "{uqp.min}") Integer maxConcurrency) {}

    @Test
    void wholeNumbers()
    {
        assertEquals(5L, Validation.bind(json("{\"required\":5}"), NumberSample.class).required());
        assertEquals(7L, Validation.bind(json("{\"required\":\" 7 \"}"), NumberSample.class).required());
        assertEquals(3L, Validation.bind(json("{\"required\":3.0}"), NumberSample.class).required());
        assertNull(Validation.bind(json("{\"required\":1,\"optional\":null}"), NumberSample.class).optional());
        assertNull(Validation.bind(json("{\"required\":1,\"optional\":\"\"}"), NumberSample.class).optional());
        assertNull(Validation.bind(json("{\"required\":1}"), NumberSample.class).optional());

        ApiException frac = rejects(() -> Validation.bind(json("{\"required\":3.5}"), NumberSample.class));
        assertEquals("required", frac.field());
        assertTrue(frac.getMessage().contains("整数"), frac.getMessage());

        for (String bad : List.of("\"x\"", "null", "-1", "11", "true", "[1]")) {
            ApiException e = rejects(() -> Validation.bind(json("{\"required\":" + bad + "}"), NumberSample.class));
            assertEquals("required", e.field(), bad);
        }
        // ParameterMessageInterpolator expands {value} from ValidationMessages.properties without EL.
        ApiException tooSmall = rejects(() -> Validation.bind(json("{\"required\":-1}"), NumberSample.class));
        assertEquals("不能小于 0", tooSmall.getMessage());
        ApiException tooBig = rejects(() -> Validation.bind(json("{\"required\":11}"), NumberSample.class));
        assertEquals("不能大于 10", tooBig.getMessage());
    }

    @Test
    void intFieldsStayWithinTheColumn()
    {
        assertEquals(2147483647, Validation.bind(json("{\"maxConcurrency\":2147483647}"), IntSample.class).maxConcurrency());
        ApiException overflow = rejects(() -> Validation.bind(json("{\"maxConcurrency\":2147483648}"), IntSample.class));
        assertEquals("maxConcurrency", overflow.field());
    }

    @Test
    void concurrencyTreatsBlankAsNoCap()
    {
        assertNull(Validation.bind(json("{\"maxConcurrency\":null}"), IntSample.class).maxConcurrency());
        assertNull(Validation.bind(json("{\"maxConcurrency\":\"\"}"), IntSample.class).maxConcurrency());
        assertEquals(0, Validation.bind(json("{\"maxConcurrency\":0}"), IntSample.class).maxConcurrency());
        assertEquals(12, Validation.bind(json("{\"maxConcurrency\":12}"), IntSample.class).maxConcurrency());
        ApiException neg = rejects(() -> Validation.bind(json("{\"maxConcurrency\":-3}"), IntSample.class));
        assertEquals("maxConcurrency", neg.field());
    }

    // ------------------------------------------------------------------ text, choices, flags, lists, CIDR, URL

    private record TextSample(
            @NotBlank(message = "{uqp.notBlank}") @Size(max = 5, message = "{uqp.size.max}") String name,
            @Size(max = 5, message = "{uqp.size.max}") String trinoGroup) {}

    private record ChoiceSample(
            @NotBlank(message = "负载类型不能为空")
            @OneOf(value = {"ADHOC", "AGENT", "ETL", "SERVING"}, message = "负载类型只能是 ADHOC、AGENT、ETL、SERVING")
            String workload) {}

    private record FlagSample(@NotNull(message = "设为默认要填 true 或 false") Boolean isDefault) {}

    private record ListSample(
            List<String> accounts,
            List<@OneOf(value = {"ADHOC", "AGENT", "ETL", "SERVING"}, message = "负载类型不对") String> workloads)
    {
        ListSample
        {
            accounts = accounts == null ? List.of() : accounts;
            workloads = workloads == null ? List.of() : workloads.stream().map(s -> s.toUpperCase(Locale.ROOT)).distinct().toList();
        }
    }

    private record CustomConstraintsSample(@ValidCidr String cidr, @HttpUrl String url) {}

    @Test
    void textIsTrimmedAndBounded()
    {
        TextSample ok = Validation.bind(json("{\"name\":\" ok \",\"trinoGroup\":\" adhoc \"}"), TextSample.class);
        assertEquals("ok", ok.name());
        assertEquals("adhoc", ok.trinoGroup());
        assertNull(Validation.bind(json("{\"name\":\"ok\",\"trinoGroup\":\"  \"}"), TextSample.class).trinoGroup());
        assertNull(Validation.bind(json("{\"name\":\"ok\",\"trinoGroup\":null}"), TextSample.class).trinoGroup());

        rejects(() -> Validation.bind(json("{\"name\":\"\"}"), TextSample.class));
        ApiException tooLong = rejects(() -> Validation.bind(json("{\"name\":\"toolong\"}"), TextSample.class));
        assertEquals("name", tooLong.field());
        assertEquals("最多 5 个字符", tooLong.getMessage());
        ApiException obj = rejects(() -> Validation.bind(json("{\"name\":{\"a\":1}}"), TextSample.class));
        assertEquals("name", obj.field());
    }

    @Test
    void choicesAreValidatedWithPlainChineseMessages()
    {
        assertEquals("adhoc", Validation.bind(json("{\"workload\":\" adhoc \"}"), ChoiceSample.class).workload());
        ApiException e = rejects(() -> Validation.bind(json("{\"workload\":\"BATCH\"}"), ChoiceSample.class));
        assertEquals("workload", e.field());
        assertTrue(e.getMessage().contains("ADHOC、AGENT、ETL、SERVING"), e.getMessage());
        rejects(() -> Validation.bind(json("{\"workload\":null}"), ChoiceSample.class));
    }

    @Test
    void flags()
    {
        assertEquals(Boolean.TRUE, Validation.bind(json("{\"isDefault\":true}"), FlagSample.class).isDefault());
        assertEquals(Boolean.FALSE, Validation.bind(json("{\"isDefault\":false}"), FlagSample.class).isDefault());
        assertEquals("isDefault", rejects(() -> Validation.bind(json("{\"isDefault\":\"true\"}"), FlagSample.class)).field());
        assertEquals("isDefault", rejects(() -> Validation.bind(json("{\"isDefault\":null}"), FlagSample.class)).field());
    }

    @Test
    void listsAreTrimmedDeduplicatedAndBlankFree()
    {
        ListSample ok = Validation.bind(json("{\"accounts\":[\" alice\",\"bob\",\"\",null,\"alice \"],\"workloads\":[\"adhoc\",\"ETL\",\"Adhoc\"]}"), ListSample.class);
        assertEquals(List.of("alice", "bob"), ok.accounts());
        assertEquals(List.of("ADHOC", "ETL"), ok.workloads());
        assertEquals(List.of(), Validation.bind(json("{\"accounts\":null}"), ListSample.class).accounts());
        assertEquals(List.of("1"), Validation.bind(json("{\"accounts\":[1]}"), ListSample.class).accounts());

        assertEquals("accounts", rejects(() -> Validation.bind(json("{\"accounts\":\"alice\"}"), ListSample.class)).field());
        assertEquals("accounts", rejects(() -> Validation.bind(json("{\"accounts\":[{\"a\":1}]}"), ListSample.class)).field());
        assertEquals("workloads", rejects(() -> Validation.bind(json("{\"workloads\":[\"batch\"]}"), ListSample.class)).field());
    }

    @Test
    void cidrAndHttpUrlCustomConstraintsWork()
    {
        Validation.bind(json("{\"cidr\":\"10.20.0.0/16\",\"url\":\"https://trino.internal:8443\"}"), CustomConstraintsSample.class);
        ApiException badCidr = rejects(() -> Validation.bind(json("{\"cidr\":\"not-a-cidr\"}"), CustomConstraintsSample.class));
        assertEquals("cidr", badCidr.field());
        assertTrue(badCidr.getMessage().contains("10.20.0.0/16"), badCidr.getMessage());
        ApiException badUrl = rejects(() -> Validation.bind(json("{\"url\":\"ftp://trino:8080\"}"), CustomConstraintsSample.class));
        assertEquals("url", badUrl.field());
        assertTrue(badUrl.getMessage().contains("http://"), badUrl.getMessage());
    }

    // ------------------------------------------------------------------ update merge rule

    private record MergeSample(
            @Min(0) Integer maxConcurrency,
            @Min(0) Long cpu1dSec,
            @Min(0) Long cpu7dSec,
            @Size(max = 64) String trinoGroup) {}

    @Test
    void absentFieldsKeepTheirValueAndPresentOnesAreWrittenEvenAsNull()
    {
        Map<String, Object> current = new LinkedHashMap<>();
        current.put("maxConcurrency", 10);
        current.put("cpu1dSec", 3600L);
        current.put("cpu7dSec", 14400L);
        current.put("trinoGroup", "adhoc");
        current.put("updatedAt", "not a field");

        MergeSample next = Validation.merge(json("{\"cpu1dSec\": null, \"cpu7dSec\": 0, \"unknown\": 1}"), current, MergeSample.class);
        assertEquals(10, next.maxConcurrency());
        assertNull(next.cpu1dSec());
        assertEquals(0L, next.cpu7dSec());
        assertEquals("adhoc", next.trinoGroup());
    }

    @Test
    void mergeDoesNotMutateACallerObjectNode()
    {
        var current = (com.fasterxml.jackson.databind.node.ObjectNode) json("{\"maxConcurrency\":10,\"trinoGroup\":\"adhoc\"}");
        MergeSample next = Validation.merge(json("{\"maxConcurrency\":20,\"extra\":true}"), current, MergeSample.class);
        assertEquals(20, next.maxConcurrency());
        assertEquals("adhoc", next.trinoGroup());
        assertEquals(10, current.get("maxConcurrency").asInt(), "caller ObjectNode must stay untouched");
        assertFalse(current.has("extra"), "extra request fields must not leak onto caller ObjectNode");
    }
}
