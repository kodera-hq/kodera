/// <reference lib="dom" />
/// <reference lib="dom.iterable" />
// The page log.spec.ts drives: Espace's real live view (src/features/espace/EspaceLiveView.tsx,
// imported, not copied) with the console's own styles, over a store that holds one channel and
// as many messages as a test asks for. jsdom lays nothing out; this page is where the log's
// place on the screen can be measured.

import { createElement, useState } from 'react'
import { flushSync } from 'react-dom'
import { createRoot } from 'react-dom/client'
import { ensureNamespaces } from '@/i18n'
import { ORGANISATION_NAMESPACES } from '@/i18n/namespaces'
import '@/index.css'
import { EspaceLiveView, type EspaceStoreLike } from '@/features/espace/EspaceLiveView'
import type { AudioCallLike } from '@/features/espace/liveViewModel'
import type { CallSnapshot, VideoFeed } from '@/features/espace/audio/call'
import type { EspaceSnapshot, RoomSummary } from '@/features/espace/matrix/store'
import type { MessageView } from '@/features/espace/matrix/timeline'
import type { Workspace } from '@/features/workspace/workspace'
import type { MemberProfileRole } from '@/features/profile/UserProfilePopover'

export interface LayoutHarness {
  /** Draws #général with `count` messages, oldest first. */
  show(count: number): void
  /**
   * Draws #général and #annonces, whose address takes `delay` ms to follow a channel asked for,
   * as the router's does (shortcuts.spec.ts).
   */
  navigating(delay: number): void
  /**
   * Draws #général with `count` messages over a store that publishes, as a sync does, for
   * scale.spec.ts: `append` then adds one message and returns how long, in milliseconds, the view
   * took to draw it — React's render, the log's measuring and the layout it forces.
   */
  live(count: number): void
  append(): number
  /**
   * Draws #général beside the audio room « Salon vocal » over a call that connects as soon as it
   * is joined, with `people` in it (the member first), for stage.spec.ts: the member clicks the
   * room and the call's stage opens above the channel's log. `role` is every other person's role,
   * whose label their card's pill carries; `screen` has the first of them share a screen.
   */
  call(people: number, options?: CallOptions): void
}

export interface CallOptions {
  role?: MemberProfileRole
  screen?: boolean
}

declare global {
  interface Window {
    layoutHarness: LayoutHarness
  }
}

const CHANNEL = 'a1111111-1111-4111-8111-000000000001'
const ROOM = '!general:matrix.acme.kodera.io'

const WORKSPACE: Workspace = {
  organisation_id: '11111111-1111-4111-8111-111111111111',
  state: 'initialised',
  setup: { state: 'ready', reason: null },
  can_initialise: false,
  id: '22222222-2222-4222-8222-222222222222',
  categories: [],
  uncategorised_channels: [
    {
      id: CHANNEL,
      kind: 'text',
      name: 'general',
      template_key: 'general',
      topic: '',
      lifecycle: 'active',
      is_confidential: false,
      room_state: 'ready',
    },
  ],
}

const GENERAL: RoomSummary = {
  roomId: ROOM,
  name: 'general',
  alias: `#kodera-ch-${CHANNEL}:matrix.acme.kodera.io`,
  kind: 'text',
  unread: 0,
  mentions: 0,
  occupancy: null,
}

const SNAPSHOT: EspaceSnapshot = {
  status: 'live',
  rooms: [GENERAL],
  invites: [],
  channels: new Map([[CHANNEL, { state: 'resolved', roomId: ROOM }]]),
}

function message(index: number): MessageView {
  return {
    key: `$m${index}`,
    eventId: `$m${index}`,
    // Two authors in turn, so every message draws its own name and face.
    sender:
      index % 2 === 0
        ? '@henri.duflot:matrix.acme.kodera.io'
        : '@bruno.petit:matrix.acme.kodera.io',
    body: `Message ${index}`,
    ts: Date.UTC(2026, 10, 2, 9, index),
    edited: false,
    redacted: false,
    delivery: 'sent',
    replyTo: null,
    reactions: [],
  }
}

