import { captureWorkspaceSwitch, verifyWorkspaceSwitch } from './workspaceSwitchIntent'
import { useWorkspaceDestinations } from './useWorkspaceDestinations'
import { WorkspaceDiscoveryContext } from './workspaceDiscovery'
import { switchWorkspaceDestination } from './workspaceDestinations'
import { holdTelemetryForWorkspacePolicy } from '../analytics/telemetry/consent'
import { isConfiguredEuTelemetry, isWorkspaceTelemetryAllowed } from '../analytics/telemetry/policy'
import { fetchFirstTenant } from '../features/status/queries'
import { organisationTenantQueryKey } from './queryKeys'
import { deferTelemetryScopeBinding } from '../analytics/telemetry/scopeBinding'
import { announcedTitleKey, contentTitleKey, formatDocumentTitle } from './contentTitle'
// The `/$org` layout route: the auth guard, the slug → organisation
// resolution `GET /me` does once (ADR-0005 consequence — the browser URL
// keeps the slug, never the id), and the sidebar shell every area route
// renders inside. Every `src/features/<area>/routes.ts` attaches here rather
// than to `rootRoute` directly.

import {
  Navigate,
  Outlet,
  createRoute,
  notFound,
  redirect,
  useRouter,
  useRouterState,
} from '@tanstack/react-router'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { ToastProvider } from '../ui/Toast/Toast'
import { trackOrganisationSwitched } from './analytics'
import type { components } from '../api/schema'
import { isOrganisationSlug } from '../api/organisationSlug'
import { useAuth, useAuthLifetime } from '../auth/AuthProvider'
import { notifyOrganisationCleanup } from '../auth/localSession'
import { EspaceDraftProvider } from '../features/espace/EspaceDraftProvider'
import { homeserverSlugFor } from '../features/espace/homeserver'
import { cachedTenantSlug } from '../features/workspace/queries'
import type { AuthIdentity } from '../auth/AuthAdapter'
import { authAdapter } from '../auth/oidc'
import { rememberReturnTo } from '../auth/return-to'
import { beforeSignIn } from '../auth/beforeSignIn'
import { isOrderStepChange } from '../features/order/stepChange'
import { isMfaEnrolledLocally } from '../features/security/mfaState'
import { isCurrentIdentityMfaEnrolled } from './currentIdentity'
import { demoOrganisationMark } from './demoBranding'
import { NotFoundOrganisation } from './NotFoundOrganisation'
import { clearReauthenticationFromError } from './reauthenticationMarker'
import { RouteError } from './RouteError'
import { RouteFocus } from './RouteFocus'
import { loadCurrentUser } from './currentUser'
import {
  forgetSharedRealmSlug,
  isKnownSharedRealmSlug,
  isPublicCommunityMember,
  isSharedRealmFreemiumMember,
  rememberSharedRealmSlug,
  sessionCoversOrganisation,
} from './communityAccess'
import { useShownPathname } from './lazyRouteWait'
import { SessionLoading } from './SessionLoading'
import { rootRoute } from './root-route'
import { surfaceOf } from './railModules'
import { SessionExpiryDialog } from './SessionExpiryDialog'
import { Shell } from './Shell'
import { ORGANISATION_PENDING_MIN_MS, ORGANISATION_PENDING_MS } from './pendingTiming'

type Me = components['schemas']['Me']
type Membership = Me['organisations'][number]

export function concealsProtectedSurface(state: {
  authorityMismatch?: boolean
  sameGeneration: boolean
  hasUsableToken: boolean
}): boolean {
  return !(state.sameGeneration && state.hasUsableToken)
}

function holdExpiredRoute(signal: AbortSignal): Promise<never> {
  return new Promise((_, reject) => {
    const abort = () =>
      reject(signal.reason ?? new DOMException('Route reload superseded.', 'AbortError'))
    if (signal.aborted) abort()
    else signal.addEventListener('abort', abort, { once: true })
  })
}

function isCoveredSession(org: string): boolean {
  return (
    authAdapter.getAccessToken() !== undefined &&
    sessionCoversOrganisation(
      authAdapter.getUser()?.realm,
      org,
      import.meta.env.VITE_AUTH_MODE === 'oidc',
      isKnownSharedRealmSlug(org)
    )
  )
}

let expiredNavigation:
  | {
      readonly org: string
      readonly href: string
      readonly generation: number
      readonly credentialGeneration: number
    }
  | undefined

