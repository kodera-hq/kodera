# ADR-0004: Mobile component tier and native emission

**Status:** Accepted

**Decider:** zôÖma

## Context

Mobile components need shared geometry, timing, and typography across SwiftUI
and Compose. The package already provides themed palettes and a component tier
for shell geometry.

## Decision

Add `component.mobile.*` under the existing `component` namespace. Paths are
kebab-case and use at most four segments. Component tokens reference
`semantic.mobile.*` aliases, which resolve to primitives under `space.mobile.*`
or `motion.interval.*`. This follows the existing grammar without new entries
in `token-grammar-exceptions.json`. The 15 px font size for compact body text and
author names is `font.size.md-plus`, between `md` (14 px) and `lg` (16 px).

Emit mobile component tokens as `--component-mobile-*` CSS custom properties.
The mobile component paths and their backing primitives stay outside the
Tailwind preset. The shared font-size scale includes `md-plus`.

### Native units

| Source | SwiftUI | Compose |
|---|---|---|
| Geometry in px | Same magnitude in points | Same magnitude in dp |
| Font size in px | Same magnitude in points | Same magnitude in sp |
| Duration in ms | `TimeInterval` in seconds | `Int` in milliseconds |
| Tracking in em | Retain the em value and multiply by the resolved font size for point-based tracking | Use em |
| `border.hairline`, CSS fallback `1px` | `1 / displayScale` points | `Dp.Hairline` |
| `hit-target` | 44 pt minimum from `hit-target.ios` | 48 dp minimum from `hit-target.android` |

The message grouping window is `300000ms` and the composer line limit is a
unitless number. The hairline carries `$extensions.kodera.native: "hairline"` so
the native generator can select the platform-specific stroke. Native consumers
use `Mobile.HitTarget.minimum` for their platform minimum.

### Native elevation

CSS elevation layers carry signed spread, including negative values such as
the light theme's raised shadow (`0 8px 24px -16px`). `KoderaTokens.ElevationSet` emits the layer data for each theme and level. SwiftUI's shadow API takes color, radius, and
offset, so the built-in modifier approximates the layer by applying those
fields. Compose's `Modifier.dropShadow` can carry the
offset, radius, and signed spread. Match the separation between elevation
levels across platforms, allowing for renderer differences.

### Color and contrast

Version 0.9.0 reuses the existing color roles. Presence and badges use `ok`,
`warn`, `bad`, `ink-4`, and `on-inverse`. The contrast register gates presence
dots on `page` and already covers `on-inverse` on inverse surfaces.

The mobile register adds fourteen gated combinations and one decorative card
edge measurement per theme. The disabled-label pairing, `ink-3` on `disabled`,
clears the 3:1 design minimum in every theme. The measured ratios in theme
order (light, dark, black, ciel, ciel-nuit) are 5.062416:1, 5.689056:1,
6.834624:1, 5.062416:1, and 5.422267:1. The card edge uses `border-soft` on
`surface` as a decorative rule. Raised elevation defines the card boundary.

The selected `ReactionChip` in `ciel-nuit` uses `accent-ink` on `accent-soft`,
measured at 8.29:1 against a 3:1 minimum. The other four themes use `action`
on `accent-soft`. All 70 gated mobile pairs pass with the existing palette.

### Native typography and motion

`LineHeight` emits the shared ratios and mobile ratios derived from the
approved size and line-height pairs. `Tracking` preserves signed em values.
`TextStyle` composes font family, size, weight, line height, and tracking from
token references. The Swift values carry the Dynamic Type role below and
the Compose values use scalable sp sizes and em line height and letter
spacing, with centered line-height alignment and full first and last lines.
Apps can bind their bundled font resources to the generated style.

| Role | Size / line height (px) | Weight | Tracking | Swift Dynamic Type |
|---|---|---|---|---|
| `large-title` | 30 / 34 | Semibold | Tight | `.largeTitle` |
| `title` | 20 / 25 | Semibold | Snug | `.title2` |
| `headline` | 16 / 21 | Semibold | Normal | `.headline` |
| `body` | 16 / 24 | Regular | Normal | `.body` |
| `body-compact` | 15 / 20 | Regular | Normal | `.body` |
| `author` | 15 / 20 | Semibold | Normal | `.body` |
| `callout` | 14 / 19 | Medium | Normal | `.callout` |
| `footnote` | 13 / 18 | Regular | Normal | `.footnote` |
| `caption` | 12 / 16 | Medium | Normal | `.caption` |
| `section-label` | 12 / 16 | Semibold | +0.04 em | `.caption` |
| `mono` | 13 / 18 | Regular | Normal | `.footnote` |
| `mono-caption` | 12 / 16 | Regular | Normal | `.caption2` |

`Duration` emits the source timing scale. `Easing` emits cubic Bézier
control points in Swift and `CubicBezierEasing` instances in Compose.

## Rollout

Version 0.9.0 extends native format `kodera-native-tokens/1` additively. The
first commit records the source and generated artifacts. The next commit
copies the bindings to both clients and pins the producer commit and exact
SHA-256 hashes. Merge the two commits with a merge commit to keep the producer
reachable on `main`.
