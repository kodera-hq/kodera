import { fireEvent, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, describe, expect, it, vi } from 'vitest'
import '@/i18n'
import { defaultDocumentCommentsStore } from './documentCommentsStore'
import { DocumentPageTree } from './DocumentPageTree'
import {
  buildDocumentTree,
  parentTreeNodeOf,
  visibleDocumentTree,
  type PageTreeItem,
} from './pageTree'
import { WorkspaceCollaborativeDocs } from './WorkspaceCollaborativeDocs'

afterEach(() => {
  defaultDocumentCommentsStore.reset()
  window.localStorage.clear()
})

const TREE_DOCS: PageTreeItem[] = [
  { id: 'root-a', title: 'Architecture', parentId: null, order: 0 },
  { id: 'child-a1', title: 'Authentication', parentId: 'root-a', order: 0 },
  { id: 'grandchild-a1a', title: 'SAML Federation', parentId: 'child-a1', order: 0 },
  { id: 'root-b', title: 'Operations', parentId: null, order: 1 },
]

describe('DocumentPageTree & WorkspaceCollaborativeDocs anchored comments', () => {
  it('collapses branches, navigates with arrow keys, and reparents via drag-and-drop', async () => {
    const user = userEvent.setup()
    const onSelect = vi.fn()
    const onReparent = vi.fn()
    const treeNodes = buildDocumentTree(TREE_DOCS)

    expect(parentTreeNodeOf(treeNodes, 'grandchild-a1a')?.doc.id).toBe('child-a1')
    expect(visibleDocumentTree(treeNodes, new Set(['root-a'])).map((n) => n.doc.id)).toEqual([
      'root-a',
      'root-b',
    ])

    render(
      <DocumentPageTree
        label="Pages"
        treeNodes={treeNodes}
        docs={TREE_DOCS}
        activeId="root-a"
        canEdit
        expandLabel={(title) => `Expand ${title}`}
        collapseLabel={(title) => `Collapse ${title}`}
        rootDropLabel="Drop at root"
        onSelect={onSelect}
        onReparent={onReparent}
      />
    )

    const tree = screen.getByRole('tree', { name: 'Pages' })
    expect(tree).toBeInTheDocument()
    const rootA = screen.getByTestId('docs-tree-item-root-a')
    expect(rootA).toHaveAttribute('aria-expanded', 'true')
    expect(rootA).toHaveAttribute('aria-level', '1')
    expect(rootA).toHaveAttribute('aria-setsize', '2')
    expect(rootA).toHaveAttribute('aria-posinset', '1')
    expect(screen.getByTestId('docs-tree-item-root-b')).toHaveAttribute('aria-posinset', '2')
    expect(rootA.querySelector(':scope > [role="group"]')).toBeInTheDocument()
    expect([...tree.children].every((child) => child.getAttribute('role') === 'treeitem')).toBe(
      true
    )
    expect(screen.getByTestId('docs-tree-item-child-a1').parentElement).toHaveAttribute(
      'role',
      'group'
    )

    const globalShortcut = vi.fn()
    window.addEventListener('keydown', globalShortcut)
    try {
      fireEvent.keyDown(rootA, { key: 'i', ctrlKey: true })
      expect(globalShortcut).toHaveBeenCalledTimes(1)
    } finally {
      window.removeEventListener('keydown', globalShortcut)
    }

    // Keyboard ArrowDown moves focus to child-a1
    rootA.focus()
    await user.keyboard('{ArrowDown}')
    expect(screen.getByTestId('docs-tree-item-child-a1')).toHaveFocus()

    await user.keyboard('{ArrowRight}')
    expect(screen.getByTestId('docs-tree-item-grandchild-a1a')).toHaveFocus()
    await user.keyboard('{ArrowLeft}')
    expect(screen.getByTestId('docs-tree-item-child-a1')).toHaveFocus()
    await user.keyboard('{End}')
    expect(screen.getByTestId('docs-tree-item-root-b')).toHaveFocus()
    await user.keyboard('{Home}{Enter}')
    expect(rootA).toHaveFocus()
    expect(onSelect).toHaveBeenCalledTimes(1)
    expect(onSelect).toHaveBeenCalledWith(TREE_DOCS[0])

    // Collapse root-a and verify descendants hide
    await user.click(screen.getByTestId('docs-tree-toggle-root-a'))
    expect(screen.queryByTestId('docs-tree-item-child-a1')).toBeNull()
    expect(rootA).toHaveAttribute('aria-expanded', 'false')

    // Expand root-a via ArrowRight
    rootA.focus()
    await user.keyboard('{ArrowRight}')
    expect(screen.getByTestId('docs-tree-item-child-a1')).toBeInTheDocument()

    // Drag root-b onto root-a -> valid reparent; cycle root-a onto grandchild-a1a -> refused
    const rootBWrapper = screen.getByTestId('docs-tree-item-root-b')
    const rootAWrapper = screen.getByTestId('docs-tree-item-root-a')
    const grandchildWrapper = screen.getByTestId('docs-tree-item-grandchild-a1a')

    fireEvent.dragStart(rootBWrapper, {
      dataTransfer: { setData: vi.fn(), getData: () => 'root-b' },
    })
    fireEvent.drop(rootAWrapper, { dataTransfer: { getData: () => 'root-b' } })
    expect(onReparent).toHaveBeenCalledWith('root-b', 'root-a')
    expect(onReparent).toHaveBeenCalledTimes(1)
    fireEvent.dragStart(grandchildWrapper, { dataTransfer: { setData: vi.fn() } })
    const rootDrop = screen.getByTestId('docs-tree-root-dropzone')
    expect(tree.contains(rootDrop)).toBe(false)
    fireEvent.drop(rootDrop, { dataTransfer: { getData: () => 'grandchild-a1a' } })
    expect(onReparent).toHaveBeenLastCalledWith('grandchild-a1a', null)

    onReparent.mockClear()
    fireEvent.dragStart(rootAWrapper, {
      dataTransfer: { setData: vi.fn(), getData: () => 'root-a' },
    })
    fireEvent.drop(grandchildWrapper, { dataTransfer: { getData: () => 'root-a' } })
    expect(onReparent).not.toHaveBeenCalled()
  })

  it('opens anchored comments on the 820px paper canvas and purges them when confidential', async () => {
    const user = userEvent.setup()
    const view = render(
      <WorkspaceCollaborativeDocs
        org="org-a"
        currentUser={{ id: '@zooma:kodera.test', name: 'zôÖma' }}
        localDocuments={[
          {
            id: 'spec-1',
            parentId: null,
            title: 'Unified Docs Spec',
            markdown: '## Calm Reading\n\nCentered 820px paper canvas.',
            role: 'editor',
            updatedAt: '2026-12-02T00:00:00Z',
          },
        ]}
        activeDocumentId="spec-1"
        initialSurface="markdown"
      />
    )

    expect(screen.getByTestId('docs-paper-canvas')).toBeInTheDocument()
    await user.click(screen.getByTestId('docs-comments-toggle'))
    expect(screen.getByTestId('docs-anchored-comments-drawer')).toBeInTheDocument()

    await user.type(
      screen.getByTestId('docs-anchored-comment-input'),
      'Keep line width strictly at 820px.'
    )
    await user.click(screen.getByRole('button', { name: /Ajouter un commentaire|Add comment/i }))
    expect(screen.getByText('Keep line width strictly at 820px.')).toBeInTheDocument()
    expect(defaultDocumentCommentsStore.listUnresolved()).toHaveLength(1)

    // Switching the room boundary to confidential purges stored comments immediately
    view.rerender(
      <WorkspaceCollaborativeDocs
        org="org-a"
        currentUser={{ id: '@zooma:kodera.test', name: 'zôÖma' }}
        localDocuments={[
          {
            id: 'spec-1',
            parentId: null,
            title: 'Unified Docs Spec',
            markdown: '## Calm Reading',
            role: 'editor',
            updatedAt: '2026-12-02T00:00:00Z',
          },
        ]}
        activeDocumentId="spec-1"
        initialSurface="markdown"
        roomBoundary="confidential-unavailable"
      />
    )
    expect(defaultDocumentCommentsStore.listUnresolved()).toHaveLength(0)
  })
})

it('removes all drag affordances for viewers while retaining page navigation', async () => {
  const user = userEvent.setup()
  render(
    <WorkspaceCollaborativeDocs
      org="org-a"
      localDocuments={TREE_DOCS.map((doc) => ({
        ...doc,
        parentId: doc.parentId ?? null,
        markdown: '# Read only',
        updatedAt: '',
        role: 'viewer' as const,
      }))}
      activeDocumentId="root-a"
      initialSurface="markdown"
    />
  )
  for (const item of screen.getAllByRole('treeitem'))
    expect(item).toHaveAttribute('draggable', 'false')
  expect(screen.queryByTestId('docs-tree-root-dropzone')).toBeNull()
  screen.getByTestId('docs-tree-item-root-a').focus()
  await user.keyboard('{ArrowDown}{Enter}')
  expect(screen.getByTestId('docs-tree-item-child-a1')).toHaveFocus()
})
