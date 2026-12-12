import { afterEach, describe, expect, it, vi } from 'vitest'
import type { MatrixSession } from './matrix'
import {
  beginMatrixSignIn,
  clearMatrixSession,
  completeMatrixSignIn,
  getMatrixSession,
  getMatrixRegistrationStamp,
  subscribeMatrixSession,
  prepareMatrixSessionForSignOut,
  homeserverOrigin,
  MatrixSignInFailed,
  RefreshRefused,
  refreshMatrixToken,
  registerMatrixSession,
  signOutOfMatrix,
  takeMatrixSessionForSignOut,
} from './matrix'

const HS = 'https://matrix.acme-sa.kodera.io'
const CONSOLE = 'https://app.kodera.io'
const CALLBACK = `${CONSOLE}/espace/callback`
const SUB = '0b6c5a3e-7d1f-4c2a-9e8b-1f2d3c4b5a69'
const PENDING = 'kodera.web.espace.signin'
const DEVICE = `kodera.web.espace.device:${HS}`

const json = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })

const login = {
  user_id: `@${SUB}:acme-sa.kodera.io`,
  access_token: 'syt_access',
  refresh_token: 'syr_refresh',
  device_id: 'KODERADEV',
}

/** Starts a sign-in and returns the callback URL Synapse would send back to. */
function started(sessionStorage: Storage = window.sessionStorage, returnTo = '/espace') {
  let target = ''
  beginMatrixSignIn(HS, returnTo, {
    sessionStorage,
    consoleOrigin: CONSOLE,
    navigate: (url) => (target = url),
  })
  const back = new URL(new URL(target).searchParams.get('redirectUrl')!)
  back.searchParams.set('loginToken', 'syl_once')
  return { target, callback: back.href, state: back.searchParams.get('state')! }
}

afterEach(() => {
  clearMatrixSession()
  window.sessionStorage.clear()
  window.localStorage.clear()
})

describe('the homeserver URL', () => {
  afterEach(() => vi.unstubAllEnvs())

  it('refuses plain HTTP even on this machine in a production build', () => {
    vi.stubEnv('DEV', false)
    expect(() => homeserverOrigin('http://127.0.0.1:8008')).toThrow()
    expect(homeserverOrigin(HS)).toBe(HS)
  })

  it('is an https origin, or plain HTTP on this machine only', () => {
    expect(homeserverOrigin(`${HS}/`)).toBe(HS)
    expect(homeserverOrigin('http://127.0.0.1:8008')).toBe('http://127.0.0.1:8008')
    for (const refused of [
      'http://matrix.acme-sa.kodera.io',
      `${HS}/_matrix`,
      `${HS}/?next=x`,
      `${HS}/#x`,
      'https://user:pass@matrix.acme-sa.kodera.io',
      'not a url',
    ]) {
      expect(() => homeserverOrigin(refused), refused).toThrow()
    }
  })
})

describe('starting the sign-in', () => {
  it("sends the page to Synapse's SSO login, with a callback carrying a fresh state", () => {
    const first = started()
    const target = new URL(first.target)
    expect(target.origin + target.pathname).toBe(`${HS}/_matrix/client/v3/login/sso/redirect`)
    expect(first.callback.startsWith(`${CALLBACK}?state=`)).toBe(true)
    expect(first.state).toMatch(/^[0-9a-f]{32}$/)
    expect(JSON.parse(window.sessionStorage.getItem(PENDING)!)).toEqual({
      state: first.state,
      baseUrl: HS,
      returnTo: '/espace',
    })
    expect(started().state).not.toBe(first.state)
  })
})

