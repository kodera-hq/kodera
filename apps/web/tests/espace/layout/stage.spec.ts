// The call's stage above a channel's log (VoiceCallDock.tsx, AudioDock.tsx's studio layout), in a
// real browser with the console's own styles: once the member is in an audio room, its first row
// of participant cards — avatar, « Vous · Écoute », the name — is whole above the call's controls,
// further rows scroll inside the participants' region, and the stage still stops at its bound
// (`.call-stage-bounded`) so the log below keeps its room. jsdom lays nothing out, so none of this
// can be seen there.
// Needs no stack: `npx playwright test -c playwright.espace.config.ts tests/espace/layout/stage.spec.ts`.

import { expect, test, type Page } from '@playwright/test'

// The page's hook (harness.ts), restated for this file: log.spec.ts declares `window.layoutHarness`
// with only the method it uses, so these read it through their own type.
interface StageHarness {
  call(people: number): void
}
type StageWindow = { layoutHarness: StageHarness }

const PARTICIPANTS = 'Participants à l’appel'
const THEMES = ['light', 'dark', 'black'] as const
type Theme = (typeof THEMES)[number]

/** The window the stage was reported cut in, and a phone. */
const VIEWPORTS = [
  { name: 'desktop', width: 1912, height: 1043 },
  { name: 'mobile', width: 390, height: 844 },
] as const

interface Scene {
  theme: Theme
  people: number
  /** The captions bar: off, drawn, or opened on its consent prompt (the tallest it gets). */
  captions: 'off' | 'on' | 'open'
  /** Whatever else the stage holds (a poll, a video), standing in as this much more height. */
  crowdedBy?: number
}

async function join(page: Page, { theme, people, captions, crowdedBy }: Scene) {
  await page.goto('/tests/espace/layout/harness.html')
  await page.waitForFunction(() => (window as unknown as StageWindow).layoutHarness !== undefined)
  await page.evaluate((name) => {
    document.documentElement.dataset.theme = name
  }, theme)
  if (captions === 'off') {
    // As in a room that offers none: the bar is out of the layout altogether.
    await page.addStyleTag({ content: '[data-testid="live-captions-bar"]{display:none!important}' })
  }
  if (crowdedBy !== undefined) {
    await page.addStyleTag({
      content: `[data-testid="live-captions-bar"]{min-height:${crowdedBy}px!important}`,
    })
  }
  await page.evaluate((n) => (window as unknown as StageWindow).layoutHarness.call(n), people)
  const room = page.getByRole('button', { name: /Rejoindre Salon vocal/ })
  // On a phone the rooms are behind « Salons ».
  if (!(await room.isVisible())) await page.getByRole('button', { name: 'Salons' }).click()
  await room.click()
  await expect(page.getByRole('region', { name: PARTICIPANTS, exact: true })).toBeVisible()
  if (captions !== 'off') await expect(page.getByTestId('live-captions-toggle')).toBeVisible()
  if (captions === 'open') {
    await page.getByTestId('live-captions-toggle').click()
    await expect(page.getByTestId('live-captions-consent-banner')).toBeVisible()
  }
  // The stage's height settles once the lazily loaded captions bar is in.
  await page.evaluate(() => new Promise((resolve) => requestAnimationFrame(resolve)))
}

