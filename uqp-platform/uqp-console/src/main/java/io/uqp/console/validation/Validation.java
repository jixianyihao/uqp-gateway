package io.uqp.console.validation;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.BeanDescription;
import com.fasterxml.jackson.databind.DeserializationConfig;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.deser.BeanDeserializerModifier;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.type.CollectionType;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import org.hibernate.validator.HibernateValidator;
import org.hibernate.validator.messageinterpolation.ParameterMessageInterpolator;

import java.io.IOException;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Input binding and validation of the management API on Jackson + Hibernate Validator 9.1 (with
 * {@link ParameterMessageInterpolator}, so no EL implementation is required). Every failure is a 400
 * {@code VALIDATION_FAILED} naming the field, with a plain-Chinese message.
 */
public final class Validation
{
    public static final String RESOURCE_GROUP_NAME_REGEX = "^[a-z0-9_]{2,64}$";
    public static final String SERVICE_ACCOUNT_NAME_REGEX = "^svc_[a-z0-9_]{3,40}$";
    public static final String SPARK_POOL_NAME_REGEX = "^[a-z0-9][a-z0-9_-]{1,63}$";
    public static final String CID_REGEX = "^[A-Za-z0-9_-]{1,64}$";
    public static final String BACKEND_NAME_REGEX = "^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$";
    public static final String ROUTING_GROUP_REGEX = "^[A-Za-z0-9_.-]{1,64}$";

    public static final Pattern RESOURCE_GROUP_NAME = Pattern.compile(RESOURCE_GROUP_NAME_REGEX);
    public static final Pattern SERVICE_ACCOUNT_NAME = Pattern.compile(SERVICE_ACCOUNT_NAME_REGEX);
    public static final Pattern SPARK_POOL_NAME = Pattern.compile(SPARK_POOL_NAME_REGEX);
    public static final Pattern CID = Pattern.compile(CID_REGEX);
    /**
     * A Trino backend name. It becomes a path segment of the gateway's {@code /gateway/backend/activate/{name}}, whose
     * path guard rejects '%' and '.' segments, so only characters that need no encoding are allowed.
     */
    public static final Pattern BACKEND_NAME = Pattern.compile(BACKEND_NAME_REGEX);
    /** A Trino forwarding (routing) group name, as resource groups and backends name it. */
    public static final Pattern ROUTING_GROUP = Pattern.compile(ROUTING_GROUP_REGEX);
    private static final Pattern TIME_WINDOW = Pattern.compile("^(\\d{2}):(\\d{2})-(\\d{2}):(\\d{2})$");

    /** Workload types a rule can name. */
    public static final Set<String> RULE_WORKLOADS = Set.of("ADHOC", "ETL", "AGENT", "SERVING");
    /**
     * Workload types a service account can be given: the analytic entry accepts ETL and AGENT, the serving entry
     * SERVING (UqpAuthService). CONSOLE belongs to svc_uqp_console alone, which cannot be changed.
     */
    public static final Set<String> SERVICE_WORKLOADS = Set.of("ETL", "AGENT", "SERVING");
    /** Workload types a 试算 can assume (any workload the gateway may see, for "what if" questions). */
    public static final Set<String> PREVIEW_WORKLOADS = Set.of("ADHOC", "ETL", "AGENT", "SERVING", "CONSOLE");
    /** Adapter-group scheduling strategies the gateway implements; it refuses a group with any other. */
    public static final Set<String> ADAPTER_STRATEGIES = Set.of("ROUND_ROBIN", "RANDOM");
    /** Workload column of a guard rule; {@code *} means every other workload. */
    public static final Set<String> GUARD_WORKLOADS = Set.of("ADHOC", "ETL", "AGENT", "SERVING", "*");
    public static final Set<String> ENGINES = Set.of("TRINO", "SPARK", "MYSQL", "CLICKHOUSE", "DORIS");

    private static final Validator VALIDATOR = jakarta.validation.Validation.byProvider(HibernateValidator.class)
            .configure()
            .messageInterpolator(new ParameterMessageInterpolator())
            .buildValidatorFactory()
            .getValidator();

