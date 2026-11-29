package com.book.ai.dto;

import java.time.Instant;

public record ChatMessage(long messageId, long pageId, String senderRole, String content,
        Instant createdAt, long messageOrder) { }
