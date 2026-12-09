# p0-jargonci: a blocking jargon check on the release catalogues

Status: Planned. Wave V1. Ticket 0.7 (the check). The purge itself is [p0-copy](p0-copy.md), in wave V3.

## 1. Problem

Findings: IA-02 (P0), COPY-01 (P0), MSG-29, SI-02, SI-05.

What a member sees today: protocol, vendor and engineering words, in both languages, on most signed-in screens. Examples: "Tap an active channel to open its live Matrix conversation", "Synchronising Matrix room…", "Near (BLE)", "15-minute rotating radio and LAN token", "Room linked", "Canaux de l'organisation", "unavailable in this build". No check stops new ones. Both `check-app-resources.py` scripts already refuse *commercial* wording in the catalogues (`COPY_RULES`, `companion_findings`). Nothing refuses jargon.

Measured at the m0 heads with the term list below:

| | Keys with at least one banned term | (key, language, term) findings | Still referenced from release code once p0-shell has moved the test cards to DEBUG |
|---|---|---|---|
| iOS `Localizable.xcstrings` (363 keys) | 104 | 238 | about 56 |
| Android `values*/strings.xml` (387 keys) | 94 | 224 | about 51 |

## 2. Required behaviour

R1. Each app's existing `scripts/ci/check-app-resources.py` gains a jargon check. It refuses any banned term (section 2.1) found in a **release** string value. Release strings are every value in both languages of:
- iOS: `App/Resources/Localizable.xcstrings`, including `variations` and `substitutions`, and `App/Resources/InfoPlist.xcstrings`;
- Android: `app/src/main/res/values/strings.xml` and `values-en/strings.xml`, including `plurals` and `string-array` items if any appear later.

There are two exceptions: the key is DEBUG-only (section 2.3), or an allowlist entry covers it (section 2.2).

R2. Each finding prints one line, in the existing `::error::` style:
`::error::Localizable.xcstrings: workspace.open_channel_hint (en) uses "Matrix" [matrix]: protocol name`.
The finding count is part of the summary, as for the other guards.

R3. The check runs inside the existing invocation, so it is blocking wherever `check-app-resources.py` is (section 2.4).

### 2.1 Banned terms

**Matching.**
- Before matching, a value is normalised: Unicode NFC; `’` becomes `'`; Android escapes `\'`, `\"` and `\n` are decoded; format placeholders (`%@`, `%d`, `%lld`, `%1$s`, `%1$d`, `%%`) are removed.
- A term matches only as a whole word: `(?<![\w#])term(?![\w])`, with Unicode `\w`, so accented letters count as letters. The leading `#` exclusion lets channel names such as `#proximity` pass.
- **Acronyms are case-sensitive** ("possible" never matches `BLE`, "planning" never matches `LAN`). **Words are case-insensitive.**
- A term applies to both languages unless the table says *FR only*.

**Source of truth.** The list lives in `scripts/ci/jargon-terms.json`, in each app. The two files are byte-identical. Each checker pins the file's SHA-256 in a `JARGON_TERMS_SHA256` constant, and both checkers carry the same pin, so the lists cannot drift. Changing the list means changing both files and both pins in one pull request.

