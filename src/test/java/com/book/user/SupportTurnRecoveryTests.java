package com.book.user;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.book.ai.dto.ChatMessage;
import com.book.ai.dto.ChatPage;
import com.book.ai.dto.SupportChatRequest;
import com.book.ai.dto.SupportChatResponse;
import com.book.ai.service.ChatService;
import com.book.ai.service.SupportConversationService;
import com.book.ai.service.impl.ChatPdfExporter;
import com.book.ai.service.impl.ChatServiceImpl;
import com.book.ai.service.impl.SupportConversationServiceImpl;
import com.book.tools.ServiceToolAccess;
import com.book.user.exception.AuthException;
import com.book.user.security.UserPrincipal;
import com.book.user.service.TenantProvisioningService;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Real pending receipts, page locks and revision fences; recovery never executes an application tool. */
class SupportTurnRecoveryTests {
    JdbcTemplate jdbc;
    ServiceToolAccess access;
    ChatService chats;
    SupportConversationService conversations;
    ChatPage page;
    volatile UserPrincipal actor;
    UserPrincipal owner,other;
    final JsonMapper json=JsonMapper.builder().findAndAddModules().build();

    @BeforeEach void setup() {
        jdbc=AuthTestDatabase.create();
        var provision=new TenantProvisioningService(jdbc,Clock.systemUTC(),AuthTestDatabase.storage());
        var first=provision.create("INDIVIDUAL","PASSWORD","recovery-owner@example.com","Owner",null,null,true);
        var second=provision.create("INDIVIDUAL","PASSWORD","recovery-other@example.com","Other",null,null,true);
        owner=new UserPrincipal(first.userId(),first.tenantId(),first.membershipId(),1,1,1,1,"fixture");
        other=new UserPrincipal(second.userId(),second.tenantId(),second.membershipId(),2,1,1,1,"other");
        actor=owner;
        access=mock(ServiceToolAccess.class);
        when(access.require(anyString(),anyString())).thenAnswer(ignored->actor);
        chats=new ChatServiceImpl(jdbc,access,Clock.systemUTC(),new ChatPdfExporter(),new DataSourceTransactionManager(jdbc.getDataSource()));
        conversations=new SupportConversationServiceImpl(chats,jdbc,json);
        page=chats.create();
        jdbc.execute("CREATE TABLE recovery_business_state(id INT PRIMARY KEY,writes INT NOT NULL)");
        jdbc.update("INSERT INTO recovery_business_state(id,writes) VALUES(1,0)");
    }

    @Test void oldPendingRequestsRemainVisibleAndAreNeverAutomaticallyReplayedOrExpired() {
        var request=request(1,"A long-running document request");
        conversations.begin(request);
        jdbc.update("UPDATE ai_support_turns SET created_at=? WHERE page_id=?",Timestamp.from(Instant.now().minusSeconds(86400)),page.pageId());
        var processing=conversations.processing(page.pageId());
        assertThat(processing.processing()).isTrue();
        assertThat(processing.pageId()).isEqualTo(page.pageId());
        assertThat(processing.revision()).isEqualTo(1);
        assertThat(processing.requestId()).isEqualTo(request.clientMessageId());
        assertThat(processing.startedAt()).isBefore(Instant.now().minusSeconds(86000));
        assertThat(processing.elapsedSeconds()).isGreaterThanOrEqualTo(86000);
        conflict(()->conversations.begin(request));
        conflict(()->conversations.begin(request(1,"A different new request")));
        assertThat(messageCount()).isEqualTo(1);
        assertThat(pendingCount()).isEqualTo(1);
        assertThat(writes()).isZero();
    }

