package com.connectone.common.ratelimit;

import java.time.Clock;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.connectone.common.metrics.BusinessMetrics;

/**
 * Fixed-window request counter kept in Redis, shared by every core-service instance.
 *
 * How it works: time is cut into windows of {@code windowSeconds} (e.g. 60 s). Each caller ("bucket", for example
 * {@code user:42} or {@code ip:10.0.0.7}) gets one Redis key per window:
 * {@code connectone:rate-limit:<bucket>:<window number>}. Every request increments that key; when the count goes above
 * the limit the request is rejected with 429 until the window ends. The key expires on its own after the window, so
 * Redis never fills up with old counters.
 *
 * Redis down: the limiter cannot count. With {@code fail-open: true} (default) requests are ALLOWED, because a
 * rate-limiter outage must not become an API outage. With {@code fail-open: false} requests get 503. After a Redis error
 * the limiter does not try Redis again for {@code redis-retry-seconds}, so requests do not each wait for the Redis
 * connect timeout while Redis is down.
 */
@Component
public class RateLimiter {

    private static final Logger LOGGER = LoggerFactory.getLogger(RateLimiter.class);
    private static final String KEY_PREFIX = "connectone:rate-limit:";

    /** ALLOWED: go on. LIMITED: 429. UNAVAILABLE: Redis is down and fail-open is off, 503. */
    public enum Result { ALLOWED, LIMITED, UNAVAILABLE }

    /** The answer for one request; retryAfterSeconds is what the client should wait before trying again. */
    public record Decision(Result result, long retryAfterSeconds) {
    }

    private final StringRedisTemplate redis;
    private final BusinessMetrics metrics;
    private final Clock clock;
    private final boolean enabled;
    private final long windowSeconds;
    private final boolean failOpen;
    private final long redisRetrySeconds;

    /** Until this moment (epoch millis) Redis is not called, because it failed recently. */
    private volatile long skipRedisUntilMillis;

    @Autowired
    public RateLimiter(
            StringRedisTemplate redis,
            BusinessMetrics metrics,
            @Value("${connectone.rate-limit.enabled:false}") boolean enabled,
            @Value("${connectone.rate-limit.window-seconds:60}") long windowSeconds,
            @Value("${connectone.rate-limit.fail-open:true}") boolean failOpen,
            @Value("${connectone.rate-limit.redis-retry-seconds:10}") long redisRetrySeconds) {
        this(redis, metrics, Clock.systemUTC(), enabled, windowSeconds, failOpen, redisRetrySeconds);
    }

    /** Also used by unit tests, which pass a fixed clock. */
    public RateLimiter(
            StringRedisTemplate redis,
            BusinessMetrics metrics,
            Clock clock,
            boolean enabled,
            long windowSeconds,
            boolean failOpen,
            long redisRetrySeconds) {
        this.redis = redis;
        this.metrics = metrics;
        this.clock = clock;
        this.enabled = enabled;
        this.windowSeconds = windowSeconds;
        this.failOpen = failOpen;
        this.redisRetrySeconds = redisRetrySeconds;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** Counts one request for the bucket and says whether it may go on. */
    public Decision check(String bucket, int limit) {
        if (!enabled) {
            return new Decision(Result.ALLOWED, 0);
        }
        long nowMillis = clock.millis();
        long nowSeconds = nowMillis / 1000;
        long windowNumber = nowSeconds / windowSeconds;
        long secondsLeftInWindow = windowSeconds - (nowSeconds % windowSeconds);

        if (nowMillis < skipRedisUntilMillis) {
            return redisDownDecision();
        }
        String key = KEY_PREFIX + bucket + ":" + windowNumber;
        long count;
        try {
            count = incrementCounter(key);
        } catch (RuntimeException redisError) {
            // Typically RedisConnectionFailureException or a timeout. Log once per back-off period, not per request.
            LOGGER.warn("event=rate_limit_redis_unavailable failOpen={} cause={} retryInSeconds={}",
                    failOpen, redisError.getClass().getSimpleName(), redisRetrySeconds);
            skipRedisUntilMillis = nowMillis + redisRetrySeconds * 1000;
            return redisDownDecision();
        }

        if (count > limit) {
            metrics.count("rate_limit.rejected", "bucket_type", bucketType(bucket));
            return new Decision(Result.LIMITED, secondsLeftInWindow);
        }
        return new Decision(Result.ALLOWED, 0);
    }

    /**
     * Two Redis commands, each atomic on the Redis server:
     * 1. SET key 0 EX ttl NX - creates the counter WITH its expiry, only if it does not exist yet. Because creation
     *    and expiry happen in one command, a crash can never leave a counter that lives forever.
     * 2. INCR key - adds one and returns the new count. INCR is atomic, so parallel requests from several instances
     *    never lose a count (no read-modify-write in Java).
     */
    private long incrementCounter(String key) {
        redis.opsForValue().setIfAbsent(key, "0", Duration.ofSeconds(windowSeconds + 1));
        Long count = redis.opsForValue().increment(key);
        if (count == null) {
            throw new IllegalStateException("Redis returned no value for INCR");
        }
        return count;
    }

    private Decision redisDownDecision() {
        if (failOpen) {
            return new Decision(Result.ALLOWED, 0);
        }
        metrics.count("rate_limit.unavailable");
        return new Decision(Result.UNAVAILABLE, redisRetrySeconds);
    }

    /** "user:42" -> "user": the metric tag must not contain ids or IPs (one time series per caller would explode). */
    private static String bucketType(String bucket) {
        int colon = bucket.indexOf(':');
        if (colon < 0) {
            return bucket;
        }
        return bucket.substring(0, colon);
    }
}