export const orgRoute = createRoute({
  getParentRoute: () => rootRoute,
  path: '$org',
  pendingComponent: SessionLoading,
  // A layout that resolves within `ORGANISATION_PENDING_MS` paints no loading screen at all, and
  // one that does paint it keeps it long enough to be read rather than blink.
  pendingMs: ORGANISATION_PENDING_MS,
  pendingMinMs: ORGANISATION_PENDING_MIN_MS,
  // Runs before the loader, so an unauthenticated visit never issues the
  // `/me` request at all. A deep link names an organisation, whose issuer
  // must be discovered before sign-in: shared-realm workspaces do not use
  // their URL slug as their realm.
  beforeLoad: async ({ params, location, matches, routeId, cause, preload, abortController }) => {
    // Speculation must not change authentication state, hints, or the return destination, nor park
    // a preload promise that a subsequent click navigation would wait behind.
    if (preload) {
      if (
        authAdapter.getAccessToken() === undefined ||
        !sessionCoversOrganisation(
          authAdapter.getUser()?.realm,
          params.org,
          import.meta.env.VITE_AUTH_MODE === 'oidc',
          isKnownSharedRealmSlug(params.org)
        )
      ) {
        throw new DOMException('Unauthenticated preload skipped.', 'AbortError')
      }
      return { holdExpiredRoute: false }
    }
    captureWorkspaceSwitch(location.href)
    const session = authAdapter.getSnapshot()
    const retained = matches.some(
      (match) => match.routeId === routeId && match.status === 'success'
    )
    const retainedBranch = matches.every((match) => match.cause === 'stay')
    const navigation = expiredNavigation
    expiredNavigation = undefined
    const resumingExpiredNavigation =
      navigation !== undefined &&
      navigation.org === params.org &&
      navigation.href === location.href &&
      navigation.generation === session.generation &&
      navigation.credentialGeneration === session.credentialGeneration
    // Only a wholly retained successful branch proves that the same mounted
    // screen still owns the expiry dialog. A cached match can re-enter after
    // navigating away, and Browser Back can retain this parent while entering
    // another leaf; neither may park without a reconnect path.
    if (
      cause === 'stay' &&
      retained &&
      retainedBranch &&
      !resumingExpiredNavigation &&
      session.status === 'ready' &&
      sessionCoversOrganisation(
        session.user?.realm,
        params.org,
        import.meta.env.VITE_AUTH_MODE === 'oidc',
        isKnownSharedRealmSlug(params.org)
      ) &&
      authAdapter.getAccessToken() === undefined
    )
      return { holdExpiredRoute: true }
    // A Browser Back/Forward transition keeps this parent match (`stay`) but
    // enters a different leaf. Save while the old screen is still mounted,
    // then let the ordinary guard reauthenticate for the target location.
    // Cold entries and cached re-entries use `enter` for this parent and have
    // no mounted form authority to save.
    if (
      cause === 'stay' &&
      retained &&
      !resumingExpiredNavigation &&
      session.status === 'ready' &&
      sessionCoversOrganisation(
        session.user?.realm,
        params.org,
        import.meta.env.VITE_AUTH_MODE === 'oidc',
        isKnownSharedRealmSlug(params.org)
      ) &&
      authAdapter.getAccessToken() === undefined
    )
      beforeSignIn()
    // Tenant organisations require their own issuer. The shared community and
    // shared-realm PME workspaces are verified by Core in `GET /me`.
    const restored = await authAdapter.restoreSession()
    // Capture generation AFTER `restoreSession()`, which publishes a new pending generation while
    // attempting silent SSO restoration when a realm hint exists in `sessionStorage`.
    const activeGeneration = authAdapter.getSnapshot().generation
    const canCommit = () =>
      !abortController?.signal.aborted && authAdapter.getSnapshot().generation === activeGeneration
    const assertCurrent = () => {
      if (!canCommit())
        throw (
          abortController?.signal.reason ?? new DOMException('Navigation superseded.', 'AbortError')
        )
    }
    assertCurrent()
    const currentRealm = authAdapter.getUser()?.realm
    if (
      restored &&
      authAdapter.getAccessToken() !== undefined &&
      currentRealm === 'community' &&
      params.org !== 'community' &&
      !isKnownSharedRealmSlug(params.org)
    ) {
      try {
        const { me } = await loadCurrentUser()
        if (canCommit()) {
          for (const entry of me.organisations) {
            if (entry.shared_realm === true) {
              rememberSharedRealmSlug(entry.organisation.slug)
            }
          }
        }
      } catch {
        // Fall through to normal sign-in when `/me` cannot verify shared-realm membership.
      }
      assertCurrent()
    }
    const needsSignIn =
      !restored ||
      authAdapter.getAccessToken() === undefined ||
      !sessionCoversOrganisation(
        authAdapter.getUser()?.realm,
        params.org,
        import.meta.env.VITE_AUTH_MODE === 'oidc',
        isKnownSharedRealmSlug(params.org)
      )
    if (needsSignIn) {
      assertCurrent()
      if (params.org === 'community' && import.meta.env.VITE_AUTH_MODE === 'oidc') {
        rememberReturnTo(location.href)
        throw redirect({ to: '/login', search: { org: 'community' } })
      }
      if (import.meta.env.VITE_AUTH_MODE === 'oidc') {
        if (!isOrganisationSlug(params.org)) {
          forgetSharedRealmSlug(params.org)
          throw notFound()
        }
        const hadKnownSharedHint = isKnownSharedRealmSlug(params.org)
        const { discoverSignInRealm } = await import('../auth/discoverSignInRealm')
        assertCurrent()
        const resolution = await discoverSignInRealm(params.org, canCommit)
        assertCurrent()
        if (resolution.kind === 'not-found') throw notFound()
        if (isCoveredSession(params.org)) return { holdExpiredRoute: false }
        rememberReturnTo(location.href)
        if (resolution.kind === 'login-fallback') {
          if (hadKnownSharedHint) {
            await authAdapter.signIn('community')
            return { holdExpiredRoute: !isCoveredSession(params.org) }
          }
          throw redirect({ to: '/login', search: { org: params.org } })
        }
        await authAdapter.signIn(resolution.realm)
        return { holdExpiredRoute: !isCoveredSession(params.org) }
      }
      rememberReturnTo(location.href)
      await authAdapter.signIn(isKnownSharedRealmSlug(params.org) ? 'community' : params.org)
    }
    return { holdExpiredRoute: false }
  },
  loader: async ({
    params,
    location,
    context,
    preload,
    abortController,
  }): Promise<{
    me: Me
    membership: Membership
    meGeneration: number
    meCredentialGeneration: number
  }> => {
    // An invalidation can race the expiry/refusal notification. Keep the
    // already-mounted layout and its modal/draft boundary instead of letting
    // the real current-user loader turn the expected missing credential into
    // a route error. A later usable credential makes OrgLayout invalidate
    // again; that replacement load is the only one allowed to issue `/me`.
    if (context.holdExpiredRoute) await holdExpiredRoute(abortController.signal)
    const {
      me,
      generation: meGeneration,
      credentialGeneration: meCredentialGeneration,
    } = await loadCurrentUser()
    const current = authAdapter.getSnapshot()
    if (
      abortController.signal.aborted ||
      current.status !== 'ready' ||
      current.generation !== meGeneration ||
      current.credentialGeneration !== meCredentialGeneration ||
      authAdapter.getAccessToken() === undefined
    )
      throw new DOMException('Session ended.', 'AbortError')
    // The session works: a later 401 is a new expiry, not a failed return
    // from the error screen's sign-in round trip.
    if (!preload) clearReauthenticationFromError()
    const membership = me.organisations.find((entry) => entry.organisation.slug === params.org)
    // Unknown slug → the not-found screen, not a thrown error (§3): a stale
    // bookmark or a mistyped URL is not the same failure as the Core API
    // being unreachable.
    if (membership === undefined) {
      if (preload) throw new DOMException('Speculative preload requires sign-in.', 'AbortError')
      forgetSharedRealmSlug(params.org)
      if (
        import.meta.env.VITE_AUTH_MODE === 'oidc' &&
        current.user?.realm === 'community' &&
        params.org !== 'community' &&
        isOrganisationSlug(params.org)
      ) {
        const canCommit = () =>
          !abortController.signal.aborted &&
          current.generation === authAdapter.getSnapshot().generation
        const { discoverSignInRealm } = await import('../auth/discoverSignInRealm')
        const resolution = await discoverSignInRealm(params.org, canCommit)
        if (canCommit() && resolution.kind === 'resolved' && resolution.realm === params.org) {
          rememberReturnTo(location.href)
          await authAdapter.signIn(params.org)
          if (isCoveredSession(params.org)) {
            throw redirect({ href: location.href, replace: true })
          }
          await holdExpiredRoute(abortController.signal)
        }
      }
    }
    const coveredByMembership = sessionCoversOrganisation(
      current.user?.realm,
      params.org,
      import.meta.env.VITE_AUTH_MODE === 'oidc',
      membership?.shared_realm === true
    )
    const targetRealm = membership?.shared_realm === true ? 'community' : params.org
    if (!coveredByMembership) {
      if (preload) throw new DOMException('Speculative preload requires sign-in.', 'AbortError')
      if (membership === undefined) throw notFound()
      if (membership.shared_realm === true) {
        rememberSharedRealmSlug(membership.organisation.slug)
      } else {
        forgetSharedRealmSlug(membership.organisation.slug)
      }
      if (import.meta.env.VITE_AUTH_MODE === 'oidc' && targetRealm !== current.user?.realm) {
        rememberReturnTo(location.href)
        await authAdapter.signIn(targetRealm)
        if (isCoveredSession(params.org)) {
          throw redirect({ href: location.href, replace: true })
        }
        await holdExpiredRoute(abortController.signal)
      }
      throw notFound()
    }
    if (!preload && membership !== undefined) {
      if (membership.shared_realm === true) {
        rememberSharedRealmSlug(membership.organisation.slug)
      } else {
        forgetSharedRealmSlug(membership.organisation.slug)
      }
    }
    if (!verifyWorkspaceSwitch(params.org, me.organisations, preload)) {
      // Retain the binding through interactive sign-in and verify the callback's final session.
      rememberReturnTo(`/${params.org}/workspace`)
      await authAdapter.signIn(targetRealm, { prompt: 'login' })
      throw redirect({ href: `/${params.org}/workspace`, replace: true })
    }
    if (membership === undefined) throw notFound()
    return { me, membership, meGeneration, meCredentialGeneration }
  },
  notFoundComponent: NotFoundOrganisation,
  // `GET /me` failing is a whole-page failure (§5 `shell` Error row): there
  // is no identity to draw the shell with, so the error screen replaces it.
  errorComponent: RouteError,
  component: AuthenticatedOrgLayout,
})

