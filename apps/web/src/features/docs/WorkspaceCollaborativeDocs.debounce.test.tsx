// The debounced page writes of a server-backed workspace: one pending write per page, so editing
// page B inside the debounce window never cancels the write page A still owes, edits of one page
// inside the window fold into a single write, and leaving the surface sends what is owed instead
// of dropping it.
import { getSchema, type JSONContent } from '@tiptap/core'
import StarterKit from '@tiptap/starter-kit'
import { prosemirrorJSONToYXmlFragment, yXmlFragmentToProsemirrorJSON } from '@tiptap/y-tiptap'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import * as decoding from 'lib0/decoding'
import * as encoding from 'lib0/encoding'
import { Profiler } from 'react'
import { afterEach, expect, it, vi } from 'vitest'
import * as syncProtocol from 'y-protocols/sync'
import * as Y from 'yjs'
import { ApiProblem } from '@/api/client'
import i18n from '@/i18n'
import fr from '@/i18n/fr.json'
import { MSG_SYNC, type WebSocketLike } from './collabSession'
import { getDocsDriveCopy } from './docsDriveMessages'
import { markdownToTiptapDoc } from './markdownBlocks'
import {
  CalloutBlockNode,
  CspSafeTaskItem,
  CspSafeTaskList,
  DiagramBlockNode,
  DocTableCellNode,
  DocTableHeaderNode,
  DocTableNode,
  DocTableRowNode,
  WikilinkNode,
} from './richBlocksExtensions'
import { WorkspaceCollaborativeDocs } from './WorkspaceCollaborativeDocs'
import * as docsApi from './workspaceDocumentsApi'
import type { CoreWorkspaceDocument } from './workspaceDocumentsApi'

/** The write itself, 412 retry included, taken before any test replaces it with a spy. */
const realUpdateMetadata = docsApi.updateWorkspaceDocumentMetadata

const PAGE_A: CoreWorkspaceDocument = {
  id: 'doc-arch',
  parentId: null,
  title: 'Architecture',
  markdown: '# Architecture\n',
  role: 'editor',
  updatedAt: '2026-01-01T00:00:00Z',
}

const PAGE_B: CoreWorkspaceDocument = {
  id: 'doc-runbook',
  parentId: null,
  title: 'Runbook',
  markdown: '# Runbook\n',
  role: 'editor',
  updatedAt: '2026-01-01T00:00:00Z',
}

const neverOpens = () => ({
  binaryType: 'arraybuffer' as BinaryType,
  readyState: 0,
  onopen: null,
  onmessage: null,
  onclose: null,
  onerror: null,
  send: () => undefined,
  close: () => undefined,
})

afterEach(async () => {
  vi.useRealTimers()
  vi.restoreAllMocks()
  await i18n.changeLanguage('fr')
})

/** Both pages known to the server with a version each, page A open in the Markdown surface. */
async function openWorkspace() {
  await i18n.changeLanguage('fr')
  const user = userEvent.setup()
  const etags = new Map([
    [PAGE_A.id, '"a1"'],
    [PAGE_B.id, '"b1"'],
  ])
  vi.spyOn(docsApi, 'listWorkspaceDocuments').mockResolvedValue([PAGE_A, PAGE_B])
  const read = vi
    .spyOn(docsApi, 'getWorkspaceDocument')
    .mockImplementation(async (_organisationId, documentId) => {
      const document = [PAGE_A, PAGE_B].find((page) => page.id === documentId)
      if (!document) throw new ApiProblem({ type: null, status: 404, title: 'Not Found' })
      return { document, etag: etags.get(documentId) ?? null }
    })
  vi.spyOn(docsApi, 'listWorkspaceDocumentBacklinks').mockResolvedValue([])
  vi.spyOn(docsApi, 'createWorkspaceDocumentCollabSession').mockRejectedValue(
    new ApiProblem({ type: null, status: 501, title: 'Not Implemented' })
  )
  const metadata = vi
    .spyOn(docsApi, 'updateWorkspaceDocumentMetadata')
    .mockImplementation(async (_organisationId, documentId) => ({
      document: documentId === PAGE_A.id ? PAGE_A : PAGE_B,
      etag: '"next"',
    }))
  const write = vi
    .spyOn(docsApi, 'updateWorkspaceDocument')
    .mockImplementation(async (_organisationId, documentId) => ({
      document: documentId === PAGE_A.id ? PAGE_A : PAGE_B,
      etag: '"next"',
    }))

  const view = render(
    <WorkspaceCollaborativeDocs
      organisationId="org-1"
      currentUser={{ id: 'u-1', name: 'Alex' }}
      initialSurface="markdown"
      webSocketFactory={neverOpens}
    />
  )
  await waitFor(() => expect(read).toHaveBeenCalledWith('org-1', PAGE_A.id, expect.anything()))
  await waitFor(() =>
    expect(screen.getByTestId('docs-collab-status-pill')).toHaveTextContent(
      fr['console.docs.collab.status-local']
    )
  )
  // Visit page B once and come back, so this tab holds a version for each page.
  await user.click(screen.getByTestId(`docs-tree-item-${PAGE_B.id}`))
  await waitFor(() => expect(read).toHaveBeenCalledWith('org-1', PAGE_B.id, expect.anything()))
  await user.click(screen.getByTestId(`docs-tree-item-${PAGE_A.id}`))
  await waitFor(() => expect(screen.getByTestId('docs-page-title-input')).toHaveValue(PAGE_A.title))
  return { view, metadata, write }
}

function typeTitle(value: string): void {
  fireEvent.change(screen.getByTestId('docs-page-title-input'), { target: { value } })
}

