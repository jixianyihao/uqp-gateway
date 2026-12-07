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
        if (customHeaders.isEmpty()) {
            this.customHeaders = Map.of();
        }
        else {
            Map<String, String> normalized = LinkedHashMap.newLinkedHashMap(customHeaders.size());
            customHeaders.forEach((name, value) -> normalized.put(normalize(name), value));
            this.customHeaders = normalized;
        }
        if (removedHeaders.isEmpty()) {
            this.removedHeaders = Set.of();
        }
        else {
            Set<String> normalized = LinkedHashSet.newLinkedHashSet(removedHeaders.size());
            removedHeaders.forEach(name -> normalized.add(normalize(name)));
            this.removedHeaders = normalized;
        }
    }

    @Override
    public String getHeader(String name)
    {
        if (customHeaders.isEmpty() && removedHeaders.isEmpty()) {
            return super.getHeader(name);
        }
        String normalizedName = normalize(name);
        if (!customHeaders.isEmpty() && customHeaders.containsKey(normalizedName)) {
            return customHeaders.get(normalizedName);
        }
        if (!removedHeaders.isEmpty() && removedHeaders.contains(normalizedName)) {
            return null;
        }
        return super.getHeader(name);
    }

    @Override
    public Enumeration<String> getHeaders(String name)
    {
        if (customHeaders.isEmpty() && removedHeaders.isEmpty()) {
            return super.getHeaders(name);
        }
        String normalizedName = normalize(name);
        if (!customHeaders.isEmpty() && customHeaders.containsKey(normalizedName)) {
            return Collections.enumeration(List.of(customHeaders.get(normalizedName)));
        }
        if (!removedHeaders.isEmpty() && removedHeaders.contains(normalizedName)) {
            return Collections.emptyEnumeration();
        }
        return super.getHeaders(name);
    }

    @Override
    public Enumeration<String> getHeaderNames()
    {
        if (customHeaders.isEmpty() && removedHeaders.isEmpty()) {
            return super.getHeaderNames();
        }
        Set<String> names = new LinkedHashSet<>();
        Enumeration<String> parent = super.getHeaderNames();
        if (parent != null) {
            while (parent.hasMoreElements()) {
                String name = parent.nextElement();
                String normalized = normalize(name);
                if (!customHeaders.containsKey(normalized) && !removedHeaders.contains(normalized)) {
                    names.add(name);
                }
            }
        }
        names.addAll(customHeaders.keySet());
        return Collections.enumeration(names);
    }

    private static String normalize(String name)
    {
        return name.toLowerCase(Locale.ROOT);
    }
}
