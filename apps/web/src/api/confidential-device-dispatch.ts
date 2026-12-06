// ADR-0014 confidential-device native dispatch, split from `client.ts` so that it loads with
// the device-worker factory (a deferred chunk) instead of the entry. `client.ts` stays the only
// owner of the bearer provider; this module reads it through the one accessor ESLint lets it
// import, and only `features/confidential/device-worker-client.ts` may import the binder.
// The single native `fetch` lives in `invokeConfidentialDeviceNative`, under the same
// `kodera/owner-claim-native-fetch` boundary rule that governs `client.ts`.
import type { AuthLifetime } from '../auth/AuthProvider'
import type { AuthSessionSnapshot } from '../auth/AuthAdapter'
import { coreApiUrl } from '../config'
import { parseDevicePrincipal } from '../features/confidential/device-principal'
import type { DevicePrincipal } from '../features/confidential/device-principal'
import { NetworkError, readAccessTokenForDeviceDispatch } from './client'

// Application-private ADR-0014 transport. Only the fixed worker factory imports
// the binder; its structural argument types are not authentication capabilities.
const deviceNow = performance.now.bind(performance)
const deviceWall = Date.now.bind(Date)
const deviceEncoder = new TextEncoder()
const DEVICE_RETRY_MS = 86_100_000 // 23h55m scheduling metadata, never server receipt authority.
const DEVICE_UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/
const DEVICE_HEX = /^[0-9a-f]{64}$/
const DEVICE_NIL = '00000000-0000-0000-0000-000000000000'
const deviceTyped = Object.getPrototypeOf(Uint8Array.prototype) as object
const deviceBuffer = Object.getOwnPropertyDescriptor(deviceTyped, 'buffer')!.get!
const deviceLength = Object.getOwnPropertyDescriptor(deviceTyped, 'byteLength')!.get!
const deviceOffset = Object.getOwnPropertyDescriptor(deviceTyped, 'byteOffset')!.get!
const deviceResizable = Object.getOwnPropertyDescriptor(ArrayBuffer.prototype, 'resizable')?.get

type DeviceLease = Readonly<{ isCurrent: () => boolean }>
type DeviceCapture = (rpcId: number) => DeviceLease | undefined
type DeviceCode =
  'invalid-input' | 'invalid-config' | 'ineligible' | 'network' | 'invalid-response' | 'capacity'
