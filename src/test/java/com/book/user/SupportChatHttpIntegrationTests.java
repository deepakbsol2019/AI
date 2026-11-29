package com.book.user;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.book.ai.controller.AiBookSupportController;
import com.book.ai.controller.AiHelpController;
import com.book.ai.dto.SupportChatRequest;
import com.book.ai.dto.SupportChatResponse;
import com.book.ai.service.BookRetrievalService;
import com.book.ai.service.impl.AiBookSupportServiceImpl;
import com.book.ai.service.impl.ChatPdfExporter;
import com.book.ai.service.impl.ChatServiceImpl;
import com.book.ai.service.impl.SupportConversationServiceImpl;
import com.book.ai.service.impl.SupportTaskStateService;
import com.book.ai.service.impl.ToolConfirmationServiceImpl;
import com.book.ai.tools.ApplicationToolRegistry;
import com.book.tools.ServiceToolAccess;
import com.book.user.dto.AuthenticatedIdentity;
import com.book.user.service.SessionService;
import com.book.user.service.TenantProvisioningService;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Real security, persistence, orchestration and native tool loop; the model and example business tools are deterministic. */
public class SupportChatHttpIntegrationTests {
    @Configuration
    @Import({UserSecurityIntegrationTests.Config.class,AiHelpController.class,AiBookSupportController.class,ChatServiceImpl.class,
            ChatPdfExporter.class,ServiceToolAccess.class,ApplicationToolRegistry.class,ToolConfirmationServiceImpl.class,
            SupportConversationServiceImpl.class,SupportTaskStateService.class,AiBookSupportServiceImpl.class})
    static class Config {
        @Bean JsonMapper supportJson() { return JsonMapper.builder().build(); }
        @Bean DeterministicModel supportModel() { return new DeterministicModel(); }
        @Bean ChatClient supportClient(DeterministicModel model) { return ChatClient.builder(model).build(); }
        @Bean ScenarioTools scenarioTools(ServiceToolAccess access,JdbcTemplate jdbc) { return new ScenarioTools(access,jdbc); }
    }
    private final JsonMapper json = JsonMapper.builder().build();
    private AnnotationConfigWebApplicationContext context;
    private MockMvc mvc;
    private JdbcTemplate jdbc;
    private DeterministicModel model;
    private ScenarioTools operations;
    private Cookie csrfCookie;
    private String csrf,token;
    private long pageId;
    private AuthenticatedIdentity identity;

    @BeforeEach void setUp() throws Exception {
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.setEnvironment(new MockEnvironment().withProperty("app.user.jwt.secret",Base64.getEncoder().encodeToString(new byte[32])));
        context.register(Config.class); context.refresh();
        jdbc = context.getBean(JdbcTemplate.class);
        jdbc.execute("CREATE TABLE ai_support_test_state(id BIGINT PRIMARY KEY,name VARCHAR(200),mutation_count INT NOT NULL)");
        jdbc.update("INSERT INTO ai_support_test_state(id,name,mutation_count) VALUES(7,'Original title',0)");
        model = context.getBean(DeterministicModel.class); operations = context.getBean(ScenarioTools.class);
        var account = context.getBean(TenantProvisioningService.class).create("INDIVIDUAL","PASSWORD","support-http@example.com","Support HTTP",null,null,true);
        jdbc.update("INSERT INTO local_credentials(user_id,password_hash,password_changed_at,failed_attempts,created_at,updated_at) VALUES(?,'test-fixture',CURRENT_TIMESTAMP,0,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",account.userId());
        identity = new AuthenticatedIdentity(account.userId(),account.tenantId(),account.membershipId(),"PASSWORD",null,null,1);
        token = context.getBean(SessionService.class).issue(identity).response().accessToken();
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        var csrfResponse = mvc.perform(get("/api/user/auth/csrf")).andExpect(status().isOk()).andReturn().getResponse();
        csrfCookie = csrfResponse.getCookie("XSRF-TOKEN"); csrf = json.readTree(csrfResponse.getContentAsString()).path("token").asText();
        var page = mvc.perform(authenticated(post("/api/ai-help/pages"))).andExpect(status().isCreated()).andReturn();
        pageId = body(page).path("pageId").asLong();
    }
    @AfterEach void close() { if (context != null) context.close(); }