describe('ending the sign-in', () => {
  it('removes the login token from the address bar before anything else, then signs in', async () => {
    const { callback } = started()
    const order: string[] = []
    const fetch = vi.fn<typeof globalThis.fetch>(async (input, init) => {
      order.push(`fetch ${String(input)}`)
      expect(JSON.parse(String(init!.body))).toEqual({
        type: 'm.login.token',
        token: 'syl_once',
        refresh_token: true,
        initial_device_display_name: 'Kodera',
      })
      return json(200, login)
    })
    const { session, returnTo } = await completeMatrixSignIn(callback, SUB, {
      fetch,
      replaceUrl: (url) => order.push(`replace ${url}`),
    })
    expect(order).toEqual([`replace ${CALLBACK}`, `fetch ${HS}/_matrix/client/v3/login`])
    expect(returnTo).toBe('/espace')
    expect(session).toMatchObject({
      baseUrl: HS,
      userId: login.user_id,
      deviceId: 'KODERADEV',
      accessToken: 'syt_access',
      refreshToken: 'syr_refresh',
    })
    expect(window.localStorage.getItem(DEVICE)).toBe('KODERADEV')
    expect(window.sessionStorage.getItem(PENDING)).toBeNull()
  })

  it('signs in again on the device it remembers', async () => {
    window.localStorage.setItem(DEVICE, 'KODERADEV')
    const { callback } = started()
    const fetch = vi.fn<typeof globalThis.fetch>(async () => json(200, login))
    await completeMatrixSignIn(callback, SUB, { fetch, replaceUrl: () => undefined })
    expect(JSON.parse(String(fetch.mock.calls[0]![1]!.body))).toMatchObject({
      device_id: 'KODERADEV',
    })
  })

  it('refuses a callback whose state is not the one this tab recorded, without a request', async () => {
    const { callback } = started()
    const forged = new URL(callback)
    forged.searchParams.set('state', 'f'.repeat(32))
    const fetch = vi.fn<typeof globalThis.fetch>()
    await expect(
      completeMatrixSignIn(forged.href, SUB, { fetch, replaceUrl: () => undefined })
    ).rejects.toMatchObject({ problem: 'unexpected-callback' })
    expect(fetch).not.toHaveBeenCalled()
    // The recorded round trip is spent either way: a second try cannot reuse it.
    expect(window.sessionStorage.getItem(PENDING)).toBeNull()
  })

  it('refuses a callback when no sign-in was started, or with no login token', async () => {
    const fetch = vi.fn<typeof globalThis.fetch>()
    await expect(
      completeMatrixSignIn(`${CALLBACK}?state=x&loginToken=y`, SUB, { fetch, replaceUrl: () => {} })
    ).rejects.toMatchObject({ problem: 'unexpected-callback' })
    const { callback } = started()
    const tokenless = new URL(callback)
    tokenless.searchParams.delete('loginToken')
    await expect(
      completeMatrixSignIn(tokenless.href, SUB, { fetch, replaceUrl: () => {} })
    ).rejects.toMatchObject({ problem: 'unexpected-callback' })
    expect(fetch).not.toHaveBeenCalled()
  })

  it('leaves the live session alone when « back » opens the spent callback again', async () => {
    const { callback } = started()
    const fetch = vi.fn<typeof globalThis.fetch>(async () => json(200, login))
    const { session } = await completeMatrixSignIn(callback, SUB, { fetch, replaceUrl: () => {} })
    const stop = vi.fn()
    registerMatrixSession(session, stop)
    // The same address, re-mounted from the history: its round trip is spent.
    await expect(
      completeMatrixSignIn(callback, SUB, { fetch, replaceUrl: () => {} })
    ).rejects.toMatchObject({ problem: 'unexpected-callback' })
    expect(getMatrixSession()).toBe(session)
    expect(stop).not.toHaveBeenCalled()
    expect(fetch).toHaveBeenCalledTimes(1)
  })

  it('names the refusal of a login token, and an answer that is not a login', async () => {
    const refused = vi.fn<typeof globalThis.fetch>(async () =>
      json(403, { errcode: 'M_FORBIDDEN' })
    )
    await expect(
      completeMatrixSignIn(started().callback, SUB, { fetch: refused, replaceUrl: () => {} })
    ).rejects.toMatchObject({ problem: 'refused' })
    const broken = vi.fn<typeof globalThis.fetch>(async () => json(200, { user_id: 1 }))
    await expect(
      completeMatrixSignIn(started().callback, SUB, { fetch: broken, replaceUrl: () => {} })
    ).rejects.toMatchObject({ problem: 'unreadable' })
    const failing = vi.fn<typeof globalThis.fetch>(async () => json(500, {}))
    await expect(
      completeMatrixSignIn(started().callback, SUB, { fetch: failing, replaceUrl: () => {} })
    ).rejects.toBeInstanceOf(MatrixSignInFailed)
  })

  it('gives back an access token that never expires, and refuses the sign-in', async () => {
    const calls: [string, RequestInit][] = []
    const fetch = vi.fn<typeof globalThis.fetch>(async (input, init) => {
      calls.push([String(input), init!])
      return String(input).endsWith('/login')
        ? json(200, { ...login, refresh_token: undefined })
        : json(200, {})
    })
    await expect(
      completeMatrixSignIn(started().callback, SUB, { fetch, replaceUrl: () => {} })
    ).rejects.toMatchObject({ problem: 'not-refreshable' })
    expect(calls[1]![0]).toBe(`${HS}/_matrix/client/v3/logout`)
    expect(new Headers(calls[1]![1].headers).get('Authorization')).toBe('Bearer syt_access')
    expect(window.localStorage.getItem(DEVICE)).toBeNull()
  })

  it("refuses someone else's Matrix account, and gives its token back", async () => {
    const calls: string[] = []
    const fetch = vi.fn<typeof globalThis.fetch>(async (input) => {
      calls.push(String(input))
      return String(input).endsWith('/login')
        ? json(200, {
            ...login,
            user_id: '@1a2b3c4d-0000-4000-8000-000000000000:acme-sa.kodera.io',
          })
        : json(200, {})
    })
    await expect(
      completeMatrixSignIn(started().callback, SUB, { fetch, replaceUrl: () => {} })
    ).rejects.toMatchObject({ problem: 'other-person' })
    expect(calls[1]).toBe(`${HS}/_matrix/client/v3/logout`)
    expect(window.localStorage.getItem(DEVICE)).toBeNull()
  })

  it("refuses a Matrix ID that only starts with the member's sub, or has no server name", async () => {
    for (const userId of [`@${SUB}x:acme-sa.kodera.io`, `@${SUB}`, `${SUB}:acme-sa.kodera.io`]) {
      const fetch = vi.fn<typeof globalThis.fetch>(async (input) =>
        String(input).endsWith('/login') ? json(200, { ...login, user_id: userId }) : json(200, {})
      )
      await expect(
        completeMatrixSignIn(started().callback, SUB, { fetch, replaceUrl: () => {} }),
        userId
      ).rejects.toMatchObject({ problem: 'other-person' })
    }
  })

  it('gives back a token that came with an unreadable login, and reads a non-JSON answer as unreadable', async () => {
    const calls: string[] = []
    const partial = vi.fn<typeof globalThis.fetch>(async (input) => {
      calls.push(String(input))
      return json(200, { access_token: 'syt_access' })
    })
    await expect(
      completeMatrixSignIn(started().callback, SUB, { fetch: partial, replaceUrl: () => {} })
    ).rejects.toMatchObject({ problem: 'unreadable' })
    expect(calls).toEqual([`${HS}/_matrix/client/v3/login`, `${HS}/_matrix/client/v3/logout`])
    const html = vi.fn<typeof globalThis.fetch>(async () => new Response('<html>', { status: 200 }))
    await expect(
      completeMatrixSignIn(started().callback, SUB, { fetch: html, replaceUrl: () => {} })
    ).rejects.toMatchObject({ problem: 'unreadable' })
  })

  it('still signs in when the browser blocks storage for the device id', async () => {
    const blocked = {
      getItem: () => {
        throw new Error('blocked')
      },
      setItem: () => {
        throw new Error('blocked')
      },
    } as unknown as Storage
    const fetch = vi.fn<typeof globalThis.fetch>(async () => json(200, login))
    const { session } = await completeMatrixSignIn(started().callback, SUB, {
      fetch,
      localStorage: blocked,
      replaceUrl: () => {},
    })
    expect(session.deviceId).toBe('KODERADEV')
  })
})

describe('refreshing the access token', () => {
  it('returns the rotated pair', async () => {
    const fetch = vi.fn<typeof globalThis.fetch>(async () =>
      json(200, { access_token: 'syt_next', refresh_token: 'syr_next' })
    )
    expect(await refreshMatrixToken(HS, 'syr_refresh', { fetch })).toEqual({
      accessToken: 'syt_next',
      refreshToken: 'syr_next',
    })
    expect(fetch.mock.calls[0]![0]).toBe(`${HS}/_matrix/client/v3/refresh`)
  })

  it('reports a refused refresh token as RefreshRefused, and nothing else as one', async () => {
    const refused = vi.fn<typeof globalThis.fetch>(async () =>
      json(401, { errcode: 'M_UNKNOWN_TOKEN' })
    )
    await expect(refreshMatrixToken(HS, 'x', { fetch: refused })).rejects.toBeInstanceOf(
      RefreshRefused
    )
    const rotated = vi.fn<typeof globalThis.fetch>(async () =>
      json(403, { errcode: 'M_FORBIDDEN' })
    )
    await expect(refreshMatrixToken(HS, 'x', { fetch: rotated })).rejects.toBeInstanceOf(
      RefreshRefused
    )
    const down = vi.fn<typeof globalThis.fetch>(async () => json(502, {}))
    const outage = refreshMatrixToken(HS, 'x', { fetch: down })
    await expect(outage).rejects.toThrow('502')
    await expect(outage).rejects.not.toBeInstanceOf(RefreshRefused)
    const offline = new TypeError('fetch failed')
    const unreachable = vi.fn<typeof globalThis.fetch>(async () => Promise.reject(offline))
    await expect(refreshMatrixToken(HS, 'x', { fetch: unreachable })).rejects.toBe(offline)
  })
})

