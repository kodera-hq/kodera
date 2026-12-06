// The confidential channel surface: MLS messages through the device worker. It replaces the
// Matrix timeline and composer for a confidential channel, so a confidential channel never
// shows or sends plaintext through the ordinary workspace path.
//
// The relay room is resolved from the channel by Core's discovery for this device; it is never
// typed, pasted or cached. Sealed files are off until the worker reads `File` bytes itself and
// applies the active-file preflight: received file names are listed, never opened.
import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  useSyncExternalStore,
  type FormEvent,
  type ReactNode,
} from 'react'
import { Button } from '../../ui/Button/Button'
import { InlineAlert } from '../../ui/InlineAlert/InlineAlert'
import { StatusPill, type StatusPillState } from '../../ui/StatusPill/StatusPill'
import { TextField } from '../../ui/TextField/TextField'
import {
  ConfidentialRoomController,
  terminalFailure,
  type ConfidentialRoomSnapshot,
} from './confidential-room-controller'
import {
  channelHaltObligation,
  channelRoomRelay,
  channelTrustStore,
  createChannelRelayRoom,
  deviceRoomIdentity,
  deviceRoomPort,
  isDeviceId,
  resolveChannelRoom,
  type ChannelRoomResolution,
  type ConfidentialDeviceIdentity,
} from './confidential-channel-room'
import { ROOM_TEXT_MAX_CHARS } from './confidential-room-protocol'
import { confidentialChannelCopy, type ConfidentialChannelCopy } from './confidentialChannelCopy'
import {
  deviceMayAct,
  useConfidentialDevice,
  useConfidentialDeviceSnapshot,
  type ConfidentialDeviceClient,
} from './device-worker-client'
import type { ConfidentialBoundary } from './room-boundary'

const SYNC_INTERVAL_MS = 5_000
const IDENTITY_RETRY_MS = 200
const PILL: Record<ConfidentialBoundary, StatusPillState> = {
  'confidential-verified': 'success',
  'confidential-unverified': 'warning',
  'confidential-unavailable': 'danger',
}

export interface ConfidentialChannelPanelProps {
  /** The header labels (`confidentialMessages`), passed in to keep this chunk off the route. */
  readonly boundaryLabels: Readonly<Record<ConfidentialBoundary, string>>
  readonly org: string
  readonly organisationId: string
  readonly channelId: string
  readonly channelName: string
  readonly language: 'en' | 'fr'
}
type Header = (boundary: ConfidentialBoundary, epoch: number | null) => ReactNode

function Shell(props: { copy: ConfidentialChannelCopy; children: ReactNode; boundary?: string }) {
  return (
    <section
      aria-label={props.copy.region}
      data-testid="confidential-channel-panel"
      data-boundary={props.boundary}
      className="flex min-h-0 flex-1 flex-col gap-3"
    >
      {props.children}
    </section>
  )
}

export default function ConfidentialChannelPanel(props: ConfidentialChannelPanelProps) {
  const device = useConfidentialDevice(props.org)
  const deviceView = useConfidentialDeviceSnapshot(device)
  const copy = confidentialChannelCopy[props.language]
  const boundaryCopy = props.boundaryLabels
  const [busy, setBusy] = useState(false)
  const [unlockFailed, setUnlockFailed] = useState(false)
  // The facade shows `busy` during each device request: the room surface stays mounted then.
  const canAct = deviceMayAct(deviceView)

  async function unlock() {
    setBusy(true)
    setUnlockFailed(false)
    const result = await device.restore().catch(() => null)
    setBusy(false)
    if (!result?.ok) setUnlockFailed(true)
  }
  const header: Header = (boundary, epoch) => (
    <header className="flex flex-wrap items-center gap-2 border-b border-c-border-soft pb-2">
      <StatusPill state={PILL[boundary]} data-testid="confidential-boundary">
        {boundaryCopy[boundary]}
      </StatusPill>
      {epoch === null ? null : <span className="text-xs text-c-ink-3">{copy.epoch(epoch)}</span>}
    </header>
  )

  if (!canAct) {
    return (
      <Shell copy={copy}>
        {header('confidential-unavailable', null)}
        {deviceView.phase === 'restore-required' ||
        (deviceView.phase !== 'ready' && deviceView.status === null) ? (
          <div className="flex flex-col items-start gap-2">
            <p className="text-sm text-c-ink-2">{unlockFailed ? copy.noDevice : copy.unlockHint}</p>
            <Button variant="secondary" size="sm" disabled={busy} onClick={() => void unlock()}>
              {copy.unlock}
            </Button>
          </div>
        ) : (
          <p className="text-sm text-c-ink-2">{copy.noDevice}</p>
        )}
      </Shell>
    )
  }
  return (
    <ChannelRoom
      key={`${props.organisationId}:${props.channelId}`}
      {...props}
      deviceReady={deviceView.phase === 'ready'}
      device={device}
      copy={copy}
      header={header}
    />
  )
}

