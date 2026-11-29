package com.book.assistant;

import java.math.BigDecimal;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Deliberately bounded JSON-Schema dialect. Unsupported contracts cannot be enabled. */
@Component
public class AssistantSchema {
    private static final Set<String> KEYS = Set.of("$schema", "title", "description", "type", "properties", "required",
            "additionalProperties", "minimum", "maximum", "minLength", "maxLength", "enum", "items", "minItems", "maxItems");
    public void definition(Map<String,Object> schema) {
        if (schema == null || !"object".equals(schema.get("type"))) throw invalid("An object JSON Schema is required.");
        checkDefinition(schema, 0);
    }
    public void validate(Map<String,Object> schema, Map<String,Object> arguments) {
        definition(schema);
        checkValue(schema, arguments, "$", 0);
    }
    private void checkDefinition(Map<String,Object> schema, int depth) {
        if (depth > 8 || !KEYS.containsAll(schema.keySet())) throw invalid("Unsupported JSON Schema contract.");
        String type = Objects.toString(schema.get("type"), "");
        if (!Set.of("object", "string", "integer", "number", "boolean", "array", "null").contains(type)) throw invalid("Every schema node requires a supported type.");
        if ("object".equals(type)) {
            if (!Boolean.FALSE.equals(schema.get("additionalProperties"))) throw invalid("Object contracts must reject additional properties.");
            Map<String,Object> properties = map(schema.getOrDefault("properties", Map.of()));
            if (properties.size() > 20) throw invalid("Too many schema properties.");
            for (var entry : properties.entrySet()) checkDefinition(map(entry.getValue()), depth + 1);
            for (Object required : list(schema.getOrDefault("required", List.of())))
                if (!(required instanceof String name) || !properties.containsKey(name)) throw invalid("Invalid required schema property.");
        }
        if ("array".equals(type)) checkDefinition(map(schema.get("items")), depth + 1);
        for (String key : List.of("minimum", "maximum", "minLength", "maxLength", "minItems", "maxItems"))
            if (schema.containsKey(key) && !(schema.get(key) instanceof Number)) throw invalid("Invalid schema bound.");
        if (schema.containsKey("enum") && list(schema.get("enum")).isEmpty()) throw invalid("Empty schema enumeration.");
    }
    private void checkValue(Map<String,Object> schema, Object value, String path, int depth) {
        if (depth > 8) throw invalid("Action input is too deeply nested.");
        String type = schema.get("type").toString();
        boolean valid = switch (type) {
            case "object" -> value instanceof Map<?,?>;
            case "string" -> value instanceof String;
            case "integer" -> integral(value);
            case "number" -> value instanceof Number;
            case "boolean" -> value instanceof Boolean;
            case "array" -> value instanceof List<?>;
            case "null" -> value == null;
            default -> false;
        };
        if (!valid) throw invalid("Action input has the wrong type at " + path + ".");
        if (schema.containsKey("enum") && !list(schema.get("enum")).contains(value)) throw invalid("Action input is not an allowed value.");
        if (value instanceof Map<?,?>) {
            Map<String,Object> object = map(value), properties = map(schema.getOrDefault("properties", Map.of()));
            if (!properties.keySet().containsAll(object.keySet())) throw invalid("Unexpected action argument.");
            if (!object.keySet().containsAll(list(schema.getOrDefault("required", List.of())))) throw invalid("A required action argument is missing.");
            for (var entry : object.entrySet()) checkValue(map(properties.get(entry.getKey())), entry.getValue(), path + "." + entry.getKey(), depth + 1);
        } else if (value instanceof String string) {
            bound(schema, "minLength", string.length(), true); bound(schema, "maxLength", string.length(), false);
        } else if (value instanceof Number number) {
            BigDecimal decimal;
            try { decimal = new BigDecimal(number.toString()); } catch (NumberFormatException failure) { throw invalid("Action number is not finite."); }
            if (schema.get("minimum") instanceof Number min && decimal.compareTo(new BigDecimal(min.toString())) < 0) throw invalid("Action number is below its minimum.");
            if (schema.get("maximum") instanceof Number max && decimal.compareTo(new BigDecimal(max.toString())) > 0) throw invalid("Action number is above its maximum.");
        } else if (value instanceof List<?> values) {
            bound(schema, "minItems", values.size(), true); bound(schema, "maxItems", values.size(), false);
            if (values.size() > 100) throw invalid("Too many action items.");
            for (Object item : values) checkValue(map(schema.get("items")), item, path + "[]", depth + 1);
        }
    }
    private void bound(Map<String,Object> schema, String key, int size, boolean minimum) {
        if (schema.get(key) instanceof Number bound && (minimum ? size < bound.intValue() : size > bound.intValue())) throw invalid("Action input violates " + key + ".");
    }
    private boolean integral(Object value) {
        if (!(value instanceof Number number)) return false;
        try { return new BigDecimal(number.toString()).stripTrailingZeros().scale() <= 0; }
        catch (NumberFormatException invalid) { return false; }
    }
    @SuppressWarnings("unchecked") private static Map<String,Object> map(Object value) {
        if (!(value instanceof Map<?,?>)) throw invalid("Invalid JSON Schema object."); return (Map<String,Object>) value;
    }
    private static List<?> list(Object value) { if (!(value instanceof List<?> list)) throw invalid("Invalid JSON Schema array."); return list; }
    static ResponseStatusException invalid(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
}
