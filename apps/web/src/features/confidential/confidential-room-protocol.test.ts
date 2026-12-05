import { describe, expect, it } from 'vitest'
import {
  ROOM_HISTORY_MAX_ITEMS,
  ROOM_TEXT_MAX_CHARS,
  normaliseRoomFileName,
  normaliseRoomMime,
  parseRoomReply,
  parseRoomRequest,
} from './confidential-room-protocol'

const ROOM = '00000000-0000-4000-8000-000000000001'
const DEVICE = '00000000-0000-4000-8000-000000000002'
const FILE = '00000000-0000-4000-8000-000000000003'
const REF = '00000000-0000-4000-8000-000000000004'
const meta = {
  attachmentId: FILE,
  attachmentRef: REF,
  name: 'a.pdf',
  mime: 'application/pdf',
  size: 3,
}

describe('the confidential room port protocol', () => {
  it('round-trips the identity operation and reply', () => {
    expect(parseRoomRequest({ op: 'identity', roomId: ROOM })).toEqual({
      op: 'identity',
      roomId: ROOM,
    })
    const signingKey = `A${'a'.repeat(42)}=`
    const identity = { kind: 'identity', deviceId: DEVICE, membershipId: REF, signingKey }
    expect(parseRoomReply(identity)).toEqual(identity)
    expect(() => parseRoomReply({ ...identity, deviceId: 'not-a-uuid' })).toThrow()
    expect(() => parseRoomReply({ ...identity, membershipId: 'not-a-uuid' })).toThrow()
    expect(() => parseRoomReply({ kind: 'identity', deviceId: DEVICE, signingKey })).toThrow()
    expect(() => parseRoomReply({ ...identity, signingKey: 'short=' })).toThrow()
  })
  it('carries durable history and the own-send record strictly', () => {
    const message = { text: 'hi', attachments: [] }
    const item = (sequence: number) => ({ sequence, senderDeviceId: DEVICE, own: false, message })
    expect(parseRoomRequest({ op: 'history', roomId: ROOM })).toEqual({
      op: 'history',
      roomId: ROOM,
    })
    expect(
      parseRoomRequest({ op: 'record-sent', roomId: ROOM, sendId: FILE, sequence: 4 })
    ).toEqual({ op: 'record-sent', roomId: ROOM, sendId: FILE, sequence: 4 })
    expect(() =>
      parseRoomRequest({ op: 'record-sent', roomId: ROOM, sendId: 'x', sequence: 4 })
    ).toThrow()
    expect(parseRoomReply({ kind: 'history', items: [item(2), item(5)] })).toEqual({
      kind: 'history',
      items: [item(2), item(5)],
    })
    // Sequences are strictly increasing; extra keys and oversized lists are refused.
    expect(() => parseRoomReply({ kind: 'history', items: [item(5), item(5)] })).toThrow()
    expect(() => parseRoomReply({ kind: 'history', items: [item(5), item(2)] })).toThrow()
    expect(() =>
      parseRoomReply({ kind: 'history', items: [{ ...item(1), plaintext: 'x' }] })
    ).toThrow()
    expect(() =>
      parseRoomReply({
        kind: 'history',
        items: Array.from({ length: ROOM_HISTORY_MAX_ITEMS + 1 }, (_, i) => item(i + 1)),
      })
    ).toThrow()
    const sent = parseRoomReply({
      kind: 'sent',
      epoch: 1,
      sendId: FILE,
      sendRequestBody: new Uint8Array([123, 125]),
      message,
    })
    expect(sent).toMatchObject({ kind: 'sent', sendId: FILE })
  })
  it('carries the sealed marks and the durable stops strictly', () => {
    const marks = { kind: 'marks', confirmed: 7, stop: null }
    expect(parseRoomReply(marks)).toEqual(marks)
    for (const stop of ['re-admission-required', 'catch-up-required'])
      expect(parseRoomReply({ ...marks, stop })).toEqual({ ...marks, stop })
    expect(() => parseRoomReply({ ...marks, stop: 'storage' })).toThrow()
    expect(() => parseRoomReply({ ...marks, confirmed: -1 })).toThrow()
    expect(() => parseRoomReply({ kind: 'marks', confirmed: 0 })).toThrow()
    // The feed-reconciliation fields are gone.
    expect(() => parseRoomReply({ ...marks, head: 0 })).toThrow()
    expect(() => parseRoomReply({ ...marks, readmitted: false })).toThrow()
    expect(parseRoomRequest({ op: 'marks', roomId: ROOM })).toEqual({ op: 'marks', roomId: ROOM })
    for (const stop of ['re-admission-required', 'catch-up-required'])
      expect(parseRoomRequest({ op: 'halt', roomId: ROOM, stop })).toEqual({
        op: 'halt',
        roomId: ROOM,
        stop,
      })
    expect(() => parseRoomRequest({ op: 'halt', roomId: ROOM })).toThrow()
    expect(() => parseRoomRequest({ op: 'halt', roomId: ROOM, stop: 'conflict' })).toThrow()
    const progress = { op: 'reconcile-progress', roomId: ROOM, pendingCommitId: FILE, after: 4 }
    expect(() => parseRoomRequest({ ...progress, head: 2 })).toThrow()
    // The in-browser rejoin was removed: a re-admission stops and needs a new device.
    const welcome = {
      id: FILE,
      kind: 'welcome',
      epoch: 3,
      sequence: 5,
      senderDeviceId: DEVICE,
      ciphertext: new Uint8Array(32),
    }
    const roster = [{ deviceId: DEVICE, publicKey: new Uint8Array(32) }]
    expect(() => parseRoomRequest({ op: 'rejoin', roomId: ROOM, welcome, roster })).toThrow()
  })
  it('carries a self-update request with its roster only', () => {
    const roster = [{ deviceId: DEVICE, publicKey: new Uint8Array(32) }]
    expect(parseRoomRequest({ op: 'rotate', roomId: ROOM, roster })).toEqual({
      op: 'rotate',
      roomId: ROOM,
      roster,
    })
    expect(() => parseRoomRequest({ op: 'rotate', roomId: ROOM })).toThrow()
    // A self-update adds nobody: a request naming peers is refused.
    expect(() => parseRoomRequest({ op: 'rotate', roomId: ROOM, roster, peers: [] })).toThrow()
  })
  it('refuses unknown operations, extra keys and inherited fields', () => {
    expect(() => parseRoomRequest({ op: 'export', roomId: ROOM })).toThrow()
    expect(() => parseRoomRequest({ op: 'create', roomId: ROOM, seed: 'x' })).toThrow()
    expect(() => parseRoomRequest(Object.create({ op: 'create', roomId: ROOM }))).toThrow()
    expect(() => parseRoomReply({ kind: 'done', extra: true })).toThrow()
  })
  it('bounds message text and requires content', () => {
    const send = (text: string, attachments: unknown[] = []) =>
      parseRoomRequest({ op: 'send', roomId: ROOM, text, attachments })
    expect(send('hello').op).toBe('send')
    expect(send('', [meta]).op).toBe('send')
    expect(() => send('x'.repeat(ROOM_TEXT_MAX_CHARS + 1))).toThrow()
    expect(() => send('\ud800')).toThrow()
    expect(() =>
      parseRoomReply({
        kind: 'sent',
        epoch: 1,
        sendRequestBody: new Uint8Array(2),
        message: { text: '', attachments: [] },
      })
    ).toThrow()
  })
  it('refuses attachment metadata that could smuggle secrets or control characters', () => {
    const send = (attachment: unknown) =>
      parseRoomRequest({ op: 'send', roomId: ROOM, text: '', attachments: [attachment] })
    expect(() => send({ ...meta, keyBase64: 'AAAA' })).toThrow()
    expect(() => send({ ...meta, name: 'a\nb' })).toThrow()
    expect(() => send({ ...meta, mime: 'Text/HTML; x=1' })).toThrow()
    expect(() => send({ ...meta, size: -1 })).toThrow()
    expect(() => send({ ...meta, attachmentRef: '../x' })).toThrow()
  })
  it('normalises browser file names and types to what the parser admits', () => {
    expect(normaliseRoomMime('Text/Plain')).toBe('text/plain')
    expect(normaliseRoomMime('text/plain;charset=utf-8')).toBe('application/octet-stream')
    expect(normaliseRoomMime('')).toBe('application/octet-stream')
    expect(normaliseRoomFileName('a\u0000b\nc.txt')).toBe('abc.txt')
    expect(normaliseRoomFileName('')).toBe('file')
    expect(normaliseRoomFileName('x'.repeat(400))).toHaveLength(255)
    expect(() =>
      parseRoomRequest({
        op: 'send',
        roomId: ROOM,
        text: '',
        attachments: [
          { ...meta, name: normaliseRoomFileName('\u0007'), mime: normaliseRoomMime('BAD') },
        ],
      })
    ).not.toThrow()
  })
})
