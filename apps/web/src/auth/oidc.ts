// The real identity-provider client (ADR-0007). Nothing outside `src/auth/`
// imports `oidc-client-ts` — see `AuthAdapter.ts` for the boundary this
// implements. Under `VITE_AUTH_MODE=mock` this SAME class runs, against the
// mock identity provider (`src/auth/mock-idp.tsx`, `src/mocks/auth.ts`): the
// point of ADR-0007 is that only the identity provider is swapped, never this
// code.

import type { User, UserManager } from 'oidc-client-ts'
import { keycloakUrl, oidcClientId } from '../config'
import { clearKnownSharedRealmSlugs } from './sharedRealmHints'
import {
  desktopOidcExchangeLoopback,
  desktopOidcRefreshSession,
  desktopOidcClearSession,
  isDesktopBundledOrigin,
  isDesktopOidcRefusal,
} from './desktopOidc'
import type { DesktopOidcSessionPayload } from './desktopOidc'
import { loadOidcSdk, oidcSdk, oidcSdkLoaded } from './oidcSdk'
import type {
  AuthAdapter,
  AuthCallbackResult,
  AuthIdentity,
  AuthSessionSnapshot,
  AuthUser,
  OwnerClaimAuthCapability,
  OwnerClaimAuthContext,
  ProtectedAuthOperation,
  ProtectedSignInPurpose,
  SignInOptions,
} from './AuthAdapter'

// The realm is discovered per login (ADR-0002), so it cannot be fixed at
// construction; this is what survives the full-page redirect to carry it to
// `handleCallback`. `sessionStorage`, not `localStorage`: it is interaction
// state, the same tier oidc-client-ts's own PKCE `stateStore` uses below —
// never the access token, which stays in memory only.
const REALM_KEY = 'kodera.web.auth.realm'

function redirectUri(): string {
  return `${window.location.origin}/auth/callback`
}

/**
 * The provider's pages follow the console's language: English, or French for anything else. Read
 * from the document's `lang`, which `src/i18n` keeps equal to the resolved language, so the
 * adapter stays free of the catalogue module.
 */
export function signInLocale(): 'en' | 'fr' {
  return document.documentElement.lang.startsWith('en') ? 'en' : 'fr'
}

// A stored hint can select one admitted realm segment under the configured
// provider. It can never supply an origin, traversal, query or fragment.
const isRealmHint = (value: string | null): value is string =>
  value !== null && /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/.test(value)

function readRealmHint(): string | undefined {
  try {
    const value = window.sessionStorage.getItem(REALM_KEY)
    return isRealmHint(value) ? value : undefined
  } catch {
    return undefined
  }
}

/** Validated realm identifier recorded by the pending or last sign-in in this tab, if any. */
export function readPendingRealm(): string | undefined {
  return readRealmHint()
}

const PROTECTED_CALLBACK_MESSAGES = new Set([
  'Protected parent is already active.',
  'Use the protected owner-claim callback.',
])

export function isProtectedCallbackError(error: unknown): boolean {
  return error instanceof Error && PROTECTED_CALLBACK_MESSAGES.has(error.message)
}

// Core accepts a login (auth_time) at most 320 s old at its decision and final read, so a claim
// commits within 330 s while Core's read-to-commit lag stays within its 10 s target, which is not
// enforced. Every protected sign-in, a claim's or an invitation's, is a new login; ordinary
// sign-ins reuse the SSO session.
export const OWNER_CLAIM_MAX_AGE_S = 0

function claimRedirectUri(): string {
  const base = import.meta.env.BASE_URL
  if (typeof base !== 'string' || !base.startsWith('/') || !base.endsWith('/'))
    throw new Error('Invalid protected callback base.')
  const url = new URL(`${base}auth/claim-callback`, window.location.origin)
  if (url.origin !== window.location.origin || url.search || url.hash)
    throw new Error('Invalid protected callback location.')
  return url.href
}

const isProtectedPurpose = (value: unknown): value is ProtectedSignInPurpose =>
  value === 'owner-claim' || value === 'invitation'

function isOwnerClaimPurpose(value: unknown): boolean {
  if (typeof value !== 'object' || value === null) return false
  return isProtectedPurpose(Object.getOwnPropertyDescriptor(value, 'purpose')?.value)
}

const INVALID_CLAIM_CONTEXT = 'Invalid owner-claim context.'

function claimContext(value: unknown): OwnerClaimAuthContext {
  const keys = ['purpose', 'intentId', 'organisationId', 'organisationSlug', 'realm'] as const
  if (typeof value !== 'object' || value === null || Reflect.ownKeys(value).length !== keys.length)
    throw new Error(INVALID_CLAIM_CONTEXT)
  for (const key of keys) {
    const descriptor = Object.getOwnPropertyDescriptor(value, key)
    if (
      !descriptor ||
      !('value' in descriptor) ||
      typeof descriptor.value !== 'string' ||
      /[\r\n]/.test(descriptor.value)
    )
      throw new Error(INVALID_CLAIM_CONTEXT)
  }
  const context = value as OwnerClaimAuthContext
  if (
    !isProtectedPurpose(context.purpose) ||
    !/^[a-zA-Z0-9][a-zA-Z0-9._:-]{0,127}$/.test(context.intentId) ||
    context.organisationId.length !== 36 ||
    !/^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(
      context.organisationId
    ) ||
    !isRealmHint(context.organisationSlug) ||
    !isRealmHint(context.realm)
  )
    throw new Error(INVALID_CLAIM_CONTEXT)
  return Object.freeze({
    purpose: context.purpose,
    intentId: context.intentId,
    organisationId: context.organisationId,
    organisationSlug: context.organisationSlug,
    realm: context.realm,
  })
}

