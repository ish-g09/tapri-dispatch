import "dotenv/config";

export const config = {
  port: Number(process.env.PORT ?? 3000),
  databaseUrl: process.env.DATABASE_URL ?? "postgres://tapri:tapri@localhost:5432/tapri",
  redisUrl: process.env.REDIS_URL ?? "redis://localhost:6379",
  jwtSecret: process.env.JWT_SECRET ?? "dev-secret",
  enableEval: process.env.ENABLE_EVAL === "1",
  webhookSecret: process.env.WEBHOOK_SECRET ?? "whsec_aiopen_r2_test",
  offerTtlSeconds: 30,
};
