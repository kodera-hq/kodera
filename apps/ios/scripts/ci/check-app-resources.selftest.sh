#!/usr/bin/env bash
# Proves the app resource check can fail, and that each guard fails for its own
# reason.
#
# Every case asserts the MESSAGE, the number of findings and the exit status.
# One bit cannot tell the guards apart: a run where every guard but one works
# would otherwise look the same as a run where all of them do. The finding
# count keeps each mutation surgical, so a case cannot pass on a message some
# other guard happened to print.
#
# Each case mutates a COPY of App/, AppTests/, Config/, project.yml and the Swift
# package manifests and sources in a scratch directory, never the tree.

set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
root="$(cd "$here/../.." && pwd)"
check="$here/check-app-resources.py"
# Regenerate only the frozen merge-base findings; never seed from working copy edits.
if [ "${1:-}" = "--seed-merge-base" ]; then
  python3 - "$root" <<'JARGON_SEED'
import json, pathlib, runpy, subprocess, sys, tempfile

root = pathlib.Path(sys.argv[1])
platform = root.name
repo = root.parent.parent
base = subprocess.check_output(["git", "merge-base", "HEAD", "main"], cwd=repo, text=True).strip()
gate = runpy.run_path(str(root / "scripts/ci/check-app-resources.py"))
with tempfile.TemporaryDirectory(prefix="jargon-seed-") as temporary:
    scratch = pathlib.Path(temporary) / platform
    prefix = f"apps/{platform}/"
    paths = subprocess.check_output(["git", "ls-tree", "-r", "--name-only", base, "--", prefix], cwd=repo, text=True).splitlines()
    for name in paths:
        relative = name.removeprefix(prefix)
        wanted = ((relative.startswith("App/") and relative.endswith(".swift") and not relative.startswith("App/Generated/"))
                  or relative in ("App/Resources/Localizable.xcstrings", "App/Resources/InfoPlist.xcstrings")) if platform == "ios" else (
                      relative.startswith("app/src/") and relative.endswith((".kt", ".xml")))
        if wanted:
            destination = scratch / relative
            destination.parent.mkdir(parents=True, exist_ok=True)
            destination.write_bytes(subprocess.check_output(["git", "show", f"{base}:{name}"], cwd=repo))
    terms = gate["jargon_terms"](root)
    keys, values = gate["jargon_catalogues"](scratch)
    references = gate["jargon_references"](scratch)
    debug = {key for key, uses in references.items() if uses == {True}}
    hits = gate["jargon_matches"](values, debug, terms)
entries = [dict(key=key, language=language, term=term,
                reason="Existing copy, rewritten or deleted by p0-copy in wave V4.",
                decision="docs/mobile/specs/p0-jargonci.md §2.2 seed") for key, language, term in sorted(hits)]
(root / "scripts/ci/jargon-allowlist.json").write_bytes(gate["canonical_json"](
    dict(format="kodera-mobile-jargon-allowlist/1", entries=entries)))
print(f"{platform}: merge base {base}; {len({key for key, _, _ in hits})} release keys; {len(hits)} seed entries; {len(debug & keys)} DEBUG-only catalogue keys")
JARGON_SEED
  exit 0
fi

# Small isolated policy fixtures also exercise the public exit/summary path.
jargon_selftests() {
  python3 - "$check" "$root" "ios" <<'JARGON_TESTS'
import contextlib, copy, io, json, pathlib, runpy, shutil, sys, tempfile

check, source, platform = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2]), sys.argv[3]
g = runpy.run_path(str(check))
main_globals = g["main"].__globals__
main_globals["findings"] = g["jargon_findings"]
terms_raw = (source / "scripts/ci/jargon-terms.json").read_bytes()
terms = json.loads(terms_raw)["terms"]
other = "android" if platform == "ios" else "ios"
cases = 0

with tempfile.TemporaryDirectory(prefix="jargon-selftest-") as temporary:
    root = pathlib.Path(temporary) / platform
    peer = root.parent / other / "scripts/ci/jargon-terms.json"
    def write(path, text):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
    def dump(path, value):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(g["canonical_json"](value))
    def reset(value="Welcome", language="fr", key=None):
        if root.exists():
            shutil.rmtree(root)
        key = key or ("fixture.copy" if platform == "ios" else "fixture_copy")
        write(root / "scripts/ci/jargon-terms.json", terms_raw.decode())
        write(peer, terms_raw.decode())
        dump(root / "scripts/ci/jargon-allowlist.json", dict(format="kodera-mobile-jargon-allowlist/1", entries=[]))
        if platform == "ios":
            entries = {key: {"localizations": {lang: {"stringUnit": {"value": value if lang == language else "Welcome"}} for lang in ("en", "fr")}}}
            dump(root / "App/Resources/Localizable.xcstrings", {"strings": entries})
            dump(root / "App/Resources/InfoPlist.xcstrings", {"strings": {}})
        else:
            import xml.etree.ElementTree as ET
            for folder, lang in (("values", "fr"), ("values-en", "en")):
                doc = ET.Element("resources")
                ET.SubElement(doc, "string", name=key).text = value if lang == language else "Welcome"
                write(root / f"app/src/main/res/{folder}/strings.xml", ET.tostring(doc, encoding="unicode"))
        return key
    def expect(label, count=0, message=None, gate=None, argv=None):
        global cases
        if gate:
            main_globals["findings"] = gate
        output = io.StringIO()
        try:
            with contextlib.redirect_stdout(output):
                status = g["main"](argv if argv is not None else [str(check), str(root)])
        finally:
            main_globals["findings"] = g["jargon_findings"]
        lines = output.getvalue().splitlines()
        errors = [line for line in lines if line.startswith("::error::")]
        assert status == (1 if count else 0), (label, status, lines)
        assert len(errors) == count, (label, count, lines)
        assert lines[-1] == (f"{count} app resource finding(s)" if count else "app resources are complete and match their pins"), (label, lines)
        if message:
            assert any(message in line for line in errors), (label, message, lines)
        cases += 1
    def reference(key, debug=False, text=None, source_set=None):
        if platform == "ios":
            text = text if text is not None else f'let title = "{key}"\n'
            if debug:
                text = "#if DEBUG\n" + text + "#endif\n"
            write(root / "App/Fixture.swift", text)
        else:
            text = text if text is not None else f"val title = R.string.{key}\n"
            write(root / f"app/src/{source_set or ('debug' if debug else 'main')}/kotlin/Fixture.kt", text)
    def entry(key, language="fr", term="matrix"):
        return dict(key=key, language=language, term=term, reason="Fixture decision.", decision="docs/mobile/specs/p0-jargonci.md §2.2 seed")
    def allow(entries):
        dump(root / "scripts/ci/jargon-allowlist.json", dict(format="kodera-mobile-jargon-allowlist/1", entries=entries))

    # The documented app-directory command supplies either no root or ".".
    # Path(".").parent is still ".", so peer lookup must resolve it first.
    import os
    reset()
    previous = pathlib.Path.cwd()
    try:
        os.chdir(root)
        expect("implicit app-directory root", argv=[str(check)])
        expect("explicit dot root", argv=[str(check), "."])
    finally:
        os.chdir(previous)

    # Every banned term has independent positive and negative policy cases on
    # each platform, with literal examples independent from its regex source.
    examples = {
        "api": ("API", "api"), "apns_fcm": ("APNs FCM", "apns fcm"),
        "backend_terms": ("slug backend payload endpoint epoch", "sluggish back end"),
        "binary_units": ("KiB MiB Kio Mio", "Ko Mo KB MB"), "ble": ("BLE", "ble possible Bluetooth"),
        "bytes": ("octets bytes", "octetstream bytestream"), "canal": ("Canal canaux", "canalisation"),
        "crypto_acronyms": ("ES256 AAGUID E2EE MLS HKDF FIDO FIDO2", "es256 aaguid e2ee mls hkdf fido2"),
        "federation": ("fédéré federated fédération", "confédéré"),
        "homeserver": ("homeserver home servers serveur d’accueil", "serveur home service"),
        "keycloak": ("Keycloak", "Keycloakish"), "local_preview": ("aperçu local local preview", "aperçu partagé preview local"),
        "matrix": ("Matrix matrix.to", "matrices Matrixian"), "matrix_clients": ("Tchap Cinny", "Element Bonjour"),
        "network_acronyms": ("LAN mDNS QUIC DNS HTTP HTTPS", "lan mdns planning local network réseau local"),
        "oauth": ("OAuth", "oauthish"), "oidc_pkce": ("OIDC PKCE", "oidc pkce"),
        "olm": ("olm megolm", "olmes"), "peers": ("peer peers pair pairs", "peering paired"),
        "platform_frameworks": ("PushKit CallKit LiveKit", "pushkitchen callkitchen livekitchen"),
        "provision": ("unprovisioned provisionné", "prepared"), "proximity_fr": ("Quitter Proximity", "#proximity"),
        "radar_beacon": ("radar balises beacon", "radars balisette beaconing"),
        "room": ("Room linked Salle associée", "Salle B · café Room B · coffee salle 12"),
        "sso": ("SSO", "sso"), "sync": ("sync synchronising synchronisation synchro", "async"),
        "synapse": ("Synapse", "synapses"), "this_build": ("dans cette version in this build in this version", "this version"),
        "token": ("tokens jeton", "tokeniser"), "transport": ("Transport transports", "transportation"),
        "uri": ("URI URIs", "uri"), "uuid_mxid": ("UUID UUIDs MXID MXIDs", "uuid mxid"),
        "voip_webrtc": ("VoIP WebRTC", "voip webrtc"), "webauthn": ("WebAuthn", "passkey clé d’accès"),
        "workspace_id": ("workspace id organisation id organization id identifiant de l’espace identifiant d’organisation", "workspace address")
    }
    assert set(examples) == {term["id"] for term in terms}
    for identity, (positive, negative) in examples.items():
        import re
        term = next(term for term in terms if term["id"] == identity)
        for pattern in term["patterns"]:
            assert re.search(r"(?<![\w#])(?:" + pattern + r")(?![\w])", g["normalise_jargon"](positive),
                             0 if term["case_sensitive"] else re.IGNORECASE), (identity, pattern, "missing positive example")
        reset(positive)
        expect(f"{identity} positive", 1, f"[{identity}]")
        reset(negative)
        expect(f"{identity} negative")
    for lang in ("fr", "en"):
        key = reset("Matrix", lang)
        expect(f"release {lang}", 1, f'{key} ({lang}) uses "Matrix" [matrix]: Protocol name')
    key = reset("Matrix")
    reference(key, debug=True)
    expect("DEBUG only")
    if platform == "ios":
        reference(key, text=f'#if DEBUG\nlet a = "{key}"\n#endif\nlet b = "{key}"\n')
    else:
        reference(key)
    expect("DEBUG and release", 1, "[matrix]")
    key = reset("Matrix")
    key = reset("Matrix", key="preferences.preset-test" if platform == "ios" else "preferences_preset_test")
    reference(key, debug=True)
    expect("hyphenated key found in DEBUG")
    for value, lang, count in [("#proximity", "fr", 0), ("Quitter Proximity", "fr", 1), ("Proximity", "en", 0),
                                ("possible planning", "fr", 0), ("BLE LAN", "fr", 2),
                                ("Salle B · café", "fr", 0), ("Room B · coffee", "en", 0), ("salle 12", "fr", 0),
                                ("Room linked", "en", 1), ("Salle associée", "fr", 1), ("#proximity room", "fr", 1),
                                ("the room I made", "en", 1), ("room b", "en", 1), ("room BB", "en", 1)]:
        reset(value, lang)
        expect(value, count, "uses" if count else None)
    for value in ["serveur d’accueil", r"serveur d\'accueil", "fédération", "fe\u0301de\u0301ration", r"local\nMatrix", "local%1$spreview", "local%1$dpreview", "local%dpreview", "local%@preview", "local%lldpreview", "local%%preview"]:
        reset(value)
        expect("normalisation " + value, 1, "uses")
    # Real placeholders always become spaces, even beside units or after digits.
    for value, lang, term in [
        ("%dKiB", "en", "binary_units"), ("%.1fMiB", "en", "binary_units"),
        ("%lldKio", "fr", "binary_units"), ("Size: %dKiB", "en", "binary_units"),
        ("Taille : %lldMio", "fr", "binary_units"), ("%doctets", "fr", "bytes"),
        ("%dbytes", "en", "bytes"), ("%sMatrix", "en", "matrix"),
        ("(%sBLE)", "en", "ble"), ("%drooms", "en", "room"), ("%dsalles", "fr", "room"),
        ("Step 1 %sMatrix", "en", "matrix"), ("Étape 1 %doctets", "fr", "bytes"),
        ("v2%sMatrix", "en", "matrix"), ("local %@preview", "en", "local_preview"),
        ("local %1$spreview", "en", "local_preview"), ("aperçu %@local", "fr", "local_preview"),
        ("in this %@build", "en", "this_build"), ("dans cette %1$sversion", "fr", "this_build"),
        ("home %@server", "en", "homeserver"),
    ]:
        reset(value, lang)
        expect("round3 adjacent placeholder " + value, 1, f"[{term}]")
    # Cover positional arguments, flags, width, precision and length modifiers.
    for placeholder in ("%@", "%d", "%lld", "%1$s", "%1$d", "%%", "%-8s", "%+d",
                        "%#08x", "%08.2f", "%*.3f", "%.*f", "%hhd", "%hd", "%ld",
                        "%jd", "%zd", "%td", "%Lf", "%1$-08.2lld"):
        value = "local " + placeholder + "preview"
        assert g["normalise_jargon"](value) == "local preview", value
        reset(value, "en")
        expect("round3 placeholder family " + placeholder, 1, "[local_preview]")
    for value, lang, normalised, term in [
        ("15 % Matrix", "en", "15 % Matrix", "matrix"),
        ("100% API", "en", "100% API", "api"),
        ("Contenu 100 % local", "fr", "Contenu 100 % local", None),
        ("15 % possible", "fr", "15 % possible", None),
        ("100% planning", "en", "100% planning", None),
    ]:
        assert g["normalise_jargon"](value) == normalised, value
        reset(value, lang)
        expect("round3 prose percentage " + value, 1 if term else 0, f"[{term}]" if term else None)
    # Percentages in prose must never consume the start of a banned word.
    for value, lang, term in [
        ("Contenu 100 % synchronisé", "fr", "sync"),
        ("Batterie à 15 % dans cette version", "fr", "this_build"),
        ("100% in this build", "en", "this_build"),
        ("100% synced", "en", "sync"), ("100 % fédéré", "fr", "federation"),
        ("15 % canaux actifs", "fr", "canal"), ("15 % salles actives", "fr", "room"),
        ("15% peers nearby", "en", "peers"), ("15 % octets libres", "fr", "bytes"),
        ("100% API compatible", "en", "api"), ("100 % aperçu local", "fr", "local_preview"),
        ("100% local preview", "en", "local_preview"), ("% pairs", "fr", "peers"),
        ("% octets", "fr", "bytes"), ("% fédéré", "fr", "federation"), ("%API", "en", "api"),
        ("texte%dans cette version", "fr", "this_build"), ("text%in this build", "en", "this_build"),
        ("text%API", "en", "api"), ("text%synced", "en", "sync"),
    ]:
        reset(value, lang)
        expect("round2 percentage " + value, 1, f"[{term}]")
    for value in ("local%1$spreview", "local%1$dpreview", "local%dpreview", "local%@preview", "local%lldpreview", "local%%preview"):
        assert g["normalise_jargon"](value) == "local preview", value
    if platform == "android":
        for value, term in [(r"M\u0061trix", "matrix"), (r"home\tserver", "homeserver"),
                            (r"local\@Matrix", "matrix"), (r"local\?Matrix", "matrix"),
                            (r"\u0023proximity room", "room")]:
            reset(value)
            expect("round2 Android escape " + value, 1, f"[{term}]")
        reset(r"\u0023proximity")
        expect("round2 Android escaped channel")
        assert g["normalise_jargon"](r"local\@Matrix") == "local@Matrix"
        # Replacement values must not be decoded a second time.
        assert g["normalise_jargon"](r"M\\u0061trix") == r"M\u0061trix"
        assert g["normalise_jargon"](r"\u005cu0061") == r"\u0061"
    # Acronyms remain case-sensitive and keep Unicode word boundaries.
    for value, term in [("APIs", "api"), ("SSOs", "sso"), ("LANs", "network_acronyms")]:
        reset(value)
        expect("round2 acronym plural " + value, 1, f"[{term}]")
        reset(value.lower())
        expect("round2 acronym lowercase " + value)
        reset("é" + value + "é")
        expect("round2 acronym boundary " + value)
    for space in ("\u00a0", "\u202f", "\t"):
        for words, term in [("home server", "homeserver"), ("aperçu local", "local_preview"),
                            ("dans cette version", "this_build")]:
            reset(words.replace(" ", space))
            expect("round2 Unicode whitespace " + repr(space) + words, 1, f"[{term}]")
    reset("xMatrix Matrixé #Matrix")
    expect("Unicode boundaries")

    key = reset("Matrix")
    allow([entry(key)])
    expect("exact allowance")
    allow([])
    expect("removed allowance", 1, "[matrix]")
    key = reset()
    allow([entry(key)])
    expect("stale", 1, "stale allowlist entry: remove it")
    reference(key, debug=True)
    expect("DEBUG stale", 1, "stale allowlist entry: remove it")
    key = reset()
    for label, change, message in [
        ("unknown term", dict(term="missing"), "unknown term id"),
        ("unknown key", dict(key="missing"), "unknown key"),
        ("invalid language", dict(language="de"), "language must be fr or en"),
        ("empty reason", dict(reason=""), "reason and decision"),
        ("multiline decision", dict(decision="Lead decision 1\n2"), "reason and decision"),
        ("long reason", dict(reason="x" * 201), "reason and decision"),
        ("unwritten decision", dict(decision="approved"), "decision must name")]:
        allow([{**entry(key), **change}])
        expect(label, 1, message)
    allow([entry(key, "fr"), entry(key, "en")])
    expect("unsorted", 1, "entries must be sorted")
    allow([entry(key), entry(key)])
    expect("duplicate", 1, "duplicate entry")
    allow([{**entry(key), "extra": True}])
    expect("allowlist fields", 1, "exactly the five")
    dump(root / "scripts/ci/jargon-allowlist.json", dict(format="wrong", entries=[]))
    expect("allowlist format", 1, "invalid format")
    reset()
    write(peer, terms_raw.decode() + " ")
    expect("other copy differs by one byte", 1, f"jargon-terms.json differs from apps/{other}/scripts/ci/jargon-terms.json")
    for label, mutation, message in [
        ("noncanonical whitespace", lambda d: json.dumps(d), "noncanonical serialisation"),
        ("noncanonical order", lambda d: g["canonical_json"]({"terms": d["terms"], "format": d["format"]}).decode(), "noncanonical serialisation"),
        ("unsorted terms", lambda d: g["canonical_json"]({**d, "terms": list(reversed(d["terms"]))}).decode(), "noncanonical serialisation")]:
        raw = mutation(json.loads(terms_raw))
        write(root / "scripts/ci/jargon-terms.json", raw)
        write(peer, raw)
        expect(label, 1, message)
    for label, change, message in [
        ("term extra field", dict(extra=1), "exactly the five"),
        ("term duplicate id", dict(id=terms[1]["id"]), "invalid or duplicate term id"),
        ("term invalid id", dict(id="*"), "invalid or duplicate term id"),
        ("term empty patterns", dict(patterns=[]), "invalid fields"),
        ("term regex", dict(patterns=["["]), "invalid pattern"),
        ("term case type", dict(case_sensitive=1), "invalid fields"),
        ("term languages", dict(languages=["en"]), "invalid fields"),
        ("term reason", dict(reason="x" * 121), "invalid fields")]:
        data = json.loads(terms_raw)
        data["terms"][0].update(change)
        raw = g["canonical_json"](data).decode()
        write(root / "scripts/ci/jargon-terms.json", raw)
        write(peer, raw)
        expect(label, 1, message)

    if platform == "ios":
        key = "fixture.copy"
        fixtures = [
            ("else release", f'#if DEBUG\n#else\nlet a = "{key}"\n#endif\n', 1),
            ("elseif release", f'#if DEBUG\n#elseif DEBUG\nlet a = "{key}"\n#endif\n', 1),
            ("comment before directive", f'/* prefix */ #if DEBUG\nlet a = "{key}"\n#endif\n', 0),
            ("comment before endif", f'#if DEBUG\nlet a = "{key}"\n/* prefix */ #endif\nlet b = "{key}"\n', 1),
            ("nested DEBUG", f'#if DEBUG\n#if os(iOS)\nlet a = "{key}"\n#endif\n#endif\n', 0),
            ("complex condition", f'#if DEBUG && FEATURE\nlet a = "{key}"\n#endif\n', 1),
            ("or condition", f'#if DEBUG || FEATURE\nlet a = "{key}"\n#endif\n', 1),
            ("negated DEBUG", f'#if !DEBUG\nlet a = "{key}"\n#endif\n', 1),
            ("unbalanced if", f'#if DEBUG\nlet a = "{key}"\n', 1),
            ("unbalanced endif", '#endif\n', 1),
            ("unbalanced else", '#else\n', 1),
            ("block directive text", f'/* #if DEBUG */\nlet a = "{key}"\n/* #endif */\n', 1),
            ("line directive text", f'// #if DEBUG\nlet a = "{key}"\n// #endif\n', 1),
            ("multiline directive text", f'let text = """\n#if DEBUG\n#endif\n"""\nlet a = "{key}"\n', 1),
            ("raw directive text", f'let text = #"#if DEBUG #endif"#\nlet a = "{key}"\n', 1),
            ("raw multiline directive text", f'let text = ##"""\n#if DEBUG\n#endif\n"""##\nlet a = "{key}"\n', 1),
            ("nested block directive text", f'/* outer /* inner */\n#if DEBUG\n*/\nlet a = "{key}"\n/* #endif */\n', 1),
            ("round2 directive block tail", f'#if DEBUG\n#endif /*\n#if DEBUG\n*/\nlet a = "{key}"\n#if DEBUG /*\n#endif\n*/\n#endif\n', 1),
            ("round2 else block tail", f'#if false\n#else /*\n#endif\n#if DEBUG\n*/\nlet a = "{key}"\n#endif\n', 1),
            ("round2 elseif block tail", f'#if DEBUG\n#elseif false /*\n#endif\n#if DEBUG\n*/\nlet a = "{key}"\n#endif\n', 1),
            ("round2 DEBUG line comment", f'#if DEBUG // note\nlet a = "{key}"\n#endif\n', 0),
            ("round2 DEBUG block comment", f'#if /* note */ DEBUG\nlet a = "{key}"\n#endif\n', 0),
            ("round2 unterminated directive comment", '#if DEBUG\n#endif /* unterminated', 1),
            ("round2 raw quote literal", f'let quote = #"""#\n#if DEBUG\nlet a = "{key}"\n#endif\n', 0),
            ("round2 raw quotes hide release", f'let q1 = #"""#\nlet a = "{key}"\nlet q2 = #"""#\n#if DEBUG\nlet b = "{key}"\n#endif\n', 1),
            ("round2 double hash quote", f'let quote = ##"""##\n#if DEBUG\nlet a = "{key}"\n#endif\n', 0),
            ("round2 raw multiline quote content", f'let quote = #"""\n"quoted"\n#if DEBUG\n#endif\n"""#\nlet a = "{key}"\n', 1),
            ("comment only unreferenced", f'#if DEBUG\n// "{key}"\n#endif\n', 1),
            ("unterminated string", 'let a = "', 1),
            ("unterminated comment", '/* /* */', 1),
            ("unterminated interpolation", 'let a = "value \\(foo(', 1),
            ("interpolated outer is no key", f'#if DEBUG\nlet a = "{key}\\(42)"\n#endif\n', 1),
            ("nested interpolation literal", f'#if DEBUG\nlet a = "value \\(fn("{key}", (1 + 2)))"\n#endif\n', 0),
            ("escaped literal", '#if DEBUG\nlet a = "fixture\\u{2e}copy"\n#endif\n', 0),
            ("raw key", f'#if DEBUG\nlet a = ##"{key}"##\n#endif\n', 0),
            ("raw interpolation", f'#if DEBUG\nlet a = ##"value \\##(fn("{key}"))"##\n#endif\n', 0),
            ("midline if text", f'let n = 1; #if DEBUG\nlet a = "{key}"\n', 1),
        ]
        for label, text, count in fixtures:
            reset("Matrix")
            reference(key, text=text)
            unreadable = label.startswith(("unbalanced", "unterminated", "round2 unterminated"))
            expect(label, count, "cannot read App/Fixture.swift:" if unreadable else ("[matrix]" if count else None))
        reset()
        (root / "App/Fixture.swift").write_bytes(b"let x = 1\n\xff")
        expect("invalid UTF-8", 1, "cannot read App/Fixture.swift:2: invalid UTF-8")
        reset()
        dump(root / "App/Resources/InfoPlist.xcstrings", {"strings": {"Permission": {"localizations": {"fr": {"stringUnit": {"value": "Matrix"}}}}}})
        expect("InfoPlist copy", 1, 'InfoPlist.xcstrings: Permission (fr) uses "Matrix" [matrix]')
        allow([entry("InfoPlist:Permission")])
        expect("InfoPlist allowance")
        reset()
        data = json.loads((root / "App/Resources/Localizable.xcstrings").read_text())
        data["strings"][key]["localizations"]["fr"] = {"variations": {"plural": {"one": {"stringUnit": {"value": "Matrix"}}, "other": {"stringUnit": {"value": "Matrix"}}}}, "substitutions": {"count": {"variations": {"plural": {"other": {"stringUnit": {"value": "BLE"}}}}}}}
        dump(root / "App/Resources/Localizable.xcstrings", data)
        expect("variations and substitutions deduplicate", 2, "[matrix]")
    else:
        key = "fixture_copy"
        for label, text, source_set, count, message in [
            ("dynamic lookup", 'getIdentifier("title", "string", "app")', "main", 1, "getIdentifier("),
            ("dynamic other source set", 'getIdentifier("title", "string", "app")', "staging", 1, "getIdentifier("),
            ("static string import", 'import io.kodera.android.R.string', "main", 1, "static resource class import"),
            ("static wildcard import", 'import io.kodera.android.R.*', "main", 1, "static resource class import"),
            ("static plurals import", 'import io.kodera.android.R.plurals.*', "main", 1, "static resource class import"),
            ("static array import", 'import io.kodera.android.R.array', "main", 1, "static resource class import"),
            ("BuildConfig DEBUG", f'if (BuildConfig.DEBUG) {{ R.string.{key} }}', "main", 1, "[matrix]"),
            ("BuildConfig else", f'if (BuildConfig.DEBUG) {{ }} else {{ R.string.{key} }}', "main", 1, "[matrix]"),
            ("main comment", f'/* R.string.{key} */', "main", 0, None),
            ("main nested comment", f'/* /* R.string.{key} */ */', "main", 0, None),
            ("main line comment", f'// R.string.{key}', "main", 0, None),
            ("reference in literal", f'val t = "// R.string.{key}"', "main", 1, "[matrix]"),
            ("reference in triple literal", f'val t = """/* R.string.{key} */"""', "main", 1, "[matrix]"),
            ("nested interpolation", f'val t = "${{fn("// R.string.{key}")}}"', "main", 1, "[matrix]"),
            ("round2 raw quote run", 'val s = """hello "world""""', "main", 0, None),
            ("round2 raw quote run hides reference", f'val a = """foo"""" + """/*"""\nval leaked = R.string.{key}\nval b = """*/""""""', "main", 1, "[matrix]"),
            ("round2 raw quote run hides lookup", 'val a = """foo"""" + """/*"""\nval hidden = resources.getIdentifier("secret", "string", pkg)\nval b = """*/""""""', "main", 1, "getIdentifier("),
            ("round2 escaped newline", 'val s = "unterminated\\\nnext"', "main", 1, "cannot read app/src/main/kotlin/Fixture.kt:1:"),
            ("round2 escaped character newline", "val c = '\\\nnext'", "main", 1, "cannot read app/src/main/kotlin/Fixture.kt:1:"),
            ("release source", f'R.string.{key}', "release", 1, "[matrix]"),
            ("plurals reference", f'R.plurals.{key}', "main", 1, "[matrix]"),
            ("array reference", f'R.array.{key}', "main", 1, "[matrix]"),
            ("test ignored", f'getIdentifier("x")\nR.string.{key}', "test", 0, None),
            ("instrumented test ignored", f'getIdentifier("x")\nR.string.{key}', "androidTest", 0, None),
        ]:
            reset("Matrix")
            reference(key, debug=True)
            reference(key, text=text, source_set=source_set)
            expect(label, count, message)
        for label, xml, debug, count in [
            ("XML reference", f'<View text="@string/{key}"/>', False, 1),
            ("XML plurals", f'<View text="@plurals/{key}"/>', False, 1),
            ("XML array", f'<View text="@array/{key}"/>', False, 1),
            ("XML comment", f'<!-- @string/{key} -->\n<View/>', False, 0),
            ("XML DEBUG", f'<View text="@string/{key}"/>', True, 0),
        ]:
            reset("Matrix")
            reference(key, debug=True)
            write(root / f"app/src/{'debug' if debug else 'main'}/res/layout/fixture.xml", xml)
            expect(label, count, "[matrix]" if count else None)
        reset()
        write(root / "app/src/main/res/values/strings.xml", '<resources><plurals name="count"><item quantity="one">Matrix</item><item quantity="other">Matrix</item></plurals><string-array name="choices"><item>BLE</item></string-array></resources>')
        expect("plurals and array items deduplicate", 2, "[matrix]")
        for source_set in ("main", "release", "staging"):
            for folder in ("values", "values-en", "values-fr", "values-night", "values-fr-rCA", "values-b+en+US"):
                for filename in ("strings.xml", "arrays.xml", "extra.xml"):
                    reset()
                    path = root / f"app/src/{source_set}/res/{folder}/{filename}"
                    write(path, '<resources><item type="string" name="extra_copy">Matrix</item></resources>')
                    expect("round2 item catalogue " + str(path.relative_to(root)), 1, "extra_copy")
                    write(path, '<resources><string name="extra_copy">Matrix</string></resources>')
                    expect("round2 string catalogue " + str(path.relative_to(root)), 1, "extra_copy")
                    write(path, '<resources><plurals name="extra_copy"><item quantity="other">Matrix</item></plurals><string-array name="extra_array"><item>BLE</item></string-array></resources>')
                    expect("round2 nested catalogue " + str(path.relative_to(root)), 2, "[matrix]")
        for source_set in ("debug", "test", "androidTest"):
            reset()
            write(root / f"app/src/{source_set}/res/values/arrays.xml", '<resources><string-array name="extra_copy"><item>Matrix</item></string-array></resources>')
            expect("round2 nonrelease catalogue " + source_set)
        # Exercise the unchanged icon guard together with the optional colour.
        reset()
        shutil.copytree(source / "app/src/main/res", root / "app/src/main/res", dirs_exist_ok=True)
        color_path = root / "app/src/main/res/values/colors.xml"
        original = color_path.read_text()
        for label, extra, count in [
            ("two launcher colours", "", 0),
            ("window colour admitted", '<color name="window_background">#08090A</color>', 0),
            ("wrong window colour", '<color name="window_background">#08090B</color>', 1),
            ("unapproved colour", '<color name="other">#08090A</color>', 1),
            ("duplicate colour", '<color name="ic_launcher_background">#08090A</color>', 1),
        ]:
            write(color_path, original.replace('</resources>', extra + '</resources>'))
            expect(label, count, "approved Cobalt x Givre launcher palette" if count else None,
                   gate=lambda r: g["launcher_icon_findings"](r / "app/src/main"))

    # Every seed is necessary, independently: removing any one exposes exactly
    # its own key/language/term finding, with the public main's exit and summary.
    keys, values = g["jargon_catalogues"](source)
    refs = g["jargon_references"](source)
    hits = g["jargon_matches"](values, {k for k, uses in refs.items() if uses == {True}}, terms)
    seed = json.loads((source / "scripts/ci/jargon-allowlist.json").read_text())["entries"]
    assert {(e["key"], e["language"], e["term"]) for e in seed} == set(hits)
    reset()
    for index, e in enumerate(seed):
        allow(seed[:index] + seed[index + 1:])
        identity = (e["key"], e["language"], e["term"])
        expect("remove seed " + str(identity), 1, hits[identity],
               gate=lambda r: g["jargon_allowlist"](r, keys, terms, hits))
    assert cases == (254 if platform == "ios" else 427) + len(seed), ("jargon case coverage changed", cases)
    print(f"jargon self-test passed: {cases} cases; 35 term pairs; {len(seed)} independent seed removals")