type Resolution =
  ChannelRoomResolution | { readonly kind: 'resolving' } | { readonly kind: 'failed' }

/** Identity from the worker, then the channel's relay room from Core's discovery. */
function ChannelRoom(
  props: ConfidentialChannelPanelProps & {
    device: ConfidentialDeviceClient
    /** The facade runs no other device request now. */
    deviceReady: boolean
    copy: ConfidentialChannelCopy
    header: Header
  }
) {
  const { device, deviceReady, copy, organisationId, channelId } = props
  const [identity, setIdentity] = useState<ConfidentialDeviceIdentity | null | 'busy' | 'failed'>(
    null
  )
  const [identityAttempt, setIdentityAttempt] = useState(0)
  /** The attempt the facade refused as busy (each refusal is a new value, so it re-runs). */
  const [busyAttempt, setBusyAttempt] = useState<number | null>(null)
  const [resolution, setResolution] = useState<Resolution>({ kind: 'resolving' })
  const [attempt, setAttempt] = useState(0)
  const [creating, setCreating] = useState(false)
  const [createState, setCreateState] = useState<'idle' | 'exists' | 'failed'>('idle')
  // One operation key until Core answers: a lost create response replays instead of refusing.
  const createKey = useRef<string>(crypto.randomUUID())

  useEffect(() => {
    let live = true
    void deviceRoomIdentity(deviceRoomPort(device), channelId).then((found) => {
      if (!live) return
      setIdentity(found ?? 'failed')
      setBusyAttempt(found === 'busy' ? identityAttempt : null)
    })
    return () => {
      live = false
    }
  }, [device, channelId, identityAttempt])
  // The facade refused because another device request was running: ask again once it is free.
  useEffect(() => {
    if (busyAttempt === null || !deviceReady) return
    const timer = setTimeout(() => setIdentityAttempt(busyAttempt + 1), IDENTITY_RETRY_MS)
    return () => clearTimeout(timer)
  }, [busyAttempt, deviceReady])

  const deviceId = typeof identity === 'object' && identity !== null ? identity.deviceId : null
  useEffect(() => {
    if (deviceId === null) return
    const abort = new AbortController()
    resolveChannelRoom({ organisationId, channelId, deviceId, signal: abort.signal }).then(
      (found) => {
        if (!abort.signal.aborted) setResolution(found)
      },
      () => {
        if (!abort.signal.aborted) setResolution({ kind: 'failed' })
      }
    )
    return () => abort.abort()
  }, [organisationId, channelId, deviceId, attempt])

  // Not a member yet: look again so an owner's add opens the room here.
  const waiting =
    resolution.kind === 'none' || resolution.kind === 'failed' || resolution.kind === 'unavailable'
  useEffect(() => {
    if (!waiting) return
    const timer = setInterval(() => {
      if (document.visibilityState !== 'hidden') setAttempt((value) => value + 1)
    }, SYNC_INTERVAL_MS)
    return () => clearInterval(timer)
  }, [waiting])

  async function create() {
    setCreating(true)
    setCreateState('idle')
    try {
      const outcome = await createChannelRelayRoom({
        organisationId,
        channelId,
        device,
        idempotencyKey: createKey.current,
      })
      createKey.current = crypto.randomUUID()
      if (outcome === 'exists') setCreateState('exists')
      setAttempt((value) => value + 1)
    } catch {
      setCreateState('failed')
    } finally {
      setCreating(false)
    }
  }
  const onChannelMismatch = useCallback(() => setResolution({ kind: 'mismatch' }), [])

  if (identity === 'failed') {
    return (
      <Shell copy={copy}>
        {props.header('confidential-unavailable', null)}
        <InlineAlert kind="error">{copy.failures.ineligible}</InlineAlert>
      </Shell>
    )
  }
  if (identity === null || identity === 'busy' || resolution.kind === 'resolving') {
    return (
      <Shell copy={copy}>
        {props.header('confidential-unavailable', null)}
        <p className="text-sm text-c-ink-3">{copy.resolving}</p>
      </Shell>
    )
  }
  if (resolution.kind === 'room') {
    return (
      <RoomSurface
        key={`${organisationId}:${resolution.roomId}`}
        {...props}
        identity={identity}
        roomId={resolution.roomId}
        onChannelMismatch={onChannelMismatch}
      />
    )
  }
  if (resolution.kind === 'unavailable') {
    // The relay is off or unavailable: an explicit state of this confidential channel, never
    // a fallback to the plaintext timeline, and nothing to create or send.
    return (
      <Shell copy={copy} boundary="relay-unavailable">
        {props.header('confidential-unavailable', null)}
        <InlineAlert kind="warning" data-testid="confidential-relay-unavailable">
          {copy.relayUnavailable}
        </InlineAlert>
      </Shell>
    )
  }
  return (
    <Shell copy={copy}>
      {props.header('confidential-unavailable', null)}
      {resolution.kind === 'mismatch' ? (
        <InlineAlert kind="error">{copy.failures['channel-mismatch']}</InlineAlert>
      ) : (
        <div className="flex flex-col items-start gap-3">
          <p className="text-sm text-c-ink-2">
            {createState === 'exists' ? copy.roomExists : copy.noRoom}
          </p>
          <span data-testid="confidential-own-device" className="font-mono text-xs text-c-ink-2">
            {copy.deviceId}: {identity.deviceId}
          </span>
          {createState === 'exists' ? null : (
            <Button variant="primary" size="sm" disabled={creating} onClick={() => void create()}>
              {copy.create}
            </Button>
          )}
          {createState === 'failed' || resolution.kind === 'failed' ? (
            <InlineAlert kind="error">{copy.failures.generic}</InlineAlert>
          ) : null}
        </div>
      )}
    </Shell>
  )
}

