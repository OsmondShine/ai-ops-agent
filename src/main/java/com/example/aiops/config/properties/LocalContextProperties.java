package com.example.aiops.config.properties;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "ops.local-context")
public class LocalContextProperties {
    private String tenantId = "demo-tenant";
    private String userId = "local-developer";
    private String environment = "dev";
    private String permissions = "OPS_AGENT_EXECUTE,OPS_RUN_READ,OPS_RUN_CANCEL,OPS_RUN_RETRY,OPS_TOOL_CATALOG_READ,OPS_METRICS_READ,OPS_LOGS_READ,OPS_K8S_READ";
    private String allowedNamespaces = "default";
    private String allowedServices = "gateway,auth-service,video-list,ticket-order";

    public String getTenantId() { return tenantId; }
    public void setTenantId(String tenantId) { this.tenantId = tenantId; }
    public String getUserId() { return userId; }
    public void setUserId(String userId) { this.userId = userId; }
    public String getEnvironment() { return environment; }
    public void setEnvironment(String environment) { this.environment = environment; }
    public String getPermissions() { return permissions; }
    public void setPermissions(String permissions) { this.permissions = permissions; }
    public String getAllowedNamespaces() { return allowedNamespaces; }
    public void setAllowedNamespaces(String allowedNamespaces) { this.allowedNamespaces = allowedNamespaces; }
    public String getAllowedServices() { return allowedServices; }
    public void setAllowedServices(String allowedServices) { this.allowedServices = allowedServices; }

    public Set<String> permissionSet() { return split(permissions); }
    public Set<String> namespaceSet() { return split(allowedNamespaces); }
    public Set<String> serviceSet() { return split(allowedServices); }

    private Set<String> split(String value) {
        if (value == null || value.isBlank()) return Set.of();
        return Stream.of(value.split(","))
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }
}
