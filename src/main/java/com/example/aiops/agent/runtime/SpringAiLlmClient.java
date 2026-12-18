package com.example.aiops.agent.runtime;

import com.example.aiops.tool.OpsAiTools;
import java.util.List;
import org.springframework.ai.chat.client.AdvisorParams;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Component;

/** Spring AI adapter. Automatic ToolCallingAdvisor registration is disabled per request. */
@Component
public class SpringAiLlmClient implements LlmClient {
    private final ChatClient chatClient;
    private final OpsAiTools tools;

    public SpringAiLlmClient(ChatClient.Builder builder, OpsAiTools tools) {
        this.chatClient = builder.build();
        this.tools = tools;
    }

    @Override
    public LlmResponse complete(LlmRequest request) {
        List<Message> messages = request.messages().stream().map(this::toSpringMessage).toList();
        ChatResponse response = chatClient.prompt()
                .messages(messages)
                .tools(tools)
                .toolContext(request.context().toMap())
                .advisors(AdvisorParams.toolCallingAdvisorAutoRegister(false))
                .call()
                .chatResponse();
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            throw new IllegalStateException("LLM returned an empty response");
        }
        AssistantMessage output = response.getResult().getOutput();
        List<ToolCall> calls = output.getToolCalls().stream()
                .map(c -> new ToolCall(c.id(), c.type(), c.name(), c.arguments())).toList();
        Usage usage = response.getMetadata() == null ? null : response.getMetadata().getUsage();
        Object finish = response.getMetadata() == null ? null : response.getMetadata().get("finishReason");
        return new LlmResponse(output.getText(), calls,
                response.getMetadata() == null ? null : response.getMetadata().getModel(),
                finish == null ? null : finish.toString(),
                usage == null ? null : usage.getPromptTokens(),
                usage == null ? null : usage.getCompletionTokens());
    }

    private Message toSpringMessage(AgentMessage message) {
        return switch (message.role()) {
            case "SYSTEM" -> new SystemMessage(message.content());
            case "USER" -> new UserMessage(message.content());
            case "ASSISTANT" -> AssistantMessage.builder()
                    .content(message.content())
                    .toolCalls(message.toolCalls().stream().map(c -> new AssistantMessage.ToolCall(
                            c.id(), c.type() == null ? "function" : c.type(), c.name(), c.argumentsJson())).toList())
                    .build();
            case "TOOL" -> ToolResponseMessage.builder()
                    .responses(List.of(new ToolResponseMessage.ToolResponse(
                            message.toolCallId(), message.toolName(), message.content())))
                    .build();
            default -> throw new IllegalArgumentException("Unsupported Agent message role: " + message.role());
        };
    }
}