| Id | Pattern (regular expression) | Case | Why it is banned |
|---|---|---|---|
| `matrix` | `matrix(?:\.to)?` | insensitive | Protocol name. Members see channels, not "Matrix rooms" |
| `synapse` | `synapse` | insensitive | Server software name |
| `homeserver` | `home ?servers?`, `serveurs? d'accueil` | insensitive | Protocol architecture term |
| `matrix_clients` | `tchap`, `cinny` | insensitive | Third-party client names in member copy. "Element" is not listed: it is an ordinary English word |
| `pushkit`, `callkit`, `livekit` | the word | insensitive | Platform and vendor frameworks |
| `keycloak` | `keycloak` | insensitive | Identity provider product name |
| `oauth` | `oauth` | insensitive | Protocol name |
| `webauthn` | `webauthn` | insensitive | Standard name. Members see "passkey" |
| `sso` | `SSO` | sensitive | Acronym, no plain meaning for members |
| `oidc`, `pkce` | `OIDC`, `PKCE` | sensitive | Protocol acronyms |
| `api` | `API` | sensitive | Engineering term |
| `uri` | `URIs?` | sensitive | Engineering term |
| `uuid`, `mxid` | `UUIDs?`, `MXIDs?` | sensitive | Raw identifiers |
| `apns`, `fcm` | `APNs`, `FCM` | sensitive | Push infrastructure |
| `ble` | `BLE` | sensitive | Radio acronym. "Bluetooth" is allowed |
| `lan`, `mdns`, `quic`, `dns`, `http` | `LAN`, `mDNS`, `QUIC`, `DNS`, `HTTPS?` | sensitive | Network acronyms. "local network" and "réseau local" are allowed |
| `voip`, `webrtc` | `VoIP`, `WebRTC` | sensitive | Media stack acronyms |
| `crypto_acronyms` | `ES256`, `AAGUID`, `E2EE`, `MLS`, `HKDF`, `FIDO2?` | sensitive | Cryptography identifiers |
| `olm` | `(?:meg)?olm` | insensitive | Encryption library names |
| `binary_units` | `KiB`, `MiB`, `Kio`, `Mio` | sensitive | Binary units. `Ko`, `Mo`, `KB` and `MB` stay allowed |
| `bytes` | `octets?`, `bytes?` | insensitive | Raw size unit in prose |
| `sync` | `sync\w*`, `synchro\w*` | insensitive | Internal mechanism ("sync", "synchronising", "synchronisation") |
| `token` | `tokens?`, `jetons?` | insensitive | Credential mechanism |
| `transport` | `transports?` | insensitive | Internal mechanism |
| `provision` | `\w*provision\w*` | insensitive | "unprovisioned", "non provisionné": deployment state, not member language |
| `federation` | `f[ée]d[ée]r\w*` | insensitive | "federated", "fédéré", "fédération": protocol feature |
| `local_preview` | `aperçu local`, `local preview` | insensitive | States that a feature is a stub |
| `this_build` | `dans cette version`, `in this (?:build\|version)` | insensitive | Release-engineering wording |
| `peers` | `peers?`, `pairs?` | insensitive | The glossary says "people around you" |
| `room` | `rooms?`, `salles?` | insensitive | The glossary says channel / salon |
| `canal` | `canal`, `canaux` | insensitive | The French glossary says salon |
| `radar`, `beacon` | `radar`; `balises?`, `beacons?` | insensitive | The glossary says "Around me" |
| `workspace_id` | `(?:workspace\|organi[sz]ation) id`, `identifiant (?:de l'\|d')(?:espace\|organisation)` | insensitive | A raw identifier field. Members type an address |
| `slug`, `backend`, `payload`, `endpoint`, `epoch` | `slugs?`, `back-?end`, `payloads?`, `endpoints?`, `epochs?` | insensitive | Engineering terms |
| `proximity_fr` | `proximity` (not after `#`) | insensitive, **FR only** | The French name is "Autour de moi". `#proximity` stays allowed as a channel name |

**Deliberately not banned** (written down so nobody adds them by reflex):
- "organisation" and "serveur": the glossary restricts them in signed-in screens, but the entry screen uses them correctly today. The glossary check (PLAT-10, Phase 1) handles them.
- "Bluetooth", "GPS", "passkey" / "clé d'accès", "pseudonyme", "alias", "radio".
- "Element" (ordinary word), "Bonjour" (French greeting), `Ko`, `Mo`, `KB`, `MB`.

### 2.2 Allowlist

**Files.** `apps/ios/scripts/ci/jargon-allowlist.json` and `apps/android/scripts/ci/jargon-allowlist.json`. Each covers its own platform.

