import { act, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { confidentialMessages } from '../espace/confidentialMessages'
import type { RoomReply, RoomRequest } from './confidential-room-protocol'
import type * as DeviceWorkerClient from './device-worker-client'
import type { ConfidentialDeviceSnapshot } from './device-worker-client'

const ORG_ID = '00000000-0000-4000-8000-0000000000f0'
const CHANNEL = '00000000-0000-4000-8000-0000000000c1'
const ROOM = '00000000-0000-4000-8000-0000000000e1'
const A = '00000000-0000-4000-8000-00000000000a'
const B = '00000000-0000-4000-8000-00000000000b'
const ENVELOPE = '00000000-0000-4000-8000-0000000000d1'

const state = vi.hoisted(() => ({
  snapshot: { phase: 'idle', status: null, code: null } as ConfidentialDeviceSnapshot,
  requests: [] as RoomRequest[],
  verified: 'signed' as 'signed' | 'missing',
  boundChannel: '00000000-0000-4000-8000-0000000000c1',
}))
const device = vi.hoisted(() => ({
  restore: vi.fn(),
  signCreateRoom: vi.fn(),
  signClaimKeyPackage: vi.fn(),
  room: vi.fn(),
  getSnapshot: () => state.snapshot,
  subscribe: () => () => {},
}))
const http = vi.hoisted(() => ({
  createConfidentialRelayRoom: vi.fn(),
  listConfidentialRoomEnvelopes: vi.fn(),
  sendConfidentialRoomEnvelope: vi.fn(),
  commitConfidentialRoomEpoch: vi.fn(),
  claimConfidentialRoomKeyPackage: vi.fn(),
  uploadConfidentialCiphertext: vi.fn(),
  downloadConfidentialCiphertext: vi.fn(),
}))

vi.mock('./device-worker-client', async (original) => ({
  ...(await original<typeof DeviceWorkerClient>()),
  useConfidentialDevice: () => device,
  useConfidentialDeviceSnapshot: () => state.snapshot,
}))
vi.mock('./confidential-room-http', () => http)
vi.mock('./confidential-discovery-http', () => ({
  discoverConfidentialRoom: vi.fn(async () => ({
    channelId: state.boundChannel,
    verificationBundles: [
      { deviceId: A, signingKey: 'key-a' },
      { deviceId: B, signingKey: 'key-b' },
    ],
  })),
  verifyDiscoveredDevices: vi.fn(async () => [
    { deviceId: A, state: 'signed', revision: 1, code: null },
    { deviceId: B, state: state.verified, revision: 1, code: null },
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
      return { kind: 'identity', deviceId: A }
    case 'create':
    case 'restore':
      return { kind: 'state', epoch: 1, pendingCommit: null, aborted: false }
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
    { deviceId: A, signingKey: 'key-a', publicKey: 'pub-a' },
    { deviceId: B, signingKey: 'key-b', publicKey: 'pub-b' },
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
  state.snapshot = { phase: 'idle', status: null, code: null }
  state.requests = []
  state.verified = 'signed'
  state.boundChannel = CHANNEL
  device.room.mockImplementation(async (request: RoomRequest) => {
    state.requests.push(request)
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
afterEach(() => vi.clearAllMocks())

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

  it('creates the relay, opens it and exchanges messages only through the worker and relay', async () => {
    state.snapshot = admitted
    render(<ConfidentialChannelPanel {...props} />)
    await userEvent.click(screen.getByRole('button', { name: 'Create encrypted room' }))
    expect(device.signCreateRoom).toHaveBeenCalledWith(CHANNEL)
    expect(await screen.findByText('hello from B')).toBeTruthy()
    expect(
      await screen.findByText('Confidential · end-to-end encrypted · all devices verified')
    ).toBeTruthy()
    expect(localStorage.getItem(`kodera.confidential.relay.${ORG_ID}.${CHANNEL}`)).toBe(ROOM)
    // Delivery is acknowledged after the plaintext reached the page (9A contract 5).
    const ops = state.requests.map((request) => request.op)
    expect(ops.indexOf('acknowledge')).toBeGreaterThan(ops.indexOf('ingest'))

    await userEvent.type(screen.getByLabelText('Confidential message to #board'), 'secret plan')
    await userEvent.click(screen.getByRole('button', { name: 'Send encrypted' }))
    await screen.findByText('secret plan')
    await waitFor(() => expect(screen.getByText('Delivered')).toBeTruthy())
    const [, roomId, body] = http.sendConfidentialRoomEnvelope.mock.calls[0]!
    expect(roomId).toBe(ROOM)
    // Only the worker's sealed body crosses to the relay; the plaintext never does.
    expect(new TextDecoder().decode(body as Uint8Array)).not.toContain('secret plan')
  })

  it('labels a room with an unverified device and keeps it encrypted', async () => {
    state.snapshot = admitted
    state.verified = 'missing'
    localStorage.setItem(`kodera.confidential.relay.${ORG_ID}.${CHANNEL}`, ROOM)
    render(
      <ConfidentialChannelPanel {...props} boundaryLabels={confidentialMessages.fr} language="fr" />
    )
    expect(
      await screen.findByText(
        'Confidentiel · chiffré de bout en bout · appareils pas tous vérifiés'
      )
    ).toBeTruthy()
    expect(screen.getByText(/preuve de signature croisée valide/)).toBeTruthy()
  })

  it('pauses sending while the relay requires a rekey', async () => {
    state.snapshot = admitted
    http.listConfidentialRoomEnvelopes.mockResolvedValue({ ...page, rekeyRequired: true })
    localStorage.setItem(`kodera.confidential.relay.${ORG_ID}.${CHANNEL}`, ROOM)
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
    localStorage.setItem(`kodera.confidential.relay.${ORG_ID}.${CHANNEL}`, ROOM)
    render(<ConfidentialChannelPanel {...props} />)
    expect(await screen.findByText(/Waiting to be added/)).toBeTruthy()
    expect(screen.getByTestId('confidential-own-device').textContent).toContain(A)
    await act(async () => {})
  })

  it('refuses and forgets a room ID that Core binds to another channel', async () => {
    state.snapshot = admitted
    state.boundChannel = '00000000-0000-4000-8000-0000000000c2'
    localStorage.setItem(`kodera.confidential.relay.${ORG_ID}.${CHANNEL}`, ROOM)
    render(<ConfidentialChannelPanel {...props} />)
    expect(await screen.findByText(/belongs to another channel/)).toBeTruthy()
    expect(localStorage.getItem(`kodera.confidential.relay.${ORG_ID}.${CHANNEL}`)).toBeNull()
    expect(screen.queryByRole('button', { name: 'Send encrypted' })).toBeNull()
    expect(http.sendConfidentialRoomEnvelope).not.toHaveBeenCalled()
  })
})
