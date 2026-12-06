import { act, render, screen, waitFor } from '@testing-library/react'
import { StrictMode } from 'react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiProblem } from '../../api/client'
import { confidentialMessages } from '../espace/confidentialMessages'
import type { RoomReply, RoomRequest } from './confidential-room-protocol'
import type * as RoomHttp from './confidential-room-http'
import type * as DeviceWorkerClient from './device-worker-client'
import type { ConfidentialDeviceSnapshot } from './device-worker-client'

const ORG_ID = '00000000-0000-4000-8000-0000000000f0'
const CHANNEL = '00000000-0000-4000-8000-0000000000c1'
const ROOM = '00000000-0000-4000-8000-0000000000e1'
const A = '00000000-0000-4000-8000-00000000000a'
const B = '00000000-0000-4000-8000-00000000000b'
const MEMBER_A = '00000000-0000-4000-8000-0000000000ba'
const ENVELOPE = '00000000-0000-4000-8000-0000000000d1'
const KEY_A = `A${'a'.repeat(42)}=`
const KEY_B = `B${'b'.repeat(42)}=`
const MASTER_B = `M${'m'.repeat(42)}=`

const state = vi.hoisted(() => ({
  snapshot: { phase: 'idle', status: null, code: null } as ConfidentialDeviceSnapshot,
  listeners: new Set<() => void>(),
  requests: [] as RoomRequest[],
  verified: 'signed' as 'signed' | 'missing',
  boundChannel: '00000000-0000-4000-8000-0000000000c1',
  member: true,
  /** Core answers discovery 503: confidential transport is switched off on this server. */
  unavailable: false,
  /** The facade shows `busy` for every room request, as the real one does per RPC. */
  flipBusy: false,
}))
function show(snapshot: ConfidentialDeviceSnapshot) {
  state.snapshot = snapshot
  for (const listener of [...state.listeners]) listener()
}
const device = vi.hoisted(() => ({
  restore: vi.fn(),
  signCreateRoom: vi.fn(),
  signClaimKeyPackage: vi.fn(),
  room: vi.fn(),
  getSnapshot: () => state.snapshot,
  subscribe: (listener: () => void) => {
    state.listeners.add(listener)
    return () => state.listeners.delete(listener)
  },
}))
const http = vi.hoisted(() => ({
  createConfidentialRelayRoom: vi.fn(),
  listConfidentialRoomEnvelopes: vi.fn(),
  sendConfidentialRoomEnvelope: vi.fn(),
  commitConfidentialRoomEpoch: vi.fn(),
  claimConfidentialRoomKeyPackage: vi.fn(),
  readConfidentialOperation: vi.fn(),
  uploadConfidentialCiphertext: vi.fn(),
  downloadConfidentialCiphertext: vi.fn(),
}))
const discovery = vi.hoisted(() => ({ calls: [] as string[] }))
/** The Web Locks API as every tab of one origin shares it: one holder per name at a time. */
const locks = vi.hoisted(() => {
  const tails = new Map<string, Promise<unknown>>()
  const held = new Set<string>()
  return {
    held,
    request(name: string, _options: unknown, step: () => Promise<unknown>) {
      const run = (tails.get(name) ?? Promise.resolve()).then(async () => {
        held.add(name)
        try {
          return await step()
        } finally {
          held.delete(name)
        }
      })
      tails.set(
        name,
        run.catch(() => undefined)
      )
      return run
    },
  }
})

vi.mock('./device-worker-client', async (original) => {
  const { useSyncExternalStore } = await import('react')
  return {
    ...(await original<typeof DeviceWorkerClient>()),
    useConfidentialDevice: () => device,
    useConfidentialDeviceSnapshot: (client: typeof device) =>
      useSyncExternalStore(client.subscribe, client.getSnapshot),
  }
})
vi.mock('./confidential-room-http', async (original) => ({
  ...(await original<typeof RoomHttp>()),
  ...http,
}))
vi.mock('./confidential-discovery-http', () => ({
  discoverConfidentialRoom: vi.fn(async (_org: string, roomOrChannel: string) => {
    discovery.calls.push(roomOrChannel)
    if (state.unavailable)
      throw new ApiProblem({ type: null, status: 503, title: 'Service Unavailable' })
    if (!state.member) throw new ApiProblem({ type: null, status: 404, title: 'Not Found' })
    return {
      roomId: ROOM,
      channelId: state.boundChannel,
      verificationBundles: [
        { deviceId: A, signingKey: KEY_A, masterKey: `N${'n'.repeat(42)}=` },
        { deviceId: B, signingKey: KEY_B, masterKey: MASTER_B },
      ],
    }
  }),
  verifyDiscoveredDevices: vi.fn(async () => [
    { deviceId: A, state: 'signed', revision: 1, code: ['1111', '1111'] },
    {
      deviceId: B,
      state: state.verified,
      revision: 1,
      code: state.verified === 'signed' ? ['4242', '1717'] : null,
    },
  ]),
}))

const { default: ConfidentialChannelPanel } = await import('./ConfidentialChannelPanel')

