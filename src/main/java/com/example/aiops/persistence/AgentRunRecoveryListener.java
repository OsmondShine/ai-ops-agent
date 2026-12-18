package com.example.aiops.persistence;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

/** Conservative single-instance startup recovery; uncertain external calls are never replayed. */
@Component
@ConditionalOnProperty(prefix="ops.agent.distributed", name="enabled", havingValue="false", matchIfMissing=true)
public class AgentRunRecoveryListener {
    private static final Logger log = LoggerFactory.getLogger(AgentRunRecoveryListener.class);
    private final AgentRunLifecycleService lifecycle;

    public AgentRunRecoveryListener(AgentRunLifecycleService lifecycle) {
        this.lifecycle = lifecycle;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        int recovered = lifecycle.recoverAbandonedRuns();
        if (recovered > 0) {
            log.warn("Marked abandoned Agent runs as FAILED after restart: count={}", recovered);
        }
    }
}
