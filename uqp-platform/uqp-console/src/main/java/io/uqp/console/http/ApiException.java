package io.uqp.console.http;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * An error answer of the management API: HTTP status plus {@code {"code", "message", "field"?, ...details}}.
 * Messages are plain Chinese and say what happened and how to fix it.
 */
public final class ApiException
        extends RuntimeException
{
    private final int status;
    private final String code;
    private final String field;
    private final Map<String, Object> details;

    public ApiException(int status, String code, String message)
    {
        this(status, code, message, null, Map.of());
    }

    public ApiException(int status, String code, String message, String field, Map<String, Object> details)
    {
        super(message, null, false, false);
        this.status = status;
        this.code = code;
        this.field = field;
        this.details = details == null ? Map.of() : details;
    }

    public static ApiException badRequest(String message)
    {
        return new ApiException(400, "BAD_REQUEST", message);
    }

    public static ApiException invalid(String field, String message)
    {
        return new ApiException(400, "VALIDATION_FAILED", message, field, Map.of());
    }

    public static ApiException notFound(String message)
    {
        return new ApiException(404, "NOT_FOUND", message);
    }

    public static ApiException conflict(String code, String message)
    {
        return new ApiException(409, code, message);
    }

    public static ApiException forbidden(String code, String message)
    {
        return new ApiException(403, code, message);
    }

    public static ApiException unauthorized(String code, String message)
    {
        return new ApiException(401, code, message);
    }

    public int status()
    {
        return status;
    }

    public String code()
    {
        return code;
    }

    public String field()
    {
        return field;
    }

    public Map<String, Object> body()
    {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", getMessage());
        if (field != null) {
            body.put("field", field);
        }
        details.forEach(body::putIfAbsent);
        return body;
    }

    public Response toResponse()
    {
        return Response.json(status, body()).errorCode(code);
    }
}
