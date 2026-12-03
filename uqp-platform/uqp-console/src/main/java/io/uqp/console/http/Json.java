package io.uqp.console.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/**
 * The one JSON mapper of the console. Instants are written as ISO-8601 strings ending in {@code Z}.
 */
public final class Json
{
    public static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private Json() {}

    public static String write(Object value)
    {
        try {
            return MAPPER.writeValueAsString(value);
        }
        catch (JsonProcessingException e) {
            throw new IllegalStateException("JSON serialization failed", e);
        }
    }

    public static byte[] bytes(Object value)
    {
        try {
            return MAPPER.writeValueAsBytes(value);
        }
        catch (JsonProcessingException e) {
            throw new IllegalStateException("JSON serialization failed", e);
        }
    }

    /** Parses JSON text; returns null when the text is blank or not valid JSON. */
    public static JsonNode tryParse(String text)
    {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readTree(text);
        }
        catch (JsonProcessingException e) {
            return null;
        }
    }

    /** Parsed JSON when the text is JSON, otherwise the text itself (used to keep upstream answers readable). */
    public static Object parseOrText(String text)
    {
        JsonNode node = tryParse(text);
        return node != null ? node : text;
    }
}
