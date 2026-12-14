package com.example.aiops.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "ops.elasticsearch")
public class ElasticsearchProperties {
    private String baseUrl = "http://localhost:9200";
    // 逗号分隔多个模式。只写 logs-* 的话，order-standalone 这类独立服务的
    // order-access-* / order-app-* 索引完全查不到，AI 会报"没有日志"，
    // 但其实是索引模式没覆盖，不是真的没日志。
    private String indexPattern = "logs-*,order-*";
    private String serviceField = "service.name";
    private String timestampField = "@timestamp";
    private String messageField = "message";
    private String tenantField = "";
    private String environmentField = "";
    private String apiKey = "";
    private String username = "";
    private String password = "";

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
    public String getIndexPattern() { return indexPattern; }
    public void setIndexPattern(String indexPattern) { this.indexPattern = indexPattern; }
    public String getServiceField() { return serviceField; }
    public void setServiceField(String serviceField) { this.serviceField = serviceField; }
    public String getTimestampField() { return timestampField; }
    public void setTimestampField(String timestampField) { this.timestampField = timestampField; }
    public String getMessageField() { return messageField; }
    public void setMessageField(String messageField) { this.messageField = messageField; }
    public String getTenantField() { return tenantField; }
    public void setTenantField(String tenantField) { this.tenantField = tenantField; }
    public String getEnvironmentField() { return environmentField; }
    public void setEnvironmentField(String environmentField) { this.environmentField = environmentField; }
    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey; }
    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }
    public String getPassword() { return password; }
    public void setPassword(String password) { this.password = password; }
}
