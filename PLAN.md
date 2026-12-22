# Tomato Live — Build Plan (solo, AccioJob AI Open Round 2)

**Deadline:** 26 Dec 2026, 11:59 PM IST (late = not scored). Submit by evening of the 26th.
**Deliverables:** public GitHub repo (created after brief unlock, history is reviewed), live deployed link that stays up, ~3 line summary, then a 15–20 min walkthrough.
**Scoring:** API/auth 10 · state machine+idempotency 15 · location store 10 · dispatch concurrency 20 · realtime+ETA 15 · payment webhook 10 · AI support 10 · engineering 10 · bonus +30.

## 0. Working rules (AI use, honestly)
- AI is allowed, but you must explain where and why you used it. Never claim it wasn't used.
- Make decisions yourself. Keep `DECISIONS.md` in your own words: problem, options, why this one.
- Small, frequent commits with plain messages (`fix: late accept returned 200`). No giant single commit.
- Be able to explain every file. Practise the 3 walkthrough answers (section 3).
- Skip a fancy frontend. Spend time on concurrency correctness, tracking, ETA.

## 1. Stack
- Node + TypeScript + Fastify (schema validation, `@fastify/swagger` → `/docs`)
- Postgres = source of truth (PostGIS not needed)
- Redis = rider GEO index, BullMQ dispatch queue, pub/sub for tracking, rate limit
- SSE for tracking (simple, curl-testable)
- Deploy: Render/Railway (or Fly) with managed Postgres + Redis, always-on during evaluation
- Env: `ENABLE_EVAL=1`, `WEBHOOK_SECRET=whsec_aiopen_r2_test`, `JWT_SECRET`, `DATABASE_URL`, `REDIS_URL`, optional `GEMINI_API_KEY`
- Modules: `auth, orders, riders, dispatch, tracking, payments, support, eval`

## 2. Our angle (real Indian-city problems; mention in README)
- **GPS drops** (flyovers, basements): last-known speed/heading feeds ETA; rider `stale` at 20s, `offline` at 60s.
- **Riders ghosting offers:** expired offer → short cooldown for that rider, order moves to next rider within ~1s.
- **Slow kitchens:** track per-restaurant avg ACCEPTED→READY time; add to ETA.
- Names: keep "Tomato Live" in API/docs (required). Repo name local-sounding: `tapri-dispatch`. Plain default styling for any page; one small live-map page max.

## 3. Core design (walkthrough answers)

### Double assignment prevention (layers)
1. `offers` partial unique index `(order_id) WHERE status='OFFERED'` → one live offer per order.
2. Accept is one transaction:
   - `SELECT … FROM offers WHERE id=$1 FOR UPDATE`
   - require `status='OFFERED' AND expires_at > now()`
   - `UPDATE orders SET rider_id=$r WHERE id=$o AND rider_id IS NULL` → 0 rows = fail
   - `UPDATE riders SET load=load+1 WHERE id=$r AND load < capacity` → 0 rows = fail
3. DELIVERED / CANCELLED decrement load in the same txn as the status change.
4. Per-order dispatch lock in Redis (`SET NX PX`); DB constraints remain the real guard if lock expires.
5. Candidate filter skips riders where `load + pending offers >= capacity`.

### Accept after timeout
`409 OFFER_EXPIRED`, nothing changes. Enforced by `expires_at` check in the DB, not by the timer. Sweeper (every 1s, `FOR UPDATE SKIP LOCKED`) marks stale offers EXPIRED and re-queues dispatch; it only moves things forward, never decides correctness.

### Location writes scale
- Ping = Redis pipeline: `GEOADD riders:geo` + `ZADD riders:seen <ts>`. No Postgres on hot path. 100k riders / 5s ≈ 20k writes/s, fine for Redis.
- Optional history: Redis stream → batch flush to Postgres every 30s.
- Offline sweeper: `ZRANGEBYSCORE riders:seen -inf now-60s` → `ZREM` from GEO + mark offline.
- Nearest: `GEOSEARCH BYRADIUS 3km ASC COUNT 20`, then filter capacity/online in SQL.
- Bigger scale: shard GEO key per city/geohash cell; last location in hash.

