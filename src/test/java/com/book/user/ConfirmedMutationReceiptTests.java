package com.book.user;

import com.book.ai.dto.ChatMessage;
import com.book.ai.dto.SupportChatRequest;
import com.book.ai.dto.SupportChatResponse.ToolResult;
import com.book.ai.service.ChatService;
import com.book.ai.service.SupportConversationService;
import com.book.ai.service.impl.ChatPdfExporter;
import com.book.ai.service.impl.ChatServiceImpl;
import com.book.ai.service.impl.SupportConversationServiceImpl;
import com.book.tools.ServiceToolAccess;
import com.book.user.exception.AuthException;
import com.book.user.security.TenantContext;
import com.book.user.security.UserPrincipal;
import com.book.user.service.TenantProvisioningService;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.*;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real ownership, revision, request-receipt and rollback checks after fresh session validation fails. */
class ConfirmedMutationReceiptTests {
    JdbcTemplate jdbc;
    ChatService chats;
    SupportConversationService conversations;
    ServiceToolAccess access;
    UserPrincipal actor,other;
    TenantContext.Scope scope;
    SupportChatRequest request;
    SupportConversationService.Turn turn;
    final List<ToolResult> outcomes=List.of(new ToolResult("createApplicationRole","SUCCEEDED","Untrusted SECRET /storage/path must be omitted"));

    @BeforeEach void setup() {
        jdbc=AuthTestDatabase.create();
        var provisioning=new TenantProvisioningService(jdbc,Clock.systemUTC(),AuthTestDatabase.storage());
        var first=provisioning.create("INDIVIDUAL","PASSWORD","receipt-first@example.com","First",null,null,true);
        var second=provisioning.create("INDIVIDUAL","PASSWORD","receipt-second@example.com","Second",null,null,true);
        actor=new UserPrincipal(first.userId(),first.tenantId(),first.membershipId(),1,1,1,1,"old-fingerprint");
        other=new UserPrincipal(second.userId(),second.tenantId(),second.membershipId(),2,1,1,1,"other-fingerprint");
        scope=TenantContext.use(actor.tenantId(),actor.userId(),false);authenticate(actor);
        access=mock(ServiceToolAccess.class);when(access.require(anyString(),anyString())).thenReturn(actor);
        chats=new ChatServiceImpl(jdbc,access,Clock.systemUTC(),new ChatPdfExporter(),new DataSourceTransactionManager(jdbc.getDataSource()));
        conversations=new SupportConversationServiceImpl(chats,jdbc,JsonMapper.builder().findAndAddModules().build());
        var page=chats.create();
        request=new SupportChatRequest(page.pageId(),page.revision(),"Create the role I confirmed.",UUID.randomUUID().toString(),
                new SupportChatRequest.Action("createApplicationRole",Map.of("input",Map.of("name","Confirmed Role","permissionIds",List.of())),"already-consumed-server-confirmation"));
        turn=conversations.begin(request);
    }

    @AfterEach void clearIdentity() { SecurityContextHolder.clearContext();scope.close(); }

