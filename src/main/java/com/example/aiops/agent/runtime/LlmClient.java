package com.example.aiops.agent.runtime;
public interface LlmClient {
    LlmResponse complete(LlmRequest request);
}
