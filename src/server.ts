import Fastify from "fastify";
import swagger from "@fastify/swagger";
import swaggerUi from "@fastify/swagger-ui";
import { config } from "./config.js";
import { registerErrorHandler } from "./errors.js";
import { migrate } from "./db/pool.js";
import { orderRoutes } from "./modules/orders/routes.js";
import { evalRoutes } from "./modules/eval/routes.js";

export async function buildApp() {
  const app = Fastify({ logger: { level: process.env.LOG_LEVEL ?? "info" } });

  await app.register(swagger, {
    openapi: {
      info: { title: "Tomato Live API", version: "0.1.0", description: "Order dispatch and live tracking" },
      components: { securitySchemes: { bearer: { type: "http", scheme: "bearer", bearerFormat: "JWT" } } },
      security: [{ bearer: [] }],
    },
  });
  await app.register(swaggerUi, { routePrefix: "/docs" });

  registerErrorHandler(app);
  app.get("/health", { schema: { hide: true } }, async () => ({ ok: true }));
  await app.register(orderRoutes);
  await app.register(evalRoutes);
  return app;
}

async function main() {
  await migrate();
  const app = await buildApp();
  await app.listen({ port: config.port, host: "0.0.0.0" });
}

if (process.argv[1]?.endsWith("server.ts") || process.argv[1]?.endsWith("server.js")) {
  main().catch((e) => {
    console.error(e);
    process.exit(1);
  });
}
