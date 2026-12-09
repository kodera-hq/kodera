# Mobile Phase 0 specifications

Status: Planned. These specifications describe Phase 0 work on the iOS app (`apps/ios`) and the Android app (`apps/android`). None of it is implemented yet. The repository's issues and GitHub Project hold the roadmap.

Phase 0 has one goal: a new member can use the apps, and the apps stop showing technical words. Each specification covers one bundle. A twin pair of pull requests implements it, one for iOS and one for Android, and both follow the same text.

## Rules

1. **A specification is frozen once it is merged.** To change it, open a new pull request against this directory. Do not change it inside an implementation pull request. An implementation that has to differ from its specification stops and asks for a specification change first.
2. **Parity.** The required behaviour is the same on iOS and Android. A specification says so where a platform convention differs (system back, sheets, permission prompts).
3. **Files.** A lane changes only the files its specification lists, plus the app's `CHANGELOG.md` and new test files. Files that other lanes also touch are listed in each specification under *Files allowed*. Rebase on the lane that merged first. One more exception: any lane may **remove** jargon allowlist entries that its own change made stale ([p0-jargonci §2.2](p0-jargonci.md#22-allowlist)).
4. **Strings.** In waves V1 and V2, a lane adds keys in French and in English, and only under its own prefix (table below). No lane changes or deletes an existing key before wave V3. A lane may *use* an existing key without changing it. From wave V3 on, the copy lanes own every key.
5. **Keys.** The Android key is the iOS key with every `.` replaced by `_`. For example, `conversation.failed.retry` on iOS is `conversation_failed_retry` on Android. Apostrophes in values are typographic (`’`), so Android needs no escape.
6. **Line references** point to `main` at `ca9bb8a0`. A reference marked *(m0)* points to the heads of the two V0 pull requests instead: `f519d232` for iOS (#369) and `4013694d` for Android (#367). Lines move after V0 merges. When a line and a symbol disagree, the symbol is right.
7. **Visual proof.** Every UI pull request attaches captures to the pull request, not to the repository. Each set covers dark mode, light mode (system setting) and large text (iOS *Accessibility Extra Large*, AX3; Android font scale 2.0). Captures carry the same names on both platforms: `<lane>-<platform>-<screen>-<dark|light|large>.png`. From wave V2 on, snapshot tests with the same three variants are also required (see [p0-testinfra](p0-testinfra.md)).

## Waves

| Wave | Content | Order |
|---|---|---|
| V0 | m0-ios (#369) and m0-android (#367): channel messaging for new members, honest conversation states, Android system back | Merged before any V1 lane starts |
| V1 | [p0-shell](p0-shell.md) (0.5 + 0.6), [p0-theme](p0-theme.md) (0.8), [p0-entry](p0-entry.md) (0.10), [p0-conv](p0-conv.md) (0.12), [p0-jargonci](p0-jargonci.md), [p0-testinfra](p0-testinfra.md) | In parallel, one iOS and one Android twin per bundle |
| V2 | [p0-blocking](p0-blocking.md) (0.9 + 0.11) | After V1. Snapshots are required from here on |
| V3 | [p0-copy](p0-copy.md) (0.7 purge + 0.14), then [p0-en-fallback](p0-en-fallback.md) | In that order. p0-en-fallback is the last pull request on each platform because it rewrites whole catalogue files |
| G0 | Founder review on a real device | Exit criteria below |

Ticket numbers (0.5, 0.6 …) refer to the Phase 0 table of the 2026-12-09 mobile UX audit plan. Finding identifiers (IA-01, AND-14 …) refer to that audit. Neither document is in this repository. Each specification restates the facts it relies on, so it can be read on its own.

## Key prefixes in waves V1 and V2

| Lane | iOS prefix | Android prefix | Notes |
|---|---|---|---|
| p0-shell | `diagnostics.*` | `diagnostics_*` | Referenced from DEBUG code only |
| p0-theme | `appearance.*` | `appearance_*` | Reserved. Phase 0 adds none, because the theme picker is Phase 2 |
| p0-entry | `signin.cancel*`, new `entry.*` | `signin_cancel*`, new `entry_*` | `signin.cancelled` and Android `signin_cancel` already exist and stay unchanged |
| p0-conv | `conversation.failed.*` | `conversation_failed_*` | |
| p0-blocking | `shell.blocked.*` | `shell_blocked_*` | |
| p0-jargonci, p0-testinfra | none | none | |
| p0-copy, p0-en-fallback | every key | every key | Wave V3 only |

## Exit gate G0

On a real device, with real Kodera Community content:

- an account created from scratch on a phone writes in #general within 3 minutes, without help;
- the jargon check is green and blocking, and its allowlist is empty;
- Sign out is visible on the *You* tab without scrolling;
- the app is dark on a phone whose system setting is light;
- on Android, system back from a conversation returns to the channel list (UI test).

## Index

| Specification | Tickets | Wave | Security review |
|---|---|---|---|
| [p0-shell](p0-shell.md) | 0.5, 0.6 | V1 | Yes, three reviewers (decision on channel visibility) |
| [p0-theme](p0-theme.md) | 0.8 | V1 | No |
| [p0-entry](p0-entry.md) | 0.10 | V1 | Yes (the sign-in path) |
| [p0-conv](p0-conv.md) | 0.12 | V1 | Yes (message bodies held in memory) |
| [p0-jargonci](p0-jargonci.md) | 0.7 (check) | V1 | No |
| [p0-testinfra](p0-testinfra.md) | test dependencies | V1 | Dependency review |
| [p0-blocking](p0-blocking.md) | 0.9, 0.11 | V2 | Yes (session states) |
| [p0-copy](p0-copy.md) | 0.7 (purge), 0.14 | V3 | No |
| [p0-en-fallback](p0-en-fallback.md) | 0.7 (fallback language) | V3 | No |

Tickets 0.1 to 0.4 are covered by V0 and by the identity provider work. Ticket 0.13 (iOS background modes) has no specification here.
