/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.gateway.uqp.policy;

import com.google.common.base.Splitter;
import io.airlift.units.DataSize;
import io.airlift.units.Duration;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Client session properties on the analytic entry (LLD 2.4 item 1): every {@code X-Trino-Session} value is read the way
 * Trino reads it, properties that raise limits are refused, and the gateway's per-query limits are merged into one header.
 */
public final class SessionProperties
{
    /** Only the gateway sets these; a client value would lift the resource group's limits. */
    private static final Set<String> FORBIDDEN = Set.of(
            "query_max_run_time",
            "query_max_execution_time",
            "query_max_planning_time",
            "query_max_total_memory",
            "query_max_memory_per_node",
            "resource_overcommit",
            "retry_policy");
    private static final String DURATION_PROPERTY = "query_max_cpu_time";
    private static final Splitter ITEM_SPLITTER = Splitter.on(',').trimResults().omitEmptyStrings();
    private static final Splitter NAME_VALUE_SPLITTER = Splitter.on('=').trimResults();
    private static final Set<String> DATA_SIZE_PROPERTIES = Set.of("query_max_scan_physical_bytes", "query_max_memory");

    /** A property the client sent: its name and value as written (the value still URL-encoded). */
    public record Property(String name, String rawValue) {}

    public static final class InvalidSessionException
            extends RuntimeException
    {
        public InvalidSessionException(String message)
        {
            super(message);
        }
    }

    private SessionProperties() {}

    /**
     * Whether a client may not set this property: the forbidden list and anything starting with {@code uqp_}.
     */
    public static boolean isForbidden(String name)
    {
        String normalized = normalizedName(name);
        return FORBIDDEN.contains(normalized) || normalized.startsWith("uqp_");
    }

    /**
     * Whether a SQL-level session property (WITH SESSION) would override the gateway's per-query limits:
     * the forbidden ones plus the limits a client may only lower through the session header.
     */
    public static boolean isGatewayManaged(String name)
    {
        String normalized = normalizedName(name);
        return isForbidden(normalized) || DURATION_PROPERTY.equals(normalized) || DATA_SIZE_PROPERTIES.contains(normalized);
    }

    /**
     * All properties of all {@code X-Trino-Session} headers, in order; refuses a malformed item or a forbidden property.
     */
    public static List<Property> parse(Enumeration<String> headers)
    {
        if (headers == null || !headers.hasMoreElements()) {
            return List.of();
        }
        List<Property> out = null;
        while (headers.hasMoreElements()) {
            String header = headers.nextElement();
            if (header == null || header.isBlank()) {
                continue;
            }
            for (String item : ITEM_SPLITTER.split(header)) {
                // Trino reads name=value with exactly one '='; a value holding '=' must be URL-encoded
                List<String> nameValue = NAME_VALUE_SPLITTER.splitToList(item);
                if (nameValue.size() != 2 || nameValue.getFirst().isEmpty()) {
                    throw new InvalidSessionException("会话属性格式不对，应为 名称=值：" + item);
                }
                String name = nameValue.getFirst();
                if (isForbidden(name)) {
                    throw new InvalidSessionException("不允许客户端设置会话属性 " + name + "，单查询上限由资源组决定");
                }
                if (out == null) {
                    out = new ArrayList<>();
                }
                out.add(new Property(name, nameValue.get(1)));
            }
        }
        return out == null ? List.of() : List.copyOf(out);
    }

    /**
     * The one {@code X-Trino-Session} value to forward: the client's properties, then the gateway's. For a limit the
     * client may lower, the smaller of the two values wins; the gateway's own properties always win.
     * Returns an empty string when there is nothing to send.
     */
    public static String merge(List<Property> client, Map<String, String> gateway)
    {
        if (client.isEmpty()) {
            if (gateway.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder(gateway.size() * 32);
            for (Map.Entry<String, String> entry : gateway.entrySet()) {
                if (!sb.isEmpty()) {
                    sb.append(',');
                }
                sb.append(entry.getKey()).append('=').append(entry.getValue());
            }
            return sb.toString();
        }
        Map<String, Property> merged = LinkedHashMap.newLinkedHashMap(client.size() + gateway.size());
        for (Property p : client) {
            merged.put(normalizedName(p.name()), p);
        }
        for (Map.Entry<String, String> entry : gateway.entrySet()) {
            String name = entry.getKey();
            String value = entry.getValue();
            String key = normalizedName(name);
            Property existing = merged.get(key);
            String chosen = existing != null && isLowerLimit(key, existing.rawValue(), value) ? existing.rawValue() : value;
            merged.put(key, new Property(name, chosen));
        }
        StringBuilder sb = new StringBuilder(merged.size() * 32);
        for (Property p : merged.values()) {
            if (!sb.isEmpty()) {
                sb.append(',');
            }
            sb.append(p.name()).append('=').append(p.rawValue());
        }
        return sb.toString();
    }

    private static boolean isLowerLimit(String name, String clientRawValue, String gatewayValue)
    {
        String clientValue = decode(clientRawValue);
        try {
            if (DURATION_PROPERTY.equals(name)) {
                return Duration.valueOf(clientValue).compareTo(Duration.valueOf(gatewayValue)) < 0;
            }
            if (DATA_SIZE_PROPERTIES.contains(name)) {
                return DataSize.valueOf(clientValue).compareTo(DataSize.valueOf(gatewayValue)) < 0;
            }
        }
        catch (IllegalArgumentException e) {
            throw new InvalidSessionException("会话属性 " + name + " 的取值无法识别：" + clientValue);
        }
        return false;
    }

    private static String normalizedName(String name)
    {
        return decode(name).toLowerCase(Locale.ENGLISH);
    }

    // Trino URL-decodes session values; a malformed escape is kept as written
    private static String decode(String text)
    {
        if (text.indexOf('%') < 0 && text.indexOf('+') < 0) {
            return text.trim();
        }
        try {
            return URLDecoder.decode(text, StandardCharsets.UTF_8).trim();
        }
        catch (IllegalArgumentException e) {
            return text.trim();
        }
    }
}
