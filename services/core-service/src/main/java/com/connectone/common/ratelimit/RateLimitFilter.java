package com.connectone.common.ratelimit;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import com.connectone.common.config.ConnectOnePrincipal;
import com.connectone.common.exception.ApiExceptionHandler;
import com.connectone.common.web.CorrelationIdFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import tools.jackson.databind.ObjectMapper;

/**
 * Applies {@link RateLimiter} to every /api/** request. It runs inside the Spring Security chain AFTER
 * JwtAuthenticationFilter, so it already knows who the caller is. Which bucket a request counts against:
 * <ol>
 * <li>/api/v1/auth/** (login, register, OTP, refresh): per client IP with the small {@code auth-limit}, because these
 * endpoints are the brute-force target and the caller is not logged in yet.</li>
 * <li>a request with a valid token: per user id ({@code user-limit}), so many users behind one office IP do not block
 * each other.</li>
 * <li>any other anonymous request: per client IP ({@code anonymous-limit}).</li>
 * </ol>
 * It is created in SecurityConfiguration with {@code new}, not as a bean, so Spring Boot does not also register it as a
 * second servlet filter outside the security chain.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private final RateLimiter rateLimiter;
    private final ObjectMapper objectMapper;
    private final int authLimit;
    private final int userLimit;
    private final int anonymousLimit;

    public RateLimitFilter(RateLimiter rateLimiter, ObjectMapper objectMapper, int authLimit, int userLimit, int anonymousLimit) {
        this.rateLimiter = rateLimiter;
        this.objectMapper = objectMapper;
        this.authLimit = authLimit;
        this.userLimit = userLimit;
        this.anonymousLimit = anonymousLimit;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // Health checks and metrics scrapes are not client traffic.
        return !rateLimiter.isEnabled() || !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String clientIp = request.getRemoteAddr();
        String bucket;
        int limit;
        Long userId = authenticatedUserId();
        if (request.getRequestURI().startsWith("/api/v1/auth/")) {
            bucket = "auth:" + clientIp;
            limit = authLimit;
        } else if (userId != null) {
            bucket = "user:" + userId;
            limit = userLimit;
        } else {
            bucket = "ip:" + clientIp;
            limit = anonymousLimit;
        }

        RateLimiter.Decision decision = rateLimiter.check(bucket, limit);
        if (decision.result() == RateLimiter.Result.LIMITED) {
            writeError(request, response, 429, "Too Many Requests", "Too many requests; retry after "
                    + decision.retryAfterSeconds() + " seconds", decision.retryAfterSeconds());
            return;
        }
        if (decision.result() == RateLimiter.Result.UNAVAILABLE) {
            writeError(request, response, 503, "Service Unavailable",
                    "Rate limiting is unavailable; please retry shortly", decision.retryAfterSeconds());
            return;
        }
        chain.doFilter(request, response);
    }

    private static Long authenticatedUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof ConnectOnePrincipal principal) {
            return principal.userId();
        }
        return null;
    }

    /** Same JSON error shape as ApiExceptionHandler, plus the Retry-After header (seconds). */
    private void writeError(HttpServletRequest request, HttpServletResponse response, int status, String error,
            String message, long retryAfterSeconds) throws IOException {
        response.setStatus(status);
        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", status);
        body.put("error", error);
        body.put("category", ApiExceptionHandler.categoryOf(status));
        body.put("message", message);
        body.put("correlationId", String.valueOf(MDC.get(CorrelationIdFilter.MDC_KEY)));
        body.put("path", request.getRequestURI());
        objectMapper.writeValue(response.getOutputStream(), body);
    }
}
