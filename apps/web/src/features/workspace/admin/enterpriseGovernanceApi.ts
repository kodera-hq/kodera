import { ApiProblem, enterpriseCoreApi } from '../../../api/client'
import { coreApiUrl } from '../../../config'

export interface SamlProvider {
  idp_id: string
  idp_entity_id: string
  idp_sso_url: string
  verified_domains: string[]
}
export interface SamlRegistration extends SamlProvider {
  public_key_pem: string
}
export interface DomainChallenge {
  domain: string
  dns_record_name: string
  txt_value: string
}
export interface ScimToken {
  token_id: string
  description: string
  scopes: string[]
  revoked_at: string | null
  expires_at: string | null
}
export interface AuditBundle {
  bundle_id: string
  payload: string
  manifest: Record<string, unknown>
}
export const SCIM_SCOPES = [
  'scim:read',
  'scim:write',
  'scim:users:read',
  'scim:users:write',
  'scim:groups:read',
  'scim:groups:write',
] as const
const tenant = (org: string) => encodeURIComponent(org)
export const samlPath = (org: string) => `/ee/sso/saml/${tenant(org)}` as const
export const scimPath = (org: string) => `/ee/scim/v2/tenants/${tenant(org)}` as const
export const enterpriseUrl = (path: `/ee/${string}`) => coreApiUrl().replace(/\/$/, '') + path

function object(value: unknown): Record<string, unknown> {
  if (!value || typeof value !== 'object' || Array.isArray(value))
    throw new Error('Invalid enterprise response')
  return value as Record<string, unknown>
}
function string(value: unknown): string {
  if (typeof value !== 'string') throw new Error('Invalid enterprise response')
  return value
}
function strings(value: unknown): string[] {
  if (!Array.isArray(value)) throw new Error('Invalid enterprise response')
  return value.map(string)
}
function provider(value: unknown): SamlProvider {
  const v = object(value)
  return {
    idp_id: string(v['idp_id']),
    idp_entity_id: string(v['idp_entity_id']),
    idp_sso_url: string(v['idp_sso_url']),
    verified_domains: strings(v['verified_domains']),
  }
}
function token(value: unknown): ScimToken {
  const v = object(value)
  return {
    token_id: string(v['token_id']),
    description: string(v['description']),
    scopes: strings(v['scopes']),
    revoked_at: v['revoked_at'] == null ? null : string(v['revoked_at']),
    expires_at: v['expires_at'] == null ? null : string(v['expires_at']),
  }
}
async function get(path: `/ee/${string}`, signal?: AbortSignal) {
  const result = await enterpriseCoreApi().GET(path, { ...(signal ? { signal } : {}) })
  return object(result.data)
}
async function post(path: `/ee/${string}`, body: unknown) {
  const result = await enterpriseCoreApi().POST(path, { body })
  return object(result.data)
}
export async function enterpriseStatus(signal?: AbortSignal): Promise<boolean> {
  try {
    const data = await get('/ee/status', signal)
    if (typeof data['enterprise_enabled'] !== 'boolean')
      throw new Error('Invalid enterprise response')
    return data['enterprise_enabled']
  } catch (error) {
    if (
      error instanceof ApiProblem &&
      error.status === 403 &&
      error.code === 'enterprise_edition_required'
    )
      return false
    throw error
  }
}
export async function listProviders(org: string, signal?: AbortSignal) {
  const data = await get(`${samlPath(org)}/providers`, signal)
  if (!Array.isArray(data['providers'])) throw new Error('Invalid enterprise response')
  return data['providers'].map(provider)
}
export async function registerProvider(org: string, input: SamlRegistration) {
  return provider(await post(`${samlPath(org)}/providers`, input))
}
export async function issueDomainChallenge(org: string, domain: string): Promise<DomainChallenge> {
  const data = await get(`${samlPath(org)}/domain-challenges?domain=${encodeURIComponent(domain)}`)
  return {
    domain: string(data['domain']),
    dns_record_name: string(data['dns_record_name']),
    txt_value: string(data['txt_value']),
  }
}
export async function verifyDomain(org: string, domain: string) {
  const result = await post(`${samlPath(org)}/domain-challenges`, { domain })
  if (result['verified'] !== true) throw new Error('Domain verification failed')
}
export async function listScimTokens(org: string, signal?: AbortSignal) {
  const data = await get(`${scimPath(org)}/Tokens`, signal)
  if (!Array.isArray(data['tokens'])) throw new Error('Invalid enterprise response')
  return data['tokens'].map(token)
}
export async function issueScimToken(
  org: string,
  input: { description: string; scopes: string[]; expires_in_days: number }
) {
  const data = await post(`${scimPath(org)}/Tokens`, input)
  return { ...token(data), token: string(data['token']) }
}
export async function revokeScimToken(org: string, id: string) {
  await enterpriseCoreApi().DELETE(`${scimPath(org)}/Tokens/${encodeURIComponent(id)}`)
}
export interface ExportOptions {
  framework: 'SOC2' | 'ISO27001' | 'GDPR' | 'HIPAA'
  format: 'ndjson' | 'csv'
  signing_algorithm: 'ed25519' | 'hmac-sha256'
  redact_pii: boolean
}
export async function exportAudit(org: string, options: ExportOptions): Promise<AuditBundle> {
  const data = await post('/ee/compliance/audit-exports', { ...options, tenant_slug: org })
  return {
    bundle_id: string(data['bundle_id']),
    payload: string(data['payload']),
    manifest: object(data['manifest']),
  }
}
export async function verifyAudit(org: string, input: string): Promise<boolean> {
  const data = object(JSON.parse(input))
  const body = {
    tenant_slug: org,
    payload: string(data['payload']),
    manifest: object(data['manifest']),
  }
  try {
    const result = await post('/ee/compliance/audit-exports/verify', body)
    return result['verified'] === true
  } catch (error) {
    if (error instanceof ApiProblem && error.status === 422) return false
    throw error
  }
}
