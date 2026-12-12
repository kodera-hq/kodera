// `useAutoOpenEspace` on its own: what it says of a start still to come, which the screen draws as
// « Ouverture de vos messages… ».

import { renderHook } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { useAutoOpenEspace } from './OpenEspace'

const AUTO_OPEN_KEY = 'kodera.espace.auto-open.v1'

afterEach(() => {
  sessionStorage.removeItem(AUTO_OPEN_KEY)
  vi.restoreAllMocks()
})

function entry() {
  return { opening: false, problem: undefined, open: vi.fn(async () => {}) }
}

it('says no start is coming, and starts none, where the way in is not offered', () => {
  const espace = entry()
  const { result } = renderHook(() => useAutoOpenEspace(espace, false))
  expect(result.current).toBe(false)
  expect(espace.open).not.toHaveBeenCalled()
})

it('says a start is coming from the first draw where it is offered and due', () => {
  const espace = entry()
  const seen: boolean[] = []
  renderHook(() => {
    const starting = useAutoOpenEspace(espace, true, '/acme-sa/workspace/welcome')
    seen.push(starting)
    return starting
  })
  expect(seen[0]).toBe(true)
  expect(espace.open).toHaveBeenCalledWith({
    replace: true,
    returnTo: '/acme-sa/workspace/welcome',
  })
})

it('keeps automatic opening disabled on a bundled desktop mount', async () => {
  const desktop = await import('../../auth/desktopOidc')
  vi.spyOn(desktop, 'isDesktopBundledOrigin').mockReturnValue(true)
  const espace = entry()
  const { result, rerender } = renderHook(() => useAutoOpenEspace(espace, true))
  expect(result.current).toBe(false)
  rerender()
  expect(espace.open).not.toHaveBeenCalled()
  expect(sessionStorage.getItem(AUTO_OPEN_KEY)).toBeNull()
})

it.each([false, true])(
  'opens messages only after the desktop click with an advertised address: %s',
  async (advertised) => {
    const { act, fireEvent, render, screen, waitFor } = await import('@testing-library/react')
    const { OpenEspaceButton, useOpenEspace } = await import('./OpenEspace')
    const desktop = await import('../../auth/desktopOidc')
    const matrix = await import('../../auth/matrix')
    const matrixDesktop = await import('../../auth/matrixDesktop')
    const homeserver = await import('../espace/homeserver')
    const config = await import('../../config')
    const { authAdapter } = await import('../../auth/oidc')
    vi.spyOn(desktop, 'isDesktopBundledOrigin').mockReturnValue(true)
    vi.spyOn(config, 'matrixDomain').mockReturnValue('kodera.io')
    vi.spyOn(homeserver, 'resolveHomeserver').mockResolvedValue({
      baseUrl: 'https://community.kodera.io',
      serverName: 'community.kodera.io',
    })
    vi.spyOn(authAdapter, 'getSnapshot').mockReturnValue({
      status: 'ready',
      generation: 1,
      credentialGeneration: 1,
      user: {
        realm: 'community',
        identity: { issuer: 'https://auth.kodera.io/realms/community', subject: 'member' },
      },
    })
    const signin = vi.spyOn(matrixDesktop, 'signInToMatrixDesktop').mockResolvedValue({
      returnTo: '/',
      session: {
        baseUrl: 'https://community.kodera.io',
        userId: '@member:community.kodera.io',
        deviceId: 'device',
        accessToken: 'access',
        refreshToken: 'refresh',
        refresh: vi.fn(),
      },
    })
    const browserSignin = vi.spyOn(matrix, 'beginMatrixSignIn')
    function DesktopEntry() {
      const current = useOpenEspace(
        'community',
        advertised ? 'https://community.kodera.io/_kodera/matrix/session' : undefined
      )
      const automatic = useAutoOpenEspace(current, true)
      return <OpenEspaceButton entry={current} opening={automatic || current.opening} />
    }
    const before = window.location.href
    render(<DesktopEntry />)
    expect(signin).not.toHaveBeenCalled()
    await act(async () => {
      fireEvent.click(screen.getByRole('button'))
    })
    await waitFor(() =>
      expect(signin).toHaveBeenCalledWith(
        'https://community.kodera.io',
        expect.any(String),
        'member',
        ...(advertised
          ? [
              {
                issuer: 'https://auth.kodera.io/realms/community',
                serverName: 'community.kodera.io',
                matrixSessionExchangeUrl: 'https://community.kodera.io/_kodera/matrix/session',
              },
              expect.any(Function),
            ]
          : [undefined, undefined, 'https://auth.kodera.io/realms/community'])
      )
    )
    expect(browserSignin).not.toHaveBeenCalled()
    expect(window.location.href).toBe(before)
    expect(screen.getByRole('button')).not.toBeDisabled()
  }
)

