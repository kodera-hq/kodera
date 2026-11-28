import { useEffect, useState } from 'react'
import type { components } from '../api/schema'
import type { AuthSessionSnapshot } from '../auth/AuthAdapter'
import { authAdapter } from '../auth/oidc'
import { listPassportWorkspaces } from '../features/passport/passportClient'
import { mergeWorkspaceDestinations } from './workspaceDestinations'

type Me = components['schemas']['Me']
type PassportEntry = components['schemas']['PassportWorkspaceEntry']

/** Discovery never blocks the route, and a retired session cannot repopulate its menu. */
export function useWorkspaceDestinations(
  me: Me,
  auth: Pick<AuthSessionSnapshot, 'generation' | 'credentialGeneration' | 'status'>,
  enabled: boolean
) {
  const [directory, setDirectory] = useState<{
    personId: string
    generation: number
    credentialGeneration: number
    entries: readonly PassportEntry[]
  }>()
  useEffect(() => {
    if (!enabled || me.staff || auth.status !== 'ready') return
    const sessionToken = authAdapter.getAccessToken()
    if (!sessionToken) return
    let retired = false
    void listPassportWorkspaces({ sessionToken })
      .then((result) => {
        const current = authAdapter.getSnapshot()
        if (
          !retired &&
          result.user.id === me.id &&
          current.generation === auth.generation &&
          current.credentialGeneration === auth.credentialGeneration
        ) {
          setDirectory({
            personId: me.id,
            generation: auth.generation,
            credentialGeneration: auth.credentialGeneration,
            entries: result.workspaces,
          })
        }
      })
      .catch(() => {
        if (!retired) setDirectory(undefined)
      })
    return () => {
      retired = true
    }
  }, [enabled, me.id, me.staff, auth.status, auth.generation, auth.credentialGeneration])
  return mergeWorkspaceDestinations(
    me.organisations,
    enabled &&
      !me.staff &&
      auth.status === 'ready' &&
      directory?.personId === me.id &&
      directory.generation === auth.generation &&
      directory.credentialGeneration === auth.credentialGeneration
      ? directory.entries
      : []
  )
}
