import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { createRef } from 'react'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import i18n from '../../i18n'
import { createLocalDrafts, type DraftChannel } from './draftChannel'
import type { EspaceStoreLike } from './liveViewModel'
import { mentioning, MessageComposer } from './MessageComposer'

const ROOM = '!room:kodera.test'
const ME = '@me:kodera.test'

function draftFor(): DraftChannel {
  const local = createLocalDrafts()
  const key = `${ME}\n${ROOM}`
  return {
    subscribe: local.subscribe,
    read: () => local.read(key),
    update: (patch) => local.update(key, patch),
    command: (effect, patch) => {
      if (patch !== undefined) local.update(key, patch)
      effect()
      return true
    },
  }
}

function renderComposer() {
  const send = vi.fn(async () => undefined)
  const store = {
    subscribe: () => () => undefined,
    getSnapshot: () => ({}) as never,
    getUserId: () => ME,
    getTimeline: () => [],
    getThread: () => [],
    send,
    edit: vi.fn(async () => undefined),
    remove: vi.fn(async () => undefined),
    toggleReaction: vi.fn(async () => undefined),
  } as unknown as EspaceStoreLike
  render(
    <MessageComposer
      store={store}
      roomId={ROOM}
      viewerId={ME}
      draft={draftFor()}
      channelName="général"
      simulation={false}
      narrow={false}
      navigationUnsettled={false}
      inputId="composer"
      guidanceId="guidance"
      members={[]}
      attachmentStaged={false}
      onStagingChange={() => undefined}
      onInvite={undefined}
      onMentionStart={() => undefined}
      onEdit={() => undefined}
      onAnnounce={() => undefined}
      mentionRef={createRef()}
      insertRef={createRef()}
    />
  )
  const field = screen.getByRole('textbox', { name: /général/ }) as HTMLTextAreaElement
  return { send, field, user: userEvent.setup() }
}

const optionNames = () =>
  within(screen.getByRole('listbox', { name: 'Commandes slash' }))
    .getAllByRole('option')
    .map((option) => option.textContent?.split(' — ')[0])

beforeEach(async () => {
  await i18n.changeLanguage('fr')
})

describe('the composer’s slash menu', () => {
  it('opens on « / » with the commands, and narrows as the command is typed', async () => {
    const { field, user } = renderComposer()
    expect(screen.queryByRole('listbox')).toBeNull()
    await user.type(field, '/')
    expect(optionNames()).toEqual(['/code', '/poll', '/quote', '/shrug', '/topic', '/support'])
    expect(field).toHaveAttribute(
      'aria-controls',
      screen.getByRole('listbox', { name: 'Commandes slash' }).id
    )
    await user.type(field, 'po')
    expect(optionNames()).toEqual(['/poll'])
    await user.type(field, 'x')
    expect(screen.queryByRole('listbox')).toBeNull()
  })

  it('moves with the arrows and applies the highlighted command on Enter without sending', async () => {
    const { field, user, send } = renderComposer()
    await user.type(field, '/')
    await user.keyboard('{ArrowDown}{ArrowDown}')
    expect(screen.getByRole('option', { selected: true })).toHaveTextContent('/quote')
    await user.keyboard('{ArrowUp}{ArrowUp}{ArrowUp}')
    // Cycles from the first command to the last.
    expect(screen.getByRole('option', { selected: true })).toHaveTextContent('/support')
    await user.keyboard('{ArrowDown}{ArrowDown}{ArrowDown}{ArrowDown}{Enter}')
    expect(field).toHaveValue('¯\\_(ツ)_/¯ ')
    expect(screen.queryByRole('listbox')).toBeNull()
    expect(send).not.toHaveBeenCalled()
  })

  it('inserts an interactive /poll template from the slash menu that sends a real poll', async () => {
    const { field, user, send } = renderComposer()
    await user.type(field, '/po')
    await user.keyboard('{Enter}')
    expect(field).toHaveValue('/poll "Question ?" "Choix 1" "Choix 2"')
    expect(screen.queryByRole('listbox')).toBeNull()
    expect(send).not.toHaveBeenCalled()
    await user.keyboard('{Enter}')
    await waitFor(() =>
      expect(send).toHaveBeenCalledWith(
        ROOM,
        expect.any(String),
        expect.objectContaining({
          poll: expect.objectContaining({
            question: 'Question ?',
            options: ['Choix 1', 'Choix 2'],
          }),
        })
      )
    )
  })

  it('applies /code on Tab with the caret on the block’s middle line', async () => {
    const { field, user, send } = renderComposer()
    await user.type(field, '/co')
    await user.keyboard('{Tab}')
    expect(field).toHaveValue('```\n\n```')
    await waitFor(() => expect(field.selectionStart).toBe(4))
    expect(field).toHaveFocus()
    expect(send).not.toHaveBeenCalled()
  })

  it('closes on Escape and keeps what was typed', async () => {
    const { field, user, send } = renderComposer()
    await user.type(field, '/po')
    await user.keyboard('{Escape}')
    expect(screen.queryByRole('listbox')).toBeNull()
    expect(field).toHaveValue('/po')
    expect(send).not.toHaveBeenCalled()
  })

  it('closes once the command has arguments, so Enter sends a full /poll', async () => {
    const { field, user, send } = renderComposer()
    await user.type(field, '/poll "Déjeuner ?" "Oui" "Non"')
    expect(screen.queryByRole('listbox')).toBeNull()
    await user.keyboard('{Enter}')
    await waitFor(() =>
      expect(send).toHaveBeenCalledWith(
        ROOM,
        expect.any(String),
        expect.objectContaining({
          poll: expect.objectContaining({ question: 'Déjeuner ?', options: ['Oui', 'Non'] }),
        })
      )
    )
    expect(field).toHaveValue('')
  })
})

