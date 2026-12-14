package com.example.aiops.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 启动时校验模型网关配置。
 *
 * <p>历史问题：api-key 为空时应用能正常启动，但第一次 /diagnose 调用才会因为鉴权或网络失败而报错，
 * 且表现为无日志的 500。这里在启动阶段就把配置状态打出来，避免盲调。
 */
@Component
public class LlmConfigurationValidator implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(LlmConfigurationValidator.class);

    private final String baseUrl;
    private final String apiKey;
    private final String model;

    public LlmConfigurationValidator(
            @Value("${spring.ai.openai.base-url:}") String baseUrl,
            @Value("${spring.ai.openai.api-key:}") String apiKey,
            @Value("${spring.ai.openai.chat.model:}") String model) {
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.model = model;
    }

    @Override
    public void run(ApplicationArguments args) {
        log.info("LLM gateway config: base-url={}, model={}, api-key={}",
                baseUrl, model, apiKey == null || apiKey.isBlank() ? "MISSING" : "present");
        if (apiKey == null || apiKey.isBlank()) {
            log.warn("spring.ai.openai.api-key 为空。除本地免鉴权网关（vLLM/LiteLLM 关闭鉴权）外，"
                    + "/api/ops/agent/diagnose 会因鉴权失败返回 502 LLM_GATEWAY_FAILURE。"
                    + "请设置环境变量 LLM_API_KEY。");
        }
    }
}