```json
{
  "format": "kodera-mobile-jargon-allowlist/1",
  "entries": [
    {
      "key": "workspace.open_channel_hint",
      "language": "en",
      "term": "matrix",
      "reason": "Existing copy, rewritten or deleted by p0-copy in wave V3.",
      "decision": "docs/mobile/specs/p0-jargonci.md §2.2 seed"
    }
  ]
}
```

**Rules**, each a refusal with its own message:
1. `format` is exactly `kodera-mobile-jargon-allowlist/1`. Each entry has exactly the keys `key`, `language`, `term`, `reason` and `decision`.
2. `key` exists in the platform's catalogue. For iOS `InfoPlist.xcstrings` it is written `InfoPlist:<key>`.
3. `language` is `fr` or `en`, and `term` is an `id` from `jargon-terms.json`.
4. `reason` and `decision` are non-empty, at most 200 characters, and on one line. `decision` names a written decision: a document path and section, or a Lead decision id.
5. Entries are sorted by (`key`, `language`, `term`) and unique. One entry covers one key, one language and one term. There is no wildcard and no prefix matching.
6. **No stale entry.** An entry that matches no current finding fails ("stale allowlist entry: remove it"). This also covers a key that became DEBUG-only or was rewritten.

**Lifecycle.**
- **Seed:** p0-jargonci creates each file with exactly the findings at its merge base, all with the same `reason` and `decision` as the example above.
- **Waves V1 and V2:** entries may only be **removed**. Any lane whose change makes an entry stale removes it in the same pull request (rule 6 forces it). This is the only allowlist edit other lanes may make. Adding an entry needs a written Lead decision, quoted in `decision`.
- **Wave V3:** p0-copy empties both files (`"entries": []`). From then on, an entry needs a written decision of the Lead or the founder.

### 2.3 DEBUG-only exemption (Lead decision 2)

A key is **DEBUG-only** when at least one reference to it exists and **every** reference sits in DEBUG code. A DEBUG-only key is not checked. A key with no reference at all gets no exemption: it is checked like a release key. p0-copy deletes such keys.

**iOS: how the checker decides.**
- Sources: every `*.swift` under `App/`, except `App/Generated/`. This is the same tree the checker already scans.
- A reference is a string literal equal to a catalogue key. The key pattern accepts `-` as well: `"([a-z0-9_]+(?:\.[a-z0-9_-]+)+)"`. The current pattern (`check-app-resources.py:572`, `[a-z0-9_.]+`) misses the four `preferences.preset-*` keys; this lane fixes it.
- Each line is DEBUG or not, from a stack of conditional-compilation frames:
  - `#if DEBUG` (exact condition, surrounding whitespace and trailing `//` comment ignored) pushes a DEBUG frame;
  - any other `#if …` pushes a non-DEBUG frame. `!DEBUG`, `DEBUG && X` and `DEBUG || X` are all non-DEBUG, because the check is conservative;
  - `#elseif` or `#else` turns the current frame non-DEBUG;
  - `#endif` pops a frame.
  - A line is DEBUG when **any** frame on the stack is DEBUG. A nested `#if os(iOS)` inside `#if DEBUG` stays DEBUG.
  - An unbalanced `#if` / `#endif` in a file is a refusal ("cannot read conditional compilation"), never a skip.
- A literal inside a comment counts as a reference at its line. That is conservative, because a release comment cancels the exemption.
- Consequence: wrapping a whole file in `#if DEBUG` (p0-shell) makes every key used only there DEBUG-only. A `#if DEBUG … #else` branch is release code.

**Android: how the checker decides.**
- Sources: `app/src/main/**`, `app/src/debug/**` and `app/src/release/**`. Test source sets (`test*`, `androidTest*`) and the library modules `client` and `domain`, which have no `R`, are not read.
- References: in `.kt` files, `R.string.<key>`, `R.plurals.<key>` and `R.array.<key>`; in `.xml` files other than `res/values*/strings.xml`, `@string/<key>`, `@plurals/<key>` and `@array/<key>`.
- A key is DEBUG-only when every reference is under `app/src/debug/`.
- **`BuildConfig.DEBUG` branches in `app/src/main` do not count as DEBUG.** The checker cannot prove them, and the release build would keep the resource.
- The checker refuses `getIdentifier(` anywhere in `app/src/**` outside tests, because a dynamic lookup would hide references.
- Consequence: p0-shell moves the test-card composables to `app/src/debug/`, so their keys become DEBUG-only.

