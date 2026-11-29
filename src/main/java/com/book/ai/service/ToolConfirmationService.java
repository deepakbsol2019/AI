package com.book.ai.service;

import com.book.ai.dto.SupportChatResponse.Confirmation;
import com.book.user.security.UserPrincipal;
import java.util.Map;

public interface ToolConfirmationService {
    Confirmation issue(UserPrincipal actor,long pageId,long revision,String tool,Map<String,Object> arguments);
    Confirmation issue(UserPrincipal actor,long pageId,long revision,String tool,Map<String,Object> arguments,String summary,String requiredPhrase);
    void consume(UserPrincipal actor,long pageId,long revision,String tool,Map<String,Object> arguments,String token);
    void consume(UserPrincipal actor,long pageId,long revision,String tool,Map<String,Object> arguments,String token,String confirmationText);
}