    @Test void recoveryPreservesAllHistoryAndStoresAnHonestTerminalFailureReceipt() {
        var prior=request(1,"Earlier complete question");
        var saved=conversations.begin(prior);
        complete(prior,saved,"Earlier actual answer");
        var interrupted=request(1,"Interrupted request");
        var pending=conversations.begin(interrupted);
        jdbc.update("UPDATE ai_support_turns SET model_state='old pending action' WHERE page_id=? AND request_id=?",page.pageId(),interrupted.clientMessageId());
        var before=chats.messages(page.pageId(),0,50).messages();

        var recovery=conversations.recover(page.pageId(),1);

        assertThat(recovery.pageId()).isEqualTo(page.pageId());
        assertThat(recovery.revision()).isEqualTo(2);
        assertThat(recovery.recoveredRequestIds()).containsExactly(interrupted.clientMessageId());
        var after=chats.messages(page.pageId(),0,50);
        assertThat(after.messages()).hasSize(before.size()+1).containsAll(before);
        assertThat(after.revision()).isEqualTo(2);
        assertThat(after.messages().getLast().senderRole()).isEqualTo("ASSISTANT");
        var receipt=cached(interrupted);
        assertThat(receipt.assistantStatus()).isEqualTo("FAILED");
        assertThat(receipt.message()).isEqualTo(pending.message());
        assertThat(receipt.confirmation()).isNull();
        assertThat(receipt.sources()).isEmpty();
        assertThat(receipt.artifacts()).isEmpty();
        assertThat(receipt.assistantMessage().content().toLowerCase(Locale.ROOT)).contains("uncertain","may already have completed").doesNotContain("nothing changed","canceled successfully");
        assertThat(jdbc.queryForObject("SELECT model_state FROM ai_support_turns WHERE page_id=? AND request_id=?",String.class,page.pageId(),interrupted.clientMessageId())).isNull();
        assertThat(conversations.processing(page.pageId()).processing()).isFalse();
        assertThat(pendingCount()).isZero();
    }

    @Test void recoveredRequestIdsCannotBeReplayedButANewMessageCanProceedInTheSameChat() {
        var interrupted=request(1,"Request that must never repeat");
        conversations.begin(interrupted);
        conversations.recover(page.pageId(),1);
        conflict(()->conversations.begin(interrupted));
        var oldIdNewRevision=new SupportChatRequest(page.pageId(),2,interrupted.message(),interrupted.clientMessageId(),null);
        conflict(()->conversations.begin(oldIdNewRevision));
        var next=request(2,"A separate new request");
        var turn=conversations.begin(next);
        assertThat(turn.previous()).isNull();
        assertThat(turn.message().content()).isEqualTo(next.message());
        assertThat(messageCount()).isEqualTo(3);
        assertThat(pendingCount()).isEqualTo(1);
    }

    @Test void everyExplicitRecoveryAdvancesItsFenceWithoutAddingUnneededMessages() {
        var request=request(1,"Pending once");
        conversations.begin(request);
        assertThat(conversations.recover(page.pageId(),1).revision()).isEqualTo(2);
        long count=messageCount();
        var repeated=conversations.recover(page.pageId(),2);
        assertThat(repeated.revision()).isEqualTo(3);
        assertThat(repeated.recoveredRequestIds()).isEmpty();
        assertThat(messageCount()).isEqualTo(count);
        assertThat(pendingCount()).isZero();
        conflict(()->conversations.recover(page.pageId(),1));
        conflict(()->conversations.recover(page.pageId(),2));
    }

