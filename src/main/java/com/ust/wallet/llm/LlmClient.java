package com.ust.wallet.llm;

/** One small interface in front of any LLM provider. The rest of the app only sees complete(). */
public interface LlmClient {
    /**
     * Returns the model's raw text reply.
     * @param system our instructions (trusted)
     * @param user   untrusted DATA (a JSON document); never concatenated into the instructions
     */
    String complete(String system, String user) throws LlmException;
}
