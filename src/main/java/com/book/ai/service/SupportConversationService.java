package com.book.ai.service;

import com.book.ai.dto.ChatMessage;
import com.book.ai.dto.SupportChatRequest;
import com.book.ai.dto.SupportChatResponse;
import java.util.List;
import java.util.function.Function;
import java.time.Instant;

public interface SupportConversationService {
    record Turn(ChatMessage message, SupportChatResponse previous) { }
    record Processing(long pageId,long revision,boolean processing,String requestId,Instant startedAt,long elapsedSeconds,String message) { }
    record Recovery(long pageId,long revision,List<String> recoveredRequestIds,String acknowledgment) { }
    Turn begin(SupportChatRequest request);
    Processing processing(long pageId);
    Recovery recover(long pageId,long revision);
    /** Best-effort terminalization on an unexpected exit; never replays the request. */
    void finishAttempt(SupportChatRequest request);
    SupportChatResponse complete(SupportChatRequest request, String reply,
            Function<ChatMessage,SupportChatResponse> response);
    /** Server-only receipt after a confirmed mutation committed and invalidated the current session. */
    SupportChatResponse completeAfterConfirmedMutation(SupportChatRequest request,Turn turn,
            List<SupportChatResponse.ToolResult> results);
}
