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
package io.trino.gateway.proxyserver.extension;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import java.io.IOException;
import java.util.Optional;

/**
 * Inspects only the leading bytes (typically <= 4KB) of a Trino QueryResults JSON stream
 * to determine whether {@code nextUri} is present without buffering the full response body.
 */
public final class TrinoPaginationHeadPeeker
{
    public static final int HEAD_PEEK_BYTES = 4096;
    private static final JsonFactory JSON_FACTORY = new JsonFactory();

    private TrinoPaginationHeadPeeker() {}

    /**
     * @return {@code Optional.of(true)} if a non-blank {@code nextUri} is present;
     *         {@code Optional.of(false)} if a post-{@code nextUri} top-level field ({@code columns},
     *         {@code data}, {@code stats}, {@code error}) or object end is reached without {@code nextUri};
     *         {@code Optional.empty()} if the prefix was truncated before determination.
     */
    public static Optional<Boolean> peekHasNextUri(byte[] headBytes, int length)
    {
        if (headBytes == null || length <= 0) {
            return Optional.empty();
        }
        try (JsonParser parser = JSON_FACTORY.createParser(headBytes, 0, length)) {
            JsonToken first = parser.nextToken();
            if (first != JsonToken.START_OBJECT) {
                return Optional.empty();
            }
            while (true) {
                JsonToken token = parser.nextToken();
                if (token == null) {
                    return Optional.empty();
                }
                if (token == JsonToken.END_OBJECT) {
                    return Optional.of(false);
                }
                if (token != JsonToken.FIELD_NAME) {
                    return Optional.empty();
                }
                String fieldName = parser.currentName();
                JsonToken valueToken = parser.nextToken();
                if (valueToken == null) {
                    return Optional.empty();
                }
                if ("nextUri".equals(fieldName)) {
                    if (valueToken == JsonToken.VALUE_STRING) {
                        String val = parser.getText();
                        return Optional.of(val != null && !val.isBlank());
                    }
                    if (valueToken == JsonToken.VALUE_NULL) {
                        return Optional.of(false);
                    }
                    return Optional.empty();
                }
                if ("columns".equals(fieldName)
                        || "data".equals(fieldName)
                        || "stats".equals(fieldName)
                        || "error".equals(fieldName)) {
                    return Optional.of(false);
                }
                if (valueToken == JsonToken.START_OBJECT || valueToken == JsonToken.START_ARRAY) {
                    parser.skipChildren();
                }
            }
        }
        catch (IOException _) {
            // Truncated JSON inside the 4KB prefix before nextUri or post-nextUri fields appeared
            return Optional.empty();
        }
    }
}
