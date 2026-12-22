# tapri-dispatch

Order dispatch and live tracking backend for Tomato Live. (Work in progress, see [PLAN.md](PLAN.md).)

## Run locally

```sh
cp .env.example .env
docker compose up -d      # postgres + redis
npm install
npm run dev               # http://localhost:3000/docs
npm test
```

## Status
- [x] Auth (JWT roles), validation, one error format
- [x] Orders, idempotent create, state machine
- [x] Eval hooks (`/api/eval/actors`)
- [x] Rider locations (Redis GEO), dispatch worker, offers, accept, race tests
- [ ] Tracking (SSE), payments webhook, support, simulator
