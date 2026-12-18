package com.example.aiops.distributed;

import com.example.aiops.agent.runtime.LlmInvocationException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeoutException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.stereotype.Component;

/** Retries only failures known to originate in a transient LLM provider call. */
@Component
public class AgentDistributedRetryPolicy {
    public boolean isRetryable(Throwable failure) {
        if (!(failure instanceof LlmInvocationException)) return false;
        for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedException || cause instanceof SecurityException
                    || cause instanceof IllegalArgumentException) return false;
            if (cause instanceof SocketTimeoutException || cause instanceof ConnectException
                    || cause instanceof TimeoutException || cause instanceof ResourceAccessException
                    || cause instanceof HttpServerErrorException) return true;
            String type = cause.getClass().getSimpleName().toLowerCase();
            String message = String.valueOf(cause.getMessage()).toLowerCase();
            if (type.contains("ratelimit") || type.contains("toomanyrequests")
                    || type.contains("serviceunavailable") || type.contains("internalserver")
                    || type.contains("apitimeout") || type.contains("apiconnection")) return true;
            if (message.contains("temporarily unavailable") || message.contains("connection reset")
                    || message.contains("connection refused") || message.contains("timed out")
                    || message.contains("http 429") || message.contains("http 500")
                    || message.contains("http 502") || message.contains("http 503")
                    || message.contains("http 504")) return true;
        }
        return false;
    }

    public long delayMillis(int retryNumber, long initialMillis, long maximumMillis) {
        int exponent = Math.max(0, Math.min(20, retryNumber - 1));
        long delay;
        try { delay = Math.multiplyExact(Math.max(1, initialMillis), 1L << exponent); }
        catch (ArithmeticException ex) { delay = maximumMillis; }
        return Math.min(Math.max(1, maximumMillis), delay);
    }
}
