package com.example.aiops.tool;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class ToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);

    private final Map<String, AgentTool> tools;

    public ToolRegistry(List<AgentTool> discoveredTools) {
        Map<String, AgentTool> index = new LinkedHashMap<>();
        for (AgentTool tool : discoveredTools) {
            String name = tool.descriptor().name();
            if (index.putIfAbsent(name, tool) != null) {
                log.error("Duplicate tool registration rejected: name={}", name);
                throw new IllegalStateException("Duplicate AgentTool name: " + name);
            }
        }
        this.tools = Map.copyOf(index);
        log.info("Registered tools: count={}, names={}", index.size(), index.keySet());
        index.values().forEach(tool -> log.debug("Tool registration detail: name={}, risk={}, timeoutMs={}, permissions={}",
                tool.descriptor().name(), tool.descriptor().riskLevel(),
                tool.descriptor().timeout().toMillis(), tool.descriptor().requiredPermissions()));
    }

    public AgentTool getRequired(String name) {
        AgentTool tool = tools.get(name);
        if (tool == null) {
            throw new IllegalArgumentException("Tool is not registered: " + name);
        }
        return tool;
    }

    public List<ToolDescriptor> descriptors() {
        return tools.values().stream().map(AgentTool::descriptor).toList();
    }
}