JARGON_TESTS
}
if [ "${1:-}" != "--associations-only" ]; then jargon_selftests; fi
if [ "${1:-}" = "--jargon-only" ]; then exit 0; fi

[ -f "$check" ] || { echo "self-test FAILED: $check is missing" >&2; exit 1; }
[ -d "$root/App" ] || { echo "self-test FAILED: $root/App is missing" >&2; exit 1; }
[ -d "$root/Config" ] || { echo "self-test FAILED: $root/Config is missing" >&2; exit 1; }
[ -f "$root/project.yml" ] || { echo "self-test FAILED: $root/project.yml is missing" >&2; exit 1; }
[ -d "$root/packages" ] || { echo "self-test FAILED: $root/packages is missing" >&2; exit 1; }

# Association tests copy only the small public plist/project inputs. They can
# also run alone while build/runtime resource admission is held.
association_selftests() {
  python3 - "$check" "$root" <<'PY'
import pathlib, plistlib, runpy, sys, tempfile

check, root = sys.argv[1], pathlib.Path(sys.argv[2])
checks = runpy.run_path(check, run_name="association_selftest")
gate = checks["association_findings"]
link_gate = checks["universal_link_host_findings"]
project = (root / "project.yml").read_text()
entitlements = plistlib.loads((root / "App/Kodera.entitlements").read_bytes())
nse_entitlements = plistlib.loads((root / "NotificationService/KoderaNotificationService.entitlements").read_bytes())
nse_info = plistlib.loads((root / "NotificationService/Info.plist").read_bytes())
domains = "com.apple.developer.associated-domains"
info = plistlib.loads((root / "App/Info.plist").read_bytes())
assert link_gate(info, entitlements) == [], "the current Universal Link hosts were refused"
normalized = {**info, "KoderaUniversalLinkHosts": [host.upper() for host in info["KoderaUniversalLinkHosts"]]}
mode_domains = {**entitlements, domains: [domain + "?mode=developer" if domain.startswith("applinks:") else domain
                                        for domain in entitlements[domains]]}
assert link_gate(normalized, mode_domains) == [], "case and mode normalization were refused"
cases = [
    ("missing entitlement file", "missing", nse_entitlements, nse_info, None, "regular, nonsymlink", 1),
    ("malformed entitlement plist", "malformed", nse_entitlements, nse_info, None, "valid associated-domains plist", 1),
    ("truncated XML entitlement plist", "truncated", nse_entitlements, nse_info, None, "valid associated-domains plist", 1),
    ("missing associated domains", {}, nse_entitlements, nse_info, None, "declare only associated domains", 1),
    ("app application-groups forbidden", {**entitlements, "com.apple.security.application-groups": ["group.io.kodera.app"]}, nse_entitlements, nse_info, None, "must not declare com.apple.security.application-groups", 1),
    ("app keychain access groups wrong order", {**entitlements, "keychain-access-groups": list(reversed(entitlements["keychain-access-groups"]))}, nse_entitlements, nse_info, None, "App/Kodera.entitlements keychain-access-groups must be exactly", 1),
    ("nse application-groups forbidden", entitlements, {**nse_entitlements, "com.apple.security.application-groups": ["group.io.kodera.app"]}, nse_info, None, "KoderaNotificationService.entitlements must not declare com.apple.security.application-groups", 1),
    ("missing nse entitlement file", entitlements, "missing", nse_info, None, "KoderaNotificationService.entitlements must be a regular", 1),
    ("wrong nse keychain access group", entitlements, {"keychain-access-groups": ["$(AppIdentifierPrefix)io.kodera.other"]}, nse_info, None, "KoderaNotificationService.entitlements keychain-access-groups", 1),
    ("bad nse extension point", entitlements, nse_entitlements, {**nse_info, "NSExtension": {**nse_info["NSExtension"], "NSExtensionPointIdentifier": "com.apple.widgetkit-extension"}}, None, "NotificationService/Info.plist NSExtension must bind", 1),
    ("missing nse app identifier prefix", entitlements, nse_entitlements, {k: v for k, v in nse_info.items() if k != "KoderaAppIdentifierPrefix"}, None, "NotificationService/Info.plist must declare KoderaAppIdentifierPrefix", 1),
    ("unqualified push entitlement", {**entitlements, "aps-environment": "production"}, nse_entitlements, nse_info, None, "aps environment must follow", 1),
    ("unqualified background entitlement", {**entitlements, "UIBackgroundModes": ["voip"]}, nse_entitlements, nse_info, None, "declare only associated domains", 1),
    ("missing approved domain", {**entitlements, domains: entitlements[domains][:-1]}, nse_entitlements, nse_info, None, "exactly the three", 1),
    ("extra domain", {**entitlements, domains: entitlements[domains] + ["applinks:extra.kodera.io"]}, nse_entitlements, nse_info, None, "exactly the three", 1),
    ("wildcard domain", {**entitlements, domains: ["webcredentials:*.kodera.io", *entitlements[domains][1:]]}, nse_entitlements, nse_info, None, "exactly the three", 1),
    ("foreign domain", {**entitlements, domains: ["webcredentials:auth.example.org", *entitlements[domains][1:]]}, nse_entitlements, nse_info, None, "exactly the three", 1),
    ("duplicate domain", {**entitlements, domains: entitlements[domains] + [entitlements[domains][0]]}, nse_entitlements, nse_info, None, "exactly the three", 1),
    ("non-array domains", {**entitlements, domains: entitlements[domains][0]}, nse_entitlements, nse_info, None, "exactly the three", 1),
    ("wrong association service", {**entitlements, domains: ["applinks:auth.kodera.io", *entitlements[domains][1:]]}, nse_entitlements, nse_info, None, "exactly the three", 1),
    ("missing entitlement binding", entitlements, nse_entitlements, nse_info, project.replace("        CODE_SIGN_ENTITLEMENTS: App/Kodera.entitlements\n", ""), "CODE_SIGN_ENTITLEMENTS", 1),
    ("wrong entitlement binding", entitlements, nse_entitlements, nse_info, project.replace("CODE_SIGN_ENTITLEMENTS: App/Kodera.entitlements", "CODE_SIGN_ENTITLEMENTS: App/Other.entitlements"), "CODE_SIGN_ENTITLEMENTS", 1),
    ("missing team binding", entitlements, nse_entitlements, nse_info, project.replace("        DEVELOPMENT_TEAM: UF5852SF57\n", "", 1), "DEVELOPMENT_TEAM", 1),
    ("foreign team binding", entitlements, nse_entitlements, nse_info, project.replace("DEVELOPMENT_TEAM: UF5852SF57", "DEVELOPMENT_TEAM: ABCDE12345", 1), "DEVELOPMENT_TEAM", 1),
    ("team behind configuration override", entitlements, nse_entitlements, nse_info, project + "\n# Configuration override\nDEVELOPMENT_TEAM: ABCDE12345\n", "DEVELOPMENT_TEAM", 1),
    ("entitlement behind configuration override", entitlements, nse_entitlements, nse_info, project + "\nCODE_SIGN_ENTITLEMENTS: App/Other.entitlements\n", "CODE_SIGN_ENTITLEMENTS", 1),
    ("team binding is only a comment", entitlements, nse_entitlements, nse_info, project.replace("        DEVELOPMENT_TEAM:", "        # DEVELOPMENT_TEAM:", 1), "DEVELOPMENT_TEAM", 1),
    ("missing source exclusion", entitlements, nse_entitlements, nse_info, project.replace("          - Kodera.entitlements\n", ""), "exclude Kodera.entitlements", 1),
    ("source exclusion in wrong block", entitlements, nse_entitlements, nse_info, project.replace("          - Kodera.entitlements\n", "") + "\n          - Kodera.entitlements\n", "exclude Kodera.entitlements", 1),
    ("nse links KoderaAuth", entitlements, nse_entitlements, nse_info, project.replace("      - package: KoderaNotificationSession\n  KoderaAppTests:", "      - package: KoderaNotificationSession\n      - package: KoderaAuth\n  KoderaAppTests:"), "must not link forbidden dependency KoderaAuth", 1),
    ("nse links KoderaClient", entitlements, nse_entitlements, nse_info, project.replace("      - package: KoderaNotificationSession\n  KoderaAppTests:", "      - package: KoderaNotificationSession\n      - package: KoderaClient\n  KoderaAppTests:"), "must not link forbidden dependency KoderaClient", 1),
    ("nse links KoderaMedia", entitlements, nse_entitlements, nse_info, project.replace("      - package: KoderaNotificationSession\n  KoderaAppTests:", "      - package: KoderaNotificationSession\n      - package: KoderaMedia\n  KoderaAppTests:"), "must not link forbidden dependency KoderaMedia", 1),
    ("nse links bare KoderaDomain without KoderaDomainCore product", entitlements, nse_entitlements, nse_info, project.replace("      - package: KoderaDomain\n        product: KoderaDomainCore\n", "      - package: KoderaDomain\n"), "product: KoderaDomainCore", 1),
    ("app does not embed nse", entitlements, nse_entitlements, nse_info, project.replace("        embed: true\n", "        embed: false\n"), "embed KoderaNotificationService with embed: true", 1),
    ("nse missing extension api only", entitlements, nse_entitlements, nse_info, project.replace('        APPLICATION_EXTENSION_API_ONLY: "YES"\n', ""), "APPLICATION_EXTENSION_API_ONLY", 1),
]
with tempfile.TemporaryDirectory(prefix="ios-association-selftest-") as scratch:
    test_root = pathlib.Path(scratch)
    (test_root / "App").mkdir()
    (test_root / "NotificationService").mkdir()
    def write(plist, nse_plist, nse_info_plist, yaml):
        (test_root / "project.yml").write_text(yaml or project)
        p = test_root / "App/Kodera.entitlements"
        if plist == "missing":
            p.unlink(missing_ok=True)
        elif plist == "malformed":
            p.write_bytes(b"not a plist")
        elif plist == "truncated":
            p.write_bytes(b'<?xml version="1.0"?><plist version="1.0"><dict>')
        else:
            p.write_bytes(plistlib.dumps(plist))
        np = test_root / "NotificationService/KoderaNotificationService.entitlements"
        if nse_plist == "missing":
            np.unlink(missing_ok=True)
        else:
            np.write_bytes(plistlib.dumps(nse_plist))
        ni = test_root / "NotificationService/Info.plist"
        ni.write_bytes(plistlib.dumps(nse_info_plist))
    write(entitlements, nse_entitlements, nse_info, project)
    assert gate(test_root) == [], "the current association source was refused"
    for label, plist, nse_plist, nse_info_plist, yaml, message, count in cases:
        write(plist, nse_plist, nse_info_plist, yaml)
        errors = gate(test_root)
        assert len(errors) == count and any(message in error for error in errors), (label, errors)
    write(entitlements, nse_entitlements, nse_info, project)
    assert gate(test_root) == [], "restored association source was refused"
assert len(cases) == 35, "association refusal coverage changed"
print("association self-test passed: 35 refusals and 4 positive cases")
PY
}

