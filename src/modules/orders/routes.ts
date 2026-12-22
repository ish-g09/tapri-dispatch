import { createHash } from "node:crypto";
import type { FastifyInstance } from "fastify";
import { requireAuth } from "../../auth.js";
import { AppError } from "../../errors.js";
import { pool, tx } from "../../db/pool.js";
import { checkTransition, type Status } from "./stateMachine.js";
import { enqueueDispatch } from "../dispatch/queue.js";

const STATUSES = ["PLACED", "ACCEPTED", "READY", "PICKED_UP", "DELIVERED", "CANCELLED"];

export function present(o: any) {
  return {
    id: o.id,
    status: o.status,
    total: Number(o.total),
    payment_status: o.payment_status,
    customer_id: o.customer_id,
    restaurant_id: o.restaurant_id,
    rider_id: o.rider_id,
    items: o.items,
    drop: { lat: o.drop_lat, lng: o.drop_lng },
    delay_reason: o.delay_reason,
    created_at: o.created_at,
    updated_at: o.updated_at,
  };
}

export async function orderRoutes(app: FastifyInstance) {
  app.post(
    "/api/orders",
    {
      preHandler: requireAuth("customer"),
      schema: {
        tags: ["orders"],
        summary: "Place an order (Idempotency-Key header required)",
        headers: {
          type: "object",
          required: ["idempotency-key"],
          properties: { "idempotency-key": { type: "string", minLength: 1, maxLength: 128 } },
        },
        body: {
          type: "object",
          required: ["restaurant_id", "items"],
          additionalProperties: false,
          properties: {
            restaurant_id: { type: "string", format: "uuid" },
            items: {
              type: "array",
              minItems: 1,
              maxItems: 50,
              items: {
                type: "object",
                required: ["price"],
                properties: {
                  name: { type: "string" },
                  qty: { type: "integer", minimum: 1, default: 1 },
                  price: { type: "number", minimum: 0 },
                },
              },
            },
            drop: {
              type: "object",
              required: ["lat", "lng"],
              properties: {
                lat: { type: "number", minimum: -90, maximum: 90 },
                lng: { type: "number", minimum: -180, maximum: 180 },
              },
            },
          },
        },
      },
    },
    async (req, reply) => {
      const key = req.headers["idempotency-key"] as string;
      const body = req.body as any;
      const hash = createHash("sha256").update(JSON.stringify(body)).digest("hex");

      const result = await tx(async (c) => {
        // The insert either claims the key or blocks until the transaction that
        // already holds it commits, so concurrent retries can't both create an order.
        const claim = await c.query(
          `INSERT INTO idempotency_keys (user_id, key, request_hash) VALUES ($1,$2,$3)
           ON CONFLICT DO NOTHING RETURNING key`,
          [req.user.id, key, hash],
        );
        if (!claim.rowCount) {
          const prev = (
            await c.query(`SELECT * FROM idempotency_keys WHERE user_id=$1 AND key=$2`, [req.user.id, key])
          ).rows[0];
          if (prev.request_hash !== hash) {
            throw new AppError(422, "IDEMPOTENCY_KEY_REUSED", "This key was used with a different request body");
          }
          return { status: prev.response_status as number, body: prev.response_body };
        }

        const rest = await c.query(`SELECT id FROM users WHERE id=$1 AND role='restaurant'`, [body.restaurant_id]);
        if (!rest.rowCount) throw new AppError(404, "RESTAURANT_NOT_FOUND", "Unknown restaurant");

        const items = body.items.map((i: any) => ({ ...i, qty: i.qty ?? 1 }));
        const total = items.reduce((s: number, i: any) => s + i.qty * i.price, 0);
        const cust = (await c.query(`SELECT lat,lng FROM users WHERE id=$1`, [req.user.id])).rows[0];
        const drop = body.drop ?? (cust?.lat != null ? { lat: cust.lat, lng: cust.lng } : null);
        if (!drop) throw new AppError(400, "VALIDATION_ERROR", "drop location is required");

        const o = (
          await c.query(
            `INSERT INTO orders (customer_id, restaurant_id, items, total, drop_lat, drop_lng)
             VALUES ($1,$2,$3,$4,$5,$6) RETURNING *`,
            [req.user.id, body.restaurant_id, JSON.stringify(items), total, drop.lat, drop.lng],
          )
        ).rows[0];
        await c.query(`INSERT INTO order_events (order_id, type, to_status) VALUES ($1,'created','PLACED')`, [o.id]);

        const out = present(o);
        await c.query(
          `UPDATE idempotency_keys SET response_status=201, response_body=$3 WHERE user_id=$1 AND key=$2`,
          [req.user.id, key, JSON.stringify(out)],
        );
        return { status: 201, body: out };
      });
      return reply.status(result.status).send(result.body);
    },
  );

  app.get(
    "/api/orders/:id",
    {
      preHandler: requireAuth(),
      schema: {
        tags: ["orders"],
        params: { type: "object", properties: { id: { type: "string", format: "uuid" } } },
      },
    },
    async (req) => {
      const { id } = req.params as { id: string };
      const o = (await pool.query(`SELECT * FROM orders WHERE id=$1`, [id])).rows[0];
      if (!o) throw new AppError(404, "ORDER_NOT_FOUND", "No such order");
      const u = req.user;
      const mine = u.id === o.customer_id || u.id === o.restaurant_id || u.id === o.rider_id;
      if (u.role !== "admin" && !mine) throw new AppError(403, "FORBIDDEN", "Not your order");
      return present(o);
    },
  );

  app.post(
    "/api/orders/:id/status",
    {
      preHandler: requireAuth(),
      schema: {
        tags: ["orders"],
        summary: "Move an order along its state machine",
        params: { type: "object", properties: { id: { type: "string", format: "uuid" } } },
        body: {
          type: "object",
          required: ["status"],
          additionalProperties: false,
          properties: { status: { type: "string", enum: STATUSES } },
        },
      },
    },
    async (req) => {
      const { id } = req.params as { id: string };
      const to = (req.body as any).status as Status;
      const u = req.user;

      const updated = await tx(async (c) => {
        const o = (await c.query(`SELECT * FROM orders WHERE id=$1 FOR UPDATE`, [id])).rows[0];
        if (!o) throw new AppError(404, "ORDER_NOT_FOUND", "No such order");

        const verdict = checkTransition(o.status, to, u.role);
        if (verdict === "illegal") {
          throw new AppError(409, "ILLEGAL_TRANSITION", `Cannot go from ${o.status} to ${to}`);
        }
        if (verdict === "forbidden") {
          throw new AppError(403, "FORBIDDEN", `A ${u.role} cannot move an order to ${to}`);
        }
        // role is allowed in general; now check they are party to *this* order
        if (u.role === "customer" && o.customer_id !== u.id) throw new AppError(403, "FORBIDDEN", "Not your order");
        if (u.role === "restaurant" && o.restaurant_id !== u.id) throw new AppError(403, "FORBIDDEN", "Not your order");
        if (u.role === "rider" && o.rider_id !== u.id) throw new AppError(403, "FORBIDDEN", "Not assigned to you");

        if (to === "ACCEPTED" && o.payment_status !== "PAID") {
          throw new AppError(409, "PAYMENT_PENDING", "Order can be accepted only after payment succeeds");
        }

        const n = (
          await c.query(`UPDATE orders SET status=$2, updated_at=now() WHERE id=$1 RETURNING *`, [id, to])
        ).rows[0];
        await c.query(
          `INSERT INTO order_events (order_id, type, from_status, to_status, meta) VALUES ($1,'status',$2,$3,$4)`,
          [id, o.status, to, JSON.stringify({ by: u.id, role: u.role })],
        );

        if (to === "ACCEPTED" || to === "READY") {
          // keep a rolling average of how long this kitchen takes
          if (to === "READY") {
            await c.query(
              `UPDATE restaurants SET avg_prep_seconds = round(0.8*avg_prep_seconds + 0.2*
                 EXTRACT(EPOCH FROM (now() - (SELECT at FROM order_events WHERE order_id=$1 AND to_status='ACCEPTED' ORDER BY at DESC LIMIT 1))))
               WHERE id=$2`,
              [id, o.restaurant_id],
            );
          }
        }
        if (to === "CANCELLED") {
          await c.query(`UPDATE offers SET status='CANCELLED' WHERE order_id=$1 AND status='OFFERED'`, [id]);
        }
        // finished orders give the rider their slot back, in the same transaction
        if ((to === "DELIVERED" || to === "CANCELLED") && o.rider_id) {
          await c.query(`UPDATE riders SET load = load - 1 WHERE id=$1 AND load > 0`, [o.rider_id]);
        }
        return n;
      });

      // dispatch never runs inside the request: we only drop a job on the queue
      if (to === "READY") await enqueueDispatch(id);
      return present(updated);
    },
  );
}
