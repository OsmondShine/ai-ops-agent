package com.example.aiops.distributed;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

@Configuration
@EnableRabbit
@ConditionalOnProperty(prefix="ops.agent.distributed", name="enabled", havingValue="true")
public class DistributedQueueConfiguration {
    public static final String QUEUE = "aiops.agent.run";
    public static final String EXCHANGE = "aiops.agent";
    public static final String ROUTING_KEY = "run.execute";
    @Bean Queue agentRunQueue() { return QueueBuilder.durable(QUEUE).build(); }
    @Bean DirectExchange agentExchange() { return new DirectExchange(EXCHANGE, true, false); }
    @Bean Binding agentRunBinding(Queue agentRunQueue, DirectExchange agentExchange) {
        return BindingBuilder.bind(agentRunQueue).to(agentExchange).with(ROUTING_KEY);
    }
}
