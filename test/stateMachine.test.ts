import { describe, it, expect } from "vitest";
import { checkTransition } from "../src/modules/orders/stateMachine.js";

describe("order state machine", () => {
  it("allows the happy path with the right roles", () => {
    expect(checkTransition("PLACED", "ACCEPTED", "restaurant")).toBe("ok");
    expect(checkTransition("ACCEPTED", "READY", "restaurant")).toBe("ok");
    expect(checkTransition("READY", "PICKED_UP", "rider")).toBe("ok");
    expect(checkTransition("PICKED_UP", "DELIVERED", "rider")).toBe("ok");
  });

  it("rejects skipping and going backwards", () => {
    expect(checkTransition("PLACED", "READY", "admin")).toBe("illegal");
    expect(checkTransition("READY", "ACCEPTED", "admin")).toBe("illegal");
    expect(checkTransition("DELIVERED", "PICKED_UP", "admin")).toBe("illegal");
  });

  it("applies cancellation rules", () => {
    expect(checkTransition("PLACED", "CANCELLED", "customer")).toBe("ok");
    expect(checkTransition("ACCEPTED", "CANCELLED", "restaurant")).toBe("ok");
    expect(checkTransition("READY", "CANCELLED", "customer")).toBe("forbidden");
    expect(checkTransition("READY", "CANCELLED", "admin")).toBe("ok");
    expect(checkTransition("PICKED_UP", "CANCELLED", "admin")).toBe("illegal");
    expect(checkTransition("DELIVERED", "CANCELLED", "admin")).toBe("illegal");
  });

  it("stops the wrong role", () => {
    expect(checkTransition("PLACED", "ACCEPTED", "customer")).toBe("forbidden");
    expect(checkTransition("READY", "PICKED_UP", "restaurant")).toBe("forbidden");
  });
});