    @Test void recoveryBeforeAnOriginalPostClaimsItsReceiptFencesThatDelayedPost() {
        var delayed=request(1,"An original POST still queued before receipt insertion");
        var recovered=conversations.recover(page.pageId(),1);
        assertThat(recovered.revision()).isEqualTo(2);
        assertThat(recovered.recoveredRequestIds()).isEmpty();
        assertThat(messageCount()).isZero();
        assertThat(pendingCount()).isZero();
        conflict(()->conversations.begin(delayed));
        assertThat(messageCount()).isZero();
        assertThat(pendingCount()).isZero();
        assertThat(writes()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ai_support_turns",Long.class)).isZero();
        var next=request(2,"A genuinely new request after recovery");
        assertThat(conversations.begin(next).message().content()).isEqualTo(next.message());
        assertThat(messageCount()).isEqualTo(1);
    }

    @Test void recoveryNeverAssertsThatAnAlreadyCommittedApplicationWriteWasUndone() {
        var confirmed=new SupportChatRequest(page.pageId(),1,"Run my confirmed change",UUID.randomUUID().toString(),
                new SupportChatRequest.Action("updateBookMetadata",Map.of("bookId",7,"field","bookName","value","Reviewed"),"consumed-confirmation"));
        conversations.begin(confirmed);
        jdbc.update("UPDATE recovery_business_state SET writes=1 WHERE id=1");
        conversations.recover(page.pageId(),1);
        assertThat(writes()).isEqualTo(1);
        var receipt=cached(confirmed);
        assertThat(receipt.assistantStatus()).isEqualTo("FAILED");
        assertThat(receipt.assistantMessage().content().toLowerCase(Locale.ROOT)).contains("uncertain","may already have completed").doesNotContain("nothing changed","was undone");
        assertThat(receipt.tools()).allSatisfy(result->assertThat(result.status()).isNotEqualTo("SUCCEEDED"));
    }

    @Test void foreignUsersAndTenantsCannotReadProcessingStatusOrRecoverThePage() {
        conversations.begin(request(1,"Private pending question"));
        for(var unauthorized:List.of(other,
                new UserPrincipal(other.userId(),owner.tenantId(),other.membershipId(),2,1,1,1,"same-tenant-other-user"),
                new UserPrincipal(owner.userId(),other.tenantId(),owner.membershipId(),1,1,1,1,"foreign-tenant"))) {
            actor=unauthorized;
            missing(()->conversations.processing(page.pageId()));
            missing(()->conversations.recover(page.pageId(),1));
        }
        actor=owner;
        assertThat(conversations.processing(page.pageId()).processing()).isTrue();
        assertThat(messageCount()).isEqualTo(1);
        assertThat(revision()).isEqualTo(1);
    }

    @Test void recoveryRequiresFreshAuthorizationAndRejectsAStaleRevision() {
        conversations.begin(request(1,"Pending protected request"));
        conflict(()->conversations.recover(page.pageId(),2));
        when(access.require(anyString(),anyString())).thenThrow(AuthException.unauthorized());
        assertThatThrownBy(()->conversations.processing(page.pageId())).isInstanceOf(AuthException.class);
        assertThatThrownBy(()->conversations.recover(page.pageId(),1)).isInstanceOf(AuthException.class);
        assertThat(revision()).isEqualTo(1);
        assertThat(pendingCount()).isEqualTo(1);
        assertThat(messageCount()).isEqualTo(1);
    }

    @Test void recoveryRollsBackItsReplyReceiptAndRevisionTogetherOnFailure() {
        var request=request(1,"Pending before rollback");
        conversations.begin(request);
        var failing=spy(chats);
        doAnswer(invocation->{invocation.callRealMethod();throw new IllegalStateException("simulated recovery rollback");})
                .when(failing).advanceRevision(page.pageId(),1);
        var failedRecovery=new SupportConversationServiceImpl(failing,jdbc,json);
        assertThatThrownBy(()->failedRecovery.recover(page.pageId(),1)).isInstanceOf(IllegalStateException.class).hasMessageContaining("rollback");
        assertThat(revision()).isEqualTo(1);
        assertThat(pendingCount()).isEqualTo(1);
        assertThat(messageCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT response_json FROM ai_support_turns WHERE page_id=? AND request_id=?",String.class,page.pageId(),request.clientMessageId())).isNull();
    }

    @Test void recoveryWaitsForAnInflightMutationThenFencesEveryLateCallback() throws Exception {
        var pending=request(1,"Request with an in-flight application call");
        var turn=conversations.begin(pending);
        var entered=new CountDownLatch(1);
        var allowCommit=new CountDownLatch(1);
        var recovering=new CountDownLatch(1);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var mutation=pool.submit(()->chats.inConversation(page.pageId(),1,()->{
                entered.countDown();await(allowCommit);
                jdbc.update("UPDATE recovery_business_state SET writes=writes+1 WHERE id=1");return true;
            }));
            assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
            var recovery=pool.submit(()->{recovering.countDown();return conversations.recover(page.pageId(),1);});
            assertThat(recovering.await(10,TimeUnit.SECONDS)).isTrue();
            try {
                assertThatThrownBy(()->recovery.get(100,TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            } finally {allowCommit.countDown();}
            assertThat(mutation.get(10,TimeUnit.SECONDS)).isTrue();
            assertThat(recovery.get(10,TimeUnit.SECONDS).revision()).isEqualTo(2);
        }
        assertThat(writes()).isEqualTo(1);
        conflict(()->chats.inConversation(page.pageId(),1,()->jdbc.update("UPDATE recovery_business_state SET writes=writes+1 WHERE id=1")));
        conflict(()->complete(pending,turn,"Late response must not be inserted"));
        assertThat(writes()).isEqualTo(1);
        assertThat(messageCount()).isEqualTo(2);
    }

    @Test void finishedAttemptsOnlyReleaseTheirOwnIncompleteRequestAndIgnoreCompletedRequests() {
        var own=request(1,"Attempt interrupted before response storage");
        conversations.begin(own);
        conversations.finishAttempt(request(1,"An unrelated request"));
        assertThat(pendingCount()).isEqualTo(1);
        conversations.finishAttempt(own);
        assertThat(pendingCount()).isZero();
        assertThat(revision()).isEqualTo(2);
        var next=request(2,"A completed attempt");
        var saved=conversations.begin(next);
        complete(next,saved,"Actual completion");
        long count=messageCount();
        conversations.finishAttempt(next);
        assertThat(messageCount()).isEqualTo(count);
        assertThat(revision()).isEqualTo(2);
        assertThat(cached(next).assistantStatus()).isEqualTo("COMPLETED");
    }

    private SupportChatRequest request(long revision,String message){return new SupportChatRequest(page.pageId(),revision,message,UUID.randomUUID().toString(),null);}
    private SupportChatResponse complete(SupportChatRequest request,SupportConversationService.Turn turn,String reply) {
        return conversations.complete(request,reply,assistant->new SupportChatResponse(request.pageId(),turn.message(),assistant,"Saved","COMPLETED",request.revision(),null,List.of(),List.of(),List.of()));
    }
    private SupportChatResponse cached(SupportChatRequest request){return json.readValue(jdbc.queryForObject("SELECT response_json FROM ai_support_turns WHERE page_id=? AND request_id=?",String.class,page.pageId(),request.clientMessageId()),SupportChatResponse.class);}
    private long messageCount(){return jdbc.queryForObject("SELECT COUNT(*) FROM ai_chat_messages WHERE page_id=?",Long.class,page.pageId());}
    private long pendingCount(){return jdbc.queryForObject("SELECT COUNT(*) FROM ai_support_turns WHERE page_id=? AND response_json IS NULL",Long.class,page.pageId());}
    private long revision(){return jdbc.queryForObject("SELECT revision FROM ai_chat_pages WHERE page_id=?",Long.class,page.pageId());}
    private int writes(){return jdbc.queryForObject("SELECT writes FROM recovery_business_state WHERE id=1",Integer.class);}
    private static void conflict(Runnable operation){assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,error->assertThat(error.getStatusCode().value()).isEqualTo(409));}
    private static void missing(Runnable operation){assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,error->assertThat(error.getStatusCode().value()).isEqualTo(404));}
    private static void await(CountDownLatch latch){try{if(!latch.await(10,TimeUnit.SECONDS))throw new IllegalStateException("Timed out awaiting test coordination.");}catch(InterruptedException failure){Thread.currentThread().interrupt();throw new IllegalStateException(failure);}}
}
