# tapri-dispatch

Order dispatch and live tracking backend for Tomato Live. Java 21, Spring Boot, Postgres, Redis.
Work in progress, see [PLAN.md](PLAN.md).

## Run locally

```sh
docker compose up -d          # postgres + redis
./mvnw spring-boot:run        # http://localhost:3000/docs
./mvnw test                   # needs the compose services up
```

Config is plain environment variables, see [.env.example](.env.example). Defaults work with the compose file.

## Layout
- `orders`: create (idempotent), get, status + state machine
- `riders`: location pings (Redis GEO), offers, accept
- `dispatch`: queue, worker, offer expiry, reconcile sweeper
- `eval`: test hooks, only when `ENABLE_EVAL=true`
- `common`: auth (HS256 JWT), error format, db helper

## Status
- [x] Auth, validation, one error format
- [x] Orders, idempotent create, state machine
- [x] Rider locations, dispatch worker, offers, accept, race tests
- [x] Payment webhook (HMAC signature, replay & amount checks)
- [x] Tracking (SSE + Redis pub/sub) and live ETA
- [x] AI support (`POST /api/support/ask`) with tool calls, fallback, and delay classification
- [x] Bonuses: Redis Lua rate limiting, route batching, surge-aware dispatch
- [x] Load simulator (`scripts/simulate.py`) & one-command verifier (`scripts/verify.sh`)
- [ ] Live deployment & final README/DECISIONS polish
