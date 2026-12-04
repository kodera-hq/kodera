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
    { deviceId: A, state: 'signed', signingKey: 'key-a' },
    { deviceId: B, state: 'signed', signingKey: 'key-b' },
  ],
}

describe('the confidential session boundary', () => {
  it('is verified only when every roster device has a signed bundle for its exact key', () => {
    expect(classifyConfidentialSession(ready)).toBe('confidential-verified')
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
    const cases: ConfidentialSessionEvidence[] = [
      { ...ready, rekeyRequired: true },
      { ...ready, devices: [ready.devices[0]!] },
      { ...ready, devices: [ready.devices[0]!, { ...ready.devices[1]!, state: 'missing' }] },
      { ...ready, devices: [ready.devices[0]!, { ...ready.devices[1]!, state: 'invalid' }] },
      // A valid bundle for another key does not vouch for the roster key.
      { ...ready, devices: [ready.devices[0]!, { ...ready.devices[1]!, signingKey: 'other' }] },
      { ...ready, devices: [ready.devices[0]!, ready.devices[0]!] },
      {
        ...ready,
        devices: [...ready.devices, { deviceId: 'c', state: 'signed', signingKey: 'key-c' }],
      },
    ]
    for (const evidence of cases) {
      expect(classifyConfidentialSession(evidence)).toBe('confidential-unverified')
    }
  })
})