function AuthenticatedOrgLayout() {
  const auth = useAuth()
  if (auth.status === 'pending') return <SessionLoading />
  return auth.isAuthenticated ? <OrgLayout /> : <Navigate to="/login" replace />
}

/** `security/mfa`'s own path, computed rather than hard-coded twice: the
 * guard below and `securityMfaRoute` (`src/features/security/routes.tsx`)
 * must agree on where "already there" means, and a route object is the one
 * place that segment is spelled once. */
function mfaEnrolPath(org: string): string {
  return `/${org}/security/mfa`
}

/** The active Core identity must report enrollment before console navigation.
 * Only the explicit mock/MSW build can also accept local demonstration state. */
function useMfaGuard(
  me: Me,
  identity: AuthIdentity | undefined,
  organisationSlug: string
): boolean {
  return (
    isPublicCommunityMember(me, identity, organisationSlug) ||
    isSharedRealmFreemiumMember(me, identity, organisationSlug) ||
    isCurrentIdentityMfaEnrolled(me, identity, organisationSlug) ||
    isMfaEnrolledLocally()
  )
}

function ToastProviderWithCopy({ children }: { children: ReactNode }) {
  const { t } = useTranslation()
  return (
    <ToastProvider
      label={t('console.common.a11y-notification')}
      viewportLabel={t('console.common.a11y-notifications-region')}
      closeLabel={t('console.common.action-close')}
    >
      {children}
    </ToastProvider>
  )
}

