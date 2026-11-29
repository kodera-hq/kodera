import { render, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import {
  DiagramSvgPreview,
  createDiagramDomNode,
  isDiagramSourceWithinBounds,
  parseDiagramSource,
} from './DiagramBlock'

describe('CSP-safe SVG diagram renderer', () => {
  it('renders flowcharts with zero <style> elements and zero inline style attributes', () => {
    const source = [
      'flowchart LR',
      '  Spec[Specification] --> Gate{Checks green?}',
      '  Gate -->|Yes| Ship(Release)',
    ].join('\n')

    const { container } = render(<DiagramSvgPreview source={source} ariaLabel="Release workflow" />)

    const svg = screen.getByRole('img', { name: 'Release workflow' })
    expect(svg.tagName.toLowerCase()).toBe('svg')
    expect(svg).toHaveTextContent('Specification')
    expect(svg).toHaveTextContent('Checks green?')
    expect(svg).toHaveTextContent('Release')
    expect(svg).toHaveTextContent('Yes')
    expect(container.querySelectorAll('style')).toHaveLength(0)
    expect(container.querySelectorAll('[style]')).toHaveLength(0)
  })

  it('renders sequence diagrams via both React and DOM builders without style attributes', () => {
    const source = [
      'sequenceDiagram',
      '  participant Web as Browser',
      '  participant Core as Core API',
      '  Web->>Core: POST collab-session',
      '  Core-->>Web: Short-lived ticket',
    ].join('\n')

    const { container } = render(<DiagramSvgPreview source={source} ariaLabel="Collab handshake" />)
    expect(screen.getByRole('img', { name: 'Collab handshake' })).toHaveTextContent(
      'POST collab-session'
    )
    expect(container.querySelectorAll('style')).toHaveLength(0)
    expect(container.querySelectorAll('[style]')).toHaveLength(0)

    const domNode = createDiagramDomNode(document, source, 'DOM handshake')
    expect(domNode.tagName.toLowerCase()).toBe('svg')
    expect(domNode.querySelectorAll('style')).toHaveLength(0)
    expect(domNode.querySelectorAll('[style]')).toHaveLength(0)
  })
})

describe('bounded diagram parsing', () => {
  it.each([10_000, 20_000, 30_000, 40_000, 50_000, 60_000])(
    'promptly rejects %i whitespace characters and near-miss arrows in both renderers',
    (length) => {
      for (const suffix of ['', '--', '- >', '-- >']) {
        const source = `flowchart TD\nA${' '.repeat(length)}${suffix}`
        const start = performance.now()
        expect(parseDiagramSource(source)).toMatchObject({ nodes: [], edges: [] })
        expect(performance.now() - start).toBeLessThan(50)
        const domStart = performance.now()
        const node = createDiagramDomNode(document, source, 'Diagram preview')
        expect(node.tagName).toBe('P')
        expect(node.textContent).toBe('Diagram preview')
        expect(node.querySelector('[style], style')).toBeNull()
        expect(node.hasAttribute('style')).toBe(false)
        expect(performance.now() - domStart).toBeLessThan(50)
        const renderStart = performance.now()
        const view = render(<DiagramSvgPreview source={source} ariaLabel="Diagram preview" />)
        expect(view.container.querySelector('[data-testid="docs-diagram-empty"]')).toBeTruthy()
        expect(view.container.querySelector('[style], style, svg')).toBeNull()
        expect(performance.now() - renderStart).toBeLessThan(50)
        view.unmount()
      }
    }
  )

  it('accepts both inclusive UTF-16 caps and rejects one extra unit', () => {
    const line = '😀'.repeat(256)
    const total = ('x'.repeat(511) + '\n').repeat(32)
    expect(isDiagramSourceWithinBounds(line)).toBe(true)
    expect(isDiagramSourceWithinBounds(line + ' ')).toBe(false)
    expect(isDiagramSourceWithinBounds(total)).toBe(true)
    expect(isDiagramSourceWithinBounds(total + '\n')).toBe(false)
  })

  it('parses whole dash runs and renders dashed and solid edges in both previews', () => {
    const source = 'flowchart LR\nA ---> B\nB---->|Yes|C\nC -> D'
    expect(parseDiagramSource(source)).toMatchObject({
      edges: [
        { from: 'A', to: 'B', dashed: true },
        { from: 'B', to: 'C', dashed: true, label: 'Yes' },
        { from: 'C', to: 'D', dashed: false },
      ],
    })
    const { container } = render(<DiagramSvgPreview source={source} ariaLabel="Flow" />)
    for (const preview of [container, createDiagramDomNode(document, source, 'Flow')]) {
      expect(preview.querySelectorAll('line[stroke-dasharray]')).toHaveLength(2)
      expect(preview.querySelectorAll('line:not([stroke-dasharray])')).toHaveLength(1)
    }
  })

  it('bounds raw lines before trimming and bounds sources composed of short lines', () => {
    for (const source of [
      `flowchart TD\n${' '.repeat(513)}A --> B`,
      `flowchart TD\n%%${'x'.repeat(513)}`,
      `sequenceDiagram\n${'A->>B: hi\n'.repeat(2000)}`,
    ]) {
      expect(parseDiagramSource(source)).toMatchObject({ nodes: [], edges: [] })
    }
    expect(parseDiagramSource(`flowchart TD\nA[${'x'.repeat(509)}]`)).toMatchObject({
      nodes: [{ id: 'A', shape: 'rect' }],
    })
    expect(parseDiagramSource(`${'%%comment\n'.repeat(1600)}A --> B`)).toMatchObject({
      edges: [{ from: 'A', to: 'B' }],
    })
  })

  it('parses both arrow forms and rejects incomplete or malformed bounded tokens', () => {
    expect(
      parseDiagramSource('flowchart LR\nA[First] -->|Yes| B(Next)\nB -> C{Done}')
    ).toMatchObject({
      direction: 'LR',
      edges: [
        { from: 'A', to: 'B', label: 'Yes' },
        { from: 'B', to: 'C' },
      ],
      nodes: [
        { id: 'A', shape: 'rect' },
        { id: 'B', shape: 'round' },
        { id: 'C', shape: 'diamond' },
      ],
    })
    for (const line of [
      'A --',
      'A - > B',
      'A -->',
      'A -->|| B',
      'A -->|missing',
      'A[bad]extra --> B',
    ]) {
      expect(parseDiagramSource(line)).toMatchObject({ edges: [] })
    }
  })
})
