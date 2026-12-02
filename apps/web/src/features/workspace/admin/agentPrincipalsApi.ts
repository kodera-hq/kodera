import { coreApi } from '@/api/client'
import type { components } from '@/api/schema'

export type AgentPrincipal = components['schemas']['AgentPrincipal']
export type AgentSecret = components['schemas']['AgentPrincipalSecret']
export type AgentInput = components['schemas']['AgentPrincipalCreateRequest']
export type AgentScope = AgentInput['allowedScopes'][number]
export const AGENT_SCOPES: readonly AgentScope[] = [
  'messages:read',
  'messages:write',
  'threads:write',
  'channels:read',
  'docs:read',
  'docs:write',
  'ephemeral:write',
  'commands:register',
]
export interface AutomationChannel {
  readonly id: string
  readonly label: string
  readonly isConfidential?: boolean | undefined
}
export interface AgentPrincipalsTransport {
  readonly demo?: boolean
  list(): Promise<AgentPrincipal[]>
  create(input: AgentInput): Promise<AgentSecret>
  rotate(id: string): Promise<AgentSecret>
  revoke(id: string): Promise<void>
}
export function agentPrincipalsTransport(organisationId: string): AgentPrincipalsTransport {
  const params = { path: { organisation_id: organisationId } }
  return {
    async list() {
      const { data } = await coreApi().GET(
        '/organisations/{organisation_id}/workspace/agent-principals',
        { params }
      )
      if (!data) throw new Error('Empty response')
      return data.principals
    },
    async create(body) {
      const { data } = await coreApi().POST(
        '/organisations/{organisation_id}/workspace/agent-principals',
        { params, body }
      )
      if (!data) throw new Error('Empty response')
      return data
    },
    async rotate(principal_id) {
      const { data } = await coreApi().POST(
        '/organisations/{organisation_id}/workspace/agent-principals/{principal_id}/rotate',
        {
          params: { path: { organisation_id: organisationId, principal_id } },
        }
      )
      if (!data) throw new Error('Empty response')
      return data
    },
    async revoke(principal_id) {
      await coreApi().DELETE(
        '/organisations/{organisation_id}/workspace/agent-principals/{principal_id}',
        {
          params: { path: { organisation_id: organisationId, principal_id } },
        }
      )
    },
  }
}

/** Isolated preview state; never persisted and never used after an uncertain live mutation. */
export function demoAgentPrincipalsTransport(): AgentPrincipalsTransport {
  const rows: AgentPrincipal[] = []
  let counter = 0
  const date = '2026-12-01T10:00:00Z'
  function secret(row: AgentPrincipal): AgentSecret {
    counter += 1
    const accessToken = `kda_${counter.toString(16).padStart(48, '0')}`
    row.tokenPrefix = accessToken.slice(0, 16)
    return { ...structuredClone(row), accessToken }
  }
  return {
    demo: true,
    async list() {
      return structuredClone(rows)
    },
    async create(input) {
      if (rows.some((row) => row.slug === input.slug && !row.revokedAt))
        throw new Error('Duplicate slug')
      const row: AgentPrincipal = {
        ...input,
        description: input.description ?? '',
        rateLimitPerMinute: input.rateLimitPerMinute ?? 60,
        id: `01910000-0000-7000-8000-${(rows.length + 1).toString().padStart(12, '0')}`,
        workspaceId: '01910000-0000-7000-8000-000000000001',
        sponsorMembershipId: '01910000-0000-7000-8000-000000000002',
        tokenPrefix: '',
        lastUsedAt: null,
        revokedAt: null,
        createdAt: date,
      }
      rows.push(row)
      return secret(row)
    },
    async rotate(id) {
      const row = rows.find((row) => row.id === id && !row.revokedAt)
      if (!row) throw new Error('Absent agent')
      return secret(row)
    },
    async revoke(id) {
      const row = rows.find((row) => row.id === id)
      if (row) row.revokedAt = date
    },
  }
}
