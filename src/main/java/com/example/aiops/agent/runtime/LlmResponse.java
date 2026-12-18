package com.example.aiops.agent.runtime;
import java.util.List;
public record LlmResponse(String content, List<ToolCall> toolCalls, String model,
                          String finishReason, Integer promptTokens, Integer completionTokens) {
    public LlmResponse {
        content = content == null ? "" : content;
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }
    public Integer totalTokens() {
        return promptTokens == null && completionTokens == null ? null
                : (promptTokens == null ? 0 : promptTokens) + (completionTokens == null ? 0 : completionTokens);
    }
}
