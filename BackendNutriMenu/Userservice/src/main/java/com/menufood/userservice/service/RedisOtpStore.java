package com.menufood.userservice.service;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
public class RedisOtpStore {
    static final Duration LIFETIME = Duration.ofMinutes(10);
    private static final String PREFIX = "nutrimenu:recovery:";
    private final StringRedisTemplate redis;

    private static final DefaultRedisScript<Long> CREATE = new DefaultRedisScript<>("""
            redis.call('HSET', KEYS[1], 'hash', ARGV[1], 'attempts', 0)
            return redis.call('EXPIRE', KEYS[1], ARGV[2])
            """, Long.class);

    private static final DefaultRedisScript<String> TRY_OTP = new DefaultRedisScript<>("""
            local hash = redis.call('HGET', KEYS[1], 'hash')
            if not hash or tonumber(redis.call('HGET', KEYS[1], 'attempts')) >= 5 then return nil end
            redis.call('HINCRBY', KEYS[1], 'attempts', 1)
            return hash
            """, String.class);

    public void create(String digest, String hash) {
        redis.execute(CREATE, List.of(PREFIX + digest), hash, Long.toString(LIFETIME.toSeconds()));
    }

    public boolean reuseDuringCooldown(String digest, String alias) {
        Long remaining = redis.getExpire(PREFIX + digest, TimeUnit.MILLISECONDS);
        if (remaining == null || remaining <= LIFETIME.minusSeconds(60).toMillis()) return false;
        redis.opsForValue().set(PREFIX + "alias:" + alias, digest, Duration.ofMillis(remaining));
        return true;
    }

    public String resolveAlias(String digest) {
        return redis.opsForValue().get(PREFIX + "alias:" + digest);
    }

    public String takeAttempt(String digest) {
        return redis.execute(TRY_OTP, List.of(PREFIX + digest));
    }
}