association_selftests
if [ "${1:-}" = "--associations-only" ]; then exit 0; fi
[ "$#" -eq 0 ] || { echo "usage: $0 [--associations-only|--jargon-only|--seed-merge-base]" >&2; exit 2; }

scratch="$(mktemp -d "${TMPDIR:-/tmp}/app-resources-selftest.XXXXXX")"
work="$scratch/ios"
mkdir "$work"
trap 'rm -r -- "$scratch"' EXIT
mkdir -p "$work/scripts/ci" "$scratch/android/scripts/ci"
cp "$here/jargon-terms.json" "$here/jargon-allowlist.json" "$work/scripts/ci/"
cp "$here/jargon-terms.json" "$scratch/android/scripts/ci/"

fail() { echo "self-test FAILED: $1" >&2; exit 1; }

cases=0
_out=""
_status=0
run() {
  if _out="$(python3 "$check" "$work" "$@" 2>&1)"; then _status=0; else _status=$?; fi
}

# Probe APFS copy-on-write cloning once so repeated scratch copies stay fast
# while preserving independent writable files for every mutation case.
cp_tree() {
  cp -R "$@"
}
if [ "$(uname -s)" = "Darwin" ]; then
  _cow_probe_src="$scratch/.cow-src"
  _cow_probe_dst="$scratch/.cow-dst"
  printf 'x' > "$_cow_probe_src"
  if cp -c "$_cow_probe_src" "$_cow_probe_dst" 2>/dev/null; then
    cp_tree() {
      cp -c -R "$@"
    }
  fi
  rm -f "$_cow_probe_src" "$_cow_probe_dst"
fi

