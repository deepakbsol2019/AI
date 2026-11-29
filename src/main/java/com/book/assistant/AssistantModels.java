package com.book.assistant;

import java.util.List;
import java.util.Map;

/** Provider-neutral contracts. Result/choice fields are transient HTTP/runtime values only. */
public final class AssistantModels {
    private AssistantModels() { }
    public record ModelConfig(long id, String configKey, String provider, String adapterKey,
            String modelName, String baseUrl, String secretRef, String toolMode,
            Map<String,Object> capabilities, Map<String,Object> options, boolean enabled) {
        public ModelConfig { capabilities = capabilities == null ? Map.of() : new java.util.LinkedHashMap<>(capabilities); options = options == null ? Map.of() : new java.util.LinkedHashMap<>(options); }
        @Override public String toString() { return "Assistant model configuration [settings redacted]"; }
    }
    public record ModelInput(String provider, String adapterKey, String modelName, String baseUrl,
            String secretRef, String toolMode, Map<String,Object> options, Boolean enabled) {
        @Override public String toString() { return "Assistant model input [settings redacted]"; }
    }
    public record Action(String actionKey, int version, String description, Map<String,Object> inputSchema,
            String executor, String handlerKey, String permissionKey, boolean enabled) { }
    public record ActionInput(String description, Map<String,Object> inputSchema, String executor,
            String handlerKey, String permissionKey, Boolean enabled) {
        @Override public String toString() { return "Assistant action definition input [redacted]"; }
    }
    public record CreateRun(String requestKey, String message, Map<String,Object> uiContext) {
        @Override public String toString() { return "Assistant request [redacted]"; }
    }
    public record ContinueRun(String message, Long bookId) {
        @Override public String toString() { return "Assistant clarification [redacted]"; }
    }
    public record StepIdentity(String actionKey, int actionVersion) { }
    public record Acknowledgment(String actionKey, int actionVersion, String status) { }
    public record VerifyInput(Boolean enable) { }
    public record Run(long id, String requestKey, long userId, long tenantId, long modelConfigId,
            Map<String,Object> modelSnapshot, String userRequest, Map<String,Object> uiContext, String status) { }
    public record Step(long id, long runId, int stepNo, String actionKey, int actionVersion,
            String executor, Map<String,Object> arguments, String providerCallId, String status) { }
    public record History(long stepId, int actionOrder, String actionLabel, Map<String,Object> actionInput) { }
    public record BookChoice(long bookId, String bookName) { }
    /** Memory-only execution updates; never stored as assistant history or action output. */
    public record Progress(int sequence, String code, String message) {
        @Override public String toString() { return "Assistant progress " + sequence + " [" + code + ", content redacted]"; }
    }
    public record RunView(long id, String requestKey, String status, String message, List<Step> steps,
            List<History> history, List<BookChoice> choices, List<BookChoice> results,
            boolean processing, List<Progress> progress) {
        public RunView(long id, String requestKey, String status, String message, List<Step> steps,
                List<History> history, List<BookChoice> choices, List<BookChoice> results) {
            this(id, requestKey, status, message, steps, history, choices, results, false, List.of());
        }
        @Override public String toString() { return "Assistant run " + id + " [" + status + ", content redacted]"; }
    }
    public record BookView(Long bookId, String bookName, String bookType, String authorName, String bookDetails,
            int totalPages, Long bookUploadId, java.time.Instant createdAt, java.time.Instant updatedAt,
            com.book.dto.BookSearchResponse.AuthorResult authorDetails, int topicCount,
            List<com.book.dto.BookSearchResponse.TopicResult> topics) {
        public static BookView from(com.book.dto.BookSearchResponse.BookResult book) { return new BookView(book.bookId(), book.bookName(), book.bookType(), book.authorName(), book.bookDetails(), book.totalPages(), book.bookUploadId(), book.createdAt(), book.updatedAt(), book.authorDetails(), book.topicCount(), book.topics()); }
        @Override public String toString() { return "Assistant book response [content redacted]"; }
    }
    public record Capabilities(boolean available, boolean manage, List<Action> actions) { }
    public record Call(String actionKey, int version, Map<String,Object> arguments, String providerCallId) { }
    public record Decision(Call action, String question, boolean done) { }
    public record Creation(Run run, boolean created) { }
}
