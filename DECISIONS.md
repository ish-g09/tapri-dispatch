# Engineering Decisions

Short notes on the tradeoffs I made while building `tapri-dispatch` and why.

## 1. Modular monolith instead of microservices
**Problem:** The system has orders, rider locations, async dispatch, live tracking, payments, and support.
**Options:** Split into 4–5 Spring Boot services + Kafka, or keep one deployable with clear package boundaries (`orders`, `riders`, `dispatch`, `tracking`, `payments`, `support`, `eval`).
**Choice:** One deployable. A single JAR with Postgres + Redis is much easier to deploy reliably, keep alive under evaluation, and debug. Background workers can still be turned off per instance (`WORKERS=false`) if API replicas need to scale horizontally.

## 2. Explicit SQL (`JdbcTemplate`) instead of JPA/Hibernate
**Problem:** Dispatch and offer acceptance depend on exact row-lock ordering (`order → offer → rider`) and atomic conditional updates (`load < capacity`).
**Choice:** Plain `JdbcTemplate` + `TransactionTemplate`. Every `FOR UPDATE` lock and `WHERE load < capacity` predicate is visible in one place—no hidden ORM flush ordering or stale entity caches.

## 3. Preventing double assignment and rider overload
**Layers (defense in depth):**
1. **Redis dispatch lock** (`SET NX PX`) stops two workers from racing on the same order.
2. **Postgres partial unique index** (`one_live_offer_per_order` on `offers(order_id) WHERE status='OFFERED'`) makes two concurrent live offers for the same order physically impossible even if a Redis lock expires.
3. **Lock order (`order → offer → rider`)** inside a single transaction prevents deadlocks when dispatch and accept run concurrently.
4. **Two-statement capacity check during dispatch:** lock `riders FOR UPDATE`, then count live offers in a second query. (A subquery inside the locking query reads the pre-lock snapshot—our concurrency test caught this exact bug.)
5. **Atomic capacity guard on accept:** `UPDATE riders SET load = load + 1 WHERE id=? AND load < capacity` + DB `CHECK (load >= 0 AND load <= capacity)`. Delivering or cancelling decrements `load` in the same transaction.

## 4. What happens when a rider accepts after the 30-second timeout
Correctness is enforced by the DB check `expires_at <= now()` inside `acceptOffer`, **not** by the background timer. Even if the 2-second expiry sweeper hasn't run yet, a late accept immediately gets `409 OFFER_EXPIRED` and changes nothing. The sweeper (`FOR UPDATE SKIP LOCKED`) only moves orders forward—marking stale offers `EXPIRED`, applying a 20s cooldown to riders who ghost offers, and re-queuing dispatch.

## 5. Scaling 5-second rider location pings (zero Postgres on the hot path)
A ping runs one pipelined Redis round trip: `GEOADD riders:geo`, `ZADD riders:seen`, `HSET rider:<id>:last`. Active order assignments and route coordinates are cached in Redis (`rider:<id>:orders` and `order:<id>:meta`) whenever an order is assigned or changes status, so `publishRiderLocation` computes ETA and publishes to Redis pub/sub without touching Postgres.
- Offline detection runs an atomic Lua script (`ZRANGEBYSCORE` + `ZREM`) so a rider who pings mid-sweep is never accidentally dropped.
- At multi-city scale: shard `riders:geo` by city or geohash prefix.

## 6. Redis list + reconciler instead of Kafka
`DispatchQueue` uses a Redis list with a 2-second dedupe key. A process crash could drop an in-flight job, so `reconcileReadyOrders()` runs every 15 seconds to re-queue any `READY` order that has no rider and no live offer. Simpler to operate than Kafka while staying self-healing.

## 7. Real-world Indian city edge cases
- **GPS drops (flyovers, basements):** pings >20s old are flagged `stale: true` in tracking while keeping the last known speed/position for ETA; riders are only marked offline after 60s of silence.
- **Ghosting offers:** letting an offer expire puts the rider on a 20s cooldown so the order moves on to the next rider quickly.
- **Slow kitchens:** each restaurant maintains an exponential moving average of `ACCEPTED → READY` prep time (`avg_prep_seconds`), which feeds directly into pre-pickup ETA and `restaurant_slow` delay classification.

## 8. Things live deployment caught
- **Batching `/api/eval/actors`:** Seeding 100+ actors with individual inserts timed out over remote Neon/Redis; switched to 3 `unnest` batch queries + 1 Redis pipeline.
- **Idle polling bandwidth:** A 1s `BRPOP` timeout and 1s/5s DB sweeps burned ~14 GB of outbound TLS bandwidth while idle on Render; increased `BRPOP` timeout to 15s (still wakes immediately on push) and tuned sweeper intervals to 2s/15s.

## 9. Known limitations at larger scale
- `idempotency_keys` and `payment_events` tables grow unboundedly; in production a nightly job would prune rows older than 7–30 days.
- Rate limiting keys unauthenticated traffic by IP; behind a proxy, `X-Forwarded-For` should be restricted to trusted proxy hops.
