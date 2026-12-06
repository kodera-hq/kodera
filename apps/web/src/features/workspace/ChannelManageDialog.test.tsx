import { screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import '../../i18n'
import { ApiProblem } from '../../api/client'
import { ChannelManageDialog } from './ChannelManageDialog'
import * as api from './structureApi'
import { IamUnsupported } from './iamApi'
import { ADMIN_CHANNEL, ADMINISTRATION, CHANNEL_ACCESS } from './structure-test-support'
import { ORG, renderPanel } from './admin/test-support'

beforeEach(() => {
  vi.spyOn(api, 'getWorkspaceAdministration').mockResolvedValue(ADMINISTRATION)
  vi.spyOn(api, 'getChannelAccess').mockResolvedValue(CHANNEL_ACCESS)
})
afterEach(() => vi.restoreAllMocks())

describe('live channel management', () => {
  it('renames, retopics and moves a channel under its displayed tag', async () => {
    const user = userEvent.setup()
    const close = vi.fn()
    const patch = vi.spyOn(api, 'patchWorkspaceChannel').mockResolvedValue(ADMIN_CHANNEL)
    const { container, client } = renderPanel(
      <ChannelManageDialog organisationId={ORG} channelId="c-general" onClose={close} />
    )
    const invalidate = vi.spyOn(client, 'invalidateQueries')
    const name = await screen.findByRole('textbox', { name: 'Nom du salon' })
    await user.clear(name)
    await user.type(name, 'planning')
    await user.clear(screen.getByRole('textbox', { name: 'Sujet' }))
    await user.type(screen.getByRole('textbox', { name: 'Sujet' }), 'Weekly work')
    await user.selectOptions(screen.getByRole('combobox', { name: 'Catégorie' }), '')
    await user.click(screen.getByRole('button', { name: 'Enregistrer le salon' }))
    await waitFor(() => expect(close).toHaveBeenCalled())
    expect(patch).toHaveBeenCalledWith(
      ORG,
      'c-general',
      { name: 'planning', topic: 'Weekly work', category_id: null },
      '"c1"'
    )
    expect(invalidate).toHaveBeenCalledWith({ queryKey: ['workspace', ORG] })
    expect(invalidate).toHaveBeenCalledWith({ queryKey: ['workspace-iam', ORG] })
    expect(container.querySelector('[style]')).toBeNull()
  })
  it('keeps archive behind a confirmation and reports the archived channel', async () => {
    const user = userEvent.setup()
    const archive = vi
      .spyOn(api, 'archiveWorkspaceChannel')
      .mockResolvedValue({ ...ADMIN_CHANNEL, lifecycle: 'archived' })
    const archived = vi.fn()
    const close = vi.fn()
    renderPanel(
      <ChannelManageDialog
        organisationId={ORG}
        channelId="c-general"
        onClose={close}
        onArchived={archived}
      />
    )
    await user.click(await screen.findByRole('button', { name: 'Archiver le salon' }))
    expect(archive).not.toHaveBeenCalled()
    await user.click(screen.getByRole('button', { name: 'Confirmer l’archivage' }))
    await waitFor(() => expect(archived).toHaveBeenCalledWith('c-general'))
    expect(close).toHaveBeenCalled()
  })
  it('preserves member policy while restricting visibility and text posting', async () => {
    const user = userEvent.setup()
    const patch = vi.spyOn(api, 'patchChannelAccess').mockResolvedValue({
      ...CHANNEL_ACCESS,
      mode: 'explicit',
      visibility: 'restricted',
      read_only: true,
      etag: '"a2"',
    })
    renderPanel(
      <ChannelManageDialog organisationId={ORG} channelId="c-general" onClose={vi.fn()} />
    )
    await user.selectOptions(
      await screen.findByRole('combobox', { name: 'Visibilité' }),
      'restricted'
    )
    await user.click(screen.getByRole('checkbox', { name: 'Lecture seule' }))
    await user.click(screen.getByRole('button', { name: 'Enregistrer l’accès' }))
    await waitFor(() =>
      expect(patch).toHaveBeenCalledWith(
        ORG,
        'c-general',
        {
          mode: 'explicit',
          policy: {
            visibility: 'restricted',
            allow_members: [],
            deny_members: ['blocked'],
            read_only: true,
            listen_only: false,
          },
        },
        '"a1"'
      )
    )
    expect(await screen.findByRole('status')).toHaveTextContent('Enregistré.')
    expect(screen.queryByRole('checkbox', { name: 'Écoute seule' })).not.toBeInTheDocument()
  })
  it('blocks stale metadata until the user reloads the current settings', async () => {
    const user = userEvent.setup()
    vi.spyOn(api, 'patchWorkspaceChannel').mockRejectedValue(
      new ApiProblem({ status: 412, type: null, title: 'stale' })
    )
    renderPanel(
      <ChannelManageDialog organisationId={ORG} channelId="c-general" onClose={vi.fn()} />
    )
    await user.click(await screen.findByRole('button', { name: 'Enregistrer le salon' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('Ce salon a changé')
    expect(screen.getByRole('button', { name: 'Enregistrer le salon' })).toBeDisabled()
    vi.mocked(api.getWorkspaceAdministration).mockResolvedValue({
      ...ADMINISTRATION,
      categories: [
        {
          ...ADMINISTRATION.categories[0]!,
          channels: [{ ...ADMIN_CHANNEL, name: 'changed', etag: '"c2"' }],
        },
      ],
    })
    await user.click(screen.getByRole('button', { name: 'Recharger les paramètres' }))
    await waitFor(() =>
      expect(screen.getByRole('textbox', { name: 'Nom du salon' })).toHaveValue('changed')
    )
  })
  it('explains unavailable servers without rendering raw server text', async () => {
    vi.mocked(api.getWorkspaceAdministration).mockRejectedValue(new IamUnsupported())
    renderPanel(
      <ChannelManageDialog organisationId={ORG} channelId="c-general" onClose={vi.fn()} />
    )
    expect(await screen.findByRole('alert')).toHaveTextContent('ne sont pas disponibles')
  })
})

it('requires permanent deletion confirmation, sends the tag, and reports removal', async () => {
  const user = userEvent.setup()
  const remove = vi.spyOn(api, 'deleteWorkspaceChannel').mockResolvedValue(undefined)
  const removed = vi.fn()
  const close = vi.fn()
  const { container } = renderPanel(
    <ChannelManageDialog
      organisationId={ORG}
      channelId="c-general"
      onClose={close}
      onArchived={removed}
    />
  )
  await user.click(await screen.findByRole('button', { name: 'Supprimer définitivement le salon' }))
  expect(remove).not.toHaveBeenCalled()
  await user.click(screen.getAllByRole('button', { name: 'Annuler' }).at(-1)!)
  expect(remove).not.toHaveBeenCalled()
  await user.click(screen.getByRole('button', { name: 'Supprimer définitivement le salon' }))
  await user.click(screen.getByRole('button', { name: 'Confirmer la suppression définitive' }))
  await waitFor(() => expect(removed).toHaveBeenCalledWith('c-general'))
  expect(remove).toHaveBeenCalledWith(ORG, 'c-general', '"c1"')
  expect(close).toHaveBeenCalled()
  expect(container.querySelector('[style]')).toBeNull()
})

it('keeps stale deletion visible and does not navigate away', async () => {
  const user = userEvent.setup()
  vi.spyOn(api, 'deleteWorkspaceChannel').mockRejectedValue(
    new ApiProblem({
      status: 412,
      type: 'https://kodera.io/problems/precondition-failed',
      title: 'stale',
    })
  )
  const removed = vi.fn()
  renderPanel(
    <ChannelManageDialog
      organisationId={ORG}
      channelId="c-general"
      onClose={vi.fn()}
      onArchived={removed}
    />
  )
  await user.click(await screen.findByRole('button', { name: 'Supprimer définitivement le salon' }))
  await user.click(screen.getByRole('button', { name: 'Confirmer la suppression définitive' }))
  await screen.findByRole('alert')
  expect(removed).not.toHaveBeenCalled()
  expect(screen.getByRole('button', { name: 'Confirmer la suppression définitive' })).toBeDisabled()
})
