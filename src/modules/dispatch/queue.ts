import { Queue, Worker } from "bullmq";
import { newConn } from "../../redis.js";
import { dispatchOrder } from "./service.js";

const queue = new Queue("dispatch", {
  connection: newConn(),
  defaultJobOptions: { removeOnComplete: true, removeOnFail: 100, attempts: 3, backoff: { type: "fixed", delay: 1000 } },
});

// Order routes call this and return. Nothing about picking a rider happens in the HTTP request.
// The job id is bucketed to 2s so a burst of triggers for one order collapses into one job;
// dispatchOrder is idempotent anyway (see the lock + unique index there).
export async function enqueueDispatch(orderId: string): Promise<void> {
  await queue.add("dispatch", { orderId }, { jobId: `d-${orderId}-${Math.floor(Date.now() / 2000)}` });
}

export function startDispatchWorker() {
  const worker = new Worker("dispatch", async (job) => dispatchOrder(job.data.orderId), {
    connection: newConn(),
    concurrency: 10,
  });
  worker.on("failed", (job, err) => console.error(`[dispatch] job ${job?.id} failed:`, err.message));
  return worker;
}

export async function closeQueue() {
  await queue.close();
}
