import type { WorkspaceRole } from './iamApi'
import type { MentionCandidate } from '../espace/mentions'

export interface WorkspaceRoleProjection {
  roles: readonly WorkspaceRole[]
  rolesByPersonId?: ReadonlyMap<string, readonly WorkspaceRole[]> | undefined
  rolesByDisplayName?: ReadonlyMap<string, readonly WorkspaceRole[]> | undefined
}
export function roleMentionCandidates(projection?: WorkspaceRoleProjection): MentionCandidate[] {
  return (projection?.roles ?? [])
    .filter((role) => role.is_mentionable)
    .map((role) => ({ userId: `@role:${role.slug}`, label: role.slug }))
}
