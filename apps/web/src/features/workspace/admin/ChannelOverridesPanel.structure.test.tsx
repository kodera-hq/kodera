import { screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import '../../../i18n'
import * as api from '../structureApi'
import * as iam from '../iamApi'
import * as queries from '../queries'
import { ADMIN_CHANNEL, ADMINISTRATION, CHANNEL_ACCESS } from '../structure-test-support'
import { ChannelOverridesPanel } from './ChannelOverridesPanel'
import { ORG, OWNER, WORKSPACE, renderPanel, role } from './test-support'

beforeEach(() => {
  vi.spyOn(queries, 'useWorkspaceQuery').mockReturnValue({
    data: WORKSPACE,
  } as unknown as ReturnType<typeof queries.useWorkspaceQuery>)
  vi.spyOn(api, 'getWorkspaceAdministration').mockResolvedValue(ADMINISTRATION)
  vi.spyOn(api, 'getChannelAccess').mockResolvedValue(CHANNEL_ACCESS)
  vi.spyOn(iam, 'listWorkspaceRoles').mockResolvedValue({
    roles: [role({ id: 'builders', name: 'Builders' })],
    assignments: [],
  })
  vi.spyOn(iam, 'getChannelOverrides').mockResolvedValue([])
})
afterEach(() => vi.restoreAllMocks())

describe('administration structure and base access', () => {
  it('creates categories, renames and reorders them, and only deletes empty categories', async () => {
    const user = userEvent.setup()
    const create = vi.spyOn(api, 'createWorkspaceCategory').mockResolvedValue({
      id: 'new',
      name: 'Projects',
      position: 2,
      template_key: null,
      etag: '"new"',
    })
    const patch = vi
      .spyOn(api, 'patchWorkspaceCategory')
      .mockResolvedValue(ADMINISTRATION.categories[0]!)
    const remove = vi.spyOn(api, 'deleteWorkspaceCategory').mockResolvedValue(undefined)
    renderPanel(<ChannelOverridesPanel organisationId={ORG} authority={OWNER} />)
    const structure = await screen.findByRole('heading', { name: 'Catégories et salons' })
    const panel = structure.closest('section')!
    const names = within(panel).getAllByRole('textbox', { name: 'Nom de la catégorie' })
    await user.type(names[0]!, 'Projects')
    await user.click(screen.getByRole('button', { name: 'Créer une catégorie' }))
    await waitFor(() =>
      expect(create).toHaveBeenCalledWith(ORG, { name: 'Projects' }, expect.any(String))
    )
    const general = screen.getByRole('region', { name: 'General' })
    expect(
      within(general).getByRole('button', { name: 'Supprimer la catégorie vide' })
    ).toBeDisabled()
    const name = within(general).getByRole('textbox', { name: 'Nom de la catégorie' })
    await user.clear(name)
    await user.type(name, 'Renamed')
    await user.click(within(general).getByRole('button', { name: 'Renommer la catégorie' }))
    await waitFor(() =>
      expect(patch).toHaveBeenCalledWith(ORG, 'cat', { name: 'Renamed' }, '"cat1"')
    )
    await user.click(within(general).getByRole('button', { name: 'Descendre' }))
    await waitFor(() => expect(patch).toHaveBeenCalledWith(ORG, 'cat', { position: 1 }, '"cat1"'))
    const empty = screen.getByRole('region', { name: 'Empty' })
    await user.click(within(empty).getByRole('button', { name: 'Monter' }))
    await waitFor(() => expect(patch).toHaveBeenCalledWith(ORG, 'empty', { position: 0 }, '"cat2"'))
    await user.click(within(empty).getByRole('button', { name: 'Supprimer la catégorie vide' }))
    await waitFor(() => expect(remove).toHaveBeenCalledWith(ORG, 'empty', '"cat2"'))
  })
  it('creates an uncategorised channel and opens its metadata editor', async () => {
    const user = userEvent.setup()
    const create = vi
      .spyOn(api, 'createWorkspaceChannel')
      .mockResolvedValue({ ...ADMIN_CHANNEL, id: 'created' })
    const patch = vi.spyOn(api, 'patchWorkspaceChannel').mockResolvedValue(ADMIN_CHANNEL)
    renderPanel(<ChannelOverridesPanel organisationId={ORG} authority={OWNER} />)
    await user.click(await screen.findByRole('button', { name: 'Créer un salon' }))
    const dialog = screen.getByRole('dialog')
    await user.type(within(dialog).getByRole('textbox', { name: 'Nom du salon' }), 'New room')
    await user.click(within(dialog).getByRole('button', { name: 'Créer le salon' }))
    await waitFor(() =>
      expect(create).toHaveBeenCalledWith(
        ORG,
        { category_id: null, name: 'new-room', kind: 'text', topic: '', confidential: false },
        expect.any(String)
      )
    )
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    await user.click(screen.getByRole('button', { name: 'Modifier le salon · general' }))
    const name = await screen.findByRole('textbox', { name: 'Nom du salon' })
    await user.clear(name)
    await user.type(name, 'renamed')
    await user.click(screen.getByRole('button', { name: 'Enregistrer le salon' }))
    await waitFor(() =>
      expect(patch).toHaveBeenCalledWith(
        ORG,
        'c-general',
        { name: 'renamed', topic: 'Team chat' },
        '"c1"'
      )
    )
  })
  it('archives with confirmation and restores archived channels', async () => {
    const user = userEvent.setup()
    const archive = vi
      .spyOn(api, 'archiveWorkspaceChannel')
      .mockResolvedValue({ ...ADMIN_CHANNEL, lifecycle: 'archived' })
    const restore = vi
      .spyOn(api, 'unarchiveWorkspaceChannel')
      .mockResolvedValue({ ...ADMIN_CHANNEL, id: 'archived' })
    renderPanel(<ChannelOverridesPanel organisationId={ORG} authority={OWNER} />)
    await user.click(await screen.findByRole('button', { name: 'Désarchiver · old' }))
    await waitFor(() => expect(restore).toHaveBeenCalledWith(ORG, 'archived'))
    await user.click(screen.getByRole('button', { name: 'Modifier le salon · general' }))
    await user.click(await screen.findByRole('button', { name: 'Archiver le salon' }))
    expect(archive).not.toHaveBeenCalled()
    await user.click(screen.getByRole('button', { name: 'Confirmer l’archivage' }))
    await waitFor(() => expect(archive).toHaveBeenCalledWith(ORG, 'c-general'))
  })
  it('selects the requested audio channel for base access and message.post overrides', async () => {
    const user = userEvent.setup()
    const audio = { ...ADMIN_CHANNEL, id: 'audio', kind: 'audio' as const, name: 'Voice' }
    vi.mocked(api.getWorkspaceAdministration).mockResolvedValue({
      ...ADMINISTRATION,
      uncategorised_channels: [audio],
    })
    vi.mocked(api.getChannelAccess).mockResolvedValue({ ...CHANNEL_ACCESS, channel_id: 'audio' })
    const patch = vi
      .spyOn(api, 'patchChannelAccess')
      .mockResolvedValue({ ...CHANNEL_ACCESS, mode: 'explicit' })
    const overrides = vi.spyOn(iam, 'setChannelOverrides').mockResolvedValue([])
    renderPanel(
      <ChannelOverridesPanel organisationId={ORG} authority={OWNER} initialChannelId="audio" />
    )
    await screen.findByRole('checkbox', { name: 'Écoute seule' })
    expect(api.getChannelAccess).toHaveBeenCalledWith(ORG, 'audio')
    expect(iam.getChannelOverrides).toHaveBeenLastCalledWith(ORG, 'audio')
    await user.selectOptions(screen.getByRole('combobox', { name: 'Visibilité' }), 'restricted')
    await user.click(screen.getByRole('checkbox', { name: 'Écoute seule' }))
    await user.click(screen.getByRole('button', { name: 'Enregistrer l’accès' }))
    await waitFor(() =>
      expect(patch).toHaveBeenCalledWith(
        ORG,
        'audio',
        {
          mode: 'explicit',
          policy: {
            visibility: 'restricted',
            allow_members: [],
            deny_members: ['blocked'],
            read_only: false,
            listen_only: true,
          },
        },
        '"a1"'
      )
    )
    const post = screen.getByRole('radiogroup', { name: 'Envoyer des messages' })
    await user.click(within(post).getByRole('radio', { name: 'Refuser' }))
    await user.click(screen.getByRole('button', { name: 'Enregistrer' }))
    await waitFor(() =>
      expect(overrides).toHaveBeenCalledWith(ORG, 'audio', [
        { role_id: 'builders', allow: [], deny: ['message.post'] },
      ])
    )
  })
  it('keeps role overrides available on unsupported servers and skips administration for delegates', async () => {
    vi.mocked(api.getWorkspaceAdministration).mockRejectedValue(new iam.IamUnsupported())
    const { unmount } = renderPanel(
      <ChannelOverridesPanel organisationId={ORG} authority={OWNER} initialChannelId="c-salon" />
    )
    await screen.findByRole('radiogroup', { name: 'Parler' })
    expect(screen.queryByRole('heading', { name: 'Catégories et salons' })).not.toBeInTheDocument()
    unmount()
    vi.mocked(api.getWorkspaceAdministration).mockClear()
    renderPanel(
      <ChannelOverridesPanel
        organisationId={ORG}
        authority={{ owner: false, admin: false, ceiling: 10, held: new Set(['manage_roles']) }}
      />
    )
    await screen.findByRole('radiogroup', { name: 'Envoyer des messages' })
    expect(api.getWorkspaceAdministration).not.toHaveBeenCalled()
    expect(api.getChannelAccess).not.toHaveBeenCalled()
  })
})
