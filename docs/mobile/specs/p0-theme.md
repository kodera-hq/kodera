# p0-theme: dark by default, applied at the root

Status: Planned. Wave V2. Ticket 0.8. The Android pull request merges after [p0-jargonci](p0-jargonci.md) (README rule 3).

## 1. Problem

Findings: VIS-01 (P0), SI-07.

What a member sees today: both apps follow the system setting. The design tokens say the default theme is dark (`Theme.defaultTheme = .dark`, `App/Generated/KoderaTokens.swift:497`), but the apps ignore it.

- On a phone in light mode, every surface becomes white on white. Cards disappear, and one preview card stays black.
- iOS: `RootView` (`App/KoderaApp.swift`) sets no `preferredColorScheme`. Thirteen views compute their palette with `KoderaTokens.activePalette(for: colorScheme)` (`App/NativeTypography.swift:31-46`).
- Android: `KoderaTheme(darkTheme = isSystemInDarkTheme())` (`ui/theme/KoderaTheme.kt:48-53`) is called at `MainActivity.kt:78`. The window theme `Theme.Kodera` has a **light** parent in `res/values/styles.xml` (`android:style/Theme.Material.Light.NoActionBar`), so a light-mode phone shows a white frame at launch before Compose draws. `enableEdgeToEdge()` (`MainActivity.kt:75`) picks status-bar icon colours from the system setting, so on a light-mode phone the icons are dark on a dark background.

## 2. Required behaviour (iOS and Android)

R1. Whatever the system setting, the app renders with the **dark** token theme (`KoderaTokens.Theme.Dark`, page `#08090A`), from the first frame to the last. This covers system bars, tab bar, sheets, alerts and the keyboard appearance where the platform allows it.

R2. iOS: `.preferredColorScheme(.dark)` is set once, on `RootView`'s content. Because the 13 `activePalette(for: colorScheme)` calls then read `.dark`, they need no change in Phase 0. Presented sheets (`.sheet`) inherit the scheme. The lane checks the invite and conversation sheets.

R3. Android:
- `MainActivity` calls `KoderaTheme(themeOverride = KoderaTokens.Theme.Dark)`, or `darkTheme = true`. `KoderaTheme`'s default parameter is not changed, so tests that call it keep their meaning.
- `res/values/styles.xml`: the `Theme.Kodera` parent becomes the dark `android:style/Theme.Material.NoActionBar`, with `android:windowBackground` and `android:statusBarColor` and `android:navigationBarColor` (where they apply) set to a new `@color/window_background` (`#08090A`, commented with its token path, like the launcher colours).
- `res/values-night/styles.xml` becomes identical or is deleted. The lane chooses and explains.
- `enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(…), navigationBarStyle = SystemBarStyle.dark(…))`, so the bar icons are light.
- No new dependency (Lead decision 4): no DataStore and no SplashScreen library.

R4. No launch flash on Android: on a light-mode phone, a cold start shows no white or light frame between the launcher icon and the first Compose frame.

R5. Nothing changes for screens that already force a palette (`cielPalette` on iOS, `resolveCielTheme` on Android).

## 3. Out of scope

- A saved theme preference, the Dark / Black / Light / System picker in You, and the Black (OLED) theme (Phase 2, D3, decision 4).
- Removing the 13 `activePalette(for:)` calls, the `\.kodera` environment and the light-theme contrast fixes (Phase 1).
- The Android SplashScreen API with token colours (AND-15, Phase 1).

## 4. Files allowed

| iOS (`apps/ios/`) | Android (`apps/android/`) |
|---|---|
| `App/KoderaApp.swift` | `app/src/main/kotlin/io/kodera/android/MainActivity.kt` (the `enableEdgeToEdge` / `setContent` / `KoderaTheme` lines, `:75-78`) |
| | `app/src/main/res/values/styles.xml`, `app/src/main/res/values-night/styles.xml` |
| | `app/src/main/res/values/colors.xml` (add `window_background`) |
| | `app/src/main/kotlin/io/kodera/android/ui/theme/KoderaTheme.kt`, only to add a named constant for the root theme |
| new test files only | new test files only (`app/src/test/…/ui/theme/RootThemeTests.kt`, `RootThemeResourcesTests.kt`, and the snapshot test) |

Not touched: both `check-app-resources.py` checkers. p0-jargonci owns them in this wave and admits `window_background` = `#08090A` in the Android colour palette (p0-jargonci R4). **Merge order inside V2:** this lane's Android pull request merges only after p0-jargonci has merged, and is rebased on it, because before that the checker refuses any third colour in `colors.xml` (`check-app-resources.py:534-536`). The iOS pull request has no such dependency. Earlier and later waves: `MainActivity.kt` belongs to p0-entry (V1) and p0-blocking (V3).

## 5. Strings

None. The `appearance.*` prefix is reserved for the Phase 2 picker.

## 6. Acceptance criteria

1. A simulator or emulator in **light** system mode shows the dark theme on: the entry screen, the sign-in sheet hand-off, Channels, a conversation, You, and an open sheet.
2. On Android with system light mode, a cold start recorded at 60 fps (screen recording attached to the pull request) shows no light frame before the entry screen.
3. On Android with system light mode, status-bar and navigation-bar icons are light. On iOS, the status bar is light.
4. The checkers pass, unchanged by this lane (on Android, with p0-jargonci R4 merged). `RootThemeResourcesTests` fails when `window_background` differs from `#08090A` or when the `Theme.Kodera` parent contains `Light`, in either `values` or `values-night`.
5. Visual proof (README rule 7): `p0-theme-<platform>-{entry,channels,conversation}-light.png` taken with the **system** in light mode (the app must look dark), plus `-dark` and `-large` of the entry screen.
6. Snapshots (wave V2, with p0-testinfra): the entry screen rendered with the system in light mode (iOS `UITraitCollection(userInterfaceStyle: .light)` around `RootView`'s modifier; Android `notnight` qualifiers) is dark, in the three variants.

## 7. Tests to add

- iOS: a pure `RootAppearance.colorScheme` constant, which `RootView` uses, and a host test that it is `.dark`. No view-inspection dependency is added.
- Android:
  - A JVM test that `MainActivity`'s root theme constant is `KoderaTokens.Theme.Dark`.
  - `RootThemeResourcesTests`: a plain JVM test that parses `src/main/res/values/colors.xml` and both `styles.xml` files from the module directory and asserts `window_background == #08090A` and a parent without `Light`. No Robolectric is needed.
  - A Roborazzi snapshot of the entry screen with `notnight` qualifiers rendering dark (criterion 6).
- iOS: a snapshot of the entry screen under a light trait, rendering dark (criterion 6).

## 8. Security notes

None.
