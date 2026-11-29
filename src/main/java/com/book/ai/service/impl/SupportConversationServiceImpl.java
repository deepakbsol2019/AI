package com.book.ai.service.impl;

import com.book.ai.dto.ChatMessage;
import com.book.ai.dto.SupportChatRequest;
import com.book.ai.dto.SupportChatResponse;
import com.book.ai.service.ChatService;
import com.book.ai.service.SupportConversationService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** Durable request receipts prevent transport retries from repeating model calls or application writes. */
@Service
public class SupportConversationServiceImpl implements SupportConversationService {
    public static final String INTERRUPTED_REPLY="The previous request was closed without replaying it. Completion could not be confirmed; its outcome is uncertain. "
            +"An application change may already have completed; check the affected application view before repeating it. Your chat history has been kept.";
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(SupportConversationServiceImpl.class);
    private final ChatService chats;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    public SupportConversationServiceImpl(ChatService chats, JdbcTemplate jdbc, ObjectMapper json) {
        this(chats,jdbc,json,Clock.systemUTC());
    }
    @Autowired
    public SupportConversationServiceImpl(ChatService chats,JdbcTemplate jdbc,ObjectMapper json,Clock clock) {
        this.chats=chats;this.jdbc=jdbc;this.json=json;this.clock=clock;
    }
    @Override public Turn begin(SupportChatRequest request) {
        validate(request);
        String fingerprint=digest(json.writeValueAsString(request));
        return chats.inConversation(request.pageId(),request.revision(),()->{
            var existing=jdbc.queryForList("SELECT request_fingerprint,response_json FROM ai_support_turns WHERE page_id=? AND request_id=?",
                    request.pageId(),request.clientMessageId());
            if(!existing.isEmpty()) {
                var row=existing.getFirst();
                if(!fingerprint.equals(row.get("request_fingerprint")))throw conflict("This request ID was already used with different message or action parameters.");
                if(row.get("response_json")==null)throw conflict("This request is still processing. Check its status, or use Stop waiting to close it without replaying the operation.");
                var previous=json.readValue(row.get("response_json").toString(),SupportChatResponse.class);
                return new Turn(previous.message(),previous);
            }
            if(jdbc.queryForObject("SELECT COUNT(*) FROM ai_support_turns WHERE page_id=? AND revision=? AND response_json IS NULL",Long.class,
                    request.pageId(),request.revision())>0)
                throw conflict("A request is already processing in this chat. Check its status, or use Stop waiting to close it without replaying the operation.");
            var saved=chats.send(request.pageId(),request.revision(),request.message(),request.clientMessageId());
            jdbc.update("INSERT INTO ai_support_turns(page_id,request_id,revision,request_fingerprint,user_message_id,created_at) VALUES(?,?,?,?,?,CURRENT_TIMESTAMP)",
                    request.pageId(),request.clientMessageId(),request.revision(),fingerprint,saved.message().messageId());
            return new Turn(saved.message(),null);
        });
    }
    @Override public Processing processing(long pageId) {
        long revision=chats.messages(pageId,0,1).revision();
        return chats.inConversation(pageId,revision,()->{
            var rows=jdbc.query("SELECT request_id,created_at FROM ai_support_turns WHERE page_id=? AND revision=? AND response_json IS NULL ORDER BY user_message_id LIMIT 1",
                    (rs,index)->{
                        var created=rs.getTimestamp("created_at").toInstant();
                        return new Processing(pageId,revision,true,rs.getString("request_id"),created,
                                Math.max(0,Duration.between(created,clock.instant()).getSeconds()),
                                "A reply is still marked as processing. Keep waiting, check its status, or use Stop waiting. Any requested application change may already have completed.");
                    },pageId,revision);
            return rows.isEmpty()?new Processing(pageId,revision,false,null,null,0,"No reply is processing."):rows.getFirst();
        });
    }
    @Override public Recovery recover(long pageId,long revision) {
        return chats.inConversation(pageId,revision,()->recoverLocked(pageId,revision,null));
    }
    /** Caller owns the private page lock; closing the receipt and advancing its fence is one transaction. */
    private Recovery recoverLocked(long pageId,long revision,String onlyRequest) {
        var rows=jdbc.queryForList("SELECT request_id,user_message_id FROM ai_support_turns WHERE page_id=? AND revision=? AND response_json IS NULL ORDER BY user_message_id",pageId,revision);
        if(onlyRequest!=null && rows.stream().noneMatch(row->onlyRequest.equals(row.get("request_id"))))
            return new Recovery(pageId,revision,List.of(),"No unfinished reply remains for this request.");
        if(rows.isEmpty()) {
            // A queued POST may not have claimed its receipt yet. Explicit Stop waiting must fence it too.
            long next=chats.advanceRevision(pageId,revision);
            return new Recovery(pageId,next,List.of(),"Stopped waiting and fenced earlier replies. No unfinished receipt was found; your saved history was kept and no operation was replayed.");
        }
        if(revision==Long.MAX_VALUE)throw conflict("This conversation cannot allocate another revision.");
        var recovered=new ArrayList<String>();
        for(var row:rows) {
            long messageId=((Number)row.get("user_message_id")).longValue();
            var user=jdbc.queryForObject("SELECT message_id,page_id,sender_role,content,created_at,message_order FROM ai_chat_messages WHERE message_id=? AND page_id=?",
                    (rs,index)->new ChatMessage(rs.getLong("message_id"),rs.getLong("page_id"),rs.getString("sender_role"),rs.getString("content"),rs.getTimestamp("created_at").toInstant(),rs.getLong("message_order")),messageId,pageId);
            var assistant=chats.appendAssistantReply(pageId,revision,INTERRUPTED_REPLY);
            var response=new SupportChatResponse(pageId,user,assistant,"Previous request closed without replay. Check the application before repeating a change.","FAILED",revision+1,null,List.of(),List.of(),List.of());
            String requestId=row.get("request_id").toString();
            if(jdbc.update("UPDATE ai_support_turns SET response_json=?,model_state=NULL WHERE page_id=? AND request_id=? AND revision=? AND response_json IS NULL",
                    json.writeValueAsString(response),pageId,requestId,revision)!=1)throw conflict("The pending request changed during recovery. Check its status again.");
            recovered.add(requestId);
        }
        long next=chats.advanceRevision(pageId,revision);
        return new Recovery(pageId,next,List.copyOf(recovered),"Stopped waiting for the previous reply. Chat history was kept; no operation was replayed.");
    }
    @Override public void finishAttempt(SupportChatRequest request) {
        try {
            chats.inConversation(request.pageId(),request.revision(),()->{
                recoverLocked(request.pageId(),request.revision(),request.clientMessageId());return null;
            });
        } catch(RuntimeException unavailable) {
            // A revoked session, Clean/Delete or database outage must not mask the original outcome.
            // The authenticated recovery endpoint remains available after reconnect/sign-in.
            LOG.debug("Unable to finalize support request {} on page {}; check status or recover after reconnecting.",request.clientMessageId(),request.pageId());
        }
    }
    @Override public SupportChatResponse complete(SupportChatRequest request,String reply,Function<ChatMessage,SupportChatResponse> response) {
        return chats.inConversation(request.pageId(),request.revision(),()->{
            var rows=jdbc.queryForList("SELECT response_json FROM ai_support_turns WHERE page_id=? AND request_id=? AND revision=?",
                    request.pageId(),request.clientMessageId(),request.revision());
            if(rows.size()!=1)throw conflict("This conversation changed while the request was running. Reload the chat.");
            if(rows.getFirst().get("response_json")!=null)return json.readValue(rows.getFirst().get("response_json").toString(),SupportChatResponse.class);
            ChatMessage assistant=chats.appendAssistantReply(request.pageId(),request.revision(),reply);
            var value=response.apply(assistant);
            jdbc.update("UPDATE ai_support_turns SET response_json=? WHERE page_id=? AND request_id=?",json.writeValueAsString(value),request.pageId(),request.clientMessageId());
            return value;
        });
    }

