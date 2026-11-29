package com.book.assistant;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Retains the application's configured restricted-input safeguard at the new entry boundary. */
@Component
public class AssistantInputPolicy {
    private final List<String> restricted;
    public AssistantInputPolicy(@Value("${app.ai.restricted-keywords:malware,phishing}") String keywords) {
        this.restricted = Arrays.stream(keywords.split(",")).map(String::strip).filter(value -> !value.isEmpty()).map(value -> value.toLowerCase(Locale.ROOT)).toList();
    }
    public void check(String input) {
        if (input == null) return;
        String normalized = input.toLowerCase(Locale.ROOT);
        if (restricted.stream().anyMatch(normalized::contains)) throw AssistantSchema.invalid("This request contains a restricted term configured by the application. Rephrase the request without that content.");
    }
}
