import { useRef, useState, type DragEvent, type KeyboardEvent, type ReactNode } from 'react'
import { cx } from '@/ui/cx'
import { KoderaIcon } from '@/ui/icons/KoderaIcons'
import { TOUCH_TARGET } from '@/ui/touchTarget'
import {
  canReparentDocument,
  parentTreeNodeOf,
  visibleDocumentTree,
  type DocumentTreeNode,
  type PageTreeItem,
} from './pageTree'

const TREE_INDENT_BY_DEPTH: Readonly<Record<number, string>> = {
  1: 'pl-1',
  2: 'pl-3',
  3: 'pl-5',
  4: 'pl-8',
  5: 'pl-10',
  6: 'pl-12',
}

function treeIndentClass(depth: number): string {
  return TREE_INDENT_BY_DEPTH[Math.min(6, Math.max(1, depth))] ?? 'pl-12'
}

export interface DocumentPageTreeProps<T extends PageTreeItem> {
  readonly label: string
  readonly treeNodes: readonly DocumentTreeNode<T>[]
  readonly docs: readonly T[]
  readonly activeId: string | undefined
  readonly canEdit: boolean
  readonly expandLabel: (title: string) => string
  readonly collapseLabel: (title: string) => string
  readonly rootDropLabel?: string | undefined
  readonly renderIcon?: ((doc: T) => ReactNode) | undefined
  readonly onSelect: (doc: T) => void
  readonly onReparent?: ((documentId: string, nextParentId: string | null) => void) | undefined
}

