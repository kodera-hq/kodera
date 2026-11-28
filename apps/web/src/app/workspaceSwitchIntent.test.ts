import { beforeEach, expect, it, vi } from 'vitest'
import {
  captureWorkspaceSwitch,
  prepareWorkspaceSwitch,
  verifyWorkspaceSwitch,
} from './workspaceSwitchIntent'

const destination = {
  id: 'org',
  slug: 'small-team',
  name: 'Small Team',
  realm: 'community',
  membershipId: 'member',
  hostingMode: 'shared' as const,
  destinationUrl: undefined,
}
const memberships = [
  {
    organisation: { id: 'org', slug: 'small-team', name: 'Small Team' },
    membership_id: 'member',
    state: 'active' as const,
    role: 'org_member' as const,
  },
]
beforeEach(() => sessionStorage.clear())

it('transfers the selected membership between origins and verifies it after OIDC', () => {
  const target = Object.assign(new URL('https://app.kodera.io/small-team/workspace'), {
    sameOrigin: false,
  })
  const href = prepareWorkspaceSwitch(destination, target, 'community')
  expect(target.hash).toBe('')
  expect(href).toContain('#workspace-switch=')
  expect(sessionStorage.length).toBe(0)
  captureWorkspaceSwitch(href)
  expect(verifyWorkspaceSwitch('small-team', memberships)).toBe(true)
  expect(sessionStorage.length).toBe(0)
})

it('rejects a different SSO account after transferring between origins', () => {
  captureWorkspaceSwitch(
    prepareWorkspaceSwitch(
      destination,
      Object.assign(new URL('https://app.kodera.io/small-team/workspace'), { sameOrigin: false }),
      'community'
    )
  )
  expect(
    verifyWorkspaceSwitch('small-team', [{ ...memberships[0]!, membership_id: 'other-member' }])
  ).toBe(false)
  expect(sessionStorage.length).toBe(1)
  // A callback with the same wrong account must still fail; only the selected member consumes it.
  expect(verifyWorkspaceSwitch('small-team', [])).toBe(false)
  expect(sessionStorage.length).toBe(1)
  expect(verifyWorkspaceSwitch('small-team', memberships)).toBe(true)
  expect(sessionStorage.length).toBe(0)
})

it('does not let preloads or cancelled switches consume the intended membership', () => {
  prepareWorkspaceSwitch(
    destination,
    Object.assign(new URL('https://app.kodera.io/small-team/workspace'), { sameOrigin: true }),
    'other-realm'
  )
  expect(verifyWorkspaceSwitch('current-team', [])).toBe(true)
  expect(() => verifyWorkspaceSwitch('small-team', memberships, true)).toThrow()
  expect(verifyWorkspaceSwitch('small-team', memberships)).toBe(true)
})

it('expires an intent after five minutes and refuses the navigation', () => {
  prepareWorkspaceSwitch(
    destination,
    Object.assign(new URL('https://app.kodera.io/small-team/workspace'), { sameOrigin: true }),
    'other-realm'
  )
  const now = vi.spyOn(Date, 'now').mockReturnValue(Date.now() + 300001)
  try {
    expect(() => verifyWorkspaceSwitch('small-team', memberships)).toThrow('expired')
    expect(sessionStorage.length).toBe(0)
  } finally {
    now.mockRestore()
  }
})

it('keeps ordinary desktop routes usable when storage is restricted', () => {
  const read = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new Error('restricted')
  })
  try {
    expect(verifyWorkspaceSwitch('current-team', memberships)).toBe(true)
  } finally {
    read.mockRestore()
  }
})

it('does not let an expired cancelled intent break the active workspace', () => {
  prepareWorkspaceSwitch(
    destination,
    Object.assign(new URL('https://app.kodera.io/small-team/workspace'), { sameOrigin: true }),
    'other-realm'
  )
  const now = vi.spyOn(Date, 'now').mockReturnValue(Date.now() + 300001)
  try {
    expect(verifyWorkspaceSwitch('current-team', memberships)).toBe(true)
    expect(sessionStorage.length).toBe(0)
  } finally {
    now.mockRestore()
  }
})
