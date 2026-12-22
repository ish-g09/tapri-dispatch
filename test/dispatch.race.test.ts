import { describe, it, expect, beforeAll, afterAll } from "vitest";
import { randomUUID } from "node:crypto";
import { buildApp } from "../src/server.js";
import { pool, migrate } from "../src/db/pool.js";
import { redis } from "../src/redis.js";
import { closeQueue } from "../src/modules/dispatch/queue.js";
import { dispatchOrder } from "../src/modules/dispatch/service.js";

// These need Postgres + Redis (docker compose up -d).
let app: Awaited<ReturnType<typeof buildApp>>;

const auth = (token: string, extra: object = {}) => ({ authorization: `Bearer ${token}`, ...extra });

async function actors(riders: number, capacity = 2) {
  // a fresh patch of map per scenario, so riders from other scenarios are never "nearby"
  const near = { lat: 10 + Math.random() * 20, lng: 70 + Math.random() * 20 };
  const res = await app.inject({
    method: "POST",
    url: "/api/eval/actors",
    payload: { riders, restaurants: 1, customers: 1, near, rider_capacity: capacity },
  });
  expect(res.statusCode).toBe(200);
  return res.json();
}

// an order that is paid, accepted and READY (without going through the queue)
async function readyOrder(a: any) {
  const res = await app.inject({
    method: "POST",
    url: "/api/orders",
    headers: auth(a.customers[0].token, { "idempotency-key": randomUUID() }),
    payload: { restaurant_id: a.restaurants[0].id, items: [{ name: "dosa", price: 120 }] },
  });
  expect(res.statusCode).toBe(201);
  const id = res.json().id as string;
  await pool.query(`UPDATE orders SET payment_status='PAID' WHERE id=$1`, [id]);
  for (const s of ["ACCEPTED", "READY"]) {
    const r = await app.inject({
      method: "POST",
      url: `/api/orders/${id}/status`,
      headers: auth(a.restaurants[0].token),
      payload: { status: s },
    });
    expect(r.statusCode).toBe(200);
  }
  return id;
}

const accept = (a: any, riderIdx: number, offerId: string) =>
  app.inject({
    method: "POST",
    url: `/api/riders/${a.riders[riderIdx].id}/offers/${offerId}/accept`,
    headers: auth(a.riders[riderIdx].token),
  });

beforeAll(async () => {
  await migrate();
  app = await buildApp();
});
afterAll(async () => {
  await app.close();
  await closeQueue();
  await pool.end();
  redis.disconnect();
});

describe("dispatch under concurrency", () => {
  it("20 parallel dispatches of one order leave exactly one live offer", async () => {
    const a = await actors(5);
    const id = await readyOrder(a);
    await Promise.all(Array.from({ length: 20 }, () => dispatchOrder(id)));
    const { rows } = await pool.query(`SELECT count(*)::int n FROM offers WHERE order_id=$1 AND status='OFFERED'`, [id]);
    expect(rows[0].n).toBe(1);
  });

  it("the database refuses a second live offer for the same order", async () => {
    const a = await actors(2);
    const id = await readyOrder(a);
    await dispatchOrder(id);
    await expect(
      pool.query(`INSERT INTO offers (order_id, rider_id, expires_at) VALUES ($1,$2, now() + interval '30 seconds')`, [
        id,
        a.riders[1].id,
      ]),
    ).rejects.toMatchObject({ code: "23505" });
  });

  it("a rider with capacity 2 can win at most 2 of 5 simultaneous accepts", async () => {
    const a = await actors(1, 2);
    const offerIds: string[] = [];
    const orderIds: string[] = [];
    for (let i = 0; i < 5; i++) {
      const id = await readyOrder(a);
      orderIds.push(id);
      // bypass dispatch's own capacity check so we test accept's guarantee on its own
      const o = await pool.query(
        `INSERT INTO offers (order_id, rider_id, expires_at) VALUES ($1,$2, now() + interval '30 seconds') RETURNING id`,
        [id, a.riders[0].id],
      );
      offerIds.push(o.rows[0].id);
    }
    const results = await Promise.all(offerIds.map((o) => accept(a, 0, o)));
    const won = results.filter((r) => r.statusCode === 200).length;
    expect(won).toBe(2);
    expect(results.filter((r) => r.statusCode === 409).every((r) => r.json().error.code === "RIDER_AT_CAPACITY")).toBe(true);
    const { rows } = await pool.query(`SELECT load FROM riders WHERE id=$1`, [a.riders[0].id]);
    expect(rows[0].load).toBe(2);
  });

  it("accepting after the 30s window is a 409 and assigns nothing", async () => {
    const a = await actors(1);
    const id = await readyOrder(a);
    await dispatchOrder(id);
    const { rows } = await pool.query(`SELECT id FROM offers WHERE order_id=$1`, [id]);
    await pool.query(`UPDATE offers SET expires_at = now() - interval '1 second' WHERE id=$1`, [rows[0].id]);
    const res = await accept(a, 0, rows[0].id);
    expect(res.statusCode).toBe(409);
    expect(res.json().error.code).toBe("OFFER_EXPIRED");
    const o = await pool.query(`SELECT rider_id FROM orders WHERE id=$1`, [id]);
    expect(o.rows[0].rider_id).toBeNull();
  });

  it("retrying an accept is safe", async () => {
    const a = await actors(1);
    const id = await readyOrder(a);
    await dispatchOrder(id);
    const { rows } = await pool.query(`SELECT id FROM offers WHERE order_id=$1`, [id]);
    const first = await accept(a, 0, rows[0].id);
    const again = await accept(a, 0, rows[0].id);
    expect(first.statusCode).toBe(200);
    expect(again.statusCode).toBe(200);
    const r = await pool.query(`SELECT load FROM riders WHERE id=$1`, [a.riders[0].id]);
    expect(r.rows[0].load).toBe(1);
  });

  it("10 riders, 25 orders, everything in parallel: no double assignment, no overload", async () => {
    const a = await actors(10, 2);
    const ids = await Promise.all(Array.from({ length: 25 }, () => readyOrder(a)));
    await Promise.all(ids.flatMap((id) => [dispatchOrder(id), dispatchOrder(id), dispatchOrder(id)]));

    const offers = await pool.query(
      `SELECT id, rider_id FROM offers WHERE order_id = ANY($1::uuid[]) AND status='OFFERED'`,
      [ids],
    );
    const idx = new Map<string, number>(a.riders.map((r: any, i: number) => [r.id, i]));
    const outcomes = await Promise.all(offers.rows.map((o) => accept(a, idx.get(o.rider_id)!, o.id)));
    // dispatch itself must never hand out more live offers than a rider can carry
    expect(offers.rowCount).toBeLessThanOrEqual(20);
    expect(outcomes.every((o) => o.statusCode === 200)).toBe(true);

    const riders = await pool.query(`SELECT id, load, capacity FROM riders WHERE id = ANY($1::uuid[])`, [
      a.riders.map((r: any) => r.id),
    ]);
    for (const r of riders.rows) expect(r.load).toBeLessThanOrEqual(r.capacity);
    const assigned = await pool.query(`SELECT count(*)::int n FROM orders WHERE id = ANY($1::uuid[]) AND rider_id IS NOT NULL`, [ids]);
    const totalLoad = riders.rows.reduce((s, r) => s + r.load, 0);
    expect(assigned.rows[0].n).toBe(totalLoad);
    expect(assigned.rows[0].n).toBe(20); // 10 riders x capacity 2
  }, 30_000);
});
