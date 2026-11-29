package com.book.ai.dto;

import java.util.Map;

/** Owner and tenant are always derived from the authenticated request, never this payload. */
public record SupportChatRequest(long pageId, long revision, String message, String clientMessageId, Action action) {
    public record Action(String tool, Map<String,Object> arguments, String confirmationToken,String confirmationText) {
        public Action(String tool,Map<String,Object> arguments,String confirmationToken){this(tool,arguments,confirmationToken,null);}
    }
}
