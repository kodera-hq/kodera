export type CollabFrameDropCode = 'epoch-changed' | 'epoch-unavailable'
export class CollabFrameDroppedError extends Error {
  constructor(readonly code: CollabFrameDropCode) {
    super('Confidential collaboration frame dropped.')
    this.name = 'CollabFrameDroppedError'
  }
}