it.each(['matrix_realm_sign_in_required', 'matrix_unauthenticated'])(
  'the messages action recovers only a removed realm grant: %s',
  async (problem) => {
    const { act } = await import('@testing-library/react')
    const { useOpenEspace } = await import('./OpenEspace')
    const desktop = await import('../../auth/desktopOidc')
    const desktopMatrixExchange = await import('../../auth/desktopMatrixExchange')
    const matrixDesktop = await import('../../auth/matrixDesktop')
    const homeserver = await import('../espace/homeserver')
    const config = await import('../../config')
    const { authAdapter } = await import('../../auth/oidc')
    vi.spyOn(desktop, 'isDesktopBundledOrigin').mockReturnValue(true)
    vi.spyOn(config, 'matrixDomain').mockReturnValue('kodera.io')
    const discovery = vi
      .spyOn(homeserver, 'resolveHomeserver')
      .mockRejectedValue(new Error('unreachable'))
    vi.spyOn(authAdapter, 'getSnapshot').mockReturnValue({
      status: 'ready',
      generation: 1,
      credentialGeneration: 1,
      user: {
        realm: 'community',
        identity: { issuer: 'https://auth.kodera.io/realms/community', subject: 'member' },
      },
    })
    const signIn = vi.spyOn(authAdapter, 'signIn').mockResolvedValue()
    const signOut = vi.spyOn(authAdapter, 'signOut').mockResolvedValue()
    const native = vi
      .spyOn(matrixDesktop, 'signInToMatrixDesktop')
      .mockRejectedValue(
        new desktopMatrixExchange.DesktopMatrixExchangeRefused(
          problem as 'matrix_realm_sign_in_required' | 'matrix_unauthenticated'
        )
      )
    const { result } = renderHook(() =>
      useOpenEspace('community', 'https://community.kodera.io/_kodera/matrix/session')
    )
    await act(async () => {
      await result.current.open()
    })
    expect(native).toHaveBeenCalledOnce()
    expect(discovery).not.toHaveBeenCalled()
    expect(signIn).toHaveBeenCalledTimes(problem === 'matrix_realm_sign_in_required' ? 1 : 0)
    expect(signOut).not.toHaveBeenCalled()
  }
)

it('publishes the latest Core address including withdrawal while mounted', async () => {
  const { useOpenEspace } = await import('./OpenEspace')
  const matrixDesktop = await import('../../auth/matrixDesktop')
  const config = await import('../../config')
  const { authAdapter } = await import('../../auth/oidc')
  vi.spyOn(config, 'matrixDomain').mockReturnValue('kodera.io')
  vi.spyOn(authAdapter, 'getSnapshot').mockReturnValue({
    status: 'ready',
    generation: 1,
    credentialGeneration: 1,
    user: {
      realm: 'community',
      identity: { issuer: 'https://auth.kodera.io/realms/community', subject: 'member' },
    },
  })
  const update = vi.spyOn(matrixDesktop, 'updateDesktopMatrixExchangeTarget')
  const { rerender } = renderHook(
    ({ url }: { url: string | null }) => useOpenEspace('community', url),
    { initialProps: { url: 'https://community.kodera.io/_kodera/matrix/session' as string | null } }
  )
  expect(update).toHaveBeenLastCalledWith(
    'community.kodera.io',
    expect.objectContaining({
      matrixSessionExchangeUrl: 'https://community.kodera.io/_kodera/matrix/session',
    })
  )
  rerender({ url: 'https://api.community.kodera.io/_kodera/matrix/session' })
  expect(update).toHaveBeenLastCalledWith(
    'community.kodera.io',
    expect.objectContaining({
      matrixSessionExchangeUrl: 'https://api.community.kodera.io/_kodera/matrix/session',
    })
  )
  rerender({ url: null })
  expect(update).toHaveBeenLastCalledWith('community.kodera.io', undefined)
})
