import { tx, pool } from "../../db/pool.js";
import { redis } from "../../redis.js";
import { AppError } from "../../errors.js";
import { config } from "../../config.js";
import { nearbyRiders } from "../riders/locationStore.js";
import { enqueueDispatch } from "./queue.js";

// Lock order used everywhere that touches several rows: order -> offer -> rider.
// Keeping it consistent is what keeps these transactions from deadlocking.

function radiusFor(waitedSeconds: number) {
  if (waitedSeconds < 45) return 3;
  if (waitedSeconds < 120) return 5;
  return 8; // nobody close for a while, widen the net
}

/**
 * Try to put one live offer on a READY order. Safe to call any number of times, from any
 * number of workers: the Redis lock stops pile-ups, the order row lock serialises the
 * decision, and the partial unique index on offers is the final backstop.
 */
export async function dispatchOrder(orderId: string): Promise<boolean> {
  const lockKey = `lock:dispatch:${orderId}`;
  if (!(await redis.set(lockKey, "1", "PX", 10_000, "NX"))) return false;
  try {
    return await tx(async (c) => {
      const o = (
        await c.query(
          `SELECT o.id, o.status, o.rider_id, o.updated_at, u.lat, u.lng
             FROM orders o JOIN users u ON u.id = o.restaurant_id
            WHERE o.id = $1 FOR UPDATE OF o`,
          [orderId],
        )
      ).rows[0];
      if (!o || o.status !== "READY" || o.rider_id) return false;

      // a live offer exists (even one that just expired but the sweeper hasn't flipped yet)
      const live = await c.query(`SELECT 1 FROM offers WHERE order_id=$1 AND status='OFFERED'`, [orderId]);
      if (live.rowCount) return false;

      const waited = (Date.now() - new Date(o.updated_at).getTime()) / 1000;
      const near = await nearbyRiders(o.lat, o.lng, radiusFor(waited), 30);
      if (!near.length) return markNoRider(c, orderId);

      // skip riders cooling off after ignoring an offer, or already tried for this order recently
      const ok = new Set(
        (
          await c.query(
            `SELECT r.id FROM riders r
              WHERE r.id = ANY($1::uuid[])
                AND (r.cooldown_until IS NULL OR r.cooldown_until < now())
                AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id=$2 AND f.rider_id=r.id
                                  AND f.created_at > now() - interval '90 seconds')`,
            [near.map((n) => n.id), orderId],
          )
        ).rows.map((r) => r.id as string),
      );

      for (const cand of near) {
        if (!ok.has(cand.id)) continue;
        // lock the rider first, then count in a *second* statement: a subquery in the locking
        // statement would use the pre-lock snapshot and miss offers committed while we waited.
        const r = (await c.query(`SELECT capacity, load FROM riders WHERE id=$1 FOR UPDATE`, [cand.id])).rows[0];
        if (!r) continue;
        const pending = (
          await c.query(
            `SELECT count(*)::int n FROM offers WHERE rider_id=$1 AND status='OFFERED' AND expires_at > now()`,
            [cand.id],
          )
        ).rows[0].n;
        if (r.load + pending >= r.capacity) continue;

        await c.query(
          `INSERT INTO offers (order_id, rider_id, expires_at) VALUES ($1,$2, now() + make_interval(secs => $3))`,
          [orderId, cand.id, config.offerTtlSeconds],
        );
        await c.query(
          `INSERT INTO order_events (order_id, type, meta) VALUES ($1,'offered',$2)`,
          [orderId, JSON.stringify({ rider_id: cand.id, km: cand.km })],
        );
        return true;
      }
      return markNoRider(c, orderId);
    });
  } finally {
    await redis.del(lockKey);
  }
}

async function markNoRider(c: any, orderId: string) {
  await c.query(`UPDATE orders SET delay_reason='no_rider_available' WHERE id=$1 AND delay_reason IS NULL`, [orderId]);
  return false;
}

