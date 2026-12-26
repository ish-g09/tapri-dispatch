# tapri-dispatch (Tomato Live Backend)

Order dispatch and live tracking backend for **Tomato Live**, built with **Java 21, Spring Boot 4.2, PostgreSQL, and Redis**.

- **Live Deployment:** https://tapri-dispatch.onrender.com
- **API Docs (OpenAPI / Swagger UI):** https://tapri-dispatch.onrender.com/docs (JSON spec at `/v3/api-docs`)
- **Health Check:** `GET /health` (checks Postgres + Redis)
- **Design Notes:** [DECISIONS.md](DECISIONS.md)

## Architecture

```
                         ┌───────────────────────────┐
  Clients / Riders ─────▶│  Spring Boot API (:3000)  │◀──── Payment Webhook (HMAC)
  (JWT + Rate Limit)     │  orders · riders · eval   │
                         │  payments · support · SSE │
                         └──────┬─────────────┬──────┘
                                │             │
                    SQL + Locks │             │ GEO / Queue / PubSub / RateLimit
                                ▼             ▼
                         ┌────────────┐ ┌───────────┐
                         │ PostgreSQL │ │   Redis   │
                         │ (truth)    │ │ (hot path)│
                         └─────▲──────┘ └─────▲─────┘
                               │              │
                         ┌─────┴──────────────┴─────┐
                         │   Async Dispatch Worker  │
                         │  + 1s Offer Expiry Sweep │
                         │  + 5s Reconcile / Offline│
                         └──────────────────────────┘
```

### Package layout
- `orders` — idempotent order creation (`Idempotency-Key`), strict state machine (`PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED`, cancellation rules), rolling kitchen prep average.
- `riders` — 5s GPS pings into Redis GEO, atomic Lua 60s offline sweep, live offers, accept endpoint.
- `dispatch` — async Redis-backed queue, worker pool, route batching (pickup ≤ 500m & drop ≤ 1.5km), surge-aware radius expansion, 30s offer expiry + 20s ghosting cooldown, 5s reconciler.
- `tracking` — `GET /api/orders/:id/track` SSE stream fanned out via Redis pub/sub (`track:order:<id>`), dynamic haversine + speed-blended ETA, 20s GPS-stale flag.
- `payments` — `POST /api/payments/webhook` raw-body HMAC-SHA256 verification (`X-Signature: t=...,v1=...`), ±300s timestamp window, `payment_events` replay guard, amount check.
- `support` — `POST /api/support/ask` grounded tool-calling assistant (`get_order`, `get_rider_eta`, `get_delay_signals`) with Gemini function-calling + deterministic grounded fallback + persisted ops delay classification.
- `eval` — `POST /api/eval/actors` (gated by `ENABLE_EVAL=true`).
- `common` — HS256 JWT role auth, unified `{error:{code,message,details}}` handler, Redis Lua rate limiter (`429` + `Retry-After`), `X-Correlation-Id`, `/health`.

## Live Tracking (SSE)

Connect with either `Authorization: Bearer <customer-or-admin-jwt>` or `?token=<jwt>` (for browser `EventSource`):

```sh
curl -N -H "Authorization: Bearer $CUSTOMER_TOKEN" \
  http://localhost:3000/api/orders/$ORDER_ID/track
```

Events emitted:
- `snapshot` — sent immediately on connect (`order_id`, `status`, `rider_id`, `rider_location` with `stale` flag, `eta_seconds`, `eta_minutes`).
- `status` — sent whenever the order transitions or a rider is assigned.
- `rider_location` — sent on every assigned rider GPS ping with updated `lat`, `lng`, and ETA.
- `eta` — updated `eta_seconds` / `eta_minutes`.
- `: ping` — comment heartbeat every 15s to keep proxy connections alive. Stream closes automatically on `DELIVERED` or `CANCELLED`.

## Key Walkthrough Answers

1. **Preventing double assignment & overload:** Redis per-order dispatch lock + Postgres partial unique index (`one_live_offer_per_order`) + consistent `order → offer → rider` row-lock order + atomic `UPDATE riders SET load = load + 1 WHERE id=? AND load < capacity` + DB `CHECK (load >= 0 AND load <= capacity)`.
2. **Accept after 30s timeout:** Checked in Postgres via `expires_at <= now()` inside `acceptOffer`, returning `409 OFFER_EXPIRED` with zero side effects—correctness never relies on the sweeper timer.
3. **Scaling 5s location pings:** Pings write only to Redis (`GEOADD` + `ZADD` + `HSET` in one pipeline). Active rider→order mappings and route coordinates are cached in Redis on status change, so location pings and live ETA fan-out never touch Postgres.

## Run Locally

```sh
docker compose up -d          # Postgres 16 + Redis 7
ENABLE_EVAL=true ./mvnw spring-boot:run
# Open http://localhost:3000/docs
```

Run the test suite (20 tests: state machine, dispatch races, payment webhook, SSE tracking, AI support, rate limit, route batching):

```sh
./mvnw test
```

Run the load simulator (100 moving riders, 300 orders over 2 minutes, or `--fast` for a quick 15s check):

```sh
./scripts/verify.sh http://localhost:3000 --fast
python3 scripts/simulate.py --url http://localhost:3000 --riders 100 --orders 300 --duration 120
```

### Benchmarks
- **Local (`--fast`: 25 riders, 60 orders, 15s):** **60 / 60** assigned & delivered · **p50 = 1.09s, p95 = 2.41s** · **0** double assignments · **0** overloaded riders · **0** errors.
- **Live Render free tier (100 riders, 300 orders, 120s):** **300 / 300** READY · **51** assigned & delivered within drain window (0.1 CPU instance saturated by 100-thread 0.4s offer polling) · **0** double assignments · **0** overloaded riders · **0** errors.

## Configuration

See [.env.example](.env.example). On platforms like Render / Railway / Fly, `DATABASE_URL` (`postgres://...`) is automatically converted to JDBC properties at startup. Set `ENABLE_EVAL=true`, `WEBHOOK_SECRET=whsec_aiopen_r2_test`, and a strong `JWT_SECRET` in deployment.

## How AI Was Used

I used AI coding assistants as a pair programmer to speed up boilerplate, Spring Boot 4.2 / Jackson 3 wiring, and test scaffolding, while owning the architecture, locking rules, and tradeoff decisions myself (see [DECISIONS.md](DECISIONS.md)):
- **Stack choice:** Started with a quick Node/TS prototype, then rewrote in **Java 21 + Spring Boot** (my primary stack) using explicit `JdbcTemplate` locks instead of JPA so every `FOR UPDATE` and capacity predicate stays visible.
- **Bugs & production fixes verified myself:** Fixed a pre-lock snapshot race in pending-offer counting caught by the concurrency suite, moved location fan-out completely off Postgres onto Redis, batched `/api/eval/actors` via `unnest` after hitting a remote DB timeout on Render, and tuned background polling after spotting high idle outbound bandwidth in Render metrics.
