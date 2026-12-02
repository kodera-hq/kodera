import { render, screen, within, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, expect, it, vi } from 'vitest'
import i18n from '../../i18n'
import CommunityAutomationPanel from './CommunityAutomationPanel'
import { demoCommunityAutomationTransport } from './communityAutomationApi'
import { ExtensionsCatalogPanel } from './ExtensionsCatalogPanel'

beforeEach(async () => {
  await i18n.changeLanguage('en')
})
it('simulates literal moderation without modifying rules, then toggles and revokes', async () => {
  const user = userEvent.setup()
  const api = demoCommunityAutomationTransport()
  render(
    <CommunityAutomationPanel
      transport={api}
      channels={[{ id: 'secret', label: 'Confidential', isConfidential: true }]}
    />
  )
  expect(await screen.findByText(/Community · all 25/)).toBeVisible()
  expect(screen.queryByText('Confidential')).not.toBeInTheDocument()
  await user.type(screen.getByLabelText('Rule name'), 'Stop spam')
  await user.selectOptions(screen.getByLabelText('Rule type'), 'moderation')
  await user.type(screen.getByLabelText('Blocked phrases · one per line'), 'spam phrase')
  await user.selectOptions(screen.getByLabelText('Moderation action'), 'reject')
  await user.click(screen.getByRole('button', { name: 'Create rule' }))
  await screen.findByRole('button', { name: 'Disable' })
  const before = await api.list()
  const simulator = screen.getByRole('form', { name: 'Zero-Mutation Rule Simulator' })
  await user.type(within(simulator).getByLabelText('Test message'), 'A spam phrase')
  await user.click(within(simulator).getByRole('button', { name: 'Run simulation' }))
  expect(await within(simulator).findByText('Reject')).toBeVisible()
  expect(await api.list()).toEqual(before)
  await user.click(screen.getByRole('button', { name: 'Disable' }))
  expect(await screen.findByRole('button', { name: 'Enable' })).toBeVisible()
  await user.click(within(simulator).getByRole('button', { name: 'Run simulation' }))
  expect(await within(simulator).findByText('No matching rules')).toBeVisible()
  await user.click(screen.getByRole('button', { name: 'Revoke rule' }))
  expect(await screen.findByText(/Revoked/)).toBeVisible()
})
it('previews onboarding and slash responses and exposes digest controls', async () => {
  const user = userEvent.setup()
  const api = demoCommunityAutomationTransport()
  await api.create({
    name: 'Welcome rule',
    kind: 'onboarding',
    config: {
      welcomeTemplate: 'Hello new member',
      checklistItems: ['Read guide'],
      assignableRoleIds: [],
    },
  })
  await api.create({
    name: 'Guide command',
    kind: 'slash_command',
    config: {
      command: '/guide',
      description: 'Guide',
      responseTemplate: 'Open the guide',
      ephemeral: true,
    },
  })
  render(<CommunityAutomationPanel transport={api} />)
  const simulator = screen.getByRole('form', { name: 'Zero-Mutation Rule Simulator' })
  await user.selectOptions(within(simulator).getByLabelText('Test event'), 'member_joined')
  await user.click(within(simulator).getByRole('button', { name: 'Run simulation' }))
  expect(await within(simulator).findByText('Hello new member')).toBeVisible()
  await user.selectOptions(within(simulator).getByLabelText('Test event'), 'slash_command')
  await user.type(within(simulator).getByLabelText('Slash command'), '/guide')
  await user.click(within(simulator).getByRole('button', { name: 'Run simulation' }))
  expect(await within(simulator).findByText('Open the guide')).toBeVisible()
  await user.selectOptions(screen.getByLabelText('Rule type'), 'scheduled_digest')
  expect(screen.getByLabelText('Hour in UTC')).toHaveValue(9)
  expect(screen.getByRole('button', { name: 'Create rule' })).toBeDisabled()
})
it('shows hosted quota and errors without silently treating a failed mutation as saved', async () => {
  const base = demoCommunityAutomationTransport()
  const api = {
    ...base,
    list: async () => ({
      ...(await base.list()),
      entitlement: {
        hostedBillingEnabled: true,
        starterLimit: 3 as const,
        maxRules: 25 as const,
        activeCount: 3,
        unlimitedUnlocked: false,
      },
    }),
    create: vi.fn().mockRejectedValue(new Error('quota')),
  }
  render(<CommunityAutomationPanel transport={api} />)
  expect(await screen.findByText(/Hosted starter quota/)).toBeVisible()
  const user = userEvent.setup()
  await user.type(screen.getByLabelText('Rule name'), 'Welcome')
  await user.type(screen.getByLabelText('Welcome message'), 'Hello')
  await user.click(screen.getByRole('button', { name: 'Create rule' }))
  expect(await screen.findByRole('alert')).toBeVisible()
  expect(api.create).toHaveBeenCalledOnce()
})
it('lazy loads the automation tab and localizes in French', async () => {
  await i18n.changeLanguage('fr')
  render(<ExtensionsCatalogPanel defaultTab="automation" />)
  expect(await screen.findByRole('heading', { name: 'Automatisation communautaire' })).toBeVisible()
  await waitFor(() => expect(screen.getByText(/les 25 règles sont disponibles/)).toBeVisible())
})