class DeviceDispatchFailure extends Error {
  constructor(readonly code: DeviceCode) {
    super('Confidential device dispatch refused.')
    this.name = 'DeviceDispatchFailure'
  }
}
function deviceFail(code: DeviceCode = 'invalid-input'): never {
  throw new DeviceDispatchFailure(code)
}
function deviceNeed(condition: unknown, code: DeviceCode = 'invalid-input'): asserts condition {
  if (!condition) deviceFail(code)
}
function deviceId(value: unknown): asserts value is string {
  deviceNeed(
    typeof value === 'string' &&
      value.length === 36 &&
      DEVICE_UUID.test(value) &&
      value !== DEVICE_NIL
  )
}
function deviceInteger(value: unknown, positive = true): asserts value is number {
  deviceNeed(
    typeof value === 'number' && Number.isSafeInteger(value) && value >= (positive ? 1 : 0)
  )
}
function deviceFields(value: unknown, keys: readonly string[]): Record<string, unknown> {
  deviceNeed(
    value !== null && typeof value === 'object' && Object.getPrototypeOf(value) === Object.prototype
  )
  const descriptors = Object.getOwnPropertyDescriptors(value)
  const actual = Reflect.ownKeys(descriptors)
  deviceNeed(
    actual.length === keys.length &&
      actual.every((key) => typeof key === 'string' && keys.includes(key))
  )
  const result = Object.create(null) as Record<string, unknown>
  for (const key of keys) {
    const descriptor = descriptors[key]
    deviceNeed(descriptor && descriptor.enumerable && 'value' in descriptor)
    Object.defineProperty(result, key, {
      value: descriptor.value,
      enumerable: true,
      writable: true,
      configurable: true,
    })
  }
  return result
}
function deviceBytes(value: unknown, maximum: number): Uint8Array<ArrayBuffer> {
  deviceNeed(value instanceof Uint8Array && Object.getPrototypeOf(value) === Uint8Array.prototype)
  const buffer: unknown = Reflect.apply(deviceBuffer, value, [])
  const length: number = Reflect.apply(deviceLength, value, [])
  const offset: number = Reflect.apply(deviceOffset, value, [])
  deviceNeed(
    buffer instanceof ArrayBuffer &&
      (!deviceResizable || Reflect.apply(deviceResizable, buffer, []) === false) &&
      length > 0 &&
      length <= maximum
  )
  const copy = new Uint8Array(length)
  copy.set(new Uint8Array(buffer, offset, length))
  return copy
}
function deviceBaseCharacters(value: string): boolean {
  for (let index = 0; index < value.length; index++) {
    const code = value.charCodeAt(index)
    if (code <= 32 || code === 127 || code === 92 || code === 37) return false
  }
  return true
}
function deviceAscii(value: string): boolean {
  for (let index = 0; index < value.length; index++) {
    if (value.charCodeAt(index) > 127) return false
  }
  return true
}
function deviceBaseUrl(): string {
  let configured: string
  try {
    configured = coreApiUrl()
  } catch {
    deviceFail('invalid-config')
  }
  deviceNeed(configured.length <= 2048 && deviceBaseCharacters(configured), 'invalid-config')
  const raw = /^(https?):\/\/[^/?#]+(\/[^?#]*)$/.exec(configured)
  deviceNeed(raw, 'invalid-config')
  const path = raw[2]!.replace(/\/$/, '')
  const segments = path.split('/').slice(1)
  deviceNeed(
    segments.length >= 2 &&
      segments.at(-2) === 'api' &&
      segments.at(-1) === 'v1' &&
      segments.every((part) => part !== '.' && part !== '..' && /^[A-Za-z0-9._~-]+$/.test(part)),
    'invalid-config'
  )
  let parsed: URL
  try {
    parsed = new URL(configured)
  } catch {
    deviceFail('invalid-config')
  }
  deviceNeed(
    !parsed.username &&
      !parsed.password &&
      !parsed.search &&
      !parsed.hash &&
      parsed.pathname.replace(/\/$/, '') === path,
    'invalid-config'
  )
  deviceNeed(
    parsed.protocol === 'https:' ||
      (parsed.protocol === 'http:' &&
        ['localhost', '127.0.0.1', '[::1]'].includes(parsed.hostname)),
    'invalid-config'
  )
  return parsed.origin + path
}

interface DeviceAuth {
  generation: number
  credentialGeneration: number
  realm: string
  issuer: string
  subject: string
  stamp: object
}
interface DeviceDescriptor {
  version: 2
  actorOperation: number
  recordId: string
  operation: 'register' | 'publish-package'
  operationId: string
  ownerId: string
  organisationId: string
  membershipId: string
  devicePublicKey: string
  nativeGeneration: number
  hostGeneration: number
  bodySha256: string
  recordSha256: string
}
interface DeviceBinding {
  active: boolean
  brokenClock: boolean
  base: string
  slug: string
  nonce: string
  worker: Worker
  port: MessagePort
  lifetime: AuthLifetime
  auth: DeviceAuth
  token: string | undefined
  capture: DeviceCapture
  lastClock: number
  principal?: DevicePrincipal
  cells: Map<string, DeviceCell>
  unsubscribe?: () => void
  listener?: (event: MessageEvent<unknown>) => void
}
interface DeviceCell {
  binding: DeviceBinding
  id: string
  rpcId: number
  lease: DeviceLease
  mode: 'initialize' | 'attempt'
  finished: boolean
  consumed: boolean
  observing: boolean
  observedAt?: number
  descriptor?: DeviceDescriptor
  body?: Uint8Array<ArrayBuffer>
  principal?: DevicePrincipal
  initializationMode?: 'create' | 'restore'
  native?: DeviceNativeCell
  response?: Response
  reader?: ReadableStreamDefaultReader<Uint8Array<ArrayBufferLike>>
  controller?: AbortController
  timer?: ReturnType<typeof setTimeout>
}
interface DeviceNativeCell {
  owner: DeviceCell
  url: string
  init: RequestInit
  controller: AbortController
  startedAt: number
  deadline: number
  post: boolean
  used: boolean
}
const deviceBindings = new WeakMap<MessagePort, DeviceBinding>()
const deviceNativeCells = new WeakSet<DeviceNativeCell>()

function deviceAuth(lifetime: AuthLifetime): DeviceAuth {
  try {
    const snapshot: AuthSessionSnapshot = lifetime.getSnapshot()
    deviceNeed(
      snapshot.status === 'ready' && snapshot.user?.identity && lifetime.hasUsableCredential(),
      'ineligible'
    )
    deviceInteger(snapshot.generation, false)
    deviceInteger(snapshot.credentialGeneration, false)
    const { issuer, subject } = snapshot.user.identity
    deviceNeed(
      typeof issuer === 'string' &&
        issuer.length > 0 &&
        issuer.length <= 2048 &&
        deviceEncoder.encode(issuer).length <= 2048 &&
        typeof subject === 'string' &&
        subject.length > 0 &&
        subject.length <= 255 &&
        deviceAscii(subject) &&
        typeof snapshot.user.realm === 'string' &&
        snapshot.user.realm.length > 0 &&
        snapshot.user.realm.length <= 64 &&
        deviceEncoder.encode(snapshot.user.realm).length <= 64,
      'ineligible'
    )
    const stamp = lifetime.getRetirementStamp()
    deviceNeed(stamp !== null && typeof stamp === 'object', 'ineligible')
    return {
      generation: snapshot.generation,
      credentialGeneration: snapshot.credentialGeneration,
      realm: snapshot.user.realm,
      issuer,
      subject,
      stamp,
    }
  } catch (error) {
    if (error instanceof DeviceDispatchFailure) throw error
    deviceFail('ineligible')
  }
}
function deviceClock(binding: DeviceBinding): number | undefined {
  let sample: number
  try {
    sample = deviceNow()
  } catch {
    binding.brokenClock = true
    return undefined
  }
  if (
    binding.brokenClock ||
    !Number.isFinite(sample) ||
    sample < 0 ||
    sample > Number.MAX_SAFE_INTEGER ||
    sample < binding.lastClock
  ) {
    binding.brokenClock = true
    return undefined
  }
  binding.lastClock = sample
  return sample
}
function deviceCurrent(binding: DeviceBinding, lease?: DeviceLease): boolean {
  if (!binding.active) return false
  try {
    const current = deviceAuth(binding.lifetime)
    const token = readAccessTokenForDeviceDispatch()
    const same =
      current.generation === binding.auth.generation &&
      current.credentialGeneration === binding.auth.credentialGeneration &&
      current.realm === binding.auth.realm &&
      current.issuer === binding.auth.issuer &&
      current.subject === binding.auth.subject &&
      current.stamp === binding.auth.stamp &&
      token !== undefined &&
      token.length > 0 &&
      token === binding.token
    if (!same || !binding.active) return false
    const live = lease === undefined || lease.isCurrent() === true
    return binding.active && live
  } catch {
    return false
  }
}
function deviceDropCell(cell: DeviceCell): void {
  if (cell.finished) return
  cell.finished = true
  cell.binding.cells.delete(cell.id)
  const timer = cell.timer,
    reader = cell.reader,
    controller = cell.controller,
    response = cell.response,
    native = cell.native
  delete cell.timer
  delete cell.reader
  delete cell.controller
  delete cell.body
  delete cell.descriptor
  delete cell.principal
  delete cell.response
  delete cell.native
  delete cell.initializationMode
  if (native) {
    delete native.init.headers
    delete native.init.body
    native.init = {}
  }
  if (timer !== undefined) clearTimeout(timer)
  try {
    void reader?.cancel().catch(() => {})
  } catch {
    /* Late reader cleanup cannot revive a cell. */
  }
  if (!reader) {
    try {
      void response?.body?.cancel().catch(() => {})
    } catch {
      /* Unread refused response is not retained. */
    }
  }
  try {
    reader?.releaseLock()
  } catch {
    /* A pending native read may still settle after abort. */
  }
  try {
    controller?.abort()
  } catch {
    /* No untrusted error text or retired output escapes. */
  }
}
function closeDeviceBinding(binding: DeviceBinding): void {
  if (!binding.active) return
  binding.active = false
  binding.token = undefined
  for (const cell of [...binding.cells.values()]) deviceDropCell(cell)
  const listener = binding.listener,
    unsubscribe = binding.unsubscribe
  delete binding.listener
  delete binding.unsubscribe
  delete binding.principal
  if (listener) binding.port.removeEventListener('message', listener)
  try {
    unsubscribe?.()
  } catch {
    /* Closed remains final under reentrancy. */
  }
  binding.port.close()
}
function devicePost(
  binding: DeviceBinding,
  lease: DeviceLease,
  rpcId: number,
  fields: Record<string, unknown>,
  deadline?: number
): boolean {
  const failure =
    fields.kind === 'refused' ||
    (fields.kind === 'attempt-outcome' &&
      fields.outcome !== null &&
      typeof fields.outcome === 'object' &&
      'kind' in fields.outcome &&
      fields.outcome.kind === 'unknown')
  if (!deviceCurrent(binding, lease)) return false
  // Currentness and cleanup may synchronously call application code. Sample
  // last, against the original network/observation deadline, without renewal.
  const now = failure ? undefined : deviceClock(binding)
  if (!failure && (now === undefined || (deadline !== undefined && now > deadline))) return false
  if (!binding.active) return false
  binding.port.postMessage({ version: 1, nonce: binding.nonce, rpcId, ...fields })
  return true
}
function deviceComplete(cell: DeviceCell, fields: Record<string, unknown>): void {
  if (cell.finished) return
  const { binding, lease, rpcId } = cell
  const id = cell.id
  const deadline =
    cell.native?.deadline ?? (cell.observedAt === undefined ? undefined : cell.observedAt + 5000)
  const consumed = cell.mode === 'attempt' && cell.consumed
  deviceDropCell(cell)
  if (!devicePost(binding, lease, rpcId, { cellId: id, ...fields }, deadline)) {
    devicePost(
      binding,
      lease,
      rpcId,
      consumed
        ? { cellId: id, kind: 'attempt-outcome', outcome: { kind: 'unknown' } }
        : { cellId: id, kind: 'refused', code: 'ineligible' }
    )
  }
}
function deviceRefuse(cell: DeviceCell, code: DeviceCode): void {
  deviceComplete(
    cell,
    cell.mode === 'attempt' && cell.consumed
      ? { kind: 'attempt-outcome', outcome: { kind: 'unknown' } }
      : { kind: 'refused', code }
  )
}
function deviceTimer(cell: DeviceCell, milliseconds: number): void {
  if (cell.timer !== undefined) clearTimeout(cell.timer)
  cell.timer = setTimeout(() => deviceRefuse(cell, 'network'), milliseconds)
}
function deviceDescriptor(text: unknown): DeviceDescriptor {
  deviceNeed(
    typeof text === 'string' && text.length > 0 && text.length <= 2048 && !/[^\x20-\x7e]/.test(text)
  )
  const parsed: unknown = JSON.parse(text)
  const value = deviceFields(parsed, [
    'version',
    'actorOperation',
    'recordId',
    'operation',
    'operationId',
    'ownerId',
    'organisationId',
    'membershipId',
    'devicePublicKey',
    'nativeGeneration',
    'hostGeneration',
    'bodySha256',
    'recordSha256',
  ])
  deviceNeed(
    JSON.stringify(parsed) === text &&
      value.version === 2 &&
      (value.operation === 'register' || value.operation === 'publish-package')
  )
  for (const key of ['recordId', 'operationId', 'ownerId', 'organisationId', 'membershipId'])
    deviceId(value[key])
  for (const key of ['actorOperation', 'nativeGeneration', 'hostGeneration'])
    deviceInteger(value[key])
  deviceNeed(Number(value.hostGeneration) >= Number(value.nativeGeneration))
  for (const key of ['devicePublicKey', 'bodySha256', 'recordSha256'])
    deviceNeed(typeof value[key] === 'string' && DEVICE_HEX.test(value[key]))
  const actorOperation = value.actorOperation,
    nativeGeneration = value.nativeGeneration,
    hostGeneration = value.hostGeneration
  deviceInteger(actorOperation)
  deviceInteger(nativeGeneration)
  deviceInteger(hostGeneration)
  const recordId = value.recordId,
    operationId = value.operationId,
    ownerId = value.ownerId,
    organisationId = value.organisationId,
    membershipId = value.membershipId
  deviceId(recordId)
  deviceId(operationId)
  deviceId(ownerId)
  deviceId(organisationId)
  deviceId(membershipId)
  const devicePublicKey = value.devicePublicKey,
    bodySha256 = value.bodySha256,
    recordSha256 = value.recordSha256
  deviceNeed(
    typeof devicePublicKey === 'string' &&
      typeof bodySha256 === 'string' &&
      typeof recordSha256 === 'string'
  )
  return {
    version: 2,
    actorOperation,
    nativeGeneration,
    hostGeneration,
    recordId,
    operationId,
    ownerId,
    organisationId,
    membershipId,
    operation: value.operation,
    devicePublicKey,
    bodySha256,
    recordSha256,
  }
}
async function deviceHash(bytes: Uint8Array<ArrayBuffer>): Promise<string> {
  return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', bytes)), (b) =>
    b.toString(16).padStart(2, '0')
  ).join('')
}
function sameDeviceBytes(left: Uint8Array, right: Uint8Array): boolean {
  return left.length === right.length && left.every((value, index) => value === right[index])
}
function deviceNewCell(
  binding: DeviceBinding,
  rpcId: number,
  mode: 'initialize' | 'attempt',
  lease: DeviceLease | undefined
): DeviceCell {
  deviceNeed(binding.cells.size === 0, 'capacity')
  deviceNeed(
    binding.active &&
      lease &&
      typeof lease.isCurrent === 'function' &&
      deviceCurrent(binding, lease),
    'ineligible'
  )
  const cell: DeviceCell = {
    binding,
    id: crypto.randomUUID(),
    rpcId,
    lease,
    mode,
    finished: false,
    consumed: false,
    observing: true,
  }
  binding.cells.set(cell.id, cell)
  return cell
}
function deviceNative(cell: DeviceCell, post: boolean): DeviceNativeCell {
  const { binding } = cell
  deviceNeed(!cell.finished && deviceCurrent(binding, cell.lease), 'ineligible')
  const start = deviceClock(binding)
  deviceNeed(start !== undefined, 'ineligible')
  const controller = new AbortController()
  cell.controller = controller
  const headers: Record<string, string> = { Authorization: 'Bearer ' + binding.token }
  let url = binding.base + '/me'
  const init: RequestInit = {
    method: post ? 'POST' : 'GET',
    headers,
    signal: controller.signal,
    redirect: 'error',
    credentials: 'omit',
    cache: 'no-store',
  }
  if (post) {
    const descriptor = cell.descriptor,
      principal = binding.principal
    deviceNeed(descriptor && principal && cell.body)
    const suffix = descriptor.operation === 'register' ? 'devices' : 'key-packages'
    url = binding.base + '/organisations/' + principal.organisationId + '/confidential/' + suffix
    headers['Content-Type'] = 'application/json'
    headers['Idempotency-Key'] = descriptor.operationId
    init.body = new Uint8Array(cell.body)
  }
  const value: DeviceNativeCell = {
    owner: cell,
    url,
    init,
    controller,
    startedAt: start,
    deadline: start + (post ? 30000 : 10000),
    post,
    used: false,
  }
  cell.native = value
  deviceNativeCells.add(value)
  deviceTimer(cell, post ? 30000 : 10000)
  return value
}