const idle = async () => undefined

/** The live store `live` draws, and the way to publish one more message to it. */
let publishOne: (() => void) | null = null

function storeWith(messages: readonly MessageView[]): EspaceStoreLike {
  return {
    subscribe: () => () => undefined,
    getSnapshot: () => SNAPSHOT,
    getUserId: () => '@me:matrix.acme.kodera.io',
    getTimeline: (roomId) => (roomId === ROOM ? messages : []),
    getThread: () => [],
    // The room's creation is reached: nothing older is asked for.
    getHistory: () => 'start',
    send: idle,
    edit: idle,
    remove: idle,
    toggleReaction: idle,
    resolveChannels: () => undefined,
  }
}

const ANNONCES = 'a1111111-1111-4111-8111-000000000002'
const ANNONCES_ROOM = '!annonces:matrix.acme.kodera.io'

const TWO_CHANNELS: Workspace = {
  ...WORKSPACE,
  uncategorised_channels: [
    ...WORKSPACE.uncategorised_channels,
    { ...WORKSPACE.uncategorised_channels[0]!, id: ANNONCES, name: 'annonces', template_key: null },
  ],
}

const TWO_ROOMS: EspaceSnapshot = {
  ...SNAPSHOT,
  rooms: [GENERAL, { ...GENERAL, roomId: ANNONCES_ROOM, name: 'annonces' }],
  channels: new Map([
    [CHANNEL, { state: 'resolved', roomId: ROOM }],
    [ANNONCES, { state: 'resolved', roomId: ANNONCES_ROOM }],
  ]),
}

function Navigating({ delay }: { delay: number }) {
  const [channelId, setChannelId] = useState(CHANNEL)
  return createElement(EspaceLiveView, {
    org: 'acme',
    organisationName: 'Acme SA',
    workspace: TWO_CHANNELS,
    channelId,
    store: { ...storeWith([]), getSnapshot: () => TWO_ROOMS },
    onNavigateChannel: (next: string) =>
      new Promise<void>((resolve) =>
        setTimeout(() => {
          setChannelId(next)
          resolve()
        }, delay)
      ),
  })
}

const VOICE = 'a1111111-1111-4111-8111-000000000003'
const VOICE_ROOM = '!salon:matrix.acme.kodera.io'
const ME = '@me:matrix.acme.kodera.io'

const WITH_VOICE: Workspace = {
  ...WORKSPACE,
  uncategorised_channels: [
    ...WORKSPACE.uncategorised_channels,
    {
      ...WORKSPACE.uncategorised_channels[0]!,
      id: VOICE,
      kind: 'audio',
      name: 'Salon vocal',
      template_key: null,
    },
  ],
}

const WITH_VOICE_ROOMS: EspaceSnapshot = {
  ...SNAPSHOT,
  rooms: [
    GENERAL,
    {
      ...GENERAL,
      roomId: VOICE_ROOM,
      name: 'Salon vocal',
      alias: `#kodera-ch-${VOICE}:matrix.acme.kodera.io`,
      kind: 'audio',
    },
  ],
  channels: new Map([
    [CHANNEL, { state: 'resolved', roomId: ROOM }],
    [VOICE, { state: 'resolved', roomId: VOICE_ROOM }],
  ]),
}

const NO_CALL: CallSnapshot = {
  status: 'idle',
  roomId: null,
  muted: false,
  deafened: false,
  listenOnly: false,
  speakers: [],
  participants: [],
  playbackBlocked: false,
}

