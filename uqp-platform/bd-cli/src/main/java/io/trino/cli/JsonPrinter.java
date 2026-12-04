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
package io.trino.cli;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonFactoryBuilder;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.google.common.collect.ImmutableList;
import io.trino.client.Row;
import org.gaul.modernizer_maven_annotations.SuppressModernizer;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.trino.cli.FormatUtils.formatHexDump;
import static java.util.Objects.requireNonNull;

public class JsonPrinter
        implements OutputPrinter
{
    private static final JsonFactory JSON = jsonFactory();
    private final List<String> fieldNames;
    private final Writer writer;

    public JsonPrinter(List<String> fieldNames, Writer writer)
    {
        this.fieldNames = distinctFieldNames(requireNonNull(fieldNames, "fieldNames is null"));
        this.writer = requireNonNull(writer, "writer is null");
    }

    @Override
    public void printRows(List<List<?>> rows, boolean complete)
            throws IOException
    {
        try (JsonGenerator jsonGenerator = JSON.createGenerator(writer)) {
            jsonGenerator.setRootValueSeparator(null);
            for (List<?> row : rows) {
                jsonGenerator.writeStartObject();
                for (int position = 0; position < row.size(); position++) {
                    String columnName = fieldNames.get(position);
                    jsonGenerator.writeFieldName(columnName);
                    writeValue(jsonGenerator, row.get(position));
                }
                jsonGenerator.writeEndObject();
                jsonGenerator.writeRaw('\n');
                jsonGenerator.flush();
            }
        }
    }

    @Override
    public void finish()
            throws IOException
    {
        writer.flush();
    }

    private static List<String> distinctFieldNames(List<String> names)
    {
        Set<String> original = new HashSet<>(names);
        if (original.size() == names.size()) {
            return ImmutableList.copyOf(names);
        }
        Set<String> used = new HashSet<>();
        Map<String, Integer> nextSuffix = new HashMap<>();
        List<String> result = new ArrayList<>(names.size());
        for (String name : names) {
            String candidate = name;
            if (!used.add(name)) {
                int suffix = nextSuffix.getOrDefault(name, 2);
                do {
                    candidate = name + "_" + suffix++;
                }
                while (!original.add(candidate));
                nextSuffix.put(name, suffix);
            }
            result.add(candidate);
        }
        return ImmutableList.copyOf(result);
    }

    private static void writeValue(JsonGenerator json, Object value)
            throws IOException
    {
        if (value instanceof byte[]) {
            json.writeString(formatHexDump((byte[]) value));
        }
        else if (value instanceof List<?>) {
            json.writeStartArray();
            for (Object element : (List<?>) value) {
                writeValue(json, element);
            }
            json.writeEndArray();
        }
        else if (value instanceof Row) {
            // Trino wire rows are ordered; unnamed and duplicate fields retain their positions.
            json.writeStartArray();
            for (var field : ((Row) value).getFields()) {
                writeValue(json, field.getValue());
            }
            json.writeEndArray();
        }
        else if (value instanceof Map<?, ?>) {
            Map<?, ?> map = (Map<?, ?>) value;
            boolean compositeKeys = map.keySet().stream().anyMatch(key -> key instanceof List<?> || key instanceof Row || key instanceof Map<?, ?>);
            if (compositeKeys) {
                json.writeStartArray();
                for (var entry : map.entrySet()) {
                    json.writeStartArray();
                    writeValue(json, entry.getKey());
                    writeValue(json, entry.getValue());
                    json.writeEndArray();
                }
                json.writeEndArray();
            }
            else {
                json.writeStartObject();
                for (var entry : map.entrySet()) {
                    Object key = entry.getKey();
                    json.writeFieldName(key instanceof byte[] ? formatHexDump((byte[]) key) : String.valueOf(key));
                    writeValue(json, entry.getValue());
                }
                json.writeEndObject();
            }
        }
        else {
            json.writeObject(value);
        }
    }

    @SuppressModernizer
    // JsonFactoryBuilder usage is intentional as we don't want to bring additional dependency on plugin-toolkit module
    private static JsonFactory jsonFactory()
    {
        return new JsonFactoryBuilder()
                .streamReadConstraints(StreamReadConstraints.builder()
                        .maxNumberLength(Integer.MAX_VALUE)
                        .maxNestingDepth(Integer.MAX_VALUE)
                        .maxStringLength(Integer.MAX_VALUE)
                        .build())
                .build()
                .configure(JsonGenerator.Feature.AUTO_CLOSE_TARGET, false);
    }
}
