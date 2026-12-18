package com.example.aiops.distributed;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component("agentWorker")
@ConditionalOnProperty(prefix="ops.agent.distributed", name="enabled", havingValue="true")
public class WorkerDrainHealthIndicator implements HealthIndicator {
    private final WorkerDrainLifecycle drain;
    public WorkerDrainHealthIndicator(WorkerDrainLifecycle drain) { this.drain = drain; }
    @Override public Health health() {
        return drain.isDraining()
                ? Health.outOfService().withDetail("state", "DRAINING").build()
                : Health.up().withDetail("state", "READY").build();
    }
}
