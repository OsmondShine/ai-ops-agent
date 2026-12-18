package com.example.aiops.agent.runtime;
import com.example.aiops.context.ToolExecutionContext;
import java.util.List;
public record LlmRequest(List<AgentMessage> messages, ToolExecutionContext context) {
    public LlmRequest { messages = List.copyOf(messages); }
}
