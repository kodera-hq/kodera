import { createRef } from 'react'
import { describe, expect, it, vi } from 'vitest'
import { act, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MessageComposer, ThreadComposer } from './MessageComposer'
import type { DraftChannel } from './draftChannel'
import type { ChannelDraft } from './EspaceDraftProvider'
import type { EspaceStoreLike } from './liveViewModel'
import { markOutboxQueuedErrorForTest, markTimelineFailedErrorForTest } from './matrix/store'
import { timelineView } from './matrix/timeline'
import { POLL_END_EVENT, POLL_FIELD } from '../polls/pollState'

const ROOM = '!room-durability:acme.test'
const VIEWER = '@alice:acme.test'

function makeDraft(initial?: Partial<ChannelDraft>) {
  let state: ChannelDraft = {
    text: '',
    threadText: '',
    threadRoot: null,
    replyTo: null,
    editing: null,
    ...initial,
  }
  const listeners = new Set<() => void>()
  const channel: DraftChannel = {
    subscribe: (fn) => {
      listeners.add(fn)
      return () => listeners.delete(fn)
    },
    read: () => state,
    update: (patch) => {
      const change = typeof patch === 'function' ? patch(state) : patch
      state = { ...state, ...change }
      listeners.forEach((fn) => fn())
      return true
    },
    command: (effect, patch) => {
      if (patch !== undefined) {
        state = { ...state, ...patch }
        listeners.forEach((fn) => fn())
      }
      effect()
      return true
    },
  }
  return { channel, read: () => state }
}

function makeStore(send: EspaceStoreLike['send']): EspaceStoreLike {
  return {
    subscribe: () => () => undefined,
    getSnapshot: () => 0,
    getTimeline: () => [],
    getRoomBoundary: () => 'ordinary',
    send,
    edit: vi.fn(async () => undefined),
    redact: vi.fn(async () => undefined),
    react: vi.fn(async () => undefined),
    setTyping: vi.fn(),
  } as unknown as EspaceStoreLike
}