it('keeps page A’s pending title write when page B is edited inside the debounce window', async () => {
  const { metadata } = await openWorkspace()
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

  typeTitle('Architecture v2')
  fireEvent.click(screen.getByTestId(`docs-tree-item-${PAGE_B.id}`))
  typeTitle('Runbook v2')
  expect(metadata).not.toHaveBeenCalled()

  await act(async () => {
    vi.advanceTimersByTime(400)
  })

  expect(metadata).toHaveBeenCalledTimes(2)
  expect(metadata).toHaveBeenCalledWith(
    'org-1',
    PAGE_A.id,
    '"a1"',
    { title: 'Architecture v2' },
    expect.anything()
  )
  expect(metadata).toHaveBeenCalledWith(
    'org-1',
    PAGE_B.id,
    '"b1"',
    { title: 'Runbook v2' },
    expect.anything()
  )
})

it('folds a title and a body edit of the same page inside the window into one write', async () => {
  const { metadata, write } = await openWorkspace()
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

  typeTitle('Architecture v2')
  fireEvent.change(screen.getByLabelText(fr['console.docs.collab.mode-markdown']), {
    target: { value: '# Architecture\nMore.' },
  })
  await act(async () => {
    vi.advanceTimersByTime(400)
  })

  expect(metadata).not.toHaveBeenCalled()
  expect(write).toHaveBeenCalledTimes(1)
  expect(write).toHaveBeenCalledWith('org-1', PAGE_A.id, '"a1"', {
    title: 'Architecture v2',
    markdown: '# Architecture\nMore.',
  })
})

it('sends the pending write when the surface unmounts inside the debounce window', async () => {
  const { view, metadata } = await openWorkspace()
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

  typeTitle('Architecture v2')
  expect(metadata).not.toHaveBeenCalled()
  view.unmount()

  expect(metadata).toHaveBeenCalledTimes(1)
  expect(metadata).toHaveBeenCalledWith(
    'org-1',
    PAGE_A.id,
    '"a1"',
    { title: 'Architecture v2' },
    expect.anything()
  )
  // The cleared timer never sends it a second time.
  vi.advanceTimersByTime(1000)
  expect(metadata).toHaveBeenCalledTimes(1)
})

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

it('keeps the saving indicator active while another document save is still in flight', async () => {
  const copy = getDocsDriveCopy('fr')
  const { metadata } = await openWorkspace()
  const saveA = deferred<{ document: CoreWorkspaceDocument; etag: string }>()
  const saveB = deferred<{ document: CoreWorkspaceDocument; etag: string }>()
  metadata.mockImplementation((_organisationId, documentId) =>
    documentId === PAGE_A.id ? saveA.promise : saveB.promise
  )
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

  typeTitle('Architecture v2')
  fireEvent.click(screen.getByTestId(`docs-tree-item-${PAGE_B.id}`))
  typeTitle('Runbook v2')
  expect(screen.getByTestId('docs-save-state')).toHaveTextContent(copy.saveStateSaving)

  // Fire both debounce timers so the queued timer Map is empty and both HTTP writes are in flight.
  await act(async () => {
    vi.advanceTimersByTime(400)
  })
  expect(metadata).toHaveBeenCalledTimes(2)
  expect(screen.getByTestId('docs-save-state')).toHaveTextContent(copy.saveStateSaving)

  // Resolving page A while page B is still unresolved must NOT report "Saved" prematurely.
  await act(async () => {
    saveA.resolve({ document: PAGE_A, etag: '"a2"' })
    await saveA.promise
  })
  expect(screen.getByTestId('docs-save-state')).toHaveTextContent(copy.saveStateSaving)

  // Only once page B also settles does the indicator report "Saved".
  await act(async () => {
    saveB.resolve({ document: PAGE_B, etag: '"b2"' })
    await saveB.promise
  })
  expect(screen.getByTestId('docs-save-state')).toHaveTextContent(copy.saveStateSaved)
})

it('clears in-flight tracking in finally even when a concurrent save rejects', async () => {
  const copy = getDocsDriveCopy('fr')
  const { metadata } = await openWorkspace()
  const saveA = deferred<{ document: CoreWorkspaceDocument; etag: string }>()
  const saveB = deferred<{ document: CoreWorkspaceDocument; etag: string }>()
  metadata.mockImplementation((_organisationId, documentId) =>
    documentId === PAGE_A.id ? saveA.promise : saveB.promise
  )
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

  typeTitle('Architecture v2')
  fireEvent.click(screen.getByTestId(`docs-tree-item-${PAGE_B.id}`))
  typeTitle('Runbook v2')
  await act(async () => {
    vi.advanceTimersByTime(400)
  })

  await act(async () => {
    saveA.reject(new Error('network'))
    await saveA.promise.catch(() => undefined)
  })
  expect(screen.getByTestId('docs-save-state')).toHaveTextContent(copy.saveStateSaving)

  await act(async () => {
    saveB.resolve({ document: PAGE_B, etag: '"b2"' })
    await saveB.promise
  })
  expect(screen.getByTestId('docs-save-state')).toHaveTextContent(copy.saveStateSaved)
})

/**
 * Page A on a server that checks `If-Match`, one revision ahead of the tag this tab holds: a
 * collaborator's commit made it stale. The real 412 retry runs against it, and each request can
 * be held so a test decides what happens while it is under way. A held read answers with what the
 * server has once it is released, which is what lets an old retry carry a version it never saw.
 */
