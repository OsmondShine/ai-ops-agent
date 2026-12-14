package com.example.aiops.config.properties;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "ops.kubernetes")
public class KubernetesProperties {
    private String baseUrl = "https://kubernetes.default.svc";
    private String bearerToken = "";
    private String tokenFile = "/var/run/secrets/kubernetes.io/serviceaccount/token";
    private String caFile = "/var/run/secrets/kubernetes.io/serviceaccount/ca.crt";
    private String allowedNamespaces = "default";

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
    public String getBearerToken() { return bearerToken; }
    public void setBearerToken(String bearerToken) { this.bearerToken = bearerToken; }
    public String getTokenFile() { return tokenFile; }
    public void setTokenFile(String tokenFile) { this.tokenFile = tokenFile; }
    public String getCaFile() { return caFile; }
    public void setCaFile(String caFile) { this.caFile = caFile; }
    public String getAllowedNamespaces() { return allowedNamespaces; }
    public void setAllowedNamespaces(String allowedNamespaces) { this.allowedNamespaces = allowedNamespaces; }

    public Set<String> allowedNamespaceSet() {
        if (allowedNamespaces == null || allowedNamespaces.isBlank()) {
            return Set.of();
        }
        return Stream.of(allowedNamespaces.split(","))
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }
}
