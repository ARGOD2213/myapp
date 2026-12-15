package com.connectone.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;

import com.connectone.TestDatabaseConfiguration;
import com.connectone.common.config.JwtTokenService;

/**
 * End-to-end rate limiting through the real security filter chain and a real Redis (Testcontainers).
 * Limits are tiny so the tests stay fast; each test uses its own client IP so the counters do not mix.
 * The window is one hour so a test cannot straddle a window boundary in practice.
 */
@SpringBootTest(properties = {
        "connectone.rate-limit.enabled=true",
        "connectone.rate-limit.window-seconds=3600",
        "connectone.rate-limit.auth-limit=2",
        "connectone.rate-limit.anonymous-limit=3",
        "connectone.rate-limit.user-limit=4",
        "spring.data.redis.database=14"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestDatabaseConfiguration.class)
class RateLimitTests {

    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    static {
        REDIS.start();
    }

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @Autowired MockMvc mockMvc;
    @Autowired JwtTokenService tokens;
    @Autowired JdbcTemplate jdbc;

    @Test
    void anonymousCallerGets429WithRetryAfterAfterTheLimitAndOtherIpsAreNotAffected() throws Exception {
        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/api/v1/recharge-plans").with(fromIp("10.1.0.1"))).andExpect(status().isOk());
        }

        MvcResult limited = mockMvc.perform(get("/api/v1/recharge-plans").with(fromIp("10.1.0.1")))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.status").value(429))
                .andExpect(jsonPath("$.category").value("RATE_LIMITED"))
                .andReturn();
        long retryAfter = Long.parseLong(limited.getResponse().getHeader("Retry-After"));
        assertThat(retryAfter).isBetween(1L, 3600L);

        mockMvc.perform(get("/api/v1/recharge-plans").with(fromIp("10.1.0.2"))).andExpect(status().isOk());
    }

    @Test
    void loginAndOtpEndpointsHaveTheirOwnSmallerLimitPerIp() throws Exception {
        String badLogin = "{\"email\":\"nobody@t.test\",\"password\":\"wrong-password-123\"}";
        for (int i = 0; i < 2; i++) {
            int code = mockMvc.perform(post("/api/v1/auth/login").with(fromIp("10.2.0.1"))
                    .contentType(MediaType.APPLICATION_JSON).content(badLogin)).andReturn().getResponse().getStatus();
            assertThat(code).isNotEqualTo(429);
        }

        mockMvc.perform(post("/api/v1/auth/login").with(fromIp("10.2.0.1"))
                        .contentType(MediaType.APPLICATION_JSON).content(badLogin))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"));
    }

    @Test
    void authenticatedCallsAreCountedPerUserNotPerIp() throws Exception {
        long userId = jdbc.queryForObject("SELECT id FROM app_user WHERE email = 'seed-customer-1@connectone.local'", Long.class);
        String token = tokens.issueAccessToken(userId, "seed-customer-1@connectone.local", List.of("CUSTOMER"));

        // the same user from four different IPs uses up ONE budget of 4...
        for (int i = 1; i <= 4; i++) {
            mockMvc.perform(get("/api/v1/payments/me").header("Authorization", "Bearer " + token).with(fromIp("10.3.0." + i)))
                    .andExpect(status().isOk());
        }
        mockMvc.perform(get("/api/v1/payments/me").header("Authorization", "Bearer " + token).with(fromIp("10.3.0.9")))
                .andExpect(status().isTooManyRequests());
        // ...while an anonymous call from one of those IPs still has its own budget
        mockMvc.perform(get("/api/v1/recharge-plans").with(fromIp("10.3.0.1"))).andExpect(status().isOk());
    }

    private static org.springframework.test.web.servlet.request.RequestPostProcessor fromIp(String ip) {
        return request -> {
            request.setRemoteAddr(ip);
            return request;
        };
    }
}
