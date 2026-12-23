package dev.tapri.dispatch.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

/**
 * Atomic Redis Lua fixed-window rate limiter.
 * Location pings get a higher budget; eval/docs/health are exempt so test harnesses aren't throttled.
 * Fails open if Redis is briefly unreachable so a cache blip doesn't block all traffic.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RateLimitFilter extends OncePerRequestFilter {
    private static final DefaultRedisScript<List> LUA = new DefaultRedisScript<>("""
            local cur = redis.call('INCR', KEYS[1])
            if cur == 1 then
              redis.call('EXPIRE', KEYS[1], ARGV[1])
            end
            local ttl = redis.call('TTL', KEYS[1])
            return {cur, ttl}""", List.class);

    private final StringRedisTemplate redis;
    private final boolean enabled;
    private final int windowSeconds;
    private final int defaultLimit;
    private final int locationLimit;

    public RateLimitFilter(
            StringRedisTemplate redis,
            @Value("${tapri.rate-limit.enabled:true}") boolean enabled,
            @Value("${tapri.rate-limit.window-seconds:60}") int windowSeconds,
            @Value("${tapri.rate-limit.default-limit:300}") int defaultLimit,
            @Value("${tapri.rate-limit.location-limit:1200}") int locationLimit) {
        this.redis = redis;
        this.enabled = enabled;
        this.windowSeconds = windowSeconds;
        this.defaultLimit = defaultLimit;
        this.locationLimit = locationLimit;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest req) {
        if (!enabled) return true;
        String path = req.getRequestURI();
        if (!path.startsWith("/api/") || path.startsWith("/api/eval/")) return true;
        // Never throttle payment webhooks (HMAC-authenticated) or rider offer polling
        if ("/api/payments/webhook".equals(path)) return true;
        return "GET".equals(req.getMethod()) && path.endsWith("/offers");
    }

    @Override
    @SuppressWarnings("unchecked")
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        boolean isLocation = req.getRequestURI().endsWith("/location");
        int limit = isLocation ? locationLimit : defaultLimit;
        String bucket = isLocation ? "loc" : "api";
        String subject = subjectKey(req);
        String key = "rl:" + bucket + ":" + subject;

        try {
            List<Long> r = redis.execute(LUA, List.of(key), String.valueOf(windowSeconds));
            if (r != null && r.size() == 2) {
                long count = r.get(0);
                long ttl = Math.max(1, r.get(1));
                res.setHeader("X-RateLimit-Limit", String.valueOf(limit));
                res.setHeader("X-RateLimit-Remaining", String.valueOf(Math.max(0, limit - count)));
                if (count > limit) {
                    res.setStatus(429);
                    res.setHeader("Retry-After", String.valueOf(ttl));
                    res.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    res.getWriter().write("{\"error\":{\"code\":\"RATE_LIMITED\",\"message\":\"Too many requests; retry after " + ttl + "s\"}}");
                    return;
                }
            }
        } catch (Exception ignored) {
            // Fail open on Redis hiccup
        }
        chain.doFilter(req, res);
    }

    private static String subjectKey(HttpServletRequest req) {
        String auth = req.getHeader("Authorization");
        if (auth != null && auth.startsWith("Bearer ")) {
            try {
                byte[] h = MessageDigest.getInstance("SHA-256").digest(auth.getBytes(StandardCharsets.UTF_8));
                return "tok:" + HexFormat.of().formatHex(h, 0, 8);
            } catch (Exception ignored) {}
        }
        String fwd = req.getHeader("X-Forwarded-For");
        String ip = (fwd != null && !fwd.isBlank()) ? fwd.split(",")[0].trim() : req.getRemoteAddr();
        return "ip:" + ip;
    }
}
