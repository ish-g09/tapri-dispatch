import type { FastifyInstance } from "fastify";
import { requireAuth } from "../../auth.js";
import { AppError } from "../../errors.js";
import { recordPing } from "./locationStore.js";
import { acceptOffer, liveOffers } from "../dispatch/service.js";
import { present } from "../orders/routes.js";

const idParam = { type: "object", properties: { id: { type: "string", format: "uuid" } } };

function onlySelf(req: any, id: string) {
  if (req.user.role !== "admin" && req.user.id !== id) {
    throw new AppError(403, "FORBIDDEN", "You can only act for your own rider id");
  }
}

export async function riderRoutes(app: FastifyInstance) {
  app.post(
    "/api/riders/:id/location",
    {
      preHandler: requireAuth("rider"),
      schema: {
        tags: ["riders"],
        summary: "Location ping (every ~5s). Silent for 60s = offline.",
        params: idParam,
        body: {
          type: "object",
          required: ["lat", "lng"],
          additionalProperties: false,
          properties: {
            lat: { type: "number", minimum: -90, maximum: 90 },
            lng: { type: "number", minimum: -180, maximum: 180 },
            speed: { type: "number", minimum: 0, maximum: 150 },
            heading: { type: "number", minimum: 0, maximum: 360 },
          },
        },
      },
    },
    async (req) => {
      const { id } = req.params as { id: string };
      onlySelf(req, id);
      const ts = await recordPing(id, req.body as any);
      return { ok: true, ts };
    },
  );

  app.get(
    "/api/riders/:id/offers",
    { preHandler: requireAuth("rider", "admin"), schema: { tags: ["riders"], params: idParam } },
    async (req) => {
      const { id } = req.params as { id: string };
      onlySelf(req, id);
      return { offers: await liveOffers(id) };
    },
  );

  app.post(
    "/api/riders/:id/offers/:offerId/accept",
    {
      preHandler: requireAuth("rider"),
      schema: {
        tags: ["riders"],
        summary: "Accept an offer. 409 OFFER_EXPIRED if the 30s window has passed.",
        params: {
          type: "object",
          properties: { id: { type: "string", format: "uuid" }, offerId: { type: "string", format: "uuid" } },
        },
      },
    },
    async (req) => {
      const { id, offerId } = req.params as { id: string; offerId: string };
      onlySelf(req, id);
      return present(await acceptOffer(id, offerId));
    },
  );
}
