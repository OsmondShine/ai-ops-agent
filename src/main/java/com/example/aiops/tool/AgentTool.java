package com.example.aiops.tool;

import com.example.aiops.context.ToolExecutionContext;
import java.util.Map;

public interface AgentTool {
    ToolDescriptor descriptor();

    Map<String, Object> execute(Map<String, Object> arguments,
                                 ToolExecutionContext context);
}
