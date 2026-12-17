import { act, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import i18n from '@/i18n'
import { useTabTitle } from '../espace/useTabTitle'
import type { RoomSummary } from '../espace/matrix/store'
import { WorkspaceSettingsHost } from './WorkspaceSettingsHost'
import { clearWorkspaceSettingsRuntime } from './settingsRuntime'
import { openWorkspaceCommand, WORKSPACE_COMMAND_EVENT } from './WorkspaceMenu'
import type { OrganisationRole } from '../../app/Sidebar'

const role: OrganisationRole = 'org_member'

vi.mock('./WorkspaceSettings', () => ({
  default: ({
    mode,
    initialSection,
    initialChannelId,
    onClose,
  }: {
    mode: string
    initialSection: string
    initialChannelId?: string
    onClose: () => void
  }) => (
    <div
      role="dialog"
      aria-label="Settings"
      data-mode={mode}
      data-section={initialSection}
      data-channel={initialChannelId}
    >
      <button type="button" onClick={onClose}>
        Close
      </button>
    </div>
  ),
}))

beforeEach(() => {
  document.title = 'Kodera'
})

afterEach(async () => {
  await act(async () => {
    await i18n.changeLanguage('fr')
  })
})
it('retires an open portal when authentication ends while the shell stays mounted', async () => {
  render(
    <WorkspaceSettingsHost
      org="community"
      organisationId="org-community"
      organisationName="Community"
      displayName="Member"
      role={role}
    />
  )
  act(() => openWorkspaceCommand('settings'))
  expect(await screen.findByRole('dialog', { name: 'Settings' })).toBeInTheDocument()
  act(() => clearWorkspaceSettingsRuntime())
  expect(screen.queryByRole('dialog')).toBeNull()
  act(() => openWorkspaceCommand('settings'))
  expect(await screen.findByRole('dialog', { name: 'Settings' })).toBeInTheDocument()
})

it.each([
  ['the gear', () => openWorkspaceCommand('settings'), 'personal', 'profile'],
  ['the workspace menu', () => openWorkspaceCommand('admin'), 'admin', 'overview'],
  [
    'a palette section',
    () =>
      window.dispatchEvent(
        new CustomEvent(WORKSPACE_COMMAND_EVENT, {
          detail: { command: 'settings', section: 'roles' },
        })
      ),
    'admin',
    'roles',
  ],
  [
    'Cmd+,',
    () => window.dispatchEvent(new KeyboardEvent('keydown', { key: ',', metaKey: true })),
    'personal',
    'profile',
  ],
])('opens the surface %s belongs to', async (_, open, mode, section) => {
  render(
    <WorkspaceSettingsHost
      org="community"
      organisationId="org-community"
      organisationName="Community"
      displayName="Member"
      role={role}
    />
  )
  act(open)
  const dialog = await screen.findByRole('dialog', { name: 'Settings' })
  expect(dialog).toHaveAttribute('data-mode', mode)
  expect(dialog).toHaveAttribute('data-section', section)
})

it('ignores a section that does not exist', async () => {
  render(
    <WorkspaceSettingsHost
      org="community"
      organisationId="org-community"
      organisationName="Community"
      displayName="Member"
      role={role}
    />
  )
  act(() => {
    window.dispatchEvent(
      new CustomEvent(WORKSPACE_COMMAND_EVENT, { detail: { command: 'settings', section: 'nope' } })
    )
  })
  await Promise.resolve()
  expect(screen.queryByRole('dialog')).toBeNull()
})

it('carries channel identity into administration and resets it for other openings', async () => {
  const adminRole: OrganisationRole = 'org_admin'
  render(
    <WorkspaceSettingsHost
      org="community"
      organisationId="org-community"
      organisationName="Community"
      displayName="Member"
      role={adminRole}
    />
  )
  act(() =>
    window.dispatchEvent(
      new CustomEvent(WORKSPACE_COMMAND_EVENT, {
        detail: { command: 'admin', section: 'channels', channelId: 'target-channel' },
      })
    )
  )
  const dialog = await screen.findByRole('dialog', { name: 'Settings' })
  expect(dialog).toHaveAttribute('data-channel', 'target-channel')
  expect(dialog).toHaveAttribute('data-mode', 'admin')
  act(() => openWorkspaceCommand('settings'))
  expect(await screen.findByRole('dialog', { name: 'Settings' })).not.toHaveAttribute(
    'data-channel'
  )
})

function room(unread: number): RoomSummary {
  return {
    roomId: '!general:matrix.acme.kodera.io',
    name: 'general',
    alias: null,
    kind: 'text',
    unread,
    mentions: 0,
    occupancy: null,
  }
}

function LiveWorkspaceWithSettings({ unread }: { unread: number }) {
  useTabTitle([room(unread)])
  return (
    <WorkspaceSettingsHost
      org="community"
      organisationId="org-community"
      organisationName="Community"
      displayName="Member"
      role={role}
    />
  )
}

it('keeps Settings precedence while live unread count changes and restores the latest unread title on close', async () => {
  const { rerender } = render(<LiveWorkspaceWithSettings unread={1} />)
  expect(document.title).toBe('(1) Espace — Kodera')

  act(() => openWorkspaceCommand('settings'))
  await screen.findByRole('dialog', { name: 'Settings' })
  expect(document.title).toBe('Réglages — Kodera')

  // Unread messages arrive while Settings stay open: Settings keeps precedence.
  rerender(<LiveWorkspaceWithSettings unread={3} />)
  expect(document.title).toBe('Réglages — Kodera')

  // Switching language updates the Settings title in place.
  await act(async () => {
    await i18n.changeLanguage('en')
  })
  expect(document.title).toBe('Settings — Kodera')

  // Closing Settings restores the LATEST unread count, never the stale pre-open value.
  act(() => {
    screen.getByRole('button', { name: 'Close' }).click()
  })
  expect(screen.queryByRole('dialog')).toBeNull()
  expect(document.title).toBe('(3) Espace — Kodera')
})
