package com.tomatolive.dispatch;

import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
public class DispatchQueue {

    public static final String JOBS_KEY = "dispatch:jobs";
    public static final String AWAITING_KEY = "dispatch:awaiting";

    private static final DefaultRedisScript<List> CLAIM_DUE_JOBS_SCRIPT = new DefaultRedisScript<>(
            """
            local jobs = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1], 'LIMIT', 0, tonumber(ARGV[2]))
            if #jobs > 0 then
              redis.call('ZREM', KEYS[1], unpack(jobs))
            end
            return jobs
            """,
            List.class);

    private final StringRedisTemplate redis;
    private final Clock clock;

    public DispatchQueue(StringRedisTemplate redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    public void enqueueDispatch(UUID orderId, long delayMs) {
        long runAt = clock.millis() + Math.max(0, delayMs);
        redis.opsForSet().add(AWAITING_KEY, orderId.toString());
        redis.opsForZSet().add(JOBS_KEY, "DISPATCH:" + orderId, runAt);
    }

    public void enqueueExpiry(UUID offerId, UUID orderId, long delayMs) {
        long runAt = clock.millis() + Math.max(0, delayMs);
        redis.opsForZSet().add(JOBS_KEY, "EXPIRE:" + offerId + ":" + orderId, runAt);
    }

    public void markOrderAssignedOrDone(UUID orderId) {
        redis.opsForSet().remove(AWAITING_KEY, orderId.toString());
    }

    @SuppressWarnings("unchecked")
    public List<String> claimDueJobs(int batchSize) {
        List<String> jobs = redis.execute(
                CLAIM_DUE_JOBS_SCRIPT,
                List.of(JOBS_KEY),
                String.valueOf(clock.millis()),
                String.valueOf(batchSize));
        return jobs == null ? List.of() : jobs;
    }
}