describe('MessageComposer and ThreadComposer send durability', () => {
  it('preserves draft and exposes Delete (no futile Retry) when oversized UTF-8 send rejects', async () => {
    const user = userEvent.setup()
    const send = vi
      .fn()
      .mockRejectedValueOnce(
        new Error('Message exceeds maximum offline outbox size. No content was sent.')
      )
    const { channel, read } = makeDraft({ text: 'Oversized draft payload' })

    render(
      <MessageComposer
        store={makeStore(send)}
        roomId={ROOM}
        viewerId={VIEWER}
        draft={channel}
        channelName="general"
        simulation={false}
        narrow={false}
        navigationUnsettled={false}
        inputId="msg-input"
        guidanceId="msg-guidance"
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

    await user.click(screen.getByRole('textbox'))
    await user.keyboard('{Enter}')

    await waitFor(() => expect(screen.getByTestId('composer-send-error')).toBeInTheDocument())
    expect(screen.queryByTestId('composer-send-retry')).not.toBeInTheDocument()
    expect(read().text).toBe('Oversized draft payload')

    await user.click(screen.getByTestId('composer-send-discard'))
    expect(screen.queryByTestId('composer-send-error')).not.toBeInTheDocument()
    expect(read().text).toBe('')
  })

  it('preserves draft when offline outbox capacity (33rd message) rejects and allows Delete', async () => {
    const user = userEvent.setup()
    const send = vi
      .fn()
      .mockRejectedValue(new Error('Offline outbox capacity reached. No content was sent.'))
    const { channel, read } = makeDraft({ text: '33rd offline message' })

    render(
      <MessageComposer
        store={makeStore(send)}
        roomId={ROOM}
        viewerId={VIEWER}
        draft={channel}
        channelName="general"
        simulation={false}
        narrow={false}
        navigationUnsettled={false}
        inputId="msg-input-33"
        guidanceId="msg-guidance-33"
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

    await user.click(screen.getByRole('textbox'))
    await user.keyboard('{Enter}')

    await waitFor(() => expect(screen.getByTestId('composer-send-error')).toBeInTheDocument())
    expect(read().text).toBe('33rd offline message')

    await user.click(screen.getByTestId('composer-send-discard'))
    expect(screen.queryByTestId('composer-send-error')).not.toBeInTheDocument()
    expect(read().text).toBe('')
  })

  it('preserves draft and shows role="alert" archived error when channel is archived', async () => {
    const user = userEvent.setup()
    const send = vi
      .fn()
      .mockRejectedValueOnce(new Error('This channel is archived. No content was sent.'))
    const { channel, read } = makeDraft({ text: 'Draft in archived channel' })

    render(
      <MessageComposer
        store={makeStore(send)}
        roomId={ROOM}
        viewerId={VIEWER}
        draft={channel}
        channelName="general"
        simulation={false}
        narrow={false}
        navigationUnsettled={false}
        inputId="msg-input-att"
        guidanceId="msg-guidance-att"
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

    await user.click(screen.getByRole('textbox'))
    await user.keyboard('{Enter}')
    await waitFor(() => expect(screen.getByTestId('composer-send-error')).toBeInTheDocument())
    expect(screen.getByTestId('composer-send-error')).toHaveAttribute('role', 'alert')
    expect(screen.getByTestId('composer-send-error')).toHaveTextContent(/archiv/i)
    expect(screen.queryByTestId('composer-send-retry')).not.toBeInTheDocument()
    expect(read().text).toBe('Draft in archived channel')
  })

  it('preserves newer typing when an in-flight first submission settles or rejects', async () => {
    const user = userEvent.setup()
    let rejectFirst!: (err: Error) => void
    const firstPromise = new Promise<void>((_res, rej) => {
      rejectFirst = rej
    })
    const send = vi.fn().mockReturnValueOnce(firstPromise)
    const { channel, read } = makeDraft({ text: 'First message' })

    render(
      <MessageComposer
        store={makeStore(send)}
        roomId={ROOM}
        viewerId={VIEWER}
        draft={channel}
        channelName="general"
        simulation={false}
        narrow={false}
        navigationUnsettled={false}
        inputId="msg-input-race"
        guidanceId="msg-guidance-race"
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

    await user.click(screen.getByRole('textbox'))
    await user.keyboard('{Enter}')

    // User edits draft to a second message while first submission is still in flight.
    act(() => {
      channel.update({ text: 'Second newer draft' })
    })
    await act(async () => {
      rejectFirst(new Error('Offline outbox capacity reached. No content was sent.'))
      await Promise.resolve()
    })

    await waitFor(() => expect(screen.getByTestId('composer-send-error')).toBeInTheDocument())
    expect(read().text).toBe('Second newer draft')

    // Discarding the failed first send preserves the user's newer draft.
    await user.click(screen.getByTestId('composer-send-discard'))
    expect(read().text).toBe('Second newer draft')
  })

  it('preserves thread draft and offers Retry/Delete when thread store.send rejects', async () => {
    const user = userEvent.setup()
    const send = vi
      .fn()
      .mockRejectedValueOnce(new Error('Offline outbox capacity reached. No content was sent.'))
      .mockResolvedValueOnce(undefined)
    const { channel, read } = makeDraft({ threadText: 'Thread reply' })

    render(
      <ThreadComposer
        store={makeStore(send)}
        roomId={ROOM}
        rootEventId="$root-1"
        draft={channel}
        simulation={false}
        navigationUnsettled={false}
        inputId="thread-input"
        guidanceId="thread-guidance"
        members={[]}
        onMentionStart={() => undefined}
      />
    )

    await user.click(screen.getByRole('combobox'))
    await user.keyboard('{Enter}')

    await waitFor(() => expect(screen.getByTestId('thread-send-error')).toBeInTheDocument())
    expect(read().threadText).toBe('Thread reply')

    await user.click(screen.getByTestId('thread-send-retry'))
    await waitFor(() => expect(screen.queryByTestId('thread-send-error')).not.toBeInTheDocument())
    expect(read().threadText).toBe('')
  })

  it('prevents duplicate sends on double Enter while first submission is in flight', async () => {
    const user = userEvent.setup()
    let resolveFirst!: () => void
    const send = vi.fn(
      () =>
        new Promise<void>((res) => {
          resolveFirst = res
        })
    )
    const { channel } = makeDraft({ text: 'No duplicate' })

    render(
      <MessageComposer
        store={makeStore(send)}
        roomId={ROOM}
        viewerId={VIEWER}
        draft={channel}
        channelName="general"
        simulation={false}
        narrow={false}
        navigationUnsettled={false}
        inputId="msg-input-dup"
        guidanceId="msg-guidance-dup"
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

    await user.click(screen.getByRole('textbox'))
    await user.keyboard('{Enter}{Enter}')
    expect(send).toHaveBeenCalledTimes(1)

    await act(async () => {
      resolveFirst()
      await Promise.resolve()
    })
    expect(send).toHaveBeenCalledTimes(1)
  })

  it('keeps newer failure controls when an earlier submission resolves out of order', async () => {
    const user = userEvent.setup()
    let resolveA!: () => void
    let rejectB!: (err: Error) => void
    const send = vi
      .fn()
      .mockReturnValueOnce(
        new Promise<void>((res) => {
          resolveA = res
        })
      )
      .mockReturnValueOnce(
        new Promise<void>((_res, rej) => {
          rejectB = rej
        })
      )
    const { channel } = makeDraft({ text: 'Message A' })

    render(
      <MessageComposer
        store={makeStore(send)}
        roomId={ROOM}
        viewerId={VIEWER}
        draft={channel}
        channelName="general"
        simulation={false}
        narrow={false}
        navigationUnsettled={false}
        inputId="msg-input-ooo"
        guidanceId="msg-guidance-ooo"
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

    await user.click(screen.getByRole('textbox'))
    await user.keyboard('{Enter}')
    act(() => {
      channel.update({ text: 'Message B' })
    })
    await user.keyboard('{Enter}')

    await act(async () => {
      rejectB(new Error('Offline outbox capacity reached. No content was sent.'))
      await Promise.resolve()
    })
    await waitFor(() => expect(screen.getByTestId('composer-send-error')).toBeInTheDocument())

    await act(async () => {
      resolveA()
      await Promise.resolve()
    })
    expect(screen.getByTestId('composer-send-error')).toBeInTheDocument()
  })

  it('scopes thread failures to their threadRootId when switching threads before rejection', async () => {
    const user = userEvent.setup()
    let rejectThreadA!: (err: Error) => void
    const send = vi.fn(
      () =>
        new Promise<void>((_res, rej) => {
          rejectThreadA = rej
        })
    )
    const { channel } = makeDraft({ threadText: 'Reply for A' })

    const { rerender } = render(
      <ThreadComposer
        store={makeStore(send)}
        roomId={ROOM}
        rootEventId="$thread-A"
        draft={channel}
        simulation={false}
        navigationUnsettled={false}
        inputId="thread-input-scope"
        guidanceId="thread-guidance-scope"
        members={[]}
        onMentionStart={() => undefined}
      />
    )

    await user.click(screen.getByRole('combobox'))
    await user.keyboard('{Enter}')

    rerender(
      <ThreadComposer
        store={makeStore(send)}
        roomId={ROOM}
        rootEventId="$thread-B"
        draft={channel}
        simulation={false}
        navigationUnsettled={false}
        inputId="thread-input-scope"
        guidanceId="thread-guidance-scope"
        members={[]}
        onMentionStart={() => undefined}
      />
    )

    await act(async () => {
      rejectThreadA(new Error('Offline outbox capacity reached. No content was sent.'))
      await Promise.resolve()
    })
    expect(screen.queryByTestId('thread-send-error')).not.toBeInTheDocument()
  })

  it('restores rejected /poll command text when draft is empty', async () => {
    const user = userEvent.setup()
    const send = vi.fn().mockRejectedValueOnce(new Error('Offline outbox capacity reached.'))
    const { channel, read } = makeDraft({ text: '/poll "Release?" "Now" "Later"' })

    render(
      <MessageComposer
        store={makeStore(send)}
        roomId={ROOM}
        viewerId={VIEWER}
        draft={channel}
        channelName="general"
        simulation={false}
        narrow={false}
        navigationUnsettled={false}
        inputId="msg-input-poll-fail"
        guidanceId="msg-guidance-poll-fail"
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

    await user.click(screen.getByRole('textbox'))
    await user.keyboard('{Enter}')

    await waitFor(() => expect(screen.getByTestId('composer-poll-error')).toBeInTheDocument())
    expect(read().text).toBe('/poll "Release?" "Now" "Later"')
  })

  it('does not duplicate-retry or restore draft when store.send already queued the message in its outbox', async () => {
    const user = userEvent.setup()
    const transientErr = new Error('HTTP 429 rate limited')
    markOutboxQueuedErrorForTest(transientErr)
    const send = vi.fn().mockRejectedValueOnce(transientErr)
    const { channel, read } = makeDraft({ text: 'Queued for automatic replay' })

    render(
      <MessageComposer
        store={makeStore(send)}
        roomId={ROOM}
        viewerId={VIEWER}
        draft={channel}
        channelName="general"
        simulation={false}
        narrow={false}
        navigationUnsettled={false}
        inputId="msg-input-queued"
        guidanceId="msg-guidance-queued"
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

    await user.click(screen.getByRole('textbox'))
    await user.keyboard('{Enter}')
    await act(async () => {
      await Promise.resolve()
      await Promise.resolve()
    })

    expect(screen.queryByTestId('composer-send-error')).not.toBeInTheDocument()
    expect(read().text).toBe('')
  })

  it('keeps both failure entries when an older send rejects after a newer send already failed', async () => {
    const user = userEvent.setup()
    let rejectA!: (err: Error) => void
    let rejectB!: (err: Error) => void
    const send = vi
      .fn()
      .mockReturnValueOnce(
        new Promise<void>((_res, rej) => {
          rejectA = rej
        })
      )
      .mockReturnValueOnce(
        new Promise<void>((_res, rej) => {
          rejectB = rej
        })
      )
    const { channel } = makeDraft({ text: 'First payload' })

    render(
      <MessageComposer
        store={makeStore(send)}
        roomId={ROOM}
        viewerId={VIEWER}
        draft={channel}
        channelName="general"
        simulation={false}
        narrow={false}
        navigationUnsettled={false}
        inputId="msg-input-both-fail"
        guidanceId="msg-guidance-both-fail"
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

    await user.click(screen.getByRole('textbox'))
    await user.keyboard('{Enter}')
    act(() => {
      channel.update({ text: 'Second payload' })
    })
    await user.keyboard('{Enter}')

    await act(async () => {
      rejectB(new Error('Offline outbox capacity reached. No content was sent.'))
      await Promise.resolve()
    })
    await act(async () => {
      rejectA(new Error('Message exceeds maximum offline outbox size. No content was sent.'))
      await Promise.resolve()
    })

    expect(screen.getAllByTestId('composer-send-error')).toHaveLength(2)
  })

  it('does not leak rejected text from an unmounted ThreadComposer into the shared room draft', async () => {
    const user = userEvent.setup()
    let rejectThreadA!: (err: Error) => void
    const send = vi.fn(
      () =>
        new Promise<void>((_res, rej) => {
          rejectThreadA = rej
        })
    )
    const { channel, read } = makeDraft({ threadText: 'Thread A message' })

    const { unmount } = render(
      <ThreadComposer
        store={makeStore(send)}
        roomId={ROOM}
        rootEventId="$thread-A"
        draft={channel}
        simulation={false}
        navigationUnsettled={false}
        inputId="thread-input-unmount"
        guidanceId="thread-guidance-unmount"
        members={[]}
        onMentionStart={() => undefined}
      />
    )

    await user.click(screen.getByRole('combobox'))
    await user.keyboard('{Enter}')
    unmount()

    await act(async () => {
      rejectThreadA(new Error('Offline outbox capacity reached. No content was sent.'))
      await Promise.resolve()
    })
    expect(read().threadText).toBe('')
  })

  it('preserves an earlier failed send when a later send with identical text succeeds', async () => {
    const user = userEvent.setup()
    let rejectFirst!: (err: Error) => void
    let resolveSecond!: () => void
    const send = vi
      .fn()
      .mockReturnValueOnce(
        new Promise<void>((_res, rej) => {
          rejectFirst = rej
        })
      )
      .mockReturnValueOnce(
        new Promise<void>((res) => {
          resolveSecond = res
        })
      )
    const { channel } = makeDraft({ text: 'ok' })

    render(
      <MessageComposer
        store={makeStore(send)}
        roomId={ROOM}
        viewerId={VIEWER}
        draft={channel}
        channelName="general"
        simulation={false}
        narrow={false}
        navigationUnsettled={false}
        inputId="msg-input-same-text"
        guidanceId="msg-guidance-same-text"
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

    await user.click(screen.getByRole('textbox'))
    await user.keyboard('{Enter}')
    act(() => {
      channel.update({ text: 'ok' })
    })
    await user.keyboard('{Enter}')

    await act(async () => {
      rejectFirst(new Error('Offline outbox capacity reached. No content was sent.'))
      await Promise.resolve()
    })
    await act(async () => {
      resolveSecond()
      await Promise.resolve()
    })

    expect(screen.getAllByTestId('composer-send-error')).toHaveLength(1)
  })

  it('keeps both retry buttons independently disabled during concurrent retries', async () => {
    const user = userEvent.setup()
    let resolveRetryA!: () => void
    let resolveRetryB!: () => void
    const send = vi
      .fn()
      .mockRejectedValueOnce(new Error('Offline outbox capacity reached. No content was sent.'))
      .mockRejectedValueOnce(new Error('Offline outbox capacity reached. No content was sent.'))
      .mockReturnValueOnce(
        new Promise<void>((res) => {
          resolveRetryA = res
        })
      )
      .mockReturnValueOnce(
        new Promise<void>((res) => {
          resolveRetryB = res
        })
      )
    const { channel } = makeDraft({ text: 'Msg A' })

    render(
      <MessageComposer
        store={makeStore(send)}
        roomId={ROOM}
        viewerId={VIEWER}
        draft={channel}
        channelName="general"
        simulation={false}
        narrow={false}
        navigationUnsettled={false}
        inputId="msg-input-concurrent-retry"
        guidanceId="msg-guidance-concurrent-retry"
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

    await user.click(screen.getByRole('textbox'))
    await user.keyboard('{Enter}')
    await waitFor(() => expect(screen.getAllByTestId('composer-send-error')).toHaveLength(1))

    act(() => {
      channel.update({ text: 'Msg B' })
    })
    await user.keyboard('{Enter}')
    await waitFor(() => expect(screen.getAllByTestId('composer-send-error')).toHaveLength(2))

    const retries = screen.getAllByTestId('composer-send-retry')
    await user.click(retries[0]!)
    await user.click(retries[1]!)

    expect(retries[0]).toBeDisabled()
    expect(retries[1]).toBeDisabled()

    await act(async () => {
      resolveRetryA()
      resolveRetryB()
      await Promise.resolve()
    })
    await waitFor(() => expect(screen.queryByTestId('composer-send-error')).not.toBeInTheDocument())
  })

  it('does not erase a freshly retyped identical draft when an earlier retry succeeds', async () => {
    const user = userEvent.setup()
    let resolveRetry!: () => void
    const send = vi
      .fn()
      .mockRejectedValueOnce(new Error('Offline outbox capacity reached. No content was sent.'))
      .mockReturnValueOnce(
        new Promise<void>((res) => {
          resolveRetry = res
        })
      )
    const { channel, read } = makeDraft({ text: 'ok' })

    render(
      <MessageComposer
        store={makeStore(send)}
        roomId={ROOM}
        viewerId={VIEWER}
        draft={channel}
        channelName="general"
        simulation={false}
        narrow={false}
        navigationUnsettled={false}
        inputId="msg-input-rev"
        guidanceId="msg-guidance-rev"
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

    await user.click(screen.getByRole('textbox'))
    await user.keyboard('{Enter}')
    await waitFor(() => expect(screen.getByTestId('composer-send-error')).toBeInTheDocument())

    await user.click(screen.getByTestId('composer-send-retry'))
    act(() => {
      channel.update({ text: '' })
      channel.update({ text: 'ok' })
    })

    await act(async () => {
      resolveRetry()
      await Promise.resolve()
    })
    await waitFor(() => expect(screen.queryByTestId('composer-send-error')).not.toBeInTheDocument())
    expect(read().text).toBe('ok')
  })

  it('retains failed send banner across unmount and remount on the same store', async () => {
    const user = userEvent.setup()
    const send = vi
      .fn()
      .mockRejectedValueOnce(new Error('Offline outbox capacity reached. No content was sent.'))
    const store = makeStore(send)
    const { channel } = makeDraft({ text: 'Survives drawer close' })

    const view = render(
      <MessageComposer
        store={store}
        roomId={ROOM}
        viewerId={VIEWER}
        draft={channel}
        channelName="general"
        simulation={false}
        narrow={false}
        navigationUnsettled={false}
        inputId="msg-input-remount"
        guidanceId="msg-guidance-remount"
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

    await user.click(screen.getByRole('textbox'))
    await user.keyboard('{Enter}')
    await waitFor(() => expect(screen.getByTestId('composer-send-error')).toBeInTheDocument())

    view.unmount()

    render(
      <MessageComposer
        store={store}
        roomId={ROOM}
        viewerId={VIEWER}
        draft={channel}
        channelName="general"
        simulation={false}
        narrow={false}
        navigationUnsettled={false}
        inputId="msg-input-remount-2"
        guidanceId="msg-guidance-remount-2"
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
    expect(screen.getByTestId('composer-send-error')).toBeInTheDocument()
  })

  it('does not create a duplicate composer banner when the timeline already owns the NOT_SENT row', async () => {
    const user = userEvent.setup()
    const timelineError = new Error('Server rejected with 413')
    markTimelineFailedErrorForTest(timelineError)
    const send = vi.fn().mockRejectedValueOnce(timelineError)
    const { channel, read } = makeDraft({ text: 'Timeline owned failure' })

    render(
      <MessageComposer
        store={makeStore(send)}
        roomId={ROOM}
        viewerId={VIEWER}
        draft={channel}
        channelName="general"
        simulation={false}
        narrow={false}
        navigationUnsettled={false}
        inputId="msg-input-tl-owner"
        guidanceId="msg-guidance-tl-owner"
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

    await user.click(screen.getByRole('textbox'))
    await user.keyboard('{Enter}')
    await act(async () => {
      await Promise.resolve()
    })

    expect(screen.queryByTestId('composer-send-error')).not.toBeInTheDocument()
    expect(read().text).toBe('')
  })

  it('ignores failed local POLL_END_EVENT rows when deriving poll state from timeline', () => {
    const messages = timelineView(
      [
        {
          event_id: '$poll-1',
          type: 'm.room.message',
          sender: VIEWER,
          origin_server_ts: 1_000,
          content: {
            msgtype: 'm.text',
            body: 'Lunch?',
            [POLL_FIELD]: {
              question: 'Lunch?',
              options: ['Ramen', 'Banh Mi'],
              allowMultiple: false,
              anonymous: false,
            },
          },
        },
        {
          event_id: '~local-failed-end',
          type: POLL_END_EVENT,
          sender: VIEWER,
          origin_server_ts: 2_000,
          local: 'failed',
          content: {
            'm.relates_to': { rel_type: 'm.reference', event_id: '$poll-1' },
          },
        },
      ],
      VIEWER
    )
    expect(messages).toHaveLength(1)
    expect(messages[0]?.pollEndedBy).toBeUndefined()
  })
})