function sameClaim(left: OwnerClaimAuthContext | undefined, right: OwnerClaimAuthContext): boolean {
  return (
    left !== undefined &&
    left.purpose === right.purpose &&
    left.intentId === right.intentId &&
    left.organisationId === right.organisationId &&
    left.organisationSlug === right.organisationSlug &&
    left.realm === right.realm
  )
}

// The provider answered and refused, and no retry can succeed: an expired or
// revoked refresh token, a silent answer that needs the person (interaction,
// consent, account choice), or a request the provider will never accept.
// `login_required` is not proof: blocked third-party cookies produce it while the
// SSO session lives, and a retry can succeed. A changed subject never reaches
// here as `login_required` (see `validateSubOnSilentRenew` below). Anything else
// keeps the token for its own remaining life only.
const REFUSALS = new Set([
  'invalid_grant',
  'interaction_required',
  'consent_required',
  'account_selection_required',
  'access_denied',
  'invalid_token',
  'invalid_client',
  'unauthorized_client',
  'invalid_scope',
  'invalid_request',
])
// Only a manager's own request can be refused, and a manager exists only once the SDK does.
const isRefusal = (error: unknown): boolean =>
  oidcSdkLoaded() &&
  error instanceof oidcSdk().ErrorResponse &&
  error.error !== null &&
  REFUSALS.has(error.error)

// A consumer's failure must neither change the session outcome nor stop the
// other consumers; it is rethrown on its own task so it still gets reported.
function notify(callbacks: Set<() => void>): void {
  for (const callback of [...callbacks]) {
    try {
      callback()
    } catch (error: unknown) {
      setTimeout(() => {
        throw error
      })
    }
  }
}

interface ClaimOperation {
  context: OwnerClaimAuthContext | undefined
  manager: UserManager | undefined
  controller: AbortController | undefined
  readonly generation: number
  readonly handle: ProtectedAuthOperation
  pending: boolean
}

interface ClaimCallback {
  url: string | undefined
  readonly result: Promise<void>
}

/**
 * The SDK is fetched on demand (`./oidcSdk.ts`). Every step that builds a manager runs after this:
 * with the SDK already here it is `Promise.resolve()`, so a step queued behind it runs exactly
 * when it did when the SDK was bundled; otherwise the step waits for the fetch and then runs
 * unchanged, as if it had been asked for that much later.
 */
const sdkReady = (): Promise<void> => (oidcSdkLoaded() ? Promise.resolve() : loadOidcSdk())

function managerFor(realm: string, protectedClaim = false, registration = false): UserManager {
  const { InMemoryWebStorage, UserManager, WebStorageStateStore } = oidcSdk()
  return new UserManager({
    authority: `${keycloakUrl()}/realms/${realm}`,
    client_id: oidcClientId(),
    redirect_uri: redirectUri(),
    silent_redirect_uri: redirectUri(),
    ...(protectedClaim
      ? { popup_redirect_uri: claimRedirectUri(), loadUserInfo: false }
      : { filterProtocolClaims: false }),
    // The registration flow uses the same state, nonce and S256 transaction as sign-in.
    ...(registration
      ? {
          metadataSeed: {
            authorization_endpoint: `${keycloakUrl()}/realms/${realm}/protocol/openid-connect/registrations`,
          },
        }
      : {}),
    disablePKCE: false,
    response_type: 'code',
    scope: 'openid profile email',
    // The access token lives in memory only, never in `localStorage`
    // (docs/dev/API_CLIENT.md) — only the PKCE interaction state has to
    // survive the redirect, and that alone goes to `sessionStorage`.
    userStore: new WebStorageStateStore({ store: new InMemoryWebStorage() }),
    stateStore: new WebStorageStateStore({ store: window.sessionStorage }),
    // One adapter-owned renewal promise coordinates expiry, focus and manual
    // requests. SDK auto-renew would bypass it and race refresh-token rotation.
    automaticSilentRenew: false,
    accessTokenExpiringNotificationTimeInSeconds: 120,
    // The SDK would report another person's silent session as `login_required`.
    // Let it through so #acceptRenewedUser's issuer/subject check signs out.
    validateSubOnSilentRenew: false,
  })
}

