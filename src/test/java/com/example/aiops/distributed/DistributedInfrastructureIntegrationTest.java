package com.example.aiops.distributed;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.containers.wait.strategy.Wait;

@Testcontainers(disabledWithoutDocker = true)
class DistributedInfrastructureIntegrationTest {
    @Container
    static final GenericContainer<?> RABBIT = new GenericContainer<>(DockerImageName.parse("rabbitmq:4.0-alpine"))
            .withExposedPorts(5672).waitingFor(Wait.forListeningPort());

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379).waitingFor(Wait.forListeningPort());

    @Test
    void rabbitPublisherConfirmAndDuplicateDeliveryAreSupported() throws Exception {
        CachingConnectionFactory connection = new CachingConnectionFactory(
                RABBIT.getHost(), RABBIT.getMappedPort(5672));
        connection.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        RabbitAdmin admin = new RabbitAdmin(connection);
        String exchangeName = "aiops.test." + System.nanoTime();
        String queueName = exchangeName + ".queue";
        DirectExchange exchange = new DirectExchange(exchangeName, true, true);
        var queue = QueueBuilder.durable(queueName).build();
        admin.declareExchange(exchange);
        admin.declareQueue(queue);
        admin.declareBinding(BindingBuilder.bind(queue).to(exchange).with("run.execute"));
        RabbitTemplate template = new RabbitTemplate(connection);
        try {
            for (int i=0;i<2;i++) {
                CorrelationData correlation = new CorrelationData("publish-" + i);
                template.convertAndSend(exchangeName,"run.execute","run-duplicate",correlation);
                assertThat(correlation.getFuture().get(5,TimeUnit.SECONDS).isAck()).isTrue();
            }
            assertThat(template.receiveAndConvert(queueName,5000)).isEqualTo("run-duplicate");
            assertThat(template.receiveAndConvert(queueName,5000)).isEqualTo("run-duplicate");
        } finally {
            connection.destroy();
        }
    }

    @Test
    void redisLeaseUsesOwnerCompareAndSetForRenewAndRelease() {
        LettuceConnectionFactory connection = new LettuceConnectionFactory(
                REDIS.getHost(), REDIS.getMappedPort(6379));
        connection.afterPropertiesSet();
        connection.start();
        StringRedisTemplate template = new StringRedisTemplate(connection);
        template.afterPropertiesSet();
        RedisWorkerLease lease = new RedisWorkerLease(template);
        String runId = "integration-" + System.nanoTime();
        try {
            assertThat(lease.acquire(runId,"owner-a",Duration.ofSeconds(30))).isTrue();
            assertThat(lease.acquire(runId,"owner-b",Duration.ofSeconds(30))).isFalse();
            assertThat(lease.renew(runId,"owner-b",Duration.ofSeconds(30))).isFalse();
            lease.release(runId,"owner-b");
            assertThat(lease.renew(runId,"owner-a",Duration.ofSeconds(30))).isTrue();
            lease.release(runId,"owner-a");
            assertThat(lease.acquire(runId,"owner-b",Duration.ofSeconds(30))).isTrue();
        } finally {
            lease.release(runId,"owner-b");
            connection.destroy();
        }
    }
}
