# p0-jargonci: a blocking jargon check on the release catalogues

Status: Planned. Wave V2. Ticket 0.7 (the check). The purge itself is [p0-copy](p0-copy.md), in wave V4. **One pull request, by one author, covers both platforms.** It changes scripts, data files and documentation only: no app code and no build file. It also admits the Android window colour that p0-theme needs (R4).

## 1. Problem

Findings: IA-02 (P0), COPY-01 (P0), MSG-29, SI-02, SI-05.

What a member sees today: protocol, vendor and engineering words, in both languages, on most signed-in screens. Examples: "Tap an active channel to open its live Matrix conversation", "Synchronising Matrix room…", "Near (BLE)", "15-minute rotating radio and LAN token", "Room linked", "Canaux de l'organisation", "unavailable in this build". No check stops new ones. Both `check-app-resources.py` scripts already refuse *commercial* wording in the catalogues (`COPY_RULES`, `companion_findings`). Nothing refuses jargon.

Measured on `main` at `3ee3c65f` with the term list below (`Localizable.xcstrings` and `strings.xml` only):

| | Keys with at least one banned term | (key, language, term) findings | Of which in keys not DEBUG-only once p0-shell (V1) has merged |
|---|---|---|---|
| iOS `Localizable.xcstrings` (363 keys) | 103 | 237 | 55 keys, 111 findings |
| Android `values*/strings.xml` (387 keys) | 93 | 226 | 50 keys, 116 findings |

The last column is roughly the seed of section 2.2. The lane recomputes it exactly at its merge base.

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
- Before matching, a value is normalised: Unicode NFC; `’` becomes `'`; Android escapes `\'`, `\"` and `\n` are decoded; format placeholders (`%@`, `%d`, `%lld`, `%1$s`, `%1$d`, `%%`) are replaced by a space.
- A pattern matches only as a whole word: the checker wraps each pattern as `(?<![\w#])(?:PATTERN)(?![\w])`, with Unicode `\w`, so accented letters count as letters. The leading `#` exclusion lets channel names such as `#proximity` pass.
- **Acronyms are case-sensitive** ("possible" never matches `BLE`, "planning" never matches `LAN`). **Words are case-insensitive.**
- A term applies to both languages unless the table says *FR only*.

**The terms file.** The list is data, in `scripts/ci/jargon-terms.json` in each app. Its exact shape:

```json
{
  "format": "kodera-mobile-jargon-terms/1",
  "terms": [
    {
      "id": "api",
      "patterns": ["API"],
      "case_sensitive": true,
      "languages": ["en", "fr"],
      "reason": "Engineering term"
    }
  ]
}
```

- Each term has exactly these five keys. `id` matches `^[a-z][a-z0-9_]*$` and is unique. `patterns` is a non-empty list of Python regular expressions; a term matches when any of its patterns matches. `languages` is `["en", "fr"]` or `["fr"]`. `reason` is one line of at most 120 characters, printed after the colon in R2.
- Serialisation: UTF-8, two-space indent, keys in the order above, `terms` sorted by `id`, a final newline (`json.dumps(…, ensure_ascii=False, indent=2) + "\n"`). The checker refuses a file that is not byte-equal to its own re-serialisation, so formatting cannot drift.

**One list, two copies, checked.** Each checker reads its own app's copy, so a CI job never depends on the other app's tooling. Each checker also reads the other app's copy (`../android/scripts/ci/jargon-terms.json` from `apps/ios`, and the reverse) and **refuses unless the two files are byte-identical**, with the message `jargon-terms.json differs from apps/<other>/scripts/ci/jargon-terms.json`. Both mobile jobs check out the whole repository, and `ci-plan.py` starts the job of the app whose copy changed, so a one-sided edit fails in the same pull request. There is no hash pin to update.

