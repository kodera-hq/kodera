// The call's stage above a channel's log (VoiceCallDock.tsx, AudioDock.tsx's studio layout), in a
// real browser with the console's own styles: once the member is in an audio room, its first row
// of participant cards — avatar, role pill, name — is whole above the call's controls, further
// rows scroll inside the participants' region, an expanded shared screen never runs over what
// follows it, and the stage still stops at its bound (`.call-stage-bounded`) so the log below
// keeps its room. jsdom lays nothing out, so none of this can be seen there.
// Needs no stack: `npx playwright test -c playwright.espace.config.ts tests/espace/layout/stage.spec.ts`.

import { expect, test, type Page } from '@playwright/test'

// The page's hook (harness.ts), restated for this file: log.spec.ts declares `window.layoutHarness`
// with only the method it uses, so these read it through their own type.
interface CallOptions {
  role?: 'maintainer' | 'core' | 'partner' | 'member' | 'admin'
  screen?: boolean
}
interface StageHarness {
  call(people: number, options?: CallOptions): void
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

interface Scene extends CallOptions {
  theme: Theme
  people: number
  /** The captions bar: off, drawn, or opened on its consent prompt (the tallest it gets). */
  captions: 'off' | 'on' | 'open'
  /** Whatever else the stage holds (a poll, say), standing in as this much more height. */
  crowdedBy?: number
}

async function join(page: Page, { theme, people, captions, crowdedBy, ...options }: Scene) {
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
  await page.evaluate(([n, o]) => (window as unknown as StageWindow).layoutHarness.call(n, o), [
    people,
    options,
  ] as const)
  // The workspace is drawn once either way in is: the room in the sidebar, or « Salons » on a
  // phone, which has the rooms behind it.
  const room = page.getByRole('button', { name: /Rejoindre Salon vocal/ })
  const rooms = page.getByRole('button', { name: 'Salons', exact: true })
  await expect(room.or(rooms).first()).toBeVisible()
  if (!(await room.isVisible())) await rooms.click()
  await room.click()
  if (options.screen === true) {
    await expect(page.locator('[data-stage="expanded"]')).toBeVisible()
  } else {
    await expect(page.getByRole('region', { name: PARTICIPANTS, exact: true })).toBeVisible()
  }
  if (captions !== 'off') await expect(page.getByTestId('live-captions-toggle')).toBeVisible()
  if (captions === 'open') {
    await page.getByTestId('live-captions-toggle').click()
    await expect(page.getByTestId('live-captions-consent-banner')).toBeVisible()
  }
  // The stage's height settles once fonts and the lazily loaded captions bar are in, and the
  // cards' floor once their first row is measured.
  await page.evaluate(async () => {
    await document.fonts.ready
    await new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve)))
  })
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
    return {
      stageHeight: stage.getBoundingClientRect().height,
      stageBound: parseFloat(getComputedStyle(stage).maxHeight),
      regionHeight: regionBox.height,
      regionFloor: parseFloat(getComputedStyle(region).minHeight),
      regionTop: regionBox.top,
      regionBottom: regionBox.bottom,
      regionOverflow: region.scrollHeight - region.clientHeight,
      rowTop: Math.min(...row.map((card) => card.getBoundingClientRect().top)),
      rowBottom: Math.max(...row.map((card) => card.getBoundingClientRect().bottom)),
      rowHeight: Math.max(...row.map((card) => card.getBoundingClientRect().height)),
      // Avatar, pill, name: each card draws its three lines.
      rowLines: row.map((card) => card.children.length),
      nameText: row[0]!.lastElementChild?.textContent ?? '',
      controlsTop: leave?.getBoundingClientRect().top ?? Number.NaN,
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

/** Whether the element is the one drawn at its own centre: in view, and covered by nothing. */
function hitAtCentre(page: Page, selector: string) {
  return page.evaluate((target) => {
    const element = document.querySelector(target)
    if (element === null) return false
    const box = element.getBoundingClientRect()
    const hit = document.elementFromPoint(box.left + box.width / 2, box.top + box.height / 2)
    return hit !== null && element.contains(hit)
  }, selector)
}

const LEAVE = '[data-call-placement="stage"] button[aria-label="Quitter"]'
const REGION = `[role="region"][aria-label="${PARTICIPANTS}"]`

/** Scrolls the participants to their last card: it shows whole inside the region. */
async function expectLastCardReachable(page: Page) {
  const reached = await page.evaluate((target) => {
    const region = document.querySelector(target)!
    region.scrollTop = region.scrollHeight
    const last = region.querySelector('li:last-child')!.getBoundingClientRect()
    const box = region.getBoundingClientRect()
    return { scrolled: region.scrollTop, inside: last.bottom <= box.bottom + 1 }
  }, REGION)
  expect(reached.scrolled).toBeGreaterThan(0)
  expect(reached.inside).toBe(true)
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
      // « Quitter » is in view without scrolling, and nothing covers it.
      expect(await hitAtCentre(page, LEAVE)).toBe(true)
      expect(at.regionOverflow).toBeGreaterThan(0)
      await expectLastCardReachable(page)
    })

    test('a stage filled by everything else: the participants keep one whole row, the stage its bound, and the controls are a scroll away', async ({
      page,
    }) => {
      await join(page, { theme: 'dark', people: 12, captions: 'on', crowdedBy: 400 })
      const at = await measure(page)
      expect(at.stageHeight).toBeLessThanOrEqual(at.stageBound + 1)
      // Down to its floor, which is its first row: the region shrinks no further…
      expect(Math.abs(at.regionFloor - at.rowHeight)).toBeLessThanOrEqual(1)
      expect(at.regionHeight).toBeGreaterThanOrEqual(at.rowHeight - 1)
      expectWholeFirstRow(at)
      await expectLastCardReachable(page)
      // …and the stage scrolls to what no longer fits: the controls, reachable and uncovered.
      await page.locator(LEAVE).scrollIntoViewIfNeeded()
      expect(await hitAtCentre(page, LEAVE)).toBe(true)
    })
  })
}