    private static final ObjectMapper INPUT_MAPPER = buildInputMapper();
    private static final Map<Class<?>, Map<String, Integer>> FIELD_ORDER = new ConcurrentHashMap<>();

    private Validation() {}

    /**
     * Binds a JSON object into {@code type} and validates it with Hibernate Validator.
     */
    public static <T> T bind(JsonNode body, Class<T> type, Class<?>... groups)
    {
        return bind(body, type, null, groups);
    }

    /**
     * Binds a JSON object into {@code type}, validates it, and prepends {@code fieldPrefix} (when non-null) to any
     * reported field name.
     */
    public static <T> T bind(JsonNode body, Class<T> type, String fieldPrefix, Class<?>... groups)
    {
        if (body == null || !body.isObject()) {
            throw ApiException.invalid(fieldPrefix != null ? fieldPrefix : "body", "请求内容格式不对");
        }
        T value;
        try {
            value = INPUT_MAPPER.treeToValue(body, type);
        }
        catch (JsonMappingException e) {
            throw mappingFailure(e, fieldPrefix);
        }
        catch (IOException e) {
            throw ApiException.invalid(fieldPrefix != null ? fieldPrefix : "body", "请求内容格式不对");
        }
        return validate(value, fieldPrefix, groups);
    }

    /**
     * Applies the update merge rule: fields absent from {@code body} keep their value from {@code current}; fields
     * present in {@code body} (even as JSON {@code null}) replace it, then the merged DTO is bound and validated.
     */
    public static <T> T merge(JsonNode body, Object current, Class<T> type, Class<?>... groups)
    {
        ObjectNode merged;
        if (current == null) {
            merged = Json.MAPPER.createObjectNode();
        }
        else if (current instanceof ObjectNode obj) {
            merged = obj.deepCopy();
        }
        else {
            merged = Json.MAPPER.valueToTree(current);
        }
        if (body != null && body.isObject()) {
            body.properties().forEach(entry -> merged.set(entry.getKey(), entry.getValue()));
        }
        return bind(merged, type, null, groups);
    }

    /** Validates an already constructed DTO with Hibernate Validator. */
    public static <T> T validate(T value, Class<?>... groups)
    {
        return validate(value, null, groups);
    }

    /** Validates an already constructed DTO and prepends {@code fieldPrefix} to any reported field name. */
    public static <T> T validate(T value, String fieldPrefix, Class<?>... groups)
    {
        Set<ConstraintViolation<T>> violations = VALIDATOR.validate(value, groups);
        if (violations.isEmpty()) {
            return value;
        }
        Map<String, Integer> order = fieldOrder(value.getClass());
        ConstraintViolation<T> first = violations.stream()
                .min(Comparator.comparingInt((ConstraintViolation<T> v) -> order.getOrDefault(rootProperty(v), Integer.MAX_VALUE))
                        .thenComparing(v -> normalizePath(v.getPropertyPath().toString()))
                        .thenComparing(ConstraintViolation::getMessage))
                .orElseThrow();
        String field = normalizePath(first.getPropertyPath().toString());
        if (fieldPrefix != null && !fieldPrefix.isEmpty()) {
            field = field.isEmpty() ? fieldPrefix : fieldPrefix + "." + field;
        }
        throw ApiException.invalid(field.isEmpty() ? null : field, first.getMessage());
    }

    /** {@code HH:mm-HH:mm} with real clock times; start and end may wrap past midnight but must differ. */
    public static boolean isTimeWindow(String value)
    {
        if (value == null) {
            return false;
        }
        Matcher m = TIME_WINDOW.matcher(value);
        if (!m.matches()) {
            return false;
        }
        int h1 = Integer.parseInt(m.group(1));
        int m1 = Integer.parseInt(m.group(2));
        int h2 = Integer.parseInt(m.group(3));
        int m2 = Integer.parseInt(m.group(4));
        if (h1 > 23 || h2 > 23 || m1 > 59 || m2 > 59) {
            return false;
        }
        return h1 != h2 || m1 != m2;
    }

