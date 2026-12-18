package com.example.aiops.config.properties;
import org.springframework.boot.context.properties.ConfigurationProperties;
@ConfigurationProperties(prefix = "ops.agent")
public class AgentProperties {
    private int defaultLookbackMinutes=30, maxLookbackMinutes=120;
    private int maxLlmIterations=8, maxToolCalls=8, maxExecutionSeconds=600, maxLlmCallSeconds=120;
    private int maxTotalTokens=32000, maxMessages=64, maxToolCallArgumentsBytes=16384, maxToolResultBytes=32768;
    private int maxAutomaticRetries=2, retryInitialDelayMillis=500, retryMaxDelayMillis=4000;
    public int getDefaultLookbackMinutes(){return defaultLookbackMinutes;}
    public void setDefaultLookbackMinutes(int v){defaultLookbackMinutes=v;}
    public int getMaxLookbackMinutes(){return maxLookbackMinutes;}
    public void setMaxLookbackMinutes(int v){maxLookbackMinutes=v;}
    public int getMaxLlmIterations(){return maxLlmIterations;}
    public void setMaxLlmIterations(int v){maxLlmIterations=v;}
    public int getMaxToolCalls(){return maxToolCalls;}
    public void setMaxToolCalls(int v){maxToolCalls=v;}
    public int getMaxExecutionSeconds(){return maxExecutionSeconds;}
    public void setMaxExecutionSeconds(int v){maxExecutionSeconds=v;}
    public int getMaxLlmCallSeconds(){return maxLlmCallSeconds;}
    public void setMaxLlmCallSeconds(int v){maxLlmCallSeconds=v;}
    public int getMaxTotalTokens(){return maxTotalTokens;}
    public void setMaxTotalTokens(int v){maxTotalTokens=v;}
    public int getMaxMessages(){return maxMessages;}
    public void setMaxMessages(int v){maxMessages=v;}
    public int getMaxToolCallArgumentsBytes(){return maxToolCallArgumentsBytes;}
    public void setMaxToolCallArgumentsBytes(int v){maxToolCallArgumentsBytes=v;}
    public int getMaxAutomaticRetries(){return maxAutomaticRetries;}
    public void setMaxAutomaticRetries(int v){maxAutomaticRetries=v;}
    public int getRetryInitialDelayMillis(){return retryInitialDelayMillis;}
    public void setRetryInitialDelayMillis(int v){retryInitialDelayMillis=v;}
    public int getRetryMaxDelayMillis(){return retryMaxDelayMillis;}
    public void setRetryMaxDelayMillis(int v){retryMaxDelayMillis=v;}
    public int getMaxToolResultBytes(){return maxToolResultBytes;}
    public void setMaxToolResultBytes(int v){maxToolResultBytes=v;}
}