| Id | Pattern(s) | Case | Why it is banned |
|---|---|---|---|
| `api` | `API` | sensitive | Engineering term |
| `apns_fcm` | `APNs`, `FCM` | sensitive | Push infrastructure |
| `backend_terms` | `slugs?`, `back-?end`, `payloads?`, `endpoints?`, `epochs?` | insensitive | Engineering terms |
| `binary_units` | `KiB`, `MiB`, `Kio`, `Mio` | sensitive | Binary units. `Ko`, `Mo`, `KB` and `MB` stay allowed |
| `ble` | `BLE` | sensitive | Radio acronym. "Bluetooth" is allowed |
| `bytes` | `octets?`, `bytes?` | insensitive | Raw size unit in prose |
| `canal` | `canal`, `canaux` | insensitive | The French glossary says salon |
| `crypto_acronyms` | `ES256`, `AAGUID`, `E2EE`, `MLS`, `HKDF`, `FIDO2?` | sensitive | Cryptography identifiers |
| `federation` | `f[ée]d[ée]r\w*` | insensitive | "federated", "fédéré", "fédération": protocol feature |
| `homeserver` | `home ?servers?`, `serveurs? d'accueil` | insensitive | Protocol architecture term |
| `keycloak` | `keycloak` | insensitive | Identity provider product name |
| `local_preview` | `aperçu local`, `local preview` | insensitive | States that a feature is a stub |
| `matrix` | `matrix(?:\.to)?` | insensitive | Protocol name. Members see channels, not "Matrix rooms" |
| `matrix_clients` | `tchap`, `cinny` | insensitive | Third-party client names in member copy. "Element" is not listed: it is an ordinary English word |
| `network_acronyms` | `LAN`, `mDNS`, `QUIC`, `DNS`, `HTTPS?` | sensitive | Network acronyms. "local network" and "réseau local" are allowed |
| `oauth` | `oauth` | insensitive | Protocol name |
| `oidc_pkce` | `OIDC`, `PKCE` | sensitive | Protocol acronyms |
| `olm` | `(?:meg)?olm` | insensitive | Encryption library names |
| `peers` | `peers?`, `pairs?` | insensitive | The glossary says "people around you" |
| `platform_frameworks` | `pushkit`, `callkit`, `livekit` | insensitive | Platform and vendor frameworks |
| `provision` | `\w*provision\w*` | insensitive | "unprovisioned", "non provisionné": deployment state, not member language |
| `proximity_fr` | `proximity` | insensitive, **FR only** | The French name is "Autour de moi". `#proximity` stays allowed as a channel name |
| `radar_beacon` | `radar`, `balises?`, `beacons?` | insensitive | The glossary says "Around me" |
| `room` | `rooms?(?!\s+(?-i:[A-HJ-Z]\|\d+)(?!\w))`, `salles?(?!\s+(?-i:[A-HJ-Z]\|\d+)(?!\w))` | insensitive | Chat-room jargon: the glossary says channel / salon. See the rule below |
| `sso` | `SSO` | sensitive | Acronym, no plain meaning for members |
| `sync` | `sync\w*`, `synchro\w*` | insensitive | Internal mechanism ("sync", "synchronising", "synchronisation") |
| `synapse` | `synapse` | insensitive | Server software name |
| `this_build` | `dans cette version`, `in this (?:build\|version)` | insensitive | Release-engineering wording |
| `token` | `tokens?`, `jetons?` | insensitive | Credential mechanism |
| `transport` | `transports?` | insensitive | Internal mechanism |
| `uri` | `URIs?` | sensitive | Engineering term |
| `uuid_mxid` | `UUIDs?`, `MXIDs?` | sensitive | Raw identifiers |
| `voip_webrtc` | `VoIP`, `WebRTC` | sensitive | Media stack acronyms |
| `webauthn` | `webauthn` | insensitive | Standard name. Members see "passkey" |
| `workspace_id` | `(?:workspace\|organi[sz]ation) id`, `identifiant (?:de l'\|d')(?:espace\|organisation)` | insensitive | A raw identifier field. Members type an address |

(In the table, `\|` is a regular-expression `|`, escaped for Markdown.)

**The `room` rule.** "Room" and "salle" are jargon when they stand for a chat room: "Room linked", "Salle associée", "#proximity room", "Audio room", "Room awaiting preparation". They are ordinary words when they name a **physical** room, and in product copy a physical room is followed by its designator: a capital letter or a number ("Salle B · café", "Room B · coffee", "salle 12"). So the term matches `room`, `rooms`, `salle` and `salles` **unless** the next word is one capital letter (other than `I`, which is an English pronoun) or a number. The designator test is case-sensitive (`(?-i:…)`) even though the word itself is not. Measured on both catalogues and on every target in `p0-copy-table.csv`: every chat-room use matches, and the one physical-room use (`proximity.voluntary_note_placeholder`) passes. A chat-room use that happens to be followed by a capital letter would slip through; it would also read oddly, and the glossary review of p0-copy catches it.

**Deliberately not banned** (written down so nobody adds them by reflex):
- "organisation" and "serveur": the glossary restricts them in signed-in screens, but the entry screen uses them correctly today. The glossary check (PLAT-10, Phase 1) handles them.
- "Bluetooth", "GPS", "Wi-Fi", "passkey" / "clé d'accès", "pseudonyme", "alias", "radio".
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
      "reason": "Existing copy, rewritten or deleted by p0-copy in wave V4.",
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
- **Seed:** this lane creates each file with exactly the findings at its merge base, all with the same `reason` and `decision` as the example above. If another V2 lane merges first, the lane rebases and regenerates the seed with the script it used, never by hand.
- **Waves V2 and V3:** entries may only be **removed**. Any lane whose change makes an entry stale removes it in the same pull request (rule 6 forces it). This is the only allowlist edit other lanes may make (README rule 3). Adding an entry needs a written Lead decision, quoted in `decision`.
- **Wave V4:** p0-copy empties both files (`"entries": []`). From then on, an entry needs a written decision of the Lead or the founder.

