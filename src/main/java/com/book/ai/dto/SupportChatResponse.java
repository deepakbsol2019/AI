package com.book.ai.dto;

import java.util.List;
import java.util.Map;

public record SupportChatResponse(long pageId, ChatMessage message, ChatMessage assistantMessage,
        String acknowledgment, String assistantStatus, long revision, Confirmation confirmation,
        List<Source> sources, List<ToolResult> tools, List<Artifact> artifacts) {
    public record Confirmation(String token, String tool, Map<String,Object> arguments, String summary,String requiredPhrase) {
        public Confirmation(String token,String tool,Map<String,Object> arguments,String summary){this(token,tool,arguments,summary,null);}
    }
    public record Source(long bookId, Long topicId, String title, Integer page, String excerpt) { }
    public record ToolResult(String name, String status, String summary) { }
    public record Artifact(String name, String url, String mediaType) { }
}