fresh() {
  cp "$here/jargon-allowlist.json" "$work/scripts/ci/jargon-allowlist.json"
  if [ -d "$work/App" ]; then rm -r -- "$work/App"; fi
  if [ -d "$work/NotificationService" ]; then rm -r -- "$work/NotificationService"; fi
  if [ -d "$work/Config" ]; then rm -r -- "$work/Config"; fi
  if [ -d "$work/AppTests" ]; then rm -r -- "$work/AppTests"; fi
  cp_tree "$root/App" "$work/App"
  cp_tree "$root/NotificationService" "$work/NotificationService"
  cp_tree "$root/AppTests" "$work/AppTests"
  mkdir "$work/Config"
  # Tracked files only: a developer's untracked Local.xcconfig is not under test.
  cp "$root/Config/Kodera.xcconfig" "$root/Config/Local.xcconfig.example" "$root/Config/ExportOptions.plist" "$work/Config/"
  cp "$root/project.yml" "$work/project.yml"
  if [ -d "$work/swiftpm" ]; then rm -r -- "$work/swiftpm"; fi
  mkdir "$work/swiftpm"
  cp "$root/swiftpm/Package.resolved" "$work/swiftpm/Package.resolved"
  # Manifests and sources only: build products and resolved dependencies are not under test.
  if [ -d "$work/packages" ]; then rm -r -- "$work/packages"; fi
  for package in "$root"/packages/*/; do
    name="$(basename "$package")"
    mkdir -p "$work/packages/$name"
    cp "$package/Package.swift" "$work/packages/$name/"
    cp_tree "$package/Sources" "$work/packages/$name/Sources"
  done
}

# Replaces the whole line assigning SETTING in a copied Config file.
set_line() {
  python3 - "$work/Config/$1" "$2" "$3" <<'PY2'
import re, sys
path, setting, line = sys.argv[1:]
text = open(path, encoding="utf-8").read()
new, count = re.subn(r"(?m)^" + re.escape(setting) + r" =.*$", lambda _: line, text, count=1)
if count != 1:
    sys.exit(f"set_line: no unconditional {setting} line in {path}")
open(path, "w", encoding="utf-8").write(new)
PY2
}

# Edits a JSON or plist file of the copy in place with a Python expression on
# `d`. A helper that silently failed would leave the copy clean, which the
# finding-count assertion then reports as a missing refusal.
edit_json() {
  python3 - "$work/App/$1" "$2" <<'PY'
import json, sys
path, expr = sys.argv[1], sys.argv[2]
d = json.load(open(path, encoding="utf-8"))
exec(expr)
json.dump(d, open(path, "w", encoding="utf-8"), ensure_ascii=False, indent=2)
PY
}
edit_plist() {
  python3 - "$work/App/$1" "$2" <<'PY'
import plistlib, sys
path, expr = sys.argv[1], sys.argv[2]
d = plistlib.load(open(path, "rb"))
exec(expr)
plistlib.dump(d, open(path, "wb"))
PY
}

# expect_refusal LABEL COUNT MESSAGE — after the mutation was applied.
expect_refusal() {
  local label="$1" count="$2" want="$3"
  shift 3
  run "$@"
  printf '%s\n' "$_out" | grep -qF -- "::error::$want" || fail "$label
  expected text: ::error::$want
  actual output: $_out"
  printf '%s\n' "$_out" | grep -qxF -- "$count app resource finding(s)" || fail "$label
  expected exactly $count finding(s)
  actual output: $_out"
  [ "$_status" -eq 1 ] || fail "$label: refused but exited $_status, not 1
  actual output: $_out"
  cases=$((cases + 1))
  printf '  ok  %s\n' "$label"
}

expect_clean() {
  local label="$1"
  shift
  run "$@"
  printf '%s\n' "$_out" | grep -qxF "app resources are complete and match their pins" || fail "the real App/ was refused
  actual output: $_out"
  if printf '%s\n' "$_out" | grep -q '::error'; then fail "a finding on the real App/: $_out"; fi
  [ "$_status" -eq 0 ] || fail "the real App/ passed but exited $_status"
  cases=$((cases + 1))
  printf '  ok  %s\n' "$label"
}

# Prove the existing command invokes the policy, with all older guards active.
for language in fr en; do
  fresh
  edit_json Resources/Localizable.xcstrings "d['strings']['fixture.copy'] = {'localizations': {lang: {'stringUnit': {'state': 'translated', 'value': 'Matrix' if lang == '$language' else 'Welcome'}} for lang in ('fr', 'en')}}"
  printf 'let title = "fixture.copy"\n' > "$work/App/JargonFixture.swift"
  expect_refusal "release jargon integration ($language)" 1 "Localizable.xcstrings: fixture.copy ($language) uses \"Matrix\" [matrix]: Protocol name"
done
fresh
edit_json Resources/Localizable.xcstrings "d['strings']['fixture.copy'] = {'localizations': {lang: {'stringUnit': {'state': 'translated', 'value': 'Matrix'}} for lang in ('fr', 'en')}}"
printf '#if DEBUG\nlet title = "fixture.copy"\n#endif\n' > "$work/App/JargonFixture.swift"
expect_clean "DEBUG-only jargon integration"

fresh
expect_clean "the real App/ passes"

# ── tokens ─────────────────────────────────────────────────────────────────
fresh; printf '\n// hand edit\n' >> "$work/App/Generated/KoderaTokens.swift"
expect_refusal "a hand-edited token file" 1 \
  "App/Generated/KoderaTokens.swift differs from TokenProvenance.json generatedSha256"

fresh; edit_json Generated/TokenProvenance.json 'd["format"] = "kodera-native-tokens/2"'
expect_refusal "an unsupported token format" 1 "TokenProvenance.json format is not kodera-native-tokens/1"

fresh; edit_json Generated/TokenProvenance.json 'd["producerCommit"] = "0" * 40'
expect_refusal "an unqualified token producer" 1 \
  "TokenProvenance.json producerCommit is not the qualified token producer"

fresh; edit_json Generated/TokenProvenance.json 'd["sourceSha256"] = "f" * 64'
expect_refusal "a token source identity that differs" 1 \
  "KoderaTokens.swift does not carry the sourceSha256 recorded in TokenProvenance.json"

fresh; edit_json Generated/TokenProvenance.json 'd["sourceSha256"] = ""'
expect_refusal "an empty token source identity" 1 \
  "KoderaTokens.swift does not carry the sourceSha256 recorded in TokenProvenance.json"

# ── catalogue ──────────────────────────────────────────────────────────────
fresh; edit_json Resources/Localizable.xcstrings 'd["sourceLanguage"] = "fr"'
expect_refusal "a catalogue whose development language is not English" 1 \
  "Localizable.xcstrings sourceLanguage is not en"

fresh; edit_json Resources/Localizable.xcstrings \
  'd["strings"]["brand.name"]["localizations"]["en"]["stringUnit"]["state"] = "new"'
expect_refusal "an untranslated string" 1 "Localizable.xcstrings: brand.name has no en translation"

fresh; edit_json Resources/Localizable.xcstrings \
  'd["strings"]["brand.name"]["localizations"]["en"]["stringUnit"]["value"] = ""'
expect_refusal "a translated state with an empty value" 1 "Localizable.xcstrings: brand.name has no en translation"

fresh; edit_json Resources/Localizable.xcstrings \
  'd["strings"]["brand.name"]["localizations"]["fr"]["stringUnit"]["state"] = "new"'
expect_refusal "an untranslated French string" 1 "Localizable.xcstrings: brand.name has no fr translation"

# The sign-out hint states the per-client sign-out rule: a hint that says "this device" again is refused, in each language.
fresh; edit_json Resources/Localizable.xcstrings \
  'd["strings"]["session.sign_out_hint"]["localizations"]["fr"]["stringUnit"]["value"] = "Ferme la session sur cet appareil."'
expect_refusal "a French sign-out hint that no longer says every device" 1 \
  "Localizable.xcstrings: session.sign_out_hint (fr) must read \"Vous déconnecte de l'application Kodera sur tous vos appareils Apple.\""

fresh; edit_json Resources/Localizable.xcstrings \
  'd["strings"]["session.sign_out_hint"]["localizations"]["en"]["stringUnit"]["value"] = "Ends the session on this device."'
expect_refusal "an English sign-out hint that no longer says every device" 1 \
  "Localizable.xcstrings: session.sign_out_hint (en) must read \"Signs you out of the Kodera app on all your Apple devices.\""

# input.clear is required copy AND referenced from App/, so both guards speak.
fresh; edit_json Resources/Localizable.xcstrings 'del d["strings"]["input.clear"]'
expect_refusal "missing required accessible copy" 2 \
  "Localizable.xcstrings lacks required accessible copy input.clear"

fresh; printf '\nlet unlisted = "login.not_in_catalogue"\n' >> "$work/App/KoderaApp.swift"
expect_refusal "a referenced key the catalogue lacks" 1 \
  "Localizable.xcstrings lacks login.not_in_catalogue, referenced in App/"

# Anywhere in App/**, not only App/*.
fresh; mkdir -p "$work/App/Sub"; printf 'let k = "login.not_in_catalogue"\n' > "$work/App/Sub/X.swift"
expect_refusal "a referenced key in a subdirectory the catalogue lacks" 1 \
  "Localizable.xcstrings lacks login.not_in_catalogue, referenced in App/"

# The prefixes come from the catalogue: a new one is covered without editing the check.
fresh; edit_json Resources/Localizable.xcstrings \
  'd["strings"]["signin.title"] = d["strings"]["brand.name"]'
printf 'let k = "signin.missing"\nlet t = "signin.title"\n' > "$work/App/Sub.swift"
expect_refusal "a referenced key under a prefix new to the catalogue" 1 \
  "Localizable.xcstrings lacks signin.missing, referenced in App/"

# ── dead keys (p0-copy R2) ─────────────────────────────────────────────────
# Every Localizable key has a reference, release or DEBUG; a key nothing uses is refused.
fresh; edit_json Resources/Localizable.xcstrings 'd["strings"]["fixture.unused"] = d["strings"]["brand.name"]'
expect_refusal "a dead Localizable key" 1 \
  "Localizable.xcstrings: fixture.unused is referenced nowhere in App/; delete the unused key"

# Removing the last reference of a real key makes it dead: the rule reads the real tree too.
fresh; python3 - "$work/App/UI/Screens/ChannelListScreen.swift" <<'PY_DEAD'
import sys
path = sys.argv[1]
text = open(path, encoding="utf-8").read()
assert text.count('"workspace.uncategorised"') == 1, "fixture expects one reference"
open(path, "w", encoding="utf-8").write(text.replace('"workspace.uncategorised"', '"workspace.title"'))
PY_DEAD
expect_refusal "a real key whose last reference was removed" 1 \
  "Localizable.xcstrings: workspace.uncategorised is referenced nowhere in App/; delete the unused key"

# A key named only in a comment, or only inside an interpolated literal, is not referenced.
fresh; edit_json Resources/Localizable.xcstrings 'd["strings"]["fixture.unused"] = d["strings"]["brand.name"]'
printf '// "fixture.unused"\n/* let k = "fixture.unused" */\nlet n = 1\nlet s = "fixture.unused\\(n)"\n' > "$work/App/DeadFixture.swift"
expect_refusal "a key named only in comments and an interpolation" 1 \
  "Localizable.xcstrings: fixture.unused is referenced nowhere in App/; delete the unused key"

# A DEBUG-only reference keeps a key alive (p0-jargonci §2.3); so does a release one.
fresh; edit_json Resources/Localizable.xcstrings 'd["strings"]["fixture.unused"] = d["strings"]["brand.name"]'
printf '#if DEBUG\nlet k = "fixture.unused"\n#endif\n' > "$work/App/DeadFixture.swift"
expect_clean "a key referenced from DEBUG code only is not dead"

fresh; edit_json Resources/Localizable.xcstrings 'd["strings"]["fixture.unused"] = d["strings"]["brand.name"]'
printf 'let k = "fixture.unused"\n' > "$work/App/DeadFixture.swift"
expect_clean "a key referenced from release code is not dead"

# InfoPlist.xcstrings is outside the rule: its four keys have no Swift reference and still pass.
fresh
for key in NSBluetoothAlwaysUsageDescription NSCameraUsageDescription NSLocalNetworkUsageDescription NSMicrophoneUsageDescription; do
  if grep -rqF --include='*.swift' -e "\"$key\"" "$work/App"; then fail "$key gained a Swift reference; the InfoPlist case no longer proves the exemption"; fi
done
expect_clean "the four InfoPlist keys pass with no Swift reference"

# p0-copy R5: the committed allowlist is empty, in canonical form, and the real catalogues still pass.
python3 - "$here/jargon-allowlist.json" <<'PY_EMPTY' || fail "the committed jargon allowlist is not empty"
import json, sys
raw = open(sys.argv[1], "rb").read()
data = json.loads(raw)
assert data == {"format": "kodera-mobile-jargon-allowlist/1", "entries": []}, data
assert raw == (json.dumps(data, ensure_ascii=False, indent=2) + "\n").encode(), raw
PY_EMPTY
fresh
expect_clean "the real catalogues pass with an empty jargon allowlist"

# ── fonts and licences ─────────────────────────────────────────────────────
fresh; edit_plist Info.plist 'd["UIAppFonts"] = d["UIAppFonts"][:-1]'
expect_refusal "a font that is not registered" 1 \
  "Info.plist UIAppFonts differs from Resources/Fonts/manifest.json"

fresh; printf 'x' >> "$work/App/Resources/Fonts/IBMPlexMono-Regular.ttf"
expect_refusal "a font that drifted from its manifest" 1 \
  "font IBMPlexMono-Regular.ttf differs from its manifest hash"

fresh; rm -- "$work/App/Resources/Licenses/OFL-inter.txt"
expect_refusal "a missing licence notice" 1 \
  "expected 2 OFL font licence notices in Resources/Licenses, found 1"

fresh; edit_plist Info.plist 'd["KoderaUniversalLinkHosts"] = ["community.kodera.io"]'
expect_refusal "Universal Link admission drifting from signed hosts" 1 \
  "Info.plist KoderaUniversalLinkHosts must match the applinks hosts in App/Kodera.entitlements"

# ── Info.plist capabilities and deployment ────────────────────────────────
fresh; edit_plist Info.plist 'del d["NSBluetoothAlwaysUsageDescription"]'
expect_refusal "missing Bluetooth consent description" 1 \
  "Info.plist lacks the foreground proximity permission description NSBluetoothAlwaysUsageDescription"

fresh; edit_plist Info.plist 'del d["NSCameraUsageDescription"]'
expect_refusal "missing Camera consent description" 1 \
  "Info.plist lacks the foreground proximity permission description NSCameraUsageDescription"

fresh; edit_plist Info.plist 'd["CFBundleDevelopmentRegion"] = "fr"'
expect_refusal "CFBundleDevelopmentRegion set to fr with English-source catalogues" 1 \
  "Info.plist CFBundleDevelopmentRegion must be en"

fresh; edit_plist Info.plist 'del d["CFBundleDevelopmentRegion"]'
expect_refusal "missing CFBundleDevelopmentRegion" 1 \
  "Info.plist CFBundleDevelopmentRegion must be en"

fresh; edit_json Resources/InfoPlist.xcstrings 'd["sourceLanguage"] = "fr"'
expect_refusal "InfoPlist.xcstrings whose sourceLanguage is not English" 1 \
  "InfoPlist.xcstrings must contain exactly the English-source proximity permission descriptions"

fresh; edit_json Resources/InfoPlist.xcstrings 'del d["strings"]["NSLocalNetworkUsageDescription"]["localizations"]["fr"]'
expect_refusal "missing local-network consent translation" 1 \
  "InfoPlist.xcstrings: NSLocalNetworkUsageDescription has no fr translation"

fresh; edit_plist Info.plist 'd["NSBonjourServices"] = ["_http._tcp"]'
expect_refusal "unexpected Bonjour service" 1 \
  "Info.plist must declare only the foreground proximity Bonjour service"

fresh; edit_plist Info.plist 'd["NSLocationWhenInUseUsageDescription"] = "Unexpected location request"'
expect_refusal "location permission is not proximity" 1 \
  "Info.plist requests location access; proximity uses no location permission"

fresh; edit_plist Info.plist 'd["CFBundleURLTypes"] = [{"CFBundleURLSchemes": ["io.kodera.app"]}]'
expect_refusal "a registered callback scheme" 1 \
  "Info.plist declares CFBundleURLTypes, a capability this app has not qualified"

fresh; edit_plist Info.plist 'd["NSAppTransportSecurity"] = {"NSAllowsArbitraryLoads": True}'
expect_refusal "relaxed transport security" 1 \
  "Info.plist declares NSAppTransportSecurity, a capability this app has not qualified"

fresh; edit_plist Info.plist 'd["UIBackgroundModes"] = ["audio", "fetch", "processing"]'
expect_refusal "declared background modes" 1 \
  "Info.plist must declare exactly audio, fetch and remote-notification background modes (no voip)"

fresh; edit_plist Info.plist 'd["UIBackgroundModes"] = ["audio", "fetch", "remote-notification", "voip"]'
expect_refusal "unprovisioned voip background mode" 1 \
  "Info.plist must declare exactly audio, fetch and remote-notification background modes (no voip)"

fresh; printf 'import PushKit\nlet reg = PKPushRegistry(queue: .main)\n' > "$work/App/PushKitRegressionProbe.swift"
expect_refusal "direct PKPushRegistry usage in App" 1 \
  "App/PushKitRegressionProbe.swift: direct PKPushRegistry usage is forbidden while PushKit VoIP is unprovisioned"

fresh; edit_plist Info.plist 'd["BGTaskSchedulerPermittedIdentifiers"] = ["io.kodera.app.other"]'
expect_refusal "wrong background task identifier" 1 \
  "Info.plist must declare exactly the session renewal background identifier"

# Deployment keys are allowed only as their own build-setting reference.
fresh; edit_plist Info.plist 'd["KoderaCoreOrigin"] = "https://core.example"'
expect_refusal "a literal Core origin" 1 \
  "Info.plist sets KoderaCoreOrigin to a literal; only the build-setting reference \$(KODERA_CORE_ORIGIN) is allowed"

fresh; edit_plist Info.plist 'd["KoderaIssuerOrigins"] = "https://id.example"'
expect_refusal "literal issuer origins" 1 \
  "Info.plist sets KoderaIssuerOrigins to a literal; only the build-setting reference \$(KODERA_ISSUER_ORIGINS) is allowed"

fresh; edit_plist Info.plist 'd["KoderaClientID"] = "kodera-ios"'
expect_refusal "a literal client ID" 1 \
  "Info.plist sets KoderaClientID to a literal; only the build-setting reference \$(KODERA_IOS_CLIENT_ID) is allowed"

fresh; edit_plist Info.plist 'd["KoderaClientID"] = "$(KODERA_CORE_ORIGIN)"'
expect_refusal "a client ID that references another setting" 1 \
  "Info.plist sets KoderaClientID to a literal; only the build-setting reference \$(KODERA_IOS_CLIENT_ID) is allowed"

fresh; edit_plist Info.plist 'd["KoderaDevelopmentIssuer"] = "http://localhost:8080/realms/kodera-dev"'
expect_refusal "a literal development issuer" 1 \
  "Info.plist sets KoderaDevelopmentIssuer to a literal; only the build-setting reference \$(KODERA_DEV_ISSUER) is allowed"

fresh; edit_plist Info.plist 'd["KoderaOfflineAccess"] = "YES"'
expect_refusal "a literal offline-access switch" 1 \
  "Info.plist sets KoderaOfflineAccess to a literal; only the build-setting reference \$(KODERA_OFFLINE_ACCESS) is allowed"

fresh; edit_plist Info.plist 'd["KoderaConsoleOrigin"] = "https://console.example"'
expect_refusal "a literal Console origin" 1 \
  "Info.plist sets KoderaConsoleOrigin to a literal; only the build-setting reference \$(KODERA_CONSOLE_ORIGIN) is allowed"

fresh; edit_plist Info.plist 'del d["KoderaIssuerOrigins"]'
expect_refusal "a deployment key that is missing" 1 \
  "Info.plist lacks KoderaIssuerOrigins; it must be the build-setting reference \$(KODERA_ISSUER_ORIGINS)"

# ── Config/ ────────────────────────────────────────────────────────────────
fresh; set_line Kodera.xcconfig KODERA_CORE_ORIGIN 'KODERA_CORE_ORIGIN = https:/$()/core.example'
expect_refusal "a committed Core origin" 1 \
  "Config/Kodera.xcconfig gives KODERA_CORE_ORIGIN a value; committed deployment settings stay empty"

fresh; printf 'KODERA_IOS_CLIENT_ID[sdk=iphoneos*] = kodera-ios\n' >> "$work/Config/Kodera.xcconfig"
expect_refusal "a committed client ID behind a condition" 1 \
  "Config/Kodera.xcconfig gives KODERA_IOS_CLIENT_ID a value; committed deployment settings stay empty"

fresh; set_line Kodera.xcconfig KODERA_ISSUER_ORIGINS '// removed'
expect_refusal "a deployment setting the base file does not declare" 1 \
  "Config/Kodera.xcconfig does not declare KODERA_ISSUER_ORIGINS"

fresh; set_line Kodera.xcconfig KODERA_OFFLINE_ACCESS 'KODERA_OFFLINE_ACCESS = YES'
expect_refusal "offline access switched on in the committed base file" 1 \
  "Config/Kodera.xcconfig gives KODERA_OFFLINE_ACCESS a value; committed deployment settings stay empty"

fresh; set_line Kodera.xcconfig KODERA_OFFLINE_ACCESS '// removed'
expect_refusal "an offline-access setting the base file does not declare" 1 \
  "Config/Kodera.xcconfig does not declare KODERA_OFFLINE_ACCESS"

fresh; set_line Kodera.xcconfig KODERA_CONSOLE_ORIGIN 'KODERA_CONSOLE_ORIGIN = https:/$()/console.example'
expect_refusal "a committed Console origin" 1 \
  "Config/Kodera.xcconfig gives KODERA_CONSOLE_ORIGIN a value; committed deployment settings stay empty"

fresh; sed -i.bak '/^#include? /d' "$work/Config/Kodera.xcconfig"
expect_refusal "a base file that never reads Local.xcconfig" 1 \
  'Config/Kodera.xcconfig does not include? "Local.xcconfig" on a line of its own'

# A comment that quotes the include is not the include.
fresh; sed -i.bak 's|^#include? |// #include? |' "$work/Config/Kodera.xcconfig"
expect_refusal "an include that is only quoted in a comment" 1 \
  'Config/Kodera.xcconfig does not include? "Local.xcconfig" on a line of its own'

fresh; sed -i.bak 's|^#include? "Local.xcconfig"$|#include? "Local.xcconfig.example"|' "$work/Config/Kodera.xcconfig"
expect_refusal "an include of another file" 1 \
  'Config/Kodera.xcconfig does not include? "Local.xcconfig" on a line of its own'

fresh; sed -i.bak '/^KODERA_DEV_ISSUER\[config=Release\]/d' "$work/Config/Kodera.xcconfig"
expect_refusal "a base file without the Release override" 1 \
  "Config/Kodera.xcconfig lacks the line KODERA_DEV_ISSUER[config=Release] ="

fresh; sed -i.bak 's|^KODERA_DEV_ISSUER\[config=Release\] =|// KODERA_DEV_ISSUER[config=Release] =|' "$work/Config/Kodera.xcconfig"
expect_refusal "a Release override that is only quoted in a comment" 1 \
  "Config/Kodera.xcconfig lacks the line KODERA_DEV_ISSUER[config=Release] ="

fresh; python3 - "$work/Config/Kodera.xcconfig" <<'PY3'
import sys
path = sys.argv[1]
lines = open(path, encoding="utf-8").read().splitlines()
override = next(i for i, line in enumerate(lines) if line.startswith("KODERA_DEV_ISSUER[config=Release]"))
line = lines.pop(override)
include = next(i for i, line in enumerate(lines) if line.startswith("#include? "))
lines.insert(include, line)
open(path, "w", encoding="utf-8").write("\n".join(lines) + "\n")
PY3
expect_refusal "a Release override that Local.xcconfig can still override" 1 \
  "Config/Kodera.xcconfig empties KODERA_DEV_ISSUER for Release before it includes Local.xcconfig"

fresh; set_line Local.xcconfig.example KODERA_ISSUER_ORIGINS 'KODERA_ISSUER_ORIGINS = https:/$()/auth.kodera.io'
expect_refusal "a real issuer origin in the example" 1 \
  "Config/Local.xcconfig.example sets KODERA_ISSUER_ORIGINS to a value that is not loopback-only"

fresh; set_line Local.xcconfig.example KODERA_ISSUER_ORIGINS \
  'KODERA_ISSUER_ORIGINS = http:/$()/localhost:8080 https:/$()/auth.kodera.io'
expect_refusal "a real issuer origin after a loopback one" 1 \
  "Config/Local.xcconfig.example sets KODERA_ISSUER_ORIGINS to a value that is not loopback-only"

fresh; set_line Local.xcconfig.example KODERA_CORE_ORIGIN 'KODERA_CORE_ORIGIN = http:/$()/localhost.evil.test:8000'
expect_refusal "a lookalike loopback Core origin in the example" 1 \
  "Config/Local.xcconfig.example sets KODERA_CORE_ORIGIN to a value that is not loopback-only"

fresh; set_line Local.xcconfig.example KODERA_IOS_CLIENT_ID 'KODERA_IOS_CLIENT_ID = https:/$()/x'
expect_refusal "a client ID that is not an identifier in the example" 1 \
  "Config/Local.xcconfig.example sets KODERA_IOS_CLIENT_ID to a value that is not loopback-only"

fresh; set_line Local.xcconfig.example KODERA_OFFLINE_ACCESS 'KODERA_OFFLINE_ACCESS = https:/$()/x'
expect_refusal "an offline-access switch that is not YES or NO in the example" 1 \
  "Config/Local.xcconfig.example sets KODERA_OFFLINE_ACCESS to a value that is not loopback-only"

fresh; set_line Local.xcconfig.example KODERA_CONSOLE_ORIGIN 'KODERA_CONSOLE_ORIGIN = https:/$()/console.kodera.io'
expect_refusal "a real Console origin in the example" 1 \
  "Config/Local.xcconfig.example sets KODERA_CONSOLE_ORIGIN to a value that is not loopback-only"

# ── KODERA_ settings outside the two files ─────────────────────────────────
fresh; python3 - "$work/project.yml" <<'PY4'
import sys
path = sys.argv[1]
text = open(path, encoding="utf-8").read()
anchor = "        PRODUCT_BUNDLE_IDENTIFIER: io.kodera.app\n"
assert anchor in text, "project.yml anchor moved"
open(path, "w", encoding="utf-8").write(text.replace(anchor, anchor + "        KODERA_CORE_ORIGIN: core.example\n", 1))
PY4
expect_refusal "a deployment setting in project.yml" 1 \
  "project.yml sets a KODERA_ value; deployment settings live only in Config/Kodera.xcconfig"

fresh; printf '# KODERA_CORE_ORIGIN is set in Config/Kodera.xcconfig\n' >> "$work/project.yml"
expect_clean "project.yml may name a setting in a comment"

fresh; printf 'KODERA_IOS_CLIENT_ID = kodera-ios\n' > "$work/Config/Staging.xcconfig"
expect_refusal "a deployment setting in another committed xcconfig" 1 \
  "Config/Staging.xcconfig sets KODERA_IOS_CLIENT_ID; deployment settings live only in Config/Kodera.xcconfig"

fresh; mkdir -p "$work/App/Build"; printf 'KODERA_CORE_ORIGIN[config=Release] = core.example\n' > "$work/App/Build/Extra.xcconfig"
expect_refusal "a deployment setting in a nested xcconfig" 1 \
  "App/Build/Extra.xcconfig sets KODERA_CORE_ORIGIN; deployment settings live only in Config/Kodera.xcconfig"

# The developer's own untracked file is where the values go.
fresh; printf 'KODERA_CORE_ORIGIN = https:/$()/core.example\n' > "$work/Config/Local.xcconfig"
expect_clean "a developer's untracked Config/Local.xcconfig is not refused"

# ── deployment literals in App/**/*.swift ──────────────────────────────────
fresh; printf '\nlet fallbackCore = "https://core.example"\n' >> "$work/App/Configuration.swift"
expect_refusal "a hard-coded endpoint" 1 \
  "App/Configuration.swift:$(( $(wc -l < "$root/App/Configuration.swift") + 2 )) carries an http(s):// literal"

fresh; mkdir -p "$work/App/Sub"; printf 'let core = "http://localhost:8000"\n' > "$work/App/Sub/X.swift"
expect_refusal "a hard-coded loopback endpoint in a subdirectory" 1 \
  "App/Sub/X.swift:1 carries an http(s):// literal; endpoints come only from build settings"

fresh; printf 'let core = "HTTPS://core.example"\n' > "$work/App/X.swift"
expect_refusal "an endpoint in upper case" 1 "App/X.swift:1 carries an http(s):// literal"

fresh; printf 'let clientId = "abc"\n' > "$work/App/X.swift"
expect_refusal "a hard-coded clientId" 1 "App/X.swift:1 hard-codes a client ID"

fresh; printf 'let x = configure(clientID: "abc")\n' > "$work/App/X.swift"
expect_refusal "a client ID literal passed as clientID:" 1 "App/X.swift:1 hard-codes a client ID"

fresh; printf 'let CLIENT_ID = "abc"\n' > "$work/App/X.swift"
expect_refusal "a client ID literal in another case" 1 "App/X.swift:1 hard-codes a client ID"

fresh; printf 'let name = "Kodera-Android"\n' > "$work/App/X.swift"
expect_refusal "a platform client name" 1 "App/X.swift:1 hard-codes a client ID"

fresh; printf 'let x = 1\nlet c = CoreRequester(\n    "core.example")\n' > "$work/App/X.swift"
expect_refusal "a literal passed to a deployment constructor across lines" 1 \
  "App/X.swift:2 passes a string literal to a deployment constructor"

fresh; printf 'let c = CoreDiscoveryConfiguration(origins: ["id.example"])\n' > "$work/App/X.swift"
expect_refusal "an array literal passed to a deployment constructor" 1 \
  "App/X.swift:1 passes a string literal to a deployment constructor"

fresh; printf 'let c = SignInConfiguration(clientID: "abc")\n' > "$work/App/X.swift"
expect_refusal "a client ID literal passed to SignInConfiguration (two clauses speak)" 2 \
  "App/X.swift:1 passes a string literal to a deployment constructor"

fresh; printf 'let c = make(base, coreApiOrigin: "core.example")\n' > "$work/App/X.swift"
expect_refusal "a literal Core origin argument" 1 "App/X.swift:1 passes a string literal as a deployment argument"

fresh; printf 'let c = make(base,\n    admittedIssuerOrigins: [ "id.example"])\n' > "$work/App/X.swift"
expect_refusal "a literal issuer origins argument" 1 "App/X.swift:2 passes a string literal as a deployment argument"

# ── design literals outside App/Generated/ ─────────────────────────────────
# App/Generated/KoderaTokens.swift itself writes hundreds of colour literals, so
# the clean run above is what proves the generated directory is exempt.
fresh; printf 'let tint = Color(red: 0.2, green: 0.3, blue: 0.9)\n' > "$work/App/Literal.swift"
expect_refusal "a colour component literal" 1 \
  "App/Literal.swift:1 writes a colour component literal; use the generated tokens"

fresh; printf 'let tint = Color(#colorLiteral(red: 1, green: 0, blue: 0, alpha: 1))\n' > "$work/App/Literal.swift"
expect_refusal "a colour literal" 1 "App/Literal.swift:1 writes a colour literal; use the generated tokens"

# In a subdirectory: the scan covers App/**, not only App/*.
fresh; mkdir -p "$work/App/Features"; printf 'let f = Font.system(size: 14)\n' > "$work/App/Features/Literal.swift"
expect_refusal "a system font size in a subdirectory" 1 \
  "App/Features/Literal.swift:1 writes a system font size; use the generated tokens"

fresh; printf 'let f = Font.custom(FontAssets.sansBold, size: 17, relativeTo: .body)\n' > "$work/App/Literal.swift"
expect_refusal "a literal custom font size" 1 \
  "App/Literal.swift:1 writes a literal custom font size; use the generated tokens"

# Every other branch of each family, alone: INPUT|FAMILY.
literal_cases=(
  'UIColor(red: 1, green: 0, blue: 0, alpha: 1)|a colour component literal'
  'Color(.sRGB, red: 0.2, green: 0.3, blue: 0.9, opacity: 1)|a colour component literal'
  'Color(.sRGBLinear, red: 0.2, green: 0.3, blue: 0.9, opacity: 1)|a colour component literal'
  'Color(.displayP3, red: 0.2, green: 0.3, blue: 0.9, opacity: 1)|a colour component literal'
  'Color(hue: 0.6, saturation: 0.5, brightness: 0.9)|a colour component literal'
  'Color(white: 0.5)|a colour component literal'
  'UIColor(displayP3Red: 1, green: 0, blue: 0, alpha: 1)|a colour component literal'
  'Font.system( size: 14)|a system font size'
  'UIFont.systemFont(ofSize: 14)|a system font size'
  'UIFont.boldSystemFont(ofSize: 14)|a system font size'
  'UIFont.italicSystemFont(ofSize: 14)|a system font size'
  'UIFont.monospacedSystemFont(ofSize: 14, weight: .regular)|a system font size'
  'UIFont(name: FontAssets.sansBold, size: 17)|a literal custom font size'
  'Font.custom(FontAssets.sansBold, fixedSize: 17)|a literal custom font size'
)
for entry in "${literal_cases[@]}"; do
  fresh; printf 'let x = %s\n' "${entry%%|*}" > "$work/App/Literal.swift"
  expect_refusal "${entry#*|}: ${entry%%|*}" 1 \
    "App/Literal.swift:1 writes ${entry#*|}; use the generated tokens"
done

# ── companion surface ──────────────────────────────────────────────────────
# The app sells nothing: no commercial wording, no price, no billing provider,
# no billing address, and no page opened outside sign-in. Each reintroduction
# is refused for its own reason.
SOLD="; the app sells nothing and links to no billing page"
set_copy() {
  edit_json Resources/Localizable.xcstrings "d['strings']['$1']['localizations']['$2']['stringUnit']['value'] = '$3'"
  # Replacing existing copy also removes its old exceptions, just as a copy
  # change must. These commercial fixtures then exercise only their own guard.
  python3 - "$work/scripts/ci/jargon-allowlist.json" "$1" "$2" <<'PY_ALLOWLIST'
import json, sys
path, key, language = sys.argv[1:]
with open(path, encoding="utf-8") as source:
    data = json.load(source)
data["entries"] = [e for e in data["entries"] if (e["key"], e["language"]) != (key, language)]
with open(path, "w", encoding="utf-8") as destination:
    json.dump(data, destination, ensure_ascii=False, indent=2)
PY_ALLOWLIST
}

fresh; set_copy proximity.voluntary_activate en 'Upgrade to check in'
expect_refusal "an upgrade prompt in the English copy" 1 \
  "Localizable.xcstrings: proximity.voluntary_activate (en) carries commercial wording (\"Upgrade\")$SOLD"

fresh; set_copy proximity.voluntary_activate fr 'Passez à un abonnement'
expect_refusal "commercial wording in the French copy" 1 \
  "Localizable.xcstrings: proximity.voluntary_activate (fr) carries commercial wording (\"abonnement\")$SOLD"

fresh; set_copy session.no_organisation en 'See pricing on the web.'
expect_refusal "a pricing pointer in the no-organisation copy" 1 \
  "Localizable.xcstrings: session.no_organisation (en) carries commercial wording (\"pricing\")$SOLD"

fresh; set_copy proximity.voluntary_pledge en 'Choose a plan to continue.'
expect_refusal "plan wording in the copy" 1 \
  "Localizable.xcstrings: proximity.voluntary_pledge (en) carries commercial wording (\"plan\")$SOLD"

fresh; set_copy proximity.voluntary_pledge en 'Manage your subscription.'
expect_refusal "subscription wording in the copy" 1 \
  "Localizable.xcstrings: proximity.voluntary_pledge (en) carries commercial wording (\"subscription\")$SOLD"

fresh; set_copy proximity.voluntary_pledge fr 'Seulement 9 € par appareil.'
expect_refusal "a price in the copy" 1 \
  "Localizable.xcstrings: proximity.voluntary_pledge (fr) states a price (\"9 €\")$SOLD"

fresh; set_copy proximity.voluntary_pledge en 'Only $4 each.'
expect_refusal "a dollar price in the copy" 1 \
  "Localizable.xcstrings: proximity.voluntary_pledge (en) states a price (\"\$4\")$SOLD"

# A new key nothing references is also dead (p0-copy R2): two findings, each asserted.
fresh; edit_json Resources/Localizable.xcstrings 'd["strings"]["offer.checkout"] = d["strings"]["brand.name"]'
expect_refusal "a checkout key in the catalogue" 2 \
  "Localizable.xcstrings: offer.checkout carries commercial wording (\"checkout\")$SOLD"
expect_refusal "the unreferenced checkout key is also dead" 2 \
  "Localizable.xcstrings: offer.checkout is referenced nowhere in App/; delete the unused key"

fresh; edit_plist Info.plist 'd["NSHumanReadableCopyright"] = "Premium features available"'
expect_refusal "commercial wording in Info.plist" 1 "Info.plist carries commercial wording (\"Premium\")$SOLD"

fresh; printf '// Shows the paywall when the trial ends.\nlet shown = true\n' > "$work/App/Offer.swift"
expect_refusal "a paywall in app code" 1 "App/Offer.swift:1 carries commercial wording (\"paywall\")$SOLD"

fresh; mkdir -p "$work/App/Features"; printf 'let ready = true\nfunc openCheckout() {}\n' > "$work/App/Features/Offer.swift"
expect_refusal "a checkout action inside an identifier, in a subdirectory" 1 \
  "App/Features/Offer.swift:2 carries commercial wording (\"Checkout\")$SOLD"

fresh; printf 'import StoreKit\n' > "$work/App/Offer.swift"
expect_refusal "a store purchase API in app code" 1 \
  "App/Offer.swift:1 names a billing provider or store purchase API (\"StoreKit\")$SOLD"

fresh; printf 'let path = "/plans"\n' > "$work/App/Offer.swift"
expect_refusal "a billing path in app code" 1 "App/Offer.swift:1 names a billing destination (\"\"/plans\"\")$SOLD"

fresh; printf 'let label = "9 EUR"\n' > "$work/App/Offer.swift"
expect_refusal "a price in app code" 1 "App/Offer.swift:1 states a price (\"9 EUR\")$SOLD"

# The Console action this app no longer has: any page opened from App/ is refused.
open_cases=(
  '@Environment(\.openURL) private var openURL|openURL'
  'UIApplication.shared.open(console)|UIApplication.shared.open'
  'Link("Console", destination: console)|Link('
  'SFSafariViewController(url: console)|SFSafariViewController'
  'WKWebView(frame: .zero)|WKWebView'
  'ASWebAuthenticationSession(url: console, callbackURLScheme: nil) { _, _ in }|ASWebAuthenticationSession'
)
for entry in "${open_cases[@]}"; do
  fresh; printf 'let ready = true\n%s\n' "${entry%%|*}" > "$work/App/Offer.swift"
  expect_refusal "a page opened outside the app: ${entry#*|}" 1 \
    "App/Offer.swift:2 opens a page outside the app (\"${entry#*|}\")$SOLD"
done

fresh; printf '\n# packages: RevenueCat\n' >> "$work/project.yml"
expect_refusal "a billing provider in project.yml" 1 \
  "project.yml:$(($(wc -l < "$root/project.yml") + 2)) names a billing provider or store purchase API (\"RevenueCat\")$SOLD"

fresh; printf '\n// StoreKit products\n' >> "$work/packages/KoderaClient/Sources/KoderaClient/CoreMeClient.swift"
expect_refusal "a store purchase API in a package source" 1 \
  "packages/KoderaClient/Sources/KoderaClient/CoreMeClient.swift:$(($(wc -l < "$root/packages/KoderaClient/Sources/KoderaClient/CoreMeClient.swift") + 2)) names a billing provider or store purchase API (\"StoreKit\")$SOLD"

fresh; printf '\nlet invoices = "/invoices"\n' >> "$work/packages/KoderaDomain/Sources/KoderaDomain/ConsoleOrigin.swift"
expect_refusal "a billing path in a package source" 1 \
  "packages/KoderaDomain/Sources/KoderaDomain/ConsoleOrigin.swift:$(($(wc -l < "$root/packages/KoderaDomain/Sources/KoderaDomain/ConsoleOrigin.swift") + 2)) names a billing destination (\"\"/invoices\"\")$SOLD"

fresh; printf '\n// A paywall would live here.\n' >> "$work/packages/KoderaAuth/Sources/KoderaAuth/AppConfiguration.swift"
expect_refusal "a paywall in a package source" 1 \
  "packages/KoderaAuth/Sources/KoderaAuth/AppConfiguration.swift:$(($(wc -l < "$root/packages/KoderaAuth/Sources/KoderaAuth/AppConfiguration.swift") + 2)) carries commercial wording (\"paywall\")$SOLD"

fresh; printf '\n// .package(name: "Paddle")\n' >> "$work/packages/KoderaClient/Package.swift"
expect_refusal "a billing provider in a package manifest" 1 \
  "packages/KoderaClient/Package.swift:$(($(wc -l < "$root/packages/KoderaClient/Package.swift") + 2)) names a billing provider or store purchase API (\"Paddle\")$SOLD"

# The presence departure route is admitted only in its owning adapter.
proximity_source="packages/KoderaClient/Sources/KoderaClient/Proximity/CoreProximityClient.swift"
fresh; printf 'let route = "/api/v1/proximity/checkout"\n' > "$work/$proximity_source"
expect_clean "the exact presence departure route in its adapter"

fresh; printf 'let route = "/checkout"\n' > "$work/$proximity_source"
expect_refusal "a short commerce route in the presence adapter" 2 \
  "$proximity_source:1 carries commercial wording (\"checkout\")$SOLD"

fresh; printf 'let openCheckout = true\n' > "$work/$proximity_source"
expect_refusal "a commerce identifier in the presence adapter" 1 \
  "$proximity_source:1 carries commercial wording (\"Checkout\")$SOLD"

fresh; printf 'let route = "/api/v1/proximity/checkout"\n' > "$work/packages/KoderaClient/Sources/KoderaClient/CoreMeClient.swift"
expect_refusal "the presence departure route in another source" 1 \
  "packages/KoderaClient/Sources/KoderaClient/CoreMeClient.swift:1 carries commercial wording (\"checkout\")$SOLD"

# ── app icon (Noir 950 #08090A + Givre #EEF3F8) ────────────────────────────
fresh
python3 - "$work/project.yml" <<'PY'
import sys
p = sys.argv[1]
t = open(p, encoding="utf-8").read()
t = t.replace("      - path: App/Resources/Assets.xcassets\n        buildPhase: resources\n", "")
open(p, "w", encoding="utf-8").write(t)
PY
expect_refusal "missing Assets.xcassets resource in project.yml" 1 \
  "project.yml must bundle App/Resources/Assets.xcassets"

fresh
python3 - "$work/project.yml" <<'PY'
import sys
p = sys.argv[1]
t = open(p, encoding="utf-8").read()
t = t.replace("ASSETCATALOG_COMPILER_APPICON_NAME: AppIcon", "ASSETCATALOG_COMPILER_APPICON_NAME: LegacyIcon")
open(p, "w", encoding="utf-8").write(t)
PY
expect_refusal "wrong ASSETCATALOG_COMPILER_APPICON_NAME in project.yml" 1 \
  "project.yml must bind Kodera settings.base ASSETCATALOG_COMPILER_APPICON_NAME to AppIcon"

fresh
python3 - "$work/App/Resources/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png" <<'PY'
import struct, sys, zlib
def chunk(t, d):
    return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xFFFFFFFF)