function OrgLayout() {
  const { me, membership, meGeneration, meCredentialGeneration } = orgRoute.useLoaderData()
  const client = useQueryClient()
  const activeOrganisationId = membership.organisation.id
  useEffect(() => {
    return () => {
      notifyOrganisationCleanup(activeOrganisationId)
    }
  }, [activeOrganisationId])
  const tenantSlugFor = useCallback(
    (organisationId: string) => {
      const targetMembership = me.organisations.find(
        (entry) => entry.organisation.id === organisationId
      )
      return homeserverSlugFor({
        tenantSlug: cachedTenantSlug(client, organisationId),
        sharedRealm: targetMembership?.shared_realm,
        organisationRealm: targetMembership?.organisation.realm,
      })
    },
    [client, me.organisations]
  )
  return (
    <ToastProviderWithCopy>
      <EspaceDraftProvider
        tenantSlugFor={tenantSlugFor}
        org={membership.organisation.slug}
        sharedRealm={membership.shared_realm}
        organisationRealm={membership.organisation.realm}
        organisationId={membership.organisation.id}
        ownerId={me.id}
        membershipId={membership.membership_id}
        meGeneration={meGeneration}
        meCredentialGeneration={meCredentialGeneration}
      >
        <OrgLayoutContent />
      </EspaceDraftProvider>
    </ToastProviderWithCopy>
  )
}