describe('the composer’s formatting', () => {
  async function typedAndSelected(text: string, start: number, end: number) {
    const context = renderComposer()
    await context.user.type(context.field, text)
    context.field.setSelectionRange(start, end)
    return context
  }

  it('wraps the selection from the toolbar and keeps it selected', async () => {
    const { field, user } = await typedAndSelected('word', 0, 4)
    const toolbar = screen.getByRole('toolbar', { name: 'Mise en forme du message' })
    await user.click(within(toolbar).getByRole('button', { name: 'Italique' }))
    expect(field).toHaveValue('*word*')
    await waitFor(() => expect([field.selectionStart, field.selectionEnd]).toEqual([1, 5]))
    expect(field).toHaveFocus()
    await user.click(within(toolbar).getByRole('button', { name: 'Code en ligne' }))
    expect(field).toHaveValue('*`word`*')
  })

  it('draws a code block and a quote around the selection', async () => {
    const { field, user } = await typedAndSelected('word', 0, 4)
    const toolbar = screen.getByRole('toolbar', { name: 'Mise en forme du message' })
    await user.click(within(toolbar).getByRole('button', { name: 'Bloc de code' }))
    expect(field).toHaveValue('```\nword\n```')
    await user.clear(field)
    await user.type(field, 'cited')
    field.setSelectionRange(0, 5)
    await user.click(within(toolbar).getByRole('button', { name: 'Citation' }))
    expect(field).toHaveValue('> cited')
  })

  it.each([
    ['Control', 'b', '**word**'],
    ['Control', 'i', '*word*'],
    ['Control', 'e', '`word`'],
    ['Meta', 'b', '**word**'],
    ['Meta', 'i', '*word*'],
    ['Meta', 'e', '`word`'],
  ])('wraps the selection on %s+%s', async (modifier, key, expected) => {
    const { field, user, send } = await typedAndSelected('word', 0, 4)
    await user.keyboard(`{${modifier}>}${key}{/${modifier}}`)
    expect(field).toHaveValue(expected)
    expect(send).not.toHaveBeenCalled()
  })

  it('puts the caret between the markers when nothing is selected', async () => {
    const { field, user } = await typedAndSelected('Voir ', 5, 5)
    await user.keyboard('{Control>}b{/Control}')
    expect(field).toHaveValue('Voir ****')
    await waitFor(() => expect([field.selectionStart, field.selectionEnd]).toEqual([7, 7]))
  })

  it('ignores repeated Enter keydowns and never notifies mentions written inside code blocks or inline code', async () => {
    const { field, user, send } = renderComposer()
    await user.type(field, '/po')
    await user.keyboard('{Enter}')
    expect(field).toHaveValue('/poll "Question ?" "Choix 1" "Choix 2"')
    fireEvent.keyDown(field, { key: 'Enter', repeat: true })
    expect(send).not.toHaveBeenCalled()

    const members = [{ userId: '@miguel:kodera.test', label: 'Miguel' }]
    expect(mentioning('`@Miguel` et `@salon`\n```\n@Miguel\n@room\n```', members)).toEqual({})
    expect(mentioning('**gras ` seul** puis `@Miguel` et `@salon`', members)).toEqual({})
    expect(mentioning('Bonjour @Miguel', members)).toMatchObject({
      mentions: ['@miguel:kodera.test'],
    })

    const duplicateMembers = [
      { userId: '@alice-1:kodera.test', label: 'Alice' },
      { userId: '@alice-2:kodera.test', label: 'Alice' },
    ]
    expect(mentioning('Bonjour @Alice', duplicateMembers)).toEqual({})
    expect(mentioning('Bonjour @alice-2:kodera.test', duplicateMembers)).toEqual({
      mentions: ['@alice-2:kodera.test'],
      mentionTargets: [{ userId: '@alice-2:kodera.test', label: 'alice-2:kodera.test' }],
    })
    expect(
      mentioning('Voir @victim:kodera.test', [
        { userId: '@mallory:evil.test', label: 'victim:kodera.test' },
      ])
    ).toEqual({})
    expect(
      mentioning('[caché @salon @Miguel](https://matrix.to/#/@bob:kodera.test)', members)
    ).toEqual({})
    expect(mentioning('@room[mate](https://kodera.io)', members)).toEqual({})
    expect(
      mentioning('@Mig**uel** et @Mi~~gue~~l et @Mi[guel](https://example.com)', members)
    ).toEqual({})
    expect(mentioning('@ro**om** et @sa*lon* et @Miguel*ine*', members)).toEqual({})
    expect(mentioning('**@Miguel** et *@room*', members)).toEqual({
      mentions: ['@miguel:kodera.test'],
      mentionsRoom: true,
      mentionTargets: [{ userId: '@miguel:kodera.test', label: 'Miguel' }],
    })
    expect(
      mentioning('[caché @room](https://matrix.to/#/@bob:[2001:db8::1]:8448)', members)
    ).toEqual({})
    expect(mentioning('```\r\n` @salon\r\n  ```\r\ntexte', members)).toEqual({})
    expect(
      mentioning('Bonjour @room-admin:kodera.test', [
        { userId: '@room-admin:kodera.test', label: 'Room Admin' },
      ])
    ).toEqual({
      mentions: ['@room-admin:kodera.test'],
      mentionTargets: [{ userId: '@room-admin:kodera.test', label: 'room-admin:kodera.test' }],
    })
    expect(
      mentioning('Bonjour @salon-user:kodera.test', [
        { userId: '@salon-user:kodera.test', label: 'Salon' },
      ])
    ).toEqual({
      mentions: ['@salon-user:kodera.test'],
      mentionTargets: [{ userId: '@salon-user:kodera.test', label: 'salon-user:kodera.test' }],
    })
  })
})