function serveStalePageA(
  metadata: Awaited<ReturnType<typeof openWorkspace>>['metadata'],
  revision = 2
) {
  let page = PAGE_A
  const received: unknown[] = []
  const applied: unknown[] = []
  const rereads: (AbortSignal | undefined)[] = []
  const held: { patch?: Promise<void>; read?: Promise<void> } = {}
  const update: typeof docsApi.updateWorkspaceDocument = async (_org, _id, etag, patch) => {
    received.push(patch)
    await held.patch
    if (etag !== `"a${revision}"`)
      throw new ApiProblem({ type: null, status: 412, title: 'Precondition Failed' })
    revision += 1
    page = { ...page, ...(patch as Partial<CoreWorkspaceDocument>) }
    applied.push(patch)
    return { document: page, etag: `"a${revision}"` }
  }
  const get: typeof docsApi.getWorkspaceDocument = async (_org, _id, signal) => {
    rereads.push(signal)
    await held.read
    return { document: page, etag: `"a${revision}"` }
  }
  metadata.mockImplementation((org, id, etag, body, io) =>
    realUpdateMetadata(org, id, etag, body, { ...io, update, get })
  )
  return { held, received, applied, rereads, update, get, page: () => page }
}

async function passDebounce(): Promise<void> {
  await act(async () => {
    await vi.advanceTimersByTimeAsync(400)
  })
}

it('never lets an older title refused with 412 overwrite the newer title queued behind it', async () => {
  const { metadata } = await openWorkspace()
  const server = serveStalePageA(metadata)
  const firstPatch = deferred<void>()
  server.held.patch = firstPatch.promise
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

  typeTitle('Title A')
  await passDebounce()
  typeTitle('Title B')
  await passDebounce()
  // One metadata write per page at a time: B waits for A's answer.
  expect(server.received).toEqual([{ title: 'Title A' }])

  await act(async () => {
    firstPatch.resolve()
    await vi.advanceTimersByTimeAsync(0)
  })
  // A left once, was refused, and never again. B met the same stale tag and was retried.
  expect(server.received).toEqual([
    { title: 'Title A' },
    { title: 'Title B' },
    { title: 'Title B' },
  ])
  expect(server.applied).toEqual([{ title: 'Title B' }])
  expect(server.page().title).toBe('Title B')
  expect(screen.getByTestId('docs-page-title-input')).toHaveValue('Title B')
  expect(screen.queryByTestId('page-conflict-banner')).toBeNull()
  expect(screen.getByTestId('docs-save-state')).toHaveTextContent(
    getDocsDriveCopy('fr').saveStateSaved
  )
})

it('drops an older title replaced while its 412 retry was reading the fresh version', async () => {
  const { metadata } = await openWorkspace()
  const server = serveStalePageA(metadata)
  const read = deferred<void>()
  server.held.read = read.promise
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

  typeTitle('Title A')
  await passDebounce()
  // B is still inside its debounce window when A's re-read answers.
  typeTitle('Title B')
  await act(async () => {
    read.resolve()
    await vi.advanceTimersByTimeAsync(0)
  })
  expect(server.received).toEqual([{ title: 'Title A' }])
  expect(server.page().title).toBe(PAGE_A.title)

  await passDebounce()
  expect(server.applied).toEqual([{ title: 'Title B' }])
  expect(server.page().title).toBe('Title B')
})

it('still retries a title that only a move of the page was queued behind', async () => {
  const { metadata } = await openWorkspace()
  const server = serveStalePageA(metadata)
  const firstPatch = deferred<void>()
  server.held.patch = firstPatch.promise
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

  typeTitle('Title A')
  await passDebounce()
  fireEvent.change(screen.getByTestId('docs-parent-select'), { target: { value: PAGE_B.id } })
  await act(async () => {
    firstPatch.resolve()
    await vi.advanceTimersByTimeAsync(0)
  })

  expect(server.applied).toEqual([{ title: 'Title A' }, { parentId: PAGE_B.id }])
  expect(server.page()).toMatchObject({ title: 'Title A', parentId: PAGE_B.id })
  expect(screen.getByTestId('docs-parent-select')).toHaveValue(PAGE_B.id)
})

it('carries a title that failed to save into the write queued behind it', async () => {
  const { metadata } = await openWorkspace()
  const failing = deferred<docsApi.WorkspaceDocumentWithEtag>()
  metadata.mockReturnValueOnce(failing.promise)
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

  typeTitle('Title A')
  await passDebounce()
  fireEvent.change(screen.getByTestId('docs-parent-select'), { target: { value: PAGE_B.id } })
  await act(async () => {
    failing.reject(new TypeError('Network unavailable'))
    await vi.advanceTimersByTimeAsync(0)
  })

  expect(metadata).toHaveBeenCalledTimes(2)
  expect(metadata.mock.calls[1]?.[3]).toEqual({ title: 'Title A', parentId: PAGE_B.id })
  expect(screen.queryByTestId('docs-tree-error')).toBeNull()
})

it('sends a queued title with the body write that overtakes it, and only once', async () => {
  const { metadata, write } = await openWorkspace()
  const first = deferred<docsApi.WorkspaceDocumentWithEtag>()
  metadata.mockReturnValueOnce(first.promise)
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

  typeTitle('Title A')
  await passDebounce()
  typeTitle('Title B')
  await passDebounce()
  fireEvent.change(screen.getByLabelText(fr['console.docs.collab.mode-markdown']), {
    target: { value: '# Architecture\nMore.' },
  })
  await passDebounce()
  expect(write).toHaveBeenCalledWith('org-1', PAGE_A.id, '"a1"', {
    title: 'Title B',
    markdown: '# Architecture\nMore.',
  })
  await act(async () => {
    first.resolve({ document: PAGE_A, etag: '"a2"' })
    await vi.advanceTimersByTimeAsync(0)
  })
  expect(metadata).toHaveBeenCalledTimes(1)
})

/** Lets a held request go and everything that follows from its answer run. */
async function release(request: { resolve: (value: void) => void }): Promise<void> {
  await act(async () => {
    request.resolve()
    await vi.advanceTimersByTimeAsync(0)
  })
}

/** The surface as `openWorkspace` renders it, with the props a test changes on it. */
function surface(props: Partial<Parameters<typeof WorkspaceCollaborativeDocs>[0]> = {}) {
  return (
    <WorkspaceCollaborativeDocs
      organisationId="org-1"
      currentUser={{ id: 'u-1', name: 'Alex' }}
      initialSurface="markdown"
      webSocketFactory={neverOpens}
      {...props}
    />
  )
}