/** A call that is through the moment it is joined, with `people` in it, the member first. */
function connectingCall(people: number, screen: boolean): AudioCallLike {
  const participants = [
    ME,
    ...Array.from(
      { length: Math.max(0, people - 1) },
      (_, index) => `@guest${index + 1}:matrix.acme.kodera.io`
    ),
  ]
  // A shared screen draws no frame here: its tile keeps its size and shows the sharer's name.
  const videos: readonly VideoFeed[] =
    screen && participants.length > 1
      ? [{ key: 'screen-1', userId: participants[1]!, source: 'screen', local: false }]
      : []
  let snapshot = NO_CALL
  const listeners = new Set<() => void>()
  const publish = (next: CallSnapshot) => {
    snapshot = next
    for (const listener of [...listeners]) listener()
  }
  return {
    subscribe: (listener) => {
      listeners.add(listener)
      return () => listeners.delete(listener)
    },
    getSnapshot: () => snapshot,
    join: async (roomId) =>
      publish({ ...NO_CALL, status: 'connected', roomId, participants, self: ME, videos }),
    leave: async () => publish(NO_CALL),
    setMuted: async (muted) => publish({ ...snapshot, muted }),
    setDeafened: async (deafened) => publish({ ...snapshot, deafened }),
    startAudio: idle,
    // As the real call does: the member's level and track, which draw the voice visualizer.
    micLevel: () => 0,
    localMicTrack: () => null,
    ...(screen ? { attachVideo: () => () => undefined } : {}),
  }
}

// The catalogue is split by namespace, and only the entry namespaces travel with the application:
// a screen's words arrive with its route (`ROUTE_UNITS` in `src/app/routeTree.ts`). This page has
// no route, so it asks for what the workspace route would have brought before it offers to draw.
await ensureNamespaces([...ORGANISATION_NAMESPACES, 'docs'])

const element = document.getElementById('root')
if (element === null) throw Error('harness.html has no #root')
const root = createRoot(element)

function liveStore(initial: number): EspaceStoreLike {
  let messages: readonly MessageView[] = Array.from({ length: initial }, (_, index) =>
    message(index)
  )
  let snapshot = SNAPSHOT
  const listeners = new Set<() => void>()
  publishOne = () => {
    messages = [...messages, message(messages.length)]
    snapshot = { ...snapshot }
    for (const listener of [...listeners]) listener()
  }
  return {
    ...storeWith(messages),
    subscribe: (listener) => {
      listeners.add(listener)
      return () => listeners.delete(listener)
    },
    getSnapshot: () => snapshot,
    getTimeline: (roomId) => (roomId === ROOM ? messages : []),
  }
}

window.layoutHarness = {
  show(count) {
    const messages = Array.from({ length: count }, (_, index) => message(index))
    // A fresh view per call: the log opens on its newest message, as when a channel is opened.
    root.render(
      createElement(
        'div',
        { key: count, className: 'flex h-screen' },
        createElement(EspaceLiveView, {
          org: 'acme',
          organisationName: 'Acme SA',
          workspace: WORKSPACE,
          channelId: CHANNEL,
          store: storeWith(messages),
        })
      )
    )
  },
  live(count) {
    root.render(
      createElement(
        'div',
        { key: `live-${count}`, className: 'flex h-screen' },
        createElement(EspaceLiveView, {
          org: 'acme',
          organisationName: 'Acme SA',
          workspace: WORKSPACE,
          channelId: CHANNEL,
          store: liveStore(count),
        })
      )
    )
  },
  append() {
    const publish = publishOne
    if (publish === null) throw Error('append() before live()')
    const started = performance.now()
    flushSync(publish)
    return performance.now() - started
  },
  call(people, options = {}) {
    root.render(
      createElement(
        'div',
        { key: `call-${people}-${options.role}-${options.screen}`, className: 'flex h-screen' },
        createElement(EspaceLiveView, {
          org: 'acme',
          organisationName: 'Acme SA',
          workspace: WITH_VOICE,
          channelId: CHANNEL,
          // Ordinary rooms, as on a community server: the call offers its captions bar.
          store: {
            ...storeWith([]),
            getSnapshot: () => WITH_VOICE_ROOMS,
            getRoomBoundary: () => 'ordinary' as const,
            getProfileRole: (_roomId: string, userId: string) =>
              userId === ME ? 'member' : (options.role ?? 'member'),
          },
          call: connectingCall(people, options.screen === true),
        })
      )
    )
  },
  navigating(delay) {
    root.render(
      createElement(
        'div',
        { key: `navigating-${delay}`, className: 'flex h-screen' },
        createElement(Navigating, { delay })
      )
    )
  },
}