function RoomSurface(
  props: ConfidentialChannelPanelProps & {
    device: ConfidentialDeviceClient
    identity: ConfidentialDeviceIdentity
    roomId: string
    copy: ConfidentialChannelCopy
    header: Header
    onChannelMismatch: () => void
  }
) {
  const { device, identity, roomId, organisationId, channelId } = props
  // Keyed by value: a repeated identity lookup returns an equal identity, not a new room.
  const { deviceId, membershipId, signingKey } = identity
  const controller = useMemo(
    () =>
      new ConfidentialRoomController({
        roomId,
        deviceId,
        signingKey,
        channelId,
        port: deviceRoomPort(device),
        relay: channelRoomRelay({
          organisationId,
          channelId,
          roomId,
          deviceId,
          membershipId,
          device,
        }),
        trust: channelTrustStore(organisationId, deviceId),
        obligation: channelHaltObligation({ organisationId, membershipId, deviceId, roomId }),
      }),
    [device, deviceId, membershipId, signingKey, roomId, organisationId, channelId]
  )
  // Closing is deferred one task: StrictMode runs cleanup and setup again at once with the same
  // controller, which must stay open (a closed controller refuses every later request).
  const closing = useRef<{
    controller: ConfidentialRoomController
    timer: ReturnType<typeof setTimeout>
  } | null>(null)
  useEffect(() => {
    if (closing.current?.controller === controller) {
      clearTimeout(closing.current.timer)
      closing.current = null
    }
    void controller.sync()
    const timer = setInterval(() => {
      // A room this browser can no longer follow is not polled again.
      if (document.visibilityState !== 'hidden' && !controller.halted) void controller.sync()
    }, SYNC_INTERVAL_MS)
    return () => {
      clearInterval(timer)
      closing.current = { controller, timer: setTimeout(() => controller.close(), 0) }
    }
  }, [controller])
  return <RoomView {...props} controller={controller} />
}

function failureText(copy: ConfidentialChannelCopy, failure: string): string {
  const known = copy.failures as Record<string, string>
  return known[failure] ?? copy.failures.generic
}

