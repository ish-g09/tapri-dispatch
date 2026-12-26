package dev.tapri.dispatch.common;

import io.swagger.v3.oas.annotations.Hidden;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@Hidden
public class HealthController {
    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;

    public HealthController(JdbcTemplate jdbc, StringRedisTemplate redis) {
        this.jdbc = jdbc;
        this.redis = redis;
    }

    @GetMapping("/")
    public ResponseEntity<Void> root() {
        return ResponseEntity.status(302).location(URI.create("/docs")).build();
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        boolean dbOk = false;
        boolean redisOk = false;
        try {
            Integer v = jdbc.queryForObject("SELECT 1", Integer.class);
            dbOk = v != null && v == 1;
        } catch (Exception ignored) {}
        try {
            String pong = redis.getConnectionFactory().getConnection().ping();
            redisOk = "PONG".equalsIgnoreCase(pong);
        } catch (Exception ignored) {}

        boolean ok = dbOk && redisOk;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", ok);
        body.put("db", dbOk ? "up" : "down");
        body.put("redis", redisOk ? "up" : "down");
        return ResponseEntity.status(ok ? 200 : 503).body(body);
    }
}
