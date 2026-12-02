import { useEffect, useMemo } from 'react'
import { useWorkspaceRoles } from './admin/useIam'
import { useDirectory } from './admin/membersApi'
import type { WorkspaceRole } from './iamApi'
import type { WorkspaceRoleProjection } from './roleProjection'

/** This bridge is loaded only for a live workspace, outside the route's initial chunk. */
export default function LiveWorkspaceRoles({
  organisationId,
  onChange,
}: {
  organisationId: string
  onChange: (value: WorkspaceRoleProjection) => void
}) {
  const roles = useWorkspaceRoles(organisationId, true)
  const directory = useDirectory(organisationId)
  const { hasNextPage, isFetchingNextPage, fetchNextPage, isFetchNextPageError } = directory
  useEffect(() => {
    if (hasNextPage && !isFetchingNextPage && !isFetchNextPageError) void fetchNextPage()
  }, [hasNextPage, isFetchingNextPage, isFetchNextPageError, fetchNextPage])
  const projection = useMemo<WorkspaceRoleProjection>(() => {
    const byName = new Map<string, WorkspaceRole[]>()
    const seen = new Set<string>()
    for (const member of directory.data?.pages.flatMap((page) => page.data) ?? []) {
      const name = member.display_name?.trim()
      if (member.state !== 'active' || !name) continue
      // Display names are presentation hints. Ambiguous names must never borrow another member's badges.
      if (seen.has(name)) {
        byName.delete(name)
        continue
      }
      seen.add(name)
      const ids = new Set(
        roles.data?.assignments.find((row) => row.membership_id === member.id)?.role_ids ?? []
      )
      byName.set(
        name,
        (roles.data?.roles ?? []).filter((role) => ids.has(role.id))
      )
    }
    return { roles: roles.data?.roles ?? [], rolesByDisplayName: byName }
  }, [roles.data, directory.data])
  useEffect(() => onChange(projection), [onChange, projection])
  return null
}