### 2.3 DEBUG-only exemption (Lead decision 2)

A key is **DEBUG-only** when at least one reference to it exists and **every** reference sits in DEBUG code. A DEBUG-only key is not checked. A key with no reference at all gets no exemption: it is checked like a release key. p0-copy deletes such keys.

The rule throughout: **whatever the checker cannot prove is DEBUG is release.** A mistake can only make the check stricter.

**iOS: a small Swift lexer, then the directive stack.**
- Sources: every `*.swift` under `App/`, except `App/Generated/`. This is the same tree the checker already scans.
- **Lexing.** The checker reads each file once, character by character, with these states: code; line comment (`//` to end of line); block comment (`/*` … `*/`, **nested**, as Swift allows); string literal (`"…"`, with `\` escapes and `\(…)` interpolation, whose parentheses are tracked so the string resumes after the matching `)`); multi-line string (`"""` … `"""`); raw strings (`#"…"#`, `##"…"##`, and their multi-line forms, closed only by the same number of `#`). Comments and string contents are never read as directives or as code.
- **Directives.** A `#if`, `#elseif`, `#else` or `#endif` counts only when it is the first token of a line **in the code state**. A `#if DEBUG` inside a comment or a string is text, not a directive.
- **References.** A reference is a complete, non-interpolated **string literal in the code state** whose content equals a catalogue key. A key written inside a comment is not a reference. The current prefix-based pattern (`check-app-resources.py:572`, `[a-z0-9_.]+`) misses the four `preferences.preset-*` keys; the lexer approach removes that gap, because it compares whole literals with the catalogue.
- **The stack.** `#if DEBUG` (exact condition after whitespace is trimmed) pushes a DEBUG frame. Any other `#if …` pushes a non-DEBUG frame: `!DEBUG`, `DEBUG && X` and `DEBUG || X` are all non-DEBUG. `#elseif` or `#else` turns the current frame non-DEBUG. `#endif` pops. A literal is DEBUG when **any** frame on the stack is DEBUG; a nested `#if os(iOS)` inside `#if DEBUG` stays DEBUG.
- **Fail closed.** An unbalanced `#if` / `#endif`, an unterminated comment or string, or an interpolation the lexer cannot close is a refusal ("cannot read <file>:<line>"), never a skip. A file the lexer refuses fails the check; it is never treated as DEBUG.
- Consequence: wrapping a whole file in `#if DEBUG` (p0-shell) makes every key used only there DEBUG-only. A `#if DEBUG … #else` branch is release code.

**Android: the source set decides, after comments are removed.**
- Sources: `app/src/main/**`, `app/src/debug/**` and `app/src/release/**`. Test source sets (`test*`, `androidTest*`) and the library modules `client` and `domain`, which have no `R`, are not read.
- **Lexing.** In `.kt` files the checker removes comments first (`//`, and `/* */`, nested as Kotlin allows), with string literals (`"…"`, `"""…"""`) tracked so that `//` inside a string is not a comment. In `.xml` files it removes `<!-- -->` comments.
- References: in `.kt` code, `R.string.<key>`, `R.plurals.<key>` and `R.array.<key>`; in `.xml` files other than `res/values*/strings.xml`, `@string/<key>`, `@plurals/<key>` and `@array/<key>`. A reference written inside a Kotlin string literal still counts. It can only make a key release, which is the safe direction.
- A key is DEBUG-only when every reference is under `app/src/debug/`.
- **`BuildConfig.DEBUG` branches in `app/src/main` do not count as DEBUG.** The checker cannot prove them, and the release build would keep the resource.
- The checker refuses anything that could hide a reference, anywhere in `app/src/**` outside tests:
  - `getIdentifier(`, a dynamic lookup;
  - a static import of the resource classes: `import io.kodera.android.R.string`, `R.plurals`, `R.array`, or `import io.kodera.android.R.*` and their `.*` forms, which would allow `string.<key>` without the `R.` prefix.
- Consequence: p0-shell moves the test-card composables to `app/src/debug/`, so their keys become DEBUG-only.

Lead decision 2 accepts that DEBUG-only strings still ship in the release catalogues. The code that displays them does not ship.

