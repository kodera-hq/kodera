import { describe, expect, it } from 'vitest'
import {
  classifyConfidentialSession,
  isConfidentialBoundary,
  permitsPlaintext,
  type ConfidentialSessionEvidence,
} from './room-boundary'

const A = '00000000-0000-4000-8000-00000000000a'
const B = '00000000-0000-4000-8000-00000000000b'
const ready: ConfidentialSessionEvidence = {
  sessionReady: true,
  rekeyRequired: false,
  roster: [
    { deviceId: A, signingKey: 'key-a' },
    { deviceId: B, signingKey: 'key-b' },
  ],
  devices: [
    { deviceId: A, state: 'signed', signingKey: 'key-a', masterKey: 'master-a' },
    { deviceId: B, state: 'signed', signingKey: 'key-b', masterKey: 'master-b' },
  ],
  trusted: new Map([[B, 'master-b']]),
  own: { deviceId: A, signingKey: 'key-a' },
}

describe('the confidential session boundary', () => {
  it('is verified only when every other device has a signed bundle and a pinned master key', () => {
    expect(classifyConfidentialSession(ready)).toBe('confidential-verified')
  })
  it('never treats a self-published bundle as verification without a pinned master key', () => {
    expect(classifyConfidentialSession({ ...ready, trusted: new Map() })).toBe(
      'confidential-unverified'
    )
    // A pin for another master key (the bundle was replaced) no longer vouches for the device.
    expect(classifyConfidentialSession({ ...ready, trusted: new Map([[B, 'master-x']]) })).toBe(
      'confidential-unverified'
    )
  })
  it('trusts this device only through its own signing key in the roster', () => {
    expect(
      classifyConfidentialSession({ ...ready, own: { deviceId: A, signingKey: 'forged' } })
    ).toBe('confidential-unverified')
    expect(classifyConfidentialSession({ ...ready, own: null })).toBe('confidential-unverified')
    expect(
      classifyConfidentialSession({
        ...ready,
        own: { deviceId: '00000000-0000-4000-8000-00000000000c', signingKey: 'key-c' },
      })
    ).toBe('confidential-unverified')
  })
  it('needs discovery to describe exactly the roster, the own device included', () => {
    const C = '00000000-0000-4000-8000-00000000000c'
    // Roster [A, B]; discovery [B, C]: same size, B pinned, but A is missing and C is extra.
    expect(
      classifyConfidentialSession({
        ...ready,
        devices: [
          { deviceId: B, state: 'signed', signingKey: 'key-b', masterKey: 'master-b' },
          { deviceId: C, state: 'signed', signingKey: 'key-c', masterKey: 'master-c' },
        ],
      })
    ).toBe('confidential-unverified')
  })
  it('never permits plaintext, whatever the session evidence', () => {
    for (const boundary of [
      'confidential-verified',
      'confidential-unverified',
      'confidential-unavailable',
    ] as const) {
      expect(permitsPlaintext(boundary)).toBe(false)
      expect(isConfidentialBoundary(boundary)).toBe(true)
    }
    expect(isConfidentialBoundary('ordinary')).toBe(false)
    expect(isConfidentialBoundary(undefined)).toBe(false)
  })
  it('stays unavailable without a ready session or roster', () => {
    expect(classifyConfidentialSession({ ...ready, sessionReady: false })).toBe(
      'confidential-unavailable'
    )
    expect(classifyConfidentialSession({ ...ready, roster: [] })).toBe('confidential-unavailable')
  })
  it('labels every weaker proof unverified instead of downgrading', () => {
    const b = ready.devices[1]!
    const cases: ConfidentialSessionEvidence[] = [
      { ...ready, rekeyRequired: true },
      { ...ready, devices: [ready.devices[0]!] },
      { ...ready, devices: [ready.devices[0]!, { ...b, state: 'missing' }] },
      { ...ready, devices: [ready.devices[0]!, { ...b, state: 'invalid' }] },
      { ...ready, devices: [ready.devices[0]!, { ...b, masterKey: null }] },
      // A valid bundle for another key does not vouch for the roster key.
      { ...ready, devices: [ready.devices[0]!, { ...b, signingKey: 'other' }] },
      { ...ready, devices: [ready.devices[0]!, ready.devices[0]!] },
      {
        ...ready,
        devices: [
          ...ready.devices,
          { deviceId: 'c', state: 'signed', signingKey: 'key-c', masterKey: 'master-c' },
        ],
      },
    ]
    for (const evidence of cases) {
      expect(classifyConfidentialSession(evidence)).toBe('confidential-unverified')
    }
  })
})
