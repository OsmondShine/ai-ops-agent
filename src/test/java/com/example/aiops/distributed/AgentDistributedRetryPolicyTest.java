package com.example.aiops.distributed;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.aiops.agent.runtime.LlmInvocationException;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

class AgentDistributedRetryPolicyTest {
    private final AgentDistributedRetryPolicy policy = new AgentDistributedRetryPolicy();

    @Test
    void retriesOnlyTransientProviderInvocationFailures() {
        assertThat(policy.isRetryable(new LlmInvocationException("provider",new SocketTimeoutException())))
                .isTrue();
        assertThat(policy.isRetryable(new LlmInvocationException("provider",new TimeoutException())))
                .isTrue();
        assertThat(policy.isRetryable(new IllegalStateException("database connection timeout")))
                .isFalse();
        assertThat(policy.isRetryable(new LlmInvocationException("provider",new SecurityException())))
                .isFalse();
    }

    @Test
    void computesBoundedExponentialBackoff() {
        assertThat(policy.delayMillis(1,1000,5000)).isEqualTo(1000);
        assertThat(policy.delayMillis(2,1000,5000)).isEqualTo(2000);
        assertThat(policy.delayMillis(3,1000,5000)).isEqualTo(4000);
        assertThat(policy.delayMillis(4,1000,5000)).isEqualTo(5000);
    }
}
