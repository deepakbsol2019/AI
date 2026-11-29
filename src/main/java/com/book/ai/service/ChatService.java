package com.book.ai.service;

import com.book.ai.dto.ChatMessage;
import com.book.ai.dto.ChatPage;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/** Private persistent conversations, shared by legacy chat management and support orchestration. */
public interface ChatService {
    String CONFIRMED_MUTATION_RECEIPT = "The confirmed application operation completed successfully. "
            + "Your permissions or session changed during that operation. Sign out and sign in again before continuing. "
            + "Review the application view before requesting another change; do not repeat the completed operation.";
    record Pages(List<ChatPage> pages, Long lastSelectedPageId) { }
    record Messages(long pageId, long revision, List<ChatMessage> messages, int number,
            int size, long totalElements, int totalPages, boolean hasOlder) { }
    record Submission(long pageId, ChatMessage message, String acknowledgment, String assistantStatus, long revision) { }
    record Deleted(Long lastSelectedPageId) { }
    record Export(String filename, byte[] bytes) { }
    Pages list();
    ChatPage create();
    ChatPage select(long pageId);
    ChatPage rename(long pageId, String name, String description, boolean updateDescription);
    Messages messages(long pageId, int page, int size);
    Submission send(long pageId, long revision, String messageText, String requestId);
    ChatMessage appendAssistantReply(long pageId, long expectedRevision, String reply);
    ChatPage clean(long pageId, long revision);
    Deleted delete(long pageId, long revision);
    Export export(long pageId);
    <T> T inConversation(long pageId, long revision, Supplier<T> operation);
    /** Advances the conversation fence while preserving every saved message. Used only by explicit/failed-turn recovery. */
    long advanceRevision(long pageId,long revision);
    /** Internal continuation only: a fixed committed-operation receipt, never general model/retrieval content. */
    <T> T recordConfirmedMutation(long pageId,long revision,Function<Supplier<ChatMessage>,T> persistReceipt);
}
