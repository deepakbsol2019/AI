package com.book.ai;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.book.ai.dto.SupportChatRequest;
import com.book.ai.service.BookRetrievalService;
import com.book.ai.service.ChatService;
import com.book.ai.service.impl.ToolConfirmationServiceImpl;
import com.book.ai.tools.ApplicationToolRegistry;
import com.book.tools.ServiceToolAccess;
import com.book.user.security.TenantContext;
import com.book.user.security.UserPrincipal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Exercises the installed Spring AI callback machinery and application-controlled execution boundary. */
public class ApplicationToolRegistryTests {
    private final JsonMapper json = JsonMapper.builder().build();
    private final ServiceToolAccess access = mock(ServiceToolAccess.class);
    private final ChatService chats = mock(ChatService.class);
    private final UserPrincipal actor = actor(11,1);
    private StaticApplicationContext context;
    private ApplicationToolRegistry registry;
    private FakeTools tools;
    private TenantContext.Scope scope;

    @BeforeEach void setUp() {
        context = new StaticApplicationContext();
        context.registerSingleton("fakeApplicationTools",FakeTools.class);
        tools = context.getBean(FakeTools.class);
        when(access.require("POST","/api/ai-support/chat")).thenReturn(actor);
        when(chats.inConversation(anyLong(),anyLong(),any())).thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(2)).get());
        var confirmations = new ToolConfirmationServiceImpl(Clock.fixed(Instant.parse("2026-11-28T00:00:00Z"),ZoneOffset.UTC),json);
        registry = new ApplicationToolRegistry(context,access,chats,confirmations,json);
        scope = TenantContext.use(actor.tenantId(),actor.userId(),false);
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(actor,"unused",List.of()));
    }
    @AfterEach void close() {
        SecurityContextHolder.clearContext();
        scope.close();
        context.close();
    }

    @Test void discoveryAndCallbackExposureNeverExecuteApplicationOperations() {
        assertThat(registry.names()).contains("searchBooks","updateBookMetadata","searchBookContext","downloadBook");
        var session = registry.open(4,1);
        assertThat(session.callbacks()).hasSize(6);
        assertThat(tools.readCalls + tools.writeCalls + tools.binaryCalls + tools.retrievalCalls).isZero();
        assertThat(session.results()).isEmpty();
    }

    @Test void stopsTheModelToolLoopAfterTwelveCalls() {
        var session=registry.open(4,1);
        var selected=callback(session,"searchBooks");
        for(int index=0;index<12;index++)selected.call("{\"query\":\"Java\"}");
        assertThatThrownBy(()->selected.call("{\"query\":\"Java\"}"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("tool limit");
        assertThat(tools.readCalls).isEqualTo(12);
    }

    @Test void executesOnlyTheRequestedReadAndPreservesItsActualResult() {
        var session = registry.open(4,1);
        String result = callback(session,"searchBooks").call("{\"query\":\"Java\"}");
        assertThat(json.readTree(result).path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(json.readTree(result).path("result").asText()).isEqualTo("Authorized catalog result for Java");
        assertThat(tools.readCalls).isEqualTo(1);
        assertThat(tools.writeCalls + tools.binaryCalls + tools.retrievalCalls).isZero();
        assertThat(session.results()).singleElement().satisfies(item -> {
            assertThat(item.name()).isEqualTo("searchBooks"); assertThat(item.status()).isEqualTo("SUCCEEDED");
        });
        verify(chats).inConversation(eq(4L),eq(1L),any());
        verify(access,times(2)).require("POST","/api/ai-support/chat");
    }

    @Test void modelSelectedWritesRequireExactUiConfirmationAndTheTokenIsSingleUse() {
        var proposal = registry.open(4,1);
        String pending = callback(proposal,"updateBookMetadata").call("{\"bookId\":7,\"name\":\"New title\"}");
        assertThat(tools.writeCalls).isZero();
        var confirmation = proposal.confirmation();
        assertThat(confirmation).isNotNull();
        assertThat(confirmation.tool()).isEqualTo("updateBookMetadata");
        assertThat(confirmation.arguments()).containsEntry("bookId",7).containsEntry("name","New title");
        assertThat(pending).contains("CONFIRMATION_REQUIRED").doesNotContain(confirmation.token());
        assertThat(proposal.status()).isEqualTo("CONFIRMATION_REQUIRED");

        var confirmed = registry.open(4,1);
        String applied = confirmed.action(new SupportChatRequest.Action(confirmation.tool(),confirmation.arguments(),confirmation.token()));
        assertThat(applied).contains("SUCCEEDED","Updated book 7 to New title");
        assertThat(tools.writeCalls).isEqualTo(1);
        assertThat(confirmed.changed()).isTrue();
        assertThat(confirmed.status()).isEqualTo("COMPLETED");

        var replay = registry.open(4,1);
        assertThat(replay.action(new SupportChatRequest.Action(confirmation.tool(),confirmation.arguments(),confirmation.token())))
                .contains("FAILED").doesNotContain("SUCCEEDED");
        assertThat(tools.writeCalls).isEqualTo(1);
    }

    @Test void alteredConfirmedArgumentsCannotExecuteAndDoNotConsumeTheOriginalReview() {
        var proposal = registry.open(4,1);
        callback(proposal,"updateBookMetadata").call("{\"bookId\":7,\"name\":\"New title\"}");
        var confirmation = proposal.confirmation();
        var changed = registry.open(4,1);
        String failure = changed.action(new SupportChatRequest.Action(confirmation.tool(),Map.of("bookId",8,"name","New title"),confirmation.token()));
        assertThat(failure).contains("FAILED","does not match");
        assertThat(tools.writeCalls).isZero();
        assertThat(registry.open(4,1).action(new SupportChatRequest.Action(confirmation.tool(),confirmation.arguments(),confirmation.token())))
                .contains("SUCCEEDED");
        assertThat(tools.writeCalls).isEqualTo(1);
    }

    @Test void rejectsMissingWrongTypeUnknownAndNullRequiredArgumentsBeforeCallingTheService() {
        for (String arguments : List.of("{}","{\"query\":7}","{\"query\":\"Java\",\"tenantId\":999}","{\"query\":null}")) {
            var session = registry.open(4,1);
            assertThat(callback(session,"searchBooks").call(arguments)).contains("NEEDS_INPUT").doesNotContain("SUCCEEDED");
            assertThat(session.status()).isEqualTo("NEEDS_INPUT");
        }
        assertThat(tools.readCalls).isZero();
        verifyNoInteractions(chats);
    }

    @Test void unknownActionsAndWritesWithoutPersistentChatNeverExecute() {
        assertThat(registry.open(4,1).action(new SupportChatRequest.Action("notAnApplicationTool",Map.of(),null)))
                .contains("NEEDS_INPUT");
        var transientChat = registry.open(0,1);
        assertThat(callback(transientChat,"updateBookMetadata").call("{\"bookId\":7,\"name\":\"Title\"}"))
                .contains("NEEDS_INPUT","persistent chat");
        assertThat(tools.writeCalls).isZero();
        assertThat(transientChat.confirmation()).isNull();
    }

    @Test void toolFailureNeverProducesASuccessRecordOrLeaksInternalFailureDetails() {
        var session = registry.open(4,1);
        String failed = callback(session,"currentProfile").call("{}");
        assertThat(failed).contains("FAILED","tool failed").doesNotContain("SUCCEEDED","internal-database-secret");
        assertThat(session.status()).isEqualTo("FAILED");
        assertThat(session.results()).singleElement().satisfies(item -> assertThat(item.status()).isEqualTo("FAILED"));
    }

    @Test void binaryToolsReturnAuthenticatedArtifactRoutesWithoutPdfBytesOrBase64() {
        var session = registry.open(4,1);
        var download = callback(session,"downloadBook");
        assertThat(download.getToolMetadata().returnDirect()).isFalse();
        String value = download.call("{\"bookId\":7}");
        assertThat(value).contains("/api/download/book-download?bookId=7","application/pdf").doesNotContain("PRIVATE-PDF-BYTES",
                java.util.Base64.getEncoder().encodeToString("PRIVATE-PDF-BYTES".getBytes(StandardCharsets.UTF_8)));
        assertThat(tools.binaryCalls).isEqualTo(1);
        assertThat(session.artifacts()).singleElement().satisfies(artifact -> {
            assertThat(artifact.url()).isEqualTo("/api/download/book-download?bookId=7");
            assertThat(artifact.mediaType()).isEqualTo("application/pdf");
        });
    }

    @Test void mixedRetrievalAndAnApplicationReadKeepActualEvidenceAndSeparateExecutionRecords() {
        var session = registry.open(4,1);
        callback(session,"searchBookContext").call("{\"query\":\"binary search\",\"bookId\":7}");
        callback(session,"searchBooks").call("{\"query\":\"Algorithms\"}");
        assertThat(session.sources()).singleElement().satisfies(source -> {
            assertThat(source.bookId()).isEqualTo(7); assertThat(source.topicId()).isEqualTo(71);
            assertThat(source.page()).isEqualTo(10); assertThat(source.excerpt()).contains("halves the search space");
        });
        assertThat(session.results()).extracting(item -> item.name()).containsExactly("searchBookContext","searchBooks");
        assertThat(session.results()).allSatisfy(item -> assertThat(item.status()).isEqualTo("SUCCEEDED"));
        assertThat(session.status()).isEqualTo("COMPLETED");
        assertThat(tools.retrievalCalls).isEqualTo(1); assertThat(tools.readCalls).isEqualTo(1);
    }

    @Test void callbacksRestoreTheirCapturedServerIdentityAndThenRestoreTheAmbientRequest() {
        var session = registry.open(4,1);
        var other = actor(99,2);
        var otherAuthentication = UsernamePasswordAuthenticationToken.authenticated(other,"unused",List.of());
        try (var ignored = TenantContext.use(other.tenantId(),other.userId(),false)) {
            SecurityContextHolder.getContext().setAuthentication(otherAuthentication);
            String value = callback(session,"currentPermissions").call("{}");
            assertThat(value).contains("user=11,tenant=1");
            assertThat(TenantContext.requireTenantId()).isEqualTo(2);
            assertThat(TenantContext.requireUserId()).isEqualTo(99);
            assertThat(SecurityContextHolder.getContext().getAuthentication()).isSameAs(otherAuthentication);
        }
    }

    private static ToolCallback callback(ApplicationToolRegistry.Session session,String name) {
        return session.callbacks().stream().filter(tool -> tool.getToolDefinition().name().equals(name)).findFirst().orElseThrow();
    }
    private static UserPrincipal actor(long user,long tenant) { return new UserPrincipal(user,tenant,21,31,1,1,1,"fixture"); }

    public static class FakeTools {
        int readCalls,writeCalls,binaryCalls,retrievalCalls;
        @Tool(name="searchBooks",description="Read the authorized catalog")
        public String searchBooks(@ToolParam(description="Required catalog query") String query) {
            readCalls++; return "Authorized catalog result for " + query;
        }
        @Tool(name="updateBookMetadata",description="Change a book title")
        public String updateBookMetadata(@ToolParam(description="Existing book ID") long bookId,
                @ToolParam(description="New title") String name) {
            writeCalls++; return "Updated book " + bookId + " to " + name;
        }
        @Tool(name="downloadBook",returnDirect=true,description="Build an authorized PDF")
        public byte[] downloadBook(@ToolParam(description="Existing book ID") long bookId) {
            binaryCalls++; return "PRIVATE-PDF-BYTES".getBytes(StandardCharsets.UTF_8);
        }
        @Tool(name="searchBookContext",description="Retrieve real PDF evidence")
        public BookRetrievalService.Result searchBookContext(@ToolParam(description="Document query") String query,
                @ToolParam(description="Existing book ID") long bookId) {
            retrievalCalls++;
            return new BookRetrievalService.Result(List.of(new BookRetrievalService.Source(bookId,71L,"Algorithms / Searching",10,
                    "Binary search halves the search space.")),"Actual PDF evidence");
        }
        @Tool(name="currentProfile",description="Read a profile")
        public String currentProfile() { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"internal-database-secret"); }
        @Tool(name="currentPermissions",description="Inspect captured context")
        public String currentPermissions() {
            var user = (UserPrincipal) SecurityContextHolder.getContext().getAuthentication().getPrincipal();
            return "user=" + user.userId() + ",tenant=" + TenantContext.requireTenantId();
        }
    }
}
