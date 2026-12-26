package dev.tapri.dispatch.dispatch;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;

/**
 * Order routes call enqueue() and return; nothing about choosing a rider happens in the HTTP request.
 * A plain Redis list is enough: delivery isn't guaranteed (a crash can drop a job) but
 * DispatchService.reconcileReadyOrders() re-queues anything that slipped through.
 */
@Component
public class DispatchQueue {
    private static final String KEY = "q:dispatch";
    private final StringRedisTemplate redis;

    public DispatchQueue(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void enqueue(UUID orderId) {
        // a burst of triggers for one order within 2s collapses into a single job
        if (Boolean.TRUE.equals(redis.opsForValue().setIfAbsent("d:" + orderId, "1", Duration.ofSeconds(2)))) {
            redis.opsForList().leftPush(KEY, orderId.toString());
        }
    }

    public UUID poll() {
        String id = redis.opsForList().rightPop(KEY, Duration.ofSeconds(15));
        return id == null ? null : UUID.fromString(id);
    }
}
