import { afterEach, expect, it, vi } from 'vitest'
import * as Y from 'yjs'
import { bindAnchoredComments } from './anchoredCommentsCollab'
import type { DocumentComment } from './documentComments'
import { DocumentCommentsStore } from './documentCommentsStore'

const comment: DocumentComment = {
  id: 'comment-a',
  authorId: 'alice',
  authorName: 'Alice',
  body: 'Review access',
  createdAtLabel: '10:00',
  createdAtMs: 42,
  resolved: false,
}
const scope = { orgSlug: 'org-a', documentId: 'doc-1', title: 'Review', channelId: 'channel-1' }
afterEach(() => localStorage.clear())

it('isolates identical document IDs by organisation and discards unscoped legacy buckets', () => {
  localStorage.setItem(
    'kodera.docs.anchored-comments.v1',
    JSON.stringify({ 'doc-1': { title: 'Legacy', comments: [comment] } })
  )
  const store = new DocumentCommentsStore()
  expect(store.listUnresolved()).toEqual([])
  store.setComments('doc-1', 'A', [comment], { orgSlug: 'org-a', channelId: 'channel-1' })
  store.setComments('doc-1', 'B', [{ ...comment, body: 'Other organisation' }], {
    orgSlug: 'org-b',
  })
  const hydrated = new DocumentCommentsStore()
  expect(hydrated.getComments('doc-1', 'org-a')).toEqual([comment])
  expect(hydrated.getComments('doc-1', 'org-b')[0]?.body).toBe('Other organisation')
  hydrated.purgeWhere((bucket) => bucket.orgSlug !== 'org-a' || bucket.channelId === 'channel-1')
  expect(hydrated.listUnresolved()).toEqual([])
  hydrated.setComments('secret', 'Protected', [comment], { orgSlug: 'org-a', confidential: true })
  expect(localStorage.getItem('kodera.docs.anchored-comments.v1')).toBeNull()
})

it('shares validated additions and resolutions through Yjs without feedback writes', () => {
  const first = new Y.Doc()
  const second = new Y.Doc()
  const firstStore = new DocumentCommentsStore()
  const secondStore = new DocumentCommentsStore()
  const left = bindAnchoredComments(first, firstStore, scope)
  const right = bindAnchoredComments(second, secondStore, scope)
  const firstUpdates = vi.fn((update: Uint8Array) => Y.applyUpdate(second, update))
  const secondUpdates = vi.fn((update: Uint8Array) => Y.applyUpdate(first, update))
  first.on('update', firstUpdates)
  second.on('update', secondUpdates)
  left.update([comment])
  expect(secondStore.getComments('doc-1', 'org-a')).toEqual([comment])
  expect(firstUpdates).toHaveBeenCalledTimes(1)
  expect(secondUpdates).toHaveBeenCalledTimes(1)
  right.update([{ ...comment, resolved: true }])
  expect(firstStore.getComments('doc-1', 'org-a')[0]?.resolved).toBe(true)
  expect(firstStore.listUnresolved()).toEqual([])
  second.getArray('anchoredComments').push([{ id: 'invalid' }, null])
  left.update([{ ...comment, resolved: false }])
  expect(firstStore.getComments('doc-1', 'org-a')).toHaveLength(1)
  left.destroy()
  right.destroy()
  first.destroy()
  second.destroy()
})

it('retains independently added comments when offline peers reconnect', () => {
  const first = new Y.Doc()
  const second = new Y.Doc()
  const firstStore = new DocumentCommentsStore()
  const secondStore = new DocumentCommentsStore()
  const left = bindAnchoredComments(first, firstStore, scope)
  const right = bindAnchoredComments(second, secondStore, scope)
  left.update([comment])
  right.update([{ ...comment, id: 'comment-b', authorId: 'bob' }])
  Y.applyUpdate(first, Y.encodeStateAsUpdate(second))
  Y.applyUpdate(second, Y.encodeStateAsUpdate(first))
  expect(firstStore.getComments('doc-1', 'org-a')).toEqual(
    secondStore.getComments('doc-1', 'org-a')
  )
  expect(firstStore.getComments('doc-1', 'org-a')).toHaveLength(2)
  left.destroy()
  right.destroy()
  first.destroy()
  second.destroy()
})

it('rechecks plaintext permission on every remote update and never seeds viewer changes', () => {
  const ydoc = new Y.Doc()
  const store = new DocumentCommentsStore()
  let permitted = true
  store.setComments('doc-1', 'Review', [comment], scope)
  const binding = bindAnchoredComments(ydoc, store, scope, {
    canEdit: false,
    permitsPlaintext: () => permitted,
  })
  expect(ydoc.getArray('anchoredComments')).toHaveLength(0)
  ydoc.getArray('anchoredComments').push([comment])
  expect(store.getComments('doc-1', 'org-a')).toEqual([comment])
  permitted = false
  ydoc.getArray('anchoredComments').push([{ ...comment, id: 'secret' }])
  expect(store.getComments('doc-1', 'org-a')).toEqual([])
  expect(localStorage.getItem('kodera.docs.anchored-comments.v1')).toBeNull()
  binding.update([{ ...comment, id: 'forbidden' }])
  expect(ydoc.getArray('anchoredComments')).toHaveLength(2)
  binding.destroy()
  ydoc.destroy()
})
