package com.ust.wallet.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ust.wallet.llm.DisabledLlm;
import com.ust.wallet.llm.LlmClient;
import com.ust.wallet.llm.LlmException;
import com.ust.wallet.llm.OpenAiCompatClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class LlmConfig {

    /** openai_compat (any OpenAI-style API: Groq, OpenRouter, Gemini, ...) or none (AI features switched off). */
    @Bean
    public LlmClient llmClient(AppProperties props, ObjectMapper mapper) {
        var llm = props.llm();
        return switch (llm.provider().toLowerCase()) {
            case "none" -> new DisabledLlm();
            case "openai_compat" -> {
                if (llm.baseUrl().isBlank() || llm.apiKey().isBlank() || llm.model().isBlank()) {
                    throw new IllegalStateException("LLM_BASE_URL, LLM_API_KEY and LLM_MODEL are required when LLM_PROVIDER=openai_compat");
                }
                yield new OpenAiCompatClient(llm.baseUrl(), llm.apiKey(), llm.model(), mapper);
            }
            default -> throw new LlmException("unknown LLM_PROVIDER " + llm.provider());
        };
    }
}