it.each(['patch', 'read'] as const)(
  'never lets a surface that is gone overwrite a newer title when its %s was in flight',
  async (stage) => {
    const { view, metadata } = await openWorkspace()
    const server = serveStalePageA(metadata)
    const request = deferred<void>()
    server.held[stage] = request.promise
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

    typeTitle('Old')
    await passDebounce()
    expect(server.received).toEqual([{ title: 'Old' }])
    expect(server.rereads).toHaveLength(stage === 'read' ? 1 : 0)
    view.unmount()

    // The page is opened again, and renamed, before the first surface's request is answered.
    delete server.held[stage]
    vi.mocked(docsApi.getWorkspaceDocument).mockImplementation(server.get)
    render(surface())
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0)
    })
    typeTitle('New')
    await passDebounce()
    expect(server.applied).toEqual([{ title: 'New' }])

    await release(request)
    expect(server.received).toEqual([{ title: 'Old' }, { title: 'New' }])
    expect(server.page().title).toBe('New')
  }
)

it('gives up a 412 retry when another page is opened during its re-read, and keeps the title', async () => {
  const { metadata } = await openWorkspace()
  const server = serveStalePageA(metadata)
  const read = deferred<void>()
  server.held.read = read.promise
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

  typeTitle('Title A')
  await passDebounce()
  expect(server.rereads.map((signal) => signal?.aborted)).toEqual([false])
  fireEvent.click(screen.getByTestId(`docs-tree-item-${PAGE_B.id}`))
  expect(server.rereads.map((signal) => signal?.aborted)).toEqual([true])
  await release(read)

  expect(server.received).toEqual([{ title: 'Title A' }])
  expect(server.page().title).toBe(PAGE_A.title)
  // Page B has nothing to report. Page A does: its title is still unsaved, and still there.
  expect(screen.queryByTestId('page-conflict-banner')).toBeNull()
  fireEvent.click(screen.getByTestId(`docs-tree-item-${PAGE_A.id}`))
  expect(screen.getByTestId('page-conflict-banner')).toHaveAttribute(
    'data-conflict-kind',
    'version-conflict'
  )
  expect(screen.getByTestId('docs-page-title-input')).toHaveValue('Title A')
})

it.each(['stays on the other page', 'comes back at once'] as const)(
  'never lets a title typed before a page switch overwrite a newer one when its member %s',
  async (then) => {
    const { metadata } = await openWorkspace()
    const server = serveStalePageA(metadata)
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

    typeTitle('Old')
    fireEvent.click(screen.getByTestId(`docs-tree-item-${PAGE_B.id}`))
    if (then === 'comes back at once')
      fireEvent.click(screen.getByTestId(`docs-tree-item-${PAGE_A.id}`))
    // Nothing has left yet: the rename is still inside its debounce window.
    expect(metadata).not.toHaveBeenCalled()
    await server.update('org-1', PAGE_A.id, '"a2"', { title: 'New' })
    await passDebounce()

    // The rename still left, once, under the version it was typed on.
    expect(server.received).toEqual([{ title: 'New' }, { title: 'Old' }])
    expect(server.applied).toEqual([{ title: 'New' }])
    expect(server.rereads).toEqual([])
    expect(server.page().title).toBe('New')

    // It is not lost either: its page holds it, in conflict.
    if (then === 'stays on the other page') {
      expect(screen.queryByTestId('page-conflict-banner')).toBeNull()
      fireEvent.click(screen.getByTestId(`docs-tree-item-${PAGE_A.id}`))
    }
    expect(screen.getByTestId('page-conflict-banner')).toHaveAttribute(
      'data-conflict-kind',
      'version-conflict'
    )
    expect(screen.getByTestId('docs-page-title-input')).toHaveValue('Old')
    expect(screen.getByTestId('docs-save-state')).toHaveTextContent(
      getDocsDriveCopy('fr').saveStateUnsaved
    )
  }
)

it('never retries a title that was still queued behind another write when its page was left', async () => {
  const { metadata } = await openWorkspace()
  const server = serveStalePageA(metadata)
  const first = deferred<docsApi.WorkspaceDocumentWithEtag>()
  metadata.mockReturnValueOnce(first.promise)
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

  typeTitle('Older')
  await passDebounce()
  typeTitle('Old')
  await passDebounce()
  fireEvent.click(screen.getByTestId(`docs-tree-item-${PAGE_B.id}`))
  await server.update('org-1', PAGE_A.id, '"a2"', { title: 'New' })
  await act(async () => {
    first.resolve({ document: PAGE_A, etag: '"a1"' })
    await vi.advanceTimersByTimeAsync(0)
  })

  expect(server.received).toEqual([{ title: 'New' }, { title: 'Old' }])
  expect(server.rereads).toEqual([])
  expect(server.page().title).toBe('New')
})

it('still retries a title typed after its page was left and opened again', async () => {
  const { metadata } = await openWorkspace()
  const server = serveStalePageA(metadata)
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

  typeTitle('Before')
  fireEvent.click(screen.getByTestId(`docs-tree-item-${PAGE_B.id}`))
  fireEvent.click(screen.getByTestId(`docs-tree-item-${PAGE_A.id}`))
  typeTitle('After')
  await passDebounce()

  expect(server.applied).toEqual([{ title: 'After' }])
  expect(screen.queryByTestId('page-conflict-banner')).toBeNull()
})