    /** No model content, retrieval or service execution is accepted on this narrowly scoped continuation. */
    @Override public SupportChatResponse completeAfterConfirmedMutation(SupportChatRequest request,Turn turn,
            List<SupportChatResponse.ToolResult> results) {
        validate(request);
        if(turn==null || turn.previous()!=null || turn.message()==null || turn.message().messageId()<=0
                || turn.message().pageId()!=request.pageId() || !"USER".equals(turn.message().senderRole())
                || !request.message().equals(turn.message().content()))throw invalid("A matching saved user turn is required for the committed-operation receipt.");
        if(request.action()==null || request.action().confirmationToken()==null || request.action().confirmationToken().isBlank())
            throw invalid("A confirmed application action is required for this receipt.");
        var safeResults=receiptResults(request.action().tool(),results);
        String fingerprint=digest(json.writeValueAsString(request));
        return chats.recordConfirmedMutation(request.pageId(),request.revision(),appendReceipt->{
            var rows=jdbc.queryForList("""
                    SELECT t.request_fingerprint,t.user_message_id,t.response_json,m.content,m.sender_role,m.request_id
                    FROM ai_support_turns t JOIN ai_chat_messages m ON m.message_id=t.user_message_id AND m.page_id=t.page_id
                    WHERE t.page_id=? AND t.request_id=? AND t.revision=?
                    """,request.pageId(),request.clientMessageId(),request.revision());
            if(rows.size()!=1)throw conflict("The saved turn for this committed-operation receipt was not found.");
            var saved=rows.getFirst();
            if(!fingerprint.equals(saved.get("request_fingerprint"))
                    || !(saved.get("user_message_id") instanceof Number messageId) || messageId.longValue()!=turn.message().messageId()
                    || !"USER".equals(saved.get("sender_role")) || !request.message().equals(saved.get("content"))
                    || !request.clientMessageId().equals(saved.get("request_id")))
                throw conflict("The committed-operation receipt does not match the saved request and user message.");
            if(saved.get("response_json")!=null) {
                var cached=json.readValue(saved.get("response_json").toString(),SupportChatResponse.class);
                if(cached.pageId()!=request.pageId() || cached.revision()!=request.revision() || cached.message()==null
                        || cached.message().messageId()!=turn.message().messageId() || cached.assistantMessage()==null
                        || !ChatService.CONFIRMED_MUTATION_RECEIPT.equals(cached.assistantMessage().content())
                        || !"COMPLETED".equals(cached.assistantStatus()) || cached.confirmation()!=null
                        || cached.sources()==null || !cached.sources().isEmpty() || cached.artifacts()==null || !cached.artifacts().isEmpty()
                        || !safeResults.equals(cached.tools()))
                    throw conflict("This turn already has a different completed response. Sign in again to review it.");
                return cached;
            }
            ChatMessage assistant=appendReceipt.get();
            var completed=new SupportChatResponse(request.pageId(),turn.message(),assistant,
                    "Confirmed operation receipt saved. Sign out and sign in again before continuing.","COMPLETED",request.revision(),
                    null,List.of(),safeResults,List.of());
            if(jdbc.update("""
                    UPDATE ai_support_turns SET response_json=?,model_state=NULL
                    WHERE page_id=? AND request_id=? AND revision=? AND request_fingerprint=? AND user_message_id=? AND response_json IS NULL
                    """,json.writeValueAsString(completed),request.pageId(),request.clientMessageId(),request.revision(),fingerprint,turn.message().messageId())!=1)
                throw conflict("The saved request changed while recording its committed-operation receipt.");
            return completed;
        });
    }

