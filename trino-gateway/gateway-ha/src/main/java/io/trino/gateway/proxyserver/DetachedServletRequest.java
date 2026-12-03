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
package io.trino.gateway.proxyserver;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A copy of a request's method, URI, headers and attributes, taken while the request is active. Interceptor callbacks
 * get it because they may run after the response completed, when the container may already reuse the request object.
 * Only the copied parts may be used then.
 */
final class DetachedServletRequest
        extends HttpServletRequestWrapper
{
    private final String method;
    private final String requestUri;
    private final String queryString;
    private final String remoteAddr;
    private final Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private final Map<String, Object> attributes = new ConcurrentHashMap<>();

    DetachedServletRequest(HttpServletRequest request)
    {
        super(request);
        this.method = request.getMethod();
        this.requestUri = request.getRequestURI();
        this.queryString = request.getQueryString();
        this.remoteAddr = request.getRemoteAddr();
        for (String name : list(request.getHeaderNames())) {
            List<String> values = new ArrayList<>();
            for (String value : list(request.getHeaders(name))) {
                if (value != null) {
                    values.add(value);
                }
            }
            headers.merge(name, List.copyOf(values), (a, b) -> {
                List<String> merged = new ArrayList<>(a);
                merged.addAll(b);
                return List.copyOf(merged);
            });
        }
        for (String name : list(request.getAttributeNames())) {
            Object value = request.getAttribute(name);
            if (value != null) {
                attributes.put(name, value);
            }
        }
    }

    static HttpServletRequest of(HttpServletRequest request)
    {
        return request instanceof DetachedServletRequest ? request : new DetachedServletRequest(request);
    }

    @Override
    public String getMethod()
    {
        return method;
    }

    @Override
    public String getRequestURI()
    {
        return requestUri;
    }

    @Override
    public String getQueryString()
    {
        return queryString;
    }

    @Override
    public String getRemoteAddr()
    {
        return remoteAddr;
    }

    @Override
    public String getHeader(String name)
    {
        List<String> values = headers.get(name);
        return values == null || values.isEmpty() ? null : values.getFirst();
    }

    @Override
    public Enumeration<String> getHeaders(String name)
    {
        return Collections.enumeration(headers.getOrDefault(name, List.of()));
    }

    @Override
    public Enumeration<String> getHeaderNames()
    {
        return Collections.enumeration(List.copyOf(headers.keySet()));
    }

    @Override
    public Object getAttribute(String name)
    {
        return attributes.get(name);
    }

    @Override
    public Enumeration<String> getAttributeNames()
    {
        return Collections.enumeration(List.copyOf(attributes.keySet()));
    }

    @Override
    public void setAttribute(String name, Object value)
    {
        if (value == null) {
            attributes.remove(name);
        }
        else {
            attributes.put(name, value);
        }
    }

    @Override
    public void removeAttribute(String name)
    {
        attributes.remove(name);
    }

    private static <T> List<T> list(Enumeration<T> values)
    {
        return values == null ? List.of() : Collections.list(values);
    }
}