export class OidcAuthAdapter implements AuthAdapter {
  #desktop: { session: DesktopOidcSessionPayload; expiresAt: number } | undefined
  #desktopRefused = false
  #desktopTimers: ReturnType<typeof setTimeout>[] = []
  #manager: UserManager | undefined
  #user: User | undefined
  #identity: AuthIdentity | undefined
  #realm: string | undefined
  #snapshot: AuthSessionSnapshot = {
    status: 'pending',
    user: undefined,
    generation: 0,
    credentialGeneration: 0,
  }
  #publishedAccessToken: string | undefined
  #listeners = new Set<() => void>()
  #restoration: Promise<boolean> | undefined
  #signIn: { key: string; request: Promise<void> } | undefined
  #expiringCallbacks = new Set<() => void>()
  #unwire: (() => void) | undefined
  #renewedCallbacks = new Set<() => void>()
  #renewalFailedCallbacks = new Set<() => void>()
  #renewal: Promise<boolean> | undefined
  #refused: UserManager | undefined
  #callback: { url: string; result: Promise<AuthCallbackResult> } | undefined
  #claim: ClaimOperation | undefined
  #claimCallback: ClaimCallback | undefined

  readonly ownerClaimAuth: OwnerClaimAuthCapability = Object.freeze({
    begin: (context: OwnerClaimAuthContext) => this.#beginOwnerClaim(context),
    notifyCallback: () => this.#notifyOwnerClaim(),
  })

  getSnapshot = (): AuthSessionSnapshot => this.#snapshot

  subscribe = (listener: () => void): (() => void) => {
    this.#listeners.add(listener)
    return () => {
      this.#listeners.delete(listener)
    }
  }

  #publish(status: AuthSessionSnapshot['status'], newGeneration = false): void {
    const accessToken = this.getAccessToken()
    const credentialChanged = accessToken !== this.#publishedAccessToken
    this.#publishedAccessToken = accessToken
    this.#snapshot = {
      status,
      // A refused credential keeps the public identity mounted for the expiry
      // dialog, but its credential generation still advances synchronously.
      user: status === 'ready' ? (this.getUser() ?? this.#snapshot.user) : undefined,
      generation: this.#snapshot.generation + (newGeneration ? 1 : 0),
      credentialGeneration: this.#snapshot.credentialGeneration + (credentialChanged ? 1 : 0),
    }
    for (const listener of this.#listeners) listener()
  }

  restoreSession(): Promise<boolean> {
    if (this.#claim?.pending) return Promise.resolve(false)
    if (this.getAccessToken() !== undefined) return Promise.resolve(true)
    if (this.#snapshot.status === 'ready' || this.#snapshot.status === 'unauthenticated')
      return Promise.resolve(false)
    if (this.#restoration !== undefined) return this.#restoration
    const realm = readRealmHint()
    if (realm === undefined) {
      this.#publish('unauthenticated')
      this.#restoration = Promise.resolve(false)
      return this.#restoration
    }
    if (isDesktopBundledOrigin()) {
      this.#retireManager()
      this.#realm = realm
      this.#publish('pending', true)
      const generation = this.#snapshot.generation
      const request = this.renew().then((restored) => {
        if (this.#snapshot.generation !== generation) return false
        if (!restored) this.#publish('unauthenticated')
        return restored
      })
      this.#restoration = request
      return request
    }
    // Nothing above needs the SDK; restoring does. Ask again once it is here: every check above
    // is then read afresh, so a sign-in or a sign-out that happened meanwhile is honoured.
    if (!oidcSdkLoaded()) return loadOidcSdk().then(() => this.restoreSession())
    this.#retireManager()
    this.#user = undefined
    this.#realm = realm
    const manager = managerFor(realm)
    this.#manager = manager
    this.#wireEvents(manager)
    this.#publish('pending', true)
    // Share the existing renewal owner; callbacks and focus must never rotate
    // credentials through a second SDK request during restoration.
    const request = this.renew().then((restored) => {
      if (this.#manager !== manager) return false
      if (!restored) {
        this.#retireManager()
        this.#publish('unauthenticated')
      }
      return restored
    })
    this.#restoration = request
    return request
  }

  getAccessToken(): string | undefined {
    if (isDesktopBundledOrigin() && this.#manager === undefined)
      return this.#desktop !== undefined && this.#desktop.expiresAt > Date.now()
        ? this.#desktop.session.access_token
        : undefined
    return this.#user !== undefined && !this.#user.expired ? this.#user.access_token : undefined
  }

  getExpiresAt(): number | undefined {
    if (isDesktopBundledOrigin() && this.#manager === undefined) return this.#desktop?.expiresAt
    return this.#user?.expires_at === undefined ? undefined : this.#user.expires_at * 1000
  }

  renew(): Promise<boolean> {
    if (this.#claim?.pending) return Promise.resolve(false)
    if (isDesktopBundledOrigin() && this.#manager === undefined) return this.#renewDesktop()
    const manager = this.#manager
    if (manager === undefined || this.#refused === manager) return Promise.resolve(false)
    if (this.#renewal !== undefined) return this.#renewal
    const request = (async () => {
      let refused = false
      try {
        const user = await manager.signinSilent()
        if (this.#manager === manager && this.#acceptRenewedUser(user)) {
          // A consumer may have ended or replaced the session while notified.
          if (this.#manager !== manager) return false
          this.#renewal = undefined
          return true
        }
      } catch (error: unknown) {
        refused = isRefusal(error)
      }
      if (this.#manager !== manager) {
        // Late work of a retired session: the SDK may have stored fresh tokens
        // in that manager. Drop them; publish and notify nothing.
        void manager.removeUser().catch(() => {})
        return false
      }
      this.#renewal = undefined
      if (refused) this.#endCredential(manager)
      notify(this.#renewalFailedCallbacks)
      return false
    })()
    this.#renewal = request
    return request
  }

  #acceptDesktop(session: DesktopOidcSessionPayload): boolean {
    const issuer = `${keycloakUrl()}/realms/${this.#realm ?? ''}`
    if (session.realm !== this.#realm || session.issuer !== issuer)
      throw new Error('Invalid desktop sign-in identity.')
    if (
      this.#identity !== undefined &&
      (this.#identity.issuer !== session.issuer || this.#identity.subject !== session.subject)
    ) {
      void this.signOut().catch(() => {})
      return false
    }
    this.#desktop = { session, expiresAt: Date.now() + session.expires_in * 1000 }
    this.#identity = Object.freeze({
      issuer: session.issuer,
      subject: session.subject,
      ...(session.amr === undefined ? {} : { amr: session.amr }),
    })
    this.#clearDesktopTimers()
    const generation = this.#snapshot.generation
    const current = this.#desktop
    this.#desktopTimers = [
      setTimeout(
        () => {
          if (this.#snapshot.generation !== generation || this.#desktop !== current) return
          notify(this.#expiringCallbacks)
          if (this.#snapshot.generation === generation && this.#desktop === current)
            void this.renew()
        },
        Math.max(1000, current.expiresAt - Date.now() - 120_000)
      ),
      setTimeout(
        () => {
          if (this.#snapshot.generation !== generation || this.#desktop !== current) return
          this.#desktop = undefined
          this.#publish('ready')
          notify(this.#renewalFailedCallbacks)
        },
        Math.max(0, current.expiresAt - Date.now())
      ),
    ]
    this.#publish('ready')
    return true
  }

  #clearDesktopTimers(): void {
    for (const timer of this.#desktopTimers) clearTimeout(timer)
    this.#desktopTimers = []
  }

  #renewDesktop(): Promise<boolean> {
    const realm = this.#realm
    if (realm === undefined || this.#desktopRefused) return Promise.resolve(false)
    if (this.#renewal !== undefined) return this.#renewal
    const generation = this.#snapshot.generation
    const request = Promise.resolve().then(async () => {
      try {
        const session = await desktopOidcRefreshSession({
          issuerOrigin: keycloakUrl(),
          realm,
          clientId: oidcClientId(),
        })
        if (this.#snapshot.generation !== generation) return false
        if (!this.#acceptDesktop(session) || this.#snapshot.generation !== generation) return false
        this.#renewal = undefined
        notify(this.#renewedCallbacks)
        return true
      } catch (error: unknown) {
        if (this.#snapshot.generation !== generation) return false
        if (isDesktopOidcRefusal(error)) {
          this.#desktopRefused = true
          this.#desktop = undefined
          this.#clearDesktopTimers()
          this.#publish(this.#snapshot.status)
        }
        this.#renewal = undefined
        notify(this.#renewalFailedCallbacks)
        return false
      } finally {
        if (this.#renewal === request) this.#renewal = undefined
      }
    })
    this.#renewal = request
    return request
  }

  // The provider's session is over, so this credential is too: no request can
  // obtain the access token any more, and the SDK drops the refresh and ID
  // tokens. The snapshot stays ready so the expired dialog can re-authenticate
  // in place (docs/specs/00-shell-and-login.md §4.7, session-renewal-state.md).
  #endCredential(manager: UserManager): void {
    this.#refused = manager
    this.#user = undefined
    this.#publish('ready')
    void manager.removeUser().catch(() => {})
  }

  onRenewed(callback: () => void): () => void {
    this.#renewedCallbacks.add(callback)
    return () => {
      this.#renewedCallbacks.delete(callback)
    }
  }

  onRenewalFailed(callback: () => void): () => void {
    this.#renewalFailedCallbacks.add(callback)
    return () => {
      this.#renewalFailedCallbacks.delete(callback)
    }
  }

  #acceptRenewedUser(user: User | null): boolean {
    if (
      user === null ||
      !user.access_token ||
      user.expires_at === undefined ||
      !Number.isFinite(user.expires_at) ||
      user.expires_at * 1000 <= Date.now()
    )
      return false
    const nextIdentity = this.#processedIdentity(user)
    const changed = this.#user !== user
    const identityChanged =
      this.#identity !== undefined &&
      (nextIdentity === undefined ||
        this.#identity.issuer !== nextIdentity.issuer ||
        this.#identity.subject !== nextIdentity.subject)
    if (identityChanged) {
      // Router loader data outlives QueryClient entries. Do not publish a new
      // ready identity alongside the previous route's membership and role.
      // Existing unauthenticated route handling removes that protected tree.
      void this.signOut().catch(() => {})
      return false
    }
    this.#user = user
    this.#identity = nextIdentity
    if (changed) this.#publish('ready')
    if (changed) notify(this.#renewedCallbacks)
    return true
  }

  getUser(): AuthUser | undefined {
    const token = this.getAccessToken()
    const realm = this.#realm
    if (token === undefined || realm === undefined) return undefined
    return {
      realm,
      ...(this.#identity === undefined ? {} : { identity: this.#identity }),
    }
  }

  #processedIdentity(
    user: User,
    authority = this.#manager?.settings?.authority
  ): AuthIdentity | undefined {
    // The SDK preserves these protocol claims but does not check issuer equality
    // on its ID-token processing path. Compare against this manager's authority,
    // never a stored realm hint, email, token decode or new provider endpoint.
    const issuer = user.profile?.iss
    const subject = user.profile?.sub
    if (
      authority === undefined ||
      issuer !== authority ||
      typeof subject !== 'string' ||
      subject.length === 0 ||
      subject.length > 255 ||
      [...subject].some((character) => character.charCodeAt(0) > 127)
    )
      return undefined
    const rawAmr = (user.profile as { amr?: unknown } | undefined)?.amr
    const amr =
      Array.isArray(rawAmr) &&
      rawAmr.length > 0 &&
      rawAmr.length <= 32 &&
      rawAmr.every(
        (item): item is string => typeof item === 'string' && /^[\x21-\x7e]{1,128}$/.test(item)
      )
        ? Object.freeze([...rawAmr])
        : undefined
    return Object.freeze({ issuer, subject, ...(amr === undefined ? {} : { amr }) })
  }

  async signIn(realm: string, options?: SignInOptions): Promise<void> {
    const registration = options?.registration === true
    const kcAction = options?.kcAction
    const prompt = options?.prompt
    if (!isRealmHint(realm)) throw new Error('Invalid realm identifier.')
    if (kcAction !== undefined && kcAction !== 'CONFIGURE_TOTP')
      throw new Error('Invalid authentication action.')
    if (prompt !== undefined && prompt !== 'login')
      throw new Error('Invalid authentication prompt.')
    const key = `${realm}:${registration}:${kcAction ?? ''}:${prompt ?? ''}`
    if (this.#signIn?.key === key && this.#snapshot.status === 'pending')
      return this.#signIn.request
    this.#retireManager()
    this.#user = undefined
    this.#realm = realm
    this.#restoration = Promise.resolve(false)
    const generation = this.#snapshot.generation + 1
    // Publish the replacement boundary before storage or SDK setup can throw.
    // Queue setup so concurrent callers share the request before it starts.
    const request = (isDesktopBundledOrigin() ? Promise.resolve() : sdkReady())
      .then(async () => {
        if (this.#snapshot.generation !== generation) return
        if (isDesktopBundledOrigin()) {
          try {
            window.sessionStorage.setItem(REALM_KEY, realm)
          } catch {
            // Custom-scheme WebViews with restricted storage keep the in-memory session.
          }
          const session = await desktopOidcExchangeLoopback({
            issuerOrigin: keycloakUrl(),
            realm,
            clientId: oidcClientId(),
            registration,
            uiLocales: signInLocale(),
            prompt,
            kcAction,
          })
          if (this.#snapshot.generation === generation && !this.#acceptDesktop(session)) {
            throw new Error('Invalid sign-in identity.')
          }
          return
        }
        window.sessionStorage.setItem(REALM_KEY, realm)
        const manager = managerFor(realm, false, registration)
        this.#manager = manager
        this.#wireEvents(manager)
        return manager.signinRedirect({
          ui_locales: signInLocale(),
          ...(prompt ? { prompt } : {}),
          ...(kcAction ? { extraQueryParams: { kc_action: kcAction } } : {}),
        })
      })
      .catch((error: unknown) => {
        if (this.#snapshot.generation === generation) {
          this.#retireManager()
          this.#user = undefined
          this.#realm = undefined
          this.#restoration = Promise.resolve(false)
          try {
            window.sessionStorage.removeItem(REALM_KEY)
          } catch {
            // Storage policy must not preserve an authenticated UI snapshot.
          }
          this.#publish('unauthenticated')
        }
        throw error
      })
    this.#signIn = { key, request }
    this.#publish('pending', true)
    await request
  }

  handleCallback(): Promise<AuthCallbackResult> {
    if (this.#claim?.pending)
      return Promise.reject(new Error('Protected parent is already active.'))
    // React StrictMode can mount callback effects twice. A transaction's code
    // is single-use, so both callers share its result until this manager retires.
    const url = window.location.href
    if (this.#callback !== undefined) {
      return this.#callback.url === url
        ? this.#callback.result
        : Promise.reject(new Error('No matching pending callback. Start again from /login.'))
    }
    const realm = readRealmHint()
    if (realm === undefined) {
      return Promise.reject(new Error('No pending sign-in. Start again from /login.'))
    }
    // As in `restoreSession`: the callback is answered once the SDK is here, from the top.
    if (!oidcSdkLoaded()) return loadOidcSdk().then(() => this.handleCallback())
    const manager = this.#manager ?? managerFor(realm)
    if (this.#manager === undefined) this.#publish('pending', true)
    if (this.#claim?.pending)
      return Promise.reject(new Error('Protected parent is already active.'))
    this.#realm = realm
    this.#manager = manager
    if (this.#unwire === undefined) this.#wireEvents(manager)
    const generation = this.#snapshot.generation
    const result = (async (): Promise<AuthCallbackResult> => {
      try {
        if (new URL(url).searchParams.has('state')) {
          const inspected = await new (oidcSdk().OidcClient)(
            manager.settings,
            manager.metadataService
          ).readSigninResponseState(url, false)
          if (isOwnerClaimPurpose(inspected.state.data))
            throw new Error('Use the protected owner-claim callback.')
        }
        if (this.#manager !== manager || this.#snapshot.generation !== generation)
          throw new Error('The sign-in was cancelled before its callback started.')
        // The SDK reads the stored request type. Silent callbacks notify the
        // parent through its navigator; only that parent exchanges the code.
        const user = await manager.signinCallback(url)
        if (this.#manager !== manager) {
          void manager.removeUser().catch(() => {})
          throw new Error('The sign-in was cancelled before its callback completed.')
        }
        if (user === undefined) return 'silent'
        const identity = this.#processedIdentity(user)
        if (identity === undefined) {
          // signOut clears storage and publishes the closed boundary even if SDK cleanup fails.
          await this.signOut()
          throw new Error('Invalid sign-in identity.')
        }
        this.#user = user
        this.#identity = identity
        this.#publish('ready')
        return 'interactive'
      } catch (error: unknown) {
        if (
          this.#manager === manager &&
          this.#snapshot.generation === generation &&
          this.#user === undefined
        ) {
          this.#retireManager()
          this.#realm = undefined
          this.#publish('unauthenticated')
        }
        throw error
      }
    })()
    this.#callback = { url, result }
    return result
  }

  async signOut(): Promise<void> {
    clearKnownSharedRealmSlugs()
    const claim = this.#claim
    if (claim !== undefined) return this.#signOutClaim(claim)
    const manager = this.#manager
    const desktopRealm = isDesktopBundledOrigin() ? (this.#realm ?? readRealmHint()) : undefined
    this.#user = undefined
    let retired = true
    let failure: unknown
    try {
      this.#retireManager()
    } catch (error: unknown) {
      retired = false
      failure = error
    }
    // Even SDK cleanup failure must drop the SDK-held tokens and close the
    // observed UI/route boundary.
    const removed = manager?.removeUser()
    this.#realm = undefined
    this.#publish('unauthenticated', true)
    try {
      window.sessionStorage.removeItem(REALM_KEY)
    } catch {
      // Storage policy does not prevent ending the in-memory session.
    }
    if (desktopRealm !== undefined)
      await desktopOidcClearSession({ realm: desktopRealm, issuerOrigin: keycloakUrl() })
    if (retired) return removed
    // Report the retirement failure, not a secondary removal one.
    await removed?.catch(() => {})
    throw failure
  }

  async #signOutClaim(claim: ClaimOperation): Promise<void> {
    const manager = this.#manager
    const errors: unknown[] = []
    this.#user = undefined
    try {
      this.#retireManager()
    } catch (error: unknown) {
      errors.push(error)
    }
    this.#realm = undefined
    try {
      this.#publish('unauthenticated', true)
    } catch (error: unknown) {
      errors.push(error)
    }
    try {
      window.sessionStorage.removeItem(REALM_KEY)
    } catch {
      this.#restoration = Promise.resolve(false)
    }
    try {
      await claim.handle.completed
    } catch (error: unknown) {
      if (error instanceof AggregateError) errors.push(error)
    }
    if (manager !== undefined) {
      try {
        await manager.removeUser()
      } catch (error: unknown) {
        errors.push(error)
      }
    }
    if (errors.length === 1) throw errors[0]
    if (errors.length > 1) throw new AggregateError(errors, 'Protected signout cleanup failed.')
  }

  onExpiring(callback: () => void): () => void {
    this.#expiringCallbacks.add(callback)
    return () => {
      this.#expiringCallbacks.delete(callback)
    }
  }

  #beginOwnerClaim(input: OwnerClaimAuthContext): ProtectedAuthOperation {
    const context = claimContext(input)
    if (this.#claim?.pending && sameClaim(this.#claim.context, context)) return this.#claim.handle
    this.#user = undefined
    try {
      this.#retireManager()
    } catch (primary: unknown) {
      this.#realm = undefined
      try {
        this.#publish('unauthenticated', true)
      } catch (cleanup: unknown) {
        throw new AggregateError([primary, cleanup], 'Protected setup and cleanup failed.', {
          cause: cleanup,
        })
      }
      throw primary
    }
    this.#realm = context.realm
    this.#restoration = Promise.resolve(false)
    const generation = this.#snapshot.generation + 1
    const controller = new AbortController()
    const completed = sdkReady().then(async () => {
      let manager: UserManager | undefined
      let failed = false
      let primary: unknown
      const cleanup: unknown[] = []
      try {
        if (this.#claim !== operation || !operation.pending)
          throw new Error('Owner-claim sign-in cancelled.')
        window.sessionStorage.setItem(REALM_KEY, context.realm)
        const authority = `${keycloakUrl()}/realms/${context.realm}`
        const clientId = oidcClientId()
        const callbackUri = claimRedirectUri()
        manager = managerFor(context.realm, true)
        operation.manager = manager
        this.#manager = manager
        this.#wireEvents(manager)
        const user = await manager.signinPopup({
          state: context,
          popupSignal: controller.signal,
          // A new login for both: Core decides a claim on a recent one, and an invitation is
          // accepted by whoever signs in, never by a session already open in this browser.
          max_age: OWNER_CLAIM_MAX_AGE_S,
          // Without it the SDK notices a closed popup and still waits for its answer, and the
          // page that opened it waits with it, for ever. It reads `window.closed`, which is true
          // across a Cross-Origin-Opener-Policy: under one, on the console or the realm's pages,
          // every popup sign-in aborts after 0.5 s. The serving test refuses the header here;
          // the realm's pages are Keycloak's.
          popupAbortOnClose: true,
        })
        const identity = this.#processedIdentity(user, authority)
        if (
          identity === undefined ||
          manager.settings.authority !== authority ||
          manager.settings.client_id !== clientId ||
          manager.settings.popup_redirect_uri !== callbackUri ||
          !sameClaim(claimContext(user.state), context) ||
          !user.access_token ||
          user.expires_at === undefined ||
          !Number.isFinite(user.expires_at) ||
          user.expires_at * 1000 <= Date.now()
        )
          throw new Error('Invalid protected sign-in result.')
        if (!this.#isCurrentClaim(operation)) throw new Error('Owner-claim sign-in cancelled.')
        this.#user = user
        this.#identity = identity
        this.#realm = context.realm
        operation.pending = false
        operation.context = undefined
        operation.manager = undefined
        operation.controller = undefined
        this.#claim = undefined
        this.#publish('ready')
      } catch (error: unknown) {
        failed = true
        primary = error
      }
      if (failed) {
        if (
          this.#claim === operation ||
          (manager !== undefined &&
            this.#manager === manager &&
            this.#snapshot.generation === generation)
        ) {
          this.#user = undefined
          try {
            this.#retireManager()
          } catch (error: unknown) {
            cleanup.push(error)
          }
          this.#realm = undefined
          try {
            this.#publish('unauthenticated')
          } catch (error: unknown) {
            cleanup.push(error)
          }
        }
        if (manager !== undefined) {
          try {
            await manager.removeUser()
          } catch (error: unknown) {
            cleanup.push(error)
          }
        }
      }
      operation.pending = false
      operation.context = undefined
      operation.manager = undefined
      operation.controller = undefined
      if (failed && cleanup.length) {
        const secondary =
          cleanup.length === 1
            ? cleanup[0]
            : new AggregateError(cleanup, 'Protected sign-in cleanup failed.')
        throw new AggregateError([primary, secondary], 'Protected sign-in and cleanup failed.')
      }
      if (failed) throw primary
    })
    void completed.catch(() => {})
    const handle: ProtectedAuthOperation = Object.freeze({
      completed,
      cancel: () => this.#cancelOwnerClaim(operation),
    })
    const operation: ClaimOperation = {
      context,
      manager: undefined,
      controller,
      generation,
      handle,
      pending: true,
    }
    this.#claim = operation
    try {
      this.#publish('pending', true)
    } catch (primary: unknown) {
      const cleanup: unknown[] = []
      if (this.#claim === operation) {
        try {
          this.#retireManager()
        } catch (error: unknown) {
          cleanup.push(error)
        }
        this.#realm = undefined
        try {
          this.#publish('unauthenticated')
        } catch (error: unknown) {
          cleanup.push(error)
        }
      }
      if (cleanup.length) {
        const secondary =
          cleanup.length === 1
            ? cleanup[0]
            : new AggregateError(cleanup, 'Protected publication cleanup failed.')
        throw new AggregateError(
          [primary, secondary],
          'Protected publication and cleanup failed.',
          {
            cause: primary,
          }
        )
      }
      throw primary
    }
    return handle
  }

  #cancelOwnerClaim(operation: ClaimOperation): void {
    if (this.#claim !== operation) return
    const errors: unknown[] = []
    this.#user = undefined
    try {
      this.#retireManager()
    } catch (error: unknown) {
      errors.push(error)
    }
    this.#realm = undefined
    try {
      this.#publish('unauthenticated', true)
    } catch (error: unknown) {
      errors.push(error)
    }
    try {
      window.sessionStorage.removeItem(REALM_KEY)
    } catch {
      this.#restoration = Promise.resolve(false)
    }
    if (errors.length === 1) throw errors[0]
    if (errors.length > 1)
      throw new AggregateError(errors, 'Protected cancellation cleanup failed.')
  }

  #isCurrentClaim(operation: ClaimOperation): boolean {
    return (
      this.#claim === operation &&
      operation.pending &&
      operation.context !== undefined &&
      operation.manager !== undefined &&
      this.#manager === operation.manager &&
      this.#realm === operation.context.realm &&
      this.#snapshot.generation === operation.generation &&
      operation.controller !== undefined &&
      !operation.controller.signal.aborted
    )
  }

  #notifyOwnerClaim(): Promise<void> {
    if (this.#claim?.pending)
      return Promise.reject(new Error('Protected parent is already active.'))
    if (this.#claimCallback !== undefined) {
      return this.#claimCallback.url === window.location.href
        ? this.#claimCallback.result
        : Promise.reject(new Error('No matching protected callback.'))
    }
    const realm = readRealmHint()
    if (realm === undefined) return Promise.reject(new Error('No pending protected sign-in.'))
    if (!oidcSdkLoaded()) return loadOidcSdk().then(() => this.#notifyOwnerClaim())
    const manager = this.#manager ?? managerFor(realm, true)
    this.#manager = manager
    this.#realm = realm
    const result = Promise.resolve().then(async () => {
      try {
        // Every retirement clears the URL, so this also fences sign-out and replacement.
        if (callback.url === undefined || this.#claimCallback !== callback)
          throw new Error('Protected callback cancelled.')
        // A popup's sessionStorage is copied when it opens, before the SDK stores
        // the request state, so nothing here may read the state store. The parent's
        // signinPopup validates state and PKCE, and #beginOwnerClaim the context.
        const response = new URL(callback.url)
        if (
          response.origin + response.pathname !== claimRedirectUri() ||
          !response.searchParams.get('state') ||
          !(response.searchParams.get('code') || response.searchParams.get('error'))
        )
          throw new Error('Invalid protected callback state.')
        await manager.signinPopupCallback(callback.url)
      } finally {
        callback.url = undefined
        if (this.#claimCallback === callback) this.#claimCallback = undefined
      }
    })
    const callback: ClaimCallback = { url: window.location.href, result }
    this.#claimCallback = callback
    void result.catch(() => {})
    return result
  }

  #wireEvents(manager: UserManager): void {
    const expiring = () => {
      if (this.#manager !== manager) return
      if (this.#claim !== undefined && this.#claim.pending) return
      notify(this.#expiringCallbacks)
      void this.renew()
    }
    const loaded = (user: User) => {
      if (this.#manager !== manager) return
      if (this.#claim?.pending) return
      this.#acceptRenewedUser(user)
    }
    const expired = () => {
      if (this.#manager !== manager) return
      if (this.#claim?.pending) return
      // A transient renewal failure preserves the credential only for its
      // remaining lifetime. Once the SDK observes actual expiry, publish the
      // unavailable-token boundary even if the shared renewal is still in
      // flight; a later fresh result will publish the next credential.
      if (this.#user === undefined || this.getAccessToken() !== undefined) return
      this.#user = undefined
      this.#publish('ready')
      notify(this.#renewalFailedCallbacks)
    }
    manager.events.addAccessTokenExpiring(expiring)
    manager.events.addAccessTokenExpired(expired)
    manager.events.addUserLoaded(loaded)
    this.#unwire = () => {
      manager.events.removeAccessTokenExpiring(expiring)
      manager.events.removeAccessTokenExpired(expired)
      manager.events.removeUserLoaded(loaded)
    }
  }

  #retireManager(): UserManager | undefined {
    this.#clearDesktopTimers()
    this.#desktop = undefined
    this.#desktopRefused = false
    const manager = this.#manager
    const claim = this.#claim
    this.#claim = undefined
    if (claim !== undefined) {
      claim.pending = false
      claim.context = undefined
      claim.manager = undefined
      const controller = claim.controller
      claim.controller = undefined
      controller?.abort(new Error('Owner-claim sign-in cancelled.'))
    }
    if (this.#claimCallback !== undefined) this.#claimCallback.url = undefined
    this.#claimCallback = undefined
    this.#manager = undefined
    this.#identity = undefined
    this.#renewal = undefined
    this.#refused = undefined
    this.#restoration = undefined
    this.#signIn = undefined
    this.#callback = undefined
    this.#unwire?.()
    this.#unwire = undefined
    manager?.stopSilentRenew()
    return manager
  }
}

// A page that will need the SDK before anyone acts starts fetching it while the application
// boots: a tab that already signed in (its session is about to be restored), a sign-in callback,
// and the invitation and claim pages, whose sign-in opens a popup that the browser only allows
// promptly after the click. A first visit to `/login` matches none of these and fetches nothing.
if (
  typeof window !== 'undefined' &&
  !isDesktopBundledOrigin() &&
  (readRealmHint() !== undefined ||
    /^\/(?:auth|claim|invitations)\//.test(window.location.pathname))
)
  void loadOidcSdk().catch(() => {})

/**
 * The one adapter instance for the life of the application. `AuthProvider`
 * wraps this for React; `src/app/routeTree.ts` reads it directly in route
 * guards (`beforeLoad`), which run outside the React tree and have no other
 * way to ask "is there a session" before a route commits to rendering.
 */
export const authAdapter: AuthAdapter = new OidcAuthAdapter()