export function DocumentPageTree<T extends PageTreeItem>({
  label,
  treeNodes,
  docs,
  activeId,
  canEdit,
  expandLabel,
  collapseLabel,
  rootDropLabel,
  renderIcon,
  onSelect,
  onReparent,
}: DocumentPageTreeProps<T>) {
  const [collapsedIds, setCollapsedIds] = useState<ReadonlySet<string>>(() => new Set())
  const [focusedId, setFocusedId] = useState<string | null>(null)
  const [draggedId, setDraggedId] = useState<string | null>(null)
  const [dropTargetId, setDropTargetId] = useState<string | 'root' | null>(null)
  const itemRefs = useRef(new Map<string, HTMLDivElement>())

  const visibleNodes = visibleDocumentTree(treeNodes, collapsedIds)
  const effectiveFocusId =
    visibleNodes.find((n) => n.doc.id === focusedId)?.doc.id ??
    visibleNodes.find((n) => n.doc.id === activeId)?.doc.id ??
    visibleNodes[0]?.doc.id

  const toggleCollapse = (id: string) => {
    setCollapsedIds((prev) => {
      const next = new Set(prev)
      if (next.has(id)) next.delete(id)
      else next.add(id)
      return next
    })
  }

  const moveFocus = (nextId: string | undefined) => {
    if (!nextId) return
    setFocusedId(nextId)
    itemRefs.current.get(nextId)?.focus()
  }

  const handleKeyDown = (event: KeyboardEvent<HTMLDivElement>, node: DocumentTreeNode<T>) => {
    if (
      !['Enter', ' ', 'ArrowDown', 'ArrowUp', 'ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(
        event.key
      )
    )
      return
    event.stopPropagation()
    if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault()
      onSelect(node.doc)
      return
    }
    const index = visibleNodes.findIndex((entry) => entry.doc.id === node.doc.id)
    if (index < 0) return

    if (event.key === 'ArrowDown') {
      event.preventDefault()
      moveFocus(visibleNodes[index + 1]?.doc.id)
      return
    }
    if (event.key === 'ArrowUp') {
      event.preventDefault()
      moveFocus(visibleNodes[index - 1]?.doc.id)
      return
    }
    if (event.key === 'Home') {
      event.preventDefault()
      moveFocus(visibleNodes[0]?.doc.id)
      return
    }
    if (event.key === 'End') {
      event.preventDefault()
      moveFocus(visibleNodes.at(-1)?.doc.id)
      return
    }
    if (event.key === 'ArrowRight' && node.hasChildren) {
      event.preventDefault()
      if (collapsedIds.has(node.doc.id)) {
        toggleCollapse(node.doc.id)
      } else {
        const nextNode = visibleNodes[index + 1]
        if (nextNode && nextNode.depth > node.depth) moveFocus(nextNode.doc.id)
      }
      return
    }
    if (event.key === 'ArrowLeft') {
      event.preventDefault()
      if (node.hasChildren && !collapsedIds.has(node.doc.id)) {
        toggleCollapse(node.doc.id)
        return
      }
      const parent = parentTreeNodeOf(treeNodes, node.doc.id)
      if (parent) moveFocus(parent.doc.id)
    }
  }

  const mayDropUnder = (sourceId: string | null, nextParentId: string | null): boolean => {
    if (!canEdit || !onReparent || !sourceId) return false
    if (sourceId === nextParentId) return false
    return canReparentDocument(docs, sourceId, nextParentId).ok
  }

  const handleDropOnTarget = (event: DragEvent<HTMLElement>, nextParentId: string | null) => {
    event.stopPropagation()
    event.preventDefault()
    const transferred = event.dataTransfer?.getData('text/plain') || draggedId
    setDraggedId(null)
    setDropTargetId(null)
    if (!transferred || !mayDropUnder(transferred, nextParentId)) return
    if (nextParentId !== null && collapsedIds.has(nextParentId)) {
      setCollapsedIds((prev) => {
        const next = new Set(prev)
        next.delete(nextParentId)
        return next
      })
    }
    onReparent?.(transferred, nextParentId)
  }

  const renderNode = (node: DocumentTreeNode<T>): ReactNode => {
    const isSelected = node.doc.id === activeId
    const isCollapsed = collapsedIds.has(node.doc.id)
    const children = treeNodes.filter(
      (child) => parentTreeNodeOf(treeNodes, child.doc.id)?.doc.id === node.doc.id
    )
    return (
      <div
        key={node.doc.id}
        role="treeitem"
        ref={(element) => {
          if (element) itemRefs.current.set(node.doc.id, element)
          else itemRefs.current.delete(node.doc.id)
        }}
        tabIndex={node.doc.id === effectiveFocusId ? 0 : -1}
        aria-level={node.depth}
        aria-setsize={node.siblingCount}
        aria-posinset={node.siblingIndex + 1}
        aria-selected={isSelected}
        aria-expanded={children.length > 0 ? !isCollapsed : undefined}
        aria-current={isSelected ? 'page' : undefined}
        aria-label={node.doc.title}
        data-testid={`docs-tree-item-${node.doc.id}`}
        data-depth={node.depth}
        draggable={canEdit && onReparent !== undefined}
        onFocus={(event) => {
          event.stopPropagation()
          setFocusedId(node.doc.id)
        }}
        onKeyDown={(event) => handleKeyDown(event, node)}
        onClick={(event) => {
          event.stopPropagation()
          onSelect(node.doc)
        }}
        onDragStart={(event) => {
          event.stopPropagation()
          if (!canEdit || !onReparent) return
          setDraggedId(node.doc.id)
          event.dataTransfer?.setData('text/plain', node.doc.id)
          if (event.dataTransfer) event.dataTransfer.effectAllowed = 'move'
        }}
        onDragEnd={(event) => {
          event.stopPropagation()
          setDraggedId(null)
          setDropTargetId(null)
        }}
        onDragOver={(event) => {
          event.stopPropagation()
          const candidate = draggedId || event.dataTransfer?.getData('text/plain') || null
          if (!mayDropUnder(candidate, node.doc.id)) return
          event.preventDefault()
          setDropTargetId(node.doc.id)
        }}
        onDragLeave={(event) => {
          event.stopPropagation()
          if (dropTargetId === node.doc.id) setDropTargetId(null)
        }}
        onDrop={(event) => handleDropOnTarget(event, node.doc.id)}
        className="rounded-md focus-visible:ring focus-visible:outline-hidden"
      >
        <div
          className={cx(
            'flex min-h-8 items-center gap-1 rounded-md py-1 text-xs transition-colors',
            TOUCH_TARGET,
            treeIndentClass(node.depth),
            dropTargetId === node.doc.id ? 'bg-c-accent-soft ring-1 ring-c-accent-ink' : '',
            isSelected
              ? 'bg-c-accent-soft font-semibold text-c-accent-ink'
              : 'font-medium text-c-ink hover:bg-c-muted'
          )}
        >
          {children.length > 0 ? (
            <span
              aria-hidden="true"
              title={isCollapsed ? expandLabel(node.doc.title) : collapseLabel(node.doc.title)}
              data-testid={`docs-tree-toggle-${node.doc.id}`}
              onClick={(event) => {
                event.stopPropagation()
                toggleCollapse(node.doc.id)
              }}
              className={cx(
                'inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-sm text-c-ink-3 hover:bg-c-muted hover:text-c-ink',
                TOUCH_TARGET
              )}
            >
              <svg
                aria-hidden="true"
                viewBox="0 0 16 16"
                className={cx(
                  'h-3 w-3 transition-transform duration-fast motion-reduce:transition-none',
                  isCollapsed ? '' : 'rotate-90'
                )}
                fill="none"
                stroke="currentColor"
                strokeWidth="1.8"
              >
                <path strokeLinecap="round" strokeLinejoin="round" d="m6 4 4 4-4 4" />
              </svg>
            </span>
          ) : (
            <span aria-hidden="true" className="h-8 w-4 shrink-0" />
          )}
          {renderIcon ? renderIcon(node.doc) : <KoderaIcon name="docs" />}
          <span className="min-w-0 flex-1 truncate">{node.doc.title}</span>
          {node.depth > 1 ? (
            <span className="shrink-0 pr-2 font-mono text-xs text-c-ink-3">L{node.depth}</span>
          ) : null}
        </div>
        {children.length > 0 && !isCollapsed ? (
          <div role="group" className="flex flex-col gap-1">
            {children.map(renderNode)}
          </div>
        ) : null}
      </div>
    )
  }

  return (
    <div className="flex min-h-0 flex-col gap-1 overflow-y-auto">
      <div role="tree" aria-label={label} className="flex flex-col gap-1">
        {treeNodes.filter((node) => node.depth === 1).map(renderNode)}
      </div>
      {canEdit && onReparent && draggedId !== null && rootDropLabel ? (
        <div
          data-testid="docs-tree-root-dropzone"
          onDragOver={(event) => {
            if (!mayDropUnder(draggedId, null)) return
            event.preventDefault()
            setDropTargetId('root')
          }}
          onDragLeave={() => {
            if (dropTargetId === 'root') setDropTargetId(null)
          }}
          onDrop={(event) => handleDropOnTarget(event, null)}
          className={cx(
            'rounded-md border border-dashed px-2 py-1 text-center text-xs transition-colors',
            dropTargetId === 'root'
              ? 'border-c-accent-ink bg-c-accent-soft text-c-accent-ink'
              : 'border-c-border-soft text-c-ink-3'
          )}
        >
          {rootDropLabel}
        </div>
      ) : null}
    </div>
  )
}