    private static List<SupportChatResponse.ToolResult> receiptResults(String confirmedTool,List<SupportChatResponse.ToolResult> results) {
        if(results==null || results.isEmpty() || results.size()>25)throw invalid("Actual tool outcomes are required for this receipt.");
        Set<String> statuses=Set.of("SUCCEEDED","FAILED","NEEDS_INPUT","CONFIRMATION_REQUIRED");
        for(var result:results)if(result==null || result.name()==null || !result.name().matches("[A-Za-z_][A-Za-z0-9_]{0,127}")
                || result.status()==null || !statuses.contains(result.status()))throw invalid("The committed-operation receipt contains an invalid tool outcome.");
        if(results.stream().noneMatch(result->result.name().equals(confirmedTool) && result.status().equals("SUCCEEDED")))
            throw invalid("The confirmed action has no successful committed tool outcome.");
        // Names/statuses are the actual registry outcomes. Arbitrary result/error/model strings never enter this continuation.
        return results.stream().map(result->new SupportChatResponse.ToolResult(result.name(),result.status(),switch(result.status()) {
            case "SUCCEEDED"->"The application service completed this call.";
            case "CONFIRMATION_REQUIRED"->"This additional action was not executed; it requires a fresh review.";
            case "NEEDS_INPUT"->"This additional call requires more input.";
            default->"This additional call failed; no successful completion is confirmed.";
        })).toList();
    }
    private static void validate(SupportChatRequest request) {
        if(request==null || request.pageId()<=0 || request.revision()<=0 || request.message()==null || request.message().isBlank()
                || request.message().length()>32000)throw invalid("Provide a positive page ID, current revision and a message of 1 to 32000 characters.");
        try { if(request.clientMessageId()==null || !UUID.fromString(request.clientMessageId()).toString().equals(request.clientMessageId()))throw new IllegalArgumentException(); }
        catch(IllegalArgumentException failure){throw invalid("clientMessageId must be a canonical UUID.");}
        if(request.action()!=null && (request.action().tool()==null || request.action().tool().isBlank() || request.action().arguments()==null))
            throw invalid("An action requires a registered tool name and an arguments object.");
    }
    public static String digest(String value) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    private static ResponseStatusException invalid(String message){return new ResponseStatusException(HttpStatus.BAD_REQUEST,message);}
    private static ResponseStatusException conflict(String message){return new ResponseStatusException(HttpStatus.CONFLICT,message);}
}
