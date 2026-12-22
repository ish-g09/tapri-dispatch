// Placeholder. The real thing will be a BullMQ queue + worker (see PLAN.md, M4).
// Order routes only ever call enqueueDispatch(), so the HTTP path stays fast.
export async function enqueueDispatch(orderId: string): Promise<void> {
  console.log(`[dispatch] TODO enqueue order ${orderId}`);
}
