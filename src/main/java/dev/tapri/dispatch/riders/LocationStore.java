package dev.tapri.dispatch.riders;

import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoLocation;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoSearchCommandArgs;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Rider positions live in Redis only, so the 5-second ping firehose never touches Postgres.
 *   riders:geo      GEO set, member = riderId    (nearest-rider queries)
 *   riders:seen     ZSET,    score  = last ping ms (offline detection)
 *   rider:{id}:last HASH     lat,lng,speed,heading,ts (ETA / tracking)
 */
@Component
public class LocationStore {
    static final String GEO = "riders:geo";
    static final String SEEN = "riders:seen";
    public static final long OFFLINE_AFTER_MS = 60_000;

    public record Near(String id, double km) {}

    public record Last(double lat, double lng, Double speed, Double heading, long ts) {}

    public record SeedPing(String riderId, double lat, double lng) {}

    private final StringRedisTemplate redis;

    public LocationStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** One pipelined round trip: geoadd + zadd + hset + expire. Returns the server-side timestamp used. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public long recordPing(String riderId, double lat, double lng, Double speed, Double heading) {
        long now = System.currentTimeMillis();
        Map<String, String> last = new HashMap<>();
        last.put("lat", String.valueOf(lat));
        last.put("lng", String.valueOf(lng));
        last.put("ts", String.valueOf(now));
        if (speed != null) last.put("speed", String.valueOf(speed));
        if (heading != null) last.put("heading", String.valueOf(heading));
        String key = "rider:" + riderId + ":last";
        redis.executePipelined(new SessionCallback<Object>() {
            @Override
            public Object execute(RedisOperations ops) {
                ops.opsForGeo().add(GEO, new Point(lng, lat), riderId);
                ops.opsForZSet().add(SEEN, riderId, now);
                ops.opsForHash().putAll(key, last);
                ops.expire(key, Duration.ofHours(1));
                return null;
            }
        });
        return now;
    }

    /** Seed many riders in a single pipelined round trip (used by /api/eval/actors). */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public void recordPingsBatch(List<SeedPing> pings) {
        if (pings.isEmpty()) return;
        long now = System.currentTimeMillis();
        String nowStr = String.valueOf(now);
        redis.executePipelined(new SessionCallback<Object>() {
            @Override
            public Object execute(RedisOperations ops) {
                for (SeedPing p : pings) {
                    String key = "rider:" + p.riderId() + ":last";
                    ops.opsForGeo().add(GEO, new Point(p.lng(), p.lat()), p.riderId());
                    ops.opsForZSet().add(SEEN, p.riderId(), now);
                    ops.opsForHash().putAll(key, Map.of(
                            "lat", String.valueOf(p.lat()),
                            "lng", String.valueOf(p.lng()),
                            "ts", nowStr));
                    ops.expire(key, Duration.ofHours(1));
                }
                return null;
            }
        });
    }

    public List<Near> nearby(double lat, double lng, double radiusKm, int count) {
        GeoResults<GeoLocation<String>> res = redis.opsForGeo().search(GEO,
                GeoReference.fromCoordinate(lng, lat), new Distance(radiusKm, Metrics.KILOMETERS),
                GeoSearchCommandArgs.newGeoSearchArgs().includeDistance().sortAscending().limit(count));
        List<Near> out = new ArrayList<>();
        if (res == null) return out;
        for (GeoResult<GeoLocation<String>> r : res) out.add(new Near(r.getContent().getName(), r.getDistance().getValue()));
        return out;
    }

    public Last last(String riderId) {
        Map<Object, Object> h = redis.opsForHash().entries("rider:" + riderId + ":last");
        if (h.isEmpty()) return null;
        return new Last(Double.parseDouble((String) h.get("lat")), Double.parseDouble((String) h.get("lng")),
                h.get("speed") == null ? null : Double.parseDouble((String) h.get("speed")),
                h.get("heading") == null ? null : Double.parseDouble((String) h.get("heading")),
                Long.parseLong((String) h.get("ts")));
    }

    // Atomic in Lua: a rider who pings between "find stale" and "remove" must not be dropped.
    private static final DefaultRedisScript<List> SWEEP = new DefaultRedisScript<>("""
            local ids = redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', ARGV[1])
            for _, id in ipairs(ids) do
              redis.call('ZREM', KEYS[1], id)
              redis.call('ZREM', KEYS[2], id)
            end
            return ids""", List.class);

    @SuppressWarnings("unchecked")
    public List<String> sweepOffline() {
        long cutoff = System.currentTimeMillis() - OFFLINE_AFTER_MS;
        List<String> gone = redis.execute(SWEEP, List.of(GEO, SEEN), String.valueOf(cutoff));
        return gone == null ? List.of() : gone;
    }
}
