import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import type { ReactNode } from 'react'
import { act, render, waitFor } from '@testing-library/react'
import {
  createMemoryHistory,
  createRoute,
  createRouter,
  RouterProvider,
} from '@tanstack/react-router'
import { User, UserManager } from 'oidc-client-ts'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import i18n from '@/i18n'
import { AuthProvider } from '../auth/AuthProvider'
import { authAdapter } from '../auth/oidc'
import { useTabTitle } from '../features/espace/useTabTitle'
import type { RoomSummary } from '../features/espace/matrix/store'
import { orgRoute } from './org-route'
import { rootRoute } from './root-route'

vi.mock('./Shell', () => ({
  Shell: (props: { children: ReactNode }) => <main id="main-content">{props.children}</main>,
}))
vi.mock('./SessionExpiryDialog', () => ({
  SessionExpiryDialog: () => null,
}))

const identity = vi.hoisted(() => ({
  generation: 0,
  credentialGeneration: 0,
}))

vi.mock('./currentUser', () => ({
  loadCurrentUser: async () => ({
    generation: identity.generation,
    credentialGeneration: identity.credentialGeneration,
    me: {
      id: '11111111-2222-4333-8444-555555555555',
      email: 'claire@example.test',
      display_name: 'Claire Mercier',
      locale: 'fr',
      staff: false,
      identities: [
        {
          id: '3a7c9e1b-2d4f-4a6b-8c0d-1e2f3a4b5c6d',
          issuer: 'https://id.example.test/realms/acme-sa',
          realm: 'acme-sa',
          subject: 'subject',
          email: 'claire@example.test',
          mfa_enrolled: true,
        },
      ],
      organisations: [
        {
          identity_id: '3a7c9e1b-2d4f-4a6b-8c0d-1e2f3a4b5c6d',
          membership_id: '7c2b1a09-3e4d-4f5a-8b6c-9d0e1f2a3b4c',
          state: 'active',
          role: 'org_owner',
          organisation: {
            id: '6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f',
            slug: 'acme-sa',
            name: 'Acme',
            realm: 'acme-sa',
          },
        },
      ],
    },
  }),
}))

const issuer = 'https://id.example.test/realms/acme-sa'

const UNREAD_ROOMS: readonly RoomSummary[] = [
  {
    roomId: '!general:matrix.acme.kodera.io',
    name: 'general',
    alias: null,
    kind: 'text',
    unread: 3,
    mentions: 0,
    occupancy: null,
  },
]

const workspaceState = vi.hoisted(() => ({ live: true }))

function WorkspaceStub() {
  if (!workspaceState.live) return <h1>Votre espace de travail est en préparation</h1>
  return <LiveWorkspaceStub />
}

function LiveWorkspaceStub() {
  useTabTitle(UNREAD_ROOMS)
  return <h1>Espace</h1>
}

beforeEach(() => {
  document.title = 'Kodera'
  workspaceState.live = true
})

afterEach(async () => {
  await authAdapter.signOut()
  await act(async () => {
    await i18n.changeLanguage('fr')
  })
  vi.unstubAllEnvs()
  identity.generation = 0
  identity.credentialGeneration = 0
})

async function openLayout(initialPath: string) {
  vi.spyOn(window, 'scrollTo').mockImplementation(() => {})
  vi.stubEnv('VITE_KEYCLOAK_URL', 'https://id.example.test')
  vi.stubEnv('VITE_OIDC_CLIENT_ID', 'console')
  sessionStorage.clear()
  vi.spyOn(UserManager.prototype, 'signinRedirect').mockResolvedValue()
  vi.spyOn(UserManager.prototype, 'signinCallback').mockResolvedValueOnce(
    new User({
      access_token: 'subject',
      token_type: 'Bearer',
      expires_at: Math.floor(Date.now() / 1000) + 300,
      profile: { iss: issuer, sub: 'subject', aud: 'console', iat: 0, exp: 9999999999 },
    })
  )
  await authAdapter.signIn('acme-sa')
  await authAdapter.handleCallback()
  const authority = authAdapter.getSnapshot()
  identity.generation = authority.generation
  identity.credentialGeneration = authority.credentialGeneration

  const pages: [path: string, component: () => ReactNode][] = [
    ['home', () => <h1>Accueil</h1>],
    ['people', () => <h1>Personnes</h1>],
    ['security', () => <h1>Sécurité et connexion</h1>],
    ['appearance', () => <h1>Apparence</h1>],
    ['status', () => <h1>Applications</h1>],
    ['workspace', WorkspaceStub],
  ]

  const router = createRouter({
    routeTree: rootRoute.addChildren([
      orgRoute.addChildren(
        pages.map(([path, component]) =>
          createRoute({ getParentRoute: () => orgRoute, path, component })
        )
      ),
    ]),
    history: createMemoryHistory({ initialEntries: [initialPath] }),
  })
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  render(
    <QueryClientProvider client={queryClient}>
      <AuthProvider>
        <RouterProvider router={router} />
      </AuthProvider>
    </QueryClientProvider>
  )
  return router
}

describe('distinct document titles across organisation routes', () => {
  it('sets distinct titles on Home, People, Security, Appearance, Status, and preserves unread counts on Workspace', async () => {
    const router = await openLayout('/acme-sa/home')

    await waitFor(() => expect(document.title).toBe('Accueil — Kodera'))

    await act(async () => {
      await router.navigate({ to: '/$org/people', params: { org: 'acme-sa' } })
    })
    await waitFor(() => expect(document.title).toBe('Personnes — Kodera'))

    await act(async () => {
      await router.navigate({ to: '/$org/security', params: { org: 'acme-sa' } })
    })
    await waitFor(() => expect(document.title).toBe('Sécurité et connexion — Kodera'))

    await act(async () => {
      await router.navigate({ to: '/$org/appearance', params: { org: 'acme-sa' } })
    })
    await waitFor(() => expect(document.title).toBe('Apparence — Kodera'))

    await act(async () => {
      await router.navigate({ to: '/$org/status', params: { org: 'acme-sa' } })
    })
    await waitFor(() => expect(document.title).toBe('Applications — Kodera'))

    // Entering Workspace hands exclusive ownership back to Espace's useTabTitle (with unread counts).
    await act(async () => {
      await router.navigate({ to: '/$org/workspace', params: { org: 'acme-sa' } })
    })
    await waitFor(() => expect(document.title).toBe('(3) Espace — Kodera'))

    // Leaving Workspace back to Home restores the distinct console title cleanly.
    await act(async () => {
      await router.navigate({ to: '/$org/home', params: { org: 'acme-sa' } })
    })
    await waitFor(() => expect(document.title).toBe('Accueil — Kodera'))
  })

  it('updates console document titles when the active language changes', async () => {
    await openLayout('/acme-sa/people')
    await waitFor(() => expect(document.title).toBe('Personnes — Kodera'))

    await act(async () => {
      await i18n.changeLanguage('en')
    })
    await waitFor(() => expect(document.title).toBe('People — Kodera'))
  })

  it('sets a distinct route fallback title on non-live workspace setup/failed screens', async () => {
    workspaceState.live = false
    await openLayout('/acme-sa/workspace')
    await waitFor(() => expect(document.title).toBe('Espace de travail — Kodera'))

    await act(async () => {
      await i18n.changeLanguage('en')
    })
    await waitFor(() => expect(document.title).toBe('Workspace — Kodera'))
  })
})
