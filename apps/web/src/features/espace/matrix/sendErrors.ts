// Lightweight zero-dependency failure-ownership registries shared between `matrix/store.ts`
// and composers so UI components never take a runtime import on `matrix/store.ts` (or
// transitively on `matrix-js-sdk`).

const outboxQueuedErrors = new WeakSet<object>()
const timelineFailedErrors = new WeakSet<object>()
const sendErrorClientTxnIds = new WeakMap<object, string>()

/** Returns true when `store.send()` already durably queued the message in its offline outbox before rejecting. */
export function isOutboxQueuedError(error: unknown): boolean {
  return typeof error === 'object' && error !== null && outboxQueuedErrors.has(error)
}

/** Returns true when `store.send()` left a `NOT_SENT` local echo in the room timeline (owned by timeline Retry/Cancel). */
export function isTimelineFailedError(error: unknown): boolean {
  return typeof error === 'object' && error !== null && timelineFailedErrors.has(error)
}

/** Returns the `clientTxnId` used by `store.send()` when a failed send attempt can be retried idempotently. */
export function getSendErrorClientTxnId(error: unknown): string | undefined {
  return typeof error === 'object' && error !== null ? sendErrorClientTxnIds.get(error) : undefined
}

export function markOutboxQueuedError(error: object): void {
  outboxQueuedErrors.add(error)
}

export function markTimelineFailedError(error: object): void {
  timelineFailedErrors.add(error)
}

export function setSendErrorClientTxnId(error: object, clientTxnId: string): void {
  sendErrorClientTxnIds.set(error, clientTxnId)
}
