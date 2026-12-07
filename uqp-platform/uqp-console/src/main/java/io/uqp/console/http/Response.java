package io.uqp.console.http;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a handler sends back when a plain 200 JSON object is not enough (other status, headers, raw bytes).
 */
public final class Response
{
    public static final String JSON = "application/json; charset=utf-8";

    private final int status;
    private final String contentType;
    private final byte[] body;
    private final Map<String, List<String>> headers = new LinkedHashMap<>();
    private String errorCode;

    public Response(int status, String contentType, byte[] body)
    {
        this.status = status;
        this.contentType = contentType;
        this.body = body;
    }

    public static Response json(int status, Object value)
    {
        return new Response(status, JSON, Json.bytes(value));
    }

    public static Response text(int status, String contentType, String text)
    {
        return new Response(status, contentType, (text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
    }

    /** JSON text produced elsewhere (for example an upstream answer passed through unchanged). */
    public static Response rawJson(int status, String json)
    {
        Response response = new Response(status, JSON, (json == null ? "" : json).getBytes(StandardCharsets.UTF_8));
        if (status >= 400) {
            JsonNode parsed = Json.tryParse(json);
            if (parsed != null && parsed.hasNonNull("code")) {
                response.errorCode(parsed.get("code").asText());
            }
        }
        return response;
    }

    public static Response noContent()
    {
        return new Response(204, null, null);
    }

    public static Response redirect(String location)
    {
        return new Response(302, null, null).header("Location", location);
    }

    public Response header(String name, String value)
    {
        headers.computeIfAbsent(name, _ -> new ArrayList<>()).add(value);
        return this;
    }

    /** The error code to put in the log line for a 4xx/5xx answer. */
    public Response errorCode(String code)
    {
        this.errorCode = code;
        return this;
    }

    public int status()
    {
        return status;
    }

    public String contentType()
    {
        return contentType;
    }

    public byte[] body()
    {
        return body;
    }

    public Map<String, List<String>> headers()
    {
        return headers;
    }

    public String errorCode()
    {
        return errorCode;
    }
}