describe('signing out', () => {
  it('forgets the device and signs it out of Synapse, without failing when Synapse is away', async () => {
    window.localStorage.setItem(DEVICE, 'KODERADEV')
    const fetch = vi.fn<typeof globalThis.fetch>(async () => Promise.reject(new TypeError('x')))
    await expect(signOutOfMatrix(HS, 'syt_now', { fetch })).resolves.toBeUndefined()
    expect(window.localStorage.getItem(DEVICE)).toBeNull()
    expect(fetch.mock.calls[0]![0]).toBe(`${HS}/_matrix/client/v3/logout`)
    expect(new Headers(fetch.mock.calls[0]![1]!.headers).get('Authorization')).toBe(
      'Bearer syt_now'
    )
  })

  it('tracks the latest refreshed access token in memory and clears it immediately on takeMatrixSessionForSignOut', async () => {
    const { callback } = started()
    const fetch = vi.fn<typeof globalThis.fetch>(async (input) => {
      if (String(input).endsWith('/login')) return json(200, login)
      if (String(input).endsWith('/refresh')) {
        return json(200, { access_token: 'syt_rotated_2', refresh_token: 'syr_rotated_2' })
      }
      return json(200, {})
    })
    const { session } = await completeMatrixSignIn(callback, SUB, {
      fetch,
      replaceUrl: () => undefined,
    })
    expect(getMatrixSession()).toBe(session)

    const onClear = vi.fn()
    registerMatrixSession(session, onClear)
    await session.refresh(session.refreshToken)
    expect(getMatrixSession()?.accessToken).toBe('syt_rotated_2')
    expect(getMatrixSession()?.refreshToken).toBe('syr_rotated_2')

    const taken = takeMatrixSessionForSignOut()
    expect(taken).toEqual({ baseUrl: HS, accessToken: 'syt_rotated_2' })
    expect(getMatrixSession()).toBeUndefined()
    expect(onClear).toHaveBeenCalledTimes(1)
    expect(takeMatrixSessionForSignOut()).toBeUndefined()
  })

  it('revokes an in-flight login token and stays signed out when sign-out happens before /login resolves', async () => {
    const { callback } = started()
    const calls: string[] = []
    let resolveLogin!: (res: Response) => void
    const fetch = vi.fn<typeof globalThis.fetch>((input) => {
      calls.push(String(input))
      if (String(input).endsWith('/login')) {
        return new Promise<Response>((resolve) => {
          resolveLogin = resolve
        })
      }
      return Promise.resolve(json(200, {}))
    })

    const inFlight = completeMatrixSignIn(callback, SUB, {
      fetch,
      replaceUrl: () => undefined,
    })

    // User signs out of Console while Synapse /login is still in flight.
    expect(takeMatrixSessionForSignOut()).toBeUndefined()

    resolveLogin(json(200, login))
    await expect(inFlight).rejects.toMatchObject({ problem: 'unexpected-callback' })
    expect(calls).toEqual([`${HS}/_matrix/client/v3/login`, `${HS}/_matrix/client/v3/logout`])
    expect(getMatrixSession()).toBeUndefined()
    expect(window.localStorage.getItem(DEVICE)).toBeNull()
  })
})

it('draft_subscription_does_not_register_or_advance_session', async () => {
  const stamp = getMatrixRegistrationStamp()
  const listener = vi.fn()
  const remove = subscribeMatrixSession(listener)
  expect(getMatrixRegistrationStamp()).toBe(stamp)
  remove()
  expect(getMatrixRegistrationStamp()).toBe(stamp)
  let release!: (value: Response) => void
  let held = false
  const fetch = vi.fn<typeof globalThis.fetch>(async (input) => {
    if (String(input).endsWith('/login')) return json(200, login)
    if (held)
      return new Promise<Response>((resolve) => {
        release = resolve
      })
    return json(200, { access_token: 'current-rotated', refresh_token: 'current-refresh' })
  })
  const { session } = await completeMatrixSignIn(started().callback, SUB, {
    fetch,
    replaceUrl: () => {},
  })
  const registered = getMatrixRegistrationStamp()
  await session.refresh(session.refreshToken)
  expect(session.accessToken).toBe('current-rotated')
  expect(getMatrixRegistrationStamp()).toBe(registered)
  held = true
  const pending = session.refresh(session.refreshToken)
  try {
    await Promise.resolve()
    registerMatrixSession(session)
    const replacement = getMatrixRegistrationStamp()
    expect(replacement).not.toBe(registered)
    release(json(200, { access_token: 'retired-response' }))
    await pending
    expect(session.accessToken).toBe('current-rotated')
    expect(getMatrixRegistrationStamp()).toBe(replacement)
  } finally {
    release(json(200, {}))
    await pending.catch(() => undefined)
  }
  const refused = session.refresh(session.refreshToken).catch((error: unknown) => error)
  try {
    await Promise.resolve()
    registerMatrixSession(session)
    release(json(401, {}))
    expect(await refused).toBeInstanceOf(RefreshRefused)
    expect(getMatrixSession()).toBe(session)
  } finally {
    release(json(401, {}))
    await refused
  }
})

it('draft_subscription_removal_is_per_registration_and_reentrant', () => {
  const a = {
    baseUrl: HS,
    userId: login.user_id,
    deviceId: 'a',
    accessToken: 'a',
    refreshToken: 'r',
    refresh: vi.fn(),
  }
  const b = { ...a, deviceId: 'b' }
  let depth = 0,
    maximum = 0,
    reenter = false,
    removeOnLatest = false
  const duplicate = vi.fn()
  const removeOne = subscribeMatrixSession(duplicate)
  const removeTwo = subscribeMatrixSession(duplicate)
  let removeEarly = () => {},
    removeLast = () => {},
    removeLate = () => {},
    removeSurviving = () => {}
  try {
    registerMatrixSession(a)
    expect(duplicate).toHaveBeenCalledTimes(2)
    removeOne()
    registerMatrixSession(a)
    expect(duplicate).toHaveBeenCalledTimes(3)
    const late = vi.fn()
    removeEarly = subscribeMatrixSession(() => {
      depth++
      maximum = Math.max(maximum, depth)
      if (removeOnLatest) {
        // This queued pass already captured removeLast's still-active record.
        removeOnLatest = false
        removeLast()
      } else if (reenter) {
        reenter = false
        registerMatrixSession(b)
        registerMatrixSession(a)
        removeOnLatest = true
        removeLate = subscribeMatrixSession(late)
      }
      depth--
    })
    const seen: object[] = []
    removeLast = subscribeMatrixSession(() => seen.push(getMatrixRegistrationStamp()))
    const surviving: object[] = []
    removeSurviving = subscribeMatrixSession(() => surviving.push(getMatrixRegistrationStamp()))
    const prior = getMatrixRegistrationStamp()
    reenter = true
    registerMatrixSession(a)
    expect(getMatrixRegistrationStamp()).not.toBe(prior)
    expect(seen).toEqual([])
    expect(surviving).toEqual([getMatrixRegistrationStamp()])
    expect(late).not.toHaveBeenCalled()
    registerMatrixSession(a)
    expect(late).toHaveBeenCalledTimes(1)
    expect(maximum).toBe(1)
    removeOne()
    removeTwo()
    removeEarly()
    removeLast()
    removeLate()
    removeSurviving()
  } finally {
    removeOne()
    removeTwo()
    removeEarly()
    removeLast()
    removeLate()
    removeSurviving()
  }
})

