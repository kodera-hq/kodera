import { z } from '@/validation-policy'
import { emptyDraft } from './draft'
import type { OrderDraft } from './draft'
import type { OrderOwner } from './owner'

export const EDITABLE_RETENTION_MS = 24 * 60 * 60 * 1000
const text = z.string().max(1024)
export const editableContactsSchema = z.object({
  legalName: text,
  slug: text,
  registrationNumber: text,
  vatNumber: text,
  addressLine1: text,
  postalCode: text,
  city: text,
  country: text,
  billingReference: text,
  adminEmail: text,
  billingEmail: text,
  securityEmail: text,
})
const editableSchema = z.object({
  headcount: z.number().int().nonnegative().safe().optional(),
  packCode: text.optional(),
  capacityTierCode: text.optional(),
  billingPeriod: z.enum(['monthly', 'yearly']),
  ngoRate: z.boolean(),
  contacts: editableContactsSchema.optional(),
  contactEdits: editableContactsSchema.strict().optional(),
})
const envelopeSchema = z.object({
  version: z.literal(1),
  purpose: z.literal('editable-order'),
  owner: z.tuple([z.string(), z.string(), z.string()]),
  draftId: z.string().min(1).max(128),
  createdAt: z.iso.datetime(),
  editedAt: z.iso.datetime(),
  editable: editableSchema,
})
const submittedFields = [
  'submitIdempotencyKey',
  'dpaId',
  'orderId',
  'invoiceId',
  'tenantId',
  'intent',
  'receipt',
]
export const ownerTuple = (owner: Pick<OrderOwner, 'issuer' | 'subject' | 'organisationId'>) =>
  [owner.issuer, owner.subject, owner.organisationId] as const
export const editableKey = (
  id: string,
  owner: Pick<OrderOwner, 'issuer' | 'subject' | 'organisationId'>
) => `order-draft:editable-v1:${JSON.stringify([...ownerTuple(owner), id])}`
export const editableLatestKey = (owner: OrderOwner) =>
  `order-draft-latest:editable-v1:${JSON.stringify(ownerTuple(owner))}`
