package com.book.assistant;

import static org.assertj.core.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class AssistantSchemaTests {
    final AssistantSchema schemas = new AssistantSchema();
    final Map<String,Object> schema = Map.of("type", "object", "properties", Map.of("bookId", Map.of("type", "integer", "minimum", 1)), "required", List.of("bookId"), "additionalProperties", false);
    @Test void validatesRequiredTypedBoundedInputsAndRejectsUnknownArguments() {
        assertThatCode(() -> schemas.validate(schema, Map.of("bookId", 7))).doesNotThrowAnyException();
        for (Map<String,Object> input : List.<Map<String,Object>>of(Map.of(), Map.of("bookId", "7"), Map.of("bookId", 0), Map.of("bookId", 1.5), Map.of("bookId", 7, "tenantId", 99))) assertThatThrownBy(() -> schemas.validate(schema, input)).isInstanceOf(ResponseStatusException.class);
    }
    @Test void providerAndSnapshotJsonHasStableMapOrderingAcrossMapImplementations() {
        var first = new LinkedHashMap<String,Object>(); first.put("z", 1); first.put("a", Map.of("y", 2, "b", 3));
        var second = new LinkedHashMap<String,Object>(); second.put("a", Map.of("b", 3, "y", 2)); second.put("z", 1);
        assertThat(AssistantJson.write(first)).isEqualTo(AssistantJson.write(second)).startsWith("{\"a\":");
    }
    @Test void unsupportedSchemaFeaturesCannotSilentlyBypassValidation() {
        var unsupported = new HashMap<String,Object>(schema); unsupported.put("oneOf", List.of(Map.of()));
        assertThatThrownBy(() -> schemas.definition(unsupported)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> schemas.definition(Map.of("type", "object", "additionalProperties", true))).isInstanceOf(ResponseStatusException.class);
    }
}