it.each(['drive', 'attachments'] as const)(
  'never lets a debounced rename overwrite a newer title after leaving the editor for %s',
  async (destination) => {
    const { metadata } = await openWorkspace()
    const server = serveStalePageA(metadata)
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

    typeTitle('Old')
    if (destination === 'drive') fireEvent.click(screen.getByTestId('docs-surface-drive'))
    else
      fireEvent.click(
        screen.getByRole('button', { name: getDocsDriveCopy('fr').attachmentsFolder })
      )
    expect(metadata).not.toHaveBeenCalled()
    await server.update('org-1', PAGE_A.id, '"a2"', { title: 'New' })
    await passDebounce()

    expect(server.received).toEqual([{ title: 'New' }, { title: 'Old' }])
    expect(server.applied).toEqual([{ title: 'New' }])
    expect(server.rereads).toEqual([])
    expect(server.page().title).toBe('New')

    fireEvent.click(screen.getByTestId(`docs-tree-item-${PAGE_A.id}`))
    expect(screen.getByTestId('page-conflict-banner')).toHaveAttribute(
      'data-conflict-kind',
      'version-conflict'
    )
    expect(screen.getByTestId('docs-page-title-input')).toHaveValue('Old')
  }
)

it('gives up an in-flight move 412 retry when leaving the editor for channel attachments', async () => {
  const { metadata } = await openWorkspace()
  const server = serveStalePageA(metadata)
  const read = deferred<void>()
  server.held.read = read.promise
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

  fireEvent.change(screen.getByTestId('docs-parent-select'), { target: { value: PAGE_B.id } })
  await passDebounce()
  expect(server.rereads.map((signal) => signal?.aborted)).toEqual([false])

  fireEvent.click(screen.getByRole('button', { name: getDocsDriveCopy('fr').attachmentsFolder }))
  expect(server.rereads.map((signal) => signal?.aborted)).toEqual([true])
  await release(read)

  expect(server.received).toEqual([{ parentId: PAGE_B.id }])
  expect(server.page().parentId).toBeNull()
})

it('gives up a 412 retry when the workspace changes during its re-read', async () => {
  const { view, metadata } = await openWorkspace()
  const server = serveStalePageA(metadata)
  const read = deferred<void>()
  server.held.read = read.promise
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

  typeTitle('Title A')
  await passDebounce()
  view.rerender(surface({ organisationId: 'org-2' }))
  await release(read)

  expect(server.received).toEqual([{ title: 'Title A' }])
  expect(server.page().title).toBe(PAGE_A.title)
})

it.each([
  { stage: 'patch', queued: false },
  { stage: 'read', queued: false },
  { stage: 'patch', queued: true },
] as const)(
  'sends no title once the page is confidential-unavailable ($stage in flight, queued: $queued)',
  async ({ stage, queued }) => {
    const { view, metadata } = await openWorkspace()
    const server = serveStalePageA(metadata)
    const request = deferred<void>()
    server.held[stage] = request.promise
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

    typeTitle('Title A')
    await passDebounce()
    if (queued) {
      typeTitle('Title B')
      await passDebounce()
    }
    view.rerender(surface({ roomBoundary: 'confidential-unavailable' }))
    await release(request)
    await passDebounce()

    expect(server.received).toEqual([{ title: 'Title A' }])
    expect(server.applied).toEqual([])
  }
)

/** Sends a rename that stays in flight, then a body write that leaves without it. */
async function sendBodyDuringRename(write: Awaited<ReturnType<typeof openWorkspace>>['write']) {
  typeTitle('Title A')
  await passDebounce()
  fireEvent.change(screen.getByLabelText(fr['console.docs.collab.mode-markdown']), {
    target: { value: '# Architecture\nMore.' },
  })
  await passDebounce()
  expect(write).toHaveBeenCalledTimes(1)
  expect(write.mock.calls[0]?.[3]).toEqual({ markdown: '# Architecture\nMore.' })
}

