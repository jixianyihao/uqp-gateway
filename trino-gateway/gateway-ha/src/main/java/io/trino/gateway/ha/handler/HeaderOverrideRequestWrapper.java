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
package io.trino.gateway.ha.handler;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;

import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

public class HeaderOverrideRequestWrapper
        extends HttpServletRequestWrapper
{
    private final Map<String, String> customHeaders;
    private final Set<String> removedHeaders;

    public HeaderOverrideRequestWrapper(HttpServletRequest request, Map<String, String> customHeaders)
    {
        this(request, customHeaders, Set.of());
    }

    public HeaderOverrideRequestWrapper(HttpServletRequest request, Map<String, String> customHeaders, Set<String> removedHeaders)
    {
        super(request);
        this.customHeaders = new LinkedHashMap<>();
        customHeaders.forEach((name, value) -> this.customHeaders.put(normalize(name), value));
        this.removedHeaders = new LinkedHashSet<>();
        removedHeaders.forEach(name -> this.removedHeaders.add(normalize(name)));
    }

    @Override
    public String getHeader(String name)
    {
        String normalizedName = normalize(name);
        if (customHeaders.containsKey(normalizedName)) {
            return customHeaders.get(normalizedName);
        }
        if (removedHeaders.contains(normalizedName)) {
            return null;
        }
        return super.getHeader(name);
    }

    @Override
    public Enumeration<String> getHeaders(String name)
    {
        String normalizedName = normalize(name);
        if (customHeaders.containsKey(normalizedName)) {
            return Collections.enumeration(List.of(customHeaders.get(normalizedName)));
        }
        if (removedHeaders.contains(normalizedName)) {
            return Collections.emptyEnumeration();
        }
        return super.getHeaders(name);
    }

    @Override
    public Enumeration<String> getHeaderNames()
    {
        return Collections.enumeration(
                Stream.concat(
                                Collections.list(super.getHeaderNames()).stream()
                                        .filter(name -> {
                                            String normalized = normalize(name);
                                            return !customHeaders.containsKey(normalized) && !removedHeaders.contains(normalized);
                                        }),
                                customHeaders.keySet().stream())
                        .distinct()
                        .toList());
    }

    private static String normalize(String name)
    {
        return name.toLowerCase(Locale.ROOT);
    }
}
