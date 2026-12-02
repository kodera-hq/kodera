import { fireEvent, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, it, vi } from 'vitest'
import '@/i18n'
import { studioMessages } from '../workspace/studioMessages'
import { AnchoredCommentsDrawer } from './AnchoredCommentsDrawer'

afterEach(() => window.getSelection()?.removeAllRanges())

it('captures a quote and returns to the localized hint through a touch-sized dismiss control', async () => {
  const user = userEvent.setup()
  render(
    <>
      <div data-testid="docs-paper-canvas">Selected passage</div>
      <AnchoredCommentsDrawer
        documentId="doc"
        canComment
        author={{ userId: 'me' }}
        comments={[]}
        onCommentsChange={vi.fn()}
      />
    </>
  )
  expect(screen.getByText(studioMessages.fr.emptyQuoteHint)).toBeInTheDocument()
  const range = document.createRange()
  range.selectNodeContents(screen.getByTestId('docs-paper-canvas'))
  window.getSelection()?.addRange(range)
  fireEvent(document, new Event('selectionchange'))
  const dismiss = screen.getByRole('button', { name: studioMessages.fr.close })
  expect(dismiss).toHaveClass('min-h-8', 'min-w-8')
  expect(screen.queryByText(studioMessages.fr.emptyQuoteHint)).toBeNull()
  await user.click(dismiss)
  expect(screen.getByText(studioMessages.fr.emptyQuoteHint)).toBeInTheDocument()
})
