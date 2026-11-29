package com.book.assistant;

import java.util.List;
import java.util.Map;
import static com.book.assistant.AssistantModels.*;

/** New providers implement this boundary; provider payloads never become executable handlers. */
public interface AssistantProviderAdapter {
    String key();
    void validate(ModelConfig model);
    Decision next(ModelConfig model, List<Action> actions, String request, Map<String,Object> context,
            List<Map<String,Object>> observations);
    Map<String,Object> verify(ModelConfig model);
}
