// The confidential channel surface: MLS messages and sealed files through the device worker.
// It replaces the Matrix timeline and composer for a confidential channel, so a confidential
// channel never shows or sends plaintext through the ordinary workspace path.
import {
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
  type ConfidentialRoomFailure,
  type ConfidentialRoomSnapshot,
  type OutgoingFile,
} from './confidential-room-controller'
import {
  channelRoomRelay,
  createChannelRelayRoom,
  deviceRoomIdentity,
  deviceRoomPort,
  isRelayRoomId,
  readChannelRoomBinding,
  writeChannelRoomBinding,
} from './confidential-channel-room'
import {
  normaliseRoomFileName,
  normaliseRoomMime,
  ROOM_ATTACHMENTS_MAX,
  ROOM_ATTACHMENT_MAX_BYTES,
  ROOM_TEXT_MAX_CHARS,
} from './confidential-room-protocol'
import { confidentialChannelCopy, type ConfidentialChannelCopy } from './confidentialChannelCopy'
import {
  deviceCanSign,
  useConfidentialDevice,
  useConfidentialDeviceSnapshot,
  type ConfidentialDeviceClient,
} from './device-worker-client'
import type { ConfidentialBoundary } from './room-boundary'

const SYNC_INTERVAL_MS = 5_000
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

export default function ConfidentialChannelPanel(props: ConfidentialChannelPanelProps) {
  const device = useConfidentialDevice(props.org)
  const deviceView = useConfidentialDeviceSnapshot(device)
  const copy = confidentialChannelCopy[props.language]
  const boundaryCopy = props.boundaryLabels
  const [roomId, setRoomId] = useState(() =>
    readChannelRoomBinding(props.organisationId, props.channelId)
  )
  useEffect(() => {
    setRoomId(readChannelRoomBinding(props.organisationId, props.channelId))
  }, [props.organisationId, props.channelId])
  const [busy, setBusy] = useState(false)
  const [failure, setFailure] = useState<ConfidentialRoomFailure | 'device' | 'generic' | null>(
    null
  )
  const canSign = deviceCanSign(deviceView)

  async function unlock() {
    setBusy(true)
    setFailure(null)
    const result = await device.restore().catch(() => null)
    setBusy(false)
    if (!result?.ok) setFailure('device')
  }
  async function create() {
    setBusy(true)
    setFailure(null)
    try {
      const created = await createChannelRelayRoom({
        organisationId: props.organisationId,
        channelId: props.channelId,
        device,
        port: deviceRoomPort(device),
      })
      writeChannelRoomBinding(props.organisationId, props.channelId, created)
      setRoomId(created)
    } catch {
      setFailure('generic')
    } finally {
      setBusy(false)
    }
  }
  function bind(next: string) {
    writeChannelRoomBinding(props.organisationId, props.channelId, next)
    setRoomId(next)
  }

  const shownBoundary: ConfidentialBoundary = 'confidential-unavailable'
  const header = (boundary: ConfidentialBoundary, epoch: number | null) => (
    <header className="flex flex-wrap items-center gap-2 border-b border-c-border-soft pb-2">
      <StatusPill state={PILL[boundary]} data-testid="confidential-boundary">
        {boundaryCopy[boundary]}
      </StatusPill>
      {epoch === null ? null : <span className="text-xs text-c-ink-3">{copy.epoch(epoch)}</span>}
    </header>
  )

  if (!canSign || roomId === null) {
    return (
      <section
        aria-label={copy.region}
        data-testid="confidential-channel-panel"
        className="flex min-h-0 flex-1 flex-col gap-3"
      >
        {header(shownBoundary, null)}
        {deviceView.phase === 'restore-required' ||
        (deviceView.phase !== 'ready' && deviceView.status === null) ? (
          <div className="flex flex-col items-start gap-2">
            <p className="text-sm text-c-ink-2">
              {failure === 'device' ? copy.noDevice : copy.unlockHint}
            </p>
            <Button variant="secondary" size="sm" disabled={busy} onClick={() => void unlock()}>
              {copy.unlock}
            </Button>
          </div>
        ) : !canSign ? (
          <p className="text-sm text-c-ink-2">{copy.noDevice}</p>
        ) : (
          <NoRoom copy={copy} busy={busy} onCreate={() => void create()} onJoin={bind} />
        )}
        {failure !== null && failure !== 'device' ? (
          <InlineAlert kind="error">{failureText(copy, failure)}</InlineAlert>
        ) : null}
      </section>
    )
  }
  return (
    <ConfidentialRoomSurface
      key={`${props.organisationId}:${roomId}`}
      {...props}
      device={device}
      roomId={roomId}
      copy={copy}
      header={header}
      onChannelMismatch={() => {
        // Core bound this relay to another channel: forget the pointer, never send there.
        writeChannelRoomBinding(props.organisationId, props.channelId, null)
        setRoomId(null)
        setFailure('channel-mismatch')
      }}
    />
  )
}