test.describe('layout/stage mobile, long role labels', () => {
  // 360px guarantees « Design Partner · Écoute » wraps in the half-width card across both
  // Linux FreeType and macOS CoreText font metrics.
  test.use({ viewport: { width: 360, height: 844 } })

  test('a pill that wraps makes the first row taller, and the floor follows it', async ({
    page,
  }) => {
    await join(page, {
      theme: 'dark',
      people: 12,
      role: 'partner',
      captions: 'on',
      crowdedBy: 400,
    })
    const at = await measure(page)
    // « Design Partner · Écoute » wraps in a phone's half-width card: the row is taller than one
    // line of pill allows…
    expect(at.rowHeight).toBeGreaterThan(130)
    // …and the region holds to that row, not to the one-line card.
    expect(Math.abs(at.regionFloor - at.rowHeight)).toBeLessThanOrEqual(1)
    expectWholeFirstRow(at)
  })
})

// A shared screen expanded on a short stage, the participant cards hidden, keeps its tile's
// height and pushes what follows it down, where the stage scrolls to it. Nothing is drawn over
// anything else.
for (const viewport of [
  { name: 'desktop', width: 1912, height: 700 },
  { name: 'mobile', width: 390, height: 844 },
] as const) {
  test.describe(`layout/stage ${viewport.name} ${viewport.width}×${viewport.height}`, () => {
    test.use({ viewport: { width: viewport.width, height: viewport.height } })

    test('an expanded shared screen overlaps neither the captions bar nor the controls', async ({
      page,
    }) => {
      await join(page, { theme: 'dark', people: 3, screen: true, captions: 'on' })
      const at = await page.evaluate(() => {
        const stage = document.querySelector('[data-call-placement="stage"]')!
        const box = (selector: string) => stage.querySelector(selector)!.getBoundingClientRect()
        return {
          stageHeight: stage.getBoundingClientRect().height,
          stageBound: parseFloat(getComputedStyle(stage).maxHeight),
          video: box('[data-stage="expanded"]'),
          tiles: box('[data-stage="expanded"] ul'),
          captions: box('[data-testid="live-captions-bar"]'),
          // The call's own dock (AudioDock), drawn right after the captions bar.
          dock: stage
            .querySelector('[data-testid="live-captions-bar"]')!
            .nextElementSibling!.getBoundingClientRect(),
          cards: stage.querySelector('[role="region"] li') !== null,
        }
      })
      expect(at.cards).toBe(false)
      expect(at.stageHeight).toBeLessThanOrEqual(at.stageBound + 1)
      // The tiles stay inside the video's own box, and each block starts below the last.
      expect(at.tiles.bottom).toBeLessThanOrEqual(at.video.bottom + 1)
      expect(at.video.bottom).toBeLessThanOrEqual(at.captions.top + 1)
      expect(at.captions.bottom).toBeLessThanOrEqual(at.dock.top + 1)
      await page.locator(LEAVE).scrollIntoViewIfNeeded()
      expect(await hitAtCentre(page, LEAVE)).toBe(true)
    })
  })
}