function OrgLayoutContent() {
  const queryClient = useQueryClient()
  const { me, membership, meGeneration, meCredentialGeneration } = orgRoute.useLoaderData()
  const { org } = orgRoute.useParams()
  const { t } = useTranslation()
  const auth = useAuth()
  const lifetime = useAuthLifetime()
  const router = useRouter()
  const invalidatedAuthority = useRef<string | undefined>(undefined)
  const pathname = useRouterState({ select: (state) => state.location.pathname })
  // What is drawn around the page — the header's title, the surface's layout — describes the
  // page that is on screen. That is the address the router is going to, except while the
  // navigation waits for the next area's file to be fetched, when the page on screen is still
  // the one being left (`./lazyRouteWait.ts`): title and content then change together.
  const shownPathname = useShownPathname()
  // The title the content header shows, and the one a route change announces
  // (§10, `RouteFocus`): the same, except in the order flow. The announcement is made once the
  // router has settled, when the address and the page on screen are one again.
  const titleKey = contentTitleKey(shownPathname, membership.role)
  const shownTitle = t(announcedTitleKey(shownPathname, membership.role))
  const announcedTitle = t(announcedTitleKey(pathname, membership.role))
  const appTitle = t('console.common.app-title')
  const surface = surfaceOf(shownPathname)

  // Keep the browser tab title synchronized with the active console route while leaving Espace's
  // `useTabTitle` in exclusive charge of unread counts on the workspace surface.
  useEffect(() => {
    if (surface === 'workspace') return
    const next = formatDocumentTitle(shownTitle, appTitle)
    document.title = next
    return () => {
      if (document.title === next) {
        document.title = appTitle
      }
    }
  }, [surface, shownTitle, appTitle])
  const authorityMismatch =
    auth.generation !== meGeneration || auth.credentialGeneration !== meCredentialGeneration
  const hasUsableToken = auth.status === 'ready' && lifetime.hasUsableCredential()
  const [discoveryRequested, setDiscoveryRequested] = useState(false)
  const requestDiscovery = useCallback(() => setDiscoveryRequested(true), [])
  const destinations = useWorkspaceDestinations(
    me,
    auth,
    discoveryRequested && hasUsableToken && !authorityMismatch
  )
  const concealed = concealsProtectedSurface({
    authorityMismatch,
    sameGeneration: auth.generation === meGeneration,
    hasUsableToken,
  })
  const mfaEnrolled = useMfaGuard(me, auth.user?.identity, org)
  const onMfaScreen = pathname === mfaEnrolPath(org)
  // Resolve hosting policy on every org route, including direct home/status/appearance entries.
  useQuery({
    queryKey: organisationTenantQueryKey(membership.organisation.id),
    queryFn: () => fetchFirstTenant(membership.organisation.id),
    enabled:
      hasUsableToken &&
      !authorityMismatch &&
      isConfiguredEuTelemetry(import.meta.env.VITE_POSTHOG_KEY, import.meta.env.VITE_POSTHOG_HOST),
  })
  useLayoutEffect(() => {
    if (
      !isConfiguredEuTelemetry(import.meta.env.VITE_POSTHOG_KEY, import.meta.env.VITE_POSTHOG_HOST)
    )
      return
    let release: (() => void) | undefined
    const update = () => {
      type Policy = {
        hostingMode?: string
        hosting_mode?: components['schemas']['Tenant']['hosting_mode']
        telemetryEnabled?: boolean
        telemetry_enabled?: boolean
      }
      const memberPolicy = membership as Membership & Policy
      const tenants = ['organisation-tenant', 'workspace-tenant'].map((key) =>
        queryClient.getQueryData<Policy | null>([key, membership.organisation.id])
      )
      const resolved = tenants.some((tenant) => tenant !== undefined)
      const allowed =
        resolved &&
        (memberPolicy.telemetryEnabled ?? memberPolicy.telemetry_enabled) !== false &&
        tenants
          .filter((tenant) => tenant !== undefined)
          .every((tenant) =>
            isWorkspaceTelemetryAllowed({
              planTier: membership.plan_tier,
              hostingMode:
                tenant?.hosting_mode === 'dedicated'
                  ? 'cloud-dedicated'
                  : (tenant?.hostingMode ?? tenant?.hosting_mode),
              telemetryEnabled:
                tenant?.telemetryEnabled ??
                tenant?.telemetry_enabled ??
                memberPolicy.telemetryEnabled ??
                memberPolicy.telemetry_enabled,
            })
          )
      if (!allowed && !release) release = holdTelemetryForWorkspacePolicy()
      else if (allowed && release) {
        release()
        release = undefined
      }
    }
    update()
    // Apply denials synchronously when either tenant cache changes, before screen effects fire.
    const unsubscribe = queryClient.getQueryCache().subscribe(update)
    return () => {
      unsubscribe()
      release?.()
    }
  }, [membership, queryClient])
  useLayoutEffect(() => {
    if (
      !isConfiguredEuTelemetry(import.meta.env.VITE_POSTHOG_KEY, import.meta.env.VITE_POSTHOG_HOST)
    )
      return
    if (authorityMismatch || !hasUsableToken) return
    return deferTelemetryScopeBinding(
      { person: me.id, workspace: membership.organisation.id, slug: org },
      lifetime
    )
  }, [authorityMismatch, hasUsableToken, lifetime, me.id, membership.organisation.id, org])

  useEffect(() => {
    const unsubscribe = router.subscribe('onBeforeNavigate', (event) => {
      expiredNavigation = undefined
      if (!event.pathChanged) return
      const orgPath = `/${encodeURIComponent(org)}`
      if (
        event.toLocation.pathname !== orgPath &&
        !event.toLocation.pathname.startsWith(`${orgPath}/`)
      )
        return
      const current = authAdapter.getSnapshot()
      if (
        current.status !== 'ready' ||
        !sessionCoversOrganisation(
          current.user?.realm,
          org,
          import.meta.env.VITE_AUTH_MODE === 'oidc',
          isKnownSharedRealmSlug(org)
        ) ||
        authAdapter.getAccessToken() !== undefined
      )
        return
      // Browser Back/Forward is an explicit navigation, just like the
      // reconnect action: stash the still-mounted screen synchronously and
      // return to the requested target after the full sign-in round trip.
      beforeSignIn()
      rememberReturnTo(event.toLocation.href)
      expiredNavigation = {
        org,
        href: event.toLocation.href,
        generation: current.generation,
        credentialGeneration: current.credentialGeneration,
      }
    })
    return () => {
      expiredNavigation = undefined
      unsubscribe()
    }
  }, [org, router])

  useEffect(() => {
    if (!authorityMismatch && !mfaEnrolled && !onMfaScreen) {
      void router.navigate({ to: '/$org/security/mfa', params: { org } })
    }
  }, [authorityMismatch, mfaEnrolled, onMfaScreen, org, router])

  useEffect(() => {
    if (!authorityMismatch) {
      invalidatedAuthority.current = undefined
      return
    }
    if (!hasUsableToken) return
    const authority = `${meGeneration}:${meCredentialGeneration}->${auth.generation}:${auth.credentialGeneration}`
    if (invalidatedAuthority.current === authority) return
    invalidatedAuthority.current = authority
    void router.invalidate()
  }, [
    auth.credentialGeneration,
    auth.generation,
    authorityMismatch,
    hasUsableToken,
    meCredentialGeneration,
    meGeneration,
    router,
  ])

  // §4.6: "the console keeps the destination area (`/other-org/status` if
  // the user was on `/acme-sa/status`, else `/other-org/home`)" — the segment
  // right after the slug, or `home` for the bare `/{org}` path a switch
  // should never actually land on but a safe fallback all the same.
  function switchOrganisation(slug: string) {
    const target = destinations.find((entry) => entry.slug === slug)
    if (!target || slug === org) return
    if (
      switchWorkspaceDestination(target, {
        organisationId: membership.organisation.id,
        realm: auth.user?.realm,
        pathname,
        navigate: (href) => {
          void router.navigate({ href })
        },
      })
    )
      trackOrganisationSwitched(destinations.length)
  }

  // `SessionExpiryDialog` (§4.7) is mounted regardless of the branch below:
  // a session can expire whether or not a factor is enrolled yet, and the
  // guide renders no `Shell` for the dialog to otherwise live inside of.
  // `RouteFocus` (§10) likewise, and with the same key in both branches, so it
  // is one component across them: leaving the guide for the shell is a route
  // change like any other. It is told when no page is drawn because the guard
  // above is redirecting: the guide is then where the person arrives, not a
  // page they navigated to.
  if (!mfaEnrolled) {
    // No `Shell`: the wireframe carries no sidebar, and a person "cannot
    // navigate away until a factor is enrolled" is simplest to guarantee by
    // giving them nothing to navigate away WITH. Renders nothing for the one
    // tick before the redirect above commits, rather than the wrong area's
    // content flashing first.
    //
    // The page's one `main`, its full height and its gutter are drawn here,
    // not by the guide: an enrolled person can still open the guide's URL,
    // inside `Shell`, whose `main` already holds it — a guide with its own
    // `main` put one landmark inside the other there, and its own
    // `min-h-screen` added a screen of empty scroll under the shell's bars.
    return (
      <>
        {concealed ? <SessionExpiryDialog /> : null}
        <div
          className={concealed ? undefined : 'contents'}
          data-ph-no-capture
          hidden={concealed}
          aria-hidden={concealed || undefined}
        >
          {concealed ? null : <SessionExpiryDialog />}
          <main className="flex min-h-screen min-w-0 flex-col overflow-x-auto p-6 narrow:p-4">
            {onMfaScreen ? <Outlet /> : null}
          </main>
          <RouteFocus
            key="route-focus"
            title={announcedTitle}
            announcedByScreen={isOrderStepChange}
            redirecting={!onMfaScreen}
          />
        </div>
        {concealed && hasUsableToken ? <SessionLoading /> : null}
      </>
    )
  }

  const memberships = destinations.map((entry) => ({
    slug: entry.slug,
    name: entry.name,
    hostingMode: entry.hostingMode,
    current: entry.slug === org,
  }))

  // `undefined` in every build a customer loads: no field of the Core
  // contract carries an organisation's branding, and only the demo seed ever
  // fills this registry (`src/app/demoBranding.ts`). Read here rather than
  // inside the sidebar so the one place the console pretends to know a
  // tenant's mark is the one place that already resolves the tenant.
  const organisationMark = demoOrganisationMark(membership.organisation.slug)

  // Keep drafts mounted; revalidate same-session renewals in place and conceal when session
  // generation changes or usable credentials end.
  return (
    <>
      {concealed ? <SessionExpiryDialog /> : null}
      <div
        className={concealed ? undefined : 'contents'}
        data-ph-no-capture
        hidden={concealed}
        aria-hidden={concealed || undefined}
      >
        <WorkspaceDiscoveryContext.Provider value={requestDiscovery}>
          <Shell
            sessionExpiry={concealed ? undefined : <SessionExpiryDialog />}
            org={org}
            organisationId={membership.organisation.id}
            personId={me.id}
            membershipId={membership.membership_id}
            organisation={{
              name: membership.organisation.name,
              slug: membership.organisation.slug,
            }}
            {...(organisationMark === undefined ? {} : { organisationMark })}
            memberships={memberships}
            onSwitchOrganisation={switchOrganisation}
            staff={me.staff}
            role={membership.role}
            contentTitleKey={titleKey}
            surface={surface}
            user={{
              displayName: me.display_name ?? me.email,
              // The catalogue only names two roles in the customer's own words
              // (console.shell.account.status-role-*): owner and admin both read
              // as "Administratrice / Administrateur" — the distinction between
              // them is a billing/ownership concern, not one this menu shows.
              role:
                membership.role === 'org_owner' || membership.role === 'org_admin'
                  ? 'org_admin'
                  : 'member',
            }}
            onSignOut={() => void auth.signOut().catch(() => {})}
            onOpenAccountPlace={(to) => void router.navigate({ to, params: { org } })}
          >
            <Outlet />
          </Shell>
        </WorkspaceDiscoveryContext.Provider>
        <RouteFocus
          key="route-focus"
          title={announcedTitle}
          announcedByScreen={isOrderStepChange}
        />
      </div>
      {concealed && hasUsableToken ? <SessionLoading /> : null}
    </>
  )
}