    @Test void documentQuestionUsesANativeRetrievalToolAndPersistsTheActualUserAndAssistantMessages() throws Exception {
        var response = send(request("document question"));
        assertThat(response.assistantStatus()).isEqualTo("COMPLETED");
        assertThat(response.message().senderRole()).isEqualTo("USER");
        assertThat(response.message().content()).isEqualTo("document question");
        assertThat(response.assistantMessage().senderRole()).isEqualTo("ASSISTANT");
        assertThat(response.assistantMessage().content()).contains("halves the search space");
        assertThat(response.sources()).singleElement().satisfies(source -> {
            assertThat(source.bookId()).isEqualTo(7); assertThat(source.page()).isEqualTo(10);
            assertThat(source.excerpt()).contains("Binary search halves the search space");
        });
        assertThat(response.tools()).singleElement().satisfies(result -> {
            assertThat(result.name()).isEqualTo("searchBookContext"); assertThat(result.status()).isEqualTo("SUCCEEDED");
        });
        assertThat(operations.retrievalCalls).isEqualTo(1); assertThat(operations.catalogCalls).isZero();
        mvc.perform(get("/api/ai-help/pages/"+pageId+"/messages").header("Authorization","Bearer "+token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.messages.length()").value(2))
                .andExpect(jsonPath("$.messages[0].content").value("document question"))
                .andExpect(jsonPath("$.messages[1].senderRole").value("ASSISTANT"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_support_turns WHERE response_json IS NOT NULL",Long.class)).isEqualTo(1);
    }

    @Test void applicationReadUsesOnlyItsSelectedTool() throws Exception {
        var response = send(request("catalog operation"));
        assertThat(response.assistantStatus()).isEqualTo("COMPLETED");
        assertThat(response.tools()).singleElement().satisfies(result -> assertThat(result.name()).isEqualTo("searchBooks"));
        assertThat(response.sources()).isEmpty();
        assertThat(operations.catalogCalls).isEqualTo(1); assertThat(operations.retrievalCalls).isZero();
        assertThat(mutationCount()).isZero();
    }

    @Test void legacyGetPreservesRawTextCompatibilityAndCannotExecuteUnconfirmedChanges() throws Exception {
        var read = mvc.perform(get("/api/ai-support/chat").header("Authorization","Bearer "+token)
                .contentType("text/plain;charset=UTF-8").content("catalog operation"))
                .andExpect(status().isOk()).andReturn();
        assertThat(body(read).path("responseType").asText()).isEqualTo("ANSWER");
        assertThat(operations.catalogCalls).isEqualTo(1);
        var write = mvc.perform(get("/api/ai-support/chat").header("Authorization","Bearer "+token)
                .contentType("text/plain;charset=UTF-8").content("change title"))
                .andExpect(status().isOk()).andReturn();
        assertThat(body(write).path("responseType").asText()).isEqualTo("ASK_USER");
        assertThat(mutationCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_support_turns",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_messages",Long.class)).isZero();
    }

    @Test void reservedSuperUserRetainsSupportChatAndToolAccessWithoutExplicitRoleGrants() throws Exception {
        jdbc.update("UPDATE roles SET role_code='SUPER_USER',is_system=TRUE WHERE tenant_id=?",identity.tenantId());
        jdbc.update("DELETE FROM role_permissions WHERE tenant_id=?",identity.tenantId());
        token = context.getBean(SessionService.class).issue(identity).response().accessToken();
        var response = send(request("document question"));
        assertThat(response.assistantStatus()).isEqualTo("COMPLETED");
        assertThat(response.sources()).hasSize(1); assertThat(operations.retrievalCalls).isEqualTo(1);
    }

    @Test void mixedRequestUsesRetrievalAndTheApplicationOperationInTheSamePipeline() throws Exception {
        var response = send(request("both question"));
        assertThat(response.assistantStatus()).isEqualTo("COMPLETED");
        assertThat(response.sources()).hasSize(1);
        assertThat(response.tools()).extracting(result -> result.name()).containsExactlyInAnyOrder("searchBookContext","searchBooks");
        assertThat(response.tools()).allSatisfy(result -> assertThat(result.status()).isEqualTo("SUCCEEDED"));
        assertThat(operations.catalogCalls).isEqualTo(1); assertThat(operations.retrievalCalls).isEqualTo(1);
    }

    @Test void missingAndInvalidToolArgumentsAskForInputWithoutExecutingTheOperation() throws Exception {
        for (String message : List.of("missing inputs","wrong arguments")) {
            var response = send(request(message));
            assertThat(response.assistantStatus()).isEqualTo("NEEDS_INPUT");
            assertThat(response.tools()).singleElement().satisfies(result -> assertThat(result.status()).isEqualTo("NEEDS_INPUT"));
        }
        assertThat(operations.catalogCalls).isZero(); assertThat(mutationCount()).isZero();
    }

    @Test void typedModelClarificationRemainsNeedsInputAfterItsMessageIsDisplayed() throws Exception {
        var response = send(request("clarify request"));
        assertThat(response.assistantStatus()).isEqualTo("NEEDS_INPUT");
        assertThat(response.assistantMessage().content()).isEqualTo("Which book should I use?");
        assertThat(response.tools()).isEmpty();
    }

    @Test void fabricatedModelCompletionWithoutAnExecutedToolCannotClaimAnApplicationChange() throws Exception {
        var response = send(request("fabricated completion"));
        assertThat(response.assistantStatus()).isEqualTo("NEEDS_INPUT");
        assertThat(response.assistantMessage().content()).contains("No application operation was executed")
                .doesNotContain("Successfully changed the title");
        assertThat(response.tools()).isEmpty(); assertThat(mutationCount()).isZero();
    }

    @Test void aSuccessfulLookupCannotSupportACompletionClaimForADifferentFinalTool() throws Exception {
        var response = send(request("wrong selected completion"));
        assertThat(response.assistantStatus()).isEqualTo("NEEDS_INPUT");
        assertThat(response.tools()).singleElement().satisfies(result -> {
            assertThat(result.name()).isEqualTo("searchBooks"); assertThat(result.status()).isEqualTo("SUCCEEDED");
        });
        assertThat(response.assistantMessage().content()).doesNotContain("Successfully changed the title");
        assertThat(mutationCount()).isZero();
    }

    @Test void typedModelErrorMapsToFailedInsteadOfACompletedAssistantStatus() throws Exception {
        var response = send(request("typed error"));
        assertThat(response.assistantStatus()).isEqualTo("FAILED");
        assertThat(response.assistantMessage().content()).isEqualTo("The requested source cannot be processed.");
        assertThat(response.tools()).isEmpty(); assertThat(mutationCount()).isZero();
    }

    @Test void exactTextualToolObjectsAdjacentObjectsAndArraysUseTheSameRegisteredExecutionPath() throws Exception {
        for (String message : List.of("text document","text mixed","text array")) {
            var response = send(request(message));
            assertThat(response.assistantStatus()).isEqualTo("COMPLETED");
            assertThat(response.sources()).hasSize(1);
            assertThat(response.tools()).allSatisfy(result -> assertThat(result.status()).isEqualTo("SUCCEEDED"));
            assertThat(response.tools()).extracting(result -> result.name()).contains("searchBookContext");
            if(!message.equals("text document"))assertThat(response.tools()).extracting(result -> result.name()).contains("searchBooks");
        }
        assertThat(operations.retrievalCalls).isEqualTo(3); assertThat(operations.catalogCalls).isEqualTo(2);
        assertThat(mutationCount()).isZero();
    }

    @Test void textualMutationDescriptorsStillRequireApplicationReviewAndCannotWrite() throws Exception {
        var response = send(request("text change"));
        assertThat(response.assistantStatus()).isEqualTo("CONFIRMATION_REQUIRED");
        assertThat(response.confirmation()).isNotNull();
        assertThat(response.confirmation().tool()).isEqualTo("updateBookMetadata");
        assertThat(response.tools()).singleElement().satisfies(result -> assertThat(result.status()).isEqualTo("CONFIRMATION_REQUIRED"));
        assertThat(mutationCount()).isZero();
    }

    @Test void extraFieldsAndOrdinaryProseContainingToolJsonAreNeverExecuted() throws Exception {
        for (String message : List.of("text extra fields","prose tool example")) {
            var response = send(request(message));
            assertThat(response.tools()).isEmpty(); assertThat(response.confirmation()).isNull();
        }
        assertThat(operations.catalogCalls + operations.retrievalCalls).isZero(); assertThat(mutationCount()).isZero();
    }

    @Test void repeatedTextDescriptorsReachABoundedFailureInsteadOfAnUnboundedModelLoop() throws Exception {
        var response = send(request("text repeat"));
        assertThat(response.assistantStatus()).isEqualTo("FAILED");
        assertThat(operations.catalogCalls).isBetween(1,4);
        assertThat(model.prompts.size()).isLessThanOrEqualTo(5);
        assertThat(mutationCount()).isZero();
    }

    @Test void shortFollowUpReceivesThePreviousFullTaskSnapshotAlongsideReadableChatHistory() throws Exception {
        var initial = request("collect task");
        var question = send(initial);
        assertThat(question.assistantStatus()).isEqualTo("NEEDS_INPUT");
        assertThat(question.assistantMessage().content()).isEqualTo("Which topic should I use?");
        assertThat(question.assistantMessage().content()).doesNotContain("selectedTool","pendingQuestion");
        var followUp = send(request("Searching"));
        assertThat(followUp.assistantStatus()).isEqualTo("COMPLETED");
        assertThat(model.prompts.getLast().getInstructions().stream().filter(UserMessage.class::isInstance)
                .map(message -> message.getText()).filter(text -> text.startsWith("Previous task snapshot")).toList())
                .singleElement().satisfies(snapshot -> assertThat(snapshot).contains("downloadTopics","bookId","Algorithms","pendingQuestion","topicName"));
        assertThat(jdbc.queryForObject("SELECT model_state FROM ai_support_turns WHERE page_id=? AND request_id=?",String.class,pageId,initial.clientMessageId()))
                .contains("downloadTopics","bookId","form","Which topic");
        assertThat(mutationCount()).isZero();
    }

    @Test void unauthorizedAndFailedToolsNeverProduceSuccessfulExecutionClaims() throws Exception {
        for (String message : List.of("unauthorized tool","tool failure")) {
            var response = send(request(message));
            assertThat(response.assistantStatus()).isEqualTo("FAILED");
            assertThat(response.tools()).singleElement().satisfies(result -> assertThat(result.status()).isEqualTo("FAILED"));
            assertThat(response.assistantMessage().content()).doesNotContain("internal-secret","Successfully changed");
        }
        assertThat(mutationCount()).isZero();
    }

    @Test void anInformationalReplyDoesNotExecuteAnyToolAndLaterRequestsReceivePersistedHistory() throws Exception {
        var first = send(request("informational first"));
        var second = send(request("follow-up question"));
        assertThat(first.tools()).isEmpty(); assertThat(second.tools()).isEmpty();
        assertThat(operations.catalogCalls + operations.retrievalCalls).isZero(); assertThat(mutationCount()).isZero();
        Prompt latest = model.prompts.getLast();
        assertThat(latest.getInstructions().stream().filter(UserMessage.class::isInstance).map(message -> message.getText()).toList())
                .contains("informational first","follow-up question");
        assertThat(latest.getInstructions().stream().filter(AssistantMessage.class::isInstance).map(message -> message.getText()).toList())
                .contains(first.assistantMessage().content());
    }

    @Test void structuredToolResultValuesRemainVisibleAndPersistWhenTheModelMessageIsOnlyAnIntroduction() throws Exception {
        var response = send(request("structured profile"));
        assertThat(response.assistantStatus()).isEqualTo("COMPLETED");
        assertThat(response.assistantMessage().content()).contains("The matching book is:","Algorithms");
        assertThat(response.tools()).singleElement().satisfies(result -> assertThat(result.name()).isEqualTo("searchBooks"));
        var history = mvc.perform(get("/api/ai-help/pages/"+pageId+"/messages").header("Authorization","Bearer "+token))
                .andExpect(status().isOk()).andReturn();
        assertThat(body(history).path("messages").get(1).path("content").asText()).contains("Algorithms");
    }

    @Test void transportRetryReplaysTheSavedTurnWithoutAnotherModelCallOrDuplicateMessages() throws Exception {
        var request = request("document question");
        var first = send(request); int calls = model.prompts.size();
        var repeated = send(request);
        assertThat(repeated).isEqualTo(first);
        assertThat(model.prompts).hasSize(calls); assertThat(operations.retrievalCalls).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_messages WHERE page_id=?",Long.class,pageId)).isEqualTo(2);
        var changed = new SupportChatRequest(pageId,1,"different text",request.clientMessageId(),null);
        mvc.perform(authenticated(post("/api/ai-support/chat")).contentType("application/json").content(json.writeValueAsString(changed)))
                .andExpect(status().isConflict());
        assertThat(model.prompts).hasSize(calls);
    }

    @Test void confirmedWriteRunsOnceAndARetriedConfirmationReturnsItsSavedResult() throws Exception {
        var pending = send(request("change title"));
        assertThat(pending.assistantStatus()).isEqualTo("CONFIRMATION_REQUIRED");
        assertThat(pending.confirmation()).isNotNull(); assertThat(mutationCount()).isZero();
        var confirmation = pending.confirmation();
        var confirmed = new SupportChatRequest(pageId,1,"change title",UUID.randomUUID().toString(),
                new SupportChatRequest.Action(confirmation.tool(),confirmation.arguments(),confirmation.token()));
        var result = send(confirmed);
        assertThat(result.assistantStatus()).isEqualTo("COMPLETED");
        assertThat(result.tools()).singleElement().satisfies(tool -> assertThat(tool.status()).isEqualTo("SUCCEEDED"));
        assertThat(mutationCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT name FROM ai_support_test_state WHERE id=7",String.class)).isEqualTo("New title");
        String completedState=jdbc.queryForObject("SELECT model_state FROM ai_support_turns WHERE page_id=? AND request_id=?",String.class,pageId,confirmed.clientMessageId());
        assertThat(json.readTree(completedState).path("responseType").asText()).isEqualTo("COMPLETED");
        int calls = model.prompts.size();
        assertThat(send(confirmed)).isEqualTo(result); assertThat(model.prompts).hasSize(calls); assertThat(mutationCount()).isEqualTo(1);
        var replay = new SupportChatRequest(pageId,1,"change title",UUID.randomUUID().toString(),confirmed.action());
        assertThat(send(replay).assistantStatus()).isEqualTo("FAILED"); assertThat(mutationCount()).isEqualTo(1);
    }

    @Test void aNewerClearedTaskSnapshotCannotReviveAnOlderPendingAction() throws Exception {
        assertThat(send(request("collect task")).assistantStatus()).isEqualTo("NEEDS_INPUT");
        assertThat(send(request("provider failure")).assistantStatus()).isEqualTo("FAILED");
        send(request("continue after the failed request"));
        var latest=model.prompts.getLast();
        assertThat(latest.getInstructions().stream().filter(UserMessage.class::isInstance).map(item->item.getText()))
                .noneMatch(text->text.startsWith("Previous task snapshot"));
        assertThat(mutationCount()).isZero();
    }

    @Test void malformedRequestsAndForeignChatsNeverReachTheModelOrWriteMessages() throws Exception {
        for (SupportChatRequest invalid : List.of(new SupportChatRequest(pageId,1," ",UUID.randomUUID().toString(),null),
                new SupportChatRequest(pageId,1,"hello","invalid-uuid",null),new SupportChatRequest(0,1,"hello",UUID.randomUUID().toString(),null)))
            mvc.perform(authenticated(post("/api/ai-support/chat")).contentType("application/json").content(json.writeValueAsString(invalid)))
                    .andExpect(status().isBadRequest());
        var foreign = context.getBean(TenantProvisioningService.class).create("INDIVIDUAL",null,"foreign-support@example.com","Foreign",null,null,true);
        jdbc.update("INSERT INTO ai_chat_pages(owner_user_id,tenant_id,name,created_at,updated_at,revision,next_message_order) VALUES(?,?,'Foreign support',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,1,0)",foreign.userId(),foreign.tenantId());
        long foreignPage = jdbc.queryForObject("SELECT page_id FROM ai_chat_pages WHERE owner_user_id=?",Long.class,foreign.userId());
        var foreignRequest = new SupportChatRequest(foreignPage,1,"document question",UUID.randomUUID().toString(),null);
        mvc.perform(authenticated(post("/api/ai-support/chat")).contentType("application/json").content(json.writeValueAsString(foreignRequest)))
                .andExpect(status().isNotFound());
        assertThat(model.prompts).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_messages",Long.class)).isZero();
    }

    @Test void authenticationCsrfAndActiveEndpointRegistrationRemainRequired() throws Exception {
        String body = json.writeValueAsString(request("document question"));
        mvc.perform(post("/api/ai-support/chat").contentType("application/json").content(body)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/ai-support/chat").header("Authorization","Bearer "+token).contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        jdbc.update("UPDATE api_endpoints SET is_active=FALSE WHERE path_pattern='/api/ai-support/chat' AND http_method='POST'");
        mvc.perform(authenticated(post("/api/ai-support/chat")).contentType("application/json").content(body)).andExpect(status().isForbidden());
        assertThat(model.prompts).isEmpty(); assertThat(mutationCount()).isZero();
    }

    @Test void ordinaryAccountsCanInspectAndRecoverAnOrphanWithoutAiGrantsOrRequestReplay() throws Exception {
        jdbc.update("DELETE FROM role_permissions WHERE permission_id IN (SELECT permission_id FROM permissions WHERE component_code='AI_HELP')");
        token=context.getBean(SessionService.class).issue(identity).response().accessToken();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM role_permissions rp JOIN permissions p ON p.permission_id=rp.permission_id WHERE p.component_code='AI_HELP'",Long.class)).isZero();
        var orphan=request("Previously interrupted request");
        seedPending(orphan);
        mvc.perform(authenticated(get("/api/ai-support/pages/"+pageId+"/processing")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.processing").value(true))
                .andExpect(jsonPath("$.revision").value(1)).andExpect(jsonPath("$.requestId").value(orphan.clientMessageId()));
        mvc.perform(authenticated(post("/api/ai-support/chat")).contentType("application/json").content(json.writeValueAsString(request("Blocked new request"))))
                .andExpect(status().isConflict());
        var recovery=mvc.perform(authenticated(post("/api/ai-support/pages/"+pageId+"/recover")).contentType("application/json").content("{\"revision\":1}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(2))
                .andExpect(jsonPath("$.recoveredRequestIds[0]").value(orphan.clientMessageId())).andReturn();
        assertThat(body(recovery).path("acknowledgment").asText()).contains("no operation was replayed");
        assertThat(model.prompts).isEmpty(); assertThat(mutationCount()).isZero();
        mvc.perform(authenticated(get("/api/ai-support/pages/"+pageId+"/processing")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.processing").value(false)).andExpect(jsonPath("$.revision").value(2));
        mvc.perform(authenticated(get("/api/ai-help/pages/"+pageId+"/messages")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.messages.length()").value(2))
                .andExpect(jsonPath("$.messages[0].content").value(orphan.message()))
                .andExpect(jsonPath("$.messages[1].senderRole").value("ASSISTANT"));
        var cached=json.readValue(jdbc.queryForObject("SELECT response_json FROM ai_support_turns WHERE page_id=? AND request_id=?",String.class,pageId,orphan.clientMessageId()),SupportChatResponse.class);
        assertThat(cached.assistantStatus()).isEqualTo("FAILED");
        assertThat(cached.assistantMessage().content()).contains("uncertain","may already have completed");
        mvc.perform(authenticated(post("/api/ai-support/chat")).contentType("application/json").content(json.writeValueAsString(orphan)))
                .andExpect(status().isConflict());
        var sameIdNewRevision=new SupportChatRequest(pageId,2,orphan.message(),orphan.clientMessageId(),null);
        mvc.perform(authenticated(post("/api/ai-support/chat")).contentType("application/json").content(json.writeValueAsString(sameIdNewRevision)))
                .andExpect(status().isConflict());
        assertThat(model.prompts).isEmpty();
        var next=send(new SupportChatRequest(pageId,2,"catalog operation",UUID.randomUUID().toString(),null));
        assertThat(next.assistantStatus()).isEqualTo("COMPLETED");
        assertThat(operations.catalogCalls).isEqualTo(1); assertThat(mutationCount()).isZero();
    }

    @Test void processingAndRecoveryKeepAuthenticationCsrfFreshSessionAndEndpointChecks() throws Exception {
        String processing="/api/ai-support/pages/"+pageId+"/processing";
        String recovery="/api/ai-support/pages/"+pageId+"/recover";
        mvc.perform(get(processing)).andExpect(status().isUnauthorized());
        mvc.perform(post(recovery).contentType("application/json").content("{\"revision\":1}")).andExpect(status().isUnauthorized());
        mvc.perform(post(recovery).header("Authorization","Bearer "+token).contentType("application/json").content("{\"revision\":1}"))
                .andExpect(status().isForbidden());
        mvc.perform(authenticated(post(recovery)).contentType("application/json").content("{\"revision\":2}"))
                .andExpect(status().isConflict());
        mvc.perform(authenticated(post(recovery)).contentType("application/json").content("{}"))
                .andExpect(status().isBadRequest());
        jdbc.update("UPDATE api_endpoints SET is_active=FALSE WHERE path_pattern='/api/ai-support/pages/{pageId}/processing'");
        mvc.perform(authenticated(get(processing))).andExpect(status().isForbidden());
        jdbc.update("UPDATE api_endpoints SET is_active=TRUE WHERE path_pattern='/api/ai-support/pages/{pageId}/processing'");
        jdbc.update("UPDATE api_endpoints SET is_active=FALSE WHERE path_pattern='/api/ai-support/pages/{pageId}/recover'");
        mvc.perform(authenticated(post(recovery)).contentType("application/json").content("{\"revision\":1}"))
                .andExpect(status().isForbidden());
        jdbc.update("UPDATE api_endpoints SET is_active=TRUE WHERE path_pattern='/api/ai-support/pages/{pageId}/recover'");
        jdbc.update("UPDATE auth_sessions SET revoked_at=CURRENT_TIMESTAMP");
        mvc.perform(authenticated(get(processing))).andExpect(status().isUnauthorized());
        mvc.perform(authenticated(post(recovery)).contentType("application/json").content("{\"revision\":1}"))
                .andExpect(status().isUnauthorized());
        assertThat(model.prompts).isEmpty(); assertThat(mutationCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_messages",Long.class)).isZero();
    }

    @Test void evenSuperUsersCannotInspectOrRecoverAnotherOwnersPrivateChat() throws Exception {
        var foreign=context.getBean(TenantProvisioningService.class).create("INDIVIDUAL",null,"foreign-recovery@example.com","Foreign Recovery",null,null,true);
        var foreignPages=new ArrayList<Long>();
        for(long tenant:List.of(foreign.tenantId(),identity.tenantId())) {
            jdbc.update("INSERT INTO ai_chat_pages(owner_user_id,tenant_id,name,created_at,updated_at,revision,next_message_order) VALUES(?,?,'Other private recovery',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,1,0)",foreign.userId(),tenant);
            foreignPages.add(jdbc.queryForObject("SELECT page_id FROM ai_chat_pages WHERE owner_user_id=? AND tenant_id=?",Long.class,foreign.userId(),tenant));
        }
        for(boolean superUser:List.of(false,true)) {
            if(superUser) {
                jdbc.update("UPDATE roles SET role_code='SUPER_USER',is_system=TRUE WHERE tenant_id=?",identity.tenantId());
                token=context.getBean(SessionService.class).issue(identity).response().accessToken();
            }
            for(long foreignPage:foreignPages) {
                mvc.perform(authenticated(get("/api/ai-support/pages/"+foreignPage+"/processing"))).andExpect(status().isNotFound());
                mvc.perform(authenticated(post("/api/ai-support/pages/"+foreignPage+"/recover")).contentType("application/json").content("{\"revision\":1}"))
                        .andExpect(status().isNotFound());
            }
        }
        assertThat(model.prompts).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_pages WHERE revision<>1",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_messages",Long.class)).isZero();
    }

    @Test void recoveryInvalidatesOldConfirmationRevisionsBeforeAnyWriteCanRun() throws Exception {
        var proposed=send(request("change title"));
        var confirmation=proposed.confirmation();
        assertThat(confirmation).isNotNull(); assertThat(mutationCount()).isZero();
        seedPending(request("Interrupted later request"));
        int calls=model.prompts.size();
        mvc.perform(authenticated(post("/api/ai-support/pages/"+pageId+"/recover")).contentType("application/json").content("{\"revision\":1}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(2));
        var oldAction=new SupportChatRequest.Action(confirmation.tool(),confirmation.arguments(),confirmation.token());
        var staleRequest=new SupportChatRequest(pageId,1,"change title",UUID.randomUUID().toString(),oldAction);
        mvc.perform(authenticated(post("/api/ai-support/chat")).contentType("application/json").content(json.writeValueAsString(staleRequest)))
                .andExpect(status().isConflict());
        var alteredRevision=new SupportChatRequest(pageId,2,"change title",UUID.randomUUID().toString(),oldAction);
        var denied=send(alteredRevision);
        assertThat(denied.assistantStatus()).isEqualTo("FAILED");
        assertThat(denied.tools()).singleElement().satisfies(result->assertThat(result.status()).isEqualTo("FAILED"));
        assertThat(model.prompts).hasSize(calls); assertThat(mutationCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT name FROM ai_support_test_state WHERE id=7",String.class)).isEqualTo("Original title");
    }

    @Test void providerFailureIsSavedHonestlyAndNeverInventsAnAssistantSuccess() throws Exception {
        var response = send(request("provider failure"));
        assertThat(response.assistantStatus()).isEqualTo("FAILED");
        assertThat(response.assistantMessage().content()).contains("could not finish").doesNotContain("internal-provider-secret");
        assertThat(response.tools()).isEmpty(); assertThat(mutationCount()).isZero();
    }

    private MockHttpServletRequestBuilder authenticated(MockHttpServletRequestBuilder request) {
        return request.header("Authorization","Bearer "+token).cookie(csrfCookie).header("X-XSRF-TOKEN",csrf);
    }
    private SupportChatRequest request(String text) { return new SupportChatRequest(pageId,1,text,UUID.randomUUID().toString(),null); }
    private SupportChatResponse send(SupportChatRequest request) throws Exception {
        var response = mvc.perform(authenticated(post("/api/ai-support/chat")).contentType("application/json").content(json.writeValueAsString(request)))
                .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith("application/json")).andReturn();
        return json.readValue(response.getResponse().getContentAsString(),SupportChatResponse.class);
    }
    private JsonNode body(MvcResult response) throws java.io.UnsupportedEncodingException { return json.readTree(response.getResponse().getContentAsString()); }
    private int mutationCount() { return jdbc.queryForObject("SELECT mutation_count FROM ai_support_test_state WHERE id=7",Integer.class); }
    private void seedPending(SupportChatRequest request) throws Exception {
        var saved=mvc.perform(authenticated(post("/api/ai-help/chat")).param("pageId",Long.toString(request.pageId()))
                .param("revision",Long.toString(request.revision())).header("X-Message-Id",request.clientMessageId())
                .contentType("text/plain;charset=UTF-8").content(request.message())).andExpect(status().isOk()).andReturn();
        long messageId=body(saved).path("message").path("messageId").asLong();
        jdbc.update("INSERT INTO ai_support_turns(page_id,request_id,revision,request_fingerprint,user_message_id,created_at) VALUES(?,?,?,?,?,CURRENT_TIMESTAMP)",
                request.pageId(),request.clientMessageId(),request.revision(),SupportConversationServiceImpl.digest(json.writeValueAsString(request)),messageId);
    }

    public static class ScenarioTools {
        private final ServiceToolAccess access; private final JdbcTemplate jdbc;
        int catalogCalls,retrievalCalls;
        ScenarioTools(ServiceToolAccess access,JdbcTemplate jdbc) { this.access=access; this.jdbc=jdbc; }
        @Tool(name="searchBooks",description="Read an authorized fixture catalog")
        public Map<String,Object> searchBooks(@ToolParam(description="Required query") String query) {
            access.require("GET","/api/search/books"); catalogCalls++;
            return Map.of("books",List.of(Map.of("bookId",7,"name","Algorithms")),"query",query);
        }
        @Tool(name="searchBookContext",description="Retrieve deterministic evidence already verified by PDF retrieval tests")
        public BookRetrievalService.Result searchBookContext(@ToolParam(description="Document subject") String query,
                @ToolParam(description="Existing selected book") long bookId) {
            access.require("GET","/api/search/books"); access.require("GET","/api/read/topics"); retrievalCalls++;
            return new BookRetrievalService.Result(List.of(new BookRetrievalService.Source(bookId,71L,"Algorithms / Searching",10,
                    "Binary search halves the search space.")),"Deterministic source fixture; PDF extraction tested independently.");
        }
        @Tool(name="updateBookMetadata",description="Change an authorized fixture title")
        public Map<String,Object> updateBookMetadata(@ToolParam(description="Existing book ID") long bookId,
                @ToolParam(description="New title") String name) {
            access.require("PATCH","/api/books/"+bookId+"/metadata");
            if(name.isBlank())throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"A title is required.");
            if(jdbc.update("UPDATE ai_support_test_state SET name=?,mutation_count=mutation_count+1 WHERE id=?",name,bookId)!=1)
                throw new ResponseStatusException(HttpStatus.NOT_FOUND,"The fixture book was not found.");
            return Map.of("bookId",bookId,"name",name,"updated",true);
        }
        @Tool(name="currentProfile",description="Demonstrate a failed application dependency")
        public String currentProfile() {
            access.require("GET","/api/user/profile");
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"internal-secret");
        }
        @Tool(name="inspectRoles",description="Demonstrate an unauthorized application operation")
        public String inspectRoles() {
            access.require("GET","/api/denied-support-fixture"); return "This must never be returned.";
        }
    }

    public static class DeterministicModel implements ChatModel {
        final List<Prompt> prompts = new ArrayList<>();
        // Spring AI 2.1 derives the request builder from the model's options type. A generic
        // fake would discard tool callbacks even when an Ollama runtime customizer is supplied.
        @Override public OllamaChatOptions getOptions() { return OllamaChatOptions.builder().model("deterministic-test").build(); }
        @Override public ChatResponse call(Prompt prompt) {
            prompts.add(prompt);
            String message = prompt.getInstructions().stream().filter(UserMessage.class::isInstance)
                    .map(item -> item.getText()).reduce((first,next) -> next).orElse("");
            List<String> scripted = List.of("wrong selected completion","structured profile","text document","text mixed","text array","text change",
                    "text extra fields","prose tool example","text repeat");
            String scenario = prompt.getInstructions().stream().filter(UserMessage.class::isInstance).map(item -> item.getText())
                    .filter(scripted::contains).reduce((first,next) -> next).orElse(message);
            boolean hasApplicationResults = prompt.getInstructions().stream().filter(UserMessage.class::isInstance)
                    .map(item -> item.getText()).anyMatch(text -> text.contains("\"SUCCEEDED\""));
            if(message.contains("provider failure"))throw new IllegalStateException("internal-provider-secret");
            if(message.contains("The explicitly selected application action has already been evaluated"))
                return text("{\"responseType\":\"COMPLETED\",\"message\":\"The confirmed title change is saved.\"}");
            if(prompt.getInstructions().stream().anyMatch(ToolResponseMessage.class::isInstance)) {
                if(scenario.equals("wrong selected completion"))return text("{\"responseType\":\"COMPLETED\",\"selectedTool\":\"updateBookMetadata\",\"message\":\"Successfully changed the title.\"}");
                if(scenario.equals("structured profile"))return text("{\"responseType\":\"ANSWER\",\"message\":\"The matching book is:\",\"data\":{\"bookId\":7,\"bookName\":\"Algorithms\"}}");
                return text("{\"responseType\":\"ANSWER\",\"message\":\"Binary search halves the search space. Algorithms, physical page 10. The application returned its actual results.\"}");
            }
            if(scenario.equals("text repeat"))return text("{\"name\":\"searchBooks\",\"arguments\":{\"query\":\"Algorithms\"}}");
            if(hasApplicationResults && List.of("text document","text mixed","text array").contains(scenario))
                return text("{\"responseType\":\"ANSWER\",\"message\":\"Binary search halves the search space. Algorithms, physical page 10.\"}");
            if(scenario.equals("text document"))return text("{\"name\":\"searchBookContext\",\"arguments\":{\"query\":\"binary search\",\"bookId\":7}}");
            if(scenario.equals("text mixed"))return text("{\"name\":\"searchBookContext\",\"arguments\":{\"query\":\"binary search\",\"bookId\":7}}\n{\"name\":\"searchBooks\",\"arguments\":{\"query\":\"Algorithms\"}}");
            if(scenario.equals("text array"))return text("[{\"name\":\"searchBookContext\",\"arguments\":{\"query\":\"binary search\",\"bookId\":7}},{\"name\":\"searchBooks\",\"arguments\":{\"query\":\"Algorithms\"}}]");
            if(scenario.equals("text change"))return text("{\"name\":\"updateBookMetadata\",\"arguments\":{\"bookId\":7,\"name\":\"New title\"}}");
            if(scenario.equals("text extra fields"))return text("{\"name\":\"searchBooks\",\"arguments\":{\"query\":\"Algorithms\"},\"confirmationToken\":\"invented-by-model\"}");
            if(scenario.equals("prose tool example"))return text("Example only: {\"name\":\"searchBooks\",\"arguments\":{\"query\":\"Algorithms\"}}");
            if(scenario.equals("wrong selected completion"))return calls(tool("searchBooks","{\"query\":\"Algorithms\"}"));
            if(scenario.equals("structured profile"))return calls(tool("searchBooks","{\"query\":\"Algorithms\"}"));
            if(message.equals("document question"))return calls(tool("searchBookContext","{\"query\":\"binary search\",\"bookId\":7}"));
            if(message.equals("catalog operation"))return calls(tool("searchBooks","{\"query\":\"Algorithms\"}"));
            if(message.equals("both question"))return calls(tool("searchBookContext","{\"query\":\"binary search\",\"bookId\":7}"),tool("searchBooks","{\"query\":\"Algorithms\"}"));
            if(message.equals("missing inputs"))return calls(tool("searchBooks","{}"));
            if(message.equals("wrong arguments"))return calls(tool("searchBooks","{\"query\":7}"));
            if(message.equals("unauthorized tool"))return calls(tool("inspectRoles","{}"));
            if(message.equals("tool failure"))return calls(tool("currentProfile","{}"));
            if(message.equals("change title"))return calls(tool("updateBookMetadata","{\"bookId\":7,\"name\":\"New title\"}"));
            if(message.equals("clarify request"))return text("{\"responseType\":\"ASK_USER\",\"message\":\"Which book should I use?\"}");
            if(message.equals("fabricated completion"))return text("{\"responseType\":\"COMPLETED\",\"selectedTool\":\"updateBookMetadata\",\"message\":\"Successfully changed the title.\"}");
            if(message.equals("typed error"))return text("{\"responseType\":\"ERROR\",\"message\":\"The requested source cannot be processed.\"}");
            if(message.equals("collect task"))return text("{\"responseType\":\"ASK_USER\",\"selectedTool\":\"downloadTopics\",\"message\":\"Which topic should I use?\",\"data\":{\"bookId\":7,\"bookName\":\"Algorithms\"},\"form\":{\"fields\":[{\"key\":\"topicName\",\"required\":true,\"value\":null}]},\"pendingQuestion\":\"Which topic should I use?\"}");
            return text("{\"responseType\":\"ANSWER\",\"message\":\"Informational reply without an application operation.\"}");
        }
        private static AssistantMessage.ToolCall tool(String name,String arguments) {
            return new AssistantMessage.ToolCall(UUID.randomUUID().toString(),"function",name,arguments);
        }
        private static ChatResponse calls(AssistantMessage.ToolCall... calls) {
            return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").toolCalls(List.of(calls)).build())));
        }
        private static ChatResponse text(String text) { return new ChatResponse(List.of(new Generation(new AssistantMessage(text)))); }
    }
}
