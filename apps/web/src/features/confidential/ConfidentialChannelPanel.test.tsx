import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { StrictMode } from 'react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ApiProblem } from '../../api/client'
import { confidentialMessages } from '../espace/confidentialMessages'
import type { ConfidentialRoomRelay, RoomPort } from './confidential-room-controller'
import { ConfidentialRoomController } from './confidential-room-controller'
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
  retryAfterS: undefined as number | undefined,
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
      throw new ApiProblem({
        type: null,
        status: 503,
        title: 'Service Unavailable',
        ...(state.retryAfterS === undefined ? {} : { retryAfterS: state.retryAfterS }),
      })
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
  state.retryAfterS = undefined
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

  it('stops 5s discovery polling on 503 without Retry-After', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval'] })
    try {
      state.snapshot = admitted
      state.unavailable = true
      render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(screen.getByTestId('confidential-relay-unavailable')).toBeTruthy()
      expect(discovery.calls).toEqual([CHANNEL])
      await act(async () => {
        await vi.advanceTimersByTimeAsync(60_000)
      })
      expect(discovery.calls).toEqual([CHANNEL])
    } finally {
      vi.useRealTimers()
    }
  })

  it('honours Retry-After and backs off on 503 before halting automatic discovery retries', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
    })
    try {
      state.snapshot = admitted
      state.unavailable = true
      state.retryAfterS = 45
      render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(screen.getByTestId('confidential-relay-unavailable')).toBeTruthy()
      expect(discovery.calls).toHaveLength(1)

      // Before 45s Retry-After expires: zero extra discovery calls (no 5s polling).
      await act(async () => {
        await vi.advanceTimersByTimeAsync(44_000)
      })
      expect(discovery.calls).toHaveLength(1)

      // At 45s: retry #1 fires, then backs off to 60s, then 120s, then stops after 3 retries.
      state.retryAfterS = 1
      await act(async () => {
        await vi.advanceTimersByTimeAsync(1_000)
      })
      expect(discovery.calls).toHaveLength(2)

      await act(async () => {
        await vi.advanceTimersByTimeAsync(59_000)
      })
      expect(discovery.calls).toHaveLength(2)

      await act(async () => {
        await vi.advanceTimersByTimeAsync(1_000)
      })
      expect(discovery.calls).toHaveLength(3)

      await act(async () => {
        await vi.advanceTimersByTimeAsync(120_000)
      })
      expect(discovery.calls).toHaveLength(4)

      // After 3 automatic retries, polling halts completely.
      await act(async () => {
        await vi.advanceTimersByTimeAsync(600_000)
      })
      expect(discovery.calls).toHaveLength(4)
    } finally {
      vi.useRealTimers()
    }
  })

  it('stops 5s room sync polling and respects Retry-After when an active room receives 503', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
    })
    try {
      state.snapshot = admitted
      http.listConfidentialRoomEnvelopes.mockRejectedValue(
        new ApiProblem({
          type: 'https://kodera.io/problems/service-unavailable',
          status: 503,
          title: 'Unavailable',
          retryAfterS: 45,
        })
      )
      render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(1)

      await act(async () => {
        await vi.advanceTimersByTimeAsync(44_000)
      })
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(1)

      await act(async () => {
        await vi.advanceTimersByTimeAsync(1_000)
      })
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(2)
    } finally {
      vi.useRealTimers()
    }
  })

  it('bounds discovery 503 retries even when responses are slow or Retry-After is oversized', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
    })
    const { discoverConfidentialRoom } = await import('./confidential-discovery-http')
    const baseImpl = vi.mocked(discoverConfidentialRoom).getMockImplementation()!
    try {
      state.snapshot = admitted
      state.unavailable = true
      state.retryAfterS = 1

      // Slow 40s discovery responses must not overlap or exceed 3 automatic retries.
      const resolvers: Array<() => void> = []
      vi.mocked(discoverConfidentialRoom).mockImplementation(async (org, ch, dev, sig) => {
        await new Promise<void>((resolve) => {
          resolvers.push(resolve)
        })
        return baseImpl(org, ch, dev, sig)
      })

      const view = render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(resolvers).toHaveLength(1)
      expect(discovery.calls).toHaveLength(0)
      // Resolve initial slow 503 after 40s.
      await act(async () => {
        await vi.advanceTimersByTimeAsync(40_000)
        resolvers.shift()?.()
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(discovery.calls).toHaveLength(1)

      // Retry 1 (30s), Retry 2 (60s), Retry 3 (120s), then permanent halt.
      for (const wait of [30_000, 60_000, 120_000]) {
        await act(async () => {
          await vi.advanceTimersByTimeAsync(wait)
        })
        await act(async () => {
          await vi.advanceTimersByTimeAsync(40_000)
          resolvers.shift()?.()
          await vi.advanceTimersByTimeAsync(0)
        })
      }
      expect(discovery.calls).toHaveLength(4)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(600_000)
      })
      expect(discovery.calls).toHaveLength(4)
      view.unmount()

      // Oversized Retry-After (> 1 hour) halts immediately without overflowing 32-bit setTimeout.
      vi.mocked(discoverConfidentialRoom).mockImplementation(baseImpl)
      discovery.calls = []
      state.retryAfterS = 2_592_000
      render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(discovery.calls).toHaveLength(1)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(600_000)
      })
      expect(discovery.calls).toHaveLength(1)
    } finally {
      vi.mocked(discoverConfidentialRoom).mockImplementation(baseImpl)
      vi.useRealTimers()
    }
  })

  it('prevents duplicate sync chains on visibilitychange and resumes 5s polling after manual Retry', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
    })
    const origVisibility = Object.getOwnPropertyDescriptor(document, 'visibilityState')
    let visibility: DocumentVisibilityState = 'visible'
    Object.defineProperty(document, 'visibilityState', {
      configurable: true,
      get: () => visibility,
    })
    try {
      state.snapshot = admitted
      let releaseFirstList!: () => void
      http.listConfidentialRoomEnvelopes
        .mockImplementationOnce(
          () =>
            new Promise((resolve) => {
              releaseFirstList = () =>
                resolve(
                  Promise.reject(
                    new ApiProblem({
                      type: 'https://kodera.io/problems/service-unavailable',
                      status: 503,
                      title: 'Unavailable',
                      retryAfterS: 1,
                    })
                  )
                )
            })
        )
        .mockRejectedValue(
          new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: 1,
          })
        )

      render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(1)

      // Toggling hidden -> visible while sync is in flight must NOT start a second sync chain.
      visibility = 'hidden'
      document.dispatchEvent(new Event('visibilitychange'))
      visibility = 'visible'
      document.dispatchEvent(new Event('visibilitychange'))
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(1)

      // Settle first 503 -> 30s -> 60s -> 120s -> auto-halt (4 calls total).
      await act(async () => {
        releaseFirstList()
        await vi.advanceTimersByTimeAsync(0)
      })
      for (const wait of [30_000, 60_000, 120_000]) {
        await act(async () => {
          await vi.advanceTimersByTimeAsync(wait)
        })
      }
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(4)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(300_000)
      })
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(4)

      // Recover Core and click manual Retry: syncs immediately AND resumes 5s polling.
      http.listConfidentialRoomEnvelopes.mockResolvedValue(page)
      await act(async () => {
        screen.getByRole('button', { name: 'Retry' }).click()
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(5)

      await act(async () => {
        await vi.advanceTimersByTimeAsync(5_000)
      })
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(6)
    } finally {
      if (origVisibility) Object.defineProperty(document, 'visibilityState', origVisibility)
      else delete (document as { visibilityState?: DocumentVisibilityState }).visibilityState
      vi.useRealTimers()
    }
  })

  it('clears intermediate 503 after successful withheld recovery, preserves claim 503 Retry-After, and throttles bound verification 503s', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
    })
    const { discoverConfidentialRoom } = await import('./confidential-discovery-http')
    const baseImpl = vi.mocked(discoverConfidentialRoom).getMockImplementation()!
    try {
      const ciphertextBytes = new Uint8Array(16)
      const ciphertextB64 = btoa(String.fromCharCode(...ciphertextBytes))
      const commitSha256 = Array.from(
        new Uint8Array(await crypto.subtle.digest('SHA-256', ciphertextBytes)),
        (b) => b.toString(16).padStart(2, '0')
      ).join('')
      const parked = {
        id: '00000000-0000-4000-8000-0000000000f8',
        commitRequestBody: new TextEncoder().encode(
          JSON.stringify({ epoch: 1, ciphertext: ciphertextB64 })
        ),
        targets: [{ deviceId: B, publicKey: new Uint8Array(32) }],
      }
      let restoreCalls = 0
      const port: RoomPort = async (request) => {
        if (request.op === 'restore') {
          restoreCalls += 1
          if (restoreCalls === 1) return { kind: 'withheld', epoch: 1, parked }
          if (restoreCalls === 2)
            return {
              kind: 'state',
              epoch: 1,
              pendingCommit: {
                id: parked.id,
                commitRequestBody: parked.commitRequestBody,
                welcome: null,
              },
              aborted: false,
            }
          return { kind: 'state', epoch: 2, pendingCommit: null, aborted: false }
        }
        if (request.op === 'confirm')
          return { kind: 'state', epoch: 2, pendingCommit: null, aborted: false }
        return reply(request)
      }
      const TEST_ROOM = '00000000-0000-4000-8000-0000000000e9'
      const typedPage = {
        ...(page as unknown as RoomHttp.ConfidentialEnvelopePage),
        roomId: TEST_ROOM,
      }
      const makeController = (overrides: Partial<ConfidentialRoomRelay>) => {
        let listCalls = 0
        return new ConfidentialRoomController({
          roomId: TEST_ROOM,
          deviceId: A,
          signingKey: KEY_A,
          channelId: CHANNEL,
          port,
          relay: {
            list: async () => {
              listCalls += 1
              return listCalls === 1
                ? { ...typedPage, devices: [typedPage.devices[0]!] }
                : { ...typedPage, epoch: 2, nextAfter: 3, envelopes: typedPage.envelopes }
            },
            send: async () => {
              throw new Error('unused')
            },
            commit: async () => ({
              epoch: 2,
              commitEnvelopeId: '00000000-0000-4000-8000-0000000000f9',
              commitSequence: 3,
              headSequence: 3,
              commitSha256,
            }),
            outcome: async () => {
              throw new ApiProblem({ type: null, status: 503, title: 'Unavailable' })
            },
            claimOutcome: async () => ({
              outcome: 'accepted',
              operation: 'claim',
              requestEpoch: 1,
              roomEpoch: 1,
              epoch: 1,
              targetDeviceId: B,
            }),
            claim: async () => ({
              deviceId: B,
              publicKey: new Uint8Array(32),
              keyPackage: new Uint8Array(32),
              epoch: 1,
            }),
            upload: async () => {
              throw new Error('unused')
            },
            download: async () => {
              throw new Error('unused')
            },
            verify: async () => ({
              roomId: TEST_ROOM,
              channelId: CHANNEL,
              devices: [
                {
                  deviceId: A,
                  state: 'signed',
                  signingKey: KEY_A,
                  masterKey: null,
                  revision: 1,
                  code: ['1111', '1111'],
                },
              ],
            }),
            ...overrides,
          },
        })
      }

      // 1) Headerless 503 on #decide followed by successful claim + publish clears unavailableRetry.
      const recovered = makeController({})
      const snapshot = await recovered.sync()
      expect(snapshot.phase).toBe('ready')
      expect(snapshot.failure).toBeNull()
      expect(recovered.unavailableRetry).toBeNull()

      // 2) 503 with Retry-After: 3600 on claimOutcome preserves unavailableRetry.
      restoreCalls = 0
      const claimOutcomeBlocked = makeController({
        outcome: async () => ({ operation: 'commit', requestEpoch: 1, outcome: 'unknown' }),
        claimOutcome: async () => {
          throw new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: 3600,
          })
        },
      })
      const blockedSnap = await claimOutcomeBlocked.sync()
      expect(blockedSnap.phase).toBe('error')
      expect(claimOutcomeBlocked.unavailableRetry).toEqual({ retryAfterS: 3600 })

      // 3) Panel keeps 5s envelope polling on bound verification 503, and bound verify backs off.
      state.snapshot = admitted
      http.listConfidentialRoomEnvelopes.mockResolvedValue(page)
      vi.mocked(discoverConfidentialRoom)
        .mockImplementationOnce(baseImpl)
        .mockImplementationOnce(baseImpl)
        .mockRejectedValue(
          new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: 3600,
          })
        )

      render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(1)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(5_000)
      })
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(2)

      const verifySpy = vi.fn().mockRejectedValue(
        new ApiProblem({
          type: 'https://kodera.io/problems/service-unavailable',
          status: 503,
          title: 'Unavailable',
          retryAfterS: 3600,
        })
      )
      const TEST_ROOM_2 = '00000000-0000-4000-8000-0000000000ea'
      const boundRoom = new ConfidentialRoomController({
        roomId: TEST_ROOM_2,
        deviceId: A,
        signingKey: KEY_A,
        channelId: CHANNEL,
        port: async (req) => reply(req),
        relay: {
          list: async () => ({ ...typedPage, roomId: TEST_ROOM_2 }),
          send: async () => ({
            envelopeId: '00000000-0000-4000-8000-0000000000ac',
            epoch: 1,
            sequence: 3,
          }),
          commit: async () => {
            throw new Error('unused')
          },
          outcome: async () => {
            throw new Error('unused')
          },
          claimOutcome: async () => null,
          claim: async () => {
            throw new Error('unused')
          },
          upload: async () => {
            throw new Error('unused')
          },
          download: async () => {
            throw new Error('unused')
          },
          verify: vi
            .fn()
            .mockResolvedValueOnce({
              roomId: TEST_ROOM_2,
              channelId: CHANNEL,
              devices: [
                {
                  deviceId: A,
                  state: 'signed',
                  signingKey: KEY_A,
                  masterKey: null,
                  revision: 1,
                  code: ['1111', '1111'],
                },
              ],
            })
            .mockImplementation(verifySpy),
        },
      })
      await boundRoom.sync()
      await boundRoom.sync()
      await boundRoom.sync()
      expect(verifySpy).toHaveBeenCalledTimes(1)

      // 4) Preserves stricter unavailable delay when commit POST (30s) and outcome (3600s) both 503.
      restoreCalls = 0
      const commitAndOutcome503 = makeController({
        commit: async () => {
          throw new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: 30,
          })
        },
        outcome: async () => {
          throw new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: 3600,
          })
        },
      })
      await commitAndOutcome503.sync()
      expect(commitAndOutcome503.unavailableRetry).toEqual({ retryAfterS: 3600 })

      // 5) Manual refreshVerification runs even after automatic verify halted, keeps auto-poll halted on 503, and clears on recovery.
      const manualVerify = vi
        .fn()
        .mockResolvedValueOnce({
          roomId: TEST_ROOM_2,
          channelId: CHANNEL,
          devices: [
            {
              deviceId: A,
              state: 'signed',
              signingKey: KEY_A,
              masterKey: null,
              revision: 1,
              code: ['1111', '1111'],
            },
          ],
        })
        .mockRejectedValueOnce(new ApiProblem({ type: null, status: 503, title: 'Unavailable' }))
        .mockRejectedValueOnce(
          new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: 30,
          })
        )
        .mockResolvedValueOnce({
          roomId: TEST_ROOM_2,
          channelId: CHANNEL,
          devices: [
            {
              deviceId: A,
              state: 'signed',
              signingKey: KEY_A,
              masterKey: null,
              revision: 2,
              code: ['2222', '2222'],
            },
          ],
        })
      const manualRoom = new ConfidentialRoomController({
        roomId: TEST_ROOM_2,
        deviceId: A,
        signingKey: KEY_A,
        channelId: CHANNEL,
        port: async (req) => reply(req),
        relay: {
          list: async () => ({ ...typedPage, roomId: TEST_ROOM_2 }),
          send: async () => ({
            envelopeId: '00000000-0000-4000-8000-0000000000ac',
            epoch: 1,
            sequence: 3,
          }),
          commit: async () => {
            throw new Error('unused')
          },
          outcome: async () => {
            throw new Error('unused')
          },
          claimOutcome: async () => null,
          claim: async () => {
            throw new Error('unused')
          },
          upload: async () => {
            throw new Error('unused')
          },
          download: async () => {
            throw new Error('unused')
          },
          verify: manualVerify,
        },
      })
      await manualRoom.sync()
      await manualRoom.sync() // automatic verify hits headerless 503 -> halted
      await manualRoom.sync() // skipped because halted
      expect(manualVerify).toHaveBeenCalledTimes(2)
      await manualRoom.refreshVerification() // manual retry runs even when halted, gets 503 (Retry-After: 30)
      expect(manualVerify).toHaveBeenCalledTimes(3)
      await manualRoom.sync() // automatic polling remains halted
      expect(manualVerify).toHaveBeenCalledTimes(3)
      await manualRoom.refreshVerification() // manual retry succeeds -> restores verification
      expect(manualVerify).toHaveBeenCalledTimes(4)
      expect(manualRoom.getSnapshot().verification).toHaveLength(1)

      // 6) Failed manual verification retry with 30s does not shorten an active 3600s auto verify backoff.
      vi.setSystemTime(Date.UTC(2026, 11, 6, 12, 0, 0))
      const boundVerifyBackoff = vi
        .fn()
        .mockResolvedValueOnce({
          roomId: TEST_ROOM_2,
          channelId: CHANNEL,
          devices: [
            {
              deviceId: A,
              state: 'signed',
              signingKey: KEY_A,
              masterKey: null,
              revision: 1,
              code: ['1111', '1111'],
            },
          ],
        })
        .mockRejectedValueOnce(
          new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: 3600,
          })
        )
        .mockRejectedValueOnce(
          new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: 30,
          })
        )
      const backoffRoom = new ConfidentialRoomController({
        roomId: TEST_ROOM_2,
        deviceId: A,
        signingKey: KEY_A,
        channelId: CHANNEL,
        port: async (req) => reply(req),
        relay: {
          list: async () => ({ ...typedPage, roomId: TEST_ROOM_2 }),
          send: async () => ({
            envelopeId: '00000000-0000-4000-8000-0000000000ac',
            epoch: 1,
            sequence: 3,
          }),
          commit: async () => {
            throw new Error('unused')
          },
          outcome: async () => {
            throw new Error('unused')
          },
          claimOutcome: async () => null,
          claim: async () => {
            throw new Error('unused')
          },
          upload: async () => {
            throw new Error('unused')
          },
          download: async () => {
            throw new Error('unused')
          },
          verify: boundVerifyBackoff,
        },
      })
      await backoffRoom.sync()
      await backoffRoom.sync() // automatic verify hits 3600s 503
      expect(boundVerifyBackoff).toHaveBeenCalledTimes(2)
      await backoffRoom.refreshVerification() // manual verify hits 30s 503
      expect(boundVerifyBackoff).toHaveBeenCalledTimes(3)
      vi.advanceTimersByTime(60_000)
      await backoffRoom.sync() // 3600s deadline remains active
      expect(boundVerifyBackoff).toHaveBeenCalledTimes(3)

      // 7) addDevice commit 503 (3600s) + outcome 503 (30s) preserves 3600s and pauses auto sync until manual retry.
      let stagedAdd = false
      const addCommitSpy = vi.fn().mockRejectedValue(
        new ApiProblem({
          type: 'https://kodera.io/problems/service-unavailable',
          status: 503,
          title: 'Unavailable',
          retryAfterS: 3600,
        })
      )
      const addOutcomeSpy = vi.fn().mockRejectedValue(
        new ApiProblem({
          type: 'https://kodera.io/problems/service-unavailable',
          status: 503,
          title: 'Unavailable',
          retryAfterS: 30,
        })
      )
      const addPort: RoomPort = async (req) => {
        if (req.op === 'add') {
          stagedAdd = true
          return {
            kind: 'state',
            epoch: 1,
            pendingCommit: {
              id: parked.id,
              commitRequestBody: parked.commitRequestBody,
              welcome: null,
            },
            aborted: false,
          }
        }
        if (req.op === 'restore' && stagedAdd) {
          return {
            kind: 'state',
            epoch: 1,
            pendingCommit: {
              id: parked.id,
              commitRequestBody: parked.commitRequestBody,
              welcome: null,
            },
            aborted: false,
          }
        }
        return reply(req)
      }
      const addRoom = new ConfidentialRoomController({
        roomId: TEST_ROOM_2,
        deviceId: A,
        signingKey: KEY_A,
        channelId: CHANNEL,
        port: addPort,
        relay: {
          list: async () => ({
            ...typedPage,
            roomId: TEST_ROOM_2,
            devices: [typedPage.devices[0]!],
          }),
          send: async () => {
            throw new Error('unused')
          },
          commit: addCommitSpy,
          outcome: addOutcomeSpy,
          claimOutcome: async () => null,
          claim: async () => ({
            deviceId: B,
            publicKey: new Uint8Array(32),
            keyPackage: new Uint8Array(32),
            epoch: 1,
          }),
          upload: async () => {
            throw new Error('unused')
          },
          download: async () => {
            throw new Error('unused')
          },
          verify: async () => ({
            roomId: TEST_ROOM_2,
            channelId: CHANNEL,
            devices: [
              {
                deviceId: A,
                state: 'signed',
                signingKey: KEY_A,
                masterKey: null,
                revision: 1,
                code: ['1111', '1111'],
              },
            ],
          }),
        },
      })
      await addRoom.sync()
      expect(await addRoom.addDevice(B)).toBe(false)
      expect(addRoom.unavailableRetry).toEqual({ retryAfterS: 3600 })
      expect(addRoom.syncRetryDelayMs).toBe(3_600_000)
      expect(addCommitSpy).toHaveBeenCalledTimes(1)
      expect(addOutcomeSpy).toHaveBeenCalledTimes(1)
      vi.advanceTimersByTime(5_000)
      await addRoom.sync()
      expect(addCommitSpy).toHaveBeenCalledTimes(1)
      expect(addOutcomeSpy).toHaveBeenCalledTimes(1)
      expect(addRoom.unavailableRetry).toEqual({ retryAfterS: 3600 })
      expect(addRoom.syncRetryDelayMs).toBe(3_595_000)
      // Failed manual Retry preserves the remaining deadline for subsequent automatic polls.
      addCommitSpy.mockRejectedValueOnce(new Error('offline'))
      await addRoom.sync({ manual: true })
      expect(addCommitSpy).toHaveBeenCalledTimes(2)
      expect(addRoom.unavailableRetry).toEqual({ retryAfterS: 3600 })
      vi.advanceTimersByTime(10_000)
      await addRoom.sync()
      expect(addCommitSpy).toHaveBeenCalledTimes(2)
      // Short Retry-After: 1 on addDevice still enforces the 30s minimum backoff.
      const shortCommitSpy = vi.fn().mockRejectedValue(
        new ApiProblem({
          type: 'https://kodera.io/problems/service-unavailable',
          status: 503,
          title: 'Unavailable',
          retryAfterS: 1,
        })
      )
      const shortRoom = new ConfidentialRoomController({
        roomId: TEST_ROOM_2,
        deviceId: A,
        signingKey: KEY_A,
        channelId: CHANNEL,
        port: addPort,
        relay: {
          list: async () => ({
            ...typedPage,
            roomId: TEST_ROOM_2,
            devices: [typedPage.devices[0]!],
          }),
          send: async () => {
            throw new Error('unused')
          },
          commit: shortCommitSpy,
          outcome: async () => ({ operation: 'commit', requestEpoch: 1, outcome: 'unknown' }),
          claimOutcome: async () => null,
          claim: async () => ({
            deviceId: B,
            publicKey: new Uint8Array(32),
            keyPackage: new Uint8Array(32),
            epoch: 1,
          }),
          upload: async () => {
            throw new Error('unused')
          },
          download: async () => {
            throw new Error('unused')
          },
          verify: async () => ({
            roomId: TEST_ROOM_2,
            channelId: CHANNEL,
            devices: [
              {
                deviceId: A,
                state: 'signed',
                signingKey: KEY_A,
                masterKey: null,
                revision: 1,
                code: ['1111', '1111'],
              },
            ],
          }),
        },
      })
      stagedAdd = false
      await shortRoom.sync()
      expect(await shortRoom.addDevice(B)).toBe(false)
      expect(shortRoom.syncRetryDelayMs).toBe(30_000)
      vi.advanceTimersByTime(5_000)
      await shortRoom.sync()
      expect(shortCommitSpy).toHaveBeenCalledTimes(1)
    } finally {
      vi.mocked(discoverConfidentialRoom).mockImplementation(baseImpl)
      vi.useRealTimers()
    }
  })

  it('preserves remaining wait across visibility wakes instead of restarting the full interval', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
    })
    const origVis = Object.getOwnPropertyDescriptor(document, 'visibilityState')
    let visState: DocumentVisibilityState = 'visible'
    Object.defineProperty(document, 'visibilityState', {
      configurable: true,
      get: () => visState,
    })
    try {
      state.snapshot = admitted
      http.listConfidentialRoomEnvelopes
        .mockReset()
        .mockRejectedValueOnce(
          new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: 3600,
          })
        )
        .mockResolvedValue(page)
      render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(1)
      visState = 'hidden'
      document.dispatchEvent(new Event('visibilitychange'))
      await act(async () => {
        await vi.advanceTimersByTimeAsync(3_599_000)
      })
      visState = 'visible'
      document.dispatchEvent(new Event('visibilitychange'))
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(1)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(1_000)
      })
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(2)
    } finally {
      if (origVis) Object.defineProperty(document, 'visibilityState', origVis)
      else delete (document as { visibilityState?: DocumentVisibilityState }).visibilityState
      vi.useRealTimers()
    }
  })

  it('resumes 5s polling when AddDevice recovers a stopped room', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
    })
    try {
      const ciphertextBytes = new Uint8Array(16)
      const ciphertextB64 = btoa(String.fromCharCode(...ciphertextBytes))
      const commitSha256 = Array.from(
        new Uint8Array(await crypto.subtle.digest('SHA-256', ciphertextBytes)),
        (b) => b.toString(16).padStart(2, '0')
      ).join('')
      const pendingCommit = {
        id: '00000000-0000-4000-8000-0000000000f7',
        commitRequestBody: new TextEncoder().encode(
          JSON.stringify({ epoch: 1, ciphertext: ciphertextB64 })
        ),
        welcome: null,
      }
      state.snapshot = admitted
      http.listConfidentialRoomEnvelopes.mockResolvedValue({
        ...page,
        devices: [page.devices[0]!],
      })
      let committed = false
      let resolveCommitted: (() => void) | null = null
      const committedPromise = new Promise<void>((resolve) => {
        resolveCommitted = resolve
      })
      device.room.mockImplementation(async (request: RoomRequest) => {
        state.requests.push(request)
        if (request.op === 'add')
          return { ok: true, reply: { kind: 'state', epoch: 1, pendingCommit, aborted: false } }
        if (request.op === 'confirm') {
          committed = true
          resolveCommitted?.()
          return {
            ok: true,
            reply: { kind: 'state', epoch: 2, pendingCommit: null, aborted: false },
          }
        }
        return { ok: true, reply: reply(request) }
      })
      device.signClaimKeyPackage.mockResolvedValue({ ok: true, body: new Uint8Array([1, 2]) })
      http.claimConfidentialRoomKeyPackage
        .mockRejectedValueOnce(new ApiProblem({ type: null, status: 503, title: 'Unavailable' }))
        .mockResolvedValue({
          deviceId: B,
          publicKey: new Uint8Array(32),
          keyPackage: new Uint8Array(32),
          epoch: 1,
        })
      http.readConfidentialOperation.mockResolvedValue({ outcome: 'unknown' })
      http.commitConfidentialRoomEpoch.mockResolvedValue({
        epoch: 2,
        commitEnvelopeId: '00000000-0000-4000-8000-0000000000f6',
        commitSequence: 3,
        headSequence: 3,
        commitSha256,
      })

      render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      const baseCalls = http.listConfidentialRoomEnvelopes.mock.calls.length

      // First AddDevice hits headerless 503 on claim -> next 5s poll hits halted cooldown and stops scheduler.
      fireEvent.click(screen.getByText('Devices in this room'))
      const input = screen.getByLabelText('Device ID to add')
      const addButton = screen.getByRole('button', { name: 'Add device' })
      await act(async () => {
        fireEvent.change(input, { target: { value: B } })
        await vi.advanceTimersByTimeAsync(0)
      })
      await act(async () => {
        fireEvent.click(addButton)
        await vi.advanceTimersByTimeAsync(0)
      })
      await act(async () => {
        await vi.advanceTimersByTimeAsync(15_000)
      })
      // 1 initial sync + 1 #catchUp() inside first AddDevice; 0 polls while stopped.
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(baseCalls + 1)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(60_000)
      })
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(baseCalls + 1)

      // Second AddDevice succeeds -> resumes 5s polling automatically.
      http.listConfidentialRoomEnvelopes.mockImplementation(async () =>
        committed ? { ...page, epoch: 2, nextAfter: 3 } : { ...page, devices: [page.devices[0]!] }
      )
      await act(async () => {
        fireEvent.click(screen.getByRole('button', { name: 'Add device' }))
        await committedPromise
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(committed).toBe(true)
      const afterAddCalls = http.listConfidentialRoomEnvelopes.mock.calls.length
      await act(async () => {
        await vi.advanceTimersByTimeAsync(5_000)
      })
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(afterAddCalls + 1)
    } finally {
      vi.useRealTimers()
    }
  })

  it('keeps automatic retry budget intact across failed manual syncs and commits unbound manual verification 503s', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
    })
    try {
      vi.setSystemTime(Date.UTC(2026, 11, 6, 12, 0, 0))
      const typedPage = {
        ...(page as unknown as RoomHttp.ConfidentialEnvelopePage),
        roomId: ROOM,
      }
      let verifyCalls = 0
      const listSpy = vi
        .fn()
        .mockRejectedValueOnce(
          new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: 1,
          })
        )
        .mockRejectedValueOnce(
          new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: 1,
          })
        )
        .mockRejectedValueOnce(
          new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: 1,
          })
        )
        .mockRejectedValueOnce(new Error('offline'))
        .mockRejectedValueOnce(
          new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: 1,
          })
        )
        .mockResolvedValue(typedPage)

      const ctrl = new ConfidentialRoomController({
        roomId: ROOM,
        deviceId: A,
        signingKey: KEY_A,
        channelId: CHANNEL,
        port: async (req) => reply(req),
        relay: {
          list: listSpy,
          send: async () => ({
            envelopeId: '00000000-0000-4000-8000-0000000000aa',
            epoch: 1,
            sequence: 3,
          }),
          commit: async () => {
            throw new Error('unused')
          },
          outcome: async () => {
            throw new Error('unused')
          },
          claimOutcome: async () => null,
          claim: async () => {
            throw new Error('unused')
          },
          upload: async () => {
            throw new Error('unused')
          },
          download: async () => {
            throw new Error('unused')
          },
          verify: async () => {
            verifyCalls += 1
            if (verifyCalls === 1) {
              throw new ApiProblem({
                type: 'https://kodera.io/problems/service-unavailable',
                status: 503,
                title: 'Unavailable',
                retryAfterS: 1,
              })
            }
            if (verifyCalls === 2) {
              throw new ApiProblem({
                type: 'https://kodera.io/problems/service-unavailable',
                status: 503,
                title: 'Unavailable',
                retryAfterS: 3600,
              })
            }
            return {
              roomId: ROOM,
              channelId: CHANNEL,
              devices: [
                {
                  deviceId: A,
                  state: 'signed',
                  signingKey: KEY_A,
                  masterKey: null,
                  revision: 1,
                  code: ['1111', '1111'],
                },
              ],
            }
          },
        },
      })

      // Unbound auto sync hits verify 503 (1s -> 30s streak 1), then manual refreshVerification hits 503 (3600s).
      await ctrl.sync()
      expect(ctrl.syncRetryDelayMs).toBe(30_000)
      await ctrl.refreshVerification()
      expect(ctrl.syncRetryDelayMs).toBe(3_600_000)
      vi.advanceTimersByTime(30_000)
      await ctrl.sync()
      expect(verifyCalls).toBe(2)

      // Advance past 3600s -> auto sync (streak 2 -> 60s), then 3 manual failures preserve streak 2 (60s) -> next auto advances to 3 (120s).
      vi.advanceTimersByTime(3_570_000)
      await ctrl.sync() // verifyCalls = 3 succeeds; list #1 gets 503 -> automatic streak = 2 (60s)
      expect(ctrl.syncRetryDelayMs).toBe(60_000)
      vi.advanceTimersByTime(60_000)
      await ctrl.sync({ manual: true }) // list #2 503
      await ctrl.sync({ manual: true }) // list #3 503
      await ctrl.sync({ manual: true }) // list #4 offline -> expired 60s, preserves automatic streak=2
      expect(ctrl.syncRetryDelayMs).toBe(60_000)
      vi.advanceTimersByTime(60_000)
      await ctrl.sync() // list #5 auto 503 -> automatic streak = 3 (120s), still not halted
      expect(ctrl.syncRetryDelayMs).toBe(120_000)
    } finally {
      vi.useRealTimers()
    }
  })

  it('allows manual Retry after discovery halts on headerless 503', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
    })
    try {
      state.snapshot = admitted
      state.unavailable = true
      render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(screen.getByTestId('confidential-relay-unavailable')).toBeTruthy()
      expect(discovery.calls).toEqual([CHANNEL])

      // Recover relay and click Retry on the unavailable panel.
      state.unavailable = false
      await act(async () => {
        fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(discovery.calls).toEqual([CHANNEL, CHANNEL, ROOM])
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(1)
    } finally {
      vi.useRealTimers()
    }
  })

  it('preserves channel-mismatch on addDevice and prevents manual sync or discovery Retry from weakening limits', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
    })
    try {
      vi.setSystemTime(Date.UTC(2026, 11, 6, 12, 0, 0))
      const typedPage = {
        ...(page as unknown as RoomHttp.ConfidentialEnvelopePage),
        roomId: ROOM,
      }
      // 1) addDevice preserves channel-mismatch and returns false when post-add verify reports another channel.
      let verifyCount = 0
      const mismatchRoom = new ConfidentialRoomController({
        roomId: ROOM,
        deviceId: A,
        signingKey: KEY_A,
        channelId: CHANNEL,
        port: async (req) => {
          if (req.op === 'confirm')
            return { kind: 'state', epoch: 2, pendingCommit: null, aborted: false }
          if (req.op === 'add') {
            return {
              kind: 'state',
              epoch: 1,
              pendingCommit: {
                id: '00000000-0000-4000-8000-0000000000f5',
                commitRequestBody: new TextEncoder().encode(
                  JSON.stringify({
                    epoch: 1,
                    ciphertext: btoa(String.fromCharCode(...new Uint8Array(16))),
                  })
                ),
                welcome: null,
              },
              aborted: false,
            }
          }
          return reply(req)
        },
        relay: {
          list: async () => ({ ...typedPage, devices: [typedPage.devices[0]!] }),
          send: async () => ({
            envelopeId: '00000000-0000-4000-8000-0000000000aa',
            epoch: 1,
            sequence: 3,
          }),
          commit: async () => ({
            epoch: 2,
            commitEnvelopeId: '00000000-0000-4000-8000-0000000000f4',
            commitSequence: 3,
            headSequence: 3,
            commitSha256: Array.from(
              new Uint8Array(await crypto.subtle.digest('SHA-256', new Uint8Array(16))),
              (b) => b.toString(16).padStart(2, '0')
            ).join(''),
          }),
          outcome: async () => ({ operation: 'commit', requestEpoch: 1, outcome: 'unknown' }),
          claimOutcome: async () => null,
          claim: async () => ({
            deviceId: B,
            publicKey: new Uint8Array(32),
            keyPackage: new Uint8Array(32),
            epoch: 1,
          }),
          upload: async () => {
            throw new Error('unused')
          },
          download: async () => {
            throw new Error('unused')
          },
          verify: async () => {
            verifyCount += 1
            return {
              roomId: ROOM,
              channelId: verifyCount === 1 ? CHANNEL : '00000000-0000-4000-8000-0000000000c9',
              devices: [
                {
                  deviceId: A,
                  state: 'signed',
                  signingKey: KEY_A,
                  masterKey: null,
                  revision: 1,
                  code: ['1111', '1111'],
                },
              ],
            }
          },
        },
      })
      await mismatchRoom.sync()
      expect(await mismatchRoom.addDevice(B)).toBe(false)
      expect(mismatchRoom.getSnapshot().phase).toBe('error')
      expect(mismatchRoom.getSnapshot().failure).toBe('channel-mismatch')

      // 2) Manual sync({ manual: true }) calling nested #verify does not exhaust automatic verification retries.
      const boundVerifySpy = vi
        .fn()
        .mockResolvedValueOnce({
          roomId: ROOM,
          channelId: CHANNEL,
          devices: [
            {
              deviceId: A,
              state: 'signed',
              signingKey: KEY_A,
              masterKey: null,
              revision: 1,
              code: ['1111', '1111'],
            },
          ],
        })
        .mockRejectedValueOnce(
          new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: 1,
          })
        )
        .mockRejectedValueOnce(
          new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: 1,
          })
        )
        .mockRejectedValueOnce(
          new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: 1,
          })
        )
        .mockRejectedValueOnce(
          new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: 1,
          })
        )
        .mockResolvedValueOnce({
          roomId: ROOM,
          channelId: CHANNEL,
          devices: [
            {
              deviceId: A,
              state: 'signed',
              signingKey: KEY_A,
              masterKey: null,
              revision: 2,
              code: ['2222', '2222'],
            },
          ],
        })
      const manualVerifyRoom = new ConfidentialRoomController({
        roomId: ROOM,
        deviceId: A,
        signingKey: KEY_A,
        channelId: CHANNEL,
        port: async (req) => reply(req),
        relay: {
          list: async () => typedPage,
          send: async () => ({
            envelopeId: '00000000-0000-4000-8000-0000000000aa',
            epoch: 1,
            sequence: 3,
          }),
          commit: async () => {
            throw new Error('unused')
          },
          outcome: async () => {
            throw new Error('unused')
          },
          claimOutcome: async () => null,
          claim: async () => {
            throw new Error('unused')
          },
          upload: async () => {
            throw new Error('unused')
          },
          download: async () => {
            throw new Error('unused')
          },
          verify: boundVerifySpy,
        },
      })
      await manualVerifyRoom.sync()
      for (let i = 0; i < 4; i++) {
        vi.advanceTimersByTime(60_000)
        await manualVerifyRoom.sync({ manual: true })
      }
      expect(boundVerifySpy).toHaveBeenCalledTimes(5)
      vi.advanceTimersByTime(60_000)
      await manualVerifyRoom.sync()
      expect(boundVerifySpy).toHaveBeenCalledTimes(6)
      expect(manualVerifyRoom.getSnapshot().verification).toHaveLength(1)

      // 3) Failed discovery Retry preserves an active 3600s deadline instead of restarting at 30s.
      const { discoverConfidentialRoom } = await import('./confidential-discovery-http')
      const baseImpl = vi.mocked(discoverConfidentialRoom).getMockImplementation()!
      try {
        let attempt = 0
        vi.mocked(discoverConfidentialRoom).mockImplementation(async (_orgId, target) => {
          attempt += 1
          discovery.calls.push(target)
          throw new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterS: attempt === 1 ? 3600 : 1,
          })
        })
        discovery.calls = []
        state.snapshot = admitted
        render(<ConfidentialChannelPanel {...props} />)
        await act(async () => {
          await vi.advanceTimersByTimeAsync(0)
        })
        expect(discovery.calls).toEqual([CHANNEL])
        await act(async () => {
          fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
          await vi.advanceTimersByTimeAsync(0)
        })
        expect(discovery.calls).toEqual([CHANNEL, CHANNEL])
        await act(async () => {
          await vi.advanceTimersByTimeAsync(300_000)
        })
        expect(discovery.calls).toEqual([CHANNEL, CHANNEL])
      } finally {
        vi.mocked(discoverConfidentialRoom).mockImplementation(baseImpl)
      }
    } finally {
      vi.useRealTimers()
    }
  })

  it('keeps Retry available on offline discovery failure after halt and discards queued retries on mismatch', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
    })
    const { discoverConfidentialRoom } = await import('./confidential-discovery-http')
    const baseImpl = vi.mocked(discoverConfidentialRoom).getMockImplementation()!
    try {
      // 1) Headerless 503 -> manual Retry fails offline -> Retry remains visible, Create stays hidden, zero timers; Retry recovers.
      let phaseAttempt = 0
      vi.mocked(discoverConfidentialRoom).mockImplementation(async (org, target, dev, sig) => {
        phaseAttempt += 1
        if (phaseAttempt <= 2) {
          discovery.calls.push(target)
          if (phaseAttempt === 1)
            throw new ApiProblem({ type: null, status: 503, title: 'Unavailable' })
          throw new Error('offline')
        }
        return baseImpl(org, target, dev, sig)
      })
      discovery.calls = []
      state.snapshot = admitted
      const firstView = render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      await act(async () => {
        fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(screen.queryByRole('button', { name: 'Create encrypted room' })).toBeNull()
      expect(screen.getByRole('button', { name: 'Retry' })).toBeTruthy()
      await act(async () => {
        await vi.advanceTimersByTimeAsync(86_400_000)
      })
      expect(discovery.calls).toEqual([CHANNEL, CHANNEL])
      await act(async () => {
        fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(1)
      firstView.unmount()

      // 2) Two quick Retry clicks while request resolves to mismatch discard the queued retry.
      let releaseSecond!: () => void
      let queuedAttempt = 0
      vi.mocked(discoverConfidentialRoom).mockImplementation(async (org, target, dev, sig) => {
        queuedAttempt += 1
        if (queuedAttempt === 1) {
          discovery.calls.push(target)
          throw new ApiProblem({ type: null, status: 503, title: 'Unavailable' })
        }
        if (queuedAttempt === 2) {
          await new Promise<void>((resolve) => {
            releaseSecond = resolve
          })
          state.boundChannel = '00000000-0000-4000-8000-0000000000c9'
          return baseImpl(org, target, dev, sig)
        }
        discovery.calls.push(target)
        throw new Error('offline')
      })
      discovery.calls = []
      render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      const retryBtn = screen.getByRole('button', { name: 'Retry' })
      fireEvent.click(retryBtn)
      fireEvent.click(retryBtn)
      await act(async () => {
        releaseSecond()
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(discovery.calls).toEqual([CHANNEL, CHANNEL])
      expect(screen.getByText(/another channel/)).toBeTruthy()
      expect(screen.queryByRole('button', { name: 'Create encrypted room' })).toBeNull()
    } finally {
      vi.mocked(discoverConfidentialRoom).mockImplementation(baseImpl)
      vi.useRealTimers()
    }
  })

  it('aborts a stalled pre-create discovery lookup and opens the room right after create', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
    })
    const { discoverConfidentialRoom } = await import('./confidential-discovery-http')
    const baseImpl = vi.mocked(discoverConfidentialRoom).getMockImplementation()!
    try {
      state.snapshot = admitted
      state.member = false
      let stalledSignal: AbortSignal | undefined
      let calls = 0
      vi.mocked(discoverConfidentialRoom).mockImplementation(async (org, target, dev, sig) => {
        calls += 1
        if (calls === 2) {
          stalledSignal = sig
          return await new Promise<never>(() => {})
        }
        return baseImpl(org, target, dev, sig)
      })
      http.createConfidentialRelayRoom.mockImplementation(async () => {
        state.member = true
        return { roomId: ROOM }
      })
      render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      // Advance 5s so the second discovery poll starts and hangs.
      await act(async () => {
        await vi.advanceTimersByTimeAsync(5_000)
      })
      expect(calls).toBe(2)
      expect(stalledSignal?.aborted).toBe(false)

      // Completing Create aborts the hung lookup and opens the room immediately.
      await act(async () => {
        fireEvent.click(screen.getByRole('button', { name: 'Create encrypted room' }))
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(stalledSignal?.aborted).toBe(true)
      expect(calls).toBe(4)
      expect(screen.queryByRole('button', { name: 'Create encrypted room' })).toBeNull()
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(1)
    } finally {
      vi.mocked(discoverConfidentialRoom).mockImplementation(baseImpl)
      vi.useRealTimers()
    }
  })

  it('offers Retry if post-create discovery stalls and prevents manual addDevice 503s from exhausting auto sync', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
    })
    const { discoverConfidentialRoom } = await import('./confidential-discovery-http')
    const baseImpl = vi.mocked(discoverConfidentialRoom).getMockImplementation()!
    try {
      vi.setSystemTime(Date.UTC(2026, 11, 6, 12, 0, 0))
      state.snapshot = admitted
      state.member = false
      let postCreateSignal: AbortSignal | undefined
      let calls = 0
      vi.mocked(discoverConfidentialRoom).mockImplementation(async (org, target, dev, sig) => {
        calls += 1
        if (calls === 2) {
          postCreateSignal = sig
          return await new Promise<never>(() => {})
        }
        return baseImpl(org, target, dev, sig)
      })
      http.createConfidentialRelayRoom.mockImplementation(async () => {
        state.member = true
        return { roomId: ROOM }
      })
      const createView = render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      await act(async () => {
        fireEvent.click(screen.getByRole('button', { name: 'Create encrypted room' }))
        await vi.advanceTimersByTimeAsync(0)
      })
      // Replacement lookup is stalled: Create stays disabled while Retry supersedes it cleanly.
      expect(
        (screen.getByRole('button', { name: 'Create encrypted room' }) as HTMLButtonElement)
          .disabled
      ).toBe(true)
      const retryButton = screen.getByRole('button', { name: 'Retry' })
      await act(async () => {
        fireEvent.click(retryButton)
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(postCreateSignal?.aborted).toBe(true)
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(1)
      createView.unmount()

      // 4 user-initiated addDevice calls hitting 503 (Retry-After: 1) do not halt automatic room sync.
      const typedPage = {
        ...(page as unknown as RoomHttp.ConfidentialEnvelopePage),
        roomId: ROOM,
      }
      const listSpy = vi.fn().mockResolvedValue({ ...typedPage, devices: [typedPage.devices[0]!] })
      const addCtrl = new ConfidentialRoomController({
        roomId: ROOM,
        deviceId: A,
        signingKey: KEY_A,
        channelId: CHANNEL,
        port: async (req) => reply(req),
        relay: {
          list: listSpy,
          send: async () => ({
            envelopeId: '00000000-0000-4000-8000-0000000000aa',
            epoch: 1,
            sequence: 3,
          }),
          commit: async () => {
            throw new Error('unused')
          },
          outcome: async () => {
            throw new Error('unused')
          },
          claimOutcome: async () => null,
          claim: async () => {
            throw new ApiProblem({
              type: 'https://kodera.io/problems/service-unavailable',
              status: 503,
              title: 'Unavailable',
              retryAfterS: 1,
            })
          },
          upload: async () => {
            throw new Error('unused')
          },
          download: async () => {
            throw new Error('unused')
          },
          verify: async () => ({
            roomId: ROOM,
            channelId: CHANNEL,
            devices: [
              {
                deviceId: A,
                state: 'signed',
                signingKey: KEY_A,
                masterKey: null,
                revision: 1,
                code: ['1111', '1111'],
              },
            ],
          }),
        },
      })
      await addCtrl.sync()
      const baseline = listSpy.mock.calls.length
      for (let i = 0; i < 4; i++) {
        expect(await addCtrl.addDevice(B)).toBe(false)
        expect(addCtrl.syncRetryDelayMs).toBe(30_000)
      }
      vi.advanceTimersByTime(86_400_000)
      await addCtrl.sync()
      expect(listSpy.mock.calls.length).toBeGreaterThan(baseline + 4)

      // Retry supersedes a hung replacement lookup even from unavailable, and exists recovers within 2 minutes.
      state.snapshot = admitted
      state.member = false
      let hungSignal: AbortSignal | undefined
      let unavailCalls = 0
      vi.mocked(discoverConfidentialRoom).mockImplementation(async (org, target, dev, sig) => {
        unavailCalls += 1
        if (unavailCalls === 2) {
          throw new ApiProblem({ type: null, status: 503, title: 'Unavailable' })
        }
        if (unavailCalls === 3) {
          hungSignal = sig
          return await new Promise<never>(() => {})
        }
        return baseImpl(org, target, dev, sig)
      })
      let releaseCreate!: () => void
      http.createConfidentialRelayRoom.mockImplementationOnce(
        () =>
          new Promise<{ roomId: string }>((resolve) => {
            releaseCreate = () => {
              state.member = true
              resolve({ roomId: ROOM })
            }
          })
      )
      http.listConfidentialRoomEnvelopes.mockClear()
      const unavailView = render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      fireEvent.click(screen.getByRole('button', { name: 'Create encrypted room' }))
      await act(async () => {
        await vi.advanceTimersByTimeAsync(5_000)
      })
      expect(screen.getByTestId('confidential-relay-unavailable')).toBeTruthy()
      await act(async () => {
        releaseCreate()
        await vi.advanceTimersByTimeAsync(0)
      })
      await act(async () => {
        fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(hungSignal?.aborted).toBe(true)
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(1)
      unavailView.unmount()

      // Existing-room view recovers after replacement lookup stalls via bounded timeout.
      let existsCalls = 0
      let existsHungSignal: AbortSignal | undefined
      state.member = false
      vi.mocked(discoverConfidentialRoom).mockImplementation(async (org, target, dev, sig) => {
        existsCalls += 1
        if (existsCalls === 2) {
          existsHungSignal = sig
          return await new Promise<never>(() => {})
        }
        return baseImpl(org, target, dev, sig)
      })
      http.createConfidentialRelayRoom.mockRejectedValueOnce(
        new ApiProblem({ type: null, status: 409, title: 'Conflict' })
      )
      http.listConfidentialRoomEnvelopes.mockClear()
      render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      await act(async () => {
        fireEvent.click(screen.getByRole('button', { name: 'Create encrypted room' }))
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(screen.getByRole('button', { name: 'Retry' })).toBeTruthy()
      state.member = true
      await act(async () => {
        await vi.advanceTimersByTimeAsync(120_000)
      })
      expect(existsHungSignal?.aborted).toBe(true)
      expect(http.listConfidentialRoomEnvelopes).toHaveBeenCalledTimes(1)
    } finally {
      vi.mocked(discoverConfidentialRoom).mockImplementation(baseImpl)
      vi.useRealTimers()
    }
  })

  it('stops send() replay on 503, honours Retry-After, and halts automatic polling on headerless 503', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
    })
    try {
      vi.setSystemTime(Date.UTC(2026, 11, 6, 12, 0, 0))
      const typedPage = {
        ...(page as unknown as RoomHttp.ConfidentialEnvelopePage),
        roomId: ROOM,
      }
      const listSpy = vi.fn().mockResolvedValue(typedPage)
      let sendCalls = 0
      const sendSpy = vi.fn(async () => {
        sendCalls += 1
        if (sendCalls === 1) {
          throw new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
            retryAfterHeader: '120',
          })
        }
        if (sendCalls === 2) {
          throw new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
          })
        }
        if (sendCalls === 3) {
          throw new ApiProblem({
            type: 'https://kodera.io/problems/rate-limited',
            status: 429,
            title: 'Rate limited',
            retryAfterHeader: '120',
          })
        }
        return {
          envelopeId: '00000000-0000-4000-8000-0000000000aa',
          epoch: 1,
          sequence: 4,
        }
      })
      const ctrl = new ConfidentialRoomController({
        roomId: ROOM,
        deviceId: A,
        signingKey: KEY_A,
        channelId: CHANNEL,
        port: async (req) => reply(req),
        relay: {
          list: listSpy,
          send: sendSpy,
          commit: async () => {
            throw new Error('unused')
          },
          outcome: async () => {
            throw new Error('unused')
          },
          claimOutcome: async () => null,
          claim: async () => {
            throw new Error('unused')
          },
          upload: async () => {
            throw new Error('unused')
          },
          download: async () => {
            throw new Error('unused')
          },
          verify: async () => ({
            roomId: ROOM,
            channelId: CHANNEL,
            devices: [
              {
                deviceId: A,
                state: 'signed',
                signingKey: KEY_A,
                masterKey: null,
                revision: 1,
                code: ['1111', '1111'],
              },
            ],
          }),
        },
      })

      await ctrl.sync()
      expect(ctrl.getSnapshot().phase).toBe('ready')
      listSpy.mockClear()

      expect(await ctrl.send('hello')).toBe(false)
      expect(sendCalls).toBe(1)
      expect(ctrl.syncRetryDelayMs).toBe(120_000)

      await ctrl.sync()
      expect(listSpy).not.toHaveBeenCalled()

      expect(await ctrl.send('hello-2')).toBe(false)
      expect(sendCalls).toBe(2)
      expect(ctrl.syncRetryDelayMs).toBeNull()

      expect(await ctrl.send('hello-3')).toBe(false)
      expect(sendCalls).toBe(3)

      expect(await ctrl.send('hello-4')).toBe(true)
      expect(sendCalls).toBe(4)
      expect(ctrl.syncRetryDelayMs).toBeUndefined()
    } finally {
      vi.useRealTimers()
    }
  })

  it('honours 503 Retry-After and headerless halt from room creation in discovery polling', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
    })
    try {
      state.snapshot = admitted
      state.member = false
      state.unavailable = false
      http.createConfidentialRelayRoom.mockRejectedValueOnce(
        new ApiProblem({
          type: 'https://kodera.io/problems/service-unavailable',
          status: 503,
          title: 'Unavailable',
          retryAfterHeader: '120',
        })
      )
      const view = render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(discovery.calls).toHaveLength(1)

      await act(async () => {
        fireEvent.click(screen.getByRole('button', { name: 'Create encrypted room' }))
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(screen.getByTestId('confidential-relay-unavailable')).toBeTruthy()

      await act(async () => {
        await vi.advanceTimersByTimeAsync(119_000)
      })
      expect(discovery.calls).toHaveLength(1)

      await act(async () => {
        await vi.advanceTimersByTimeAsync(1_000)
      })
      expect(discovery.calls).toHaveLength(2)
      view.unmount()

      // Headerless 503 on create halts automatic discovery until manual Retry.
      discovery.calls.length = 0
      http.createConfidentialRelayRoom.mockRejectedValueOnce(
        new ApiProblem({
          type: 'https://kodera.io/problems/service-unavailable',
          status: 503,
          title: 'Unavailable',
        })
      )
      render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(discovery.calls).toHaveLength(1)

      await act(async () => {
        fireEvent.click(screen.getByRole('button', { name: 'Create encrypted room' }))
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(screen.getByTestId('confidential-relay-unavailable')).toBeTruthy()

      await act(async () => {
        await vi.advanceTimersByTimeAsync(300_000)
      })
      expect(discovery.calls).toHaveLength(1)

      state.member = true
      await act(async () => {
        fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(discovery.calls).toEqual([CHANNEL, CHANNEL, ROOM])
    } finally {
      vi.useRealTimers()
    }
  })

  it('honours a local stop written during relay halt with zero relay requests and drops cached verification on send 503', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
    })
    try {
      vi.setSystemTime(Date.UTC(2026, 11, 6, 12, 0, 0))
      state.snapshot = admitted
      state.member = true
      state.unavailable = false
      http.sendConfidentialRoomEnvelope.mockRejectedValueOnce(
        new ApiProblem({
          type: 'https://kodera.io/problems/service-unavailable',
          status: 503,
          title: 'Unavailable',
        })
      )
      const view = render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(screen.getByRole('button', { name: 'Send encrypted' })).toBeTruthy()

      await act(async () => {
        fireEvent.change(screen.getByLabelText('Confidential message to #board'), {
          target: { value: 'hello during outage' },
        })
        fireEvent.click(screen.getByRole('button', { name: 'Send encrypted' }))
        await vi.advanceTimersByTimeAsync(0)
      })

      localStorage.setItem(
        `kodera.confidential.halt.${ORG_ID}.${MEMBER_A}.${A}.${ROOM}`,
        're-admission-required'
      )
      http.listConfidentialRoomEnvelopes.mockClear()

      await act(async () => {
        await vi.advanceTimersByTimeAsync(5_000)
      })
      expect(http.listConfidentialRoomEnvelopes).not.toHaveBeenCalled()
      expect(screen.queryByRole('button', { name: 'Send encrypted' })).toBeNull()
      view.unmount()
      localStorage.clear()

      // Send 503 drops cached verification so a stale "all devices verified" boundary never sticks.
      const typedPage = {
        ...(page as unknown as RoomHttp.ConfidentialEnvelopePage),
        roomId: ROOM,
      }
      const listSpy = vi.fn().mockResolvedValue(typedPage)
      let sendCalls = 0
      let masterKey = `M${'m'.repeat(42)}=`
      const ctrl = new ConfidentialRoomController({
        roomId: ROOM,
        deviceId: A,
        signingKey: KEY_A,
        channelId: CHANNEL,
        port: async (req) => reply(req),
        relay: {
          list: listSpy,
          send: async () => {
            sendCalls += 1
            if (sendCalls === 1) {
              throw new ApiProblem({
                type: 'https://kodera.io/problems/service-unavailable',
                status: 503,
                title: 'Unavailable',
              })
            }
            return {
              envelopeId: '00000000-0000-4000-8000-0000000000aa',
              epoch: 1,
              sequence: 4,
            }
          },
          commit: async () => {
            throw new Error('unused')
          },
          outcome: async () => {
            throw new Error('unused')
          },
          claimOutcome: async () => null,
          claim: async () => {
            throw new Error('unused')
          },
          upload: async () => {
            throw new Error('unused')
          },
          download: async () => {
            throw new Error('unused')
          },
          verify: async () => ({
            roomId: ROOM,
            channelId: CHANNEL,
            devices: [
              {
                deviceId: A,
                state: 'signed',
                signingKey: KEY_A,
                masterKey: null,
                revision: 1,
                code: ['1111', '1111'],
              },
              {
                deviceId: B,
                state: 'signed',
                signingKey: KEY_B,
                masterKey,
                revision: 1,
                code: ['4242', '1717'],
              },
            ],
          }),
        },
      })
      await ctrl.sync()
      expect(ctrl.trustDevice(B)).toBe(true)
      expect(ctrl.getSnapshot().boundary).toBe('confidential-verified')

      masterKey = `N${'n'.repeat(42)}=`
      expect(await ctrl.send('hi')).toBe(false)
      expect(ctrl.getSnapshot().verification).toEqual([])
      expect(ctrl.getSnapshot().boundary).toBe('confidential-unverified')

      expect(await ctrl.send('retry')).toBe(true)
      expect(ctrl.getSnapshot().boundary).toBe('confidential-unverified')

      await ctrl.sync()
      expect(ctrl.getSnapshot().boundary).toBe('confidential-unverified')

      // Manual refreshVerification while polling is halted does not re-enable confidential-verified;
      // manual sync() clears the halt and restores verified status when keys still match.
      masterKey = `M${'m'.repeat(42)}=`
      await ctrl.sync({ manual: true })
      expect(ctrl.getSnapshot().boundary).toBe('confidential-verified')
      sendCalls = 0
      expect(await ctrl.send('halt-again')).toBe(false)
      expect(ctrl.syncRetryDelayMs).toBeNull()
      expect(ctrl.getSnapshot().boundary).toBe('confidential-unverified')

      await ctrl.refreshVerification()
      expect(ctrl.getSnapshot().verification).toEqual([])
      expect(ctrl.getSnapshot().boundary).toBe('confidential-unverified')

      await ctrl.sync()
      expect(ctrl.getSnapshot().boundary).toBe('confidential-unverified')

      await ctrl.sync({ manual: true })
      expect(ctrl.getSnapshot().boundary).toBe('confidential-verified')

      // A 503 from claimOutcome inside addDevice's claim catch clears verification even though #claim rethrows the network error.
      const ctrl2 = new ConfidentialRoomController({
        roomId: ROOM,
        deviceId: A,
        signingKey: KEY_A,
        channelId: CHANNEL,
        port: async (req) => reply(req),
        relay: {
          list: listSpy,
          send: async () => {
            throw new Error('unused')
          },
          commit: async () => {
            throw new Error('unused')
          },
          outcome: async () => {
            throw new Error('unused')
          },
          claimOutcome: async () => {
            throw new ApiProblem({
              type: 'https://kodera.io/problems/service-unavailable',
              status: 503,
              title: 'Unavailable',
            })
          },
          claim: async () => {
            throw new Error('network')
          },
          upload: async () => {
            throw new Error('unused')
          },
          download: async () => {
            throw new Error('unused')
          },
          verify: async () => ({
            roomId: ROOM,
            channelId: CHANNEL,
            devices: [
              {
                deviceId: A,
                state: 'signed',
                signingKey: KEY_A,
                masterKey: null,
                revision: 1,
                code: ['1111', '1111'],
              },
              {
                deviceId: B,
                state: 'signed',
                signingKey: KEY_B,
                masterKey: `M${'m'.repeat(42)}=`,
                revision: 1,
                code: ['4242', '1717'],
              },
            ],
          }),
        },
      })
      await ctrl2.sync()
      expect(ctrl2.trustDevice(B)).toBe(true)
      expect(ctrl2.getSnapshot().boundary).toBe('confidential-verified')
      expect(await ctrl2.addDevice('00000000-0000-4000-8000-00000000000c')).toBe(false)
      expect(ctrl2.syncRetryDelayMs).toBeNull()
      expect(ctrl2.getSnapshot().verification).toEqual([])
      expect(ctrl2.getSnapshot().boundary).toBe('confidential-unverified')
    } finally {
      vi.useRealTimers()
    }
  })

  it('caps automatic retries to three after manual Retry and detects sealed worker stops during relay halt', async () => {
    vi.useFakeTimers({
      toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
    })
    const { discoverConfidentialRoom } = await import('./confidential-discovery-http')
    const baseDiscImpl = vi.mocked(discoverConfidentialRoom).getMockImplementation()!
    const baseRoomImpl = device.room.getMockImplementation()
    try {
      vi.setSystemTime(Date.UTC(2026, 11, 6, 12, 0, 0))
      discovery.calls.length = 0
      state.snapshot = admitted
      state.member = false
      state.unavailable = true
      state.retryAfterS = 1

      // Discovery: initial failure -> manual Retry hits 503 (1s -> 30s) -> only 3 auto retries (30s, 60s, 120s).
      let discStep = 0
      vi.mocked(discoverConfidentialRoom).mockImplementation(async (org, target, dev, sig) => {
        discStep += 1
        if (discStep === 1) {
          discovery.calls.push(target)
          throw new Error('offline')
        }
        return baseDiscImpl(org, target, dev, sig)
      })
      const discView = render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(discovery.calls).toHaveLength(1)

      await act(async () => {
        fireEvent.click(screen.getByRole('button', { name: 'Retry' }))
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(discovery.calls).toHaveLength(2)

      for (const wait of [30_000, 60_000, 120_000]) {
        await act(async () => {
          await vi.advanceTimersByTimeAsync(wait)
        })
      }
      expect(discovery.calls).toHaveLength(5)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(600_000)
      })
      expect(discovery.calls).toHaveLength(5)
      discView.unmount()
      vi.mocked(discoverConfidentialRoom).mockImplementation(baseDiscImpl)

      // Controller sync({ manual: true }) 503 with Retry-After: 1 allows only 3 automatic retries before halting.
      let listCall = 0
      const list503 = vi.fn(async () => {
        listCall += 1
        if (listCall === 1) throw new Error('offline')
        throw new ApiProblem({
          type: 'https://kodera.io/problems/service-unavailable',
          status: 503,
          title: 'Unavailable',
          retryAfterS: 1,
        })
      })
      const ctrl = new ConfidentialRoomController({
        roomId: ROOM,
        deviceId: A,
        signingKey: KEY_A,
        channelId: CHANNEL,
        port: async (req) => reply(req),
        relay: {
          list: list503,
          send: async () => {
            throw new Error('unused')
          },
          commit: async () => {
            throw new Error('unused')
          },
          outcome: async () => {
            throw new Error('unused')
          },
          claimOutcome: async () => null,
          claim: async () => {
            throw new Error('unused')
          },
          upload: async () => {
            throw new Error('unused')
          },
          download: async () => {
            throw new Error('unused')
          },
          verify: async () => ({
            roomId: ROOM,
            channelId: CHANNEL,
            devices: [
              {
                deviceId: A,
                state: 'signed',
                signingKey: KEY_A,
                masterKey: null,
                revision: 1,
                code: ['1111', '1111'],
              },
            ],
          }),
        },
      })
      await ctrl.sync()
      expect(ctrl.syncRetryDelayMs).toBeUndefined()
      await ctrl.sync({ manual: true })
      expect(ctrl.syncRetryDelayMs).toBe(30_000)
      vi.advanceTimersByTime(30_000)
      await ctrl.sync()
      expect(ctrl.syncRetryDelayMs).toBe(60_000)
      vi.advanceTimersByTime(60_000)
      await ctrl.sync()
      expect(ctrl.syncRetryDelayMs).toBe(120_000)
      vi.advanceTimersByTime(120_000)
      await ctrl.sync()
      expect(ctrl.syncRetryDelayMs).toBeNull()
      expect(list503).toHaveBeenCalledTimes(5)

      // Durable stop sealed in worker marks (empty localStorage) halts a relay-halted tab with 0 relay calls.
      state.member = true
      state.unavailable = false
      state.retryAfterS = undefined
      http.sendConfidentialRoomEnvelope.mockRejectedValueOnce(
        new ApiProblem({
          type: 'https://kodera.io/problems/service-unavailable',
          status: 503,
          title: 'Unavailable',
        })
      )
      const sendView = render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(screen.getByRole('button', { name: 'Send encrypted' })).toBeTruthy()
      await act(async () => {
        fireEvent.change(screen.getByLabelText('Confidential message to #board'), {
          target: { value: 'sealed stop test' },
        })
        fireEvent.click(screen.getByRole('button', { name: 'Send encrypted' }))
        await vi.advanceTimersByTimeAsync(0)
      })

      localStorage.clear()
      device.room.mockImplementation(async (request: RoomRequest) => {
        if (request.op === 'marks') {
          return { ok: true, reply: { kind: 'marks', confirmed: 0, stop: 're-admission-required' } }
        }
        return { ok: true, reply: reply(request) }
      })
      http.listConfidentialRoomEnvelopes.mockClear()

      await act(async () => {
        await vi.advanceTimersByTimeAsync(5_000)
      })
      expect(http.listConfidentialRoomEnvelopes).not.toHaveBeenCalled()
      expect(screen.queryByRole('button', { name: 'Send encrypted' })).toBeNull()
      sendView.unmount()

      // Feed 503 sets #opened=false, yet stopTimer still reads worker op 'marks' and seals the stop with 0 relay calls.
      if (baseRoomImpl) device.room.mockImplementation(baseRoomImpl)
      http.listConfidentialRoomEnvelopes
        .mockResolvedValueOnce(page as unknown as RoomHttp.ConfidentialEnvelopePage)
        .mockRejectedValueOnce(
          new ApiProblem({
            type: 'https://kodera.io/problems/service-unavailable',
            status: 503,
            title: 'Unavailable',
          })
        )
      render(<ConfidentialChannelPanel {...props} />)
      await act(async () => {
        await vi.advanceTimersByTimeAsync(0)
      })
      expect(screen.getByRole('button', { name: 'Send encrypted' })).toBeTruthy()

      await act(async () => {
        await vi.advanceTimersByTimeAsync(5_000)
      })
      expect(screen.getByRole('button', { name: 'Retry' })).toBeTruthy()

      localStorage.clear()
      device.room.mockImplementation(async (request: RoomRequest) => {
        if (request.op === 'marks') {
          return { ok: true, reply: { kind: 'marks', confirmed: 0, stop: 're-admission-required' } }
        }
        return { ok: true, reply: reply(request) }
      })
      http.listConfidentialRoomEnvelopes.mockClear()

      await act(async () => {
        await vi.advanceTimersByTimeAsync(5_000)
      })
      expect(http.listConfidentialRoomEnvelopes).not.toHaveBeenCalled()
      expect(screen.queryByRole('button', { name: 'Retry' })).toBeNull()
      expect(
        screen.getByText(
          /This device was added to the room again, but this browser still holds its older copy/
        )
      ).toBeTruthy()
    } finally {
      vi.mocked(discoverConfidentialRoom).mockImplementation(baseDiscImpl)
      if (baseRoomImpl) device.room.mockImplementation(baseRoomImpl)
      vi.useRealTimers()
    }
  })
})