ihdr = struct.pack(">IIBBBBB", 1024, 1024, 8, 6, 0, 0, 0)
row = b"\x00" + (b"\x08\x09\x0a\xff" * 1024)
png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(row * 1024)) + chunk(b"IEND", b"")
open(sys.argv[1], "wb").write(png)
PY
expect_refusal "an AppIcon-1024.png with an alpha channel" 1 \
  "AppIcon-1024.png must be an opaque 1024x1024 8-bit RGB PNG without alpha"

fresh
python3 - "$work/App/Resources/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png" <<'PY'
import struct, sys, zlib
def chunk(t, d):
    return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xFFFFFFFF)
ihdr = struct.pack(">IIBBBBB", 1024, 1024, 8, 2, 0, 0, 0)
cobalt_row = b"\x00" + (b"\x2b\x4b\xdb" * 1024)
center_row = b"\x00" + (b"\x2b\x4b\xdb" * 512) + (b"\xee\xf3\xf8" * 512)
rows = (cobalt_row * 512) + (center_row * 256) + (cobalt_row * 256)
png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b"")
open(sys.argv[1], "wb").write(png)
PY
expect_refusal "a legacy cobalt (#2B4BDB) AppIcon-1024.png background" 1 \
  "AppIcon-1024.png background must be exact Noir 950 (#08090A), never blue or light"

# ── store distribution (TestFlight privacy manifest + ExportOptions) ───────
fresh; edit_plist Info.plist 'del d["ITSAppUsesNonExemptEncryption"]'
expect_refusal "missing ITSAppUsesNonExemptEncryption in Info.plist" 1 \
  "Info.plist must declare ITSAppUsesNonExemptEncryption = false for TestFlight export compliance"

fresh; edit_plist PrivacyInfo.xcprivacy 'd["NSPrivacyTracking"] = True'
expect_refusal "NSPrivacyTracking enabled in PrivacyInfo.xcprivacy" 1 \
  "App/PrivacyInfo.xcprivacy must declare NSPrivacyTracking = false"

