package com.tomatolive.riders;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class RiderOfflineSweeper {

    private final StringRedisTemplate redis;
    private final Clock clock;
    private final long offlineTimeoutMs;

    public RiderOfflineSweeper(
            StringRedisTemplate redis,
            Clock clock,
            @Value("${rider.offline-timeout-ms:60000}") long offlineTimeoutMs) {
        this.redis = redis;
        this.clock = clock;
        this.offlineTimeoutMs = offlineTimeoutMs;
    }

    @Scheduled(fixedDelay = 10_000)
    public int sweepOfflineRiders() {
        long cutoff = clock.millis() - offlineTimeoutMs;
        Set<String> stale = redis.opsForZSet().rangeByScore(
                RiderLocationService.RIDERS_LASTSEEN_KEY,
                Double.NEGATIVE_INFINITY,
                cutoff);
        if (stale == null || stale.isEmpty()) {
            return 0;
        }

        byte[] geoKey = RiderLocationService.RIDERS_GEO_KEY.getBytes(StandardCharsets.UTF_8);
        byte[] lastSeenKey = RiderLocationService.RIDERS_LASTSEEN_KEY.getBytes(StandardCharsets.UTF_8);
        byte[][] members = stale.stream()
                .map(id -> id.getBytes(StandardCharsets.UTF_8))
                .toArray(byte[][]::new);

        redis.executePipelined((RedisCallback<Object>) connection -> {
            connection.zSetCommands().zRem(geoKey, members);
            connection.zSetCommands().zRem(lastSeenKey, members);
            return null;
        });
        return stale.size();
    }
}

