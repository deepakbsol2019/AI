package com.book.assistant;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

final class AssistantJson {
    static final JsonMapper MAPPER = JsonMapper.builder().enable(tools.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    private AssistantJson() { }
    static String write(Object value) { return MAPPER.writeValueAsString(value); }
    @SuppressWarnings("unchecked") static Map<String,Object> object(Object value) {
        if (value == null) return new LinkedHashMap<>();
        if (value instanceof Map<?,?> map) return new LinkedHashMap<>((Map<String,Object>) map);
        String source = value instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : value.toString();
        return new LinkedHashMap<>(MAPPER.readValue(source, Map.class));
    }
    static long number(Map<String,Object> row, String name) { return ((Number) row.get(name)).longValue(); }
}
