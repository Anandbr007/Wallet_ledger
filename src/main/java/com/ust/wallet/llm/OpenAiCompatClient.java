package com.ust.wallet.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Adapter for any provider that speaks the OpenAI chat-completions protocol. JDK HttpClient only, no extra dependency.
 * Free-tier providers that work with this:
 *   Groq        LLM_BASE_URL=https://api.groq.com/openai/v1
 *   OpenRouter  LLM_BASE_URL=https://openrouter.ai/api/v1            (pick a model whose id ends in :free)
 *   Gemini      LLM_BASE_URL=https://generativelanguage.googleapis.com/v1beta/openai
 * Free model names change often; take a current one from the provider's model list.
 */
public class OpenAiCompatClient implements LlmClient {
    private final URI url;
    private final String apiKey;
    private final String model;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public OpenAiCompatClient(String baseUrl, String apiKey, String model, ObjectMapper mapper) {
        this.url = URI.create(baseUrl.replaceAll("/+$", "") + "/chat/completions");
        this.apiKey = apiKey;
        this.model = model;
        this.mapper = mapper;
    }

    @Override
    public String complete(String system, String user) {
        try {
            String payload = mapper.writeValueAsString(Map.of(
                    "model", model, "temperature", 0, "max_tokens", 400,
                    "messages", List.of(Map.of("role", "system", "content", system), Map.of("role", "user", "content", user))));
            HttpRequest req = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json").header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(payload)).build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() / 100 != 2) throw new LlmException("LLM call failed: HTTP " + res.statusCode());
            JsonNode content = mapper.readTree(res.body()).path("choices").path(0).path("message").path("content");
            return content.isMissingNode() || content.isNull() ? "" : content.asText();
        } catch (IOException e) {
            throw new LlmException("LLM call failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("LLM call interrupted", e);
        }
    }
}
