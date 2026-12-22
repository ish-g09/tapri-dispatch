import { Redis } from "ioredis";
import { config } from "./config.js";

// shared connection for normal commands
export const redis = new Redis(config.redisUrl);

// bullmq workers / blocking clients need their own connection
export const newConn = () => new Redis(config.redisUrl, { maxRetriesPerRequest: null });
