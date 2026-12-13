package io.uqp.workspace;

import java.util.LinkedHashMap;
import java.util.Map;

public final class WorkspaceApiException
        extends RuntimeException
{
    private final int status;
    private final String code;
    private final Map<String, Object> extra;

    public WorkspaceApiException(int status, String code, String message)
    {
        this(status, code, message, Map.of());
    }

    public WorkspaceApiException(int status, String code, String message, Map<String, Object> extra)
    {
        super(message);
        this.status = status;
        this.code = code;
        this.extra = extra == null ? Map.of() : Map.copyOf(extra);
    }

    public static WorkspaceApiException badRequest(String code, String message)
    {
        return new WorkspaceApiException(400, code, message);
    }

    public static WorkspaceApiException unauthorized(String code, String message)
    {
        return new WorkspaceApiException(401, code, message);
    }

    public static WorkspaceApiException forbidden(String code, String message)
    {
        return new WorkspaceApiException(403, code, message);
    }

    public static WorkspaceApiException notFound(String message)
    {
        return new WorkspaceApiException(404, "NOT_FOUND", message);
    }

    public int status()
    {
        return status;
    }

    public String code()
    {
        return code;
    }

    public Map<String, Object> body()
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("message", getMessage());
        m.putAll(extra);
        return m;
    }
}
