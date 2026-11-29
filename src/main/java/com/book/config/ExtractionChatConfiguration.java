package com.book.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.SafeGuardAdvisor;
import org.springframework.beans.factory.annotation.Value;
import java.util.Arrays;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ExtractionChatConfiguration {
    @Bean
    public ChatClient chatClient(ChatClient.Builder builder,@Value("${app.ai.restricted-keywords:}") String restrictedKeywords) {
        // Upload extraction is shared functionality. Never log PDF prompts or model responses.
        var keywords=Arrays.stream(restrictedKeywords.split(",")).map(String::trim).filter(value->!value.isEmpty()).toList();
        return builder.defaultAdvisors(SafeGuardAdvisor.builder().sensitiveWords(keywords)
                .failureResponse("Your message contains restricted keywords. Please rephrase it.").build()).build();
    }
}