export type RecoveryStatus = 'empty' | 'saved' | 'rejected' | 'held' | 'unavailable'
export interface EditableState {
  draft: OrderDraft
  status: RecoveryStatus
}
const blank = (id: string, status: RecoveryStatus): EditableState => ({
  draft: { ...emptyDraft(), draftId: id },
  status,
})
function possibleSubmission(value: unknown): boolean {
  if (typeof value !== 'object' || value === null) return false
  return submittedFields.some((key) => Object.hasOwn(value, key))
}
function parseEditableRecord(
  raw: string,
  id: string,
  owner: OrderOwner,
  now: number
): EditableState {
  let value: unknown
  try {
    value = JSON.parse(raw)
  } catch {
    return blank(id, 'held')
  }
  if (possibleSubmission(value)) return blank(id, 'held')
  const parsed = envelopeSchema.safeParse(value)
  if (!parsed.success) return blank(id, 'held')
  const saved = parsed.data
  if (possibleSubmission((value as { editable?: unknown }).editable)) return blank(id, 'held')
  if (saved.draftId !== id || JSON.stringify(saved.owner) !== JSON.stringify(ownerTuple(owner)))
    return blank(id, 'held')
  const created = Date.parse(saved.createdAt),
    edited = Date.parse(saved.editedAt)
  if (created > edited || edited > now || now - edited >= EDITABLE_RETENTION_MS)
    return blank(id, 'rejected')
  return {
    draft: { ...saved.editable, draftId: id, createdAt: saved.createdAt },
    status: 'saved',
  }
}
function isExpiredOwnedEditable(
  raw: string,
  id: string,
  owner: Pick<OrderOwner, 'issuer' | 'subject' | 'organisationId'>,
  now: number
): boolean {
  let value: unknown
  try {
    value = JSON.parse(raw)
  } catch {
    return false
  }
  if (possibleSubmission(value)) return false
  const parsed = envelopeSchema.safeParse(value)
  if (!parsed.success) return false
  const saved = parsed.data
  if (possibleSubmission((value as { editable?: unknown }).editable)) return false
  if (saved.draftId !== id || JSON.stringify(saved.owner) !== JSON.stringify(ownerTuple(owner)))
    return false
  const created = Date.parse(saved.createdAt),
    edited = Date.parse(saved.editedAt)
  return created <= edited && edited <= now && now - edited >= EDITABLE_RETENTION_MS
}
export function readEditable(id: string, owner: OrderOwner, now = Date.now()): EditableState {
  try {
    const key = editableKey(id, owner)
    const legacy = localStorage.getItem(`order-draft:${id}`)
    // A new-looking record cannot override an unresolved legacy purchase.
    // Old saves could fail before an order request was dispatched.
    if (legacy !== null) return blank(id, 'held')
    const legacyV1Raw = localStorage.getItem(key)
    const legacyV1State =
      legacyV1Raw !== null ? parseEditableRecord(legacyV1Raw, id, owner, now) : undefined
    if (legacyV1State?.status === 'held') return legacyV1State
    const raw = sessionStorage.getItem(key)
    if (raw !== null) return parseEditableRecord(raw, id, owner, now)
    if (legacyV1State !== undefined) return legacyV1State
    return blank(id, 'empty')
  } catch {
    return blank(id, 'unavailable')
  }
}
export function purgeExpiredEditable(
  id: string,
  owner: Pick<OrderOwner, 'issuer' | 'subject' | 'organisationId'>,
  now = Date.now()
): void {
  try {
    const key = editableKey(id, owner)
    const sessionRaw = sessionStorage.getItem(key)
    if (sessionRaw !== null && isExpiredOwnedEditable(sessionRaw, id, owner, now)) {
      sessionStorage.removeItem(key)
    }
    const legacyV1Raw = localStorage.getItem(key)
    if (legacyV1Raw !== null && isExpiredOwnedEditable(legacyV1Raw, id, owner, now)) {
      localStorage.removeItem(key)
    }
  } catch {
    // Storage denial must not break editing or in-memory navigation.
  }
}
export function saveEditable(
  draft: OrderDraft,
  owner: OrderOwner,
  now = Date.now()
): EditableState | undefined {
  if (possibleSubmission(draft)) return blank(draft.draftId, 'held')
  const parsed = editableSchema.safeParse(draft)
  if (!parsed.success) return undefined
  const safe = { ...parsed.data, draftId: draft.draftId, createdAt: draft.createdAt }
  try {
    const normalizedPeriod: 'monthly' | 'yearly' =
      parsed.data.billingPeriod === 'monthly' ? 'monthly' : 'yearly'
    const envelope = envelopeSchema.parse({
      version: 1,
      purpose: 'editable-order',
      owner: ownerTuple(owner),
      draftId: safe.draftId,
      createdAt: safe.createdAt,
      editedAt: new Date(now).toISOString(),
      editable: { ...parsed.data, billingPeriod: normalizedPeriod },
    })
    const encoded = JSON.stringify(envelope)
    const current = readEditable(draft.draftId, owner, now)
    if (current.status === 'held') return current
    if (current.status === 'unavailable') return { draft: safe, status: 'unavailable' }
    const key = editableKey(draft.draftId, owner)
    const latestKey = editableLatestKey(owner)
    sessionStorage.setItem(key, encoded)
    sessionStorage.setItem(latestKey, draft.draftId)
    // Retire any pre-migration non-held editable record left in persistent localStorage.
    if (localStorage.getItem(key) !== null) localStorage.removeItem(key)
    if (localStorage.getItem(latestKey) === draft.draftId) localStorage.removeItem(latestKey)
    return { draft: safe, status: 'saved' }
  } catch {
    return { draft: safe, status: 'unavailable' }
  }
}
export function latestEditableId(owner: OrderOwner): string | undefined {
  try {
    const latestKey = editableLatestKey(owner)
    const id = sessionStorage.getItem(latestKey) ?? localStorage.getItem(latestKey)
    // Preserve a possible legacy checkout as a hold; never copy its fields.
    const legacy = localStorage.getItem(`order-draft-latest:${owner.organisationId}`)
    const candidate = id ?? legacy
    return candidate !== null && candidate.length > 0 && candidate.length <= 128
      ? candidate
      : undefined
  } catch {
    return undefined
  }
}
