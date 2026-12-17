import { act, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import i18n from '@/i18n'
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

it('sets a distinct settings document title while open and restores the previous title on close', async () => {
  document.title = '(2) Espace — Kodera'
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
  await screen.findByRole('dialog', { name: 'Settings' })
  expect(document.title).toBe('Réglages — Kodera')

  await act(async () => {
    await i18n.changeLanguage('en')
  })
  expect(document.title).toBe('Settings — Kodera')

  act(() => {
    screen.getByRole('button', { name: 'Close' }).click()
  })
  expect(screen.queryByRole('dialog')).toBeNull()
  expect(document.title).toBe('(2) Espace — Kodera')
})

it('does not clobber a newer workspace title updated while settings were open', async () => {
  document.title = '(1) Espace — Kodera'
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
  await screen.findByRole('dialog', { name: 'Settings' })
  expect(document.title).toBe('Réglages — Kodera')

  // Simulate Espace's useTabTitle updating the unread count while settings stay open.
  document.title = '(3) Espace — Kodera'
  act(() => {
    screen.getByRole('button', { name: 'Close' }).click()
  })
  expect(document.title).toBe('(3) Espace — Kodera')
})