fresh; edit_plist PrivacyInfo.xcprivacy 'd["NSPrivacyCollectedDataTypes"] = []'
expect_refusal "missing collected data types in PrivacyInfo.xcprivacy" 1 \
  "App/PrivacyInfo.xcprivacy must declare non-tracking AppFunctionality collected data types"

fresh; edit_plist PrivacyInfo.xcprivacy 'd["NSPrivacyAccessedAPITypes"] = []'
expect_refusal "missing UserDefaults CA92.1 declaration in PrivacyInfo.xcprivacy" 1 \
  "App/PrivacyInfo.xcprivacy must declare NSPrivacyAccessedAPICategoryUserDefaults with reason CA92.1"

fresh
python3 - "$work/project.yml" <<'PY'
import sys
p = sys.argv[1]
t = open(p, encoding="utf-8").read()
t = t.replace("      - path: App/PrivacyInfo.xcprivacy\n        buildPhase: resources\n", "")
open(p, "w", encoding="utf-8").write(t)
PY
expect_refusal "missing PrivacyInfo.xcprivacy resource in project.yml" 1 \
  "project.yml must bundle App/PrivacyInfo.xcprivacy as a resource and exclude it from App sources"

fresh
python3 - "$work/Config/ExportOptions.plist" <<'PY'
import plistlib, sys
p = sys.argv[1]
d = plistlib.load(open(p, "rb"))
d["method"] = "ad-hoc"
plistlib.dump(d, open(p, "wb"))
PY
expect_refusal "non-store export method in Config/ExportOptions.plist" 1 \
  "Config/ExportOptions.plist must bind method = app-store-connect and teamID = UF5852SF57"

fresh
python3 - "$work/Config/ExportOptions.plist" <<'PY'
import plistlib, sys
p = sys.argv[1]
d = plistlib.load(open(p, "rb"))
d["teamID"] = "ABCDE12345"
plistlib.dump(d, open(p, "wb"))
PY
expect_refusal "foreign teamID in Config/ExportOptions.plist" 1 \
  "Config/ExportOptions.plist must bind method = app-store-connect and teamID = UF5852SF57"

# ── snapshot references and the snapshot library ────────────────────────────
# A synthetic reference keeps these cases independent of the recorded ones.
reference="AppTests/Snapshots/__Snapshots__/SelfTest/testReference.dark.png"
# write_reference [CHUNK_TYPE|truncated] — a clean 2x2 RGB PNG, optionally with
# one ancillary chunk after IHDR (valid CRC), or cut short.
write_reference() {
  python3 - "$work/$reference" "${1:-}" <<'PY'
import pathlib, struct, sys, zlib
path, extra = pathlib.Path(sys.argv[1]), sys.argv[2]
def chunk(ctype, data):
    return struct.pack(">I", len(data)) + ctype + data + struct.pack(">I", zlib.crc32(ctype + data))
ihdr = chunk(b"IHDR", struct.pack(">IIBBBBB", 2, 2, 8, 2, 0, 0, 0))
pixels = chunk(b"IDAT", zlib.compress((b"\x00" + b"\x08\x09\x0a" * 2) * 2)) + chunk(b"IEND", b"")
middle = chunk(extra.encode(), b"Software\x00recorder") if extra and extra != "truncated" else b""
raw = b"\x89PNG\r\n\x1a\n" + ihdr + middle + pixels
path.parent.mkdir(parents=True, exist_ok=True)
path.write_bytes(raw[:-6] if extra == "truncated" else raw)
PY
}

fresh; write_reference
expect_clean "a clean snapshot reference passes"

for chunk_type in tEXt iTXt zTXt eXIf caBX dSIG; do
  fresh; write_reference "$chunk_type"
  expect_refusal "a snapshot reference carrying the $chunk_type chunk" 1 \
    "$reference carries a $chunk_type chunk, which the repository refuses; re-record it through KoderaSnapshot, which strips it"
done

fresh; write_reference truncated
expect_refusal "a truncated snapshot reference" 1 "$reference is not a well-formed PNG; re-record it"

# edit_project OLD NEW — replaces exactly one occurrence in the copied project.yml.
edit_project() {
  python3 - "$work/project.yml" "$1" "$2" <<'PY'
import sys
path, old, new = sys.argv[1:]
text = open(path, encoding="utf-8").read()
if text.count(old) != 1:
    sys.exit(f"edit_project: {old!r} occurs {text.count(old)} times in project.yml")
open(path, "w", encoding="utf-8").write(text.replace(old, new))
PY
}

fresh; edit_project $'      - package: KoderaAuth\n      - target: KoderaNotificationService' $'      - package: KoderaAuth\n      - package: SnapshotTesting\n      - target: KoderaNotificationService'
expect_refusal "the snapshot library linked into the app target" 1 \
  "project.yml links SnapshotTesting into the Kodera app target; it is a KoderaAppTests-only dependency"

fresh; edit_project "    exactVersion: 1.19.7" "    from: 1.19.7"
expect_refusal "a remote package pinned by a range" 1 \
  "project.yml package SnapshotTesting must be pinned with exactVersion only"

fresh; edit_project "        product: SnapshotTesting" "        product: InlineSnapshotTesting"
expect_refusal "the inline snapshot product" 1 \
  "project.yml names InlineSnapshotTesting; only the SnapshotTesting product is approved"

fresh; printf '\n# InlineSnapshotTesting is not used.\n' >> "$work/project.yml"
expect_clean "project.yml may name an unused product in a comment"

fresh; edit_project $'        excludes:\n          - "**/__Snapshots__/**"\n' ""
expect_refusal "snapshot references copied into the test bundle" 1 \
  "project.yml KoderaAppTests sources must exclude \"**/__Snapshots__/**\", or two suites recording the same file name fail the build"

fresh; edit_project $'        excludes:\n          - "**/__Snapshots__/**"\n' $'        excludes:\n        includes:\n          - "**/__Snapshots__/**"\n'
expect_refusal "the snapshot pattern outside the excludes list" 1 \
  "project.yml KoderaAppTests sources must exclude \"**/__Snapshots__/**\", or two suites recording the same file name fail the build"

fresh; edit_project $'    exactVersion: 1.19.7\nsettings:' $'    exactVersion: 1.19.7\n  swift-collections:\n    url: https://github.com/apple/swift-collections\n    from: 1.1.0\nsettings:'
expect_refusal "a hyphenated remote package pinned by a range" 1 \
  "project.yml package swift-collections must be pinned with exactVersion only"

fresh; edit_project $'    exactVersion: 1.19.7\nsettings:' $'    exactVersion: 1.19.7\n  Collections:\n    github: apple/swift-collections\n    from: 1.1.0\nsettings:'
expect_refusal "a github: remote package pinned by a range" 1 \
  "project.yml package Collections must be pinned with exactVersion only"

fresh; edit_project "    exactVersion: 1.19.7" "    exactVersion:"
expect_refusal "an empty exactVersion" 1 \
  "project.yml package SnapshotTesting has an empty exactVersion"

fresh; edit_project $'    exactVersion: 1.19.7\nsettings:' $'    exactVersion: 1.19.7\n  swift-collections:\n    url: https://github.com/apple/swift-collections\n    exactVersion: 1.1.0\nsettings:'
expect_refusal "an exactly pinned package missing from the workspace lock" 1 \
  "swiftpm/Package.resolved has no pin for swift-collections (project.yml package swift-collections)"

fresh; rm -- "$work/swiftpm/Package.resolved"
expect_refusal "a missing workspace lock" 1 \
  "swiftpm/Package.resolved is missing; it locks the generated workspace's package graph (see docs/DEVELOPMENT.md)"

# edit_lock OLD NEW — replaces exactly one occurrence in the copied workspace lock.
edit_lock() {
  python3 - "$work/swiftpm/Package.resolved" "$1" "$2" <<'PY'
import sys
path, old, new = sys.argv[1:]
text = open(path, encoding="utf-8").read()
if text.count(old) != 1:
    sys.exit(f"edit_lock: {old!r} occurs {text.count(old)} times in the lock")
open(path, "w", encoding="utf-8").write(text.replace(old, new))
PY
}

fresh; edit_lock '"version" : "1.19.7"' '"version" : "1.19.6"'
expect_refusal "a workspace lock disagreeing with the snapshot exactVersion" 1 \
  "swiftpm/Package.resolved pins swift-snapshot-testing 1.19.6, but project.yml package SnapshotTesting has exactVersion 1.19.7"

fresh; edit_lock '"revision" : "050f1a346fbbac0ca2cfb15a95274f7bd1cf0ccf",' '"branch" : "main", "revision" : "050f1a346fbbac0ca2cfb15a95274f7bd1cf0ccf",'
expect_refusal "a workspace lock pin following a branch" 1 \
  "swiftpm/Package.resolved pin 'swift-syntax' must name a released version and its exact revision"

# ── could not look ─────────────────────────────────────────────────────────
# expect_unreadable LABEL — after the mutation was applied.
expect_unreadable() {
  local label="$1"
  shift
  run "$@"
  printf '%s\n' "$_out" | grep -qF "Nothing was checked." || fail "$label was not reported as unreadable
  actual output: $_out"
  [ "$_status" -eq 2 ] || fail "$label exited $_status, not 2
  actual output: $_out"
  cases=$((cases + 1))
  printf '  ok  %s\n' "$label is 'could not look' (exit 2), not clean"
}

fresh; rm -- "$work/App/Generated/TokenProvenance.json"
expect_unreadable "a missing input"

fresh; printf '{"strings": ' > "$work/App/Resources/Localizable.xcstrings"
expect_unreadable "an invalid JSON catalogue"

fresh; printf 'not a property list' > "$work/App/Info.plist"
expect_unreadable "an invalid Info.plist"

fresh; rm -- "$work/Config/Local.xcconfig.example"
expect_unreadable "a missing Config/Local.xcconfig.example"

fresh; rm -- "$work/project.yml"
expect_unreadable "a missing project.yml"

fresh; rm -r -- "$work/packages"
expect_unreadable "missing Swift packages"

fresh; rm -- "$work/App/PrivacyInfo.xcprivacy"
expect_unreadable "a missing PrivacyInfo.xcprivacy"

fresh; rm -- "$work/Config/ExportOptions.plist"
expect_unreadable "a missing Config/ExportOptions.plist"

# ── REL-10 binary-content release gate (FFI-ADR-0002 §8) ────────────────────
rel10_start=$cases
for bridge_name in KoderaCrypto KoderaCryptoFFI KoderaCryptoSpike KoderaCryptoSpikeFFI libkodera_rs_ffi; do
  fresh
  edit_project $'      - package: KoderaAuth\n      - target: KoderaNotificationService' \
    $'      - package: KoderaAuth\n      - package: '"$bridge_name"$'\n      - target: KoderaNotificationService'
  expect_refusal "REL-10 project dependency $bridge_name" 1 "REL-10 project.yml references"
done

fresh
edit_project $'      - package: KoderaAuth\n      - target: KoderaNotificationService' \
  $'      - package: KoderaAuth\n      - framework: libkodera_rs_ffi.a\n      - target: KoderaNotificationService'
expect_refusal "REL-10 project static archive link input" 1 "REL-10 project.yml references"

for value in '-lkodera_rs_ffi' '-l kodera_rs_ffi' 'kodera_rs_ffi.framework' \
             '-lKoderaCryptoFFI' '-l KoderaCryptoFFI' '-lKoderaCryptoVault'; do
  fresh
  printf '\nreleaseLinkInput: ["%s"]\n' "$value" >> "$work/project.yml"
  expect_refusal "REL-10 linker library input $value" 1 "REL-10 project.yml references"
done

fresh; edit_plist Info.plist 'd["ITSAppUsesNonExemptEncryption"] = True'
printf '\nreleaseLinkInput: KoderaCryptoFFI\n' >> "$work/project.yml"
expect_refusal "REL-10 source gate remains active with a changed export declaration" 2 \
  "REL-10 project.yml references"

# A hash or URL inside a quoted scalar is not a YAML/Swift comment. A real
# comment before a declaration must not hide that declaration either.
for value in '"Artifacts/#release/KoderaCryptoFFI.xcframework"' \
             "'Artifacts/#release/libkodera_rs_ffi.a'" \
             '"https://example.invalid/KoderaCryptoFFI.dylib"'; do
  fresh
  printf '\nreleaseLinkInput: %s # trailing comment\n' "$value" >> "$work/project.yml"
  expect_refusal "REL-10 quoted link input $value" 1 "REL-10 project.yml references"
done

fresh
printf '\n# KoderaCryptoFFI and libkodera_rs_ffi.a are forbidden.\n' >> "$work/project.yml"
printf '\n# KoderaCryptoSpike must stay absent.\n' >> "$work/project.yml"
expect_clean "REL-10 YAML documentation comments do not declare a link"

for yaml in \
  $'note: a "b\nreleaseLinkInput: "Artifacts/ # KoderaCryptoFFI.xcframework"\n' \
  $'releaseLinkInput: "Kodera\\\n  CryptoFFI"\n' \
  $'releaseLinkInput: "Kodera\\\r\n\t  CryptoFFI"\n' \
  $'releaseLinkInput: &a !!str "Kodera\\\n  CryptoFFI"\n' \
  $'releaseLinkInput: !!str "Artifacts/ # KoderaCryptoFFI.xcframework"\n' \
  $'releaseLinkInput: !!str &a \'Artifacts/ # KoderaCryptoFFI.xcframework\'\n' \
  $'releaseLinkInput: !<tag:yaml.org,2002:str> &a "Artifacts/ # KoderaCryptoFFI.xcframework"\n' \
  $'releaseLinkInput: !!str &a |\n  prefix # KoderaCryptoFFI.xcframework\n' \
  $'releaseLinkInput: &a !!str >\n  prefix # KoderaCryptoFFI.xcframework\n' \
  $'releaseLinkInput: !<tag:yaml.org,2002:str> &a |2-\n  prefix # KoderaCryptoFFI.xcframework\n' \
  $'releaseLinkInput: "KoderaCryp\\x74oFFI"\n' \
  $'releaseLinkInput: "KoderaCryp\\u0074oFFI"\n' \
  $'releaseLinkInput: "KoderaCryp\\U00000074oFFI"\n' \
  $'releaseLinkInput: |-\n  prefix # KoderaCryptoFFI.xcframework\n' \
  $'releaseLinkInput: >\n  prefix # KoderaCryptoFFI.xcframework\n' \
  $'releaseLinkInput: |2-\n  prefix # KoderaCryptoFFI.xcframework\n'; do
  fresh
  printf '\n%s' "$yaml" >> "$work/project.yml"
  expect_refusal "REL-10 YAML scalar content $yaml" 1 "REL-10 project.yml references"
done

for yaml in \
  $'note: KoderaCryp\\x74oFFI KoderaCryp\\u0074oFFI KoderaCryp\\U00000074oFFI\n' \
  $'note: \'KoderaCryp\\x74oFFI KoderaCryp\\u0074oFFI KoderaCryp\\U00000074oFFI\'\n' \
  $'note: !!str &a |\n  KoderaCryp\\x74oFFI KoderaCryp\\u0074oFFI KoderaCryp\\U00000074oFFI\n'; do
  fresh
  printf '\n%s' "$yaml" >> "$work/project.yml"
  expect_clean "REL-10 literal YAML escape content $yaml"
done

fresh
printf '\nnotes: |-\n  ordinary documentation\n# KoderaCryptoFFI is forbidden.\n' >> "$work/project.yml"
expect_clean "REL-10 YAML block scalar ends at a dedented comment"

fresh
printf '\nprotocol KoderaCryptoVault {}\n' >> "$work/packages/KoderaDomain/Sources/KoderaDomain/REL10Fixture.swift"
printf '\nlet vaultName = "KoderaCryptoVault"\n' >> "$work/packages/KoderaDomain/Package.swift"
printf '\nvaultName: KoderaCryptoVault\n' >> "$work/project.yml"
expect_clean "REL-10 pure Swift vault protocol remains admitted"

for declaration in \
  '.binaryTarget(name: "KoderaCryptoFFI", path: "Artifacts/Bridge.xcframework")' \
  '.binaryTarget(name: "Bridge", url: "https://example.invalid/KoderaCryptoFFI.xcframework.zip", checksum: "fixture")' \
  '/* documentation /* nested comment */ end */ .binaryTarget(name: "KoderaCryptoSpikeFFI", path: "Bridge.xcframework")' \
  '.binaryTarget(name: "KoderaCrypto\u{46}FI", path: "Bridge.xcframework")' \
  '.binaryTarget(name: #"KoderaCryptoFFI"#, path: "Bridge.xcframework")' \
  '.binaryTarget(name: ##"KoderaCryptoFFI"##, path: "Bridge.xcframework")' \
  '.linkedLibrary("kodera_rs_ffi")' \
  $'.binaryTarget(name: """\nKoderaCryptoFFI\n""", path: "Bridge.xcframework")'; do
  fresh
  mkdir -p "$work/packages/ReleaseFixture/Nested"
  printf 'import PackageDescription\nlet fixture: Target = %s\n' "$declaration" \
    > "$work/packages/ReleaseFixture/Nested/Package.swift"
  expect_refusal "REL-10 recursive Swift binary target $declaration" 1 \
    "REL-10 packages/ReleaseFixture/Nested/Package.swift references"
done

fresh
mkdir -p "$work/packages/ReleaseFixture"
printf 'let fixture = .binaryTarget(name: "KoderaCryp\\u{74}oFFI", path: "Bridge.xcframework")\n' \
  > "$work/packages/ReleaseFixture/Package@swift-6.0.swift"
expect_refusal "REL-10 version-specific Swift package manifest" 1 \
  "REL-10 packages/ReleaseFixture/Package@swift-6.0.swift references"

fresh
cat >> "$work/packages/KoderaDomain/Package.swift" <<'SWIFT'
// KoderaCryptoFFI is forbidden.
/* KoderaCryptoSpike /* libkodera_rs_ffi.a */ KoderaCrypto */
let fixtureURL = "https://example.invalid/#reference"
let fixtureRaw = #"/* harmless text */ // still a literal"#
SWIFT
expect_clean "REL-10 Swift nested comments, URL strings and raw strings stay distinct"