export async function acceptOffer(riderId: string, offerId: string) {
  return tx(async (c) => {
    const peek = (await c.query(`SELECT order_id FROM offers WHERE id=$1 AND rider_id=$2`, [offerId, riderId])).rows[0];
    if (!peek) throw new AppError(404, "OFFER_NOT_FOUND", "No such offer for this rider");

    const order = (await c.query(`SELECT * FROM orders WHERE id=$1 FOR UPDATE`, [peek.order_id])).rows[0];
    const offer = (
      await c.query(`SELECT *, expires_at <= now() AS late FROM offers WHERE id=$1 FOR UPDATE`, [offerId])
    ).rows[0];

    // a retried accept (flaky mobile network) gets the same answer instead of an error
    if (offer.status === "ACCEPTED") return order;
    if (offer.status === "EXPIRED" || (offer.status === "OFFERED" && offer.late)) {
      throw new AppError(409, "OFFER_EXPIRED", "This offer ran out of time and may have gone to another rider");
    }
    if (offer.status !== "OFFERED") throw new AppError(409, "OFFER_NOT_ACTIVE", `Offer is ${offer.status}`);
    if (order.status !== "READY" || order.rider_id) {
      throw new AppError(409, "ORDER_UNAVAILABLE", "Order is no longer waiting for a rider");
    }

    // the capacity guarantee: this UPDATE can only succeed while load < capacity
    const slot = await c.query(`UPDATE riders SET load = load + 1 WHERE id=$1 AND load < capacity`, [riderId]);
    if (!slot.rowCount) throw new AppError(409, "RIDER_AT_CAPACITY", "You are carrying the maximum number of orders");

    const upd = await c.query(
      `UPDATE orders SET rider_id=$2, updated_at=now() WHERE id=$1 AND rider_id IS NULL RETURNING *`,
      [order.id, riderId],
    );
    if (!upd.rowCount) throw new AppError(409, "ORDER_UNAVAILABLE", "Order was taken");
    await c.query(`UPDATE offers SET status='ACCEPTED' WHERE id=$1`, [offerId]);
    await c.query(`INSERT INTO order_events (order_id, type, meta) VALUES ($1,'assigned',$2)`, [
      order.id,
      JSON.stringify({ rider_id: riderId, offer_id: offerId }),
    ]);
    return upd.rows[0];
  });
}

export async function liveOffers(riderId: string) {
  const r = await pool.query(
    `SELECT id AS offer_id, order_id, expires_at FROM offers
      WHERE rider_id=$1 AND status='OFFERED' AND expires_at > now() ORDER BY created_at`,
    [riderId],
  );
  return r.rows;
}

/** Flip timed-out offers, give the ghosting rider a short cooldown, push the order to the next rider. */
export async function expireOffers(): Promise<number> {
  const rows = await tx(async (c) => {
    const r = await c.query(
      `UPDATE offers SET status='EXPIRED'
        WHERE id IN (SELECT id FROM offers WHERE status='OFFERED' AND expires_at < now()
                      ORDER BY expires_at LIMIT 200 FOR UPDATE SKIP LOCKED)
        RETURNING order_id, rider_id`,
    );
    if (r.rowCount) {
      await c.query(`UPDATE riders SET cooldown_until = now() + interval '20 seconds' WHERE id = ANY($1::uuid[])`, [
        r.rows.map((x) => x.rider_id),
      ]);
    }
    return r.rows;
  });
  for (const x of rows) await enqueueDispatch(x.order_id);
  return rows.length;
}

/** Safety net: READY orders nobody is offering (enqueue failed, no riders earlier, worker crashed). */
export async function reconcileReadyOrders(): Promise<number> {
  const r = await pool.query(
    `SELECT id FROM orders o
      WHERE status='READY' AND rider_id IS NULL
        AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id=o.id AND f.status='OFFERED')
      ORDER BY updated_at LIMIT 200`,
  );
  for (const x of r.rows) await enqueueDispatch(x.id);
  return r.rowCount ?? 0;
}
