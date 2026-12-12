import { isDomainName } from '../api/domainName'
import { getDesktopBridge, isDesktopBundledOrigin } from './desktopOidc'

export interface DesktopMatrixExchangeTarget {
  issuer: string
  serverName: string
  matrixSessionExchangeUrl: string
  tenantId?: string | undefined
}

export type DesktopMatrixExchangeProblem =
  | 'matrix_sign_out_pending'
  | 'matrix_realm_sign_in_required'
  | 'matrix_unauthenticated'
  | 'matrix_access_ended'
  | 'matrix_rate_limited'
  | 'matrix_protocol'
  | 'matrix_other_person'
  | 'matrix_cancelled'
  | 'matrix_storage'
  | 'matrix_refused'
  | 'matrix_retry_later'
  | 'matrix_unreachable'

export class DesktopMatrixExchangeRefused extends Error {
  constructor(readonly problem: DesktopMatrixExchangeProblem) {
    super('Messaging could not open.')
  }
}

export function matrixExchangeOrigin(url: string, serverName: string): string | undefined {
  const match = /^https:\/\/([^/]+)\/_kodera\/matrix\/session$/.exec(url)
  const host = match?.[1]
  return host !== undefined &&
    isDomainName(serverName) &&
    isDomainName(host) &&
    (host === serverName || host.endsWith(`.${serverName}`))
    ? `https://${host}`
    : undefined
}

export interface DesktopMatrixBootstrap {
  baseUrl: string
  userId: string
  deviceId: string
  accessToken: string
}

/** No realm credentials or messaging refresh credential cross this boundary. */
export async function desktopMatrixExchangeSession(
  target: DesktopMatrixExchangeTarget,
  subject: string,
  refresh = false
): Promise<DesktopMatrixBootstrap | undefined> {
  if (!isDesktopBundledOrigin()) return undefined
  const origin = matrixExchangeOrigin(target.matrixSessionExchangeUrl, target.serverName)
  if (origin === undefined) return undefined
  const bridge = getDesktopBridge()
  if (bridge === undefined) throw new Error('Desktop bridge unavailable.')
  const raw: unknown = await bridge.invoke('desktop_matrix_exchange_session', {
    issuer: target.issuer,
    server_name: target.serverName,
    subject,
    exchange_url: target.matrixSessionExchangeUrl,
    refresh,
    ...(target.tenantId === undefined ? {} : { tenant_id: target.tenantId }),
  })
  if (typeof raw !== 'object' || raw === null) throw new Error('Invalid messaging response.')
  const value = raw as Record<string, unknown>
  const keys = Object.keys(value).sort().join(',')
  if (keys === 'outcome' && (value['outcome'] === 'disabled' || value['outcome'] === 'unavailable'))
    return undefined
  if (keys === 'outcome,problem' && value['outcome'] === 'refused') {
    const problems: readonly string[] = [
      'matrix_sign_out_pending',
      'matrix_realm_sign_in_required',
      'matrix_unauthenticated',
      'matrix_access_ended',
      'matrix_rate_limited',
      'matrix_protocol',
      'matrix_other_person',
      'matrix_cancelled',
      'matrix_storage',
      'matrix_refused',
      'matrix_retry_later',
      'matrix_unreachable',
    ] satisfies readonly DesktopMatrixExchangeProblem[]
    if (typeof value['problem'] === 'string' && problems.includes(value['problem'])) {
      throw new DesktopMatrixExchangeRefused(value['problem'] as DesktopMatrixExchangeProblem)
    }
  }
  if (
    keys !== 'access_token,base_url,device_id,outcome,user_id' ||
    value['outcome'] !== 'ready' ||
    value['base_url'] !== origin ||
    value['user_id'] !== `@${subject}:${target.serverName}` ||
    typeof value['device_id'] !== 'string' ||
    !/^KDR[A-Z2-7]{26}$/.test(value['device_id']) ||
    typeof value['access_token'] !== 'string' ||
    !/^[\x21-\x7e]{1,8192}$/.test(value['access_token'])
  ) {
    throw new DesktopMatrixExchangeRefused('matrix_protocol')
  }
  return {
    baseUrl: origin,
    userId: value['user_id'],
    deviceId: value['device_id'],
    accessToken: value['access_token'],
  }
}

export async function desktopSignOutPending(issuer?: string, retry = false): Promise<boolean> {
  const raw: unknown = await getDesktopBridge()?.invoke(
    retry ? 'desktop_matrix_sign_out_retry' : 'desktop_matrix_sign_out_status',
    issuer === undefined ? {} : { issuer }
  )
  return typeof raw === 'object' && raw !== null && 'pending' in raw && raw.pending === true
}

export async function desktopFallbackSession(
  issuer: string,
  subject: string,
  session: DesktopMatrixBootstrap & { refreshToken: string },
  remember: boolean
): Promise<unknown> {
  const bridge = getDesktopBridge()
  if (bridge === undefined) throw new Error('Desktop bridge unavailable.')
  return bridge.invoke(
    remember ? 'desktop_matrix_remember_fallback' : 'desktop_matrix_refresh_fallback',
    {
      issuer,
      subject,
      server_name: session.userId.slice(subject.length + 2),
      origin: session.baseUrl,
      device_id: session.deviceId,
      ...(remember
        ? { access_token: session.accessToken, refresh_token: session.refreshToken }
        : {}),
    }
  )
}