it('draft_clear_failure_preserves_target_and_all_cleanup', async () => {
  const session = {
    baseUrl: HS,
    userId: login.user_id,
    deviceId: 'device',
    accessToken: 'captured',
    refreshToken: 'r',
    refresh: vi.fn(),
  }
  const before = getMatrixRegistrationStamp()
  let legacyObservedEmpty = false
  let legacyObservedStamp: object | undefined
  const stop = vi.fn(() => {
    legacyObservedEmpty = getMatrixSession() === undefined
    legacyObservedStamp = getMatrixRegistrationStamp()
    clearMatrixSession()
    throw new Error('private legacy')
  })
  registerMatrixSession(session, stop)
  const observations: unknown[] = []
  const removeThrow = subscribeMatrixSession(() => {
    throw new Error('private observer')
  })
  const remove = subscribeMatrixSession(() => observations.push(getMatrixSession()))
  const take = prepareMatrixSessionForSignOut()
  expect(take()).toEqual({ baseUrl: HS, accessToken: 'captured' })
  expect(take()).toBeUndefined()
  expect(stop).toHaveBeenCalledTimes(1)
  expect(legacyObservedEmpty).toBe(true)
  expect(legacyObservedStamp).toBe(getMatrixRegistrationStamp())
  expect(observations).toEqual([undefined])
  const emptyStamp = getMatrixRegistrationStamp()
  expect(emptyStamp).not.toBe(before)
  clearMatrixSession()
  expect(getMatrixRegistrationStamp()).not.toBe(emptyStamp)
  removeThrow()
  remove()
  const removeRecursive = subscribeMatrixSession(() => clearMatrixSession())
  try {
    registerMatrixSession(session)
    expect(getMatrixSession()).toBeUndefined()
  } finally {
    removeRecursive()
  }
  let release!: (response: Response) => void
  const calls: string[] = []
  const fetch = vi.fn<typeof globalThis.fetch>((input) => {
    calls.push(String(input))
    return String(input).endsWith('/login')
      ? new Promise<Response>((resolve) => {
          release = resolve
        })
      : Promise.resolve(json(200, {}))
  })
  const pending = completeMatrixSignIn(started().callback, SUB, {
    fetch,
    replaceUrl: () => {},
  }).catch((error: unknown) => error)
  try {
    clearMatrixSession()
    release(json(200, login))
    expect(await pending).toMatchObject({ problem: 'unexpected-callback' })
    expect(calls).toEqual([`${HS}/_matrix/client/v3/login`, `${HS}/_matrix/client/v3/logout`])
  } finally {
    release(json(200, login))
    await pending
  }
})

it('draft_reentrant_replacement_survives_old_target_logout', async () => {
  const session = {
    baseUrl: HS,
    userId: login.user_id,
    deviceId: 'device',
    accessToken: 'old-target',
    refreshToken: 'r',
    refresh: vi.fn(),
  }
  const replacementStop = vi.fn()
  registerMatrixSession(session, () => {
    session.accessToken = 'new-target'
    registerMatrixSession(session, replacementStop)
  })
  const stamp = getMatrixRegistrationStamp()
  const take = prepareMatrixSessionForSignOut()
  const target = take()!
  expect(target).toEqual({ baseUrl: HS, accessToken: 'old-target' })
  expect(take()).toBeUndefined()
  expect(getMatrixSession()).toBe(session)
  expect(getMatrixRegistrationStamp()).not.toBe(stamp)
  await signOutOfMatrix(target.baseUrl, target.accessToken, {
    fetch: vi.fn(async () => json(200, {})),
  })
  expect(getMatrixSession()).toBe(session)
  expect(replacementStop).not.toHaveBeenCalled()
  clearMatrixSession()
  expect(replacementStop).toHaveBeenCalledTimes(1)
})

it('recovers a rate-limited token exchange without persisting credentials', async () => {
  vi.useFakeTimers()
  try {
    const fetch = vi
      .fn<typeof globalThis.fetch>()
      .mockResolvedValueOnce(json(429, { errcode: 'M_LIMIT_EXCEEDED', retry_after_ms: 1000 }))
      .mockResolvedValueOnce(json(200, login))
    const pending = completeMatrixSignIn(started().callback, SUB, { fetch, replaceUrl: () => {} })
    // The recovery module is lazy and only fetched after a 429.
    await vi.waitFor(() => expect(vi.getTimerCount()).toBeGreaterThan(0))
    await vi.advanceTimersByTimeAsync(1000)
    const result = await pending
    expect(result.session.accessToken).toBe(login.access_token)
    expect(fetch).toHaveBeenCalledTimes(2)
    for (const storage of [window.sessionStorage, window.localStorage]) {
      expect(JSON.stringify(Object.values(storage))).not.toMatch(/syt_access|syr_refresh|syl_once/)
    }
  } finally {
    vi.useRealTimers()
  }
})

it('reports long Matrix cooldowns clearly without retrying early', async () => {
  const fetch = vi
    .fn<typeof globalThis.fetch>()
    .mockResolvedValue(json(429, { retry_after_ms: 60000 }))
  await expect(
    completeMatrixSignIn(started().callback, SUB, { fetch, replaceUrl: () => {} })
  ).rejects.toMatchObject({ problem: 'rate-limited' })
  expect(fetch).toHaveBeenCalledTimes(1)
})