Lead decision 2 accepts that DEBUG-only strings still ship in the release catalogues. The code that displays them does not ship.

### 2.4 Where it runs

- Inside `apps/ios/scripts/ci/check-app-resources.py`, which `.github/workflows/ci-mobile.yml:29-34` runs in the step "Verify iOS app resources", after its self-test.
- Inside `apps/android/scripts/ci/check-app-resources.py`, which `ci-mobile.yml:101-109` runs in "Verify Android app resources & unit tests", after its self-test.
- `scripts/ci/ci-plan.py:49-52` already starts the mobile jobs for any path under `apps/ios/` or `apps/android/`, so the term and allowlist files are covered. **No workflow or plan file changes.**
- Locally: `cd apps/ios && python3 scripts/ci/check-app-resources.py`, and the same in `apps/android`.

## 3. Out of scope

- Changing any string, key or code that displays copy (p0-copy).
- The cross-platform parity check and the glossary file (PLAT-10 and PLAT-12, Phase 1).
- A binary guard that DEBUG tables are absent from the release artefacts (Phase 1, with the debug string tables).
- Web copy.

## 4. Files allowed

| iOS (`apps/ios/`) | Android (`apps/android/`) |
|---|---|
| `scripts/ci/check-app-resources.py` | `scripts/ci/check-app-resources.py` |
| `scripts/ci/check-app-resources.selftest.sh` | `scripts/ci/check-app-resources.selftest.sh` |
| `scripts/ci/jargon-terms.json` (new) | `scripts/ci/jargon-terms.json` (new, identical) |
| `scripts/ci/jargon-allowlist.json` (new) | `scripts/ci/jargon-allowlist.json` (new) |
| `docs/DEVELOPMENT.md` (one paragraph on the check) | `docs/DEVELOPMENT.md` (the same) |

Shared with other lanes: both checkers (p0-theme on Android). The m0-android checker change *(m0)* added `PINNED_COPY` entries. Rebase on it.

## 5. Strings

None.

## 6. Acceptance criteria

1. Both checkers pass on the lane's head with the seeded allowlist. Removing any one seed entry makes them fail with that entry's finding.
2. Self-test cases, each asserting its message, finding count and exit status, as the existing self-tests do:
   1. `Matrix` in a release key, in FR and in EN;
   2. the same value in a key used only inside `#if DEBUG` (iOS) or only from `src/debug` (Android) passes;
   3. a key used in both DEBUG and release code is checked;
   4. a key used in a `#else` branch of `#if DEBUG` is checked;
   5. nested `#if` inside `#if DEBUG` stays exempt;
   6. an unbalanced `#if` is refused;
   7. `#proximity` passes in FR, "Quitter Proximity" fails in FR, "Proximity" passes in EN;
   8. "possible" and "planning" pass, "BLE" and "LAN" fail;
   9. a stale allowlist entry, an unknown term id, an unknown key and an unsorted list each fail;
   10. a drift of `jargon-terms.json` from its pin fails;
   11. a hyphenated key referenced only from DEBUG code is found;
   12. (Android) `getIdentifier(` fails, and a `BuildConfig.DEBUG` branch in `src/main` is not exempt;
   13. a banned term in an `InfoPlist.xcstrings` value fails.
3. Neither workflow file nor `ci-plan.py` changes.
4. The two `jargon-terms.json` files are byte-identical, and both checkers hold the same pin.

## 7. Tests to add

The self-test cases in section 6 item 2, in each app's `check-app-resources.selftest.sh`.

## 8. Security notes

None. The check reads tracked files only, has no network access and adds no dependency.
