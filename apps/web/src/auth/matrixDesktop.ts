import {
  DesktopMatrixExchangeRefused,
  desktopMatrixExchangeSession,
  matrixExchangeOrigin,
  desktopSignOutPending,
  desktopFallbackSession,
} from './desktopMatrixExchange'
import type { DesktopMatrixExchangeTarget } from './desktopMatrixExchange'
import { desktopMatrixSsoLoopback, isDesktopBundledOrigin } from './desktopOidc'
import {
  clearMatrixSession,
  completeMatrixSignIn,
  getMatrixRegistrationStamp,
  getMatrixSession,
  getMatrixSessionGeneration,
  homeserverOrigin,
  installMatrixSession,
  MATRIX_PENDING_KEY,
  MatrixSignInFailed,
  randomMatrixState,
  RefreshRefused,
} from './matrix'
import type { MatrixSession } from './matrix'

export type { DesktopMatrixExchangeTarget } from './desktopMatrixExchange'

const exchangeTargets = new Map<string, DesktopMatrixExchangeTarget | undefined>()
const exchangeTargetVersions = new Map<string, number>()

/** Updated from the latest Core tenant record, including withdrawal. */
export function updateDesktopMatrixExchangeTarget(
  serverName: string,
  target: DesktopMatrixExchangeTarget | undefined
): void {
  exchangeTargetVersions.set(serverName, (exchangeTargetVersions.get(serverName) ?? 0) + 1)
  exchangeTargets.set(
    serverName,
    target !== undefined &&
      target.serverName === serverName &&
      matrixExchangeOrigin(target.matrixSessionExchangeUrl, serverName) !== undefined
      ? { ...target }
      : undefined
  )
}

const recoveredRealmRefusals = new WeakSet<Error>()

export interface MatrixRealmIdentity {
  issuer: string
  subject: string
  realm: string
}

export async function recoverMatrixRealmSignIn(
  error: unknown,
  expected: MatrixRealmIdentity | undefined
): Promise<void> {
  if (
    !(error instanceof DesktopMatrixExchangeRefused) ||
    error.problem !== 'matrix_realm_sign_in_required' ||
    recoveredRealmRefusals.has(error)
  )
    return
  recoveredRealmRefusals.add(error)
  const { authAdapter } = await import('./oidc')
  const user = authAdapter.getSnapshot().user
  if (
    expected !== undefined &&
    user?.realm === expected.realm &&
    user.identity?.issuer === expected.issuer &&
    user.identity.subject === expected.subject
  )
    await authAdapter.signIn(expected.realm)
}

