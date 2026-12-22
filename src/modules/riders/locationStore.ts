import { redis } from "../../redis.js";

// Rider positions live in Redis only. A ping is two O(log n) writes in one round trip;
// Postgres never sees the 5-second firehose.
//   riders:geo   GEO set  member=riderId  (nearest-rider queries)
//   riders:seen  ZSET     member=riderId  score=last ping ms (offline detection)
//   rider:<id>:last HASH  lat,lng,speed,heading,ts (for ETA / tracking)
const GEO = "riders:geo";
const SEEN = "riders:seen";
export const OFFLINE_AFTER_MS = 60_000;

export interface Ping {
  lat: number;
  lng: number;
  speed?: number; // km/h
  heading?: number;
}

export async function recordPing(riderId: string, p: Ping) {
  const now = Date.now();
  const last: Record<string, string | number> = { lat: p.lat, lng: p.lng, ts: now };
  if (p.speed != null) last.speed = p.speed;
  if (p.heading != null) last.heading = p.heading;
  const key = `rider:${riderId}:last`;
  await redis
    .multi()
    .geoadd(GEO, p.lng, p.lat, riderId)
    .zadd(SEEN, now, riderId)
    .hset(key, last)
    .expire(key, 3600)
    .exec();
  return now;
}

export async function nearbyRiders(lat: number, lng: number, radiusKm: number, count = 30) {
  const rows = (await redis.geosearch(
    GEO, "FROMLONLAT", lng, lat, "BYRADIUS", radiusKm, "km", "ASC", "COUNT", count, "WITHDIST",
  )) as [string, string][];
  return rows.map(([id, dist]) => ({ id, km: Number(dist) }));
}

export async function lastKnown(riderId: string) {
  const h = await redis.hgetall(`rider:${riderId}:last`);
  if (!h.ts) return null;
  return {
    lat: Number(h.lat),
    lng: Number(h.lng),
    speed: h.speed ? Number(h.speed) : undefined,
    heading: h.heading ? Number(h.heading) : undefined,
    ts: Number(h.ts),
  };
}

// Atomic in Lua so a rider who pings between "find stale" and "remove" is not dropped.
const SWEEP = `
local ids = redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', ARGV[1])
for _, id in ipairs(ids) do
  redis.call('ZREM', KEYS[1], id)
  redis.call('ZREM', KEYS[2], id)
end
return ids`;

export async function sweepOffline(): Promise<string[]> {
  const cutoff = Date.now() - OFFLINE_AFTER_MS;
  return (await redis.eval(SWEEP, 2, GEO, SEEN, cutoff)) as string[];
}
