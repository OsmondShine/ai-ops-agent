package com.example.aiops.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "ops.agent")
public class AgentProperties {
    private int defaultLookbackMinutes = 30;
    private int maxLookbackMinutes = 120;

    public int getDefaultLookbackMinutes() { return defaultLookbackMinutes; }
    public void setDefaultLookbackMinutes(int defaultLookbackMinutes) { this.defaultLookbackMinutes = defaultLookbackMinutes; }
    public int getMaxLookbackMinutes() { return maxLookbackMinutes; }
    public void setMaxLookbackMinutes(int maxLookbackMinutes) { this.maxLookbackMinutes = maxLookbackMinutes; }
}
