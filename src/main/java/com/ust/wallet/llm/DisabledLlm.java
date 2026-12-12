package com.ust.wallet.llm;

/** Used when LLM_PROVIDER=none. Every call fails cleanly, so Q&A answers "unsupported" and flag explanations wait for a provider. */
public class DisabledLlm implements LlmClient {
    @Override
    public String complete(String system, String user) {
        throw new LlmException("no LLM provider configured");
    }
}