function NoRoom(props: {
  copy: ConfidentialChannelCopy
  busy: boolean
  onCreate: () => void
  onJoin: (roomId: string) => void
}) {
  const [value, setValue] = useState('')
  const valid = isRelayRoomId(value.trim())
  return (
    <div className="flex flex-col gap-3">
      <p className="text-sm text-c-ink-2">{props.copy.noRoom}</p>
      <div>
        <Button variant="primary" size="sm" disabled={props.busy} onClick={props.onCreate}>
          {props.copy.create}
        </Button>
      </div>
      <form
        className="flex flex-wrap items-end gap-2"
        onSubmit={(event) => {
          event.preventDefault()
          if (valid) props.onJoin(value.trim())
        }}
      >
        <TextField
          label={props.copy.joinLabel}
          value={value}
          autoComplete="off"
          spellCheck={false}
          onChange={(event) => setValue(event.target.value)}
        />
        <Button type="submit" variant="secondary" size="sm" disabled={!valid || props.busy}>
          {props.copy.join}
        </Button>
      </form>
    </div>
  )
}

function failureText(copy: ConfidentialChannelCopy, failure: string): string {
  const known = copy.failures as Record<string, string>
  return known[failure] ?? copy.failures.generic
}

function ConfidentialRoomSurface(
  props: ConfidentialChannelPanelProps & {
    device: ConfidentialDeviceClient
    roomId: string
    copy: ConfidentialChannelCopy
    header: (boundary: ConfidentialBoundary, epoch: number | null) => ReactNode
    onChannelMismatch: () => void
  }
) {
  const { device, roomId, copy, organisationId, channelId } = props
  const [deviceId, setDeviceId] = useState<string | null>(null)
  const [identityFailed, setIdentityFailed] = useState(false)
  useEffect(() => {
    let live = true
    void deviceRoomIdentity(deviceRoomPort(device), roomId).then((id) => {
      if (!live) return
      setDeviceId(id)
      setIdentityFailed(id === null)
    })
    return () => {
      live = false
    }
  }, [device, roomId])
  const controller = useMemo(
    () =>
      deviceId === null
        ? null
        : new ConfidentialRoomController({
            roomId,
            deviceId,
            channelId,
            port: deviceRoomPort(device),
            relay: channelRoomRelay({ organisationId, channelId, roomId, deviceId, device }),
          }),
    [device, deviceId, roomId, organisationId, channelId]
  )
  useEffect(() => {
    if (controller === null) return
    let live = true
    void controller.sync().then(() => {
      if (live) void controller.refreshVerification()
    })
    const timer = setInterval(() => {
      if (document.visibilityState !== 'hidden') void controller.sync()
    }, SYNC_INTERVAL_MS)
    return () => {
      live = false
      clearInterval(timer)
      controller.close()
    }
  }, [controller])

  if (controller === null) {
    return (
      <section
        aria-label={copy.region}
        data-testid="confidential-channel-panel"
        className="flex min-h-0 flex-1 flex-col gap-3"
      >
        {props.header('confidential-unavailable', null)}
        {identityFailed ? (
          <InlineAlert kind="error">{copy.failures.ineligible}</InlineAlert>
        ) : (
          <p className="text-sm text-c-ink-3">{copy.opening}</p>
        )}
      </section>
    )
  }
  return <RoomView {...props} controller={controller} deviceId={deviceId ?? ''} />
}

function RoomView(
  props: ConfidentialChannelPanelProps & {
    controller: ConfidentialRoomController
    deviceId: string
    roomId: string
    copy: ConfidentialChannelCopy
    header: (boundary: ConfidentialBoundary, epoch: number | null) => ReactNode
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
  return (
    <section
      aria-label={copy.region}
      data-testid="confidential-channel-panel"
      data-boundary={view.boundary}
      className="flex min-h-0 flex-1 flex-col gap-3"
    >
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
            {copy.deviceId}: {props.deviceId}
          </span>
        </div>
      ) : null}
      {view.failure !== null ? (
        <div className="flex flex-wrap items-center gap-2">
          <InlineAlert kind="error">{failureText(copy, view.failure)}</InlineAlert>
          <Button variant="secondary" size="sm" onClick={() => void controller.sync()}>
            {copy.retry}
          </Button>
        </div>
      ) : null}
      <Timeline view={view} controller={controller} copy={copy} />
      <Composer
        controller={controller}
        copy={copy}
        channelName={props.channelName}
        disabled={!sendable}
      />
      <details className="text-xs text-c-ink-3">
        <summary className="cursor-pointer">{copy.roomId}</summary>
        <div className="flex flex-col gap-2 pt-2">
          <span className="font-mono">
            {copy.roomId}: {props.roomId}
          </span>
          <span className="font-mono">
            {copy.deviceId}: {props.deviceId}
          </span>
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
        </div>
      </details>
    </section>
  )
}

