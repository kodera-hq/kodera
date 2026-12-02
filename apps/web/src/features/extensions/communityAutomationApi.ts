import { coreApi } from '@/api/client'
import type { components } from '@/api/schema'

export type AutomationRule = components['schemas']['CommunityAutomationRule']
export type AutomationInput = components['schemas']['CommunityAutomationCreateRequest']
export type AutomationKind = components['schemas']['CommunityAutomationKind']
export type AutomationUpdate = components['schemas']['CommunityAutomationUpdateRequest']
export type AutomationEvaluation = components['schemas']['CommunityAutomationEvaluation']
export type EvaluationInput = components['schemas']['CommunityAutomationEvaluateRequest']
export type AutomationList = components['schemas']['CommunityAutomationListResponse']
export interface CommunityAutomationTransport {
  readonly demo?: boolean
  list(): Promise<AutomationList>
  create(input: AutomationInput): Promise<AutomationRule>
  update(id: string, input: AutomationUpdate): Promise<AutomationRule>
  revoke(id: string): Promise<void>
  evaluate(input: EvaluationInput): Promise<AutomationEvaluation>
}
export function communityAutomationTransport(organisationId: string): CommunityAutomationTransport {
  const params = { path: { organisation_id: organisationId } }
  const etags = new Map<string, string>()
  const remember = (row: AutomationRule): AutomationRule => {
    if (row.etag) etags.set(row.id, row.etag)
    return row
  }
  return {
    async list() {
      const { data } = await coreApi().GET(
        '/organisations/{organisation_id}/workspace/automation/rules',
        { params }
      )
      if (!data) throw new Error('Empty response')
      for (const row of data.rules) remember(row)
      return data
    },
    async create(body) {
      const { data, response } = await coreApi().POST(
        '/organisations/{organisation_id}/workspace/automation/rules',
        {
          params: { ...params, header: { 'Idempotency-Key': crypto.randomUUID() } },
          body,
        }
      )
      if (!data) throw new Error('Empty response')
      const headerTag = response.headers.get('ETag')
      if (headerTag) etags.set(data.id, headerTag)
      return remember(data)
    },
    async update(rule_id, body) {
      const { data, response } = await coreApi().PATCH(
        '/organisations/{organisation_id}/workspace/automation/rules/{rule_id}',
        {
          params: {
            path: { organisation_id: organisationId, rule_id },
            header: { 'If-Match': etags.get(rule_id) ?? '*' },
          },
          body,
        }
      )
      if (!data) throw new Error('Empty response')
      const headerTag = response.headers.get('ETag')
      if (headerTag) etags.set(data.id, headerTag)
      return remember(data)
    },
    async revoke(rule_id) {
      await coreApi().DELETE(
        '/organisations/{organisation_id}/workspace/automation/rules/{rule_id}',
        {
          params: { path: { organisation_id: organisationId, rule_id } },
        }
      )
      etags.delete(rule_id)
    },
    async evaluate(body) {
      const { data } = await coreApi().POST(
        '/organisations/{organisation_id}/workspace/automation/evaluate',
        { params, body }
      )
      if (!data) throw new Error('Empty response')
      return data
    },
  }
}
export function demoCommunityAutomationTransport(): CommunityAutomationTransport {
  const rows: AutomationRule[] = []
  const date = '2026-12-01T10:00:00Z'
  return {
    demo: true,
    async list() {
      return {
        rules: structuredClone(rows),
        entitlement: {
          hostedBillingEnabled: false,
          starterLimit: 3,
          maxRules: 25,
          activeCount: rows.filter((row) => !row.revokedAt).length,
          unlimitedUnlocked: true,
        },
      }
    },
    async create(input) {
      if (rows.filter((row) => !row.revokedAt).length >= 25) throw new Error('Rule limit')
      const command = 'command' in input.config ? input.config.command : null
      if (
        command &&
        rows.some(
          (row) => !row.revokedAt && 'command' in row.config && row.config.command === command
        )
      )
        throw new Error('Duplicate command')
      const row: AutomationRule = {
        ...structuredClone(input),
        id: `01910000-0000-7000-8000-${(rows.length + 1).toString().padStart(12, '0')}`,
        workspaceId: '01910000-0000-7000-8000-000000000001',
        creatorMembershipId: '01910000-0000-7000-8000-000000000002',
        channelId: input.channelId ?? null,
        enabled: input.enabled ?? true,
        revokedAt: null,
        createdAt: date,
      }
      rows.push(row)
      return structuredClone(row)
    },
    async update(id, input) {
      const row = rows.find((row) => row.id === id && !row.revokedAt)
      if (!row) throw new Error('Absent rule')
      Object.assign(row, structuredClone(input))
      return structuredClone(row)
    },
    async revoke(id) {
      const row = rows.find((row) => row.id === id)
      if (row) row.revokedAt = date
    },
    async evaluate(input) {
      const result: AutomationEvaluation = {
        decision: 'allow',
        matchedRules: [],
        onboardingPreview: [],
        commandResponse: null,
      }
      const priority = { allow: 0, flag: 1, quarantine: 2, reject: 3 }
      const body = (input.messageBody ?? '').toLowerCase()
      const links = Array.from(body.matchAll(/https?:\/\/[^\s<>]+/g))
      for (const row of rows.filter(
        (row) =>
          row.enabled && !row.revokedAt && (!row.channelId || row.channelId === input.channelId)
      )) {
        const config = row.config
        let action: AutomationEvaluation['matchedRules'][number]['action'] | null = null
        if (
          row.kind === 'onboarding' &&
          input.eventType === 'member_joined' &&
          'welcomeTemplate' in config
        ) {
          result.onboardingPreview.push({ ruleId: row.id, ...config })
          action = 'preview'
        }
        if (
          row.kind === 'slash_command' &&
          input.eventType === 'slash_command' &&
          'command' in config &&
          config.command === input.slashCommand
        ) {
          result.commandResponse = {
            ruleId: row.id,
            body: config.responseTemplate,
            ephemeral: config.ephemeral,
          }
          action = 'respond'
        }
        if (
          row.kind === 'moderation' &&
          input.eventType === 'message_posted' &&
          'blockedTerms' in config &&
          (config.blockedTerms.some((term) => body.includes(term.toLowerCase())) ||
            links.length > config.maxLinksPerMessage ||
            (body.match(/@/g)?.length ?? 0) > config.maxMentionsPerMessage ||
            links.some((link) => {
              try {
                const host = new URL(link[0]).hostname
                return config.blockedDomains.some(
                  (domain) => host === domain || host.endsWith(`.${domain}`)
                )
              } catch {
                return false
              }
            }))
        ) {
          action = config.action
          if (priority[config.action] > priority[result.decision]) result.decision = config.action
        }
        if (action) result.matchedRules.push({ id: row.id, name: row.name, kind: row.kind, action })
      }
      return result
    },
  }
}
