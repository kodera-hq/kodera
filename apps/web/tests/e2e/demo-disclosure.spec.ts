import { expect, test } from '@playwright/test'

for (const locale of ['fr', 'en']) {
  test(`fresh community entry discloses local simulation in ${locale}`, async ({ page }) => {
    await page.addInitScript(
      (language) => sessionStorage.setItem('console:language', language),
      locale
    )
    await page.goto('/community/workspace')
    const title = locale === 'fr' ? 'Simulation locale' : 'Local simulation'
    const disclosure = page.getByRole('status', { name: title })
    await expect(disclosure).toBeVisible()
    await expect(disclosure.getByRole('link', { name: 'support@kodera.io' })).toHaveAttribute(
      'href',
      'mailto:support@kodera.io'
    )
    await page.getByRole('link', { name: 'support', exact: true }).click()
    await expect(page.getByRole('log')).toContainText(/simul/i)
    await expect(page.getByRole('log')).toContainText('support@kodera.io')
    await expect(page.getByRole('textbox')).toHaveAccessibleDescription(
      locale === 'fr'
        ? 'Session du navigateur uniquement. Aucun ticket créé.'
        : 'This browser session only. No support ticket is created.'
    )
    await page.getByRole('textbox').fill('Local simulated support example')
    await page.getByRole('textbox').press('Enter')
    await expect(page.getByRole('log')).toContainText('Local simulated support example')
    await expect(disclosure).toBeVisible()
    await page.reload()
    await expect(disclosure).toBeVisible()
    await expect(page.getByRole('log')).toContainText('Local simulated support example')
    await page
      .getByRole('button', { name: locale === 'fr' ? 'Membres' : 'Members', exact: true })
      .click()
    await expect(page.getByTestId('espace-members-presence-summary')).toContainText(/simul/i)
  })
}

test.describe('mobile workspace reading space', () => {
  test.use({ viewport: { width: 390, height: 844 }, hasTouch: true, reducedMotion: 'reduce' })

  test('shows two complete messages and an idle composer in the viewport', async ({ page }) => {
    const errors: string[] = []
    page.on('console', (message) => {
      if (message.type() === 'error') errors.push(message.text())
    })
    page.on('pageerror', (error) => errors.push(error.message))
    await page.addInitScript(() => sessionStorage.setItem('console:language', 'fr'))

    await page.goto('/community/home')
    await expect(page.getByRole('status', { name: 'Simulation locale' })).toBeVisible()
    await page.goto('/community/people')
    await expect(page.getByRole('heading', { name: 'Personnes', exact: true })).toBeVisible()
    await page.goto('/community/workspace')
    await page.reload()
    const log = page.getByRole('log')
    const composer = page.getByRole('textbox', { name: /message/i })
    const form = page.locator('form').filter({ has: composer })
    const toolbar = form.locator('[role="toolbar"]')
    const welcome = log.getByRole('article', { name: /Marcus Sterling/ })
    const sharedDocument = log.getByRole('article', { name: /Claire Mercer/ })
    await expect(welcome).toContainText(
      'les présentations restent dans cette session du navigateur'
    )
    await expect(sharedDocument).toContainText('Revue du guide communautaire')
    await expect(welcome).toBeInViewport({ ratio: 1 })
    await expect(sharedDocument).toBeInViewport({ ratio: 1 })
    await expect(composer).toBeInViewport({ ratio: 1 })
    await expect(toolbar).toBeHidden()
    await expect
      .poll(() =>
        log.evaluate((element) =>
          [document.documentElement, element.closest('.workspace-canvas')!, element].map(
            (node) => node.scrollWidth - node.clientWidth
          )
        )
      )
      .toEqual([0, 0, 0])

    await composer.focus()
    await expect(toolbar).toBeVisible()
    await composer.press('Shift+Tab')
    await expect(toolbar.getByRole('button').last()).toBeFocused()
    await page.getByRole('heading', { level: 1 }).focus()
    await expect(toolbar).toBeHidden()

    await page.getByRole('button', { name: 'Salons', exact: true }).click()
    await page.getByRole('link', { name: 'general', exact: true }).click()
    const first = log.getByRole('article', { name: /Elena Vance/ })
    const second = log.getByRole('article', { name: /Marcus Sterling/ })
    await expect(first).toContainText('Bienvenue dans les discussions générales')
    await expect(second).toContainText('Partagez vos idées et vos questions')
    await expect(first).toBeInViewport({ ratio: 1 })
    await expect(second).toBeInViewport({ ratio: 1 })
    expect(errors).toEqual([])
  })
})
