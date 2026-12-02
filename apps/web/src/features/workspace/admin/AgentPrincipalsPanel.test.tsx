import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, expect, it, vi } from 'vitest'
import i18n from '../../../i18n'
import AgentPrincipalsPanel from './AgentPrincipalsPanel'
import { demoAgentPrincipalsTransport, type AgentPrincipalsTransport } from './agentPrincipalsApi'

const channels = [
  { id: 'public', label: 'General' },
  { id: 'private', label: 'Confidential', isConfidential: true },
]
beforeEach(async () => {
  await i18n.changeLanguage('en')
})
it('creates scoped agents, shows a token once, rotates and revokes immediately', async () => {
  const user = userEvent.setup()
  const api = demoAgentPrincipalsTransport()
  render(<AgentPrincipalsPanel channels={channels} transport={api} />)
  await user.type(screen.getByLabelText('Display name'), 'Helper')
  await user.type(screen.getByLabelText('Agent slug'), 'helper-agent')
  expect(screen.queryByLabelText('Confidential')).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Create agent' })).toBeDisabled()
  await user.click(screen.getByLabelText('General'))
  await user.click(screen.getByRole('button', { name: 'Create agent' }))
  const first = await screen.findByText(/^kda_/)
  const firstValue = first.textContent
  expect(await api.list()).toEqual([
    expect.objectContaining({ allowedScopes: ['messages:write'], allowedChannelIds: ['public'] }),
  ])
  expect(JSON.stringify(await api.list())).not.toContain('accessToken')
  await user.click(screen.getByRole('button', { name: 'Close token' }))
  expect(screen.queryByText(firstValue!)).not.toBeInTheDocument()
  await user.click(screen.getByRole('button', { name: 'Rotate token' }))
  expect((await screen.findByText(/^kda_/)).textContent).not.toBe(firstValue)
  await user.click(screen.getByRole('button', { name: 'Revoke agent' }))
  expect(await screen.findByText('Revoked')).toBeInTheDocument()
  expect(screen.queryByText(/^kda_/)).not.toBeInTheDocument()
})
it('keeps transport failures visible and permits a refresh', async () => {
  const api: AgentPrincipalsTransport = {
    ...demoAgentPrincipalsTransport(),
    list: vi.fn().mockRejectedValueOnce(new Error('offline')).mockResolvedValue([]),
  }
  render(<AgentPrincipalsPanel transport={api} />)
  expect(await screen.findByRole('alert')).toBeVisible()
  await userEvent.click(screen.getByRole('button', { name: 'Refresh' }))
  await waitFor(() => expect(screen.queryByRole('alert')).not.toBeInTheDocument())
})
it('uses French copy and a labelled local demo without a workspace', async () => {
  await i18n.changeLanguage('fr')
  render(<AgentPrincipalsPanel />)
  expect(await screen.findByText(/Aperçu local/)).toBeVisible()
  expect(screen.getByRole('button', { name: 'Créer un agent' })).toBeDisabled()
})
