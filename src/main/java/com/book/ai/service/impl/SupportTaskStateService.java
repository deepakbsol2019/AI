package com.book.ai.service.impl;

import com.book.ai.dto.SupportChatRequest;
import com.book.ai.service.ChatService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Keeps the existing prompt's collected form/ID snapshot without displaying JSON as assistant prose. */
@Component
public class SupportTaskStateService {
    private final ChatService chats;
    private final JdbcTemplate jdbc;
    public SupportTaskStateService(ChatService chats,JdbcTemplate jdbc){this.chats=chats;this.jdbc=jdbc;}
    public String latest(long page,long revision) {
        return chats.inConversation(page,revision,()->{
            var rows=jdbc.queryForList("SELECT model_state FROM ai_support_turns WHERE page_id=? AND revision=? AND response_json IS NOT NULL ORDER BY user_message_id DESC LIMIT 1",
                    String.class,page,revision);
            return rows.isEmpty()?null:rows.getFirst();
        });
    }
    public void remember(SupportChatRequest request,String state) {
        if(state==null || state.length()>32000)return;
        chats.inConversation(request.pageId(),request.revision(),()->{
            jdbc.update("UPDATE ai_support_turns SET model_state=? WHERE page_id=? AND request_id=? AND revision=? AND response_json IS NULL",
                    state,request.pageId(),request.clientMessageId(),request.revision());
            return null;
        });
    }
}
