package com.example.aiops.context;

import com.example.aiops.config.properties.LocalContextProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="ops.agent.security.auth-mode",havingValue="local",matchIfMissing=true)
public class LocalOpsCallerContextProvider implements OpsCallerContextProvider {

    private final LocalContextProperties properties;

    public LocalOpsCallerContextProvider(LocalContextProperties properties) {
        this.properties = properties;
    }

    @Override
    public ToolExecutionContext current() {
        return new ToolExecutionContext(
                properties.getTenantId(),
                properties.getUserId(),
                properties.getEnvironment(),
                properties.permissionSet(),
                properties.namespaceSet(),
                properties.serviceSet(),
                120,
                ""
        );
    }
}
