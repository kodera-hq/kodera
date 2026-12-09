# p0-en-fallback: English as the fallback language

Status: Planned. Wave V5. This is the **last** pull request on each platform (Lead decision 6), because it rewrites whole catalogue files.

## 1. Problem

Findings: COPY-02, AND-18.

What a member sees today: a phone set to German, Spanish, Italian or any language other than French or English shows the app **in French**.
- iOS: `CFBundleDevelopmentRegion` is `fr` (`App/Info.plist:5-6`). Both catalogues have `"sourceLanguage": "fr"`. The checker enforces the catalogues' source language (`scripts/ci/check-app-resources.py:62`, `SOURCE_LANGUAGE = "fr"`, checked at `:552` and `:605`, with the "French-source" message at `:606`). It never reads `CFBundleDevelopmentRegion`, which is what decides the fallback.
- Android: `res/values/` is French and `res/values-en/` is English. The checker enforces it (`scripts/ci/check-app-resources.py:81`, `CATALOGUES = ("values", "values-en")`, and the `PINNED_COPY` entries at `:89-111`).

## 2. Required behaviour (iOS and Android)

R1. A device whose preferred languages contain neither French nor English shows the app in **English**. A device that prefers French shows French. A device that prefers English shows English. Mixed lists follow the platform's usual order.

R2. iOS:
- `App/Info.plist` `CFBundleDevelopmentRegion` becomes `en`.
- `Localizable.xcstrings` and `InfoPlist.xcstrings` get `"sourceLanguage": "en"`. Each key keeps both its `en` and `fr` units, unchanged in meaning: only which one is the source changes.
- The checker: `SOURCE_LANGUAGE = "en"`, and the `InfoPlist.xcstrings` message reads "English-source". It **also refuses** an `App/Info.plist` whose `CFBundleDevelopmentRegion` is not `SOURCE_LANGUAGE` (`Info.plist CFBundleDevelopmentRegion must be en`), so the fallback cannot regress while the catalogues stay English-source.
- The conversion is done **by a script** run once, whose code is in the pull request description. It is never done by hand. The script proves that, for every key, the set of (language, value) pairs is identical before and after.

R3. Android:
- `res/values/strings.xml` becomes the English catalogue, and `res/values-fr/strings.xml` the French one. Rename with `git mv` so the history follows.
- Add `res/xml/locales_config.xml` (en, fr) and `android:localeConfig="@xml/locales_config"` on `<application>`, for the per-app language setting on Android 13 and later.
- Add `androidResources { localeFilters += listOf("en", "fr") }`, or the equivalent the pinned AGP supports.
- The checker:
  - `CATALOGUES = ("values", "values-fr")`;
  - the `PINNED_COPY` folder names and the missing-key messages (`:357-358`) follow;
  - `APPLICATION_ATTRIBUTES` admits exactly `localeConfig`;
  - the jargon check's French-only term (`proximity_fr`) applies to `values-fr`.
- The French-only rule of the jargon check must follow the language, not the folder name. The checker maps each folder to its language in one table.

R4. No value changes in this pull request. The diff moves or relabels strings only, plus the configuration above. Any copy change belongs to p0-copy.

R5. Every other pull request that touches a catalogue merges before this one, or rebases after it by re-running the conversion. Nobody merges a catalogue conflict by hand.

## 3. Out of scope

- Any wording change (p0-copy). An in-app language picker. Languages other than French and English.
- Core's `Me.locale`, which does not drive the app's language.

## 4. Files allowed

| iOS (`apps/ios/`) | Android (`apps/android/`) |
|---|---|
| `App/Info.plist` (`CFBundleDevelopmentRegion` only) | `app/src/main/res/values/strings.xml` → English; `app/src/main/res/values-en/strings.xml` → `values-fr/strings.xml` |
| `App/Resources/Localizable.xcstrings`, `App/Resources/InfoPlist.xcstrings` | `app/src/main/res/xml/locales_config.xml` (new), `app/src/main/AndroidManifest.xml` (`android:localeConfig` only) |
| `scripts/ci/check-app-resources.py`, `.selftest.sh` | `app/build.gradle.kts` (`localeFilters` only) |
| `project.yml`, only if XcodeGen needs `options.developmentLanguage: en` for the generated project to agree | `scripts/ci/check-app-resources.py`, `.selftest.sh`, `check-app-resources.merged-fixture.xml` |

## 5. Strings

No new key, no changed value.

## 6. Acceptance criteria

1. iOS host test (`FallbackLanguageTests`, new), which **fails on `main` today**:
   - `Bundle.main.developmentLocalization == "en"` (today `"fr"`);
   - the table a device with no matching language falls back to is English: load `Bundle(path: Bundle.main.path(forResource: Bundle.main.developmentLocalization, ofType: "lproj")!)` and check that `localizedString(forKey: "session.sign_out", value: nil, table: nil)` equals the English catalogue value (today it returns the French one).
   `Bundle.preferredLocalizations(from:forPreferences:)` is **not** used as evidence: it chooses from the array it is given and ignores the development region, so it returns `["en"]` for `["de-DE"]` even before the change.
2. Android: Robolectric tests with `@Config(qualifiers = "de")` resolve a sample key to its English value, with `fr` to French, and with `en` to English. The `de` case **fails on `main` today**, because `values/` is French. These use the p0-testinfra harness.
3. Checker self-test: `CFBundleDevelopmentRegion` set to `fr` while the catalogues are English-source fails, with the message of R2.
4. The conversion script's equality proof is attached. Checkers pass. The release merged manifest differs from before only by `android:localeConfig`.
5. Visual proof: `p0-en-fallback-<platform>-entry-de-dark.png` (device in German, app in English) and `-fr-dark.png`.

## 7. Tests to add

The tests in criteria 1 and 2, in new files. Checker self-test cases: a `values-fr` catalogue missing a key; a source language other than `en`; a `CFBundleDevelopmentRegion` other than `en` (criterion 3); an unexpected application attribute.

## 8. Security notes

The `PINNED_COPY` values stay word for word. Only their folder labels change on Android.