### 2.4 Where it runs

- Inside `apps/ios/scripts/ci/check-app-resources.py`, which `.github/workflows/ci-mobile.yml:29-34` runs in the step "Verify iOS app resources", after its self-test.
- Inside `apps/android/scripts/ci/check-app-resources.py`, which `ci-mobile.yml:101-109` runs in "Verify Android app resources & unit tests", after its self-test.
- `scripts/ci/ci-plan.py:49-52` already starts the mobile jobs for any path under `apps/ios/` or `apps/android/`, so the term and allowlist files are covered. **No workflow or plan file changes.**
- Locally: `cd apps/ios && python3 scripts/ci/check-app-resources.py`, and the same in `apps/android`.

### 2.5 Android window colour (for p0-theme)

R4. The Android checker's approved colour palette (`LAUNCHER_COLORS`, `apps/android/scripts/ci/check-app-resources.py:135-138`, enforced by `launcher_icon_findings`, `:528-540`) gains **exactly one** entry: `window_background` = `#08090A`. Nothing else in that rule changes: `res/values/colors.xml` must still hold exactly the approved entries, with no other colour file. The entry exists for [p0-theme](p0-theme.md) R3, which merges after this lane in wave V2 (README rule 3). Until p0-theme merges, `colors.xml` holds only the two launcher colours, so the rule accepts the palette **with or without** `window_background`, and nothing else. The lane may rename the constant (for example `APPROVED_COLORS`) and its message, as long as the check is otherwise unchanged.

## 3. Out of scope

- Changing any string, key or code that displays copy (p0-copy).
- The cross-platform parity check and the glossary file (PLAT-10 and PLAT-12, Phase 1).
- A binary guard that DEBUG tables are absent from the release artefacts (Phase 1, with the debug string tables).
- The dead-key rule (p0-copy R2, wave V4). This lane exposes the reference sets it needs.
- Web copy.

## 4. Files allowed

| iOS (`apps/ios/`) | Android (`apps/android/`) |
|---|---|
| `scripts/ci/check-app-resources.py` | `scripts/ci/check-app-resources.py` |
| `scripts/ci/check-app-resources.selftest.sh` | `scripts/ci/check-app-resources.selftest.sh` |
| `scripts/ci/jargon-terms.json` (new) | `scripts/ci/jargon-terms.json` (new, byte-identical) |
| `scripts/ci/jargon-allowlist.json` (new) | `scripts/ci/jargon-allowlist.json` (new) |
| `docs/DEVELOPMENT.md` (one paragraph on the check) | `docs/DEVELOPMENT.md` (the same) |

In this wave no other lane touches these files: p0-testinfra merged in V1, and p0-theme edits no checker. p0-theme's Android pull request merges **after** this one (README rule 3), because it adds the `window_background` colour that R4 admits. The checkers then go to p0-copy (V4) and p0-en-fallback (V5).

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
   9. "Salle B · café", "Room B · coffee" and "salle 12" pass; "Room linked", "Salle associée", "#proximity room" and "the room I made" fail;
   10. a stale allowlist entry, an unknown term id, an unknown key and an unsorted list each fail;
   11. the two `jargon-terms.json` copies differing by one byte fails, in each checker; a copy that is not in canonical serialisation fails;
   12. a hyphenated key referenced only from DEBUG code is found;
   13. (iOS, lexer) each of these fixtures keeps a release reference **checked**: a `#if DEBUG` … `#endif` pair written inside a `/* */` block comment around the reference; the same pair inside a `//` comment; the same pair inside a `"""` multi-line string; the same pair inside a raw string `#"…"#`; a nested `/* /* */ */` comment that contains `#endif`;
   14. (iOS, lexer) a key that appears only in a comment counts as unreferenced, and an unterminated string or comment is refused;
   15. (Android) `getIdentifier(` fails; `import io.kodera.android.R.string` and `import io.kodera.android.R.*` fail; a `BuildConfig.DEBUG` branch in `src/main` is not exempt; an `R.string.<key>` inside a `/* */` comment in `src/main` does not count as a reference;
   16. a banned term in an `InfoPlist.xcstrings` value fails;
   17. (Android, R4) `colors.xml` with the two launcher colours passes; adding `window_background` = `#08090A` passes; `window_background` with any other value (for example `#08090B`) fails; any other extra colour fails.
3. Neither workflow file nor `ci-plan.py` changes.
4. The two `jargon-terms.json` files are byte-identical.

## 7. Tests to add

The self-test cases in section 6 item 2, in each app's `check-app-resources.selftest.sh`.

## 8. Security notes

None. The check reads tracked files only, has no network access and adds no dependency.