function RoomView(
  props: ConfidentialChannelPanelProps & {
    controller: ConfidentialRoomController
    identity: ConfidentialDeviceIdentity
    roomId: string
    copy: ConfidentialChannelCopy
    header: Header
    onChannelMismatch: () => void
  }
) {
  const { controller, copy, onChannelMismatch } = props
  const view: ConfidentialRoomSnapshot = useSyncExternalStore(
    controller.subscribe,
    controller.getSnapshot,
    controller.getSnapshot
  )
  const mismatch = view.failure === 'channel-mismatch'
  useEffect(() => {
    if (mismatch) onChannelMismatch()
  }, [mismatch, onChannelMismatch])
  const sendable = view.phase === 'ready' && !view.rekeyRequired
  // This browser's copy stopped for good: nothing is sent, added, verified or pinned from it.
  const stopped = controller.halted || terminalFailure(view.failure)
  return (
    <Shell copy={copy} boundary={view.boundary}>
      {props.header(view.boundary, view.epoch)}
      {view.boundary === 'confidential-unverified' && view.phase === 'ready' ? (
        <InlineAlert kind="warning">
          {view.rekeyRequired ? copy.rekey : copy.unverifiedHint}
        </InlineAlert>
      ) : null}
      {view.phase === 'awaiting-welcome' ? (
        <div className="flex flex-col gap-1">
          <InlineAlert kind="info">{copy.awaitingWelcome}</InlineAlert>
          <span data-testid="confidential-own-device" className="font-mono text-xs text-c-ink-2">
            {copy.deviceId}: {props.identity.deviceId}
          </span>
        </div>
      ) : null}
      {view.failure !== null ? (
        <div className="flex flex-wrap items-center gap-2">
          <InlineAlert kind="error">{failureText(copy, view.failure)}</InlineAlert>
          {/* A terminal stop names its recovery (a new device); a Retry could never lift it. */}
          {terminalFailure(view.failure) ? null : (
            <Button variant="secondary" size="sm" onClick={() => void controller.sync()}>
              {copy.retry}
            </Button>
          )}
        </div>
      ) : null}
      <Timeline view={view} copy={copy} />
      {stopped ? null : (
        <Composer
          controller={controller}
          copy={copy}
          channelName={props.channelName}
          disabled={!sendable}
        />
      )}
      <details className="text-xs text-c-ink-3">
        <summary className="cursor-pointer">{copy.devices}</summary>
        <div className="flex flex-col gap-2 pt-2">
          <span className="font-mono">
            {copy.roomId}: {props.roomId}
          </span>
          <span className="font-mono">
            {copy.deviceId}: {props.identity.deviceId}
          </span>
          <Devices
            view={view}
            controller={controller}
            copy={copy}
            own={props.identity.deviceId}
            stopped={stopped}
          />
          {stopped ? null : (
            <>
              <AddDevice controller={controller} copy={copy} disabled={!sendable} />
              <div>
                <Button
                  variant="tertiary"
                  size="sm"
                  onClick={() => void controller.refreshVerification()}
                >
                  {copy.verify}
                </Button>
              </div>
            </>
          )}
        </div>
      </details>
    </Shell>
  )
}

/** Roster devices with their security codes; a person marks a device after comparing codes. */
function Devices(props: {
  view: ConfidentialRoomSnapshot
  controller: ConfidentialRoomController
  copy: ConfidentialChannelCopy
  own: string
  stopped: boolean
}) {
  const { view, copy } = props
  const verified = new Map(view.verification.map((entry) => [entry.deviceId, entry]))
  return (
    <div className="flex flex-col gap-2">
      <p>{copy.codeHint}</p>
      <ul className="flex flex-col gap-2" data-testid="confidential-devices">
        {view.roster.map((member) => {
          const device = verified.get(member.deviceId)
          const valid =
            device?.state === 'signed' &&
            device.signingKey === member.signingKey &&
            device.masterKey !== null &&
            device.code !== null
          const pinned =
            valid &&
            device.masterKey !== null &&
            view.trusted.get(member.deviceId) === device.masterKey
          return (
            <li key={member.deviceId} className="flex flex-wrap items-center gap-2">
              <span className="font-mono">{member.deviceId}</span>
              {member.deviceId === props.own ? (
                <span>{copy.thisDevice}</span>
              ) : !valid ? (
                <span className="text-c-bad-ink">{copy.noCode}</span>
              ) : (
                <>
                  <span className="font-mono text-c-ink-2">{device.code!.join(' ')}</span>
                  {pinned ? (
                    <span className="text-c-ink-2">{copy.trusted}</span>
                  ) : props.stopped ? null : (
                    <Button
                      variant="secondary"
                      size="sm"
                      onClick={() => props.controller.trustDevice(member.deviceId)}
                    >
                      {copy.codesMatch}
                    </Button>
                  )}
                </>
              )}
            </li>
          )
        })}
      </ul>
    </div>
  )
}