const admitted: ConfidentialDeviceSnapshot = {
  phase: 'ready',
  status: { version: 2, state: 'admitted', nativeGeneration: 1, hostGeneration: 1 },
  code: null,
}
const message = { text: 'hello from B', attachments: [] }
function reply(request: RoomRequest): RoomReply {
  switch (request.op) {
    case 'identity':
      return { kind: 'identity', deviceId: A, membershipId: MEMBER_A, signingKey: KEY_A }
    case 'create':
    case 'restore':
      return { kind: 'state', epoch: 1, pendingCommit: null, aborted: false }
    case 'marks':
      return { kind: 'marks', confirmed: 0, stop: null }
    case 'history':
      return { kind: 'history', items: [] }
    case 'ingest':
      return {
        kind: 'ingested',
        sequence: request.envelope.sequence,
        result: { type: 'message', senderDeviceId: B, message },
      }
    case 'send':
      return {
        kind: 'sent',
        epoch: 1,
        sendId: '00000000-0000-4000-8000-0000000000aa',
        sendRequestBody: new TextEncoder().encode('{"ciphertext":"opaque"}'),
        message: { text: request.text, attachments: [] },
      }
    default:
      return { kind: 'done' }
  }
}
const page = {
  roomId: ROOM,
  algorithm: 'io.kodera.mls.v1',
  epoch: 1,
  rekeyRequired: false,
  hasMore: false,
  nextAfter: 2,
  devices: [
    { deviceId: A, signingKey: KEY_A, publicKey: new Uint8Array(32) },
    { deviceId: B, signingKey: KEY_B, publicKey: new Uint8Array(32) },
  ],
  envelopes: [
    {
      id: ENVELOPE,
      kind: 'application',
      epoch: 1,
      sequence: 2,
      senderDeviceId: B,
      ciphertext: new Uint8Array(32),
    },
  ],
}

beforeEach(() => {
  localStorage.clear()
  Object.defineProperty(navigator, 'locks', { value: locks, configurable: true })
  state.snapshot = { phase: 'idle', status: null, code: null }
  state.listeners.clear()
  state.requests = []
  state.verified = 'signed'
  state.boundChannel = CHANNEL
  state.member = true
  state.unavailable = false
  state.flipBusy = false
  discovery.calls = []
  device.room.mockImplementation(async (request: RoomRequest) => {
    state.requests.push(request)
    if (state.flipBusy) {
      const before = state.snapshot
      show({ ...before, phase: 'busy' })
      await Promise.resolve()
      show(before)
    }
    return { ok: true, reply: reply(request) }
  })
  device.restore.mockResolvedValue({ ok: false, code: 'absent' })
  device.signCreateRoom.mockResolvedValue({ ok: true, body: new Uint8Array([123, 125]) })
  http.createConfidentialRelayRoom.mockResolvedValue({ roomId: ROOM })
  http.listConfidentialRoomEnvelopes.mockResolvedValue(page)
  http.sendConfidentialRoomEnvelope.mockResolvedValue({
    envelopeId: ENVELOPE,
    sequence: 3,
    epoch: 1,
  })
})
afterEach(() => {
  Reflect.deleteProperty(navigator, 'locks')
  vi.clearAllMocks()
})

const props = {
  boundaryLabels: confidentialMessages.en,
  org: 'acme',
  organisationId: ORG_ID,
  channelId: CHANNEL,
  channelName: 'board',
  language: 'en' as const,
}

