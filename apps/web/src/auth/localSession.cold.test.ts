import { afterEach, expect, it, vi } from 'vitest'
import { clearLocalSessionStorage } from './localSession'

// A cold sign-out must not depend on either feature chunk being evaluated.
vi.mock('../features/docs/documentCommentsStore', () => {
  throw new Error('Comments must stay unloaded during cold sign-out')
})
vi.mock('../features/notifications/remindersStore', () => {
  throw new Error('Reminders must stay unloaded during cold sign-out')
})

afterEach(() => {
  localStorage.clear()
  sessionStorage.clear()
})

it('unconditionally sweeps comments and reminders before their lazy stores load', () => {
  const keys = [
    'kodera.docs.pending-typed-creation',
    'kodera.docs.future-private-state',
    'kodera.docs.anchored-comments.v1',
    'kodera.docs.anchored-comments.org-a',
    'kodera.inbox.reminders.v1',
    'kodera.inbox.reminders.org-a',
  ]
  for (const storage of [localStorage, sessionStorage]) {
    for (const key of keys) storage.setItem(key, 'private data')
    storage.setItem('unrelated.preference', 'retained')
  }
  clearLocalSessionStorage()
  for (const storage of [localStorage, sessionStorage]) {
    for (const key of keys) expect(storage.getItem(key)).toBeNull()
    expect(storage.getItem('unrelated.preference')).toBe('retained')
  }
})
