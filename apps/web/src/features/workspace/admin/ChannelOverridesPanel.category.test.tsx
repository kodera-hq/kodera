import { screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import '../../../i18n'
import * as api from '../iamApi'
import * as structure from '../structureApi'
import * as queries from '../queries'
import { ADMINISTRATION, CHANNEL_ACCESS } from '../structure-test-support'
import { ChannelOverridesPanel } from './ChannelOverridesPanel'
import { ORG, OWNER, WORKSPACE, renderPanel, role } from './test-support'

beforeEach(() => {
  vi.spyOn(queries, 'useWorkspaceQuery').mockReturnValue({
    data: WORKSPACE,
  } as unknown as ReturnType<typeof queries.useWorkspaceQuery>)
  vi.spyOn(structure, 'getWorkspaceAdministration').mockResolvedValue(ADMINISTRATION)
  vi.spyOn(structure, 'getChannelAccess').mockResolvedValue(CHANNEL_ACCESS)
  vi.spyOn(api, 'listWorkspaceRoles').mockResolvedValue({
    roles: [role({ id: 'builders', name: 'Builders', position: 1 })],
    assignments: [],
  })
  vi.spyOn(api, 'getChannelOverrides').mockResolvedValue([])
  vi.spyOn(api, 'getCategoryOverrides').mockResolvedValue([])
})
afterEach(() => vi.restoreAllMocks())

it('edits category capabilities, saves before syncing, and announces completion', async () => {
  const user = userEvent.setup()
  const entry: api.ChannelOverride = { role_id: 'builders', allow: [], deny: ['media.speak'] }
  const put = vi.spyOn(api, 'putCategoryOverrides').mockResolvedValue([entry])
  const sync = vi
    .spyOn(api, 'syncCategoryOverridesToChannels')
    .mockResolvedValue({ synced_channels: 2, data: [entry] })
  renderPanel(<ChannelOverridesPanel organisationId={ORG} authority={OWNER} />)
  await user.click(await screen.findByRole('combobox', { name: 'Appliquer les permissions à' }))
  await user.click(screen.getByRole('option', { name: 'Catégorie' }))
  const speak = await screen.findByRole('radiogroup', { name: 'Parler' })
  expect(screen.getAllByRole('radiogroup')).toHaveLength(4)
  await user.click(within(speak).getByRole('radio', { name: 'Refuser' }))
  const syncButton = screen.getByRole('button', {
    name: 'Synchroniser vers les salons de la catégorie',
  })
  expect(syncButton).toBeDisabled()
  await user.click(screen.getByRole('button', { name: 'Enregistrer' }))
  await waitFor(() => expect(put).toHaveBeenCalledWith(ORG, 'cat', [entry]))
  await waitFor(() => expect(syncButton).not.toBeDisabled())
  await user.click(syncButton)
  await waitFor(() => expect(sync).toHaveBeenCalledWith(ORG, 'cat', expect.any(String)))
  await screen.findByText('Permissions synchronisées vers les salons de la catégorie.')
})

it('preserves delegated companion-capability ceilings in category scope', async () => {
  const user = userEvent.setup()
  renderPanel(
    <ChannelOverridesPanel
      organisationId={ORG}
      authority={{
        owner: false,
        admin: false,
        ceiling: 20,
        held: new Set(['manage_roles', 'channel.view', 'message.post']),
      }}
    />
  )
  await user.click(await screen.findByRole('combobox', { name: 'Appliquer les permissions à' }))
  await user.click(screen.getByRole('option', { name: 'Catégorie' }))
  const post = await screen.findByRole('radiogroup', { name: 'Envoyer des messages' })
  expect(within(post).getByRole('radio', { name: 'Autoriser' })).toBeDisabled()
  const view = screen.getByRole('radiogroup', { name: 'Voir les salons' })
  expect(within(view).getByRole('radio', { name: 'Autoriser' })).not.toBeDisabled()
})