describe('host-owned messaging sign-in', () => {
  const target = {
    issuer: 'https://auth.example.org/realms/work',
    serverName: 'acme-sa.kodera.io',
    matrixSessionExchangeUrl: `${HS}/_kodera/matrix/session`,
  }
  const ready = {
    outcome: 'ready',
    base_url: HS,
    user_id: login.user_id,
    device_id: 'KDRAAAAAAAAAAAAAAAAAAAAAAAAAA',
    access_token: 'messaging-access-in-memory',
  }
  afterEach(() => {
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
    delete (window as Window & { koderaDesktop?: unknown }).koderaDesktop
  })
  async function setup(desktop = true) {
    const config = await import('../config')
    vi.spyOn(config, 'isDesktopBundledOrigin').mockReturnValue(desktop)
    const invoke = vi.fn<(command: string, args?: Record<string, unknown>) => Promise<unknown>>(
      async () => ready
    )
    Object.assign(window, { koderaDesktop: { identifier: 'fixture', invoke } })
    return invoke
  }
  it('uses the host and refreshes there while keeping every credential out of storage and markup', async () => {
    const invoke = await setup()
    const { signInToMatrixDesktop } = await import('./matrixDesktop')
    const { session } = await signInToMatrixDesktop(HS, '/workspace', SUB, target)
    expect(invoke).toHaveBeenCalledOnce()
    expect(invoke).toHaveBeenCalledWith('desktop_matrix_exchange_session', {
      issuer: target.issuer,
      server_name: target.serverName,
      subject: SUB,
      exchange_url: target.matrixSessionExchangeUrl,
      refresh: false,
    })
    expect(session.baseUrl).toBe(HS)
    expect(session.userId).toBe(login.user_id)
    expect(session.refreshToken).toBe('desktop-host-owned')
    invoke.mockResolvedValueOnce({ ...ready, access_token: 'next-messaging-access' })
    expect(await session.refresh(session.refreshToken)).toEqual({
      accessToken: 'next-messaging-access',
    })
    expect(invoke.mock.calls[1]).toEqual([
      'desktop_matrix_exchange_session',
      expect.objectContaining({ refresh: true }),
    ])
    expect(session.accessToken).toBe('next-messaging-access')
    expect(sessionStorage.length).toBe(0)
    expect(localStorage.length).toBe(0)
    for (const secret of [
      'messaging-access-in-memory',
      'next-messaging-access',
      'realm-id-fixture',
      'realm-refresh-fixture',
    ]) {
      expect(document.documentElement.outerHTML).not.toContain(secret)
    }
  })
  it.each([undefined, null, 'invalid'])(
    'withdraws the live address before renewal: %s',
    async (url) => {
      const invoke = await setup()
      const { signInToMatrixDesktop, updateDesktopMatrixExchangeTarget } =
        await import('./matrixDesktop')
      const { session } = await signInToMatrixDesktop(HS, '/workspace', SUB, target)
      updateDesktopMatrixExchangeTarget(
        target.serverName,
        typeof url === 'string' ? { ...target, matrixSessionExchangeUrl: url } : undefined
      )
      await expect(session.refresh(session.refreshToken)).rejects.toThrow()
      expect(invoke).toHaveBeenCalledOnce()
    }
  )
  it.each(['ready', 'refused'])(
    'blocks renewal from a replaced registration for the same account and origin: %s',
    async (outcome) => {
      const invoke = await setup()
      const desktopOidc = await import('./desktopMatrixExchange')
      const hostSession = vi.spyOn(desktopOidc, 'desktopMatrixExchangeSession')
      const { signInToMatrixDesktop } = await import('./matrixDesktop')
      const origin = 'https://matrix.example.org'
      const aliceTarget = {
        ...target,
        serverName: 'example.org',
        matrixSessionExchangeUrl: `${origin}/_kodera/matrix/session`,
      }
      const alice = { ...ready, base_url: origin, user_id: '@alice:example.org' }
      invoke.mockResolvedValueOnce(alice)
      const first = (await signInToMatrixDesktop(origin, '/', 'alice', aliceTarget)).session
      invoke.mockResolvedValueOnce({ ...alice, access_token: 'replacement-access' })
      const second = (await signInToMatrixDesktop(origin, '/', 'alice', aliceTarget)).session
      invoke.mockResolvedValueOnce(
        outcome === 'ready' ? alice : { outcome, problem: 'matrix_access_ended' }
      )
      await expect(first.refresh(first.refreshToken)).rejects.toBeInstanceOf(RefreshRefused)
      expect(hostSession).toHaveBeenCalledTimes(2)
      expect(invoke).toHaveBeenCalledTimes(2)
      expect(getMatrixSession()).toBe(second)
      expect(second.accessToken).toBe('replacement-access')
    }
  )
  it.each(['ready', 'refused', 'rejected'])(
    'keeps a replacement registration when an earlier renewal finishes: %s',
    async (outcome) => {
      const invoke = await setup()
      const { signInToMatrixDesktop } = await import('./matrixDesktop')
      const first = (await signInToMatrixDesktop(HS, '/', SUB, target)).session
      let release!: () => void
      invoke.mockReturnValueOnce(
        new Promise((resolve, reject) => {
          release = () => {
            if (outcome === 'rejected') reject(new Error('Bridge closed'))
            else
              resolve(
                outcome === 'ready'
                  ? { ...ready, access_token: 'retired-access' }
                  : { outcome, problem: 'matrix_access_ended' }
              )
          }
        })
      )
      const rejected = expect(first.refresh(first.refreshToken)).rejects.toBeInstanceOf(
        RefreshRefused
      )
      await vi.waitFor(() => expect(invoke).toHaveBeenCalledTimes(2))
      const replacement = { ...first, accessToken: 'replacement-access' }
      registerMatrixSession(replacement)
      release()
      await rejected
      expect(getMatrixSession()).toBe(replacement)
      expect(replacement.accessToken).toBe('replacement-access')
      expect(first.accessToken).toBe(ready.access_token)
    }
  )
  it('keeps a renewal valid when another workspace updates its target', async () => {
    const invoke = await setup()
    const { signInToMatrixDesktop, updateDesktopMatrixExchangeTarget } =
      await import('./matrixDesktop')
    const { session } = await signInToMatrixDesktop(HS, '/', SUB, target)
    let release!: (value: unknown) => void
    invoke.mockReturnValueOnce(
      new Promise((resolve) => {
        release = resolve
      })
    )
    const pending = session.refresh(session.refreshToken)
    await vi.waitFor(() => expect(invoke).toHaveBeenCalledTimes(2))
    updateDesktopMatrixExchangeTarget('other.example.org', {
      ...target,
      serverName: 'other.example.org',
      matrixSessionExchangeUrl: 'https://other.example.org/_kodera/matrix/session',
    })
    release({ ...ready, access_token: 'renewed-access' })
    await expect(pending).resolves.toEqual({ accessToken: 'renewed-access' })
    expect(getMatrixSession()).toBe(session)
    expect(session.accessToken).toBe('renewed-access')
  })
  it.each([false, true])(
    'blocks dispatch if the target is withdrawn while loading the auth adapter: renewal=%s',
    async (renewal) => {
      const invoke = await setup()
      const desktopOidc = await import('./desktopMatrixExchange')
      const hostSession = vi.spyOn(desktopOidc, 'desktopMatrixExchangeSession')
      const { signInToMatrixDesktop, updateDesktopMatrixExchangeTarget } =
        await import('./matrixDesktop')
      const session = renewal
        ? (await signInToMatrixDesktop(HS, '/', SUB, target)).session
        : undefined
      hostSession.mockClear()
      invoke.mockClear()
      const pending = session
        ? session.refresh(session.refreshToken)
        : signInToMatrixDesktop(HS, '/', SUB, target)
      updateDesktopMatrixExchangeTarget(target.serverName, undefined)
      if (renewal) await expect(pending).rejects.toBeInstanceOf(RefreshRefused)
      else await expect(pending).rejects.toMatchObject({ problem: 'refused' })
      expect(hostSession).not.toHaveBeenCalled()
      expect(invoke).not.toHaveBeenCalled()
      expect(getMatrixSession()).toBeUndefined()
    }
  )
  it.each([
    [false, false],
    [true, false],
    [false, true],
    [true, true],
  ])(
    'checks the target again before installing credentials: renewal=%s restored=%s',
    async (renewal, restored) => {
      await setup()
      const desktopOidc = await import('./desktopMatrixExchange')
      const { signInToMatrixDesktop, updateDesktopMatrixExchangeTarget } =
        await import('./matrixDesktop')
      const { session } = await signInToMatrixDesktop(HS, '/', SUB, target)
      type Bootstrap = Awaited<ReturnType<typeof desktopOidc.desktopMatrixExchangeSession>>
      let release!: (value: Bootstrap) => void
      const hostSession = vi.spyOn(desktopOidc, 'desktopMatrixExchangeSession').mockReturnValueOnce(
        new Promise((resolve) => {
          release = resolve
        })
      )
      const pending = renewal
        ? session.refresh(session.refreshToken)
        : signInToMatrixDesktop(HS, '/', SUB, target)
      const rejected = renewal
        ? expect(pending).rejects.toBeInstanceOf(RefreshRefused)
        : expect(pending).rejects.toMatchObject({ problem: 'refused' })
      await vi.waitFor(() => expect(hostSession).toHaveBeenCalledOnce())
      release({
        baseUrl: HS,
        userId: ready.user_id,
        deviceId: ready.device_id,
        accessToken: 'withdrawn-access',
      })
      // Queue withdrawal after the host continuation, before the caller can install the result.
      queueMicrotask(() => {
        updateDesktopMatrixExchangeTarget(target.serverName, undefined)
        if (restored) updateDesktopMatrixExchangeTarget(target.serverName, target)
      })
      await rejected
      expect(getMatrixSession()).toBeUndefined()
      expect(session.accessToken).toBe(ready.access_token)
    }
  )
  it.each([[false], [true]])(
    'clears a matching session when target withdraws on initial retryable rejection: restored=%s',
    async (restored) => {
      await setup()
      const desktopOidc = await import('./desktopMatrixExchange')
      const { signInToMatrixDesktop, updateDesktopMatrixExchangeTarget } =
        await import('./matrixDesktop')
      await signInToMatrixDesktop(HS, '/', SUB, target)
      let fail!: (error: Error) => void
      const hostSession = vi.spyOn(desktopOidc, 'desktopMatrixExchangeSession').mockReturnValueOnce(
        new Promise((_resolve, reject) => {
          fail = reject
        })
      )
      const pending = signInToMatrixDesktop(HS, '/', SUB, target)
      const rejected = Promise.all([
        expect(pending).rejects.toBeInstanceOf(MatrixSignInFailed),
        expect(pending).rejects.toMatchObject({ problem: 'refused' }),
      ])
      await vi.waitFor(() => expect(hostSession).toHaveBeenCalledOnce())
      fail(new desktopOidc.DesktopMatrixExchangeRefused('matrix_retry_later'))
      queueMicrotask(() => {
        updateDesktopMatrixExchangeTarget(target.serverName, undefined)
        if (restored) updateDesktopMatrixExchangeTarget(target.serverName, target)
      })
      await rejected
      expect(getMatrixSession()).toBeUndefined()
    }
  )
  it('refuses renewal after Core changes the exchange origin', async () => {
    const invoke = await setup()
    const { signInToMatrixDesktop, updateDesktopMatrixExchangeTarget } =
      await import('./matrixDesktop')
    const { session } = await signInToMatrixDesktop(HS, '/workspace', SUB, target)
    const updated = {
      ...target,
      matrixSessionExchangeUrl: 'https://api.acme-sa.kodera.io/_kodera/matrix/session',
    }
    updateDesktopMatrixExchangeTarget(target.serverName, updated)
    invoke.mockResolvedValueOnce({ ...ready, base_url: 'https://api.acme-sa.kodera.io' })
    await expect(session.refresh(session.refreshToken)).rejects.toBeInstanceOf(RefreshRefused)
    expect(invoke).toHaveBeenCalledOnce()
    expect(getMatrixSession()).toBeUndefined()
  })
  it.each([
    [false, false],
    [true, false],
    [false, true],
    [true, true],
  ])(
    'rejects a withdrawn in-flight address during renewal=%s restored=%s',
    async (renewal, restored) => {
      const invoke = await setup()
      const { signInToMatrixDesktop, updateDesktopMatrixExchangeTarget } =
        await import('./matrixDesktop')
      const session = renewal
        ? (await signInToMatrixDesktop(HS, '/', SUB, target)).session
        : undefined
      let release!: (value: unknown) => void
      invoke.mockReturnValueOnce(
        new Promise((resolve) => {
          release = resolve
        })
      )
      const pending = session
        ? session.refresh(session.refreshToken)
        : signInToMatrixDesktop(HS, '/', SUB, target)
      const rejected = expect(pending).rejects.toBeInstanceOf(
        renewal ? RefreshRefused : MatrixSignInFailed
      )
      await vi.waitFor(() => expect(invoke).toHaveBeenCalledTimes(renewal ? 2 : 1))
      updateDesktopMatrixExchangeTarget(target.serverName, undefined)
      if (restored) updateDesktopMatrixExchangeTarget(target.serverName, target)
      release({ ...ready, access_token: 'withdrawn-access' })
      await rejected
      expect(getMatrixSession()).toBeUndefined()
      if (session) expect(session.accessToken).toBe(ready.access_token)
    }
  )
  it.each(['device_id', 'user_id'])('refuses a renewal with a changed %s', async (field) => {
    const invoke = await setup()
    const { signInToMatrixDesktop } = await import('./matrixDesktop')
    const { session } = await signInToMatrixDesktop(HS, '/', SUB, target)
    invoke.mockResolvedValueOnce({
      ...ready,
      [field]: field === 'device_id' ? 'KDRBBBBBBBBBBBBBBBBBBBBBBBBBB' : '@other:acme-sa.kodera.io',
    })
    await expect(session.refresh(session.refreshToken)).rejects.toBeInstanceOf(RefreshRefused)
    expect(session.accessToken).toBe(ready.access_token)
    expect(getMatrixSession()).toBeUndefined()
  })
  it.each([false, true])(
    'clears only the captured registration on in-flight sign-in withdrawal: replaced=%s',
    async (replaced) => {
      const invoke = await setup()
      const { signInToMatrixDesktop, updateDesktopMatrixExchangeTarget } =
        await import('./matrixDesktop')
      const { session } = await signInToMatrixDesktop(HS, '/', SUB, target)
      expect(getMatrixSession()).toBe(session)
      let release!: (value: unknown) => void
      invoke.mockReturnValueOnce(
        new Promise((resolve) => {
          release = resolve
        })
      )
      const pending = signInToMatrixDesktop(HS, '/', SUB, target).catch((error: unknown) => error)
      await vi.waitFor(() => expect(invoke).toHaveBeenCalledTimes(2))
      const replacement = { ...session, userId: '@other:acme-sa.kodera.io' }
      if (replaced) registerMatrixSession(replacement)
      updateDesktopMatrixExchangeTarget(target.serverName, undefined)
      release(ready)
      const error = await pending
      expect(error).toBeInstanceOf(MatrixSignInFailed)
      expect(error).toMatchObject({ problem: 'refused' })
      expect(getMatrixSession()).toBe(replaced ? replacement : undefined)
    }
  )
  it.each([
    'matrix_access_ended',
    'matrix_realm_sign_in_required',
    'matrix_protocol',
    'matrix_other_person',
  ])('ends renewal after %s', async (problem) => {
    const invoke = await setup()
    const { signInToMatrixDesktop } = await import('./matrixDesktop')
    const { session } = await signInToMatrixDesktop(HS, '/', SUB, target)
    invoke.mockResolvedValueOnce({ outcome: 'refused', problem })
    await expect(session.refresh(session.refreshToken)).rejects.toBeInstanceOf(RefreshRefused)
    expect(getMatrixSession()).toBeUndefined()
  })
  it.each(['matrix_retry_later', 'matrix_rate_limited'] as const)(
    'keeps the registered session and the original renewal error after %s',
    async (problem) => {
      await setup()
      const desktopOidc = await import('./desktopMatrixExchange')
      const { signInToMatrixDesktop } = await import('./matrixDesktop')
      const { session } = await signInToMatrixDesktop(HS, '/', SUB, target)
      const error = new desktopOidc.DesktopMatrixExchangeRefused(problem)
      vi.spyOn(desktopOidc, 'desktopMatrixExchangeSession').mockRejectedValueOnce(error)
      await expect(session.refresh(session.refreshToken)).rejects.toBe(error)
      expect(getMatrixSession()).toBe(session)
    }
  )
  it('refuses renewal immediately while account-scoped sign-in is still pending', async () => {
    const invoke = await setup()
    const { authAdapter } = await import('./oidc')
    vi.spyOn(authAdapter, 'getSnapshot').mockReturnValue({
      status: 'ready',
      generation: 1,
      credentialGeneration: 1,
      user: { realm: 'work', identity: { issuer: target.issuer, subject: SUB } },
    })
    let finish!: () => void
    const signIn = vi.spyOn(authAdapter, 'signIn').mockReturnValue(
      new Promise((resolve) => {
        finish = resolve
      })
    )
    const { signInToMatrixDesktop } = await import('./matrixDesktop')
    const { session } = await signInToMatrixDesktop(HS, '/', SUB, target)
    invoke.mockResolvedValueOnce({ outcome: 'refused', problem: 'matrix_realm_sign_in_required' })
    await expect(session.refresh(session.refreshToken)).rejects.toBeInstanceOf(RefreshRefused)
    expect(getMatrixSession()).toBeUndefined()
    await vi.waitFor(() => expect(signIn).toHaveBeenCalledWith('work'))
    finish()
  })
  it.each(['account', 'realm', 'issuer', 'signed-out'])(
    'does not recover a delayed realm refusal after %s changes',
    async (change) => {
      const invoke = await setup()
      const { authAdapter } = await import('./oidc')
      const original = { realm: 'work', identity: { issuer: target.issuer, subject: SUB } }
      const snapshot = vi.spyOn(authAdapter, 'getSnapshot').mockReturnValue({
        status: 'ready',
        generation: 1,
        credentialGeneration: 1,
        user: original,
      })
      const signIn = vi.spyOn(authAdapter, 'signIn').mockResolvedValue()
      let release!: (value: unknown) => void
      invoke.mockReturnValueOnce(
        new Promise((resolve) => {
          release = resolve
        })
      )
      const { signInToMatrixDesktop } = await import('./matrixDesktop')
      const pending = signInToMatrixDesktop(HS, '/', SUB, target)
      const rejected = expect(pending).rejects.toMatchObject({
        problem: 'matrix_realm_sign_in_required',
      })
      await vi.waitFor(() => expect(invoke).toHaveBeenCalledOnce())
      snapshot.mockReturnValue({
        status: 'ready',
        generation: 2,
        credentialGeneration: 2,
        user:
          change === 'signed-out'
            ? undefined
            : {
                realm: change === 'realm' ? 'other' : original.realm,
                identity: {
                  issuer:
                    change === 'issuer' ? 'https://other.example.org/realms/work' : target.issuer,
                  subject: change === 'account' ? 'other-person' : SUB,
                },
              },
      })
      release({ outcome: 'refused', problem: 'matrix_realm_sign_in_required' })
      await rejected
      expect(signIn).not.toHaveBeenCalled()
    }
  )
  it.each([true, false])(
    're-exchanges directly only for a hard unknown-token refusal: %s',
    async (hard) => {
      const invoke = await setup()
      const { signInToMatrixDesktop } = await import('./matrixDesktop')
      const { refreshingFetch } = await import('../features/espace/matrix/refresh')
      const { session } = await signInToMatrixDesktop(HS, '/workspace', SUB, target)
      invoke.mockResolvedValueOnce({ ...ready, access_token: 'renewed-access' })
      const fetch = vi
        .fn<typeof globalThis.fetch>()
        .mockResolvedValueOnce(
          json(401, { errcode: 'M_UNKNOWN_TOKEN', ...(hard ? {} : { soft_logout: true }) })
        )
        .mockResolvedValueOnce(json(200, {}))
      const wrapped = refreshingFetch(fetch, {
        current: () => session.accessToken,
        refresh: async (options) =>
          (await session.refresh(session.refreshToken, options)).accessToken,
      })
      expect(
        (
          await wrapped(`${HS}/_matrix/client/v3/account/whoami`, {
            headers: { Authorization: `Bearer ${session.accessToken}` },
          })
        ).status
      ).toBe(200)
      expect(invoke.mock.calls[1]?.[1]).toMatchObject({ refresh: !hard })
      expect(fetch.mock.calls.filter(([url]) => String(url).endsWith('/refresh'))).toHaveLength(0)
      expect(invoke.mock.calls.filter(([, args]) => args?.['refresh'] === true)).toHaveLength(
        hard ? 0 : 1
      )
    }
  )
  it.each(['matrix_realm_sign_in_required', 'matrix_unauthenticated'])(
    'recovers realm sign-in only when its grant is refused: %s',
    async (problem) => {
      const invoke = await setup()
      const { authAdapter } = await import('./oidc')
      vi.spyOn(authAdapter, 'getSnapshot').mockReturnValue({
        status: 'ready',
        generation: 1,
        credentialGeneration: 1,
        user: { realm: 'work', identity: { issuer: target.issuer, subject: SUB } },
      })
      const signIn = vi.spyOn(authAdapter, 'signIn').mockResolvedValue()
      const signOut = vi.spyOn(authAdapter, 'signOut').mockResolvedValue()
      invoke.mockResolvedValue({ outcome: 'refused', problem })
      const { signInToMatrixDesktop } = await import('./matrixDesktop')
      await expect(signInToMatrixDesktop(HS, '/', SUB, target)).rejects.toMatchObject({ problem })
      expect(signIn).toHaveBeenCalledTimes(problem === 'matrix_realm_sign_in_required' ? 1 : 0)
      if (problem === 'matrix_realm_sign_in_required') expect(signIn).toHaveBeenCalledWith('work')
      expect(signOut).not.toHaveBeenCalled()
      expect(invoke).toHaveBeenCalledOnce()
    }
  )
  it('a delayed refusal preserves a replacement subject on the same server', async () => {
    const invoke = await setup()
    let refuse!: (value: unknown) => void
    invoke.mockReturnValueOnce(
      new Promise((resolve) => {
        refuse = resolve
      })
    )
    const { signInToMatrixDesktop } = await import('./matrixDesktop')
    const pending = signInToMatrixDesktop(HS, '/', SUB, target)
    await vi.waitFor(() => expect(invoke).toHaveBeenCalledOnce())
    const replacement: MatrixSession = {
      baseUrl: HS,
      userId: '@bob:acme-sa.kodera.io',
      deviceId: 'other',
      accessToken: 'replacement',
      refreshToken: 'refresh',
      refresh: vi.fn(),
    }
    registerMatrixSession(replacement)
    refuse({ outcome: 'refused', problem: 'matrix_access_ended' })
    await expect(pending).rejects.toThrow()
    expect(getMatrixSession()).toBe(replacement)
  })
  it('keeps the selected tenant and shows a typed refusal while its sign-out is pending', async () => {
    const invoke = await setup()
    const { signInToMatrixDesktop } = await import('./matrixDesktop')
    const tenantId = 'ba360b5e-14e4-4a64-a8f2-4c070e372684'
    invoke.mockResolvedValueOnce({ outcome: 'refused', problem: 'matrix_sign_out_pending' })
    await expect(
      signInToMatrixDesktop(HS, '/workspace', SUB, { ...target, tenantId })
    ).rejects.toMatchObject({ problem: 'matrix_sign_out_pending' })
    expect(invoke).toHaveBeenCalledOnce()
    expect(invoke).toHaveBeenCalledWith(
      'desktop_matrix_exchange_session',
      expect.objectContaining({ tenant_id: tenantId })
    )
    expect(getMatrixSession()).toBeUndefined()
  })

  it('registers and rotates the fallback session in the host before exposing it', async () => {
    const invoke = await setup()
    invoke.mockImplementation(async (command, args) => {
      switch (command) {
        case 'desktop_matrix_sign_out_status':
          return { pending: false }
        case 'desktop_matrix_sso_loopback':
          return {
            ok: true,
            callback_uri: `http://127.0.0.1:49152/espace/callback?state=${String(args?.['state'])}&loginToken=one-use`,
          }
        case 'desktop_matrix_remember_fallback':
          expect(getMatrixSession()).toBeUndefined()
          expect(args).toMatchObject({
            issuer: target.issuer,
            origin: HS,
            device_id: login.device_id,
            access_token: login.access_token,
            refresh_token: login.refresh_token,
          })
          return { ok: true }
        case 'desktop_matrix_refresh_fallback':
          expect(args).not.toHaveProperty('refresh_token')
          return { access_token: 'renewed_access_fixture' }
        default:
          throw new Error('Unexpected command')
      }
    })
    vi.stubGlobal(
      'fetch',
      vi.fn(async () => json(200, login))
    )
    const { signInToMatrixDesktop } = await import('./matrixDesktop')
    const { session } = await signInToMatrixDesktop(
      HS,
      '/workspace',
      SUB,
      undefined,
      undefined,
      target.issuer
    )
    expect(session.refreshToken).toBe('desktop-host-owned')
    await expect(session.refresh(session.refreshToken)).resolves.toEqual({
      accessToken: 'renewed_access_fixture',
    })
    expect(takeMatrixSessionForSignOut()).toBeUndefined()
    expect(getMatrixSession()).toBeUndefined()
  })

  it.each(['disabled', 'unavailable'])(
    'preserves interactive desktop opening for %s only on this explicit sign-in',
    async (outcome) => {
      const invoke = await setup()
      invoke.mockImplementation(async (command: string, args?: Record<string, unknown>) => {
        if (command === 'desktop_matrix_exchange_session') return { outcome }
        if (command === 'desktop_matrix_sso_loopback') {
          return {
            ok: true,
            callback_uri: `http://127.0.0.1:49152/espace/callback?state=${String(args?.['state'])}&loginToken=one-use`,
          }
        }
        throw new Error('Unexpected command')
      })
      vi.stubGlobal(
        'fetch',
        vi.fn(async () => json(200, login))
      )
      const { signInToMatrixDesktop } = await import('./matrixDesktop')
      const { session } = await signInToMatrixDesktop(HS, '/workspace', SUB, target)
      expect(session.userId).toBe(login.user_id)
      expect(invoke.mock.calls.map(([command]) => command)).toEqual([
        'desktop_matrix_exchange_session',
        'desktop_matrix_sso_loopback',
      ])
      expect(sessionStorage.length).toBe(0)
      expect(localStorage.getItem(DEVICE)).toBe(login.device_id)
    }
  )
  it.each([
    'matrix_unauthenticated',
    'matrix_access_ended',
    'matrix_rate_limited',
    'matrix_protocol',
  ])('never falls back or changes realm credentials after %s', async (problem) => {
    const invoke = await setup()
    invoke.mockResolvedValue({ outcome: 'refused', problem })
    const { signInToMatrixDesktop } = await import('./matrixDesktop')
    await expect(signInToMatrixDesktop(HS, '/workspace', SUB, target)).rejects.toMatchObject({
      problem,
    })
    expect(invoke).toHaveBeenCalledOnce()
    expect(invoke.mock.calls[0]?.[0]).toBe('desktop_matrix_exchange_session')
    expect(getMatrixSession()).toBeUndefined()
    expect(sessionStorage.length).toBe(0)
    expect(localStorage.length).toBe(0)
  })
  it('ends only the displayed workspace when access ends and leaves another workspace alone', async () => {
    const invoke = await setup()
    const { signInToMatrixDesktop } = await import('./matrixDesktop')
    const another: MatrixSession = {
      baseUrl: 'https://other.example.org',
      userId: `@${SUB}:other.example.org`,
      deviceId: 'other',
      accessToken: 'other-access',
      refreshToken: 'other-refresh',
      refresh: vi.fn(),
    }
    registerMatrixSession(another)
    invoke.mockResolvedValue({ outcome: 'refused', problem: 'matrix_access_ended' })
    await expect(signInToMatrixDesktop(HS, '/', SUB, target)).rejects.toThrow()
    expect(getMatrixSession()).toBe(another)
    registerMatrixSession({ ...another, baseUrl: HS, userId: login.user_id })
    await expect(signInToMatrixDesktop(HS, '/', SUB, target)).rejects.toThrow()
    expect(getMatrixSession()).toBeUndefined()
  })
  it.each([
    null,
    {},
    { outcome: 'unexpected' },
    { outcome: 'disabled', id_token: 'forbidden' },
    { ...ready, user_id: '@someone-else:acme-sa.kodera.io' },
    { ...ready, device_id: 'bad' },
    { ...ready, base_url: 'https://elsewhere.example.org' },
    { ...ready, access_token: '' },
    { ...ready, refresh_token: 'forbidden' },
  ])('fails closed on malformed host data %#', async (payload) => {
    const invoke = await setup()
    invoke.mockResolvedValue(payload)
    const { signInToMatrixDesktop } = await import('./matrixDesktop')
    await expect(signInToMatrixDesktop(HS, '/workspace', SUB, target)).rejects.toThrow()
    expect(invoke).toHaveBeenCalledOnce()
    expect(getMatrixSession()).toBeUndefined()
  })
  it('the browser never invokes the exchange even when Core advertises it', async () => {
    const invoke = await setup(false)
    const { desktopMatrixExchangeSession } = await import('./desktopMatrixExchange')
    expect(await desktopMatrixExchangeSession(target, SUB)).toBeUndefined()
    let navigated = ''
    beginMatrixSignIn(HS, '/workspace', {
      navigate: (url) => {
        navigated = url
      },
    })
    expect(navigated).toContain('/login/sso/redirect')
    expect(invoke).not.toHaveBeenCalled()
    const { callback } = started()
    const fetch = vi.fn(async () => json(200, login))
    await completeMatrixSignIn(callback, SUB, { fetch, replaceUrl: () => {} })
    await refreshMatrixToken(HS, 'refresh', { fetch })
    await signOutOfMatrix(HS, 'access', { fetch })
    expect(invoke).not.toHaveBeenCalled()
  })
  it('rejects every advertised URL ambiguity before IPC', async () => {
    const invoke = await setup()
    const { desktopMatrixExchangeSession, matrixExchangeOrigin } =
      await import('./desktopMatrixExchange')
    for (const url of [
      target.matrixSessionExchangeUrl.replace('https:', 'http:'),
      target.matrixSessionExchangeUrl.replace('matrix.acme', 'evilacme'),
      `${HS}:443/_kodera/matrix/session`,
      `https://user@matrix.acme-sa.kodera.io/_kodera/matrix/session`,
      `${target.matrixSessionExchangeUrl}?`,
      `${target.matrixSessionExchangeUrl}#`,
      `${target.matrixSessionExchangeUrl}/`,
      `${HS}/a/../_kodera/matrix/session`,
      `${HS}/_kodera/matrix/%73ession`,
    ]) {
      expect(matrixExchangeOrigin(url, target.serverName)).toBeUndefined()
      expect(
        await desktopMatrixExchangeSession({ ...target, matrixSessionExchangeUrl: url }, SUB)
      ).toBeUndefined()
    }
    expect(invoke).not.toHaveBeenCalled()
  })
})