fresh
mkdir -p "$work/Vendor/Bridge"
printf 'let fixture = .linkedLibrary("kodera_rs_ffi")\n' > "$work/Vendor/Bridge/Package.swift"
expect_refusal "REL-10 Swift package outside packages" 1 "REL-10 Vendor/Bridge/Package.swift references"
rm -r -- "$work/Vendor"

for spec in App/Specs/links.yml App/Specs/links.yaml; do
  fresh
  mkdir -p "$work/App/Specs"
  printf '\ninclude:\n  - %s\n' "$spec" >> "$work/project.yml"
  printf 'releaseLinkInput: "kodera_rs_ffi.framework"\n' > "$work/$spec"
  expect_refusal "REL-10 included XcodeGen spec $spec" 1 "REL-10 $spec references"
done

fresh
printf 'releaseLinkInput: KoderaCryptoFFI\n' > "$work/sibling.yaml"
expect_refusal "REL-10 sibling XcodeGen spec" 1 "REL-10 sibling.yaml references"
rm -- "$work/sibling.yaml"

fresh
mv "$work/packages" "$scratch/OutsidePackages"
ln -s "$scratch/OutsidePackages" "$work/packages"
expect_unreadable "REL-10 symlinked package directory"
rm -- "$work/packages"
mv "$scratch/OutsidePackages" "$work/packages"

fresh
mkdir "$scratch/OutsideDirectory"
ln -s "$scratch/OutsideDirectory" "$work/App/LinkedDirectory"
expect_unreadable "REL-10 symlinked non-package directory"

for input in Package.swift links.yaml KoderaCrypto.a; do
  fresh
  ln -s "$scratch/AbsentLinkInput" "$work/App/$input"
  expect_unreadable "REL-10 symlinked link input $input"
done

for artifact in KoderaCryptoFFI.xcframework libkodera_rs_ffi.a KoderaCryptoFFI.framework libkodera_rs_ffi.dylib \
                KoderaCryptoSpike.xcframework KoderaCryptoSpike.framework KoderaCryptoSpikeFFI.dylib KoderaCrypto.a; do
  fresh
  mkdir -p "$work/App/ReleaseFixture"
  case "$artifact" in
    *.framework|*.xcframework) mkdir "$work/App/ReleaseFixture/$artifact" ;;
    *) printf 'synthetic archive' > "$work/App/ReleaseFixture/$artifact" ;;
  esac
  expect_refusal "REL-10 on-disk crypto artifact $artifact" 1 \
    "REL-10 App/ReleaseFixture/$artifact contains a forbidden crypto binary/framework"
done

fresh
printf 'unrelated archive' > "$work/packages/KoderaDomain/Unrelated.a"
expect_clean "REL-10 unrelated archive is admitted"

# Built artifacts live outside the copied source tree: only --release-app can
# detect their content. Include spaces in the path to exercise CLI arguments.
release_app="$scratch/Release Fixture.app"
fresh_release() {
  python3 - "$release_app" "${1:-}" "${2:-128}" <<'PY'
import pathlib, plistlib, shutil, sys
app, marker, offset = pathlib.Path(sys.argv[1]), sys.argv[2].encode(), int(sys.argv[3])
if app.exists():
    shutil.rmtree(app)
app.mkdir()
(app / "Info.plist").write_bytes(plistlib.dumps({
    "CFBundleExecutable": "ReleaseFixture", "ITSAppUsesNonExemptEncryption": False,
}, fmt=plistlib.FMT_BINARY))
with (app / "ReleaseFixture").open("wb") as binary:
    binary.write(b"\xcf\xfa\xed\xfe\x0c\x00\x00\x01")  # Synthetic arm64 Mach-O fixture, never executed.
    for _ in range(4):
        binary.write(b"\0" * 65536)
    binary.seek(offset)
    binary.write(marker)
nse = app / "PlugIns/KoderaNotificationService.appex"
nse.mkdir(parents=True, exist_ok=True)
(nse / "Info.plist").write_bytes(plistlib.dumps({"CFBundleExecutable": "KoderaNotificationService"}, fmt=plistlib.FMT_BINARY))
(nse / "KoderaNotificationService").write_bytes(b"\xcf\xfa\xed\xfe\x0c\x00\x00\x01" + b"\0" * 4096)
PY
}
edit_release_plist() {
  python3 - "$release_app/Info.plist" "$1" <<'PY'
import pathlib, plistlib, sys
path, expression = pathlib.Path(sys.argv[1]), sys.argv[2]
d = plistlib.loads(path.read_bytes())
exec(expression)
path.write_bytes(plistlib.dumps(d, fmt=plistlib.FMT_BINARY))
PY
}

fresh; fresh_release
expect_clean "REL-10 clean synthetic release bundle" --release-app "$release_app"
expect_clean "REL-10 clean standalone Mach-O" --release-app "$release_app/ReleaseFixture"

mv "$release_app" "$scratch/Release Fixture.APP"
expect_clean "REL-10 case-insensitive app bundle suffix" --release-app "$scratch/Release Fixture.APP"
mv "$scratch/Release Fixture.APP" "$release_app"

python3 - "$scratch/ReleaseFixture.ipa" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "w", compression=zipfile.ZIP_DEFLATED) as archive:
    archive.writestr("Payload/Fixture.app/Fixture", b"\xcf\xfa\xed\xfeuniffi_kodera_rs_ffi_fn_func_")
PY
expect_unreadable "REL-10 compressed IPA is not a standalone binary" --release-app "$scratch/ReleaseFixture.ipa"

for payload in '' 'plain text' '#!/bin/sh'; do
  printf '%s' "$payload" > "$scratch/NonBinary"
  expect_unreadable "REL-10 standalone non-Mach-O input '$payload'" --release-app "$scratch/NonBinary"
done

for value in '' '   '; do
  expect_unreadable "REL-10 empty release argument '$value'" --release-app "$value"
done

for executable in Info.plist ReleaseFixture info.plist releasefixture; do
  fresh_release
  case "$executable" in
    Info.plist|info.plist) canonical=Info.plist ;;
    *) canonical=ReleaseFixture; printf 'plain text' > "$release_app/ReleaseFixture" ;;
  esac
  # On a case-sensitive filesystem, give both spellings the same identity.
  if [ ! -e "$release_app/$executable" ]; then
    ln "$release_app/$canonical" "$release_app/$executable"
  fi
  edit_release_plist 'd["CFBundleExecutable"] = "'"$executable"'"'
  expect_unreadable "REL-10 non-Mach-O bundle executable $executable" --release-app "$release_app"
done

for name in .ENV .EnV.fixture; do
  fresh_release
  edit_release_plist 'd["CFBundleExecutable"] = "'"$name"'"'
  expect_refusal "REL-10 case-folded private executable name $name" 1 \
    "REL-10 release Info.plist must name a bundle-local CFBundleExecutable" --release-app "$release_app"
done

for name in 'ReleaseFixture\x00' 'ReleaseFixture\n' 'ReleaseFixture\x7f'; do
  fresh_release
  edit_release_plist 'd["CFBundleExecutable"] = "'"$name"'"'
  expect_refusal "REL-10 binary plist executable containing a control character $name" 1 \
    "REL-10 release Info.plist must name a bundle-local CFBundleExecutable" --release-app "$release_app"
done

for marker in uniffi_kodera_rs_ffi_fn_func_ ffi_kodera_rs_ffi_contract_version KoderaCryptoFFI \
              kodera_rs_ffi KoderaCryptoSpikeFFI; do
  for offset in 128 65529; do
    fresh_release "$marker" "$offset"
    expect_refusal "REL-10 static symbol $marker at byte $offset" 1 \
      "REL-10 release ReleaseFixture contains linked crypto symbol" --release-app "$release_app"
  done
done

fresh_release
mkdir "$release_app/Frameworks"
printf '\317\372\355\376uniffi_kodera_rs_ffi_fn_func_' > "$release_app/Frameworks/Innocent.dat"
expect_refusal "REL-10 embedded Mach-O detected by content with an unrelated filename" 1 \
  "REL-10 release Frameworks/Innocent.dat contains linked crypto symbol" --release-app "$release_app"

fresh_release
printf '!<arch>\nkodera_rs_ffi' > "$release_app/Archive.dat"
expect_refusal "REL-10 renamed static archive detected by header" 1 \
  "REL-10 release Archive.dat contains linked crypto symbol" --release-app "$release_app"
expect_refusal "REL-10 standalone renamed static archive" 1 \
  "REL-10 release Archive.dat contains linked crypto symbol" --release-app "$release_app/Archive.dat"
printf '!<arch>\nordinary archive' > "$release_app/Archive.dat"
expect_clean "REL-10 unrelated renamed static archive" --release-app "$release_app/Archive.dat"

fresh_release
mkdir "$release_app/.git"
printf '\317\372\355\376kodera_rs_ffi' > "$release_app/.git/Hidden.dat"
expect_refusal "REL-10 hidden Mach-O inside a release .git directory" 1 \
  "REL-10 release .git/Hidden.dat contains linked crypto symbol" --release-app "$release_app"

for artifact in KoderaCryptoFFI.dylib KoderaCrypto.a KoderaCryptoSpike.xcframework KoderaCryptoSpike.framework; do
  fresh_release
  case "$artifact" in
    *.framework|*.xcframework) mkdir "$release_app/$artifact" ;;
    *) printf 'opaque library' > "$release_app/$artifact" ;;
  esac
  expect_refusal "REL-10 root-level release library $artifact" 1 \
    "REL-10 release $artifact embeds a forbidden crypto framework/library" --release-app "$release_app"
done

for component in frameworks SharedFrameworks pLuGiNs; do
  fresh_release
  if [ "$component" = "pLuGiNs" ] && [ -d "$release_app/pLuGiNs" ]; then
    # On case-insensitive filesystems, rename PlugIns -> pLuGiNs in place while preserving KoderaNotificationService.appex.
    mv "$release_app/PlugIns" "$release_app/pLuGiNs.tmp" && mv "$release_app/pLuGiNs.tmp" "$release_app/pLuGiNs"
  fi
  mkdir -p "$release_app/$component/KoderaCryptoFFI"
  expect_refusal "REL-10 case-folded embedded directory $component" 1 \
    "REL-10 release $component/KoderaCryptoFFI embeds a forbidden crypto framework/library" --release-app "$release_app"
done

fresh_release
cp "$release_app/ReleaseFixture" "$scratch/KoderaCryptoFFI.dylib"
expect_refusal "REL-10 standalone forbidden library name" 1 \
  "REL-10 release KoderaCryptoFFI.dylib embeds a forbidden crypto framework/library" \
  --release-app "$scratch/KoderaCryptoFFI.dylib"

for artifact in KoderaCryptoFFI.framework KoderaCryptoSpike.framework libkodera_rs_ffi.dylib; do
  fresh_release
  mkdir -p "$release_app/Frameworks/$artifact"
  expect_refusal "REL-10 embedded crypto entry $artifact" 1 \
    "REL-10 release Frameworks/$artifact embeds a forbidden crypto framework/library" --release-app "$release_app"
done

fresh_release uniffi_kodera_rs_ffi_fn_func_
expect_refusal "REL-10 standalone statically linked Mach-O" 1 \
  "REL-10 release ReleaseFixture contains linked crypto symbol" --release-app "$release_app/ReleaseFixture"

for expression in 'd["ITSAppUsesNonExemptEncryption"] = True' \
                  'del d["ITSAppUsesNonExemptEncryption"]' \
                  'd["ITSAppUsesNonExemptEncryption"] = "false"'; do
  fresh_release
  edit_release_plist "$expression"
  expect_refusal "REL-10 unqualified built export declaration: $expression" 1 \
    "REL-10 release Info.plist must declare ITSAppUsesNonExemptEncryption = false" --release-app "$release_app"
done

fresh_release; rm "$release_app/Info.plist"
expect_unreadable "REL-10 missing built Info.plist" --release-app "$release_app"
fresh_release; printf 'invalid plist' > "$release_app/Info.plist"
expect_unreadable "REL-10 malformed built Info.plist" --release-app "$release_app"
fresh_release; rm "$release_app/ReleaseFixture"
expect_refusal "REL-10 missing built executable" 1 \
  "REL-10 release CFBundleExecutable must exist" --release-app "$release_app"
fresh_release; edit_release_plist 'd["CFBundleExecutable"] = "../outside"'
expect_refusal "REL-10 built executable path escapes the bundle" 1 \
  "REL-10 release Info.plist must name a bundle-local CFBundleExecutable" --release-app "$release_app"
expect_unreadable "REL-10 nonexistent release artifact" --release-app "$scratch/Absent.app"
fresh_release
mv "$release_app/ReleaseFixture" "$scratch/OutsideBinary"
ln -s "$scratch/OutsideBinary" "$release_app/ReleaseFixture"
expect_refusal "REL-10 symlinked built executable" 1 \
  "REL-10 release CFBundleExecutable must exist" --release-app "$release_app"

# An unbounded read would fail this fixture even when the file is small.
python3 - "$check" <<'PY'
import io, runpy, sys
gate = runpy.run_path(sys.argv[1])
class BoundedBinary(io.BytesIO):
    def read(self, size=-1):
        assert 0 < size <= 65536, f"unbounded binary read: {size}"
        return super().read(size)
class BinaryPath:
    def open(self, mode):
        assert mode == "rb"
        return BoundedBinary(b"\xcf\xfa\xed\xfe" + b"\0" * 65526 + b"uniffi_kodera_rs_ffi_fn_func_")
assert gate["rel10_binary_symbols"](BinaryPath(), required=True) == [
    b"ffi_kodera_rs_ffi_", b"kodera_rs_ffi", b"uniffi_kodera_rs_ffi_",
]
PY
cases=$((cases + 1))
printf '  ok  REL-10 bounded binary reads preserve split symbols\n'

# Lower the production constants in an isolated module so exact-limit and
# over-limit cases need only tiny files, never hundreds of MiB or 10,001 entries.
python3 - "$check" <<'PY'
import contextlib, io, os, pathlib, plistlib, runpy, sys, tempfile
from unittest import mock

g = runpy.run_path(sys.argv[1])
state = g["main"].__globals__
state["findings"] = lambda root: []
assert g["REL10_MAX_FILE_BYTES"] == 256 * 1024 * 1024
assert g["REL10_MAX_TOTAL_BYTES"] == 512 * 1024 * 1024
assert g["REL10_MAX_BUNDLE_ENTRIES"] == 10_000

def expect(path, status, message=None):
    output = io.StringIO()
    with contextlib.redirect_stdout(output):
        actual = g["main"]([sys.argv[1], ".", "--release-app", str(path)])
    text = output.getvalue()
    assert actual == status, (path, actual, text)
    assert "Traceback" not in text, text
    if status == 2:
        assert "Nothing was checked." in text and text.count("::error::") == 1, text
    if message:
        assert message in text, text

with tempfile.TemporaryDirectory(prefix="rel10-limits-") as temporary:
    root = pathlib.Path(temporary)
    binary = root / "Fixture"
    data = b"\xcf\xfa\xed\xfe\x0c\x00\x00\x01" + b"\0" * 8
    binary.write_bytes(data)
    state["REL10_MAX_FILE_BYTES"] = len(data)
    expect(binary, 0)
    binary.write_bytes(data + b"\0")
    expect(binary, 2, "per-file byte limit")
    state["REL10_MAX_FILE_BYTES"] = g["REL10_MAX_FILE_BYTES"]
    state["REL10_MAX_TOTAL_BYTES"] = len(data)
    binary.write_bytes(data)
    expect(binary, 0)
    binary.write_bytes(data + b"\0")
    expect(binary, 2, "total byte limit")
    state["REL10_MAX_TOTAL_BYTES"] = g["REL10_MAX_TOTAL_BYTES"]

    app = root / "Fixture.app"
    app.mkdir()
    plist = app / "Info.plist"
    plist_bytes = plistlib.dumps({"CFBundleExecutable": "Fixture", "ITSAppUsesNonExemptEncryption": False})
    plist.write_bytes(plist_bytes)
    (app / "Fixture").write_bytes(data)
    nse = app / "PlugIns/KoderaNotificationService.appex"
    nse.mkdir(parents=True)
    nse_plist_bytes = plistlib.dumps({"CFBundleExecutable": "KoderaNotificationService"}, fmt=plistlib.FMT_BINARY)
    (nse / "Info.plist").write_bytes(nse_plist_bytes)
    (nse / "KoderaNotificationService").write_bytes(data)
    extra = app / "Extra.dat"
    extra.write_bytes(data)
    state["REL10_MAX_TOTAL_BYTES"] = len(plist_bytes) + 3 * len(data) + 8
    expect(app, 0)
    state["REL10_MAX_TOTAL_BYTES"] -= 1
    expect(app, 2, "total byte limit")
    state["REL10_MAX_TOTAL_BYTES"] = g["REL10_MAX_TOTAL_BYTES"]
    state["REL10_MAX_FILE_BYTES"] = len(plist_bytes) - 1
    expect(app, 2, "per-file byte limit")
    state["REL10_MAX_FILE_BYTES"] = g["REL10_MAX_FILE_BYTES"]

    extra.unlink()
    state["REL10_MAX_BUNDLE_ENTRIES"] = 6
    expect(app, 0)
    (app / "EmptyDirectory").mkdir()
    expect(app, 2, "bundle entry limit")
    state["REL10_MAX_BUNDLE_ENTRIES"] = g["REL10_MAX_BUNDLE_ENTRIES"]

    with mock.patch.dict(state, rel10_tree=lambda *args, **kwargs: iter([plist])):
        expect(app, 2, "was not checked as a required binary")
    # Model differing path spellings while the walk yields canonical names,
    # even when this test runs on a case-sensitive filesystem.
    for name, canonical in (("info.plist", plist), ("fixture", app / "Fixture")):
        (app / "Fixture").write_bytes(b"plain text")
        alias = app / name
        created_alias = not alias.exists()
        if created_alias:
            alias.hardlink_to(canonical)
        plist.write_bytes(plistlib.dumps({"CFBundleExecutable": name, "ITSAppUsesNonExemptEncryption": False}))
        with mock.patch.dict(state, rel10_tree=lambda *args, **kwargs: iter([plist, app / "Fixture"])):
            expect(app, 2, "must be a Mach-O binary or static archive")
        if created_alias:
            alias.unlink()

    for value in ("", "   ", "Fixture\x00.app"):
        expect(value, 2, "nonempty and contain no NUL bytes")
    plist.unlink()
    os.mkfifo(plist)
    # A regression must fail immediately rather than opening a FIFO and hanging.
    with mock.patch.object(pathlib.Path, "open", side_effect=AssertionError("opened a FIFO")):
        expect(app, 2, "regular, nonsymlink file")

    source = root / "Source"
    source.mkdir()
    (source / "project.yml").write_text('releaseLinkInput: KoderaCryptoFFI\n', encoding="utf-8")
    for info in ({}, {"ITSAppUsesNonExemptEncryption": True}, {"ITSAppUsesNonExemptEncryption": False}):
        assert len(g["rel10_source_findings"](source, info)) == 1, info
    # Pruned private directories cannot conceal unchecked source trees.
    private = source / ".env"
    private.mkdir()
    (private / "LinkedDirectory").symlink_to(root, target_is_directory=True)
    with mock.patch.object(pathlib.Path, "open", side_effect=AssertionError("read private content")):
        try:
            g["rel10_source_findings"](source)
        except g["Unreadable"]:
            pass
        else:
            raise AssertionError("private source directory was silently omitted")