## 4. Requirements checklist
- **M1 Auth:** JWT with `role` claim (customer/restaurant/rider/admin), guard preHandler, schema validation, one error shape `{error:{code,message,details}}`.
- **M2 State machine:** transition table in one file. `PLACED→ACCEPTED→READY→PICKED_UP→DELIVERED`. Cancel allowed in PLACED/ACCEPTED (customer/restaurant); READY admin-only; refused after PICKED_UP. Illegal → `409 ILLEGAL_TRANSITION`. Idempotency table keyed `(user, Idempotency-Key)` storing request hash + response; same key different body → 422; same key same body → same response.
- **M3:** see section 3.
- **M4 Dispatch:** READY enqueues a job (never in HTTP handler). Find nearest eligible rider → offer with 30s expiry → on expire/decline next rider (exclude tried). No candidates → widen radius, retry with backoff.
- **M5 Tracking:** SSE `/api/orders/:id/track`, only that order's customer (or admin). Snapshot on connect, then `status`, `rider_location`, `eta` events, heartbeat 15s. Fan-out via Redis pub/sub. ETA = haversine / ~18 km/h with EMA of observed speed; pre-pickup ETA = rider→restaurant + kitchen wait + restaurant→customer.
- **M6 Payments:** HMAC-SHA256 over raw body `"<t>.<raw>"`, `timingSafeEqual`; reject if `|now−t| > 300s`; store `event.id` unique → replay returns 200 no-op; check amount == order total; restaurant ACCEPT only when `payment_status=PAID` else `409 PAYMENT_PENDING`. Mock endpoint to fire signed webhook for demo.
- **M7 Support:** `POST /api/support/ask` — LLM tool loop (Gemini free tier) with tools `get_order`, `get_rider_eta`, `get_delay_signals`; prompt: answer only from tool output, else "can't find that". Response includes `sources`. Delay classification rule-based, stored on order: `restaurant_slow | no_rider_available | rider_stalled | payment_delay | traffic_eta_drift`. Deterministic fallback when no LLM so tests never fail on outage.
- **Eval hooks (keep exact):**
  - `POST /api/eval/actors` `{riders,restaurants,customers,near:{lat,lng},rider_capacity}` → `{riders:[{id,token,capacity}],restaurants:[{id,token}],customers:[{id,token}]}` (env-flag gated; riders seeded within search radius of `near`, marked online with a location).
  - `GET /api/riders/:id/offers` → `{offers:[{offer_id,order_id}]}`
  - `POST /api/payments/webhook` body `{id,type:"payment.succeeded",data:{order_id,amount}}`, header `X-Signature: t=<unix>,v1=<hex>`
  - Order JSON includes `id, status, total`.
- **Required routes:** `POST /api/orders` (Idempotency-Key), `POST /api/orders/:id/status`, `POST /api/riders/:id/location`, `POST /api/riders/:id/offers/:offerId/accept`, `GET /api/orders/:id`, `GET /api/orders/:id/track`, `/docs`.

## 5. Bonus (cheap, must work live)
- Rate limiting: `@fastify/rate-limit` on Redis; higher limit on location endpoint.
- Batching: rider with 1 order + spare capacity gets a new READY order first if pickup within 500m and drop within 1.5km.
- Surge-aware: per-area orders/free-riders ratio; when high, widen radius and prioritise oldest orders.

## 6. Tests & simulator
- Race tests (G1): 50 parallel accepts on one offer → exactly 1 wins; 1 rider accepting 5 offers in parallel with capacity 2 → exactly 2 win; accept after expiry → 409; forged webhook → 401/400; replayed webhook → no double effect; illegal transitions rejected; idempotent order create.
- `scripts/simulate.ts` (G2): 100 riders ping every 5s on random walks; 300 orders over 2 min with pay→accept→ready→deliver automated. Assert zero orders with >1 rider and no rider over capacity; print p50/p95 time-to-assign. Run against the deployed URL; put numbers in README.

## 7. Schedule
| Day | Work |
|---|---|
| 22 Dec | Repo, schema, auth, validation, error format, order API, state machine, idempotency, eval hooks, `/docs`. Deploy hello version early. |
| 23 Dec | Location store, offline sweeper, dispatch worker, offers, accept, sweeper, race tests. |
| 24 Dec | SSE tracking + ETA, payment webhook, simulator, fix what it exposes. |
| 25 Dec | Support endpoint + delay classification, bonuses, README (diagram, SSE docs, tradeoffs), DECISIONS.md. |
| 26 Dec | Buffer, final deploy check, repo public, submit by evening. |

## 8. Risks
- Free tiers sleep → use always-on during evaluation or keep-alive.
- No heavy frontend.
- Never dispatch inside HTTP handler.
- Test `near` coordinates must fall inside the search radius.
- Repo must be created AFTER brief unlock and be public.

## 9. Pre-submission checklist
- [ ] Repo public, fresh history, readable commits
- [ ] Live URL up; `/docs` loads; `ENABLE_EVAL=1`; secret `whsec_aiopen_r2_test`
- [ ] Simulator run against live URL: zero double assignment
- [ ] README: architecture, SSE/WS docs, 3 walkthrough answers, how AI was used
- [ ] 3-line summary written
