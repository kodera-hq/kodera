import { act, render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, it, vi } from 'vitest'
import i18n from '../../i18n'
import { NARROW_LAYOUT_QUERY } from '../../app/layoutQuery'
import { ApplicationsCard } from './ApplicationsCard'

afterEach(async () => {
  vi.unstubAllGlobals()
  await i18n.changeLanguage('fr')
})

function narrowViewport() {
  const media = {
    matches: true,
    media: NARROW_LAYOUT_QUERY,
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
  }
  vi.stubGlobal(
    'matchMedia',
    vi.fn(() => media)
  )
  return media
}

it.each(['fr', 'en'])(
  'keeps the URL, status and working actions together on narrow screens in %s',
  async (language) => {
    const user = userEvent.setup()
    const copy = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue()
    narrowViewport()
    await i18n.changeLanguage(language)
    const url = 'https://community.kodera.example.test/visio/a-long-workspace-address'
    render(<ApplicationsCard apps={[{ code: 'visio', name: 'Visio', url, state: 'live' }]} />)

    const card = screen.getByRole('listitem')
    expect(screen.queryByRole('table')).toBeNull()
    expect(within(card).getByText(url)).toBeVisible()
    expect(within(card).getByText(language === 'fr' ? 'En ligne' : 'Online')).toBeVisible()
    const link = within(card).getByRole('link', {
      name: language === 'fr' ? 'Ouvrir Visio' : 'Open Visio',
    })
    expect(link).toHaveAttribute('href', url)
    expect(link).toHaveAttribute('target', '_blank')
    expect(link).toHaveAttribute('rel', 'noopener noreferrer')
    await user.click(
      within(card).getByRole('button', { name: language === 'fr' ? 'Copier' : 'Copy' })
    )
    expect(copy).toHaveBeenCalledWith(url)
    expect(
      await within(card).findByRole('button', { name: language === 'fr' ? 'Copié' : 'Copied' })
    ).toBeVisible()
  }
)

it('keeps workspace recovery internal and restores a single desktop table after resizing', () => {
  const media = narrowViewport()
  render(<ApplicationsCard org="community" workspaceFirst apps={[]} />)
  expect(screen.getByRole('link')).toHaveAttribute('href', '/community/workspace')
  expect(screen.getByRole('link')).not.toHaveAttribute('target')
  expect(screen.getAllByRole('button', { name: 'Copier' })).toHaveLength(1)

  act(() => {
    media.matches = false
    media.addEventListener.mock.calls[0]?.[1]()
  })
  expect(screen.queryByRole('list')).toBeNull()
  expect(screen.getByRole('table')).toBeVisible()
  expect(screen.getAllByRole('columnheader')).toHaveLength(4)
  expect(screen.getAllByRole('link')).toHaveLength(1)
  expect(screen.getAllByRole('button', { name: 'Copier' })).toHaveLength(1)
})

it('announces narrow loading, empty and recoverable error states', async () => {
  narrowViewport()
  const retry = vi.fn()
  const { rerender } = render(<ApplicationsCard apps={undefined} />)
  expect(screen.getByRole('status')).toHaveTextContent(i18n.t('console.common.a11y-loading'))
  rerender(<ApplicationsCard apps={[]} />)
  expect(screen.getByText(i18n.t('console.home.overview.empty-body'))).toBeVisible()
  rerender(<ApplicationsCard apps={undefined} errored onRetry={retry} />)
  await userEvent.click(screen.getByRole('button', { name: 'Réessayer' }))
  expect(retry).toHaveBeenCalledOnce()
})