function invokeConfidentialDeviceNative(cell: DeviceNativeCell): Promise<Response> | undefined {
  if (!deviceNativeCells.has(cell) || cell.used || cell.owner.finished) return undefined
  const owner = cell.owner,
    binding = owner.binding
  if (!deviceCurrent(binding, owner.lease)) return undefined
  // The actual provider lookup is final; reentrant retirement cannot be masked
  // by a predicate that returns true. No user callback follows these checks.
  let token: string | undefined
  try {
    token = readAccessTokenForDeviceDispatch()
  } catch {
    return undefined
  }
  if (!binding.active || owner.finished || token === undefined || token !== binding.token)
    return undefined
  // Sample after every reentrant callback. No callback or await may follow
  // this final deadline/age check before the private consume and fetch call.
  const now = deviceClock(binding)
  if (
    now === undefined ||
    now > cell.deadline ||
    (cell.post &&
      (owner.consumed ||
        owner.observing ||
        owner.observedAt === undefined ||
        now - owner.observedAt > 5000))
  )
    return undefined
  cell.used = true
  deviceNativeCells.delete(cell)
  if (cell.post) owner.consumed = true
  try {
    return fetch(cell.url, cell.init)
  } catch {
    return Promise.reject(new NetworkError(undefined))
  }
}

