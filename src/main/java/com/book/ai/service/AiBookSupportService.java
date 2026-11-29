package com.book.ai.service;

import com.book.ai.dto.SupportChatRequest;
import com.book.ai.dto.SupportChatResponse;

public interface AiBookSupportService {

	String bookRagPipeline(String chatMsg);

    SupportChatResponse chat(SupportChatRequest request);

}
