package com.tomato.common.config;

import com.tomato.common.error.ErrorResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory sliding-window rate limiter for single-instance deployment:
 * - POST /api/auth/login and POST /api/support/ask: 10 requests/minute per IP.
 * - POST /api/orders: 600 requests/minute per authenticated customer account.
 * Intentionally does NOT limit /location or /webhook.
 *
 * Registered after JwtAuthFilter in SecurityConfig so Authentication is populated
 * for POST /api/orders; auto servlet registration is disabled via FilterRegistrationBean.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private static final String ORDERS_PATH = "/api/orders";
    private static final Set<String> IP_LIMITED_POST_PATHS = Set.of(
            "/api/auth/login",
            "/api/support/ask"
    );

    private final ObjectMapper objectMapper;
    private final boolean enabled;
    private final int maxRequestsPerIp;
    private final int ordersMaxRequestsPerCustomer;
    private final long windowMillis;
    private final ConcurrentHashMap<String, Deque<Long>> buckets = new ConcurrentHashMap<>();

    public RateLimitFilter(
            ObjectMapper objectMapper,
            @Value("${app.rate-limit.enabled:true}") boolean enabled,
            @Value("${app.rate-limit.max-requests:10}") int maxRequestsPerIp,
            @Value("${app.rate-limit.orders-max-requests:600}") int ordersMaxRequestsPerCustomer,
            @Value("${app.rate-limit.window-seconds:60}") long windowSeconds
    ) {
        this.objectMapper = objectMapper;
        this.enabled = enabled;
        this.maxRequestsPerIp = maxRequestsPerIp;
        this.ordersMaxRequestsPerCustomer = ordersMaxRequestsPerCustomer;
        this.windowMillis = windowSeconds * 1000L;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (!enabled || !"POST".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        String path = normalizePath(request.getRequestURI());
        if (IP_LIMITED_POST_PATHS.contains(path)) {
            String key = "ip:" + extractClientIp(request) + "|" + path;
            if (!allowRequest(key, maxRequestsPerIp)) {
                writeTooManyRequests(response);
                return;
            }
        } else if (ORDERS_PATH.equals(path)) {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated() && auth.getPrincipal() instanceof Long userId) {
                String key = "customer:" + userId + "|" + ORDERS_PATH;
                if (!allowRequest(key, ordersMaxRequestsPerCustomer)) {
                    writeTooManyRequests(response);
                    return;
                }
            }
        }

        filterChain.doFilter(request, response);
    }

    public boolean allowRequest(String key, int maxRequests) {
        long now = System.currentTimeMillis();
        long cutoff = now - windowMillis;
        Deque<Long> timestamps = buckets.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (timestamps) {
            while (!timestamps.isEmpty() && timestamps.peekFirst() <= cutoff) {
                timestamps.pollFirst();
            }
            if (timestamps.size() >= maxRequests) {
                return false;
            }
            timestamps.addLast(now);
            return true;
        }
    }

    public void reset() {
        buckets.clear();
    }

    private void writeTooManyRequests(HttpServletResponse response) throws IOException {
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader("Retry-After", String.valueOf(windowMillis / 1000L));
        objectMapper.writeValue(
                response.getOutputStream(),
                ErrorResponse.of("RATE_LIMITED", "Too many requests. Please try again later.")
        );
    }

    private String normalizePath(String uri) {
        if (uri != null && uri.length() > 1 && uri.endsWith("/")) {
            return uri.substring(0, uri.length() - 1);
        }
        return uri == null ? "" : uri;
    }

    private String extractClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        String remoteAddr = request.getRemoteAddr();
        return remoteAddr == null ? "unknown" : remoteAddr;
    }
}
