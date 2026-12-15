package com.connectone.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import com.connectone.common.metrics.BusinessMetrics;
import com.connectone.common.ratelimit.RateLimiter.Result;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/** Fixed-window maths and the Redis-down behaviour, without Redis (the Redis calls are mocked). */
class RateLimiterTest {

    // 15 seconds into a 60-second window: window number 29_000_000, 45 seconds left.
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochSecond(1_740_000_015L), ZoneOffset.UTC);

    private StringRedisTemplate redis;
    private ValueOperations<String, String> values;
    private final BusinessMetrics metrics = new BusinessMetrics(new SimpleMeterRegistry());

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
    }

    private RateLimiter limiter(boolean failOpen) {
        return new RateLimiter(redis, metrics, CLOCK, true, 60, failOpen, 10);
    }

    @Test
    void allowsUpToTheLimitAndThenRejectsWithTheSecondsLeftInTheWindow() {
        when(values.increment("connectone:rate-limit:user:42:29000000")).thenReturn(3L, 4L);
        RateLimiter limiter = limiter(true);

        assertThat(limiter.check("user:42", 3)).isEqualTo(new RateLimiter.Decision(Result.ALLOWED, 0));
        assertThat(limiter.check("user:42", 3)).isEqualTo(new RateLimiter.Decision(Result.LIMITED, 45));
        // the counter is created together with its expiry, so it can never outlive its window
        verify(values, times(2)).setIfAbsent("connectone:rate-limit:user:42:29000000", "0", Duration.ofSeconds(61));
    }

    @Test
    void redisDownWithFailOpenAllowsRequestsAndStopsCallingRedisForAWhile() {
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RedisConnectionFailureException("connection refused"));
        RateLimiter limiter = limiter(true);

        assertThat(limiter.check("ip:10.0.0.1", 1).result()).isEqualTo(Result.ALLOWED);
        assertThat(limiter.check("ip:10.0.0.1", 1).result()).isEqualTo(Result.ALLOWED);
        // the second request did not wait for Redis again: one attempt, then a 10-second back-off
        verify(values, times(1)).setIfAbsent(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void redisDownWithFailClosedRejectsWithServiceUnavailable() {
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RedisConnectionFailureException("connection refused"));

        assertThat(limiter(false).check("ip:10.0.0.1", 100)).isEqualTo(new RateLimiter.Decision(Result.UNAVAILABLE, 10));
    }

    @Test
    void disabledLimiterNeverTouchesRedis() {
        RateLimiter disabled = new RateLimiter(redis, metrics, CLOCK, false, 60, true, 10);

        assertThat(disabled.check("ip:10.0.0.1", 0).result()).isEqualTo(Result.ALLOWED);
        verify(redis, never()).opsForValue();
    }
}
