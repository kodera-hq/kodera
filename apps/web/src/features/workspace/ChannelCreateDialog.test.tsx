import { act, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, it, vi } from 'vitest'
import i18n from '../../i18n'
import { ChannelCreateDialog } from './ChannelCreateDialog'

it('validates duplicate names, creates voice rooms and dismisses with Escape', async () => {
  const create = vi.fn()
  const close = vi.fn()
  const user = userEvent.setup()
  render(
    <ChannelCreateDialog
      open
      category={{ id: 'community', name: 'Community', template_key: null, channels: [] }}
      existingNames={['general']}
      onCreate={create}
      onClose={close}
    />
  )
  const name = screen.getByRole('textbox', { name: 'Nom du salon' })
  await user.type(name, 'GENERAL')
  await user.click(screen.getByRole('button', { name: 'Créer le salon' }))
  expect(screen.getByRole('alert')).toBeInTheDocument()
  expect(create).not.toHaveBeenCalled()
  // Confidential toggle defaults OFF (Tier 2 opt-in) on text channels, and opts in when checked.
  const confToggle = screen.getByRole('checkbox', {
    name: /Salon confidentiel chiffré de bout en bout/,
  })
  expect(confToggle).not.toBeChecked()

  await user.clear(name)
  await user.type(name, 'Équipe Office')
  await user.type(
    screen.getByRole('textbox', { name: 'Description ou sujet (facultatif)' }),
    'Weekly planning'
  )
  await user.selectOptions(screen.getByRole('combobox', { name: 'Accès au salon' }), 'invite')
  await user.selectOptions(screen.getByRole('combobox', { name: 'Type de salon' }), 'audio')
  await user.click(screen.getByRole('button', { name: 'Créer le salon' }))
  expect(create).toHaveBeenCalledWith('equipe-office', 'audio', {
    topic: 'Weekly planning',
    access: 'invite',
  })
  await user.keyboard('{Escape}')
  expect(close).toHaveBeenCalled()
})

it('opts a text channel into Tier 2 zero-knowledge confidential mode only when explicitly checked', async () => {
  const create = vi.fn()
  const user = userEvent.setup()
  render(
    <ChannelCreateDialog
      open
      category={{ id: 'direction', name: 'Direction', template_key: null, channels: [] }}
      existingNames={['general']}
      onCreate={create}
      onClose={() => undefined}
    />
  )
  await user.type(screen.getByRole('textbox', { name: 'Nom du salon' }), 'Conseil exécutif')
  const confToggle = screen.getByRole('checkbox', {
    name: /Salon confidentiel chiffré de bout en bout/,
  })
  expect(confToggle).not.toBeChecked()
  await user.click(confToggle)
  expect(confToggle).toBeChecked()
  await user.click(screen.getByRole('button', { name: 'Créer le salon' }))
  expect(create).toHaveBeenCalledWith('conseil-executif', 'text', {
    topic: '',
    access: 'members',
    confidential: true,
  })
})

it('restricts a live member to an uncategorised public channel and awaits completion', async () => {
  const user = userEvent.setup()
  let finish: (() => void) | undefined
  const create = vi.fn(
    () =>
      new Promise<void>((resolve) => {
        finish = resolve
      })
  )
  render(
    <ChannelCreateDialog
      open
      live
      canAdminister={false}
      category={null}
      existingNames={[]}
      onCreate={create}
      onClose={vi.fn()}
    />
  )
  expect(screen.queryByRole('combobox', { name: 'Accès au salon' })).not.toBeInTheDocument()
  expect(screen.queryByRole('checkbox')).not.toBeInTheDocument()
  expect(
    screen.queryByText('Ce salon reste dans cet espace de démonstration.')
  ).not.toBeInTheDocument()
  await user.type(screen.getByRole('textbox', { name: 'Nom du salon' }), 'project')
  await user.click(screen.getByRole('button', { name: 'Créer le salon' }))
  expect(create).toHaveBeenCalledWith('project', 'text', { topic: '', access: 'members' })
  expect(screen.getByRole('button', { name: 'Créer le salon' })).toHaveAttribute(
    'aria-disabled',
    'true'
  )
  await act(async () => finish?.())
  expect(screen.getByRole('button', { name: 'Créer le salon' })).not.toHaveAttribute(
    'aria-disabled',
    'true'
  )
})

it('keeps the form open after an asynchronous live creation failure', async () => {
  const user = userEvent.setup()
  render(
    <ChannelCreateDialog
      open
      live
      category={null}
      existingNames={[]}
      onCreate={vi.fn().mockRejectedValue(new Error('unavailable'))}
      onClose={vi.fn()}
    />
  )
  await user.type(screen.getByRole('textbox', { name: 'Nom du salon' }), 'project')
  await user.click(screen.getByRole('button', { name: 'Créer le salon' }))
  expect(await screen.findByRole('alert')).toHaveTextContent('Impossible de créer le salon')
  expect(screen.getByRole('textbox', { name: 'Nom du salon' })).toHaveValue('project')
})

afterEach(async () => {
  await i18n.changeLanguage('fr')
})

it.each([
  [
    'fr',
    'Seules les personnes du salon peuvent lire les messages, même Kodera ne peut pas les lire. Les messages programmés et la recherche dans les messages ne sont pas disponibles.',
  ],
  [
    'en',
    'Only people in the channel can read the messages; even Kodera cannot read them. Scheduled messages and message search are not available.',
  ],
])('explains confidentiality and its limitations plainly in %s', async (language, hint) => {
  await i18n.changeLanguage(language)
  render(
    <ChannelCreateDialog
      open
      category={null}
      existingNames={[]}
      onCreate={vi.fn()}
      onClose={vi.fn()}
    />
  )
  expect(screen.getByText(hint)).toBeVisible()
  expect(
    screen.queryByText(/indexation serveur|server indexing|zero-knowledge|zéro-connaissance/)
  ).toBeNull()
})
