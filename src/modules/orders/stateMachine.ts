import type { Role } from "../../auth.js";

export type Status = "PLACED" | "ACCEPTED" | "READY" | "PICKED_UP" | "DELIVERED" | "CANCELLED";

// who may push an order along each edge. Anything not listed is an illegal transition.
const edges: Record<string, Role[]> = {
  "PLACED>ACCEPTED": ["restaurant", "admin"],
  "ACCEPTED>READY": ["restaurant", "admin"],
  "READY>PICKED_UP": ["rider", "admin"],
  "PICKED_UP>DELIVERED": ["rider", "admin"],
  // cancellation: free before the kitchen is done, admin-only once food is ready,
  // impossible once a rider has the food.
  "PLACED>CANCELLED": ["customer", "restaurant", "admin"],
  "ACCEPTED>CANCELLED": ["customer", "restaurant", "admin"],
  "READY>CANCELLED": ["admin"],
};

export type Check = "ok" | "illegal" | "forbidden";

export function checkTransition(from: Status, to: Status, role: Role): Check {
  const allowed = edges[`${from}>${to}`];
  if (!allowed) return "illegal";
  return allowed.includes(role) ? "ok" : "forbidden";
}
