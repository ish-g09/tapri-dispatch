import { expireOffers, reconcileReadyOrders } from "./modules/dispatch/service.js";
import { startDispatchWorker, closeQueue } from "./modules/dispatch/queue.js";
import { sweepOffline } from "./modules/riders/locationStore.js";

// loops never overlap with themselves, and one failing tick doesn't kill the loop
function every(ms: number, name: string, fn: () => Promise<unknown>) {
  let busy = false;
  const t = setInterval(async () => {
    if (busy) return;
    busy = true;
    try {
      await fn();
    } catch (e: any) {
      console.error(`[${name}]`, e.message);
    } finally {
      busy = false;
    }
  }, ms);
  return () => clearInterval(t);
}

export function startBackground() {
  const worker = startDispatchWorker();
  const stops = [
    every(1000, "offer-expiry", expireOffers),
    every(5000, "reconcile", reconcileReadyOrders),
    every(5000, "offline-sweep", async () => {
      const gone = await sweepOffline();
      if (gone.length) console.log(`[riders] ${gone.length} went offline`);
    }),
  ];
  return async () => {
    stops.forEach((s) => s());
    await worker.close();
    await closeQueue();
  };
}
