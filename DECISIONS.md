# Engineering Decisions

Notes on the tradeoffs I made while building `tapri-dispatch` and why.

## 1. Modular monolith instead of microservices
The system has orders, rider locations, async dispatch, live tracking, payments, and support. Instead of splitting into 4-5 Spring Boot services with Kafka, I kept one deployable with clear packages (`orders`, `riders`, `dispatch`, `tracking`, `payments`, `support`, `eval`). A single JAR with Postgres and Redis is much easier to deploy, keep alive during evaluation, and debug. Background workers can still be turned off per instance (`WORKERS=false`) if API replicas need to scale separately.

## 2. Plain SQL (`JdbcTemplate`) instead of JPA/Hibernate
Dispatch and offer acceptance depend on exact row-lock ordering (`order -> offer -> rider`) and atomic conditional updates (`load < capacity`). Using `JdbcTemplate` and `TransactionTemplate` keeps every `FOR UPDATE` lock and `WHERE load < capacity` check explicit in one place, with no hidden ORM flush order or stale entity cache issues.

## 3. Preventing double assignment and rider overload
1. **Redis dispatch lock** (`SET NX PX`) stops two workers from working on the same order at once.
2. **Postgres partial unique index** (`one_live_offer_per_order` on `offers(order_id) WHERE status='OFFERED'`) blocks two live offers for the same order at the DB level, even if a Redis lock expires.
3. **Consistent lock order (`order -> offer -> rider`)** inside one transaction avoids deadlocks between dispatch and accept.
4. **Two-step capacity check during dispatch:** lock `riders FOR UPDATE`, then count live offers in a second query. Putting the count as a subquery inside the locking query reads the pre-lock snapshot (our concurrency test caught this bug).
5. **Atomic capacity check on accept:** `UPDATE riders SET load = load + 1 WHERE id=? AND load < capacity` plus a DB `CHECK (load >= 0 AND load <= capacity)`. Delivering or cancelling decrements `load` in the same transaction.

## 4. Accepting after the 30-second timeout
The timeout is enforced by `expires_at <= now()` inside `acceptOffer`, not by the background timer. Even if the 2-second expiry sweeper hasn't run yet, a late accept immediately returns `409 OFFER_EXPIRED` and changes nothing. The sweeper (`FOR UPDATE SKIP LOCKED`) only moves stuck orders forward: marking stale offers `EXPIRED`, putting ghosting riders on a 20s cooldown, and re-queuing dispatch.

## 5. Scaling 5-second rider pings (no Postgres on the hot path)
Each ping runs a single pipelined Redis round trip: `GEOADD riders:geo`, `ZADD riders:seen`, and `HSET rider:<id>:last`. Active order assignments and route coordinates are cached in Redis (`rider:<id>:orders` and `order:<id>:meta`) whenever an order is assigned or changes status, so `publishRiderLocation` calculates ETA and publishes to Redis pub/sub without querying Postgres.

- Offline detection runs an atomic Lua script (`ZRANGEBYSCORE` + `ZREM`) so a rider who pings mid-sweep isn't dropped.
- To scale to multiple cities later: shard `riders:geo` by city or geohash prefix.

## 6. Redis list + reconciler instead of Kafka
`DispatchQueue` uses a Redis list with a 2-second dedupe key. A process crash could lose an in-flight job, so `reconcileReadyOrders()` runs every 15 seconds to re-queue any `READY` order that has no rider and no live offer. Much simpler to run than Kafka while still recovering from dropped jobs.

## 7. Real-world Indian city edge cases
- **GPS drops (flyovers, basements):** pings >20s old are marked `stale: true` in tracking while keeping the last known speed and position for ETA; riders are only marked offline after 60s of silence.
- **Ghosting offers:** letting an offer expire puts the rider on a 20s cooldown so the order moves to the next rider quickly.
- **Slow kitchens:** each restaurant keeps a rolling average of `ACCEPTED -> READY` prep time (`avg_prep_seconds`), which feeds into pre-pickup ETA and `restaurant_slow` delay classification.

## 8. Things live deployment caught
- **Batching `/api/eval/actors`:** seeding 100+ actors with individual inserts timed out over remote Neon/Redis; switched to 3 `unnest` batch queries + 1 Redis pipeline.
- **Idle polling bandwidth:** a 1s `BRPOP` timeout and 1s/5s DB sweeps burned ~14 GB of outbound TLS bandwidth while idle on Render; bumped `BRPOP` timeout to 15s (still wakes immediately on push) and tuned sweeper intervals to 2s/15s.

## 9. Known limitations at larger scale
- `idempotency_keys` and `payment_events` grow without bounds; in production a nightly job would prune rows older than 7-30 days.
- Rate limiting keys unauthenticated traffic by IP; behind a proxy, `X-Forwarded-For` should be limited to trusted proxy hops.