    /** Rejects path-traversal segments and slashes in account parameters before passing them to upstream directory URLs. */
    public static void requireSafeAccount(String field, String account)
    {
        if (account == null || account.isBlank()) {
            throw ApiException.invalid(field, "账号不能为空");
        }
        String trimmed = account.trim();
        if (".".equals(trimmed) || "..".equals(trimmed)
                || trimmed.indexOf('/') >= 0 || trimmed.indexOf('\\') >= 0) {
            throw ApiException.invalid(field, "账号格式不合法，不能为 . / .. 或包含路径分隔符");
        }
    }

    // ---------------------------------------------------------------- internals

    private static ApiException mappingFailure(JsonMappingException e, String fieldPrefix)
    {
        List<String> parts = new ArrayList<>();
        for (JsonMappingException.Reference ref : e.getPath()) {
            if (ref.getFieldName() != null) {
                parts.add(ref.getFieldName());
            }
            else if (ref.getIndex() >= 0) {
                // Keep the list field name rather than an element index (matches existing API contract).
                break;
            }
        }
        String field = String.join(".", parts);
        if (fieldPrefix != null && !fieldPrefix.isEmpty()) {
            field = field.isEmpty() ? fieldPrefix : fieldPrefix + "." + field;
        }
        String message = null;
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof InputFormatException ife) {
                message = ife.getMessage();
                break;
            }
        }
        if (message == null) {
            if (e instanceof MismatchedInputException mie && mie.getTargetType() != null) {
                if (List.class.isAssignableFrom(mie.getTargetType())) {
                    message = "要填一个列表";
                }
                else if (mie.getTargetType().isRecord()) {
                    message = "要写成一个 JSON 对象";
                }
            }
            if (message == null) {
                message = "格式不对";
            }
        }
        return ApiException.invalid(field.isEmpty() ? null : field, message);
    }

    private static String rootProperty(ConstraintViolation<?> v)
    {
        String path = normalizePath(v.getPropertyPath().toString());
        int dot = path.indexOf('.');
        return dot >= 0 ? path.substring(0, dot) : path;
    }

    /** Strips container element suffixes such as {@code trinoGroups[0].<list element>} -> {@code trinoGroups}. */
    private static String normalizePath(String path)
    {
        if (path == null || path.isEmpty()) {
            return "";
        }
        int bracket = path.indexOf('[');
        return bracket >= 0 ? path.substring(0, bracket) : path;
    }

    private static Map<String, Integer> fieldOrder(Class<?> type)
    {
        return FIELD_ORDER.computeIfAbsent(type, cls -> {
            Map<String, Integer> map = new HashMap<>();
            int idx = 0;
            if (cls.isRecord()) {
                for (RecordComponent rc : cls.getRecordComponents()) {
                    map.put(rc.getName(), idx++);
                }
            }
            else {
                for (var f : cls.getDeclaredFields()) {
                    map.put(f.getName(), idx++);
                }
            }
            return Map.copyOf(map);
        });
    }

    private static ObjectMapper buildInputMapper()
    {
        SimpleModule module = new SimpleModule("uqp-input");
        module.addDeserializer(String.class, new TrimmedStringDeserializer());
        module.addDeserializer(Integer.class, new WholeIntegerDeserializer());
        module.addDeserializer(Long.class, new WholeLongDeserializer());
        module.addDeserializer(Boolean.class, new StrictBooleanDeserializer());
        module.setDeserializerModifier(new BeanDeserializerModifier()
        {
            @Override
            public JsonDeserializer<?> modifyCollectionDeserializer(
                    DeserializationConfig config, CollectionType type, BeanDescription beanDesc, JsonDeserializer<?> deserializer)
            {
                if (type.getContentType().hasRawClass(String.class) && List.class.isAssignableFrom(type.getRawClass())) {
                    return CleanStringListDeserializer.INSTANCE;
                }
                return deserializer;
            }
        });
        return new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .registerModule(module)
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    /** Carries a plain-Chinese deserialization error message through Jackson's path wrapping. */
    private static final class InputFormatException
            extends RuntimeException
    {
        InputFormatException(String message)
        {
            super(message, null, false, false);
        }
    }

    /** Trimmed scalar text; blank or null becomes null; objects and arrays are rejected. */
    private static final class TrimmedStringDeserializer
            extends JsonDeserializer<String>
    {
        @Override
        public String deserialize(JsonParser p, DeserializationContext ctxt)
                throws IOException
        {
            JsonNode v = p.readValueAsTree();
            if (v == null || v.isNull()) {
                return null;
            }
            if (!v.isValueNode()) {
                throw new InputFormatException("要填文字");
            }
            String s = v.asText().trim();
            return s.isEmpty() ? null : s;
        }

        @Override
        public String getNullValue(DeserializationContext ctxt)
        {
            return null;
        }
    }

    /** Exact whole number (JSON integer, integer-valued decimal like 3.0, or trimmed digits string). */
    private static Long parseWhole(JsonNode v, long min, long max)
    {
        if (v == null || v.isNull() || (v.isTextual() && v.asText().isBlank())) {
            return null;
        }
        Long n = null;
        if (v.isIntegralNumber() && v.canConvertToLong()) {
            n = v.longValue();
        }
        else if (v.isNumber()) {
            double d = v.doubleValue();
            if (d == Math.rint(d) && Math.abs(d) < 9.0e15) {
                n = (long) d;
            }
        }
        else if (v.isTextual()) {
            try {
                n = Long.parseLong(v.asText().trim());
            }
            catch (NumberFormatException ignored) {
                n = null;
            }
        }
        if (n == null) {
            throw new InputFormatException("要填整数");
        }
        if (n < min) {
            throw new InputFormatException("不能小于 " + min);
        }
        if (n > max) {
            throw new InputFormatException("不能大于 " + max);
        }
        return n;
    }

    private static final class WholeIntegerDeserializer
            extends JsonDeserializer<Integer>
    {
        @Override
        public Integer deserialize(JsonParser p, DeserializationContext ctxt)
                throws IOException
        {
            Long n = parseWhole(p.readValueAsTree(), Integer.MIN_VALUE, Integer.MAX_VALUE);
            return n == null ? null : n.intValue();
        }

        @Override
        public Integer getNullValue(DeserializationContext ctxt)
        {
            return null;
        }
    }

    private static final class WholeLongDeserializer
            extends JsonDeserializer<Long>
    {
        @Override
        public Long deserialize(JsonParser p, DeserializationContext ctxt)
                throws IOException
        {
            return parseWhole(p.readValueAsTree(), Long.MIN_VALUE, Long.MAX_VALUE);
        }

        @Override
        public Long getNullValue(DeserializationContext ctxt)
        {
            return null;
        }
    }

    /** Accepts only JSON true/false (or null); strings like "true" are rejected. */
    private static final class StrictBooleanDeserializer
            extends JsonDeserializer<Boolean>
    {
        @Override
        public Boolean deserialize(JsonParser p, DeserializationContext ctxt)
                throws IOException
        {
            JsonNode v = p.readValueAsTree();
            if (v == null || v.isNull()) {
                return null;
            }
            if (v.isBoolean()) {
                return v.booleanValue();
            }
            throw new InputFormatException("要填 true 或 false");
        }

        @Override
        public Boolean getNullValue(DeserializationContext ctxt)
        {
            return null;
        }
    }

    /** JSON string list: trimmed, nulls/blanks dropped, deduplicated preserving order; rejects non-arrays or objects. */
    private static final class CleanStringListDeserializer
            extends JsonDeserializer<List<String>>
    {
        static final CleanStringListDeserializer INSTANCE = new CleanStringListDeserializer();

        @Override
        public List<String> deserialize(JsonParser p, DeserializationContext ctxt)
                throws IOException
        {
            JsonNode v = p.readValueAsTree();
            if (v == null || v.isNull()) {
                return List.of();
            }
            if (!v.isArray()) {
                throw new InputFormatException("要填一个列表");
            }
            Set<String> out = new LinkedHashSet<>();
            for (JsonNode e : v) {
                if (e == null || e.isNull()) {
                    continue;
                }
                if (!e.isValueNode()) {
                    throw new InputFormatException("里只能填文字");
                }
                String s = e.asText().trim();
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
            return List.copyOf(out);
        }

        @Override
        public List<String> getNullValue(DeserializationContext ctxt)
        {
            return List.of();
        }
    }
}