/** The stage and its bound, the participants' region, its first row of cards, the controls. */
async function measure(page: Page) {
  return page.evaluate((label) => {
    const stage = document.querySelector('[data-call-placement="stage"]')
    const region = document.querySelector(`[role="region"][aria-label="${label}"]`)
    const cards = [...(region?.querySelectorAll('li') ?? [])]
    if (stage === null || region === null || cards.length === 0) throw Error('no stage or card')
    const firstTop = cards[0]!.getBoundingClientRect().top
    // The first row: every card whose top is the first card's.
    const row = cards.filter((card) => Math.abs(card.getBoundingClientRect().top - firstTop) < 1)
    const leave = [...stage.querySelectorAll('button')].find(
      (button) => button.getAttribute('aria-label') === 'Quitter'
    )
    const regionBox = region.getBoundingClientRect()
    const stageBox = stage.getBoundingClientRect()
    return {
      stageHeight: stageBox.height,
      stageBottom: stageBox.bottom,
      stageBound: parseFloat(getComputedStyle(stage).maxHeight),
      regionHeight: regionBox.height,
      regionFloor: parseFloat(getComputedStyle(region).minHeight),
      regionTop: regionBox.top,
      regionBottom: regionBox.bottom,
      regionOverflow: region.scrollHeight - region.clientHeight,
      cardHeight: cards[0]!.getBoundingClientRect().height,
      rowTop: Math.min(...row.map((card) => card.getBoundingClientRect().top)),
      rowBottom: Math.max(...row.map((card) => card.getBoundingClientRect().bottom)),
      // Avatar, pill, name: each card draws its three lines.
      rowLines: row.map((card) => card.children.length),
      nameText: row[0]!.lastElementChild?.textContent ?? '',
      controlsTop: leave?.getBoundingClientRect().top ?? Number.NaN,
      controlsBottom: leave?.getBoundingClientRect().bottom ?? Number.NaN,
    }
  }, PARTICIPANTS)
}

type Measure = Awaited<ReturnType<typeof measure>>

/** The first row of cards is whole: inside the region, and above the call's controls. */
function expectWholeFirstRow(at: Measure) {
  expect(at.rowLines.every((lines) => lines === 3)).toBe(true)
  expect(at.rowTop).toBeGreaterThanOrEqual(at.regionTop - 1)
  expect(at.rowBottom).toBeLessThanOrEqual(at.regionBottom + 1)
  expect(at.rowBottom).toBeLessThanOrEqual(at.controlsTop)
}

for (const viewport of VIEWPORTS) {
  test.describe(`layout/stage ${viewport.name}`, () => {
    test.use({ viewport: { width: viewport.width, height: viewport.height } })

    for (const theme of THEMES) {
      for (const captions of ['on', 'off'] as const) {
        test(`${theme}, captions ${captions}: the member's own card is whole, name included`, async ({
          page,
        }) => {
          await join(page, { theme, people: 1, captions })
          const at = await measure(page)
          expectWholeFirstRow(at)
          expect(at.nameText).toContain('Me')
          // One card: nothing to scroll to.
          expect(at.regionOverflow).toBeLessThanOrEqual(1)
          expect(at.stageHeight).toBeLessThanOrEqual(at.stageBound + 1)
        })
      }
    }

    test('a full room under the open captions bar: the first row stays whole, the rest scrolls, the controls stay on the stage', async ({
      page,
    }) => {
      await join(page, { theme: 'dark', people: 12, captions: 'open' })
      const at = await measure(page)
      // The stage is at its bound: the participants gave up the room, not the controls.
      expect(at.stageHeight).toBeGreaterThanOrEqual(at.stageBound - 1)
      expect(at.stageHeight).toBeLessThanOrEqual(at.stageBound + 1)
      expectWholeFirstRow(at)
      expect(at.regionOverflow).toBeGreaterThan(0)
      expect(at.controlsBottom).toBeLessThanOrEqual(at.stageBottom + 1)
    })

    test('a stage filled by everything else: the participants keep one whole row, and the stage its bound', async ({
      page,
    }) => {
      await join(page, { theme: 'dark', people: 12, captions: 'on', crowdedBy: 400 })
      const at = await measure(page)
      expect(at.stageHeight).toBeLessThanOrEqual(at.stageBound + 1)
      // Down to its floor, which is exactly one card: the region shrinks no further.
      expect(Math.abs(at.regionFloor - at.cardHeight)).toBeLessThanOrEqual(1)
      expect(at.regionHeight).toBeGreaterThanOrEqual(at.cardHeight - 1)
      expectWholeFirstRow(at)
    })
  })
}
