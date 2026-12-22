import type { FastifyInstance } from "fastify";
import { signToken, type Role } from "../../auth.js";
import { config } from "../../config.js";
import { tx } from "../../db/pool.js";
import { recordPing } from "../riders/locationStore.js";

// ~1km scatter so everyone is inside the dispatch radius of `near`
function around(near: { lat: number; lng: number }, km = 1) {
  const d = km / 111;
  return {
    lat: near.lat + (Math.random() * 2 - 1) * d,
    lng: near.lng + ((Math.random() * 2 - 1) * d) / Math.cos((near.lat * Math.PI) / 180),
  };
}

export async function evalRoutes(app: FastifyInstance) {
  if (!config.enableEval) return;

  app.post(
    "/api/eval/actors",
    {
      schema: {
        tags: ["eval"],
        summary: "Test hook: create riders, restaurants and customers near a point",
        body: {
          type: "object",
          required: ["near"],
          properties: {
            riders: { type: "integer", minimum: 0, maximum: 1000, default: 0 },
            restaurants: { type: "integer", minimum: 0, maximum: 1000, default: 0 },
            customers: { type: "integer", minimum: 0, maximum: 1000, default: 0 },
            rider_capacity: { type: "integer", minimum: 1, maximum: 10, default: 2 },
            near: {
              type: "object",
              required: ["lat", "lng"],
              properties: { lat: { type: "number" }, lng: { type: "number" } },
            },
          },
        },
      },
    },
    async (req) => {
      const b = req.body as any;
      const capacity = b.rider_capacity ?? 2;

      const spots = new Map<string, { lat: number; lng: number }>();
      const out = await tx(async (c) => {
        const make = async (role: Role, i: number, withLoc: boolean) => {
          const p = around(b.near);
          const id = (
            await c.query(
              `INSERT INTO users (role, name, lat, lng) VALUES ($1,$2,$3,$4) RETURNING id`,
              [role, `${role}-${i + 1}`, withLoc ? p.lat : null, withLoc ? p.lng : null],
            )
          ).rows[0].id as string;
          return { id, token: signToken({ id, role }), loc: p };
        };

        const riders: { id: string; token: string; capacity: number }[] = [];
        for (let i = 0; i < (b.riders ?? 0); i++) {
          const r = await make("rider", i, true);
          await c.query(`INSERT INTO riders (id, capacity) VALUES ($1,$2)`, [r.id, capacity]);
          riders.push({ id: r.id, token: r.token, capacity });
          spots.set(r.id, r.loc);
        }
        const restaurants = [];
        for (let i = 0; i < (b.restaurants ?? 0); i++) {
          const r = await make("restaurant", i, true);
          await c.query(`INSERT INTO restaurants (id) VALUES ($1)`, [r.id]);
          restaurants.push({ id: r.id, token: r.token });
        }
        const customers = [];
        for (let i = 0; i < (b.customers ?? 0); i++) {
          const r = await make("customer", i, true);
          customers.push({ id: r.id, token: r.token });
        }
        return { riders, restaurants, customers };
      });
      // riders start out online at their seeded spot; real pings take over from here
      await Promise.all(out.riders.map((r) => recordPing(r.id, spots.get(r.id)!)));
      return out;
    },
  );

  app.post(
    "/api/eval/admin",
    { schema: { tags: ["eval"], summary: "Test hook: mint an admin token" } },
    async () => {
      const id = await tx(async (c) =>
        (await c.query(`INSERT INTO users (role, name) VALUES ('admin','admin') RETURNING id`)).rows[0].id,
      );
      return { id, token: signToken({ id, role: "admin" }) };
    },
  );
}