/** Completes native browser SSO while keeping the bundled WebView at its internal origin. */
export async function signInToMatrixDesktop(
  baseUrl: string,
  returnTo: string,
  expectedSub: string,
  exchangeTarget?: DesktopMatrixExchangeTarget,
  resolveInteractiveOrigin?: () => Promise<string>,
  fallbackIssuer = exchangeTarget?.tenantId === undefined ? undefined : exchangeTarget.issuer
): Promise<{ session: MatrixSession; returnTo: string }> {
  if (expectedSub.length === 0) throw new MatrixSignInFailed('other-person')
  let origin = homeserverOrigin(baseUrl)
  const generation = getMatrixSessionGeneration()
  if (isDesktopBundledOrigin() && exchangeTarget !== undefined) {
    const { serverName, issuer } = exchangeTarget
    updateDesktopMatrixExchangeTarget(serverName, exchangeTarget)
    const captureTarget = () => {
      const target = exchangeTargets.get(serverName)
      if (target === undefined || target.issuer !== issuer) return undefined
      const targetOrigin = matrixExchangeOrigin(target.matrixSessionExchangeUrl, serverName)
      if (targetOrigin === undefined) return undefined
      const targetVersion = exchangeTargetVersions.get(serverName) ?? 0
      return {
        target,
        targetOrigin,
        current: () => {
          const latest = exchangeTargets.get(serverName)
          return (
            latest?.issuer === issuer &&
            latest.matrixSessionExchangeUrl === target.matrixSessionExchangeUrl &&
            (exchangeTargetVersions.get(serverName) ?? 0) === targetVersion
          )
        },
      }
    }
    const refuseSignIn = (endSession?: () => void): never => {
      endSession?.()
      throw new MatrixSignInFailed('refused')
    }
    const hostSession = async (
      binding: NonNullable<ReturnType<typeof captureTarget>>,
      refresh: boolean,
      current: () => boolean,
      endSession?: () => void
    ) => {
      const { authAdapter } = await import('./oidc')
      const user = authAdapter.getSnapshot().user
      const expected =
        user?.identity?.issuer !== issuer || user.identity.subject !== expectedSub
          ? undefined
          : { issuer, subject: expectedSub, realm: user.realm }
      if (!current()) return refuseSignIn(endSession)
      let result
      try {
        result = await desktopMatrixExchangeSession(binding.target, expectedSub, refresh)
      } catch (error) {
        if (!current()) return refuseSignIn(endSession)
        if (
          error instanceof DesktopMatrixExchangeRefused &&
          (error.problem === 'matrix_access_ended' ||
            error.problem === 'matrix_realm_sign_in_required')
        ) {
          const recovery = recoverMatrixRealmSignIn(error, expected).catch(() => undefined)
          if (endSession === undefined) void recovery
          else {
            await recovery
            if (!current()) return refuseSignIn(endSession)
            endSession()
          }
        }
        throw error
      }
      if (!current() || (result !== undefined && result.baseUrl !== binding.targetOrigin))
        return refuseSignIn(endSession)
      return result
    }
    const binding = captureTarget()
    const captured = getMatrixSession()
    const stamp = getMatrixRegistrationStamp()
    const endSession = () => {
      if (
        getMatrixSession() === captured &&
        getMatrixRegistrationStamp() === stamp &&
        captured?.userId === `@${expectedSub}:${serverName}`
      )
        clearMatrixSession()
    }
    if (binding === undefined) return refuseSignIn(endSession)
    let bootstrap
    try {
      bootstrap = await hostSession(binding, false, binding.current, endSession)
    } catch (error) {
      if (!binding.current()) return refuseSignIn(endSession)
      throw error
    }
    if (!binding.current()) return refuseSignIn(endSession)
    if (getMatrixSessionGeneration() !== generation)
      throw new MatrixSignInFailed('unexpected-callback')
    if (bootstrap !== undefined) {
      const sessionStamp = {}
      const isRegistered = () =>
        getMatrixSession() === session && getMatrixRegistrationStamp() === sessionStamp
      const session: MatrixSession = {
        ...bootstrap,
        signOutInHost: true,
        // An opaque local marker satisfies the store interface; the host owns rotation.
        refreshToken: 'desktop-host-owned',
        refresh: async (_token, options) => {
          if (!isRegistered()) throw new RefreshRefused()
          const refuse = (): never => {
            if (isRegistered()) clearMatrixSession()
            throw new RefreshRefused()
          }
          const target = captureTarget()
          if (target?.targetOrigin !== session.baseUrl) return refuse()
          const current = () => isRegistered() && target.current()
          let renewed
          try {
            renewed = await hostSession(target, options?.hardUnknownToken !== true, current)
          } catch (error) {
            if (!current()) return refuse()
            if (error instanceof MatrixSignInFailed && error.problem === 'refused') return refuse()
            if (
              error instanceof DesktopMatrixExchangeRefused &&
              (error.problem === 'matrix_access_ended' ||
                error.problem === 'matrix_realm_sign_in_required' ||
                error.problem === 'matrix_protocol' ||
                error.problem === 'matrix_other_person')
            )
              return refuse()
            throw error
          }
          if (
            !current() ||
            renewed === undefined ||
            renewed.baseUrl !== session.baseUrl ||
            renewed.userId !== session.userId ||
            renewed.deviceId !== session.deviceId
          )
            return refuse()
          session.accessToken = renewed.accessToken
          return { accessToken: renewed.accessToken }
        },
      }
      installMatrixSession(session, sessionStamp)
      return { session, returnTo }
    }
  }
  if (fallbackIssuer !== undefined && (await desktopSignOutPending(fallbackIssuer)))
    throw new DesktopMatrixExchangeRefused('matrix_sign_out_pending')
  if (resolveInteractiveOrigin !== undefined)
    origin = homeserverOrigin(await resolveInteractiveOrigin())
  const state = randomMatrixState()
  const pending = { state, baseUrl: origin, returnTo }
  const storage = window.sessionStorage
  const serialized = JSON.stringify(pending)
  storage.setItem(MATRIX_PENDING_KEY, serialized)
  try {
    const callbackUri = await desktopMatrixSsoLoopback({ homeserverOrigin: origin, state })
    if (
      getMatrixSessionGeneration() !== generation ||
      storage.getItem(MATRIX_PENDING_KEY) !== serialized
    )
      throw new MatrixSignInFailed('unexpected-callback')
    const issuer = fallbackIssuer
    return await completeMatrixSignIn(callbackUri, expectedSub, {
      replaceUrl: () => {},
      ...(issuer === undefined
        ? {}
        : {
            beforeRegister: async (session: MatrixSession) => {
              await desktopFallbackSession(issuer, expectedSub, session, true)
              session.signOutInHost = true
              session.refreshToken = 'desktop-host-owned'
              session.refresh = async () => {
                if (getMatrixSession() !== session) throw new RefreshRefused()
                let result
                try {
                  result = await desktopFallbackSession(issuer, expectedSub, session, false)
                } catch (error) {
                  if (String(error).includes('matrix_refused')) throw new RefreshRefused()
                  throw error
                }
                if (
                  getMatrixSession() !== session ||
                  typeof result !== 'object' ||
                  result === null ||
                  !('access_token' in result) ||
                  typeof result.access_token !== 'string'
                )
                  throw new RefreshRefused()
                session.accessToken = result.access_token
                return { accessToken: result.access_token }
              }
            },
          }),
    })
  } finally {
    if (storage.getItem(MATRIX_PENDING_KEY) === serialized) storage.removeItem(MATRIX_PENDING_KEY)
  }
}
