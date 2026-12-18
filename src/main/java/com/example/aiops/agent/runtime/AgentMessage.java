package com.example.aiops.agent.runtime;
import java.util.List;
public record AgentMessage(String role, String content, List<ToolCall> toolCalls,
                           String toolCallId, String toolName) {
    public AgentMessage {
        role = role == null ? "USER" : role;
        content = content == null ? "" : content;
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }
    public static AgentMessage system(String text) { return new AgentMessage("SYSTEM", text, List.of(), null, null); }
    public static AgentMessage user(String text) { return new AgentMessage("USER", text, List.of(), null, null); }
    public static AgentMessage assistant(String text, List<ToolCall> calls) { return new AgentMessage("ASSISTANT", text, calls, null, null); }
    public static AgentMessage tool(String id, String name, String text) { return new AgentMessage("TOOL", text, List.of(), id, name); }
}