describe('the confidential channel panel', () => {
  it('asks to unlock a locked device and never offers a composer', async () => {
    render(<ConfidentialChannelPanel {...props} />)
    expect(screen.getByText('Confidential · keys unavailable')).toBeTruthy()
    expect(screen.queryByRole('textbox')).toBeNull()
    await userEvent.click(screen.getByRole('button', { name: 'Unlock this device' }))
    expect(device.restore).toHaveBeenCalledOnce()
    expect(await screen.findByText(/has no admitted encryption device/)).toBeTruthy()
  })

  it('resolves the room from the channel, exchanges messages and verifies only after codes match', async () => {
    state.snapshot = admitted
    // The real facade turns `busy` during every request; the room must stay mounted.
    state.flipBusy = true
    render(<ConfidentialChannelPanel {...props} />)
    expect(await screen.findByText('hello from B')).toBeTruthy()
    // Core resolved the relay from the channel UUID; no room ID was typed or cached.
    expect(discovery.calls[0]).toBe(CHANNEL)
    expect(Object.keys(localStorage).some((key) => key.includes('relay'))).toBe(false)
    expect(http.listConfidentialRoomEnvelopes.mock.calls[0]![1]).toBe(ROOM)
    // Delivery is acknowledged after the worker stored the plaintext and the page holds it.
    const ops = state.requests.map((request) => request.op)
    expect(ops.indexOf('acknowledge')).toBeGreaterThan(ops.indexOf('ingest'))
    expect(ops.filter((op) => op === 'identity')).toHaveLength(1)

    // A valid bundle is not enough for the verified label.
    expect(
      await screen.findByText('Confidential · end-to-end encrypted · devices not all verified')
    ).toBeTruthy()
    await userEvent.click(screen.getByText('Devices in this room'))
    expect(screen.getByText('4242 1717')).toBeTruthy()
    await userEvent.click(screen.getByRole('button', { name: 'Codes match' }))
    expect(
      await screen.findByText('Confidential · end-to-end encrypted · all devices verified')
    ).toBeTruthy()
    expect(JSON.parse(localStorage.getItem(`kodera.confidential.trust.${ORG_ID}.${A}`)!)).toEqual({
      [B]: MASTER_B,
    })

    await userEvent.type(screen.getByLabelText('Confidential message to #board'), 'secret plan')
    await userEvent.click(screen.getByRole('button', { name: 'Send encrypted' }))
    await screen.findByText('secret plan')
    await waitFor(() => expect(screen.getByText('Delivered')).toBeTruthy())
    const [, roomId, body] = http.sendConfidentialRoomEnvelope.mock.calls[0]!
    expect(roomId).toBe(ROOM)
    // Only the worker's sealed body crosses to the relay; the plaintext never does.
    expect(new TextDecoder().decode(body as Uint8Array)).not.toContain('secret plan')
    await waitFor(() =>
      expect(state.requests.map((request) => request.op)).toContain('record-sent')
    )
    // Sealed files are off: no picker on the composer.
    expect(screen.queryByRole('button', { name: /Attach/ })).toBeNull()
  })

  it('creates the relay with one retained operation key, then opens it through discovery', async () => {
    state.snapshot = admitted
    state.member = false
    http.createConfidentialRelayRoom.mockRejectedValueOnce(new TypeError('network'))
    http.createConfidentialRelayRoom.mockImplementation(async () => {
      state.member = true
      return { roomId: ROOM }
    })
    render(<ConfidentialChannelPanel {...props} />)
    expect(await screen.findByText(/is not in an encrypted room for this channel/)).toBeTruthy()
    expect(screen.getByTestId('confidential-own-device').textContent).toContain(A)
    await userEvent.click(screen.getByRole('button', { name: 'Create encrypted room' }))
    expect(await screen.findByText(/refused the operation/)).toBeTruthy()
    await userEvent.click(screen.getByRole('button', { name: 'Create encrypted room' }))
    expect(device.signCreateRoom).toHaveBeenCalledWith(CHANNEL)
    const keys = http.createConfidentialRelayRoom.mock.calls.map((call) => call[2])
    expect(keys).toHaveLength(2)
    expect(keys[1]).toBe(keys[0])
    expect(await screen.findByText('hello from B')).toBeTruthy()
  })

  it('tells a device to ask for an add when the channel already has a room', async () => {
    state.snapshot = admitted
    state.member = false
    http.createConfidentialRelayRoom.mockRejectedValue(
      new ApiProblem({ type: null, status: 409, title: 'Conflict' })
    )
    render(<ConfidentialChannelPanel {...props} />)
    await userEvent.click(await screen.findByRole('button', { name: 'Create encrypted room' }))
    expect(await screen.findByText(/already has an encrypted room/)).toBeTruthy()
    expect(screen.queryByRole('button', { name: 'Create encrypted room' })).toBeNull()
    expect(screen.getByTestId('confidential-own-device').textContent).toContain(A)
    expect(screen.queryByRole('textbox')).toBeNull()
  })

  it('labels a room with an unverified device and keeps it encrypted', async () => {
    state.snapshot = admitted
    state.verified = 'missing'
    render(
      <ConfidentialChannelPanel {...props} boundaryLabels={confidentialMessages.fr} language="fr" />
    )
    expect(
      await screen.findByText(
        'Confidentiel · chiffré de bout en bout · appareils pas tous vérifiés'
      )
    ).toBeTruthy()
    expect(screen.getByText(/vous n’avez pas vérifié tous les appareils/)).toBeTruthy()
    await userEvent.click(screen.getByText('Appareils du salon'))
    expect(screen.getByText('Pas de preuve de signature croisée valide')).toBeTruthy()
    expect(screen.queryByRole('button', { name: 'Les codes correspondent' })).toBeNull()
  })

  it('pauses sending while the relay requires a rekey', async () => {
    state.snapshot = admitted
    http.listConfidentialRoomEnvelopes.mockResolvedValue({ ...page, rekeyRequired: true })
    render(<ConfidentialChannelPanel {...props} />)
    expect(await screen.findByText(/Sending is paused until an owner rotates/)).toBeTruthy()
    expect(
      (screen.getByRole('button', { name: 'Send encrypted' }) as HTMLButtonElement).disabled
    ).toBe(true)
  })

  it('shows the own device ID while waiting to be added', async () => {
    state.snapshot = admitted
    device.room.mockImplementation(async (request: RoomRequest) => {
      state.requests.push(request)
      if (request.op === 'restore') return { ok: true, reply: { kind: 'refused', code: 'absent' } }
      return { ok: true, reply: reply(request) }
    })
    http.listConfidentialRoomEnvelopes.mockResolvedValue({ ...page, envelopes: [] })
    render(<ConfidentialChannelPanel {...props} />)
    expect(await screen.findByText(/Waiting to be added/)).toBeTruthy()
    expect(screen.getByTestId('confidential-own-device').textContent).toContain(A)
    expect(state.requests.map((request) => request.op)).not.toContain('create')
    await act(async () => {})
  })

  it('retains one claim operation key per room, target and epoch until it is settled', async () => {
    const { channelRoomRelay } = await import('./confidential-channel-room')
    device.signClaimKeyPackage.mockResolvedValue({ ok: true, body: new Uint8Array([123, 125]) })
    http.claimConfidentialRoomKeyPackage.mockResolvedValue({})
    const relay = channelRoomRelay({
      organisationId: ORG_ID,
      channelId: CHANNEL,
      roomId: ROOM,
      deviceId: A,
      membershipId: MEMBER_A,
      device: device as unknown as DeviceWorkerClient.ConfidentialDeviceClient,
    })
    await relay.claim(B, 3)
    await relay.claim(B, 3)
    await relay.claim(B, 4)
    const keys = http.claimConfidentialRoomKeyPackage.mock.calls.map((call) => call[3])
    expect(keys[1]).toBe(keys[0])
    expect(keys[2]).not.toBe(keys[0])
    await relay.settleClaim!(B, 3)
    await relay.claim(B, 3)
    expect(http.claimConfidentialRoomKeyPackage.mock.calls[3]![3]).not.toBe(keys[0])
  })

  it('never reads or uses a settled claim key again, even once Core would answer it accepted', async () => {
    const { channelRoomRelay } = await import('./confidential-channel-room')
    device.signClaimKeyPackage.mockResolvedValue({ ok: true, body: new Uint8Array([123, 125]) })
    const relay = channelRoomRelay({
      organisationId: ORG_ID,
      channelId: CHANNEL,
      roomId: ROOM,
      deviceId: A,
      membershipId: MEMBER_A,
      device: device as unknown as DeviceWorkerClient.ConfidentialDeviceClient,
    })
    // Key A is refused and settled; key B then carries the same signed claim and is accepted.
    http.claimConfidentialRoomKeyPackage.mockRejectedValueOnce(new Error('refused'))
    await expect(relay.claim(B, 7)).rejects.toThrow('refused')
    await relay.settleClaim!(B, 7)
    // Once A's refusal is pruned, Core would read A as accepted (B's claim): A is never read.
    http.readConfidentialOperation.mockResolvedValue({ outcome: 'accepted' })
    const reads = http.readConfidentialOperation.mock.calls.length
    expect(await relay.claimOutcome(B, 7)).toBeNull()
    expect(http.readConfidentialOperation.mock.calls).toHaveLength(reads)
    http.claimConfidentialRoomKeyPackage.mockResolvedValue({})
    await relay.claim(B, 7)
    const keys = http.claimConfidentialRoomKeyPackage.mock.calls.map((call) => call[3])
    expect(keys[1]).not.toBe(keys[0])
    // Only the live key B is ever read again; A stays settled.
    await relay.claimOutcome(B, 7)
    expect(http.readConfidentialOperation.mock.calls.at(-1)![2]).toBe(keys[1])
    expect(
      http.readConfidentialOperation.mock.calls.slice(reads).map((call) => call[2])
    ).not.toContain(keys[0])
  })

  it('refuses a claim whose operation key storage cannot keep, before signing or sending', async () => {
    const { channelRoomRelay, ConfidentialDeviceUnavailableError } =
      await import('./confidential-channel-room')
    device.signClaimKeyPackage.mockResolvedValue({ ok: true, body: new Uint8Array([123, 125]) })
    http.claimConfidentialRoomKeyPackage.mockResolvedValue({})
    const relay = channelRoomRelay({
      organisationId: ORG_ID,
      channelId: CHANNEL,
      roomId: ROOM,
      deviceId: A,
      membershipId: MEMBER_A,
      device: device as unknown as DeviceWorkerClient.ConfidentialDeviceClient,
    })
    const refuse = () => {
      throw new DOMException('quota', 'QuotaExceededError')
    }
    // Storage that throws, and storage that silently drops the write.
    for (const spy of [
      () => vi.spyOn(Storage.prototype, 'setItem').mockImplementation(refuse),
      () => vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => undefined),
    ]) {
      const set = spy()
      try {
        await expect(relay.claim(B, 7)).rejects.toBeInstanceOf(ConfidentialDeviceUnavailableError)
        await expect(relay.claim(B, 7)).rejects.toMatchObject({ code: 'storage' })
      } finally {
        set.mockRestore()
      }
    }
    expect(device.signClaimKeyPackage).not.toHaveBeenCalled()
    expect(http.claimConfidentialRoomKeyPackage).not.toHaveBeenCalled()
    // Once storage keeps the key, the same key is used for every retry.
    await relay.claim(B, 7)
    await relay.claim(B, 7)
    const keys = http.claimConfidentialRoomKeyPackage.mock.calls.map((call) => call[3])
    expect(keys[1]).toBe(keys[0])
  })

  it('shares one claim key across tabs and settles only the key this tab used', async () => {
    const { channelRoomRelay } = await import('./confidential-channel-room')
    device.signClaimKeyPackage.mockResolvedValue({ ok: true, body: new Uint8Array([123, 125]) })
    http.claimConfidentialRoomKeyPackage.mockResolvedValue({})
    const tab = () =>
      channelRoomRelay({
        organisationId: ORG_ID,
        channelId: CHANNEL,
        roomId: ROOM,
        deviceId: A,
        membershipId: MEMBER_A,
        device: device as unknown as DeviceWorkerClient.ConfidentialDeviceClient,
      })
    const [one, two, three] = [tab(), tab(), tab()]
    const slot = `kodera.confidential.claim.${ORG_ID}.${MEMBER_A}.${A}.${ROOM}.${B}.5`
    // Every read, write and removal of a claim slot happens while its lock is held.
    let outside = 0
    const spies = (['getItem', 'setItem', 'removeItem'] as const).map((name) => {
      const real = Storage.prototype[name] as (...args: unknown[]) => unknown
      return vi.spyOn(Storage.prototype, name).mockImplementation(function (
        this: Storage,
        ...args: unknown[]
      ) {
        if (locks.held.size === 0) outside += 1
        return real.apply(this, args)
      } as never)
    })
    /** The test's own look at the slot, not counted as an adapter access. */
    const peek = () => {
      const before = outside
      const value = localStorage.getItem(slot)
      outside = before
      return value
    }
    try {
      await Promise.all([one.claim(B, 5), two.claim(B, 5)])
      const keys = () => http.claimConfidentialRoomKeyPackage.mock.calls.map((call) => call[3])
      expect(keys()[1]).toBe(keys()[0])
      // Tab one used the claim and settles it; tab three then starts a new claim.
      await one.settleClaim!(B, 5)
      expect(peek()).toBeNull()
      await three.claim(B, 5)
      const fresh = keys()[2]
      expect(fresh).not.toBe(keys()[0])
      // Tab two settles late: the slot now holds tab three's key, which stays.
      await two.settleClaim!(B, 5)
      expect(peek()).toBe(fresh)
      expect(outside).toBe(0)
    } finally {
      for (const spy of spies) spy.mockRestore()
    }
    // Without the Web Locks API no key is created, and nothing is signed or sent.
    Reflect.deleteProperty(navigator, 'locks')
    const signed = device.signClaimKeyPackage.mock.calls.length
    await expect(three.claim(B, 6)).rejects.toMatchObject({ code: 'storage' })
    expect(device.signClaimKeyPackage.mock.calls).toHaveLength(signed)
    expect(http.claimConfidentialRoomKeyPackage.mock.calls).toHaveLength(3)
  })

  it('keeps claim keys apart for two admins signed in to the same origin', async () => {
    const { channelRoomRelay } = await import('./confidential-channel-room')
    device.signClaimKeyPackage.mockResolvedValue({ ok: true, body: new Uint8Array([123, 125]) })
    http.claimConfidentialRoomKeyPackage.mockResolvedValue({})
    const C = '00000000-0000-4000-8000-00000000000c'
    const relayOf = (deviceId: string, membershipId: string) =>
      channelRoomRelay({
        organisationId: ORG_ID,
        channelId: CHANNEL,
        roomId: ROOM,
        deviceId,
        membershipId,
        device: device as unknown as DeviceWorkerClient.ConfidentialDeviceClient,
      })
    // Admin one (device A) and admin two (device C) both add B at epoch 9 from one origin.
    const one = relayOf(A, MEMBER_A)
    const two = relayOf(C, '00000000-0000-4000-8000-0000000000bc')
    await one.claim(B, 9)
    await two.claim(B, 9)
    const keys = () => http.claimConfidentialRoomKeyPackage.mock.calls.map((call) => call[3])
    expect(keys()[1]).not.toBe(keys()[0])
    // Admin one settles: admin two's key stays and replays unchanged.
    await one.settleClaim!(B, 9)
    await two.claim(B, 9)
    expect(keys()[2]).toBe(keys()[1])
    // A claim outcome is read with the key this page used, presenting the claim signed again.
    http.readConfidentialOperation.mockResolvedValue({ outcome: 'unknown' })
    const signs = device.signClaimKeyPackage.mock.calls.length
    await two.claimOutcome(B, 9)
    expect(device.signClaimKeyPackage.mock.calls).toHaveLength(signs + 1)
    expect(device.signClaimKeyPackage).toHaveBeenLastCalledWith(ROOM, B, 9)
    expect(http.readConfidentialOperation).toHaveBeenLastCalledWith(
      ORG_ID,
      ROOM,
      keys()[1],
      'claim-key-package',
      new Uint8Array([123, 125])
    )
    // A commit outcome presents the staged signed commit itself, under its operation ID.
    const staged = new Uint8Array([123, 34, 101, 34, 58, 49, 125])
    await two.outcome(keys()[0]!, staged)
    expect(http.readConfidentialOperation).toHaveBeenLastCalledWith(
      ORG_ID,
      ROOM,
      keys()[0],
      'commit-epoch',
      staged
    )
    // A page that never claimed holds no key: no answer, and Core is not asked.
    const calls = http.readConfidentialOperation.mock.calls.length
    expect(await relayOf(A, MEMBER_A).claimOutcome(B, 9)).toBeNull()
    expect(http.readConfidentialOperation.mock.calls).toHaveLength(calls)
  })

  it('keeps a found stop per device and room until it is sealed, and only a known stop', async () => {
    const { channelHaltObligation } = await import('./confidential-channel-room')
    const C = '00000000-0000-4000-8000-00000000000c'
    const of = (deviceId: string) =>
      channelHaltObligation({
        organisationId: ORG_ID,
        membershipId: MEMBER_A,
        deviceId,
        roomId: ROOM,
      })
    const mine = of(A)
    expect(mine.read()).toBeNull()
    expect(mine.write('re-admission-required')).toBe(true)
    // Another tab or a reload of this device reads it; another device of the origin does not.
    expect(of(A).read()).toBe('re-admission-required')
    expect(of(C).read()).toBeNull()
    of(A).clear()
    expect(mine.read()).toBeNull()
    // A value that names no stop is ignored.
    const key = `kodera.confidential.halt.${ORG_ID}.${MEMBER_A}.${A}.${ROOM}`
    globalThis.localStorage.setItem(key, 'ready')
    expect(mine.read()).toBeNull()
    globalThis.localStorage.removeItem(key)
    // Storage that cannot be read may hold a stop: it reads as unreadable, never as none.
    const unreadable = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('denied', 'SecurityError')
    })
    try {
      expect(mine.read()).toBe('unreadable')
    } finally {
      unreadable.mockRestore()
    }
  })

  it('shows an explicit unavailable state when Core has confidential transport off, never a composer', async () => {
    state.snapshot = admitted
    state.unavailable = true
    render(<ConfidentialChannelPanel {...props} />)
    expect(await screen.findByTestId('confidential-relay-unavailable')).toBeTruthy()
    expect(screen.queryByRole('textbox')).toBeNull()
    expect(screen.queryByRole('button', { name: 'Create encrypted room' })).toBeNull()
    expect(screen.queryByRole('button', { name: 'Send encrypted' })).toBeNull()
    expect(http.createConfidentialRelayRoom).not.toHaveBeenCalled()
    expect(http.listConfidentialRoomEnvelopes).not.toHaveBeenCalled()
    expect(http.sendConfidentialRoomEnvelope).not.toHaveBeenCalled()
    expect(state.requests.map((request) => request.op)).not.toContain('create')
  })

  it('never reuses a claim key another page settled, and tombstones one storage cannot remove', async () => {
    const first = await import('./confidential-channel-room')
    // A second page of this origin: its own module, the same storage and locks.
    vi.resetModules()
    const second = await import('./confidential-channel-room')
    device.signClaimKeyPackage.mockResolvedValue({ ok: true, body: new Uint8Array([123, 125]) })
    http.claimConfidentialRoomKeyPackage.mockResolvedValue({})
    const options = {
      organisationId: ORG_ID,
      channelId: CHANNEL,
      roomId: ROOM,
      deviceId: A,
      membershipId: MEMBER_A,
      device: device as unknown as DeviceWorkerClient.ConfidentialDeviceClient,
    }
    const one = first.channelRoomRelay(options)
    const two = second.channelRoomRelay(options)
    const slot = `kodera.confidential.claim.${ORG_ID}.${MEMBER_A}.${A}.${ROOM}.${B}.5`
    const keys = () => http.claimConfidentialRoomKeyPackage.mock.calls.map((call) => call[3])
    await one.claim(B, 5)
    await two.claim(B, 5)
    const used = keys()[0]!
    expect(keys()[1]).toBe(used)
    // Page one settles it. Page two reads it again before any outcome read: nothing is asked.
    await one.settleClaim!(B, 5)
    http.readConfidentialOperation.mockResolvedValue({ outcome: 'accepted' })
    expect(await two.claimOutcome(B, 5)).toBeNull()
    expect(http.readConfidentialOperation).not.toHaveBeenCalled()
    // Even written back into the slot (a stale write), the settled key is never used again.
    localStorage.setItem(slot, used)
    await two.claim(B, 5)
    const fresh = keys()[2]!
    expect(fresh).not.toBe(used)
    // Page two settles its key while storage refuses both the record and the removal: a
    // tombstone takes the key's place, and page one, which knows nothing of it, takes another.
    const set = Storage.prototype.setItem
    const record = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(function (
      this: Storage,
      name: string,
      value: string
    ) {
      if (name === `${slot}.settled`) throw new DOMException('quota', 'QuotaExceededError')
      set.call(this, name, value)
    })
    const remove = vi.spyOn(Storage.prototype, 'removeItem').mockImplementation(() => undefined)
    try {
      await two.settleClaim!(B, 5)
    } finally {
      record.mockRestore()
      remove.mockRestore()
    }
    expect(localStorage.getItem(slot)).toBe(`settled:${fresh}`)
    await one.claim(B, 5)
    const latest = keys()[3]!
    expect([used, fresh]).not.toContain(latest)
    // Storage keeps nothing at all: the settlement fails loudly, and this page still never
    // returns the key on a retry.
    const refuse = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('quota', 'QuotaExceededError')
    })
    const keep = vi.spyOn(Storage.prototype, 'removeItem').mockImplementation(() => undefined)
    try {
      await expect(one.settleClaim!(B, 5)).rejects.toMatchObject({ code: 'storage' })
    } finally {
      refuse.mockRestore()
      keep.mockRestore()
    }
    expect(localStorage.getItem(slot)).toBe(latest)
    await one.claim(B, 5)
    expect([used, fresh, latest]).not.toContain(keys()[4])
  })

  it('sends no claim whose key another page settled while it signed, nor one its caller stopped', async () => {
    const first = await import('./confidential-channel-room')
    vi.resetModules()
    const second = await import('./confidential-channel-room')
    const signed = { ok: true, body: new Uint8Array([123, 125]) }
    device.signClaimKeyPackage.mockResolvedValue(signed)
    http.claimConfidentialRoomKeyPackage.mockResolvedValue({})
    const options = {
      organisationId: ORG_ID,
      channelId: CHANNEL,
      roomId: ROOM,
      deviceId: A,
      membershipId: MEMBER_A,
      device: device as unknown as DeviceWorkerClient.ConfidentialDeviceClient,
    }
    const one = first.channelRoomRelay(options)
    const two = second.channelRoomRelay(options)
    const keys = () => http.claimConfidentialRoomKeyPackage.mock.calls.map((call) => call[3])
    await two.claim(B, 5)
    // Page one takes the same key, and page two settles it while page one signs.
    device.signClaimKeyPackage.mockImplementationOnce(async () => {
      await two.settleClaim!(B, 5)
      return signed
    })
    await expect(one.claim(B, 5)).rejects.toThrow(/settled/)
    expect(http.claimConfidentialRoomKeyPackage).toHaveBeenCalledTimes(1)
    await one.claim(B, 5)
    expect(keys()[1]).not.toBe(keys()[0])
    // The caller's last check (a stop found meanwhile) refuses: nothing is sent.
    await expect(
      one.claim(B, 6, async () => {
        throw new Error('stopped')
      })
    ).rejects.toThrow('stopped')
    expect(http.claimConfidentialRoomKeyPackage).toHaveBeenCalledTimes(2)
  })

  it('asks for the device identity again once a busy facade is free', async () => {
    state.snapshot = admitted
    let refusals = 2
    device.room.mockImplementation(async (request: RoomRequest) => {
      state.requests.push(request)
      if (request.op === 'identity' && refusals > 0) {
        refusals -= 1
        show({ ...admitted, phase: 'busy' })
        setTimeout(() => show(admitted), 10)
        return { ok: false, code: 'busy' }
      }
      return { ok: true, reply: reply(request) }
    })
    render(<ConfidentialChannelPanel {...props} />)
    expect(await screen.findByText('hello from B', undefined, { timeout: 3000 })).toBeTruthy()
    expect(state.requests.filter((request) => request.op === 'identity')).toHaveLength(3)
  })

  it('keeps the room controller open through StrictMode effect replays', async () => {
    // An earlier test's unmounted controller closes one task later: let it land first.
    await act(() => new Promise((resolve) => setTimeout(resolve, 0)))
    state.requests = []
    state.snapshot = admitted
    const view = render(
      <StrictMode>
        <ConfidentialChannelPanel {...props} />
      </StrictMode>
    )
    expect(await screen.findByText('hello from B')).toBeTruthy()
    await userEvent.type(screen.getByLabelText('Confidential message to #board'), 'still open')
    await userEvent.click(screen.getByRole('button', { name: 'Send encrypted' }))
    await waitFor(() => expect(screen.getByText('Delivered')).toBeTruthy())
    expect(state.requests.map((request) => request.op)).not.toContain('close')
    view.unmount()
    await waitFor(() => expect(state.requests.map((request) => request.op)).toContain('close'))
  })

  it('shows a delivered message this device could not keep in its history', async () => {
    state.snapshot = admitted
    device.room.mockImplementation(async (request: RoomRequest) => {
      state.requests.push(request)
      if (request.op === 'record-sent')
        return { ok: true, reply: { kind: 'refused', code: 'storage' } }
      return { ok: true, reply: reply(request) }
    })
    render(<ConfidentialChannelPanel {...props} />)
    await screen.findByText('hello from B')
    await userEvent.type(screen.getByLabelText('Confidential message to #board'), 'unsaved')
    await userEvent.click(screen.getByRole('button', { name: 'Send encrypted' }))
    expect(
      await screen.findByText('Delivered · not kept on this device after a reload')
    ).toBeTruthy()
    expect(screen.queryByText('Delivered')).toBeNull()
  })

  it('stops for good on a re-admission, names the new-device recovery and stops polling', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    const { ConfidentialRoomController } = await import('./confidential-room-controller')
    const sync = vi.spyOn(ConfidentialRoomController.prototype, 'sync')
    try {
      state.snapshot = admitted
      const welcome = {
        id: '00000000-0000-4000-8000-0000000000f3',
        kind: 'welcome',
        epoch: 3,
        sequence: 3,
        senderDeviceId: B,
        ciphertext: new Uint8Array(32),
        roster: page.devices,
      }
      http.listConfidentialRoomEnvelopes.mockResolvedValue({
        ...page,
        epoch: 3,
        nextAfter: 3,
        envelopes: [...page.envelopes, welcome],
      })
      render(<ConfidentialChannelPanel {...props} />)
      expect(await screen.findByText(/added to the room again/)).toBeTruthy()
      expect(screen.getByText(/set up encryption in another browser/)).toBeTruthy()
      // The older group is never used: nothing was read, published or shown from it.
      const ops = () => state.requests.map((request) => request.op)
      expect(ops()).not.toContain('ingest')
      expect(ops()).not.toContain('history')
      expect(ops()).toContain('halt')
      // No action that cannot work: no Retry, no in-browser rejoin, no composer, no add,
      // no verification refresh and no pin from a copy that stopped for good.
      expect(screen.queryByRole('button', { name: 'Retry' })).toBeNull()
      expect(screen.queryByRole('button', { name: /Rejoin/ })).toBeNull()
      expect(screen.queryByLabelText('Confidential message to #board')).toBeNull()
      expect(screen.queryByRole('button', { name: 'Send encrypted' })).toBeNull()
      expect(screen.queryByRole('button', { name: 'Add device' })).toBeNull()
      expect(screen.queryByRole('button', { name: 'Check verification' })).toBeNull()
      expect(screen.queryByRole('button', { name: 'Codes match' })).toBeNull()
      // The panel stops polling a room this browser can no longer follow.
      const polls = sync.mock.calls.length
      const lists = http.listConfidentialRoomEnvelopes.mock.calls.length
      act(() => {
        vi.advanceTimersByTime(30_000)
      })
      expect(sync.mock.calls).toHaveLength(polls)
      expect(http.listConfidentialRoomEnvelopes.mock.calls).toHaveLength(lists)
    } finally {
      sync.mockRestore()
      vi.useRealTimers()
    }
  })

  it.each(['refused', 'thrown'] as const)(
    'treats a re-admission stop the worker could not keep (%s) as a storage failure, not a stop',
    async (mode) => {
      state.snapshot = admitted
      http.listConfidentialRoomEnvelopes.mockResolvedValue({
        ...page,
        epoch: 3,
        nextAfter: 3,
        envelopes: [
          ...page.envelopes,
          {
            id: '00000000-0000-4000-8000-0000000000f5',
            kind: 'welcome',
            epoch: 3,
            sequence: 3,
            senderDeviceId: B,
            ciphertext: new Uint8Array(32),
            roster: page.devices,
          },
        ],
      })
      device.room.mockImplementation(async (request: RoomRequest) => {
        state.requests.push(request)
        if (request.op === 'halt')
          return mode === 'refused'
            ? { ok: true, reply: { kind: 'refused', code: 'storage' } }
            : { ok: false, code: 'unavailable' }
        return { ok: true, reply: reply(request) }
      })
      render(<ConfidentialChannelPanel {...props} />)
      expect(await screen.findByText(/could not keep the data this step needs/)).toBeTruthy()
      // Not terminal: Retry is offered and halts again; nothing of the old group was used.
      expect(screen.getByRole('button', { name: 'Retry' })).toBeTruthy()
      const ops = () => state.requests.map((request) => request.op)
      expect(ops()).not.toContain('ingest')
      expect(ops()).not.toContain('history')
      const halts = ops().filter((op) => op === 'halt').length
      await userEvent.click(screen.getByRole('button', { name: 'Retry' }))
      await waitFor(() => expect(ops().filter((op) => op === 'halt').length).toBe(halts + 1))
      expect(ops()).not.toContain('ingest')
      // Once the worker keeps the seal, Retry stops for good with the re-admission recovery.
      device.room.mockImplementation(async (request: RoomRequest) => {
        state.requests.push(request)
        return { ok: true, reply: reply(request) }
      })
      await userEvent.click(screen.getByRole('button', { name: 'Retry' }))
      expect(await screen.findByText(/added to the room again/)).toBeTruthy()
      expect(screen.queryByRole('button', { name: 'Retry' })).toBeNull()
      expect(ops()).not.toContain('ingest')
      expect(ops()).not.toContain('history')
    }
  )

  it('stops for good when an older membership change cannot be checked, with no Retry', async () => {
    state.snapshot = admitted
    // A migrated room: Core no longer serves the roster of this device's older Welcome.
    http.listConfidentialRoomEnvelopes.mockResolvedValue({
      ...page,
      epoch: 3,
      nextAfter: 3,
      envelopes: [
        {
          id: '00000000-0000-4000-8000-0000000000f4',
          kind: 'welcome',
          epoch: 1,
          sequence: 3,
          senderDeviceId: B,
          ciphertext: new Uint8Array(32),
        },
      ],
    })
    device.room.mockImplementation(async (request: RoomRequest) => {
      state.requests.push(request)
      if (request.op === 'restore') return { ok: true, reply: { kind: 'refused', code: 'absent' } }
      if (request.op === 'join') return { ok: true, reply: { kind: 'refused', code: 'crypto' } }
      return { ok: true, reply: reply(request) }
    })
    render(<ConfidentialChannelPanel {...props} />)
    expect(await screen.findByText(/no longer has the device list/)).toBeTruthy()
    expect(screen.getByText(/set up encryption in another browser/)).toBeTruthy()
    expect(screen.queryByRole('button', { name: 'Retry' })).toBeNull()
    expect(screen.queryByRole('button', { name: 'Send encrypted' })).toBeNull()
    expect(state.requests.map((request) => request.op)).not.toContain('history')
    // The stop is sealed in the worker, so a reload stops too.
    expect(state.requests.find((request) => request.op === 'halt')).toMatchObject({
      stop: 'catch-up-required',
    })
  })

  it('never opens a room Core binds to another channel', async () => {
    state.snapshot = admitted
    state.boundChannel = '00000000-0000-4000-8000-0000000000c2'
    render(<ConfidentialChannelPanel {...props} />)
    expect(await screen.findByText(/another channel/)).toBeTruthy()
    // Refused at resolution: no room surface was mounted to ask discovery again.
    await act(async () => {})
    expect(discovery.calls).toEqual([CHANNEL])
    expect(http.listConfidentialRoomEnvelopes).not.toHaveBeenCalled()
    expect(screen.queryByRole('button', { name: 'Send encrypted' })).toBeNull()
    expect(http.sendConfidentialRoomEnvelope).not.toHaveBeenCalled()
  })
})