# Quoting begins only at scalar starts; block content is literal, including #.
active = g["rel10_yaml_active"]
for prefix in ('', 'key: ', '- ', '? ', '[', '{key: ', '[safe, '):
    assert '# KoderaCryptoFFI' in active(prefix + '"# KoderaCryptoFFI"'), prefix
for plain in ('a "b', "a 'b", 'a- "b', 'https://host/ "b'):
    assert 'KoderaCryptoFFI' not in active('note: ' + plain + ' # KoderaCryptoFFI\n'), plain
for indicator in ('|', '|-', '|2-', '>', '>+2'):
    value = active('note: ' + indicator + '\n\n  a # KoderaCryptoFFI\n# removed\n')
    assert '# KoderaCryptoFFI' in value and '# removed' not in value, value
for ending in ('\n', '\r\n'):
    assert 'KoderaCryptoFFI' in active('key: "Kodera\\' + ending + ' \tCryptoFFI"')
for properties in ('!local', '!!str', '&a', '!<tag:yaml.org,2002:str>', '&a !!str', '!!str &a'):
    assert '# KoderaCryptoFFI' in active('key: ' + properties + ' "# KoderaCryptoFFI"'), properties
    assert 'KoderaCryptoFFI' in active('key: ' + properties + ' "Kodera\\\n  CryptoFFI"'), properties
    assert '# KoderaCryptoFFI' in active('key: ' + properties + ' |\n  # KoderaCryptoFFI\n'), properties
for escape in (r'\x74', r'\u0074', r'\U00000074'):
    encoded = 'KoderaCryp' + escape + 'oFFI'
    assert 'KoderaCryptoFFI' in active('key: "' + encoded + '"'), escape
    for literal in (encoded, "'" + encoded + "'", '|\n  ' + encoded, '"' + encoded.replace('\\', '\\\\') + '"'):
        assert 'KoderaCryptoFFI' not in active('key: ' + literal), literal
PY
cases=$((cases + 1))
printf '  ok  REL-10 byte/entry caps, FIFO/path refusals and YAML scalar boundaries\n'

fresh
printf '\377' >> "$work/packages/KoderaDomain/Package.swift"
expect_unreadable "REL-10 invalid UTF-8 link input"

fresh
fresh_release
mkdir -p "$release_app/PlugIns/KoderaNotificationService.appex"
python3 - "$release_app" <<'PY'
import pathlib, plistlib, struct, sys
app = pathlib.Path(sys.argv[1])
ext = app / "PlugIns/KoderaNotificationService.appex"
(ext / "Info.plist").write_bytes(plistlib.dumps({"CFBundleExecutable": "KoderaNotificationService"}))
arm64_hdr = b"\xcf\xfa\xed\xfe" + struct.pack("<I", 0x0100000C)
(ext / "KoderaNotificationService").write_bytes(arm64_hdr + b"\0" * 64 + b"KoderaCryptoFFI" + b"\0" * 64)
PY
expect_refusal "REL-10 crypto symbol inside PlugIns/KoderaNotificationService.appex binary" 1 \
  "REL-10 release PlugIns/KoderaNotificationService.appex/KoderaNotificationService contains linked crypto symbol KoderaCryptoFFI" \
  --release-app "$release_app"

[ "$((cases - rel10_start))" -eq 124 ] || fail "REL-10 case coverage changed: ran $((cases - rel10_start)), expected 124"

fresh
expect_clean "the copy passes again once restored"

# ── D-G3 combined binary size budget gate (< 20,000,000 B) ───────────────────
fresh
fresh_release
mkdir -p "$release_app/Frameworks/LiveKitWebRTC.framework" "$release_app/Frameworks/RustLiveKitFFI.framework"
python3 - "$release_app" <<'PY'
import pathlib, struct, sys
app = pathlib.Path(sys.argv[1])
arm64_hdr = b"\xcf\xfa\xed\xfe" + struct.pack("<I", 0x0100000C)
(app / "Frameworks/LiveKitWebRTC.framework/LiveKitWebRTC").write_bytes(arm64_hdr + b"\0" * 12_000_000)
(app / "Frameworks/RustLiveKitFFI.framework/RustLiveKitFFI").write_bytes(arm64_hdr + b"\0" * 1_900_000)
PY
expect_clean "D-G3 release bundle under 20,000,000 B combined budget" --release-app "$release_app"

fresh
fresh_release
mkdir -p "$release_app/Frameworks/LiveKitWebRTC.framework"
python3 - "$release_app" <<'PY'
import pathlib, struct, sys
app = pathlib.Path(sys.argv[1])
arm64_hdr = b"\xcf\xfa\xed\xfe" + struct.pack("<I", 0x0100000C)
(app / "Frameworks/LiveKitWebRTC.framework/LiveKitWebRTC").write_bytes(arm64_hdr + b"\0" * 19_000_000)
PY
expect_refusal "D-G3 release bundle over 20,000,000 B combined budget" 1 \
  "D-G3 combined release binary size" --release-app "$release_app"

fresh
fresh_release
mkdir -p "$release_app/Frameworks/LiveKitWebRTC.framework"
python3 - "$release_app" <<'PY'
import pathlib, struct, sys
app = pathlib.Path(sys.argv[1])
# 32-bit fat Mach-O containing only an x86_64 slice (0x01000007), no arm64 slice.
slice_data = b"\xcf\xfa\xed\xfe" + struct.pack("<I", 0x01000007) + b"\0" * 4096
header = struct.pack(">II", 0xCAFEBABE, 1) + struct.pack(">IIIII", 0x01000007, 3, 4096, len(slice_data), 12)
payload = header.ljust(4096, b"\0") + slice_data
(app / "Frameworks/LiveKitWebRTC.framework/LiveKitWebRTC").write_bytes(payload)
PY
expect_unreadable "D-G3 fat Mach-O without arm64 slice" --release-app "$release_app"

fresh
fresh_release
mkdir -p "$release_app/Frameworks/LiveKitWebRTC.framework"
python3 - "$release_app" <<'PY'
import pathlib, struct, sys
app = pathlib.Path(sys.argv[1])
# Single-arch thin x86_64 Mach-O (0x01000007), not arm64.
(app / "Frameworks/LiveKitWebRTC.framework/LiveKitWebRTC").write_bytes(
    b"\xcf\xfa\xed\xfe" + struct.pack("<I", 0x01000007) + b"\0" * 4096
)
PY
expect_unreadable "D-G3 thin x86_64 Mach-O" --release-app "$release_app"

fresh
fresh_release
mkdir -p "$release_app/Frameworks/LiveKitWebRTC.framework"
python3 - "$release_app" <<'PY'
import pathlib, struct, sys
app = pathlib.Path(sys.argv[1])
# Thin Mach-O with cputype == 0 must fail closed.
(app / "Frameworks/LiveKitWebRTC.framework/LiveKitWebRTC").write_bytes(
    b"\xcf\xfa\xed\xfe" + struct.pack("<I", 0) + b"\0" * 4096
)
PY
expect_unreadable "D-G3 thin Mach-O with zero cputype" --release-app "$release_app"

fresh
fresh_release
mkdir -p "$release_app/Frameworks/LiveKitWebRTC.framework"
python3 - "$release_app" <<'PY'
import pathlib, struct, sys
app = pathlib.Path(sys.argv[1])
# Fat header advertises arm64 (0x0100000C), but embedded Mach-O slice header is x86_64 (0x01000007).
slice_data = b"\xcf\xfa\xed\xfe" + struct.pack("<I", 0x01000007) + b"\0" * 4096
header = struct.pack(">II", 0xCAFEBABE, 1) + struct.pack(">IIIII", 0x0100000C, 0, 4096, len(slice_data), 12)
payload = header.ljust(4096, b"\0") + slice_data
(app / "Frameworks/LiveKitWebRTC.framework/LiveKitWebRTC").write_bytes(payload)
PY
expect_unreadable "D-G3 fat arm64 header with embedded x86_64 slice mismatch" --release-app "$release_app"

fresh
fresh_release
mkdir -p "$release_app/Frameworks" "$work/outside.framework"
ln -s "$work/outside.framework" "$release_app/Frameworks/Sneaky.framework"
expect_unreadable "D-G3 symlinked framework entry under Frameworks" --release-app "$release_app"

fresh
fresh_release
mkdir -p "$release_app/Frameworks"
printf '\317\372\355\376\014\000\000\001' > "$work/outside.dylib"
ln -s "$work/outside.dylib" "$release_app/Frameworks/Sneaky.dylib"
expect_unreadable "D-G3 file symlink under Frameworks" --release-app "$release_app"

fresh
fresh_release
mkdir -p "$release_app/Frameworks"
ln -s "$work/nonexistent-target.framework" "$release_app/Frameworks/Dangling.framework"
expect_unreadable "D-G3 dangling symlink under Frameworks" --release-app "$release_app"

fresh
fresh_release
mkdir -p "$release_app/Frameworks/LiveKitWebRTC.framework" "$release_app/PlugIns/KoderaNotificationService.appex"
python3 - "$release_app" <<'PY'
import pathlib, plistlib, struct, sys
app = pathlib.Path(sys.argv[1])
arm64_hdr = b"\xcf\xfa\xed\xfe" + struct.pack("<I", 0x0100000C)
(app / "Frameworks/LiveKitWebRTC.framework/LiveKitWebRTC").write_bytes(arm64_hdr + b"\0" * 16_000_000)
ext = app / "PlugIns/KoderaNotificationService.appex"
(ext / "Info.plist").write_bytes(plistlib.dumps({"CFBundleExecutable": "KoderaNotificationService"}))
(ext / "KoderaNotificationService").write_bytes(arm64_hdr + b"\0" * 200_000)
PY
expect_clean "D-G3 release bundle with PlugIns/KoderaNotificationService.appex under budget" --release-app "$release_app"

fresh
fresh_release
mkdir -p "$release_app/Frameworks/LiveKitWebRTC.framework" "$release_app/PlugIns/KoderaNotificationService.appex"
python3 - "$release_app" <<'PY'
import pathlib, plistlib, struct, sys
app = pathlib.Path(sys.argv[1])
arm64_hdr = b"\xcf\xfa\xed\xfe" + struct.pack("<I", 0x0100000C)
(app / "Frameworks/LiveKitWebRTC.framework/LiveKitWebRTC").write_bytes(arm64_hdr + b"\0" * 18_000_000)
ext = app / "PlugIns/KoderaNotificationService.appex"
(ext / "Info.plist").write_bytes(plistlib.dumps({"CFBundleExecutable": "KoderaNotificationService"}))
(ext / "KoderaNotificationService").write_bytes(arm64_hdr + b"\0" * 1_000_000)
PY
expect_refusal "D-G3 PlugIns/KoderaNotificationService.appex pushes combined size over 20,000,000 B" 1 \
  "D-G3 combined release binary size" --release-app "$release_app"

fresh
fresh_release
rm -rf "$release_app/PlugIns/KoderaNotificationService.appex"
expect_refusal "D-G3 release bundle missing PlugIns/KoderaNotificationService.appex" 1 \
  "D-G3 release bundle must embed PlugIns/KoderaNotificationService.appex" --release-app "$release_app"

fresh; edit_plist Info.plist 'd.pop("KoderaAppIdentifierPrefix", None)'
expect_refusal "App/Info.plist missing KoderaAppIdentifierPrefix" 1 \
  "Info.plist must declare KoderaAppIdentifierPrefix = \$(AppIdentifierPrefix)"

# ── D-G3 near-limit warning band (< 250,000 B remaining) ───────────────────
fresh
fresh_release
mkdir -p "$release_app/Frameworks/LiveKitWebRTC.framework" "$release_app/PlugIns/KoderaNotificationService.appex"
python3 - "$release_app" <<'PY'
import pathlib, plistlib, struct, sys
app = pathlib.Path(sys.argv[1])
arm64_hdr = b"\xcf\xfa\xed\xfe" + struct.pack("<I", 0x0100000C)
# 18,300,000 + 200,000 + 1,411,528 = 19,911,528 B (88,472 B remaining < 250,000 B warning threshold)
(app / "Frameworks/LiveKitWebRTC.framework/LiveKitWebRTC").write_bytes(arm64_hdr + b"\0" * 18_299_992)
ext = app / "PlugIns/KoderaNotificationService.appex"
(ext / "Info.plist").write_bytes(plistlib.dumps({"CFBundleExecutable": "KoderaNotificationService"}))
(ext / "KoderaNotificationService").write_bytes(arm64_hdr + b"\0" * 199_992)
PY
cases=$((cases + 1))
set +e
warn_out="$(python3 "$check" "$work" --release-app "$release_app" 2>&1)"
warn_rc=$?
set -e
[ "$warn_rc" -eq 0 ] || fail "D-G3 near-limit warning exited $warn_rc: $warn_out"
printf '%s\n' "$warn_out" | grep -q '::warning::D-G3 release binary headroom is below 250,000 B' \
  || fail "D-G3 near-limit warning missing ::warning::: $warn_out"
warn_count="$(printf '%s\n' "$warn_out" | grep -c '^::warning::D-G3 ' || true)"
[ "$warn_count" -eq 1 ] || fail "D-G3 near-limit expected 1 warning, got $warn_count: $warn_out"
printf '%s\n' "$warn_out" | grep -q 'remaining=88,472 B' \
  || fail "D-G3 near-limit summary missing exact remaining=88,472 B: $warn_out"
printf '%s\n' "$warn_out" | grep -qxF 'app resources are complete and match their pins' \
  || fail "D-G3 near-limit missing clean footer: $warn_out"
echo "  ok  D-G3 near-limit emits ::warning:: and still exits 0"

fresh
fresh_release
mkdir -p "$release_app/Frameworks/LiveKitWebRTC.framework" "$release_app/PlugIns/KoderaNotificationService.appex"
python3 - "$release_app" <<'PY'
import pathlib, plistlib, struct, sys
app = pathlib.Path(sys.argv[1])
arm64_hdr = b"\xcf\xfa\xed\xfe" + struct.pack("<I", 0x0100000C)
# Exact 250,000 B headroom boundary: 18,138,472 + 200,000 + 1,411,528 = 19,750,000 B -> 0 warnings
(app / "Frameworks/LiveKitWebRTC.framework/LiveKitWebRTC").write_bytes(arm64_hdr + b"\0" * 18_138_464)
ext = app / "PlugIns/KoderaNotificationService.appex"
(ext / "Info.plist").write_bytes(plistlib.dumps({"CFBundleExecutable": "KoderaNotificationService"}))
(ext / "KoderaNotificationService").write_bytes(arm64_hdr + b"\0" * 199_992)
PY
cases=$((cases + 1))
set +e
boundary_out="$(python3 "$check" "$work" --release-app "$release_app" 2>&1)"
boundary_rc=$?
set -e
[ "$boundary_rc" -eq 0 ] || fail "D-G3 exact 250,000 B boundary exited $boundary_rc: $boundary_out"
if printf '%s\n' "$boundary_out" | grep -q '::warning::D-G3'; then
  fail "D-G3 exact 250,000 B boundary must not emit ::warning::: $boundary_out"
fi
printf '%s\n' "$boundary_out" | grep -q 'remaining=250,000 B' \
  || fail "D-G3 exact boundary summary missing remaining=250,000 B: $boundary_out"
printf '%s\n' "$boundary_out" | grep -qxF 'app resources are complete and match their pins' \
  || fail "D-G3 exact boundary missing clean footer: $boundary_out"
echo "  ok  D-G3 exact 250,000 B boundary emits no ::warning::"

fresh
fresh_release
mkdir -p "$release_app/Frameworks/LiveKitWebRTC.framework" "$release_app/PlugIns/KoderaNotificationService.appex"
python3 - "$release_app" <<'PY'
import pathlib, plistlib, struct, sys
app = pathlib.Path(sys.argv[1])
arm64_hdr = b"\xcf\xfa\xed\xfe" + struct.pack("<I", 0x0100000C)
# 16,000,000 + 200,000 + 1,411,528 = 17,611,528 B (2,388,472 B remaining >= 250,000 B)
(app / "Frameworks/LiveKitWebRTC.framework/LiveKitWebRTC").write_bytes(arm64_hdr + b"\0" * 15_999_992)
ext = app / "PlugIns/KoderaNotificationService.appex"
(ext / "Info.plist").write_bytes(plistlib.dumps({"CFBundleExecutable": "KoderaNotificationService"}))
(ext / "KoderaNotificationService").write_bytes(arm64_hdr + b"\0" * 199_992)
PY
cases=$((cases + 1))
set +e
ok_out="$(python3 "$check" "$work" --release-app "$release_app" 2>&1)"
ok_rc=$?
set -e
[ "$ok_rc" -eq 0 ] || fail "D-G3 comfortable headroom exited $ok_rc: $ok_out"
if printf '%s\n' "$ok_out" | grep -q '::warning::D-G3'; then
  fail "D-G3 comfortable headroom must not emit ::warning::: $ok_out"
fi
printf '%s\n' "$ok_out" | grep -qxF 'app resources are complete and match their pins' \
  || fail "D-G3 comfortable headroom missing clean footer: $ok_out"
echo "  ok  D-G3 comfortable headroom emits no ::warning::"

# A harness that aborted early, or a case list that shrank, must not pass.
expected_cases=316
[ "$cases" -eq "$expected_cases" ] || fail "ran $cases cases, expected $expected_cases"
echo "self-test passed: $cases cases, each proved by its own message, finding count AND exit status"
