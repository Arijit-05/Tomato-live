package com.tomatolive.shared;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * Bonus 1: Per-user / per-IP Redis fixed-window rate limiter on auth and support routes.
 * Location, offers, orders, and eval routes remain unrestricted for high-throughput load tests.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final boolean enabled;
    private final int authLimitPerMin;
    private final int supportLimitPerMin;

    public RateLimitFilter(
            StringRedisTemplate redis,
            ObjectMapper objectMapper,
            @Value("${rate-limit.enabled:true}") boolean enabled,
            @Value("${rate-limit.auth-per-min:60}") int authLimitPerMin,
            @Value("${rate-limit.support-per-min:30}") int supportLimitPerMin) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.enabled = enabled;
        this.authLimitPerMin = authLimitPerMin;
        this.supportLimitPerMin = supportLimitPerMin;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        if (!enabled) {
            filterChain.doFilter(request, response);
            return;
        }

        String path = request.getRequestURI();
        int limit = 0;
        String bucket = null;
        if (path.startsWith("/api/auth/")) {
            limit = authLimitPerMin;
            bucket = "auth:" + request.getRemoteAddr();
        } else if (path.equals("/api/support/ask")) {
            limit = supportLimitPerMin;
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            String principal = auth != null ? String.valueOf(auth.getPrincipal()) : request.getRemoteAddr();
            bucket = "support:" + principal;
        }

        if (bucket != null) {
            String key = "ratelimit:" + bucket;
            Long count = redis.opsForValue().increment(key);
            if (count != null && count == 1L) {
                redis.expire(key, Duration.ofMinutes(1));
            }
            if (count != null && count > limit) {
                response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                objectMapper.writeValue(response.getOutputStream(),
                        ErrorResponse.of("RATE_LIMITED", "Too many requests; please retry shortly", Map.of()));
                return;
            }
        }

        filterChain.doFilter(request, response);
    }
}

