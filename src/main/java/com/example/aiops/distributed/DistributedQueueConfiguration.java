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
    public static final String DEAD_EXCHANGE = "aiops.agent.dlx";
    public static final String DEAD_QUEUE = "aiops.agent.run.dlq";
    public static final String DEAD_ROUTING_KEY = "run.dead";

    @Bean Queue agentRunQueue() {
        return QueueBuilder.durable(QUEUE)
                .withArgument("x-queue-type", "quorum")
                .withArgument("x-delivery-limit", 5)
                .withArgument("x-dead-letter-exchange", DEAD_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", DEAD_ROUTING_KEY)
                .build();
    }
    @Bean DirectExchange agentExchange() { return new DirectExchange(EXCHANGE, true, false); }
    @Bean Binding agentRunBinding(Queue agentRunQueue, DirectExchange agentExchange) {
        return BindingBuilder.bind(agentRunQueue).to(agentExchange).with(ROUTING_KEY);
    }
    @Bean DirectExchange agentDeadLetterExchange() { return new DirectExchange(DEAD_EXCHANGE,true,false); }
    @Bean Queue agentDeadLetterQueue() { return QueueBuilder.durable(DEAD_QUEUE).build(); }
    @Bean Binding agentDeadLetterBinding(Queue agentDeadLetterQueue,DirectExchange agentDeadLetterExchange) {
        return BindingBuilder.bind(agentDeadLetterQueue).to(agentDeadLetterExchange).with(DEAD_ROUTING_KEY);
    }
}