function deviceHeader(response: Response, name: string, maximum: number): string {
  const value = response.headers.get(name)
  deviceNeed(
    value !== null && value.length > 0 && value.length <= maximum && !/[^\x20-\x7e]/.test(value),
    'invalid-response'
  )
  return value
}
async function deviceRead(
  native: DeviceNativeCell,
  response: Response
): Promise<{
  body: Uint8Array<ArrayBuffer>
  contentType: string
  requestId: string
  replayed: string | null
}> {
  const cell = native.owner,
    binding = cell.binding
  deviceNeed(!cell.finished && deviceCurrent(binding, cell.lease), 'ineligible')
  deviceNeed(response.url === native.url && !response.redirected, 'invalid-response')
  const type = deviceHeader(response, 'Content-Type', 128).toLowerCase()
  deviceNeed(
    /^(?:application\/json|application\/problem\+json)(?:;\s*charset=utf-8)?$/.test(type),
    'invalid-response'
  )
  const contentType = type.split(';', 1)[0]!.trim()
  deviceNeed(
    contentType ===
      (response.status >= 200 && response.status < 300
        ? 'application/json'
        : 'application/problem+json'),
    'invalid-response'
  )
  const requestId = deviceHeader(response, 'X-Request-Id', 64)
  deviceNeed(/^[A-Za-z0-9_-]{8,64}$/.test(requestId), 'invalid-response')
  const replayed = response.headers.get('Idempotency-Replayed')
  deviceNeed(replayed === null || replayed === 'true', 'invalid-response')
  if (!native.post && response.status === 200) {
    const etag = deviceHeader(response, 'ETag', 256)
    deviceNeed(/^"[\x21\x23-\x7e]+"$/.test(etag), 'invalid-response')
  }
  const limit = !native.post && response.status === 200 ? 262144 : 16384
  deviceNeed(response.body, 'invalid-response')
  const reader = response.body.getReader()
  cell.reader = reader
  const chunks: Uint8Array<ArrayBuffer>[] = []
  let length = 0
  try {
    for (;;) {
      deviceNeed(!cell.finished && deviceCurrent(binding, cell.lease), 'ineligible')
      const now = deviceClock(binding)
      deviceNeed(now !== undefined && now <= native.deadline, 'ineligible')
      const chunk = await reader.read()
      deviceNeed(!cell.finished && deviceCurrent(binding, cell.lease), 'ineligible')
      const after = deviceClock(binding)
      deviceNeed(after !== undefined && after <= native.deadline, 'ineligible')
      if (chunk.done) break
      const copy = deviceBytes(chunk.value, limit - length)
      length += copy.length
      chunks.push(copy)
    }
    deviceNeed(length > 0, 'invalid-response')
    const body = new Uint8Array(length)
    let at = 0
    for (const chunk of chunks) {
      body.set(chunk, at)
      at += chunk.length
    }
    new TextDecoder('utf-8', { fatal: true }).decode(body)
    return { body, contentType, requestId, replayed }
  } finally {
    delete cell.reader
    try {
      reader.releaseLock()
    } catch {
      /* Refusal path cancels its private controller below. */
    }
  }
}
async function deviceObserve(cell: DeviceCell): Promise<void> {
  const native = deviceNative(cell, false)
  const promise = invokeConfidentialDeviceNative(native)
  deviceNeed(promise, 'ineligible')
  const response = await promise
  if (cell.finished || !deviceCurrent(cell.binding, cell.lease)) {
    try {
      void response.body?.cancel().catch(() => {})
    } catch {
      /* Late response is never retained. */
    }
    deviceFail('ineligible')
  }
  cell.response = response
  const result = await deviceRead(native, response)
  deviceNeed(response.status === 200, 'ineligible')
  const principal = parseDevicePrincipal(
    new TextDecoder('utf-8', { fatal: true }).decode(result.body),
    {
      issuer: cell.binding.auth.issuer,
      subject: cell.binding.auth.subject,
      organisationSlug: cell.binding.slug,
    },
    cell.binding.principal
  )
  const descriptor = cell.descriptor
  if (descriptor)
    deviceNeed(
      principal.ownerId === descriptor.ownerId &&
        principal.organisationId === descriptor.organisationId &&
        principal.membershipId === descriptor.membershipId,
      'ineligible'
    )
  deviceNeed(!cell.finished && deviceCurrent(cell.binding, cell.lease), 'ineligible')
  const observedAt = deviceClock(cell.binding)
  deviceNeed(observedAt !== undefined && observedAt <= native.deadline, 'ineligible')
  cell.principal = principal
  cell.observedAt = observedAt
  cell.observing = false
  // Drop GET outbound roots before keeping the one-use principal observation.
  delete native.init.headers
  delete native.init.body
  native.init = {}
  delete cell.native
  delete cell.controller
  delete cell.response
  deviceTimer(cell, 5000)
  if (cell.mode === 'initialize') {
    deviceNeed(
      devicePost(
        cell.binding,
        cell.lease,
        cell.rpcId,
        {
          kind: 'initialization-prepared',
          cellId: cell.id,
          principal,
          mode: cell.initializationMode,
        },
        native.deadline
      ),
      'ineligible'
    )
  } else {
    deviceNeed(descriptor)
    const wall = deviceWall()
    deviceInteger(wall, false)
    deviceNeed(wall <= Number.MAX_SAFE_INTEGER - DEVICE_RETRY_MS, 'ineligible')
    deviceNeed(
      devicePost(
        cell.binding,
        cell.lease,
        cell.rpcId,
        {
          kind: 'attempt-prepared',
          cellId: cell.id,
          info: {
            version: 2,
            actorOperation: descriptor.actorOperation,
            operationId: descriptor.operationId,
            bodySha256: descriptor.bodySha256,
            observedWallMs: wall,
            retryBeforeMs: wall + DEVICE_RETRY_MS,
          },
        },
        native.deadline
      ),
      'ineligible'
    )
  }
}
async function deviceSend(cell: DeviceCell): Promise<void> {
  const native = deviceNative(cell, true)
  const promise = invokeConfidentialDeviceNative(native)
  deviceNeed(promise, 'ineligible')
  const response = await promise
  if (cell.finished || !deviceCurrent(cell.binding, cell.lease)) {
    try {
      void response.body?.cancel().catch(() => {})
    } catch {
      /* Late response is never retained. */
    }
    deviceFail('ineligible')
  }
  cell.response = response
  const result = await deviceRead(native, response)
  const descriptor = cell.descriptor
  deviceNeed(descriptor)
  deviceComplete(cell, {
    kind: 'attempt-outcome',
    outcome: {
      kind: 'response',
      actorOperation: descriptor.actorOperation,
      operationId: descriptor.operationId,
      bodySha256: descriptor.bodySha256,
      status: response.status,
      contentType: result.contentType,
      requestId: result.requestId,
      replayed: result.replayed,
      body: result.body,
    },
  })
}
function deviceBareRefusal(binding: DeviceBinding, rpcId: number, code: DeviceCode): void {
  try {
    const lease = binding.capture(rpcId)
    if (lease) devicePost(binding, lease, rpcId, { kind: 'refused', code })
  } catch {
    /* No result for a retired operation. */
  }
}
async function deviceFrame(binding: DeviceBinding, input: unknown): Promise<void> {
  let rpcId = 0,
    cell: DeviceCell | undefined
  let captured: DeviceLease | undefined,
    captureTried = false
  try {
    deviceNeed(input !== null && typeof input === 'object')
    const initial = Object.getOwnPropertyDescriptors(input)
    const nonce = initial.nonce,
      kind = initial.kind,
      rpc = initial.rpcId
    deviceNeed(
      nonce &&
        'value' in nonce &&
        nonce.value === binding.nonce &&
        kind &&
        'value' in kind &&
        typeof kind.value === 'string'
    )
    deviceNeed(rpc && 'value' in rpc)
    deviceInteger(rpc.value)
    rpcId = rpc.value
    const base = ['version', 'nonce', 'rpcId', 'kind']
    const extra =
      kind.value === 'initialize-prepare'
        ? ['mode']
        : kind.value === 'initialize-consume'
          ? ['cellId']
          : kind.value === 'attempt-prepare'
            ? ['descriptor', 'body']
            : kind.value === 'attempt-send'
              ? ['cellId', 'descriptor', 'body']
              : kind.value === 'retire-rpc'
                ? []
                : null
    deviceNeed(extra)
    const frame = deviceFields(input, [...base, ...extra])
    deviceNeed(frame.version === 1 && binding.active)
    if (kind.value === 'retire-rpc') {
      for (const current of [...binding.cells.values()])
        if (current.rpcId === rpcId) deviceDropCell(current)
      return
    }
    if (kind.value === 'initialize-prepare') {
      deviceNeed(
        (frame.mode === 'create' || frame.mode === 'restore') && binding.principal === undefined
      )
      captureTried = true
      captured = binding.capture(rpcId)
      cell = deviceNewCell(binding, rpcId, 'initialize', captured)
      cell.initializationMode = frame.mode
      await deviceObserve(cell)
      return
    }
    if (kind.value === 'attempt-prepare') {
      deviceNeed(binding.principal, 'ineligible')
      const descriptor = deviceDescriptor(frame.descriptor),
        body = deviceBytes(frame.body, 32768)
      captureTried = true
      captured = binding.capture(rpcId)
      cell = deviceNewCell(binding, rpcId, 'attempt', captured)
      cell.descriptor = descriptor
      cell.body = body
      const hashing = deviceHash(body)
      deviceNeed(!cell.finished && deviceCurrent(binding, cell.lease), 'ineligible')
      const hash = await hashing
      deviceNeed(
        !cell.finished && deviceCurrent(binding, cell.lease) && hash === descriptor.bodySha256,
        'invalid-input'
      )
      await deviceObserve(cell)
      return
    }
    deviceId(frame.cellId)
    cell = binding.cells.get(frame.cellId)
    deviceNeed(
      cell && cell.rpcId === rpcId && !cell.finished && !cell.consumed && !cell.observing,
      'ineligible'
    )
    if (kind.value === 'initialize-consume') {
      deviceNeed(cell.mode === 'initialize' && cell.principal && cell.observedAt !== undefined)
      deviceNeed(deviceCurrent(binding, cell.lease), 'ineligible')
      const now = deviceClock(binding)
      deviceNeed(now !== undefined && now - cell.observedAt <= 5000, 'ineligible')
      const remainingMs = 5000 - (now - cell.observedAt),
        principal = cell.principal
      cell.consumed = true
      binding.principal = principal
      deviceComplete(cell, {
        kind: 'initialization-consumed',
        remainingMs,
        mode: cell.initializationMode,
      })
      return
    }
    deviceNeed(cell.mode === 'attempt' && cell.descriptor && cell.body)
    const next = deviceDescriptor(frame.descriptor),
      prior = cell.descriptor,
      body = deviceBytes(frame.body, 32768)
    deviceNeed(
      sameDeviceBytes(body, cell.body) &&
        Object.keys(prior).every((key) => {
          if (key === 'recordSha256') return true
          if (key === 'hostGeneration')
            return (
              next.hostGeneration === prior.hostGeneration ||
              next.hostGeneration === prior.hostGeneration + 1
            )
          return next[key as keyof DeviceDescriptor] === prior[key as keyof DeviceDescriptor]
        })
    )
    deviceNeed(
      next.hostGeneration !== prior.hostGeneration || next.recordSha256 === prior.recordSha256
    )
    cell.descriptor = next
    await deviceSend(cell)
  } catch (error) {
    const code = error instanceof DeviceDispatchFailure ? error.code : 'invalid-response'
    if (cell) {
      if (!cell.finished) deviceRefuse(cell, code)
    } else if (rpcId > 0 && binding.active) {
      if (captured) devicePost(binding, captured, rpcId, { kind: 'refused', code })
      else if (!captureTried) deviceBareRefusal(binding, rpcId, code)
    }
  }
}

