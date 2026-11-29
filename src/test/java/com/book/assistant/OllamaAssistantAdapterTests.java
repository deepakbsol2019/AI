package com.book.assistant;

import static com.book.assistant.AssistantModels.*;
import static org.assertj.core.api.Assertions.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;

/** Real adapter serialization and HTTP parsing against a disposable loopback provider. */
class OllamaAssistantAdapterTests {
    HttpServer server;
    String endpoint;
    OllamaAssistantAdapter adapter;
    AssistantProviderRegistry registry;
    AtomicReference<Map<String,Object>> request = new AtomicReference<>();
    AtomicReference<String> response = new AtomicReference<>();
    AtomicInteger calls = new AtomicInteger();
    @BeforeEach void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/chat", exchange -> {
            request.set(AssistantJson.object(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8))); calls.incrementAndGet();
            byte[] bytes = response.get().getBytes(StandardCharsets.UTF_8); exchange.getResponseHeaders().add("Content-Type", "application/json"); exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start(); endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        adapter = new OllamaAssistantAdapter(new MockEnvironment()); registry = new AssistantProviderRegistry(List.of(adapter));
    }
    @AfterEach void close() { server.stop(0); }
    ModelConfig config(String mode) { return new ModelConfig(1, "default", "ollama", "ollama", "qwen2.5:7b", endpoint, null, mode, Map.of(), Map.of(), false); }
    void structured(Object content) { response.set(AssistantJson.write(Map.of("message", Map.of("content", AssistantJson.write(content))))); }
    Action home() { return new Action("OPEN_HOME", 1, "Open Home", Map.of("type", "object", "properties", Map.of(), "additionalProperties", false), "FRONTEND", "frontend.home", "ASSISTANT.OPEN_HOME", true); }
    void fails(Runnable action) { assertThatThrownBy(action::run).isInstanceOf(ResponseStatusException.class); }

    @Test void structuredVerificationRequiresAnActualValidActionDecision() {
        structured(Map.of("actionKey", "OPEN_HOME", "version", 1, "arguments", Map.of()));
        Map<String,Object> capabilities = registry.adapter(config("STRUCTURED_JSON")).verify(config("STRUCTURED_JSON"));
        assertThat(capabilities).containsEntry("verified", true).containsEntry("toolMode", "STRUCTURED_JSON").containsEntry("settingsFingerprint", AssistantProviderRegistry.fingerprint(config("STRUCTURED_JSON")));
        assertThat(request.get()).containsEntry("stream", false).containsEntry("format", "json").containsEntry("model", "qwen2.5:7b"); assertThat(request.get()).doesNotContainKey("tools");
        assertThat(calls.get()).isEqualTo(1);
    }
    @Test void aTagsPingOrPlainGreetingIsNotSufficientVerification() {
        structured(Map.of("done", true)); fails(() -> adapter.verify(config("STRUCTURED_JSON")));
        structured(Map.of("actionKey", "SHOW_TOPICS", "version", 1, "arguments", Map.of("bookId", 7))); fails(() -> adapter.verify(config("STRUCTURED_JSON")));
    }
    @Test void nativeVerificationRequiresTheNativeProtocolInsteadOfAssumingModelSupport() {
        structured(Map.of("actionKey", "OPEN_HOME", "version", 1, "arguments", Map.of())); fails(() -> adapter.verify(config("NATIVE_TOOLS")));
        assertThat(request.get()).containsKey("tools").doesNotContainKey("format");
    }
    @Test void nativeToolCallsTranslateIntoTheProviderNeutralActionContract() {
        response.set(AssistantJson.write(Map.of("message", Map.of("tool_calls", List.of(Map.of("id", "native-1", "function", Map.of("name", "OPEN_HOME_V1", "arguments", Map.of())))))));
        Decision decision = adapter.next(config("NATIVE_TOOLS"), List.of(home()), "Open Home", Map.of(), List.of());
        assertThat(decision.action().actionKey()).isEqualTo("OPEN_HOME"); assertThat(decision.action().version()).isEqualTo(1); assertThat(decision.action().arguments()).isEmpty(); assertThat(decision.action().providerCallId()).isEqualTo("native-1");
        assertThat(adapter.verify(config("NATIVE_TOOLS"))).containsEntry("verified", true);
    }
    @Test void unknownNativeFunctionsAndMultipleSuggestionsAreNeverDispatched() {
        response.set(AssistantJson.write(Map.of("message", Map.of("tool_calls", List.of(Map.of("function", Map.of("name", "arbitrarySql", "arguments", Map.of())))))));
        fails(() -> adapter.next(config("NATIVE_TOOLS"), List.of(home()), "Open Home", Map.of(), List.of()));
        response.set(AssistantJson.write(Map.of("message", Map.of("tool_calls", List.of(Map.of("function", Map.of("name", "OPEN_HOME_V1", "arguments", Map.of())), Map.of("function", Map.of("name", "OPEN_HOME_V1", "arguments", Map.of())))))));
        fails(() -> adapter.next(config("NATIVE_TOOLS"), List.of(home()), "Open Home", Map.of(), List.of()));
    }
    @Test void invalidProviderJsonAndArgumentContainersProduceReadableFailures() {
        response.set("invalid-json"); fails(() -> adapter.verify(config("STRUCTURED_JSON")));
        structured(Map.of("actionKey", "OPEN_HOME", "version", 1, "arguments", "{}")); fails(() -> adapter.verify(config("STRUCTURED_JSON")));
    }
    @Test void structuredMissingInputQuestionIsTransientProviderNeutralData() {
        structured(Map.of("question", "Which book?")); Decision decision = adapter.next(config("STRUCTURED_JSON"), List.of(home()), "Show a PDF", Map.of(), List.of());
        assertThat(decision.question()).isEqualTo("Which book?"); assertThat(decision.action()).isNull();
    }
    @Test void rawCredentialsAndCredentialUrlsAreRejectedBeforeAnyNetworkCall() {
        ModelConfig base = config("STRUCTURED_JSON");
        for (Map<String,Object> options : List.<Map<String,Object>>of(Map.of("apiKey", "raw-secret"), Map.of("nested", Map.of("password", "raw-secret")), Map.of("nested", List.of(Map.of("access_token", "raw-secret"))))) {
            fails(() -> registry.adapter(new ModelConfig(1, "default", "ollama", "ollama", base.modelName(), endpoint, null, base.toolMode(), Map.of(), options, false)));
        }
        for (String url : List.of("http://user:secret@127.0.0.1:11434", endpoint + "?key=secret", "file:///tmp/model")) fails(() -> registry.adapter(new ModelConfig(1, "default", "ollama", "ollama", base.modelName(), url, null, base.toolMode(), Map.of(), Map.of(), false)));
        assertThat(calls.get()).isZero();
    }
    @Test void secretReferencesAreNamespaceRestrictedAndNeverPartOfCapabilities() {
        ModelConfig base = config("STRUCTURED_JSON");
        fails(() -> registry.adapter(new ModelConfig(1, "default", "ollama", "ollama", base.modelName(), endpoint, "app.user.jwt.secret", base.toolMode(), Map.of(), Map.of(), false)));
        structured(Map.of("actionKey", "OPEN_HOME", "version", 1, "arguments", Map.of())); assertThat(adapter.verify(base).toString()).doesNotContain("secret_ref", "Authorization", "Bearer");
    }
    @Test void enabledSettingsRequireTheExactVerifiedConfigurationFingerprint() {
        ModelConfig base = config("STRUCTURED_JSON");
        fails(() -> registry.verified(new ModelConfig(1, "default", "ollama", "ollama", base.modelName(), endpoint, null, base.toolMode(), Map.of("verified", true), Map.of(), true)));
        ModelConfig verified = new ModelConfig(1, "default", "ollama", "ollama", base.modelName(), endpoint, null, base.toolMode(), Map.of("verified", true, "settingsFingerprint", AssistantProviderRegistry.fingerprint(base)), Map.of(), true);
        assertThatCode(() -> registry.verified(verified)).doesNotThrowAnyException();
        fails(() -> registry.verified(new ModelConfig(1, "default", "ollama", "ollama", "different-model", endpoint, null, base.toolMode(), verified.capabilities(), Map.of(), true)));
    }
    @Test void newDtoStringRepresentationsCannotLeakRequestResponseOrSecretValuesIntoDebugLogs() {
        assertThat(new CreateRun(UUID.randomUUID().toString(), "PRIVATE_PROMPT", Map.of()).toString()).doesNotContain("PRIVATE_PROMPT");
        assertThat(new ContinueRun("PRIVATE_CLARIFICATION", null).toString()).doesNotContain("PRIVATE_CLARIFICATION");
        assertThat(new ModelInput("ollama", "ollama", "model", endpoint, "RAW_SECRET", "STRUCTURED_JSON", Map.of("password", "RAW_SECRET"), false).toString()).doesNotContain("RAW_SECRET");
        assertThat(new RunView(1, "request", "WAITING_USER", "MODEL_RESPONSE", List.of(), List.of(), List.of(new BookChoice(7, "RESULT_CONTENT")), List.of()).toString()).doesNotContain("MODEL_RESPONSE", "RESULT_CONTENT");
    }
}
