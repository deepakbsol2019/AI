package com.book.ai.support;

import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;

/** Conservative shared estimate; the configured model's tokenizer can differ from CL100K. */
public final class AiTokenBudget {
    private static final JTokkitTokenCountEstimator TOKENS=new JTokkitTokenCountEstimator();
    private AiTokenBudget(){ }
    public static int estimate(String text){return TOKENS.estimate(text);}
}
