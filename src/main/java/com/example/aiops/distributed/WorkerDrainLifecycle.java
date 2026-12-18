package com.example.aiops.distributed;

import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/** Stops Rabbit listeners during context shutdown; container stop waits for in-flight deliveries. */
@Component
@ConditionalOnProperty(prefix="ops.agent.distributed", name="enabled", havingValue="true")
public class WorkerDrainLifecycle implements SmartLifecycle {
    private final RabbitListenerEndpointRegistry registry;
    private volatile boolean running;
    private volatile boolean draining;

    public WorkerDrainLifecycle(RabbitListenerEndpointRegistry registry) { this.registry = registry; }

    @Override public void start() { draining = false; running = true; }
    @Override public void stop() {
        draining = true;
        registry.getListenerContainers().forEach(container -> {
            if (container.isRunning()) container.stop();
        });
        running = false;
    }
    @Override public void stop(Runnable callback) {
        try { stop(); } finally { callback.run(); }
    }
    @Override public boolean isRunning() { return running; }
    @Override public boolean isAutoStartup() { return true; }
    @Override public int getPhase() { return Integer.MAX_VALUE; }
    public boolean isDraining() { return draining; }
}
