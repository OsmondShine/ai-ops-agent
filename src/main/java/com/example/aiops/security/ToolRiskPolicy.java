package com.example.aiops.security;

import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.tool.ToolDescriptor;
import com.example.aiops.tool.ToolRiskLevel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ToolRiskPolicy {
    private final boolean writeToolsEnabled;
    private final boolean productionWriteEnabled;
    private final boolean destructiveToolsEnabled;
    private final boolean distributedEnabled;
    private final String policyVersion;

    public ToolRiskPolicy(
            @Value("${ops.agent.security.write-tools-enabled:false}") boolean writeToolsEnabled,
            @Value("${ops.agent.security.production-write-enabled:false}") boolean productionWriteEnabled,
            @Value("${ops.agent.security.destructive-tools-enabled:false}") boolean destructiveToolsEnabled,
            @Value("${ops.agent.distributed.enabled:false}") boolean distributedEnabled,
            @Value("${ops.agent.security.policy-version:v1}") String policyVersion) {
        this.writeToolsEnabled = writeToolsEnabled;
        this.productionWriteEnabled = productionWriteEnabled;
        this.destructiveToolsEnabled = destructiveToolsEnabled;
        this.distributedEnabled = distributedEnabled;
        this.policyVersion = policyVersion;
    }

    public int requiredApprovals(ToolRiskLevel risk) {
        return risk == ToolRiskLevel.DESTRUCTIVE ? 2 : 1;
    }

    public String policyVersion() { return policyVersion; }

    public void requireEnabled(ToolExecutionContext caller, ToolDescriptor tool) {
        if (tool.riskLevel() == ToolRiskLevel.READ_ONLY) return;
        if (!distributedEnabled) throw new SecurityException("Human-approved write execution requires distributed mode");
        if (!writeToolsEnabled) throw new SecurityException("Write tools are disabled by runtime policy");
        if (isProduction(caller.environment()) && !productionWriteEnabled) {
            throw new SecurityException("Production write tools are disabled by runtime policy");
        }
        if (tool.riskLevel() == ToolRiskLevel.DESTRUCTIVE && !destructiveToolsEnabled) {
            throw new SecurityException("Destructive tools are disabled by runtime policy");
        }
        if (!caller.permissions().containsAll(tool.requiredPermissions())) {
            throw new SecurityException("Caller lacks the tool's required permissions");
        }
    }

    private boolean isProduction(String environment) {
        return "prod".equalsIgnoreCase(environment) || "production".equalsIgnoreCase(environment);
    }
}