    private void invalidateSession() {
        when(access.require(anyString(),anyString())).thenThrow(AuthException.unauthorized());clearInvocations(access);
    }
    private static void authenticate(UserPrincipal principal) {
        var context=SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(principal,null,List.of()));SecurityContextHolder.setContext(context);
    }

    @Test void savesOnlyFixedReceiptAndActualStatusesAfterFreshSessionValidationRejectsTheActor() {
        invalidateSession();
        var completed=conversations.completeAfterConfirmedMutation(request,turn,outcomes);
        assertThat(completed.assistantStatus()).isEqualTo("COMPLETED");
        assertThat(completed.assistantMessage().content()).isEqualTo(ChatService.CONFIRMED_MUTATION_RECEIPT).contains("Sign out and sign in again");
        assertThat(completed.confirmation()).isNull();assertThat(completed.sources()).isEmpty();assertThat(completed.artifacts()).isEmpty();
        assertThat(completed.tools()).extracting(ToolResult::status).containsExactly("SUCCEEDED");
        String stored=jdbc.queryForObject("SELECT response_json FROM ai_support_turns WHERE page_id=?",String.class,request.pageId());
        assertThat(stored).doesNotContain("SECRET","/storage/path");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_messages WHERE page_id=?",Long.class,request.pageId())).isEqualTo(2);
        verifyNoInteractions(access);
        assertThatThrownBy(chats::list).isInstanceOf(AuthException.class);
        assertThatThrownBy(()->chats.messages(request.pageId(),0,50)).isInstanceOf(AuthException.class);
        assertThatThrownBy(()->chats.appendAssistantReply(request.pageId(),request.revision(),"Untrusted model content")).isInstanceOf(AuthException.class);
        assertThatThrownBy(()->chats.inConversation(request.pageId(),request.revision(),()->"untrusted read")).isInstanceOf(AuthException.class);
    }

    @Test void repeatedCompletionReturnsTheSameReceiptWithoutAppendingAnotherAssistantMessage() {
        invalidateSession();
        var first=conversations.completeAfterConfirmedMutation(request,turn,outcomes);
        var repeated=conversations.completeAfterConfirmedMutation(request,turn,outcomes);
        assertThat(repeated).isEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_messages WHERE page_id=?",Long.class,request.pageId())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT next_message_order FROM ai_chat_pages WHERE page_id=?",Long.class,request.pageId())).isEqualTo(2);
    }

    @Test void anotherOwnerOrTenantCannotUseTheContinuationEvenWithMatchingTrustedContexts() {
        invalidateSession();
        var wrongTenant=new UserPrincipal(actor.userId(),other.tenantId(),actor.membershipId(),1,1,1,1,"old-fingerprint");
        for(var foreign:List.of(other,wrongTenant)) {
            try(var ignored=TenantContext.use(foreign.tenantId(),foreign.userId(),true)) {
                authenticate(foreign);
                assertThatThrownBy(()->conversations.completeAfterConfirmedMutation(request,turn,outcomes))
                        .isInstanceOfSatisfying(ResponseStatusException.class,error->assertThat(error.getStatusCode().value()).isEqualTo(404));
            } finally {authenticate(actor);}
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_messages WHERE page_id=?",Long.class,request.pageId())).isEqualTo(1);
    }

    @Test void absentOrMismatchedServerIdentityCannotAppendAReceipt() {
        invalidateSession();SecurityContextHolder.clearContext();
        assertThatThrownBy(()->conversations.completeAfterConfirmedMutation(request,turn,outcomes)).isInstanceOf(AuthException.class);
        authenticate(other);
        assertThatThrownBy(()->conversations.completeAfterConfirmedMutation(request,turn,outcomes)).isInstanceOf(AuthException.class);
        authenticate(actor);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_messages WHERE page_id=?",Long.class,request.pageId())).isEqualTo(1);
    }

    @Test void cleanInvalidatesTheOldRevisionInsteadOfResurrectingItsReceipt() {
        chats.clean(request.pageId(),request.revision());invalidateSession();
        assertThatThrownBy(()->conversations.completeAfterConfirmedMutation(request,turn,outcomes))
                .isInstanceOfSatisfying(ResponseStatusException.class,error->assertThat(error.getStatusCode().value()).isEqualTo(409));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_messages WHERE page_id=?",Long.class,request.pageId())).isZero();
    }

    @Test void requestFingerprintAndClaimedUserMessageMustMatchTheStoredTurn() {
        invalidateSession();
        var altered=new SupportChatRequest(request.pageId(),request.revision(),request.message(),request.clientMessageId(),
                new SupportChatRequest.Action("createApplicationRole",Map.of("input",Map.of("name","Forged Role")),request.action().confirmationToken()));
        assertThatThrownBy(()->conversations.completeAfterConfirmedMutation(altered,turn,outcomes))
                .isInstanceOfSatisfying(ResponseStatusException.class,error->assertThat(error.getStatusCode().value()).isEqualTo(409));
        var original=turn.message();
        var forged=new SupportConversationService.Turn(new ChatMessage(original.messageId()+100,original.pageId(),original.senderRole(),
                original.content(),original.createdAt(),original.messageOrder()),null);
        assertThatThrownBy(()->conversations.completeAfterConfirmedMutation(request,forged,outcomes))
                .isInstanceOfSatisfying(ResponseStatusException.class,error->assertThat(error.getStatusCode().value()).isEqualTo(409));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_messages WHERE page_id=?",Long.class,request.pageId())).isEqualTo(1);
    }

    @Test void anUnconfirmedOrUnsuccessfulCallCannotBeRecordedAsCompleted() {
        invalidateSession();
        var unconfirmed=new SupportChatRequest(request.pageId(),request.revision(),request.message(),request.clientMessageId(),
                new SupportChatRequest.Action(request.action().tool(),request.action().arguments(),null));
        assertThatThrownBy(()->conversations.completeAfterConfirmedMutation(unconfirmed,turn,outcomes)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(()->conversations.completeAfterConfirmedMutation(request,turn,List.of(new ToolResult("createApplicationRole","FAILED","failure"))))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_messages WHERE page_id=?",Long.class,request.pageId())).isEqualTo(1);
    }

    @Test void responsePersistenceFailureRollsBackTheFixedMessageAndOrderingCounter() {
        jdbc.execute("ALTER TABLE ai_support_turns ALTER COLUMN response_json VARCHAR(1)");invalidateSession();
        assertThatThrownBy(()->conversations.completeAfterConfirmedMutation(request,turn,outcomes)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_messages WHERE page_id=?",Long.class,request.pageId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT next_message_order FROM ai_chat_pages WHERE page_id=?",Long.class,request.pageId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT response_json FROM ai_support_turns WHERE page_id=?",String.class,request.pageId())).isNull();
    }

    @Test void appendSupplierCannotEscapeItsLockedTransactionAndTheMethodIsNotAModelTool() throws Exception {
        invalidateSession();var escaped=new AtomicReference<Supplier<ChatMessage>>();
        chats.recordConfirmedMutation(request.pageId(),request.revision(),append->{escaped.set(append);return null;});
        assertThatThrownBy(()->escaped.get().get()).isInstanceOf(IllegalStateException.class);
        assertThat(ChatServiceImpl.class.getMethod("recordConfirmedMutation",long.class,long.class,java.util.function.Function.class).getAnnotation(Tool.class)).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_messages WHERE page_id=?",Long.class,request.pageId())).isEqualTo(1);
    }
}
