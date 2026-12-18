package com.example.aiops.agent.runtime;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
@Configuration
public class LlmExecutorConfiguration {
    @Bean(name = "llmCallExecutor", destroyMethod = "shutdown")
    ExecutorService llmCallExecutor() {
        return new ThreadPoolExecutor(4,4,0L,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(16),r -> {
            Thread t=new Thread(r); t.setName("agent-llm-"+t.threadId()); t.setDaemon(true); return t;
        },new ThreadPoolExecutor.AbortPolicy());
    }
}
