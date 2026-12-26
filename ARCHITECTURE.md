# Architecture

`tapri-dispatch` is a single Spring Boot 4.2 (Java 21) deployable backed by PostgreSQL (source of truth) and Redis (hot path: rider GEO index, dispatch queue, SSE pub/sub, and rate limiting).

## High-Level Flow

```
  Clients / Riders ──▶ Spring Boot API (:3000) ◀── Payment Webhook (HMAC-SHA256)
     (JWT + RateLimit)      │            │
                 SQL + Locks│            │ GEO / List / PubSub
                            ▼            ▼
                      PostgreSQL       Redis
                      (truth)          (hot path)
                            ▲            ▲
                            └─────┬──────┘
                          Async Dispatch Worker
                        + 2s Offer Expiry Sweep
                        + 15s Reconcile / Offline
```

## Modules

- `orders`: `POST /api/orders` (idempotent via `idempotency_keys`), `GET /api/orders/:id`, `POST /api/orders/:id/status` (role-checked state machine `PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED`, rolling kitchen prep average).
- `riders`: `POST /api/riders/:id/location` (pipelined `GEOADD` + `ZADD` + `HSET` in Redis, zero Postgres writes), `GET /api/riders/:id/offers`, `POST /api/riders/:id/offers/:offerId/accept`.
- `dispatch`: `DispatchQueue` (Redis list with 2s dedupe), `DispatchService` (Redis lock + `order -> offer -> rider` row locks + route batching + surge-aware radius), and `Background` workers/sweepers (2s expiry sweep with `FOR UPDATE SKIP LOCKED`, 15s reconcile + Lua offline sweep).
- `tracking`: `GET /api/orders/:id/track` SSE stream via `SseEmitter` and Redis pub/sub (`track:order:<id>`), dynamic haversine + speed-blended ETA, 20s stale-GPS flag, 15s heartbeat.
- `payments`: `POST /api/payments/webhook` raw-body HMAC-SHA256 verification (`t=<unix>,v1=<hex>`), +/-300s replay window, `payment_events` primary-key deduplication, amount check.
- `support`: `POST /api/support/ask` tool-calling assistant (`get_order`, `get_rider_eta`, `get_delay_signals`) using Gemini with deterministic fallback and persisted `delay_reason` classification.
- `eval`: `POST /api/eval/actors` batched actor seeding (`unnest` + Redis pipeline), gated by `ENABLE_EVAL=true`.
- `common`: HS256 JWT role interceptor, unified `{error:{code,message,details}}` exception handler, Redis Lua rate limiter (`429` + `Retry-After`), `X-Correlation-Id` filter, `/health`, and `/` -> `/docs` redirect.

## Concurrency & Correctness Guarantees

1. **No double assignment:** Redis per-order dispatch lock + Postgres partial unique index (`one_live_offer_per_order` on `offers(order_id) WHERE status='OFFERED'`) + `FOR UPDATE` locks in `order -> offer -> rider` order.
2. **No rider overload:** Dispatch locks the rider row before counting live offers, and `acceptOffer` runs `UPDATE riders SET load = load + 1 WHERE id=? AND load < capacity` inside the assignment transaction (backed by `CHECK (load >= 0 AND load <= capacity)`).
3. **Late acceptances:** `acceptOffer` checks `expires_at <= now()` directly in Postgres and returns `409 OFFER_EXPIRED` without mutating state.
4. **Hot-path scaling:** 5s rider GPS pings and live SSE location fan-out read/write only Redis (`riders:geo`, `riders:seen`, `rider:<id>:last`, `rider:<id>:orders`, `order:<id>:meta`).

For detailed tradeoff notes, see [DECISIONS.md](DECISIONS.md).