function Timeline(props: {
  view: ConfidentialRoomSnapshot
  controller: ConfidentialRoomController
  copy: ConfidentialChannelCopy
}) {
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
                <AttachmentLink
                  key={file.attachmentId}
                  controller={props.controller}
                  copy={copy}
                  file={file}
                />
              ))}
            </>
          )}
        </li>
      ))}
    </ol>
  )
}

function AttachmentLink(props: {
  controller: ConfidentialRoomController
  copy: ConfidentialChannelCopy
  file: { attachmentId: string; attachmentRef: string; name: string; mime: string; size: number }
}) {
  const [state, setState] = useState<'idle' | 'busy' | 'failed'>('idle')
  async function open() {
    setState('busy')
    try {
      const plaintext = await props.controller.openAttachment(
        props.file.attachmentId,
        props.file.attachmentRef,
        props.file.size
      )
      const url = URL.createObjectURL(new Blob([plaintext], { type: 'application/octet-stream' }))
      const anchor = document.createElement('a')
      anchor.href = url
      anchor.download = props.file.name
      anchor.rel = 'noopener'
      anchor.click()
      setTimeout(() => URL.revokeObjectURL(url), 30_000)
      setState('idle')
    } catch {
      setState('failed')
    }
  }
  return (
    <span className="flex items-center gap-2">
      <Button variant="tertiary" size="sm" disabled={state === 'busy'} onClick={() => void open()}>
        {props.copy.download(props.file.name)}
      </Button>
      {state === 'failed' ? (
        <span className="text-xs text-c-bad-ink">{props.copy.failures.generic}</span>
      ) : null}
    </span>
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
  const [files, setFiles] = useState<readonly File[]>([])
  const [error, setError] = useState<string | null>(null)
  const [sending, setSending] = useState(false)
  const picker = useRef<HTMLInputElement>(null)
  const inputId = `confidential-composer-${props.controller.roomId}`
  async function submit(event: FormEvent) {
    event.preventDefault()
    if (props.disabled || sending) return
    const body = text.trim()
    if (body.length === 0 && files.length === 0) return
    if (files.some((file) => file.size > ROOM_ATTACHMENT_MAX_BYTES)) {
      setError(copy.tooLarge)
      return
    }
    setSending(true)
    setError(null)
    const outgoing: OutgoingFile[] = []
    for (const file of files) {
      outgoing.push({
        name: normaliseRoomFileName(file.name),
        mime: normaliseRoomMime(file.type),
        bytes: new Uint8Array(await file.arrayBuffer()),
      })
    }
    const sent = await props.controller.send(body, outgoing)
    for (const file of outgoing) file.bytes.fill(0)
    setSending(false)
    if (sent) {
      setText('')
      setFiles([])
    }
  }
  return (
    <form
      onSubmit={(event) => void submit(event)}
      className="flex flex-col gap-2 border-t border-c-border-soft pt-3"
    >
      {files.length === 0 ? null : (
        <ul className="flex flex-wrap gap-2">
          {files.map((file, index) => (
            <li
              key={`${file.name}:${index}`}
              className="flex items-center gap-2 rounded-md bg-c-sunken px-3 py-1 text-xs text-c-ink-2"
            >
              {file.name}
              <Button
                variant="tertiary"
                size="sm"
                aria-label={copy.remove(file.name)}
                onClick={() => setFiles(files.filter((_, i) => i !== index))}
              >
                ×
              </Button>
            </li>
          ))}
        </ul>
      )}
      {error === null ? null : <p className="text-xs text-c-bad-ink">{error}</p>}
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
        <input
          ref={picker}
          type="file"
          multiple
          hidden
          onChange={(event) => {
            const chosen = Array.from(event.target.files ?? [])
            setFiles([...files, ...chosen].slice(0, ROOM_ATTACHMENTS_MAX))
            event.target.value = ''
          }}
        />
        <Button
          variant="secondary"
          size="sm"
          disabled={props.disabled || sending || files.length >= ROOM_ATTACHMENTS_MAX}
          onClick={() => picker.current?.click()}
        >
          {copy.attach}
        </Button>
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
  const valid = isRelayRoomId(value.trim())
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
