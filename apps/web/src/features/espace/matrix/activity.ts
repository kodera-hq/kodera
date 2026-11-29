import { coreApi } from '../../../api/client'

// Live Matrix sync also counts when the homeserver uses internal-room enforcement
// without an optional Core authority callback. The authenticated workspace read
// rechecks membership and coalesces the database clock on the server.
const nextTouch = new Map<string, number>()
export async function reportWorkspaceMatrixActivity(organisationId: string): Promise<void> {
  const now = Date.now()
  if ((nextTouch.get(organisationId) ?? 0) > now) return
  nextTouch.set(organisationId, now + 60_000)
  try {
    await coreApi().GET('/organisations/{organisation_id}/workspace', {
      params: { path: { organisation_id: organisationId } },
    })
    nextTouch.set(organisationId, now + 3_600_000)
  } catch {
    // Retry after a minute; a Core outage must not interrupt Matrix sync.
  }
}
