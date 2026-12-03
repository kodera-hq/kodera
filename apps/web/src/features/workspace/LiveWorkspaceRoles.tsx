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
    const byPersonId = new Map<string, WorkspaceRole[]>()
    const byName = new Map<string, WorkspaceRole[]>()
    const seen = new Set<string>()
    for (const member of directory.data?.pages.flatMap((page) => page.data) ?? []) {
      if (member.state !== 'active') continue
      const ids = new Set(
        roles.data?.assignments.find((row) => row.membership_id === member.id)?.role_ids ?? []
      )
      const assigned = (roles.data?.roles ?? []).filter((role) => ids.has(role.id))
      const personId = member.person_id?.trim().toLowerCase()
      if (personId) {
        byPersonId.set(personId, assigned)
        continue
      }
      const name = member.display_name?.trim()
      if (!name) continue
      // Display names are presentation hints used only when person_id is absent in fixtures.
      // Ambiguous names must never borrow another member's badges.
      if (seen.has(name)) {
        byName.delete(name)
        continue
      }
      seen.add(name)
      byName.set(name, assigned)
    }
    return {
      roles: roles.data?.roles ?? [],
      rolesByPersonId: byPersonId,
      rolesByDisplayName: byName,
    }
  }, [roles.data, directory.data])
  useEffect(() => onChange(projection), [onChange, projection])
  return null
}
