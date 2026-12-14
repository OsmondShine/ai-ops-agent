package com.example.aiops.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "ops.prometheus")
public class PrometheusProperties {
    private String baseUrl = "http://localhost:9090";
    private String serviceLabel = "application";
    private String tenantLabel = "";
    private String environmentLabel = "";
    private String requestCountMetric = "http_server_requests_seconds_count";
    private String requestBucketMetric = "http_server_requests_seconds_bucket";
    private String heapUsedMetric = "jvm_memory_used_bytes";
    // 堆上限。不要用 jvm_gc_max_data_size_bytes：G1 下该指标在首次 GC 前恒为 0，
    // 用它算使用率会得到 0% 或除零。jvm_memory_max_bytes 里 G1 Old Gen 的值才是真实的 -Xmx。
    private String heapMaxMetric = "jvm_memory_max_bytes";
    private String gcPauseSumMetric = "jvm_gc_pause_seconds_sum";
    private String gcPauseMaxMetric = "jvm_gc_pause_seconds_max";
    private String gcPromotedMetric = "jvm_gc_memory_promoted_bytes_total";
    private String threadsLiveMetric = "jvm_threads_live_threads";
    private String threadsStatesMetric = "jvm_threads_states_threads";
    private String tomcatBusyMetric = "tomcat_threads_busy_threads";
    private String druidActiveMetric = "druid_connections_active";
    private String druidWaitingMetric = "druid_connections_waiting";

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
    public String getServiceLabel() { return serviceLabel; }
    public void setServiceLabel(String serviceLabel) { this.serviceLabel = serviceLabel; }
    public String getTenantLabel() { return tenantLabel; }
    public void setTenantLabel(String tenantLabel) { this.tenantLabel = tenantLabel; }
    public String getEnvironmentLabel() { return environmentLabel; }
    public void setEnvironmentLabel(String environmentLabel) { this.environmentLabel = environmentLabel; }
    public String getRequestCountMetric() { return requestCountMetric; }
    public void setRequestCountMetric(String requestCountMetric) { this.requestCountMetric = requestCountMetric; }
    public String getRequestBucketMetric() { return requestBucketMetric; }
    public void setRequestBucketMetric(String requestBucketMetric) { this.requestBucketMetric = requestBucketMetric; }
    public String getHeapUsedMetric() { return heapUsedMetric; }
    public void setHeapUsedMetric(String heapUsedMetric) { this.heapUsedMetric = heapUsedMetric; }
    public String getHeapMaxMetric() { return heapMaxMetric; }
    public void setHeapMaxMetric(String heapMaxMetric) { this.heapMaxMetric = heapMaxMetric; }
    public String getGcPauseSumMetric() { return gcPauseSumMetric; }
    public void setGcPauseSumMetric(String gcPauseSumMetric) { this.gcPauseSumMetric = gcPauseSumMetric; }
    public String getGcPauseMaxMetric() { return gcPauseMaxMetric; }
    public void setGcPauseMaxMetric(String gcPauseMaxMetric) { this.gcPauseMaxMetric = gcPauseMaxMetric; }
    public String getGcPromotedMetric() { return gcPromotedMetric; }
    public void setGcPromotedMetric(String gcPromotedMetric) { this.gcPromotedMetric = gcPromotedMetric; }
    public String getThreadsLiveMetric() { return threadsLiveMetric; }
    public void setThreadsLiveMetric(String threadsLiveMetric) { this.threadsLiveMetric = threadsLiveMetric; }
    public String getThreadsStatesMetric() { return threadsStatesMetric; }
    public void setThreadsStatesMetric(String threadsStatesMetric) { this.threadsStatesMetric = threadsStatesMetric; }
    public String getTomcatBusyMetric() { return tomcatBusyMetric; }
    public void setTomcatBusyMetric(String tomcatBusyMetric) { this.tomcatBusyMetric = tomcatBusyMetric; }
    public String getDruidActiveMetric() { return druidActiveMetric; }
    public void setDruidActiveMetric(String druidActiveMetric) { this.druidActiveMetric = druidActiveMetric; }
    public String getDruidWaitingMetric() { return druidWaitingMetric; }
    public void setDruidWaitingMetric(String druidWaitingMetric) { this.druidWaitingMetric = druidWaitingMetric; }
}
