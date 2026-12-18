package com.example.aiops.distributed;

import java.time.Duration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
public class RedisWorkerLease {
    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end", Long.class);
    private static final DefaultRedisScript<Long> RENEW = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('pexpire', KEYS[1], ARGV[2]) else return 0 end", Long.class);
    private final StringRedisTemplate redis;
    public RedisWorkerLease(StringRedisTemplate redis) { this.redis = redis; }
    public boolean acquire(String runId, String owner, Duration ttl) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key(runId), owner, ttl));
    }
    public boolean renew(String runId, String owner, Duration ttl) {
        return Long.valueOf(1).equals(redis.execute(RENEW, java.util.List.of(key(runId)),
                owner, Long.toString(ttl.toMillis())));
    }
    public void release(String runId, String owner) {
        redis.execute(RELEASE, java.util.List.of(key(runId)), owner);
    }
    private String key(String runId) { return "aiops:run:lease:" + runId; }
}