it.each([
  { refusal: 'network', answersFirst: 'body' },
  { refusal: 'network', answersFirst: 'rename' },
  { refusal: '412', answersFirst: 'body' },
  { refusal: '412', answersFirst: 'rename' },
] as const)(
  'reports a rename that fails ($refusal) around a saved body-only write, $answersFirst first',
  async ({ refusal, answersFirst }) => {
    const { metadata, write } = await openWorkspace()
    const rename = deferred<docsApi.WorkspaceDocumentWithEtag>()
    const body = deferred<docsApi.WorkspaceDocumentWithEtag>()
    metadata.mockReturnValueOnce(rename.promise)
    write.mockReturnValueOnce(body.promise)
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    await sendBodyDuringRename(write)

    const answers = [
      () => body.resolve({ document: PAGE_A, etag: '"a2"' }),
      () =>
        rename.reject(
          refusal === '412'
            ? new ApiProblem({ type: null, status: 412, title: 'Precondition Failed' })
            : new TypeError('Network unavailable')
        ),
    ]
    for (const answer of answersFirst === 'body' ? answers : answers.reverse())
      await act(async () => {
        answer()
        await vi.advanceTimersByTimeAsync(0)
      })

    if (refusal === '412')
      expect(screen.getByTestId('page-conflict-banner')).toHaveAttribute(
        'data-conflict-kind',
        'version-conflict'
      )
    else
      expect(screen.getByTestId('docs-tree-error')).toHaveTextContent(
        fr['console.docs.collab.error-save']
      )
    // The title is still the member's draft: reading the page again does not replace it.
    await act(async () => {
      fireEvent.click(screen.getByTestId(`docs-tree-item-${PAGE_A.id}`))
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(screen.getByTestId('docs-page-title-input')).toHaveValue('Title A')
  }
)

const BODY_DRAFT = '# Architecture\nMore.'

function typeBody(value: string): void {
  fireEvent.change(screen.getByLabelText(fr['console.docs.collab.mode-markdown']), {
    target: { value },
  })
}

function expectUnsavedBody(refusal: '412' | 'network'): void {
  const copy = getDocsDriveCopy('fr')
  if (refusal === '412')
    expect(screen.getByTestId('page-conflict-banner')).toHaveAttribute(
      'data-conflict-kind',
      'version-conflict'
    )
  else
    expect(screen.getByTestId('docs-tree-error')).toHaveTextContent(
      fr['console.docs.collab.error-save']
    )
  expect(screen.getByTestId('docs-save-state')).toHaveTextContent(copy.saveStateUnsaved)
  expect(screen.getByTestId('docs-save-state')).not.toHaveTextContent(copy.saveStateSaved)
  expect(screen.getByLabelText(fr['console.docs.collab.mode-markdown'])).toHaveValue(BODY_DRAFT)
}

it.each([
  { refusal: '412', change: 'rename', answersFirst: 'metadata' },
  { refusal: '412', change: 'rename', answersFirst: 'body' },
  { refusal: '412', change: 'move', answersFirst: 'metadata' },
  { refusal: '412', change: 'move', answersFirst: 'body' },
  { refusal: 'network', change: 'rename', answersFirst: 'metadata' },
  { refusal: 'network', change: 'rename', answersFirst: 'body' },
] as const)(
  'reports a body that fails ($refusal) around a saved $change that left after it, $answersFirst first',
  async ({ refusal, change, answersFirst }) => {
    const copy = getDocsDriveCopy('fr')
    const { metadata, write } = await openWorkspace()
    const body = deferred<docsApi.WorkspaceDocumentWithEtag>()
    const newer = deferred<docsApi.WorkspaceDocumentWithEtag>()
    write.mockReturnValueOnce(body.promise)
    metadata.mockReturnValueOnce(newer.promise)
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

    typeBody(BODY_DRAFT)
    await passDebounce()
    if (change === 'rename') typeTitle('Title A')
    else
      fireEvent.change(screen.getByTestId('docs-parent-select'), { target: { value: PAGE_B.id } })
    await passDebounce()
    expect(write).toHaveBeenCalledTimes(1)
    expect(metadata).toHaveBeenCalledTimes(1)

    const answers = [
      () => newer.resolve({ document: { ...PAGE_A, parentId: PAGE_B.id }, etag: '"a2"' }),
      () =>
        body.reject(
          refusal === '412'
            ? new ApiProblem({ type: null, status: 412, title: 'Precondition Failed' })
            : new TypeError('Network unavailable')
        ),
    ]
    for (const answer of answersFirst === 'metadata' ? answers : answers.reverse()) {
      // Until both have answered, nothing claims the page is saved.
      expect(screen.getByTestId('docs-save-state')).toHaveTextContent(copy.saveStateSaving)
      await act(async () => {
        answer()
        await vi.advanceTimersByTimeAsync(0)
      })
    }
    expectUnsavedBody(refusal)

    // The Markdown is still the member's draft: reading the page again does not replace it.
    await act(async () => {
      fireEvent.click(screen.getByTestId(`docs-tree-item-${PAGE_A.id}`))
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(screen.getByLabelText(fr['console.docs.collab.mode-markdown'])).toHaveValue(BODY_DRAFT)
    expect(screen.getByTestId('docs-save-state')).toHaveTextContent(copy.saveStateUnsaved)
  }
)

it('keeps reporting a body that failed when a later rename is saved, until a body is', async () => {
  const { metadata, write } = await openWorkspace()
  write.mockRejectedValueOnce(new TypeError('Network unavailable'))
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })

  typeBody(BODY_DRAFT)
  await passDebounce()
  expectUnsavedBody('network')
  typeTitle('Title A')
  await passDebounce()
  expect(metadata).toHaveBeenCalledTimes(1)
  expectUnsavedBody('network')

  typeBody(`${BODY_DRAFT} Again.`)
  await passDebounce()
  expect(write).toHaveBeenCalledTimes(2)
  expect(screen.getByTestId('docs-save-state')).toHaveTextContent(
    getDocsDriveCopy('fr').saveStateSaved
  )
})

it('saves a rename a concurrent body write made stale, and the next body on top of both', async () => {
  const { metadata, write } = await openWorkspace()
  const server = serveStalePageA(metadata, 1)
  write.mockImplementation(server.update)
  const rename = deferred<void>()
  server.held.patch = rename.promise
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
  typeTitle('Title A')
  await passDebounce()
  delete server.held.patch
  fireEvent.change(screen.getByLabelText(fr['console.docs.collab.mode-markdown']), {
    target: { value: '# Architecture\nMore.' },
  })
  await passDebounce()
  await release(rename)
  expect(server.page()).toMatchObject({ title: 'Title A', markdown: '# Architecture\nMore.' })

  fireEvent.change(screen.getByLabelText(fr['console.docs.collab.mode-markdown']), {
    target: { value: '# Architecture\nMore still.' },
  })
  await passDebounce()
  expect(server.page()).toMatchObject({ title: 'Title A', markdown: '# Architecture\nMore still.' })
  expect(screen.queryByTestId('page-conflict-banner')).toBeNull()
})

function createMockYjsRelay(initialDoc: JSONContent) {
  const schema = getSchema([
    StarterKit.configure({
      dropcursor: false,
      heading: { levels: [1, 2, 3] },
      link: { openOnClick: false },
    }),
    CspSafeTaskList,
    CspSafeTaskItem,
    CalloutBlockNode,
    DocTableNode,
    DocTableRowNode,
    DocTableHeaderNode,
    DocTableCellNode,
    DiagramBlockNode,
    WikilinkNode,
  ])
  const serverDoc = new Y.Doc()
  prosemirrorJSONToYXmlFragment(schema, initialDoc, serverDoc.getXmlFragment('content'))
  const sockets = new Set<WebSocketLike & { readyState: number }>()

  serverDoc.on('update', (update: Uint8Array, origin: unknown) => {
    if (origin === 'client') return
    const encoder = encoding.createEncoder()
    encoding.writeVarUint(encoder, MSG_SYNC)
    syncProtocol.writeUpdate(encoder, update)
    const frame = encoding.toUint8Array(encoder)
    for (const sock of sockets) {
      if (sock.readyState === 1) {
        sock.onmessage?.(new MessageEvent('message', { data: frame }))
      }
    }
  })

  const webSocketFactory = (): WebSocketLike => {
    let authed = false
    const sock: WebSocketLike & { readyState: number } = {
      binaryType: 'arraybuffer',
      readyState: 0,
      onopen: null,
      onmessage: null,
      onclose: null,
      onerror: null,
      send(data: string | Uint8Array) {
        if (typeof data === 'string') {
          const parsed = JSON.parse(data) as { type?: string }
          if (parsed.type === 'auth') authed = true
          return
        }
        if (!authed) return
        const decoder = decoding.createDecoder(data)
        const messageType = decoding.readVarUint(decoder)
        if (messageType !== MSG_SYNC) return
        const encoder = encoding.createEncoder()
        encoding.writeVarUint(encoder, MSG_SYNC)
        syncProtocol.readSyncMessage(decoder, encoder, serverDoc, 'client')
        if (encoding.length(encoder) > 1) {
          const reply = encoding.toUint8Array(encoder)
          queueMicrotask(() => {
            if (sock.readyState === 1) {
              sock.onmessage?.(new MessageEvent('message', { data: reply }))
            }
          })
        }
      },
      close() {
        sock.readyState = 3
        sockets.delete(sock)
      },
    }
    sockets.add(sock)
    queueMicrotask(() => {
      sock.readyState = 1
      sock.onopen?.(new Event('open'))
    })
    return sock
  }

  const readServerJson = () =>
    yXmlFragmentToProsemirrorJSON(serverDoc.getXmlFragment('content')) as JSONContent

  const replaceServerMarkdownFromPeer = (markdown: string) => {
    serverDoc.transact(() => {
      prosemirrorJSONToYXmlFragment(
        schema,
        markdownToTiptapDoc(markdown),
        serverDoc.getXmlFragment('content')
      )
    }, 'peer')
  }

  return { serverDoc, webSocketFactory, readServerJson, replaceServerMarkdownFromPeer }
}

it('keeps the Markdown tab explicitly read-only with localized fr/en banner under a live Yjs session, reflecting peer updates without corrupting rich marks', async () => {
  await i18n.changeLanguage('fr')
  const user = userEvent.setup()
  const richInitialDoc: JSONContent = {
    type: 'doc',
    content: [
      {
        type: 'heading',
        attrs: { level: 1 },
        content: [{ type: 'text', text: 'Architecture' }],
      },
      {
        type: 'paragraph',
        content: [
          { type: 'text', text: 'Underlined', marks: [{ type: 'underline' }] },
          { type: 'text', text: ' and ' },
          {
            type: 'text',
            text: 'Both',
            marks: [{ type: 'bold' }, { type: 'italic' }],
          },
        ],
      },
    ],
  }
  const relay = createMockYjsRelay(richInitialDoc)
  const beforeJson = relay.readServerJson()

  vi.spyOn(docsApi, 'listWorkspaceDocuments').mockResolvedValue([PAGE_A])
  vi.spyOn(docsApi, 'getWorkspaceDocument').mockResolvedValue({
    document: PAGE_A,
    etag: '"a1"',
  })
  vi.spyOn(docsApi, 'listWorkspaceDocumentBacklinks').mockResolvedValue([])
  vi.spyOn(docsApi, 'createWorkspaceDocumentCollabSession').mockResolvedValue({
    wsUrl: 'wss://core.fixture.test/documents/collab',
    token: 'ticket-1',
    expiresAt: '2026-01-01T01:00:00Z',
    role: 'editor',
  })
  const write = vi.spyOn(docsApi, 'updateWorkspaceDocument')

  try {
    render(
      <WorkspaceCollaborativeDocs
        organisationId="org-1"
        currentUser={{ id: 'u-1', name: 'Alex' }}
        initialSurface="blocks"
        webSocketFactory={relay.webSocketFactory}
      />
    )

    await waitFor(() =>
      expect(screen.getByTestId('docs-collab-status-pill')).toHaveTextContent(
        fr['console.docs.collab.status-synced']
      )
    )
    await waitFor(() =>
      expect(screen.getByTestId('docs-collab-prosemirror')).toHaveTextContent('Underlined and Both')
    )

    await user.click(screen.getByTestId('docs-surface-markdown'))
    const textarea = screen.getByLabelText(
      fr['console.docs.collab.mode-markdown']
    ) as HTMLTextAreaElement
    expect(textarea).toHaveAttribute('readonly')
    expect(textarea).toHaveAttribute('aria-readonly', 'true')
    expect(screen.getByTestId('docs-readonly-banner')).toHaveTextContent(
      'Aperçu Markdown en lecture seule'
    )

    await act(async () => {
      await i18n.changeLanguage('en')
    })
    expect(screen.getByTestId('docs-readonly-banner')).toHaveTextContent(
      'Read-only Markdown preview: live collaborative rich-text sync owns this page’s body.'
    )
    await act(async () => {
      await i18n.changeLanguage('fr')
    })

    // Attempted raw Markdown change is ignored so rich Yjs marks (underline + bold/italic) stay intact.
    fireEvent.change(textarea, {
      target: { value: '# Architecture\n\nAttempted overwrite' },
    })
    expect(textarea.value).not.toContain('Attempted overwrite')
    expect(relay.readServerJson()).toEqual(beforeJson)
    expect(write).not.toHaveBeenCalled()

    await user.click(screen.getByTestId('docs-surface-blocks'))
    const prosemirror = await screen.findByTestId('docs-collab-prosemirror')
    expect(prosemirror.querySelector('u')?.textContent).toBe('Underlined')
    expect(prosemirror.querySelector('strong em, em strong')?.textContent).toBe('Both')
    expect(relay.readServerJson()).toEqual(beforeJson)

    // Live Yjs updates from collaborators still update the read-only Markdown preview.
    await user.click(screen.getByTestId('docs-surface-markdown'))
    await act(async () => {
      relay.replaceServerMarkdownFromPeer('# Architecture\n\nLive peer update')
    })
    await waitFor(() =>
      expect(
        (screen.getByLabelText(fr['console.docs.collab.mode-markdown']) as HTMLTextAreaElement)
          .value
      ).toContain('Live peer update')
    )
  } finally {
    relay.serverDoc.destroy()
  }
})

it('marks the Markdown surface read-only while a remote Yjs session has not yet synchronized', async () => {
  await i18n.changeLanguage('fr')
  const copy = getDocsDriveCopy('fr')
  vi.spyOn(docsApi, 'listWorkspaceDocuments').mockResolvedValue([PAGE_A])
  vi.spyOn(docsApi, 'getWorkspaceDocument').mockResolvedValue({
    document: PAGE_A,
    etag: '"a1"',
  })
  vi.spyOn(docsApi, 'listWorkspaceDocumentBacklinks').mockResolvedValue([])
  vi.spyOn(docsApi, 'createWorkspaceDocumentCollabSession').mockResolvedValue({
    wsUrl: 'wss://core.fixture.test/documents/collab',
    token: 'ticket-1',
    expiresAt: '2026-01-01T01:00:00Z',
    role: 'editor',
  })

  const updateSpy = vi.spyOn(docsApi, 'updateWorkspaceDocument')
  // React.Profiler onRender runs synchronously during commit, BEFORE passive useEffect attaches Yjs.
  const readOnlyAtCommits: boolean[] = []
  try {
    render(
      <Profiler
        id="docs-readonly-commit-probe"
        onRender={() => {
          const node = document.querySelector(
            `textarea[aria-label="${fr['console.docs.collab.mode-markdown']}"]`
          ) as HTMLTextAreaElement | null
          if (node) readOnlyAtCommits.push(node.readOnly)
        }}
      >
        <WorkspaceCollaborativeDocs
          organisationId="org-1"
          currentUser={{ id: 'u-1', name: 'Alex' }}
          initialSurface="markdown"
          webSocketFactory={neverOpens}
        />
      </Profiler>
    )

    const textarea = (await screen.findByLabelText(
      fr['console.docs.collab.mode-markdown']
    )) as HTMLTextAreaElement
    expect(readOnlyAtCommits.length).toBeGreaterThan(0)
    expect(readOnlyAtCommits.every(Boolean)).toBe(true)
    expect(textarea).toHaveAttribute('readonly')
    expect(screen.getByTestId('docs-readonly-banner')).toBeInTheDocument()
    expect(screen.getByTestId('docs-save-state')).not.toHaveTextContent(copy.saveStateSaved)

    // Attempting to edit while unsynchronized must not mutate the document or schedule a debounced REST write.
    const initialValue = textarea.value
    vi.useFakeTimers()
    try {
      fireEvent.change(textarea, { target: { value: `${initialValue}\nUnsynced write attempt` } })
      expect(textarea.value).toBe(initialValue)
      await vi.advanceTimersByTimeAsync(2_500)
      expect(updateSpy).not.toHaveBeenCalled()
    } finally {
      vi.useRealTimers()
    }
  } finally {
    updateSpy.mockRestore()
  }
})

it('never projects the preceding synced page into a newly selected base', async () => {
  const { DOCUMENT_KIND_MARKERS } = await import('./driveKinds')
  const relay = createMockYjsRelay(markdownToTiptapDoc('# Page A secret body'))
  const base = { ...PAGE_B, markdown: DOCUMENT_KIND_MARKERS.base + '\n\n# Base B' }
  const loaded = vi.fn()
  vi.spyOn(docsApi, 'listWorkspaceDocuments').mockResolvedValue([PAGE_A, base])
  vi.spyOn(docsApi, 'getWorkspaceDocument').mockImplementation(async (_org, id) => ({
    document: id === PAGE_A.id ? PAGE_A : base,
    etag: '"v1"',
  }))
  vi.spyOn(docsApi, 'listWorkspaceDocumentBacklinks').mockResolvedValue([])
  vi.spyOn(docsApi, 'createWorkspaceDocumentCollabSession').mockImplementation(async (_org, id) => {
    if (id !== PAGE_A.id) throw new Error('Unavailable')
    return {
      wsUrl: 'wss://core.fixture.test/documents/collab',
      token: 'ticket',
      expiresAt: '2026-01-01T01:00:00Z',
      role: 'editor',
    }
  })
  try {
    const props = {
      organisationId: 'org-1',
      initialSurface: 'blocks' as const,
      webSocketFactory: relay.webSocketFactory,
      onDocumentsLoaded: loaded,
    }
    const view = render(<WorkspaceCollaborativeDocs {...props} activeDocumentId={PAGE_A.id} />)
    await waitFor(() =>
      expect(screen.getByTestId('docs-collab-status-pill')).toHaveTextContent(
        fr['console.docs.collab.status-synced']
      )
    )
    const beforeSwitch = relay.readServerJson()
    view.rerender(<WorkspaceCollaborativeDocs {...props} activeDocumentId={base.id} />)
    await screen.findByTestId('docs-collection-view')
    expect(
      loaded.mock.calls
        .flatMap(([docs]) => docs.filter((doc: CoreWorkspaceDocument) => doc.id === base.id))
        .every((doc: CoreWorkspaceDocument) => doc.markdown === base.markdown)
    ).toBe(true)
    expect(relay.readServerJson()).toEqual(beforeSwitch)
    view.unmount()
  } finally {
    relay.serverDoc.destroy()
  }
})