function Timeline(props: { view: ConfidentialRoomSnapshot; copy: ConfidentialChannelCopy }) {
  const { view, copy } = props
  if (view.phase === 'opening' && view.items.length === 0) {
    return <p className="text-sm text-c-ink-3">{copy.opening}</p>
  }
  if (view.items.length === 0) {
    return <p className="flex-1 text-sm text-c-ink-3">{copy.empty}</p>
  }
  return (
    <ol
      aria-live="polite"
      data-testid="confidential-timeline"
      className="flex min-h-0 flex-1 flex-col gap-2 overflow-y-auto"
    >
      {view.items.map((item) => (
        <li key={item.key} className="flex flex-col gap-1 rounded-md bg-c-surface px-3 py-2">
          <span className="text-xs font-medium text-c-ink-2">
            {item.own ? copy.you : copy.device(item.senderDeviceId)}
            {item.own ? (
              <span
                className={item.state === 'failed' ? 'ml-2 text-c-bad-ink' : 'ml-2 text-c-ink-3'}
              >
                {item.state === 'sending'
                  ? copy.sending
                  : item.state === 'failed'
                    ? copy.failed
                    : item.unsaved
                      ? copy.unsaved
                      : copy.delivered}
              </span>
            ) : null}
          </span>
          {item.message === null ? (
            <span className="text-sm text-c-ink-3 italic">{copy.undecryptable}</span>
          ) : (
            <>
              {item.message.text.length > 0 ? (
                <span className="text-sm break-words whitespace-pre-wrap text-c-ink">
                  {item.message.text}
                </span>
              ) : null}
              {item.message.attachments.map((file) => (
                <span key={file.attachmentId} className="text-xs text-c-ink-3">
                  {copy.attachmentUnavailable(file.name)}
                </span>
              ))}
            </>
          )}
        </li>
      ))}
    </ol>
  )
}

function Composer(props: {
  controller: ConfidentialRoomController
  copy: ConfidentialChannelCopy
  channelName: string
  disabled: boolean
}) {
  const { copy } = props
  const [text, setText] = useState('')
  const [sending, setSending] = useState(false)
  const inputId = `confidential-composer-${props.controller.roomId}`
  async function submit(event: FormEvent) {
    event.preventDefault()
    if (props.disabled || sending) return
    const body = text.trim()
    if (body.length === 0) return
    setSending(true)
    const sent = await props.controller.send(body)
    setSending(false)
    if (sent) setText('')
  }
  return (
    <form
      onSubmit={(event) => void submit(event)}
      className="flex flex-col gap-2 border-t border-c-border-soft pt-3"
    >
      <div className="flex items-end gap-2">
        <label htmlFor={inputId} className="sr-only">
          {copy.composerLabel(props.channelName)}
        </label>
        <textarea
          id={inputId}
          rows={2}
          value={text}
          maxLength={ROOM_TEXT_MAX_CHARS}
          disabled={props.disabled || sending}
          onChange={(event) => setText(event.target.value)}
          onKeyDown={(event) => {
            if (event.key === 'Enter' && !event.shiftKey && !event.nativeEvent.isComposing) {
              event.preventDefault()
              event.currentTarget.form?.requestSubmit()
            }
          }}
          className="min-h-10 flex-1 resize-none rounded-lg border border-c-border-input bg-c-muted px-3 py-2 text-sm text-c-ink focus:border-c-accent-ink focus:outline-hidden disabled:bg-c-disabled"
        />
        <Button type="submit" variant="primary" size="sm" disabled={props.disabled || sending}>
          {copy.send}
        </Button>
      </div>
    </form>
  )
}

function AddDevice(props: {
  controller: ConfidentialRoomController
  copy: ConfidentialChannelCopy
  disabled: boolean
}) {
  const [value, setValue] = useState('')
  const [busy, setBusy] = useState(false)
  const valid = isDeviceId(value.trim())
  return (
    <form
      className="flex flex-wrap items-end gap-2"
      onSubmit={(event) => {
        event.preventDefault()
        if (!valid || busy) return
        setBusy(true)
        void props.controller.addDevice(value.trim()).then((added) => {
          setBusy(false)
          if (added) setValue('')
        })
      }}
    >
      <TextField
        label={props.copy.addLabel}
        value={value}
        autoComplete="off"
        spellCheck={false}
        onChange={(event) => setValue(event.target.value)}
      />
      <Button
        type="submit"
        variant="secondary"
        size="sm"
        disabled={!valid || busy || props.disabled}
      >
        {props.copy.add}
      </Button>
    </form>
  )
}
