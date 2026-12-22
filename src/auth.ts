import jwt from "jsonwebtoken";
import type { FastifyRequest } from "fastify";
import { config } from "./config.js";
import { AppError } from "./errors.js";

export type Role = "customer" | "restaurant" | "rider" | "admin";
export interface AuthUser {
  id: string;
  role: Role;
}

declare module "fastify" {
  interface FastifyRequest {
    user: AuthUser;
  }
}

export function signToken(user: AuthUser): string {
  return jwt.sign({ sub: user.id, role: user.role }, config.jwtSecret, { expiresIn: "7d" });
}

// usage: { preHandler: requireAuth("restaurant", "admin") }  (no args = any logged-in user)
export function requireAuth(...roles: Role[]) {
  return async (req: FastifyRequest) => {
    const header = req.headers.authorization;
    if (!header?.startsWith("Bearer ")) {
      throw new AppError(401, "UNAUTHENTICATED", "Missing bearer token");
    }
    try {
      const p = jwt.verify(header.slice(7), config.jwtSecret) as jwt.JwtPayload;
      req.user = { id: p.sub as string, role: p.role as Role };
    } catch {
      throw new AppError(401, "UNAUTHENTICATED", "Invalid or expired token");
    }
    if (roles.length && !roles.includes(req.user.role)) {
      throw new AppError(403, "FORBIDDEN", `Requires role: ${roles.join(" or ")}`);
    }
  };
}