/** Internal fixed-factory binding only; never expose these parameters as facade options. */
export function bindConfidentialDeviceDispatch(
  lifetime: AuthLifetime,
  organisationSlug: string,
  worker: Worker,
  privatePort: MessagePort,
  expectedNonce: string,
  captureOperation: DeviceCapture
): Readonly<{ close(): void }> {
  deviceNeed(
    typeof expectedNonce === 'string' &&
      /^[0-9a-f]{32}$/.test(expectedNonce) &&
      typeof captureOperation === 'function'
  )
  deviceNeed(
    typeof organisationSlug === 'string' &&
      /^[a-z0-9][a-z0-9-]{3,18}[a-z0-9]$/.test(organisationSlug)
  )
  deviceNeed(
    worker instanceof Worker &&
      privatePort instanceof MessagePort &&
      !deviceBindings.has(privatePort)
  )
  const auth = deviceAuth(lifetime),
    base = deviceBaseUrl()
  let token: string | undefined, sample: number
  try {
    token = readAccessTokenForDeviceDispatch()
    sample = deviceNow()
  } catch {
    deviceFail('ineligible')
  }
  deviceNeed(
    typeof token === 'string' &&
      token.length > 0 &&
      token.length <= 16384 &&
      /^[\x21-\x7e]+$/.test(token),
    'ineligible'
  )
  deviceNeed(
    Number.isFinite(sample) && sample >= 0 && sample <= Number.MAX_SAFE_INTEGER,
    'ineligible'
  )
  const binding: DeviceBinding = {
    active: true,
    brokenClock: false,
    base,
    slug: organisationSlug,
    nonce: expectedNonce,
    worker,
    port: privatePort,
    lifetime,
    auth,
    token,
    capture: captureOperation,
    lastClock: sample,
    cells: new Map(),
  }
  const close = () => closeDeviceBinding(binding)
  try {
    deviceBindings.set(privatePort, binding)
    binding.unsubscribe = lifetime.subscribe(() => {
      if (!deviceCurrent(binding)) close()
    })
    deviceNeed(deviceCurrent(binding), 'ineligible')
    binding.listener = (event) => {
      void deviceFrame(binding, event.data)
    }
    privatePort.addEventListener('message', binding.listener)
    privatePort.start()
    return Object.freeze({ close })
  } catch (error) {
    close()
    throw error instanceof DeviceDispatchFailure ? error : new DeviceDispatchFailure('ineligible')
  }
}
