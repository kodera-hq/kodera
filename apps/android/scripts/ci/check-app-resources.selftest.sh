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
# Each case mutates a COPY of app/src and the build files in a scratch
# directory, never the tree. Tracked files only: a developer's untracked
# local.properties is not under test.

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
  python3 - "$check" "$root" "android" <<'JARGON_TESTS'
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
            for folder, lang in (("values", "en"), ("values-fr", "fr")):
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
        # Malformed Unicode escapes remain literal and never crash the checker.
        for value in (r"\u", r"\u12", r"\u12G4", r"C:\users"):
            assert g["android_resource_text"](value) == value, value
            reset(value)
            expect("round3 malformed Unicode literal " + value)
            reset(value + " Matrix", "en")
            expect("round3 malformed Unicode with jargon " + value, 1, "[matrix]")
        assert g["android_resource_text"](r"\u0041\u0062\u00e9") == "Abé"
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
            for folder in ("values", "values-en-rGB", "values-fr", "values-night", "values-fr-rCA", "values-b+en+US"):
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
        # Start from the launcher pair alone, whether or not the app already declares its window colour.
        original = __import__("re").sub(r'\s*<color name="window_background">[^<]*</color>', "", color_path.read_text())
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

    # Dead keys are checked independently of jargon: even ordinary prose needs a use.
    key = reset()
    expect("unreferenced bilingual strings", 2, "has no release or DEBUG reference", gate=g["dead_key_findings"])
    reference(key, debug=True)
    expect("DEBUG reference keeps a key", gate=g["dead_key_findings"])
    reference(key)
    expect("release reference keeps a key", gate=g["dead_key_findings"])
    reset()
    reference(key, text=f"// R.string.{key}\n/* R.string.{key} */")
    expect("comments do not keep a key", 2, "has no release or DEBUG reference", gate=g["dead_key_findings"])
    reference(key, source_set="test")
    expect("tests do not keep a key", 2, "has no release or DEBUG reference", gate=g["dead_key_findings"])
    reset()
    reference(key, debug=True)
    write(root / "app/src/main/res/values-en-rGB/strings.xml",
          '<resources><string name="unused_regional">Welcome</string></resources>')
    expect("regional dead key", 1, "unused_regional has no release or DEBUG reference", gate=g["dead_key_findings"])
    reset()
    reference(key)
    expect("empty allowance passes without jargon")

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
    assert cases == (254 if platform == "ios" else 434) + len(seed), ("jargon case coverage changed", cases)
    print(f"jargon self-test passed: {cases} cases; 35 term pairs; {len(seed)} independent seed removals")
JARGON_TESTS
}
jargon_selftests
if [ "${1:-}" = "--jargon-only" ]; then exit 0; fi

# Isolated Gradle/tree and built-binary fixtures exercise the REL-10 policy
# and its public archive CLI without requiring an Android SDK or a real DEX.
python3 - "$check" <<'REL10_TESTS'
import contextlib, io, pathlib, runpy, shutil, struct, sys, tempfile, warnings, zipfile
from unittest import mock

check = pathlib.Path(sys.argv[1])
g = runpy.run_path(str(check))
cases = 0

with tempfile.TemporaryDirectory(prefix="rel10-selftest-") as temporary:
    root = pathlib.Path(temporary) / "android"
    root.mkdir()
    for name in ("settings.gradle.kts", "build.gradle.kts"):
        (root / name).write_text("", encoding="utf-8")

    def source_case(label, relative, text=None, count=0, message=None):
        global cases
        path = root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text or "", encoding="utf-8")
        try:
            errors = g["rel10_findings"](root)
            assert len(errors) == count, (label, errors)
            if count:
                assert all("REL-10 is open" in error and relative in error for error in errors), (label, errors)
            if message:
                assert any(message in error for error in errors), (label, errors)
            cases += 1
        finally:
            if relative in ("settings.gradle.kts", "build.gradle.kts"):
                path.write_text("", encoding="utf-8")
            else:
                path.unlink()

    coordinate = "io.kodera.crypto:bridge:1.0"
    for configuration in ("implementation", "api", "runtimeOnly", "releaseImplementation", "mainImplementation"):
        source_case(configuration, "app/build.gradle.kts",
                    f'dependencies {{ {configuration}("{coordinate}") }}', 1, "io.kodera.crypto")
    for relative in ("settings.gradle.kts", "build.gradle.kts", "client/build.gradle.kts",
                     "domain/build.gradle.kts", "new-module/nested/build.gradle.kts", "new-module/build.gradle",
                     "gradle/crypto.gradle.kts", "gradle/crypto.gradle", "settings.gradle",
                     "buildSrc/src/main/kotlin/Crypto.kt", "build-logic/src/main/groovy/Crypto.groovy"):
        source_case(relative, relative, f'dependencies {{ implementation("{coordinate}") }}', 1)
    for bridge, marker in (("kodera_rs_ffi", "kodera_rs_ffi"), ("kodera-rs-ffi", "kodera-rs-ffi"),
                           ("io.kodera.crypto:bridge:1.0", "io.kodera.crypto"),
                           ("kodera-rs-ffi-android", "kodera-rs-ffi"), ("kodera_rs_ffi_jni", "kodera_rs_ffi"),
                           ("io.kodera.crypto_ffi", "io.kodera.crypto")):
        source_case(bridge, "app/build.gradle.kts", f'implementation("{bridge}")', 1, marker)
    # Direct JNA dependency in Gradle files remains strictly refused by REL-10.
    source_case("direct JNA in Gradle refused", "app/build.gradle.kts",
                'implementation("net.java.dev.jna:jna:5.19.1@aar")', 1, "net.java.dev.jna")
    source_case("Groovy single quotes", "extra/build.gradle", f"implementation '{coordinate}'", 1)
    source_case("Groovy multiline string", "extra/build.gradle", "implementation '''\n" + coordinate + "\n'''", 1)
    source_case("Groovy comments do not nest", "settings.gradle",
                f"/* /* */ implementation '{coordinate}'", 1)
    for quote in ('"""', "'''"):
        source_case("Groovy escaped triple quote " + quote, "settings.gradle",
                    'def input = ' + quote + '\\' + quote + ' // ' + coordinate + '\n' + quote, 1)
        source_case("Groovy escaped backslash before closing triple quote " + quote, "settings.gradle",
                    'def input = ' + quote + '\\\\' + quote + f"\nimplementation '{coordinate}'", 1, ":2:")
    source_case("TOML escaped triple quote preserves hash in string", "gradle/extra.versions.toml",
                'value = """\\""" # ' + coordinate + ' """', 1)
    for ending in ("\n", "\r\n"):
        source_case("TOML multiline continuation " + repr(ending), "gradle/extra.versions.toml",
                    'value = """line\\' + ending + 'continued"""\nbridge = "' + coordinate + '"', 1, ":3:")
    source_case("TOML literal multiline backslash", "gradle/extra.versions.toml",
                "value = '''literal\\'''\nbridge = '" + coordinate + "'", 1, ":2:")
    source_case("named group", "extra/build.gradle",
                "implementation group: 'io.kodera.crypto', name: 'bridge', version: '1.0'", 1)
    source_case("multiline dependency", "app/build.gradle.kts", f'implementation(\n    "{coordinate}"\n)', 1)
    source_case("runtime flag cannot waive gate", "app/build.gradle.kts",
                f'if (false) {{ implementation("{coordinate}") }}', 1)
    source_case("nested comments", "app/build.gradle.kts",
                f'/* outer /* implementation("{coordinate}") */ still commented */\n'
                '// implementation("io.kodera.crypto:bridge:1.0")\n')
    source_case("comments preserve line numbers", "app/build.gradle.kts",
                f'/* comment\ncomment */\nimplementation("{coordinate}")', 1, ":3:")
    source_case("URL cannot hide subsequent dependency", "app/build.gradle.kts",
                f'val origin = "https://example.invalid"; implementation("{coordinate}")', 1)
    source_case("raw string comment markers are content", "app/build.gradle.kts",
                'val input = """/* literal */ ' + coordinate + '"""', 1)
    source_case("literal comment marker cannot hide coordinate", "app/build.gradle.kts",
                f'implementation("sample//{coordinate}")', 1)
    source_case("pure Kotlin vault package", "app/build.gradle.kts",
                'namespace = "io.kodera.android.confidential.vault"\n'
                'val unrelated = "io.kodera.cryptography"\n')
    source_case("catalog module", "gradle/libs.versions.toml",
                f'[libraries]\nbridge = {{ module = "{coordinate}", version = "1.0" }}', 1)
    source_case("secondary catalog", "gradle/extra.versions.toml",
                f'# comment\n[libraries]\nbridge = {{ module = "{coordinate}" }}', 1, ":3:")
    source_case("catalog separate group", "gradle/libs.versions.toml",
                "[libraries]\nbridge = { group = 'io.kodera.crypto', name = 'bridge', version = '1.0' }", 1)
    source_case("catalog comments", "gradle/libs.versions.toml",
                f'# bridge = {{ module = "{coordinate}" }}\n[libraries]\n'
                'vault = { module = "io.kodera.android.confidential.vault:host", version = "1" }\n')
    source_case("hash in catalog string preserves following dependency", "gradle/libs.versions.toml",
                f'[libraries]\nbridge = {{ module = "sample#{coordinate}", version = "1" }}', 1)
    for relative in ("app/src/main/jniLibs/arm64-v8a/libkodera_rs_ffi.so",
                     "extra/deep/kodera-crypto-release.aar",
                     "app/src/main/jniLibs/arm64-v8a/LibKodera_rs_ffi.so"):
        source_case(relative, relative, count=1)
    for extension in ("aar", "jar"):
        for stem in ("kodera-crypto", "kodera_crypto", "kodera-rs-ffi", "kodera_rs_ffi"):
            relative = f"app/libs/{stem}-release.{extension}"
            source_case(relative, relative, count=1)
    source_case("checked-in JNA native refused in tree", "extra/libs/x86_64/libjnidispatch.so", count=1)
    for ignored in ("build", ".gradle", ".git", "captures"):
        source_case("pruned " + ignored, f"extra/{ignored}/crypto.gradle.kts",
                    f'/* unterminated {coordinate}')
        source_case("pruned native library " + ignored, f"extra/{ignored}/libkodera_rs_ffi.so")
    source_case("unrelated AAR", "app/libs/other.aar")
    source_case("ordinary Kotlin is outside build logic", "app/src/main/kotlin/Example.kt", coordinate)

    def cli_case(label, arguments, status=0, count=0, message=None, require_rel10=True):
        global cases
        output = io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(output):
            actual = g["main"]([str(check), *map(str, arguments)])
        lines = output.getvalue().splitlines()
        errors = [line for line in lines if line.startswith("::error::")]
        assert actual == status and len(errors) == count, (label, actual, lines)
        if status == 1:
            assert lines[-1] == f"{count} app resource finding(s)", (label, lines)
            if require_rel10:
                assert all("REL-10 is open" in error for error in errors), (label, lines)
        if status == 2:
            assert "Nothing was checked." in output.getvalue() or "error:" in output.getvalue(), (label, lines)
        if message:
            assert message in output.getvalue(), (label, lines)
        cases += 1

    archive = pathlib.Path(temporary) / "release.apk"
    def archive_case(label, entries, count=0, status=None, message=None, require_rel10=True):
        with warnings.catch_warnings():
            warnings.filterwarnings("ignore", message="Duplicate name:", category=UserWarning)
            with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_DEFLATED) as zipped:
                for name, content in entries:
                    zipped.writestr(name, content)
        cli_case(label, ["--release-archive", archive],
                 status if status is not None else (1 if count else 0), count, message,
                 require_rel10=require_rel10)

    for arguments in (["--release-archive", ""], ["--merged", ""], ["--merged-release", ""], [""]):
        cli_case("empty CLI path " + repr(arguments), arguments, 2, message="must not be empty")
    cli_case("CLI basename in usage", ["--unknown-option"], 2,
             message="usage: check-app-resources.py")

    archive_case("clean APK with LiveKit transitive JNA", [
        ("classes.dex", b"dex\n035\0clean"),
        ("lib/arm64-v8a/liblkjingle_peerconnection_so.so", b"webrtc"),
        ("lib/arm64-v8a/libjnidispatch.so", b"clean"),
        ("lib/arm64-v8a/liblivekit_ffi.so", b"clean"),
    ], message="D-G3 size budget (<20,000,000 B):")
    archive = archive.with_suffix(".aab")
    archive_case("clean AAB with LiveKit transitive JNA", [
        ("base/dex/classes.dex", b"clean"),
        ("feature/dex/classes2.dex", b"clean"),
        ("base/lib/arm64-v8a/liblkjingle_peerconnection_so.so", b"webrtc"),
        ("base/lib/arm64-v8a/libjnidispatch.so", b"clean"),
    ], message="D-G3 size budget (<20,000,000 B):")
    archive_case("JNA DEX classes permitted only with LiveKit anchor", [
        ("classes.dex", b"dex\n035\0Lcom/sun/jna/Native;"),
        ("lib/arm64-v8a/liblkjingle_peerconnection_so.so", b"webrtc"),
    ])
    archive_case("standalone JNA DEX without LiveKit refused", [
        ("classes.dex", b"dex\n035\0Lcom/sun/jna/Native;"),
    ], 1)
    archive_case("standalone JNA native without LiveKit refused", [
        ("classes.dex", b"dex\n035\0clean"),
        ("lib/arm64-v8a/libjnidispatch.so", b"jna"),
    ], 1)
    for entry in ("lib/arm64-v8a/libkodera_rs_ffi.so",
                  "feature/lib/arm64-v8a/libkodera_rs_ffi.so",
                  "lib/arm64-v8a/LibKodera_rs_ffi.so", r"lib\arm64-v8a\libkodera_rs_ffi.so"):
        archive_case(entry, [(entry, b"synthetic")], 1)
    for marker in (b"Lio/kodera/crypto/ConfidentialDevice;", b"uniffi_kodera_rs_ffi_call"):
        for entry in ("classes.dex", "base/dex/classes2.dex", "feature/dex/classes10.dex",
                      "Classes.DEX", r"base\dex\classes.dex", "assets/crypto.dex"):
            archive_case(entry + repr(marker), [(entry, b"dex\n035\0" + marker)], 1)
        # A marker crossing a chunk boundary, after several clean chunks, must
        # be found. Reading just the DEX header or a fixed prefix is insufficient.
        padding = b"x" * (3 * g["REL10_READ_SIZE"] - 3)
        archive_case("stream boundary " + repr(marker), [("classes3.dex", padding + marker + b"tail")], 1)
    archive_case("all markers independently reported", [
        ("classes.dex", b" ".join(g["REL10_DEX_MARKERS"]))], 2)
    archive_case("every duplicate DEX entry is checked", [("classes.dex", b"clean"),
                 ("classes.dex", b"Lio/kodera/crypto/ConfidentialDevice;")], 1)
    # D-G3 all-shipped-ABI check: unapproved x86_64 ABI and over-budget arm64-v8a both fail closed.
    archive_case("D-G3 rejects unapproved x86_64 ABI", [
        ("classes.dex", b"dex\n035\0clean"),
        ("lib/x86_64/liblkjingle_peerconnection_so.so", b"webrtc"),
    ], 1, message="D-G3 unapproved shipped native ABI x86_64", require_rel10=False)
    limits = g["release_archive_metrics"].__globals__
    with mock.patch.dict(limits, DG3_COMBINED_BUDGET_BYTES=1_037_810):
        archive_case("D-G3 rejects over-budget arm64-v8a",
                     [("classes.dex", b"dex\n035\0clean"), ("lib/arm64-v8a/liblivekit_ffi.so", b"abcdef")],
                     1, message="D-G3 combined size budget exceeded for arm64-v8a", require_rel10=False)
    archive_case("empty archive is unreadable", [], 1, 2, "contains no DEX entries")
    archive_case("only non-DEX entries are unreadable", [("AndroidManifest.xml", b"stub")],
                 1, 2, "contains no DEX entries")
    # Small injected caps exercise actual decompressed bytes in milliseconds.
    with mock.patch.dict(limits, REL10_MAX_DEX_BYTES=1024, REL10_MAX_TOTAL_DEX_BYTES=4096,
                         REL10_READ_SIZE=128):
        archive_case("DEX exactly at byte cap", [("classes.dex", b"\0" * 1024)])
        archive_case("deflated DEX exceeds byte cap", [("classes.dex", b"\0" * 1025)],
                     1, 2, "DEX byte limit")
        archive_case("small DEX header", [("classes.dex", b"clean")])
        # A controlled stream supplies more bytes than ZipInfo advertises.
        with mock.patch.object(zipfile.ZipFile, "open", return_value=io.BytesIO(b"\0" * 1025)):
            cli_case("byte cap uses stream rather than declared size", ["--release-archive", archive],
                     2, 1, "DEX byte limit")
    with mock.patch.dict(limits, REL10_MAX_DEX_BYTES=1024, REL10_MAX_TOTAL_DEX_BYTES=1536):
        archive_case("total exactly at byte cap", [("classes.dex", b"\0" * 1024),
                     ("assets/other.dex", b"\0" * 512)])
        archive_case("DEX entries exceed total byte cap", [("classes.dex", b"\0" * 1024),
                     ("assets/other.dex", b"\0" * 513)], 1, 2, "total DEX byte limit")
    with mock.patch.dict(limits, REL10_MAX_ENTRIES=2):
        archive_case("entries exactly at cap", [("assets/", b""), ("classes.dex", b"clean")])
        archive_case("directories count toward entry cap", [("assets/", b""), ("res/", b""),
                     ("classes.dex", b"clean")], 1, 2, "entry limit")
    archive_case("non-DEX text and Kotlin vault are harmless", [
        ("classes.dex", b"Lio/kodera/android/confidential/vault/Host;"),
        ("assets/not-classes.dex.txt", b"Lio/kodera/crypto/ConfidentialDevice;")])

    # Combined source/archive mode remains additive in either argument order.
    original_findings = g["main"].__globals__["findings"]
    try:
        g["main"].__globals__["findings"] = g["rel10_findings"]
        cli_case("root then archive", [root, "--release-archive", archive],
                 message="app resources are complete and match their pins; REL-10 release archive contains no native crypto bridge")
        cli_case("archive then root", ["--release-archive", archive, root],
                 message="app resources are complete and match their pins; REL-10 release archive contains no native crypto bridge")
        fixture = check.with_name("check-app-resources.merged-fixture.xml")
        cli_case("merged manifest and archive", ["--merged", fixture, "--release-archive", archive],
                 message="the merged manifest stays inside its allowlist; REL-10 release archive contains no native crypto bridge")
        for relative, directory in (("app/src/main/jniLibs", True), ("linked-directory", True),
                                    ("build.gradle.kts", False), ("gradle/linked.versions.toml", False),
                                    ("app/libs/other.jar", False), ("app/libs/other.aar", False),
                                    ("app/libs/libother.so", False),
                                    ("buildSrc/src/main/kotlin/Linked.kt", False)):
            path = root / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            # Earlier tree fixtures may leave empty directories behind.
            if path.exists():
                shutil.rmtree(path) if path.is_dir() else path.unlink()
            path.symlink_to(pathlib.Path(temporary) if directory else check,
                            target_is_directory=directory)
            try:
                cli_case("symlink " + relative, [root], 2, 1, "symlink")
            finally:
                path.unlink()
        ignored_link = root / "build"
        ignored_link.symlink_to(pathlib.Path(temporary), target_is_directory=True)
        try:
            cli_case("pruned symlink directory", [root])
        finally:
            ignored_link.unlink()
        with mock.patch("os.walk", side_effect=OSError("walk unavailable")):
            cli_case("tree walk OS error", [root], 2, 1, "walk unavailable")
        with mock.patch("os.scandir", side_effect=OSError("directory unreadable")):
            cli_case("tree walk reports directory errors", [root], 2, 1, "directory unreadable")
        malformed = root / "gradle/malformed.gradle.kts"
        malformed.write_text("/* unterminated", encoding="utf-8")
        try:
            cli_case("unterminated build input", [root], 2, 1, "unterminated")
        finally:
            malformed.unlink()
        dependency = root / "app/build.gradle.kts"
        dependency.write_text(f'implementation("{coordinate}")', encoding="utf-8")
        cli_case("combined mode does not skip source gate", [root, "--release-archive", archive], 1, 1)
    finally:
        g["main"].__globals__["findings"] = original_findings

    cli_case("missing archive", ["--release-archive", archive.with_name("missing.apk")], 2, 1)
    archive.write_bytes(b"not a ZIP")
    cli_case("malformed archive", ["--release-archive", archive], 2, 1)
    with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_STORED) as zipped:
        zipped.writestr("classes.dex", b"clean DEX bytes")
    raw = bytearray(archive.read_bytes())
    with zipfile.ZipFile(archive) as zipped:
        offset = zipped.infolist()[0].header_offset
    name_length, extra_length = struct.unpack_from("<HH", raw, offset + 26)
    raw[offset + 30 + name_length + extra_length] ^= 1
    archive.write_bytes(raw)
    cli_case("corrupt DEX CRC", ["--release-archive", archive], 2, 1)
    archive.write_bytes(raw[:20])
    cli_case("truncated archive", ["--release-archive", archive], 2, 1)

    # Unsupported compression and password-protected DEX entries must never
    # disappear behind an archive that appears clean.
    for label, field_offset, value in (("unsupported compression", 10, 99), ("encrypted DEX", 8, 1)):
        with zipfile.ZipFile(archive, "w") as zipped:
            zipped.writestr("classes.dex", b"clean")
        raw = bytearray(archive.read_bytes())
        directory = raw.index(b"PK\x01\x02")
        struct.pack_into("<H", raw, directory + field_offset, value)
        archive.write_bytes(raw)
        cli_case(label, ["--release-archive", archive], 2, 1)
    with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_LZMA) as zipped:
        zipped.writestr("classes.dex", b"clean")
    raw = bytearray(archive.read_bytes())
    # Replace the LZMA property byte after its four-byte ZIP compression header.
    name_length, extra_length = struct.unpack_from("<HH", raw, 26)
    raw[30 + name_length + extra_length + 4] = 255
    archive.write_bytes(raw)
    cli_case("corrupt LZMA DEX", ["--release-archive", archive], 2, 1)

assert cases == 136, cases
print(f"REL-10 & D-G3 self-test passed: {cases} cases")
REL10_TESTS

[ -f "$check" ] || { echo "self-test FAILED: $check is missing" >&2; exit 1; }
[ -d "$root/app/src" ] || { echo "self-test FAILED: $root/app/src is missing" >&2; exit 1; }

scratch="$(mktemp -d "${TMPDIR:-/tmp}/app-resources-selftest.XXXXXX")"
work="$scratch/android"
mkdir "$work"
trap 'rm -r -- "$scratch"' EXIT
mkdir -p "$work/scripts/ci" "$scratch/ios/scripts/ci"
cp "$here/jargon-terms.json" "$here/jargon-allowlist.json" "$work/scripts/ci/"
cp "$here/jargon-terms.json" "$scratch/ios/scripts/ci/"

fail() { echo "self-test FAILED: $1" >&2; exit 1; }

cases=0
_out=""
_status=0
run() {
  if _out="$(python3 "$check" "$work" 2>&1)"; then _status=0; else _status=$?; fi
}

fresh() {
  cp "$here/jargon-allowlist.json" "$work/scripts/ci/jargon-allowlist.json"
  if [ -d "$work/app" ]; then rm -r -- "$work/app"; fi
  if [ -d "$work/config" ]; then rm -r -- "$work/config"; fi
  mkdir -p "$work/app" "$work/config"
  cp -R "$root/app/src" "$work/app/src"
  cp "$root/app/build.gradle.kts" "$work/app/"
  cp "$root/build.gradle.kts" "$root/settings.gradle.kts" "$root/gradle.properties" "$work/"
  cp "$root/config/local.properties.example" "$work/config/"
  # The client and domain modules: build file and shipped sources only.
  for module in client domain; do
    if [ -d "$work/$module" ]; then rm -r -- "$work/$module"; fi
    mkdir -p "$work/$module/src"
    cp "$root/$module/build.gradle.kts" "$work/$module/"
    cp -R "$root/$module/src/main" "$work/$module/src/main"
  done
}

M=app/src/main
EN=$M/res/values/strings.xml
FR=$M/res/values-fr/strings.xml

# replace FILE OLD NEW — exactly once. A helper that silently matched nothing
# would leave the copy clean; it fails instead.
replace() {
  python3 - "$work/$1" "$2" "$3" <<'PY'
import sys
path, old, new = sys.argv[1], sys.argv[2], sys.argv[3]
text = open(path, encoding="utf-8").read()
if text.count(old) != 1:
    sys.exit(f"self-test helper: {old!r} occurs {text.count(old)} times in {path}")
open(path, "w", encoding="utf-8").write(text.replace(old, new))
PY
}
# Mutate exactly one App Link filter, selected by its unique path marker.
replace_filter() {
  python3 - "$work/$1" "$2" "$3" "$4" <<'PY_FILTER'
import pathlib, sys
path = pathlib.Path(sys.argv[1])
text = path.read_text()
marker, old, new = sys.argv[2:]
assert text.count(marker) == 1, (marker, text.count(marker))
position = text.index(marker)
start = text.rfind("<intent-filter", 0, position)
end = text.index("</intent-filter>", position) + len("</intent-filter>")
selected = text[start:end]
assert selected.count(old) == 1, (old, selected.count(old))
path.write_text(text[:start] + selected.replace(old, new) + text[end:])
PY_FILTER
}

# edit_json FILE EXPR — a Python expression on `d`.
edit_json() {
  python3 - "$work/$1" "$2" <<'PY'
import json, sys
path, expr = sys.argv[1], sys.argv[2]
d = json.load(open(path, encoding="utf-8"))
exec(expr)
json.dump(d, open(path, "w", encoding="utf-8"), ensure_ascii=False, indent=2)
PY
}

# repin_token_manifest EXPR [SOURCE] — edits native-token-manifest.json with a
# Python expression on `d`, re-pins its hash in tokens.json and, when SOURCE is
# given, sets tokens.json sourceSha256 to it. One guard then speaks alone.
repin_token_manifest() {
  python3 - "$work/$M/assets/provenance" "$1" "${2-}" "${2+set}" <<'PY'
import hashlib, json, os, sys
folder, expr, source, has_source = sys.argv[1:5]
manifest, pin = os.path.join(folder, "native-token-manifest.json"), os.path.join(folder, "tokens.json")
d = json.load(open(manifest, encoding="utf-8"))
exec(expr)
json.dump(d, open(manifest, "w", encoding="utf-8"), ensure_ascii=False, indent=2)
p = json.load(open(pin, encoding="utf-8"))
p["manifestSha256"] = hashlib.sha256(open(manifest, "rb").read()).hexdigest()
if has_source:
    p["sourceSha256"] = source
json.dump(p, open(pin, "w", encoding="utf-8"), ensure_ascii=False, indent=2)
PY
}

# expect_refusal LABEL COUNT MESSAGE — after the mutation was applied.
expect_refusal() {
  local label="$1" count="$2" want="$3"
  run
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
  run
  printf '%s\n' "$_out" | grep -qxF "app resources are complete and match their pins" || fail "the real app/src was refused
  actual output: $_out"
  if printf '%s\n' "$_out" | grep -q '::error'; then fail "a finding on the real app/src: $_out"; fi
  [ "$_status" -eq 0 ] || fail "the real app/src passed but exited $_status"
  cases=$((cases + 1))
  printf '  ok  %s\n' "$1"
}

expect_unreadable() {
  run
  printf '%s\n' "$_out" | grep -qF "Nothing was checked." || fail "$1 was not reported as unreadable
  actual output: $_out"
  [ "$_status" -eq 2 ] || fail "$1 exited $_status, not 2
  actual output: $_out"
  cases=$((cases + 1))
  printf '  ok  %s\n' "$1 is 'could not look' (exit 2), not clean"
}

# Prove the existing command invokes the policy, with all older guards active.
for language in en fr; do
  fresh
  for folder in values values-fr; do
    copy=Welcome
    if { [ "$language" = en ] && [ "$folder" = values ]; } || { [ "$language" = fr ] && [ "$folder" = values-fr ]; }; then copy=Matrix; fi
    replace "$M/res/$folder/strings.xml" '</resources>' "<string name=\"fixture_copy\">$copy</string></resources>"
  done
  printf 'val fixture = R.string.fixture_copy\n' > "$work/$M/kotlin/CopyFixture.kt"
  folder=values; if [ "$language" = fr ]; then folder=values-fr; fi
  expect_refusal "release jargon integration ($language)" 1 "res/$folder/strings.xml: fixture_copy ($language) uses \"Matrix\" [matrix]: Protocol name"
done
fresh
for folder in values values-fr; do
  replace "$M/res/$folder/strings.xml" '</resources>' '<string name="fixture_copy">Matrix</string></resources>'
done
mkdir -p "$work/app/src/debug/kotlin/io/kodera/android"
printf 'package io.kodera.android\nval title = R.string.fixture_copy\n' > "$work/app/src/debug/kotlin/io/kodera/android/JargonFixture.kt"
expect_clean "DEBUG-only jargon integration"

fresh
expect_clean "the real app/src passes"
fresh
printf '\ndependencies { implementation("io.kodera.crypto:bridge:1.0") }\n' >> "$work/app/build.gradle.kts"
expect_refusal "REL-10 default invocation refuses crypto bridge" 1 "app/build.gradle.kts:"
fresh
mkdir -p "$work/app/src/main/jniLibs/arm64-v8a"
printf 'synthetic native library' > "$work/app/src/main/jniLibs/arm64-v8a/libkodera_rs_ffi.so"
expect_refusal "REL-10 default invocation refuses native bridge" 1 "app/src/main/jniLibs/arm64-v8a/libkodera_rs_ffi.so: REL-10 is open"
fresh
replace "$M/res/values/strings.xml" '</resources>' '<string name="unused_copy">Welcome</string></resources>'
expect_refusal "a dead strings.xml key" 2 "main/res/values/strings.xml: unused_copy has no release or DEBUG reference"

# Each forbidden metadata chunk is independently refused, with a valid CRC.
for case in tEXt iTXt zTXt eXIf caBX dSIG uppercase; do
  chunk="$case"
  extension=png
  if [ "$case" = uppercase ]; then chunk=eXIf; extension=PNG; fi
  fresh
  python3 - "$work/app/src/test/snapshots/metadata.$extension" "$chunk" <<'PYCODE'
from pathlib import Path
import struct, sys, zlib
path = Path(sys.argv[1])
path.parent.mkdir(parents=True, exist_ok=True)
def chunk(kind, payload):
    return struct.pack(">I", len(payload)) + kind + payload + struct.pack(">I", zlib.crc32(kind + payload))
path.write_bytes(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 6, 0, 0, 0))
                 + chunk(sys.argv[2].encode(), b"metadata") + chunk(b"IDAT", zlib.compress(b"\x00\x00\x00\x00\xff")) + chunk(b"IEND", b""))
PYCODE
  expect_refusal "snapshot metadata $case" 1 "app/src/test/snapshots/metadata.$extension: forbidden PNG chunk $chunk"
done

fresh
touch "$work/app/src/test/snapshots/sidecar.txt"
expect_refusal "snapshot sidecar" 1 "app/src/test/snapshots/sidecar.txt: snapshot reference must be a PNG"

# Every canonical conversation string must reject drift independently.
while IFS=$'\t' read -r folder key copy; do
  fresh
  replace "$M/res/$folder/strings.xml" "<string name=\"$key\">$copy</string>" "<string name=\"$key\">Changed copy</string>"
  expect_refusal "$folder $key copy drift" 1 "res/$folder/strings.xml: $key must read \"$copy\""
done < <(python3 - "$check" <<'PYCODE'
import runpy, sys
for (folder, key), copy in runpy.run_path(sys.argv[1])["PINNED_COPY"].items():
    if key != "session_sign_out_hint":
        print(folder, key, copy, sep="\t")
PYCODE
)

# ── tokens ─────────────────────────────────────────────────────────────────
fresh; printf '\n// hand edit\n' >> "$work/$M/kotlin/io/kodera/tokens/KoderaTokens.kt"
expect_refusal "a hand-edited token file" 1 \
  "KoderaTokens.kt differs from tokens.json generatedSha256"

fresh; printf '\n' >> "$work/$M/assets/provenance/native-token-manifest.json"
expect_refusal "a token manifest that drifted" 1 \
  "native-token-manifest.json differs from tokens.json manifestSha256"

fresh; edit_json $M/assets/provenance/tokens.json 'd["format"] = "kodera-native-tokens/2"'
expect_refusal "an unsupported token format" 1 "tokens.json format is not kodera-native-tokens/1"

fresh; edit_json $M/assets/provenance/tokens.json 'd["producerCommit"] = "0" * 40'
expect_refusal "an unqualified token producer" 1 \
  "tokens.json producerCommit is not the qualified token producer"

fresh; edit_json $M/assets/provenance/tokens.json 'd["sourceSha256"] = "f" * 64'
expect_refusal "a token source identity that differs" 1 \
  "the token source checksum differs between tokens.json, its manifest and KoderaTokens.kt"

# Each clause of the three-way source checksum, alone.
fresh; repin_token_manifest 'd["source"]["sha256"] = "f" * 64' ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff
expect_refusal "a token source re-pinned in both files but absent from KoderaTokens.kt" 1 \
  "the token source checksum differs between tokens.json, its manifest and KoderaTokens.kt"

fresh; repin_token_manifest 'd["source"]["sha256"] = "e" * 64'
expect_refusal "a token manifest whose source differs from tokens.json" 1 \
  "the token source checksum differs between tokens.json, its manifest and KoderaTokens.kt"

fresh; repin_token_manifest 'd["source"]["sha256"] = ""' ""
expect_refusal "an empty token source identity" 1 \
  "the token source checksum differs between tokens.json, its manifest and KoderaTokens.kt"

# ── catalogues ─────────────────────────────────────────────────────────────
fresh; replace "$EN" '<string name="discovery_action">Search</string>' ''
expect_refusal "the English default catalogue missing a French key" 1 "res/values/strings.xml (English, the default) lacks discovery_action"

fresh; replace "$FR" '<string name="discovery_action">Rechercher</string>' ''
expect_refusal "the French catalogue missing an English key" 1 "res/values-fr/strings.xml lacks discovery_action"

fresh; replace "$EN" '</resources>' '<string name="english_only">Only here</string></resources>'
expect_refusal "an English key with no French translation" 2 \
  "res/values-fr/strings.xml lacks english_only"

fresh; replace "$EN" '<string name="discovery_action">Search</string>' '<string name="discovery_action"></string>'
expect_refusal "an empty string" 1 "res/values/strings.xml: discovery_action is empty"

# input_clear is required copy AND present in French, so both guards speak.
fresh; replace "$EN" '<string name="input_clear">Clear</string>' ''
expect_refusal "missing required accessible copy" 2 \
  "res/values/strings.xml lacks required accessible copy input_clear"

fresh; python3 - "$work/$EN" <<'PY'
import re, sys
p = sys.argv[1]; t = open(p).read()
t, n = re.subn(r'\s*<string name="session_sign_out_hint">[^<]*</string>', "", t)
assert n == 1; open(p, "w").write(t)
PY
expect_refusal "missing sign-out hint" 2 \
  "res/values/strings.xml lacks required accessible copy session_sign_out_hint"

# The sign-out hint states the per-client sign-out rule: a hint that says "this device" again is refused, in each language.
fresh; replace "$FR" 'Vous déconnecte de l’application Kodera sur tous vos appareils Android.' 'Ferme la session sur cet appareil.'
expect_refusal "a French sign-out hint that no longer says every device" 1 \
  "res/values-fr/strings.xml: session_sign_out_hint must read \"Vous déconnecte de l’application Kodera sur tous vos appareils Android.\""

fresh; replace "$EN" 'Signs you out of the Kodera app on all your Android devices.' 'Ends the session on this device.'
expect_refusal "an English sign-out hint that no longer says every device" 1 \
  "res/values/strings.xml: session_sign_out_hint must read \"Signs you out of the Kodera app on all your Android devices.\""

fresh; replace "$EN" '<string name="session_restoring">Opening Kodera…</string>' ''
expect_refusal "missing restoring label" 2 \
  "res/values/strings.xml lacks required accessible copy session_restoring"

# ── fonts and licences ─────────────────────────────────────────────────────
fresh; printf 'x' >> "$work/$M/res/font/ibm_plex_mono_regular.ttf"
expect_refusal "a font that drifted from its source" 1 \
  "font ibm_plex_mono_regular.ttf differs from its source hash"

fresh; printf 'x' > "$work/$M/res/font/unbound_font.ttf"
expect_refusal "a font file that is not bound" 1 "res/font differs from android-font-bindings.json"

fresh; edit_json $M/assets/provenance/android-font-bindings.json 'd["fonts"][1]["weight"] = 501'
expect_refusal "a binding to another face" 1 \
  "font inter_medium.ttf is bound to a different face than its source"

fresh; edit_json $M/assets/provenance/android-font-bindings.json \
  'import os; b = d["fonts"].pop(); os.remove(os.path.join(os.path.dirname(path), "../../res/font", b["resourceFile"]))'
expect_refusal "a binding removed together with its font file" 1 \
  "android-font-bindings.json does not bind each font of font-assets-source.json once"

# The directory no longer matches the bindings either, so both guards speak.
fresh; rm -- "$work/$M/res/font/ibm_plex_mono_regular.ttf"
expect_refusal "a bound font file that is missing" 2 "font ibm_plex_mono_regular.ttf differs from its source hash"

fresh; printf 'x' >> "$work/$M/assets/licenses/OFL-ibm-plex-mono.txt"
expect_refusal "a licence notice that drifted" 1 \
  "font licence OFL-ibm-plex-mono.txt differs from its source hash"

# Both guards speak: one notice short, and the listed one is gone.
fresh; rm -- "$work/$M/assets/licenses/OFL-inter.txt"
expect_refusal "a missing licence notice" 2 \
  "expected 2 OFL font licence notices in assets/licenses, found 1"

# Two notices are still present, so only the listed-notice guard can see it.
fresh; mv -- "$work/$M/assets/licenses/OFL-inter.txt" "$work/$M/assets/licenses/OFL-renamed.txt"
expect_refusal "a listed licence notice replaced by another file" 1 \
  "font licence OFL-inter.txt listed in font-assets-source.json is missing"

# ── AndroidManifest.xml ────────────────────────────────────────────────────
fresh; replace $M/AndroidManifest.xml 'android:allowBackup="false"' 'android:allowBackup="true"'
expect_refusal "backup allowed" 1 'AndroidManifest.xml does not set android:allowBackup="false"'

fresh; replace $M/AndroidManifest.xml 'android:usesCleartextTraffic="false"' 'android:usesCleartextTraffic="true"'
expect_refusal "cleartext traffic allowed" 1 'AndroidManifest.xml does not set android:usesCleartextTraffic="false"'

fresh; replace $M/AndroidManifest.xml 'android:usesCleartextTraffic="false">' 'android:usesCleartextTraffic="false" android:networkSecurityConfig="@xml/network_security_config">'
expect_refusal "a network security configuration" 1 \
  "AndroidManifest.xml sets android:networkSecurityConfig; only the debug source set may"

fresh; replace $M/AndroidManifest.xml 'android:enableOnBackInvokedCallback="true"' 'android:enableOnBackInvokedCallback="false"'
expect_refusal "predictive back disabled" 1 'AndroidManifest.xml does not set android:enableOnBackInvokedCallback="true"'

fresh; replace $M/AndroidManifest.xml 'android:localeConfig="@xml/locales_config"' 'android:localeConfig="@xml/other_locales"'
expect_refusal "the application names another locale config" 1 'AndroidManifest.xml does not set android:localeConfig="@xml/locales_config"'

fresh; replace $M/AndroidManifest.xml 'android:localeConfig="@xml/locales_config"' 'localeConfig="@xml/locales_config"'
expect_refusal "the locale config lacks the Android namespace" 2 'AndroidManifest.xml has unexpected <application> attribute localeConfig'

fresh; replace $M/AndroidManifest.xml 'android:allowBackup="false"' 'android:allowBackup="false" android:largeHeap="true"'
expect_refusal "an unexpected application attribute" 1 'AndroidManifest.xml has unexpected <application> attribute android:largeHeap'

fresh; replace $M/AndroidManifest.xml 'android:icon="@mipmap/ic_launcher"' 'android:icon="@mipmap/other"'
expect_refusal "an unapproved launcher icon reference" 1 'AndroidManifest.xml does not set android:icon="@mipmap/ic_launcher"'

fresh; replace $M/AndroidManifest.xml 'android:roundIcon="@mipmap/ic_launcher_round"' 'android:roundIcon="@mipmap/other"'
expect_refusal "an unapproved round launcher icon reference" 1 'AndroidManifest.xml does not set android:roundIcon="@mipmap/ic_launcher_round"'

fresh; printf '<manifest xmlns:android="http://schemas.android.com/apk/res/android"><uses-permission android:name="android.permission.INTERNET"/></manifest>\n' > "$work/$M/AndroidManifest.xml"
expect_refusal "a manifest with no application element" 17 'AndroidManifest.xml does not set android:allowBackup="false"'

fresh; replace $M/AndroidManifest.xml '<application' '<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION"/><application'
expect_refusal "an extra permission" 1 "AndroidManifest.xml permissions differ from the reviewed foreground radio allowlist"

fresh; replace $M/AndroidManifest.xml '<application' '<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" tools:node="remove"/><application'
expect_refusal "an unreviewed tools:node=remove permission" 1 'AndroidManifest.xml declares unreviewed tools:node="remove" permission (android.permission.ACCESS_FINE_LOCATION)'

fresh; replace $M/AndroidManifest.xml '<application' '<uses-permission-sdk-23 android:name="android.permission.ACCESS_FINE_LOCATION"/><application'
expect_refusal "an extra API 23+ permission" 1 "AndroidManifest.xml permissions differ from the reviewed foreground radio allowlist"

fresh; replace $M/AndroidManifest.xml 'android:name="android.permission.BLUETOOTH_SCAN" android:usesPermissionFlags="neverForLocation"' 'android:name="android.permission.BLUETOOTH_SCAN"'
expect_refusal "Bluetooth scan location assertion missing" 1 "AndroidManifest.xml android.permission.BLUETOOTH_SCAN must assert neverForLocation"

fresh; replace $M/AndroidManifest.xml 'android:name="android.permission.NEARBY_WIFI_DEVICES" android:usesPermissionFlags="neverForLocation"' 'android:name="android.permission.NEARBY_WIFI_DEVICES"'
expect_refusal "nearby Wi-Fi location assertion missing" 1 "AndroidManifest.xml android.permission.NEARBY_WIFI_DEVICES must assert neverForLocation"

# Each clause of the launcher filter guard, alone.
fresh; replace $M/AndroidManifest.xml '<action android:name="android.intent.action.MAIN" />' '<action android:name="android.intent.action.MAIN" /><action android:name="android.intent.action.VIEW" />'
expect_refusal "a launcher filter with another action" 1 "AndroidManifest.xml declares an intent filter other than MAIN/LAUNCHER"

fresh; replace $M/AndroidManifest.xml 'android.intent.category.LAUNCHER' 'android.intent.category.DEFAULT'
expect_refusal "a MAIN filter with the DEFAULT category" 1 "AndroidManifest.xml declares an intent filter other than MAIN/LAUNCHER"

fresh; replace $M/AndroidManifest.xml '<category android:name="android.intent.category.LAUNCHER" />' '<category android:name="android.intent.category.LAUNCHER" /><data android:scheme="io.kodera.app" />'
expect_refusal "a MAIN/LAUNCHER filter with a data element" 1 "AndroidManifest.xml declares an intent filter other than MAIN/LAUNCHER"

# Exported components other than the launcher activity.
fresh; replace $M/AndroidManifest.xml '    </application>' '        <provider android:name=".Shared" android:authorities="io.kodera.app.shared" android:exported="true" />
    </application>'
expect_refusal "an exported provider" 1 "AndroidManifest.xml exports a provider (.Shared)"

fresh; replace $M/AndroidManifest.xml '    </application>' '        <receiver android:name=".Wake" android:exported="true" />
    </application>'
expect_refusal "an exported receiver" 1 "AndroidManifest.xml exports a receiver (.Wake)"

fresh; replace $M/AndroidManifest.xml '    </application>' '        <service android:name=".Sync" android:exported="true" />
    </application>'
expect_refusal "an exported service" 1 "AndroidManifest.xml exports a service (.Sync)"

fresh; replace $M/AndroidManifest.xml '    </application>' '        <service android:name=".Loud" android:exported="TRUE" />
    </application>'
expect_refusal "a service exported by TRUE" 1 "AndroidManifest.xml exports a service (.Loud)"

# No android:exported, but an intent filter: exposed all the same. The filter
# is not MAIN/LAUNCHER either, so that guard speaks too.
fresh; replace $M/AndroidManifest.xml '    </application>' '        <receiver android:name=".Boot"><intent-filter><action android:name="android.intent.action.BOOT_COMPLETED" /></intent-filter></receiver>
    </application>'
expect_refusal "a receiver exposed by an intent filter alone" 2 "AndroidManifest.xml exports a receiver (.Boot)"

fresh; replace $M/AndroidManifest.xml '                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>' '                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
            <intent-filter><action android:name="android.intent.action.VIEW"/><category android:name="android.intent.category.BROWSABLE"/><data android:scheme="io.kodera.app"/></intent-filter>'
expect_refusal "a callback intent filter" 2 "AndroidManifest.xml declares an intent filter other than MAIN/LAUNCHER"

fresh; replace $M/AndroidManifest.xml '        <activity
' '        <meta-data android:name="io.kodera.android.CORE_ORIGIN" android:resource="@string/brand_name"/>
        <activity
'
expect_refusal "a default Core origin in the manifest" 1 \
  "main/AndroidManifest.xml carries default deployment key io.kodera.android.CORE_ORIGIN"

fresh; mkdir -p "$work/app/src/debug/res/values"
printf '<resources><string name="x">io.kodera.android.ISSUER_ORIGINS</string></resources>\n' > "$work/app/src/debug/res/values/deployment.xml"
expect_refusal "default issuer origins in another source set" 1 \
  "debug/res/values/deployment.xml carries default deployment key io.kodera.android.ISSUER_ORIGINS"

# ── backup and device transfer ─────────────────────────────────────────────
X=$M/res/xml
fresh; replace $M/AndroidManifest.xml '        android:dataExtractionRules="@xml/data_extraction_rules"
' ''
expect_refusal "a manifest without data extraction rules" 1 \
  'AndroidManifest.xml does not set android:dataExtractionRules="@xml/data_extraction_rules"'

fresh; replace $M/AndroidManifest.xml 'android:fullBackupContent="@xml/backup_rules"' 'android:fullBackupContent="@xml/other_rules"'
expect_refusal "a manifest naming other backup rules" 1 \
  'AndroidManifest.xml does not set android:fullBackupContent="@xml/backup_rules"'

fresh; python3 - "$work/$X/data_extraction_rules.xml" <<'PY'
import re, sys
p = sys.argv[1]; t = open(p).read()
t, n = re.subn(r"(<device-transfer>)\s*<exclude[^>]*/>", r"\1", t)
assert n == 1; open(p, "w").write(t)
PY
expect_refusal "device transfer that carries the session" 1 \
  "data_extraction_rules.xml does not exclude the session directory from device-transfer"

fresh; python3 - "$work/$X/data_extraction_rules.xml" <<'PY'
import sys
p = sys.argv[1]; t = open(p).read()
i = t.index("<cloud-backup>"); j = t.index('path="session"', i)
open(p, "w").write(t[:j] + 'path="sessions"' + t[j + len('path="session"'):])
PY
expect_refusal "a cloud-backup exclude for another path" 1 \
  "data_extraction_rules.xml does not exclude the session directory from cloud-backup"

fresh; replace $X/backup_rules.xml '<exclude domain="file" path="session" />' '<exclude domain="database" path="session" />'
expect_refusal "full backup that carries the session" 1 \
  "backup_rules.xml does not exclude the session directory from full backup"

# ── adaptive launcher icons ────────────────────────────────────────────────
fresh; replace $M/res/values/colors.xml '"ic_launcher_background">#08090A' '"ic_launcher_background">#2B4BDB'
expect_refusal "an unapproved launcher background hex" 1 \
  "res/values/colors.xml must define only the approved Cobalt x Givre launcher palette"

fresh; replace $M/res/values/colors.xml '</resources>' '    <color name="extra">#FFFFFF</color>
</resources>'
expect_refusal "an extra colour resource in colors.xml" 1 \
  "res/values/colors.xml must define only the approved Cobalt x Givre launcher palette"

fresh; mkdir -p "$work/$M/res/values-night"
printf '<resources><color name="ic_launcher_background">#000000</color></resources>\n' > "$work/$M/res/values-night/colors.xml"
expect_refusal "an unreviewed night colours file" 1 \
  "res/values-night/colors.xml defines unreviewed colour resources"

fresh; replace $M/res/drawable/ic_launcher_foreground.xml 'android:width="108dp"' 'android:width="24dp"'
expect_refusal "a launcher foreground outside the 108dp adaptive viewport" 1 \
  "res/drawable/ic_launcher_foreground.xml must declare a 108dp x 108dp adaptive-icon viewport"

fresh; replace $M/res/drawable/ic_launcher_foreground.xml 'M431.788 580.051' 'M0 0'
expect_refusal "launcher foreground geometry drifted from kodera_monogram" 1 \
  "res/drawable/ic_launcher_foreground.xml path geometry differs from kodera_monogram.xml"

fresh; replace $M/res/drawable/ic_launcher_foreground.xml '<path android:fillColor="@color/ic_launcher_foreground" android:pathData="M431.788' '<path android:fillColor="#FFFFFF" android:pathData="M431.788'
expect_refusal "a literal hex fill in the launcher foreground" 1 \
  "res/drawable/ic_launcher_foreground.xml must fill every path with @color/ic_launcher_foreground"

fresh; replace $M/res/mipmap-anydpi-v26/ic_launcher.xml '    <monochrome android:drawable="@drawable/ic_launcher_foreground" />
' ''
expect_refusal "a launcher icon lacking its monochrome layer" 1 \
  "res/mipmap-anydpi-v26/ic_launcher.xml must bind adaptive background, foreground and monochrome launcher layers"

fresh; replace $M/res/mipmap-anydpi-v26/ic_launcher_round.xml 'foreground android:drawable="@drawable/ic_launcher_foreground"' 'foreground android:drawable="@drawable/kodera_monogram"'
expect_refusal "a round launcher icon binding another foreground" 1 \
  "res/mipmap-anydpi-v26/ic_launcher_round.xml must bind adaptive background, foreground and monochrome launcher layers"

# ── network security configuration ─────────────────────────────────────────
N=app/src/debug/res/xml/debug_loopback_cleartext.xml
fresh; mkdir -p "$work/app/src/release"
printf '<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application android:networkSecurityConfig="@xml/debug_loopback_cleartext"/></manifest>\n' > "$work/app/src/release/AndroidManifest.xml"
expect_refusal "a release manifest naming the loopback configuration" 1 \
  "release/AndroidManifest.xml names network security configuration @xml/debug_loopback_cleartext"

fresh; replace app/src/debug/AndroidManifest.xml '@xml/debug_loopback_cleartext' '@xml/permissive'
expect_refusal "a debug manifest naming another configuration" 1 \
  "debug/AndroidManifest.xml names network security configuration @xml/permissive"

fresh; cp -- "$work/$N" "$work/$X/network_security_config.xml"
expect_refusal "a network security configuration in main" 1 \
  "main/res/xml/network_security_config.xml is a network security configuration outside"

fresh; replace $N '<domain includeSubdomains="false">127.0.0.1</domain>' '<domain includeSubdomains="false">127.0.0.1</domain><domain includeSubdomains="false">10.0.2.2</domain>'
expect_refusal "cleartext to another host" 1 "debug/res/xml/debug_loopback_cleartext.xml: cleartext must reach exactly"

fresh; replace $N '<domain includeSubdomains="false">localhost</domain>' '<domain includeSubdomains="true">localhost</domain>'
expect_refusal "cleartext to loopback subdomains" 1 "debug/res/xml/debug_loopback_cleartext.xml: cleartext must reach exactly"

# Only the element name changes: hosts and subdomain flags still match.
fresh; replace $N '<domain includeSubdomains="false">localhost</domain>' '<pin-set includeSubdomains="false">localhost</pin-set>'
expect_refusal "a domain-config child that is not a domain" 1 "debug/res/xml/debug_loopback_cleartext.xml: cleartext must reach exactly"

fresh; replace $N '<domain-config cleartextTrafficPermitted="true">' '<domain-config cleartextTrafficPermitted="true"><trust-anchors><certificates src="user" /></trust-anchors>'
expect_refusal "user trust anchors for loopback" 1 "debug/res/xml/debug_loopback_cleartext.xml: cleartext must reach exactly"

fresh; replace $N '<base-config cleartextTrafficPermitted="false" />' '<base-config cleartextTrafficPermitted="true" />'
expect_refusal "cleartext everywhere" 1 "debug/res/xml/debug_loopback_cleartext.xml: base-config must refuse cleartext"

fresh; replace $N '<base-config cleartextTrafficPermitted="false" />' '<base-config cleartextTrafficPermitted="false"><trust-anchors><certificates src="user" /></trust-anchors></base-config>'
expect_refusal "user trust anchors everywhere" 1 "debug/res/xml/debug_loopback_cleartext.xml: base-config must refuse cleartext"

fresh; replace $N '</network-security-config>' '<debug-overrides><trust-anchors><certificates src="user" /></trust-anchors></debug-overrides></network-security-config>'
expect_refusal "debug overrides" 1 "debug/res/xml/debug_loopback_cleartext.xml must hold exactly one base-config and one domain-config"

# ── literals in app sources ────────────────────────────────────────────────
K=$M/kotlin/io/kodera/android
fresh; replace "$FR" '<string name="discovery_action">Rechercher</string>' '<string name="discovery_action">Rechercher sur https://id.example</string>'
expect_refusal "a URL in a catalogue" 1 "main/res/values-fr/strings.xml carries an http(s):// literal"

fresh; printf '\nprivate const val FALLBACK = "HTTPS://core.example"\n' >> "$work/$K/MainActivity.kt"
expect_refusal "an upper-case URL in app Kotlin" 1 "main/kotlin/io/kodera/android/MainActivity.kt carries an http(s):// literal"

fresh; printf '\nprivate val clientID = "someone-else"\n' >> "$work/$K/session/SessionController.kt"
expect_refusal "a client ID in any case" 1 "main/kotlin/io/kodera/android/session/SessionController.kt hard-codes a client ID"

fresh; printf '\nprivate val fallback = "Kodera-Android"\n' >> "$work/$K/session/SessionController.kt"
expect_refusal "the client name as a literal" 1 "main/kotlin/io/kodera/android/session/SessionController.kt hard-codes a client ID"

fresh; printf '\nprivate fun pinned(t: io.kodera.android.client.AccessTokenProvider) = CoreRequester( "core", DevelopmentBuild.loopback, t)\n' >> "$work/$K/session/SessionController.kt"
expect_refusal "a literal passed to a deployment constructor" 1 \
  "main/kotlin/io/kodera/android/session/SessionController.kt passes a string literal to a deployment constructor"

# A release build admitting loopback or reading the development issuer is
# refused by app/src/testRelease (DevelopmentBuildReleaseTests). The text rule
# only keeps the admitting value's name in src/debug (and the test sets).
fresh; printf '\nprivate val widened = io.kodera.android.domain.LoopbackPolicy.ADMIT_FOR_DEVELOPMENT\n' >> "$work/$K/session/SessionController.kt"
expect_refusal "the loopback-admitting value in main" 1 \
  "main/kotlin/io/kodera/android/session/SessionController.kt names ADMIT_FOR_DEVELOPMENT; only app/src/debug may admit plain-HTTP loopback"

fresh; replace app/src/release/kotlin/io/kodera/android/DevelopmentBuild.kt 'LoopbackPolicy = LoopbackPolicy.REFUSE' 'LoopbackPolicy = LoopbackPolicy.ADMIT_FOR_DEVELOPMENT'
expect_refusal "the loopback-admitting value in release" 1 \
  "release/kotlin/io/kodera/android/DevelopmentBuild.kt names ADMIT_FOR_DEVELOPMENT; only app/src/debug may admit plain-HTTP loopback"

fresh; mkdir -p "$work/app/src/staging/kotlin/io/kodera/android"
printf 'package io.kodera.android\n\nprivate val widened = io.kodera.android.domain.LoopbackPolicy.ADMIT_FOR_DEVELOPMENT\n' > "$work/app/src/staging/kotlin/io/kodera/android/Widened.kt"
expect_refusal "the loopback-admitting value in a new source set" 1 \
  "staging/kotlin/io/kodera/android/Widened.kt names ADMIT_FOR_DEVELOPMENT; only app/src/debug may admit plain-HTTP loopback"

# ── DeploymentConfiguration.kt ─────────────────────────────────────────────
D=$K/entry/DeploymentConfiguration.kt
# A URL literal: the app-wide guard, the file's own endpoint guard and its no-literal guard all speak.
fresh; printf '\nprivate const val FALLBACK_CORE = "https://core.example"\n' >> "$work/$D"
expect_refusal "a hard-coded endpoint" 3 "DeploymentConfiguration.kt hard-codes an https:// endpoint"

fresh; printf '\nprivate const val FALLBACK_CORE = "http://core.example"\n' >> "$work/$D"
expect_refusal "a hard-coded cleartext endpoint" 3 "DeploymentConfiguration.kt hard-codes an http:// endpoint"

fresh; printf '\nprivate const val CLIENT_ID = "someone-else"\n' >> "$work/$D"
expect_refusal "a hard-coded client ID" 2 "main/kotlin/io/kodera/android/entry/DeploymentConfiguration.kt hard-codes a client ID"

fresh; printf '\nprivate const val SEPARATOR = " "\n' >> "$work/$D"
expect_refusal "any string literal in the configuration" 1 \
  "DeploymentConfiguration.kt holds a string literal; deployment values come only from BuildConfig"

fresh; replace $D 'BuildConfig.KODERA_CLIENT_ID,' 'BuildConfig.KODERA_CORE_ORIGIN,'
expect_refusal "a configuration that stops reading the client ID setting" 1 \
  "DeploymentConfiguration.kt does not read BuildConfig.KODERA_CLIENT_ID"

fresh; replace $D 'BuildConfig.KODERA_CONSOLE_ORIGIN))' 'BuildConfig.KODERA_CORE_ORIGIN))'
expect_refusal "a configuration that stops reading the Console origin setting" 1 \
  "DeploymentConfiguration.kt does not read BuildConfig.KODERA_CONSOLE_ORIGIN"

# ── Gradle and config/ ─────────────────────────────────────────────────────
G=app/build.gradle.kts
fresh; replace $G 'buildConfigField("String", "KODERA_CLIENT_ID", buildConfigString("kodera.clientId"))' 'buildConfigField("String", "KODERA_CLIENT_ID", "\"someone-else\"")'
expect_refusal "a literal build field" 1 "app/build.gradle.kts gives KODERA_CLIENT_ID a value other than"

fresh; replace $G 'buildConfigField("String", "KODERA_CLIENT_ID", buildConfigString("kodera.clientId"))' 'buildConfigField("String", "KODERA_CLIENT_ID", buildConfigString("kodera.coreOrigin"))'
expect_refusal "a build field fed by another property" 1 "app/build.gradle.kts gives KODERA_CLIENT_ID a value other than"

fresh; replace $G 'buildConfigField("String", "KODERA_CONSOLE_ORIGIN", buildConfigString("kodera.consoleOrigin"))' 'buildConfigField("String", "KODERA_CONSOLE_ORIGIN", buildConfigString("kodera.coreOrigin"))'
expect_refusal "a Console origin fed by another property" 1 "app/build.gradle.kts gives KODERA_CONSOLE_ORIGIN a value other than"

fresh; replace $G '        getByName("release") {' '        getByName("release") {
            buildConfigField("String", "KODERA_CORE_ORIGIN", buildConfigString("kodera.coreOrigin"))'
expect_refusal "a build-type override of a deployment field" 1 "app/build.gradle.kts declares KODERA_CORE_ORIGIN 2 times, not once"

fresh; replace $G '        getByName("release") {' '        getByName("release") {
            manifestPlaceholders["KODERA_ORIGIN"] = "core"'
expect_refusal "a deployment value outside a build field" 1 "app/build.gradle.kts sets a KODERA_ value outside a buildConfigField"

fresh; replace $G '        getByName("release") {' '        getByName("release") {
            resValue("string", "core", "core")'
expect_refusal "a resource value" 1 "app/build.gradle.kts uses resValue"

fresh; printf '\n// mirror: https://example.test\n' >> "$work/$G"
expect_refusal "a URL in the app build file" 1 "app/build.gradle.kts carries an http(s):// literal"

fresh; replace $G 'manifestPlaceholders["appAuthRedirectScheme"] = "io.kodera.app"' 'manifestPlaceholders["appAuthRedirectScheme"] = applicationId!!'
expect_refusal "a redirect scheme derived from the application ID" 1 \
  "app/build.gradle.kts must set appAuthRedirectScheme exactly once, to the literal io.kodera.app"

fresh; printf 'kodera.clientId=someone-else\n' >> "$work/gradle.properties"
expect_refusal "a committed deployment property" 1 "gradle.properties sets a deployment value"

E=config/local.properties.example
fresh; replace $E 'kodera.issuerOrigins=http://localhost:8080' 'kodera.issuerOrigins=http://localhost:8080 https://auth.kodera.io'
expect_refusal "a real issuer origin in the example" 1 \
  "config/local.properties.example sets kodera.issuerOrigins to a value that is not loopback-only"

fresh; replace $E 'kodera.coreOrigin=http://localhost:8000' 'kodera.coreOrigin=http://localhost.evil.test:8000'
expect_refusal "a lookalike loopback Core origin in the example" 1 \
  "config/local.properties.example sets kodera.coreOrigin to a value that is not loopback-only"

fresh; replace $E 'kodera.devIssuer=http://localhost:8080/realms/kodera-dev' 'kodera.devIssuer=https://auth.kodera.io/realms/kodera-dev'
expect_refusal "a real development issuer in the example" 1 \
  "config/local.properties.example sets kodera.devIssuer to a value that is not loopback-only"

fresh; replace $E 'kodera.consoleOrigin=http://localhost:5173' 'kodera.consoleOrigin=https://console.kodera.io'
expect_refusal "a real Console origin in the example" 1 \
  "config/local.properties.example sets kodera.consoleOrigin to a value that is not loopback-only"

fresh; replace $E 'kodera.clientId=kodera-android' 'kodera.clientId=http://x'
expect_refusal "a client ID that is not an identifier in the example" 1 \
  "config/local.properties.example sets kodera.clientId to a value that is not loopback-only"

fresh; replace $E 'kodera.offlineAccess=true' 'kodera.offlineAccess=yes'
expect_refusal "an offline-access switch that is not true or false in the example" 1 \
  "config/local.properties.example sets kodera.offlineAccess to a value that is not loopback-only"

fresh; replace $E 'kodera.clientId=kodera-android' '# kodera.clientId removed'
expect_refusal "an example that drops a setting" 1 "config/local.properties.example must set exactly"

# ── companion surface ──────────────────────────────────────────────────────
# The app sells nothing: no commercial wording, no price, no billing provider,
# no billing address, and no page opened outside sign-in. Each reintroduction
# is refused for its own reason.
SOLD="; the app sells nothing and links to no billing page"
OFFER=$M/kotlin/io/kodera/android/session/Offer.kt
lines() { wc -l < "$root/$1" | tr -d ' '; }

fresh; replace $EN 'Turning on…' 'Upgrade to try again.'
expect_refusal "an upgrade prompt in the English copy" 1 \
  "res/values/strings.xml: proximity_voluntary_preparing carries commercial wording (\"Upgrade\")$SOLD"

fresh; replace $FR 'Activation…' 'Passez à un abonnement.'
expect_refusal "commercial wording in the French copy" 1 \
  "res/values-fr/strings.xml: proximity_voluntary_preparing carries commercial wording (\"abonnement\")$SOLD"

fresh; replace $EN 'finish on the web, then come back here.' 'see pricing on the web.'
expect_refusal "a pricing pointer in the no-organisation copy" 1 \
  "res/values/strings.xml: session_no_organisation carries commercial wording (\"pricing\")$SOLD"

fresh; replace $EN 'Turning on…' 'Choose a plan to continue.'
expect_refusal "plan wording in the copy" 1 \
  "res/values/strings.xml: proximity_voluntary_preparing carries commercial wording (\"plan\")$SOLD"

fresh; replace $EN 'Turning on…' 'Manage your subscription.'
expect_refusal "subscription wording in the copy" 1 \
  "res/values/strings.xml: proximity_voluntary_preparing carries commercial wording (\"subscription\")$SOLD"

fresh; replace $FR 'Activation…' 'Seulement 9 € par appareil.'
expect_refusal "a price in the copy" 1 "res/values-fr/strings.xml: proximity_voluntary_preparing states a price (\"9 €\")$SOLD"

fresh; replace $EN 'Turning on…' 'Only $4 each.'
expect_refusal "a dollar price in the copy" 1 "res/values/strings.xml: proximity_voluntary_preparing states a price (\"\$4\")$SOLD"

fresh
replace $EN '<string name="proximity_voluntary_preparing">' '<string name="offer_checkout">Continue</string>
    <string name="proximity_voluntary_preparing">'
replace $FR '<string name="proximity_voluntary_preparing">' '<string name="offer_checkout">Continuer</string>
    <string name="proximity_voluntary_preparing">'
printf 'val fixture = R.string.offer_checkout\n' > "$work/$M/kotlin/CopyFixture.kt"
expect_refusal "a checkout string name, in both catalogues" 3 \
  "res/values/strings.xml: offer_checkout carries commercial wording (\"checkout\")$SOLD"

fresh; printf '// Shows the paywall when the trial ends.\npackage io.kodera.android.session\n' > "$work/$OFFER"
expect_refusal "a paywall in app code" 1 "main/kotlin/io/kodera/android/session/Offer.kt:1 carries commercial wording (\"paywall\")$SOLD"

fresh; printf 'package io.kodera.android.session\nfun openCheckout() {}\n' > "$work/$OFFER"
expect_refusal "a checkout action inside an identifier" 1 \
  "main/kotlin/io/kodera/android/session/Offer.kt:2 carries commercial wording (\"Checkout\")$SOLD"

fresh; printf 'package io.kodera.android.session\nconst val PATH = "/plans"\n' > "$work/$OFFER"
expect_refusal "a billing path in app code" 1 \
  "main/kotlin/io/kodera/android/session/Offer.kt:2 names a billing destination (\"\"/plans\"\")$SOLD"

fresh; printf 'package io.kodera.android.session\nconst val LABEL = "9 EUR"\n' > "$work/$OFFER"
expect_refusal "a price in app code" 1 "main/kotlin/io/kodera/android/session/Offer.kt:2 states a price (\"9 EUR\")$SOLD"

# The debug source set ships in debug builds: it is held to the same rule.
fresh; printf '\n// pricing table\n' >> "$work/app/src/debug/kotlin/io/kodera/android/DevelopmentBuild.kt"
expect_refusal "commercial wording in the debug source set" 1 \
  "debug/kotlin/io/kodera/android/DevelopmentBuild.kt:$(($(lines app/src/debug/kotlin/io/kodera/android/DevelopmentBuild.kt) + 2)) carries commercial wording (\"pricing\")$SOLD"

# The Console action this app no longer has: any page opened from shipped app code is refused.
open_cases=(
  'val intent = Intent(Intent.ACTION_VIEW, target)|ACTION_VIEW'
  'fun open(context: Context, intent: Intent) = context.startActivity(intent)|startActivity('
  'val tab = CustomTabsIntent.Builder().build()|CustomTabsIntent'
  'import android.webkit.WebViewClient|android.webkit'
  'fun page(context: Context) = WebView(context)|WebView('
  'val handler = LocalUriHandler.current|LocalUriHandler'
  'fun go(handler: UriHandler, target: String) = handler.openUri(target)|openUri('
)
for entry in "${open_cases[@]}"; do
  fresh; printf 'package io.kodera.android.session\n%s\n' "${entry%%|*}" > "$work/$OFFER"
  expect_refusal "a page opened outside the app: ${entry#*|}" 1 \
    "main/kotlin/io/kodera/android/session/Offer.kt:2 opens a page outside the app (\"${entry#*|}\")$SOLD"
done

# The handler-inspection exception cannot authorize a second intent or a launch.
fresh
handler=app/src/main/kotlin/io/kodera/android/auth/MatrixSsoCallbackHandler.kt
printf '\nval unrelated = Intent(Intent.ACTION_VIEW, target)\n' >> "$work/$handler"
expect_refusal "the handler inspector adds an unrelated external intent" 1 \
  "main/kotlin/io/kodera/android/auth/MatrixSsoCallbackHandler.kt:$(($(lines "$handler") + 2)) opens a page outside the app (\"ACTION_VIEW\")$SOLD"

fresh; printf '<offer provider="stripe" />\n' > "$work/$M/res/xml/offer.xml"
expect_refusal "a billing provider in app XML" 1 \
  "main/res/xml/offer.xml:1 names a billing provider or store purchase API (\"stripe\")$SOLD"

fresh; printf '\n// implementation("com.revenuecat.sdk:android:8")\n' >> "$work/app/build.gradle.kts"
expect_refusal "a billing provider in the app build file" 1 \
  "app/build.gradle.kts:$(($(lines app/build.gradle.kts) + 2)) names a billing provider or store purchase API (\"revenuecat\")$SOLD"

fresh; printf '\n// Paddle\n' >> "$work/settings.gradle.kts"
expect_refusal "a billing provider in the settings file" 1 \
  "settings.gradle.kts:$(($(lines settings.gradle.kts) + 2)) names a billing provider or store purchase API (\"Paddle\")$SOLD"

fresh; printf '\n// StoreKit parity\n' >> "$work/client/src/main/kotlin/io/kodera/android/client/CoreMeClient.kt"
expect_refusal "a store purchase API in the client module" 1 \
  "client/src/main/kotlin/io/kodera/android/client/CoreMeClient.kt:$(($(lines client/src/main/kotlin/io/kodera/android/client/CoreMeClient.kt) + 2)) names a billing provider or store purchase API (\"StoreKit\")$SOLD"

fresh; printf '\nconst val INVOICES = "/invoices"\n' >> "$work/domain/src/main/kotlin/io/kodera/android/domain/ConsoleOrigin.kt"
expect_refusal "a billing path in the domain module" 1 \
  "domain/src/main/kotlin/io/kodera/android/domain/ConsoleOrigin.kt:$(($(lines domain/src/main/kotlin/io/kodera/android/domain/ConsoleOrigin.kt) + 2)) names a billing destination (\"\"/invoices\"\")$SOLD"

PROX=client/src/main/kotlin/io/kodera/android/client/CoreProximityClient.kt
fresh; printf '\nconst val ROUTE = "/api/v1/proximity/checkout"\n' >> "$work/$PROX"
expect_clean "the exact presence departure route in its client"

fresh; printf '\nconst val ROUTE = "/checkout"\n' >> "$work/$PROX"
expect_refusal "a short route in the proximity client" 2 \
  "$PROX:$(($(lines "$PROX") + 2)) carries commercial wording (\"checkout\")$SOLD"

fresh; printf '\nfun openCheckout() {}\n' >> "$work/$PROX"
expect_refusal "an unrelated action in the proximity client" 1 \
  "$PROX:$(($(lines "$PROX") + 2)) carries commercial wording (\"Checkout\")$SOLD"

OTHER=client/src/main/kotlin/io/kodera/android/client/CoreMeClient.kt
fresh; printf '\nconst val ROUTE = "/api/v1/proximity/checkout"\n' >> "$work/$OTHER"
expect_refusal "the presence departure route in another client" 1 \
  "$OTHER:$(($(lines "$OTHER") + 2)) carries commercial wording (\"checkout\")$SOLD"

fresh; printf '\n// A paywall would live here.\n' >> "$work/client/build.gradle.kts"
expect_refusal "a paywall in the client build file" 1 \
  "client/build.gradle.kts:$(($(lines client/build.gradle.kts) + 2)) carries commercial wording (\"paywall\")$SOLD"

# A test source set ships in no build: its vocabulary is its own.
fresh; printf '\n// an upgrade of the session owner\n' >> "$work/app/src/test/kotlin/io/kodera/android/session/SessionControllerTests.kt"
expect_clean "a test source set is outside the companion rule"

# ── could not look ─────────────────────────────────────────────────────────
fresh; rm -- "$work/$M/assets/provenance/tokens.json"
expect_unreadable "a missing input"

fresh; printf '<manifest' > "$work/$M/AndroidManifest.xml"
expect_unreadable "a malformed manifest"

fresh; printf '{"fonts": ' > "$work/$M/assets/provenance/font-assets-source.json"
expect_unreadable "a malformed JSON input"

fresh; rm -r -- "$work/$M/res/font"
expect_unreadable "a missing res/font directory"

fresh; rm -- "$work/$M/res/mipmap-anydpi-v26/ic_launcher.xml"
expect_unreadable "a missing adaptive launcher icon"

fresh; rm -- "$work/config/local.properties.example"
expect_unreadable "a missing config/local.properties.example"

# Inputs of the wrong shape: each exception the checker turns into exit 2.
fresh; edit_json $M/assets/provenance/android-font-bindings.json 'del d["fonts"][0]["resourceFile"]'
expect_unreadable "a binding without resourceFile (KeyError)"

fresh; edit_json $M/assets/provenance/font-assets-source.json 'd["fonts"] = 5'
expect_unreadable "a font list that is a number (TypeError)"

fresh; edit_json $M/assets/provenance/tokens.json 'd = []'
expect_unreadable "a token pin that is a list (AttributeError)"

fresh; rm -r -- "$work/domain/src/main"
expect_unreadable "a domain module without sources"

fresh
expect_clean "the copy passes again once restored"

# The bearer callback must keep its exact verified host and path.
fresh; replace_filter $M/AndroidManifest.xml '/espace/callback/android' 'android:autoVerify="true"' 'android:autoVerify="false"'
expect_refusal "SSO App Link without verification" 1 "AndroidManifest.xml must declare the exact verified SSO App Link"
fresh; replace_filter $M/AndroidManifest.xml '/espace/callback/android' 'android:host="app.kodera.io"' 'android:host="evil.test"'
expect_refusal "SSO App Link on another host" 1 "AndroidManifest.xml must declare the exact verified SSO App Link"
fresh; replace $M/AndroidManifest.xml 'android:path="/espace/callback/android"' 'android:pathPrefix="/espace/callback/android"'
expect_refusal "SSO App Link with a wider path" 1 "AndroidManifest.xml must declare the exact verified SSO App Link"

# Navigation admission is exact, with no custom scheme or callback overlap.
for replacement in '' 'android:launchMode="singleTop"' 'android:launchMode="standard"'; do
  fresh
  replace $M/AndroidManifest.xml 'android:launchMode="singleTask"' "$replacement"
  expect_refusal "workspace Activity launch mode: $replacement" 1 "AndroidManifest.xml must declare the exact verified workspace App Link on MainActivity"
done
for mutation in \
  'android:autoVerify="true"|android:autoVerify="false"' \
  'android:pathPattern="/.*/workspace/.*"|android:pathPattern="/.*"' \
  'android:pathPattern="/.*/workspace/.*"|android:pathPattern="/.*/workspace/channels/.*"' \
  'android:pathPattern="/.*/workspace/.*"|android:pathPattern="/espace/callback/.*"' \
  'android:pathPrefix="/join/"|android:pathPrefix="/espace/callback/"' \
  'android:pathPrefix="/join/"|android:pathPrefix="/"'; do
  fresh
  replace_filter $M/AndroidManifest.xml '/.*/workspace/.*' "${mutation%%|*}" "${mutation#*|}"
  expect_refusal "workspace App Link mutation: $mutation" 2 "AndroidManifest.xml must declare the exact verified workspace App Link on MainActivity"
done
for replacement in \
  '<data android:scheme="kodera" android:host="app.kodera.io" android:pathPattern="/.*/workspace/.*" />' \
  '<data android:scheme="http" android:host="app.kodera.io" android:pathPattern="/.*/workspace/.*" />' \
  '<data android:scheme="https" android:host="evil.test" android:pathPattern="/.*/workspace/.*" />' \
  '<data android:scheme="https" android:host="*.kodera.io" android:pathPattern="/.*/workspace/.*" />'; do
  fresh
  replace $M/AndroidManifest.xml '<data android:scheme="https" android:host="app.kodera.io" android:pathPattern="/.*/workspace/.*" />' "$replacement"
  expect_refusal "workspace App Link data: $replacement" 2 "AndroidManifest.xml must declare the exact verified workspace App Link on MainActivity"
done
fresh
replace_filter $M/AndroidManifest.xml '/.*/workspace/.*' '<intent-filter android:autoVerify="true">' '<intent-filter android:autoVerify="true" android:priority="1">'
expect_refusal "workspace App Link cannot claim priority" 2 "AndroidManifest.xml must declare the exact verified workspace App Link on MainActivity"
fresh
replace_filter $M/AndroidManifest.xml '/.*/workspace/.*' '<action android:name="android.intent.action.VIEW" />' '<action android:name="android.intent.action.VIEW" /><action android:name="android.intent.action.VIEW" />'
expect_refusal "workspace App Link cannot duplicate an action" 2 "AndroidManifest.xml must declare the exact verified workspace App Link on MainActivity"

# Receiving a link cannot admit an outbound VIEW intent or browser launch.
fresh
printf '\nval unrelated = Intent(Intent.ACTION_VIEW, target)\n' >> "$work/$K/MainActivity.kt"
expect_refusal "MainActivity inbound comparison does not admit outbound intents" 1 \
  "main/kotlin/io/kodera/android/MainActivity.kt:$(($(lines "$K/MainActivity.kt") + 2)) opens a page outside the app (\"ACTION_VIEW\")$SOLD"
fresh
printf '\nfun open(context: Context, intent: Intent) = context.startActivity(intent)\n' >> "$work/$K/MainActivity.kt"
expect_refusal "MainActivity inbound comparison does not admit activity launches" 1 \
  "main/kotlin/io/kodera/android/MainActivity.kt:$(($(lines "$K/MainActivity.kt") + 2)) opens a page outside the app (\"startActivity(\")$SOLD"

# ── --merged: the manifest AGP merged from every dependency ────────────────
# Fed by a fixture shaped like today's merged debug manifest; CI runs the same
# mode on the real one after assembleDebug.
mode=--merged
run_merged() {
  if _out="$(python3 "$check" "$mode" "$work/merged.xml" 2>&1)"; then _status=0; else _status=$?; fi
}
merged_fresh() { mode=--merged; cp -- "$here/check-app-resources.merged-fixture.xml" "$work/merged.xml"; }
F=merged.xml

expect_merged_refusal() {
  local label="$1" count="$2" want="$3"
  run_merged
  printf '%s\n' "$_out" | grep -qF -- "::error::$want" || fail "--merged: $label
  expected text: ::error::$want
  actual output: $_out"
  printf '%s\n' "$_out" | grep -qxF -- "$count app resource finding(s)" || fail "--merged: $label
  expected exactly $count finding(s)
  actual output: $_out"
  [ "$_status" -eq 1 ] || fail "--merged: $label: refused but exited $_status, not 1
  actual output: $_out"
  cases=$((cases + 1))
  printf '  ok  --merged: %s\n' "$label"
}

for replacement in '' 'android:launchMode="singleTop"' 'android:launchMode="standard"'; do
  merged_fresh
  replace $F 'android:name="io.kodera.android.MainActivity"
            android:launchMode="singleTask"' "android:name=\"io.kodera.android.MainActivity\"
            $replacement"
  expect_merged_refusal "workspace Activity launch mode after merge: $replacement" 1 "merged manifest must retain the exact verified workspace App Link on MainActivity"
done

merged_fresh; replace_filter $F '/espace/callback/android' 'android:autoVerify="true"' 'android:autoVerify="false"'
expect_merged_refusal "SSO App Link loses verification during merge" 1 "merged manifest must retain the exact verified SSO App Link"
merged_fresh; replace_filter $F '/espace/callback/android' 'android:host="app.kodera.io"' 'android:host="evil.test"'
expect_merged_refusal "SSO App Link changes host during merge" 2 "merged manifest must retain the exact verified SSO App Link"
merged_fresh; replace $F 'android:path="/espace/callback/android"' 'android:pathPrefix="/espace/callback/android"'
expect_merged_refusal "SSO App Link path widened during merge" 2 "merged manifest must retain the exact verified SSO App Link"

for mutation in \
  'android:autoVerify="true"|android:autoVerify="false"' \
  '<intent-filter android:autoVerify="true">|<intent-filter android:autoVerify="true" android:priority="1">'; do
  merged_fresh
  replace_filter $F '/.*/workspace/.*' "${mutation%%|*}" "${mutation#*|}"
  expect_merged_refusal "workspace verification after merge: $mutation" 1 "merged manifest must retain the exact verified workspace App Link on MainActivity"
done
for mutation in \
  'android:pathPattern="/.*/workspace/.*"|android:pathPattern="/.*"' \
  'android:pathPattern="/.*/workspace/.*"|android:pathPattern="/.*/workspace/channels/.*"' \
  'android:pathPattern="/.*/workspace/.*"|android:pathPattern="/espace/callback/.*"' \
  'android:pathPrefix="/join/"|android:pathPrefix="/espace/callback/"' \
  'android:pathPrefix="/join/"|android:pathPrefix="/"'; do
  merged_fresh
  replace_filter $F '/.*/workspace/.*' "${mutation%%|*}" "${mutation#*|}"
  expect_merged_refusal "workspace path after merge: $mutation" 2 "merged manifest must retain the exact verified workspace App Link on MainActivity"
done
for replacement in \
  '<data android:scheme="kodera" android:host="app.kodera.io" android:pathPattern="/.*/workspace/.*" />' \
  '<data android:scheme="https" android:host="evil.test" android:pathPattern="/.*/workspace/.*" />' \
  '<data android:scheme="https" android:host="*.kodera.io" android:pathPattern="/.*/workspace/.*" />'; do
  merged_fresh
  replace $F '<data android:scheme="https" android:host="app.kodera.io" android:pathPattern="/.*/workspace/.*" />' "$replacement"
  expect_merged_refusal "workspace data after merge: $replacement" 2 "merged manifest must retain the exact verified workspace App Link on MainActivity"
done

merged_fresh; run_merged
printf '%s\n' "$_out" | grep -qxF "the merged manifest stays inside its allowlist" || fail "--merged: the fixture was refused
  actual output: $_out"
if printf '%s\n' "$_out" | grep -q '::error'; then fail "--merged: a finding on the fixture: $_out"; fi
[ "$_status" -eq 0 ] || fail "--merged: the fixture passed but exited $_status"
cases=$((cases + 1)); printf '  ok  --merged: the fixture passes\n'

merged_fresh; replace $F '<application' '<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" /><application'
expect_merged_refusal "a permission a dependency added" 1 \
  "merged manifest asks for android.permission.ACCESS_FINE_LOCATION, outside the allowlist"

merged_fresh; replace $F '<application' '<uses-permission-sdk-23 android:name="android.permission.READ_CONTACTS" /><application'
expect_merged_refusal "an API 23+ permission a dependency added" 1 \
  "merged manifest asks for android.permission.READ_CONTACTS, outside the allowlist"

merged_fresh; replace $F 'android:protectionLevel="signature"' 'android:protectionLevel="normal"'
expect_merged_refusal "a declared permission that is not signature-protected" 1 \
  "merged manifest declares permission io.kodera.app.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION, outside the allowlist"

# No protectionLevel: absent from the allowlist must not compare None to None.
merged_fresh; replace $F '<application' '<permission android:name="com.example.FOO" /><application'
expect_merged_refusal "an undeclared permission with no protection level" 1 \
  "merged manifest declares permission com.example.FOO, outside the allowlist"

# Application attributes a library can bring through the merger.
merged_fresh; replace $F 'android:allowBackup="false"' 'android:allowBackup="true"'
expect_merged_refusal "backup allowed" 1 'merged manifest does not set android:allowBackup="false"'

merged_fresh; replace $F 'android:usesCleartextTraffic="false"' 'android:usesCleartextTraffic="true"'
expect_merged_refusal "cleartext traffic allowed" 1 'merged manifest does not set android:usesCleartextTraffic="false"'

merged_fresh; replace $F 'android:networkSecurityConfig="@xml/debug_loopback_cleartext"' 'android:networkSecurityConfig="@xml/network_security_config"'
expect_merged_refusal "another network security configuration" 1 \
  "merged manifest sets android:networkSecurityConfig to @xml/network_security_config; only @xml/debug_loopback_cleartext is allowed"

# The release manifest names none, the debug one included.
merged_fresh; replace $F '        <activity android:name="androidx.activity.ComponentActivity" android:exported="true" />
' ''; mode=--merged-release
expect_merged_refusal "a release manifest with the debug configuration" 1 \
  "merged manifest sets android:networkSecurityConfig to @xml/debug_loopback_cleartext; a release build names none"

merged_fresh; replace $F '        android:networkSecurityConfig="@xml/debug_loopback_cleartext"
' ''; replace $F '        <activity android:name="androidx.activity.ComponentActivity" android:exported="true" />
' ''; mode=--merged-release; run_merged
printf '%s\n' "$_out" | grep -qxF "the merged manifest stays inside its allowlist" || fail "--merged-release: a release-shaped fixture was refused
  actual output: $_out"
[ "$_status" -eq 0 ] || fail "--merged-release: the release-shaped fixture exited $_status"
cases=$((cases + 1)); printf '  ok  --merged-release: a manifest with no configuration passes\n'

# The debug test host is never admitted in release.
merged_fresh; replace $F '        android:networkSecurityConfig="@xml/debug_loopback_cleartext"
' ''; mode=--merged-release
expect_merged_refusal "the debug test host in release" 1 "merged manifest exports activity androidx.activity.ComponentActivity, outside the allowlist"

# A release build is never debuggable or test-only. Each case starts from the
# release-shaped fixture (no network security configuration), so it speaks alone.
release_fresh() {
  merged_fresh; replace $F '        android:networkSecurityConfig="@xml/debug_loopback_cleartext"
' ''; replace $F '        <activity android:name="androidx.activity.ComponentActivity" android:exported="true" />
' ''; mode=--merged-release
}
release_fresh; replace $F 'android:allowBackup="false"' 'android:allowBackup="false" android:debuggable="true"'
expect_merged_refusal "a debuggable release" 1 'merged release manifest sets android:debuggable="true"'

release_fresh; replace $F 'android:allowBackup="false"' 'android:allowBackup="false" android:testOnly="true"'
expect_merged_refusal "a test-only release" 1 'merged release manifest sets android:testOnly="true"'

release_fresh; replace $F 'android:allowBackup="false"' 'android:allowBackup="false" android:debuggable="@bool/debuggable"'
expect_merged_refusal "a release debuggable through a resource" 1 'merged release manifest sets android:debuggable="@bool/debuggable"'

# --merged, the debug manifest, is debuggable by design: the clause is release-only.
merged_fresh; replace $F 'android:allowBackup="false"' 'android:allowBackup="false" android:debuggable="true"'
run_merged
printf '%s\n' "$_out" | grep -qxF "the merged manifest stays inside its allowlist" || fail "--merged: a debuggable debug manifest was refused
  actual output: $_out"
[ "$_status" -eq 0 ] || fail "--merged: a debuggable debug manifest exited $_status"
cases=$((cases + 1)); printf '  ok  --merged: a debug manifest may be debuggable\n'

release_fresh; replace $F 'android:allowBackup="false"' 'android:allowBackup="false" android:debuggable="false" android:testOnly="false"'
run_merged
printf '%s\n' "$_out" | grep -qxF "the merged manifest stays inside its allowlist" || fail "--merged-release: an explicit debuggable=false was refused
  actual output: $_out"
[ "$_status" -eq 0 ] || fail "--merged-release: an explicit debuggable=false exited $_status"
cases=$((cases + 1)); printf '  ok  --merged-release: explicit debuggable and testOnly "false" pass\n'

merged_fresh; replace $F 'android:dataExtractionRules="@xml/data_extraction_rules"' 'android:dataExtractionRules="@xml/library_rules"'
expect_merged_refusal "data extraction rules a library replaced" 1 \
  'merged manifest does not set android:dataExtractionRules="@xml/data_extraction_rules"'

merged_fresh; replace $F 'android:enableOnBackInvokedCallback="true"' 'android:enableOnBackInvokedCallback="false"'
expect_merged_refusal "predictive back disabled in merged manifest" 1 \
  'merged manifest does not set android:enableOnBackInvokedCallback="true"'

merged_fresh; replace $F 'android:icon="@mipmap/ic_launcher"' 'android:icon="@mipmap/library_icon"'
expect_merged_refusal "launcher icon replaced in merged manifest" 1 \
  'merged manifest does not set android:icon="@mipmap/ic_launcher"'

merged_fresh; replace $F 'android:roundIcon="@mipmap/ic_launcher_round"' 'android:roundIcon="@mipmap/library_icon"'
expect_merged_refusal "round launcher icon replaced in merged manifest" 1 \
  'merged manifest does not set android:roundIcon="@mipmap/ic_launcher_round"'

merged_fresh; replace $F '        android:localeConfig="@xml/locales_config"
' ''
expect_merged_refusal "locale config dropped during merge" 1 'merged manifest does not set android:localeConfig="@xml/locales_config"'

release_fresh; replace $F 'android:allowBackup="false"' 'android:allowBackup="false" android:largeHeap="true"'
expect_merged_refusal "an unexpected merged application attribute" 1 'merged manifest has unexpected <application> attribute android:largeHeap'

# Every application guard speaks; there are no components to read.
merged_fresh; printf '<manifest xmlns:android="http://schemas.android.com/apk/res/android"><uses-permission android:name="android.permission.INTERNET" /></manifest>\n' > "$work/merged.xml"
expect_merged_refusal "a manifest with no application element" 15 'merged manifest does not set android:allowBackup="false"'

# AppAuth's redirect receiver: exactly VIEW + DEFAULT + BROWSABLE and the one scheme.
RA="net.openid.appauth.RedirectUriReceiverActivity"
merged_fresh; replace $F '<data android:scheme="io.kodera.app" />' '<data android:scheme="io.kodera.evil" />'
expect_merged_refusal "the redirect receiver for another scheme" 1 "merged manifest gives $RA an intent filter outside the allowlist"

merged_fresh; replace $F '<data android:scheme="io.kodera.app" />' '<data android:scheme="io.kodera.app" android:host="evil" />'
expect_merged_refusal "the redirect receiver with a host" 1 "merged manifest gives $RA an intent filter outside the allowlist"

merged_fresh; replace $F '<data android:scheme="io.kodera.app" />' '<data android:scheme="io.kodera.app" /><data android:scheme="https" />'
expect_merged_refusal "the redirect receiver with a second scheme" 1 "merged manifest gives $RA an intent filter outside the allowlist"

merged_fresh; replace $F '<data android:scheme="io.kodera.app" />' '<data android:scheme="io.kodera.app" /><data android:scheme="io.kodera.app" />'
expect_merged_refusal "the redirect receiver with a duplicated data element" 1 "merged manifest gives $RA an intent filter outside the allowlist"

merged_fresh; replace $F '<data android:scheme="io.kodera.app" />' ''
expect_merged_refusal "the redirect receiver with no scheme at all" 1 "merged manifest gives $RA an intent filter outside the allowlist"

merged_fresh; replace $F '                <category android:name="android.intent.category.DEFAULT" />
                <category android:name="android.intent.category.BROWSABLE" />
                <data android:scheme="io.kodera.app" />' '                <category android:name="android.intent.category.BROWSABLE" />
                <data android:scheme="io.kodera.app" />'
expect_merged_refusal "the redirect receiver without DEFAULT" 1 "merged manifest gives $RA an intent filter outside the allowlist"

merged_fresh; replace $F '            </intent-filter>
        </activity>
        <provider' '            </intent-filter>
            <intent-filter><action android:name="android.intent.action.VIEW" /><category android:name="android.intent.category.BROWSABLE" /><data android:scheme="https" /></intent-filter>
        </activity>
        <provider'
expect_merged_refusal "the redirect receiver with a second, https filter" 1 "merged manifest gives $RA an intent filter outside the allowlist"

# The redirect receiver must be the <activity> itself: an <activity-alias> of
# its name, or a targetActivity, would hand the code to another activity.
merged_fresh; replace $F '        <activity
            android:name="net.openid.appauth.RedirectUriReceiverActivity"
            android:exported="true">' '        <activity-alias
            android:name="net.openid.appauth.RedirectUriReceiverActivity"
            android:targetActivity="io.kodera.android.MainActivity"
            android:exported="true">'
replace $F '            </intent-filter>
        </activity>
        <provider' '            </intent-filter>
        </activity-alias>
        <provider'
expect_merged_refusal "the redirect receiver as an alias of the launcher" 2 \
  "merged manifest exports $RA as <activity-alias>, not <activity>"

merged_fresh; replace $F '        <activity
            android:name="net.openid.appauth.RedirectUriReceiverActivity"
            android:exported="true">' '        <activity
            android:name="net.openid.appauth.RedirectUriReceiverActivity"
            android:targetActivity="io.kodera.android.MainActivity"
            android:exported="true">'
expect_merged_refusal "the redirect receiver naming a targetActivity" 1 "merged manifest gives $RA a targetActivity"

merged_fresh; replace $F '        <activity
            android:name="net.openid.appauth.RedirectUriReceiverActivity"
            android:exported="true">' '        <activity-alias
            android:name="net.openid.appauth.RedirectUriReceiverActivity"
            android:exported="true">'
replace $F '            </intent-filter>
        </activity>
        <provider' '            </intent-filter>
        </activity-alias>
        <provider'
expect_merged_refusal "the redirect receiver as an alias, even without a target" 1 \
  "merged manifest exports $RA as <activity-alias>, not <activity>"

merged_fresh; replace $F 'android:name="net.openid.appauth.AuthorizationManagementActivity"
            android:exported="false"' 'android:name="net.openid.appauth.AuthorizationManagementActivity"
            android:exported="true"'
expect_merged_refusal "AppAuth's management activity exported" 1 \
  "merged manifest exports activity net.openid.appauth.AuthorizationManagementActivity, outside the allowlist"

merged_fresh; replace $F '    </application>' '        <activity-alias android:name="io.kodera.android.Alias" android:targetActivity="io.kodera.android.MainActivity" android:exported="true" />
    </application>'
expect_merged_refusal "an exported activity alias" 1 \
  "merged manifest exports activity-alias io.kodera.android.Alias, outside the allowlist"

merged_fresh; replace $F 'android:exported="false">
            <meta-data' 'android:exported="true">
            <meta-data'
expect_merged_refusal "an exported provider" 1 \
  "merged manifest exports provider androidx.startup.InitializationProvider, outside the allowlist"

merged_fresh; replace $F '    </application>' '        <receiver android:name="com.example.Wake" android:exported="true" />
    </application>'
expect_merged_refusal "an exported receiver" 1 "merged manifest exports receiver com.example.Wake, outside the allowlist"

# Anything but "false" may export: "TRUE", or a @bool/ resource.
merged_fresh; replace $F '    </application>' '        <receiver android:name="com.example.Loud" android:exported="TRUE" />
        <receiver android:name="com.example.Resolved" android:exported="@bool/exported" />
    </application>'
expect_merged_refusal "receivers exported by TRUE and by a resource" 2 \
  "merged manifest exports receiver com.example.Resolved, outside the allowlist"

merged_fresh; replace $F '    </application>' '        <service android:name="com.example.Sync"><intent-filter><action android:name="com.example.SYNC" /></intent-filter></service>
    </application>'
expect_merged_refusal "a service exposed by an intent filter alone" 1 \
  "merged manifest exports service com.example.Sync, outside the allowlist"

merged_fresh; replace $F '            android:permission="android.permission.DUMP">' '            >'
expect_merged_refusal "the profile receiver without its permission" 1 \
  "merged manifest exports androidx.profileinstaller.ProfileInstallReceiver without requiring android.permission.DUMP"

merged_fresh; replace $F '<action android:name="androidx.profileinstaller.action.SKIP_FILE" />' '<action android:name="androidx.profileinstaller.action.SKIP_FILE" /><category android:name="android.intent.category.BROWSABLE" />'
expect_merged_refusal "an allowlisted receiver with another category" 1 \
  "merged manifest gives androidx.profileinstaller.ProfileInstallReceiver an intent filter outside the allowlist"

merged_fresh; replace $F '<category android:name="android.intent.category.LAUNCHER" />' '<category android:name="android.intent.category.LAUNCHER" /><data android:scheme="io.kodera.app" />'
expect_merged_refusal "the launcher filter with a data element" 1 \
  "merged manifest gives io.kodera.android.MainActivity an intent filter outside the allowlist"

merged_fresh; replace $F '<category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>' '<category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
            <intent-filter><action android:name="android.intent.action.VIEW" /><category android:name="android.intent.category.BROWSABLE" /></intent-filter>'
expect_merged_refusal "the launcher activity with an extra filter" 2 \
  "merged manifest gives io.kodera.android.MainActivity an intent filter outside the allowlist"

# The shape of a browser callback filter, without its data: still not MAIN/LAUNCHER.
merged_fresh; replace $F '<category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>' '<category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
            <intent-filter><action android:name="android.intent.action.VIEW" /><category android:name="android.intent.category.DEFAULT" /><category android:name="android.intent.category.BROWSABLE" /></intent-filter>'
expect_merged_refusal "the launcher activity with a browsable VIEW filter" 2 \
  "merged manifest gives io.kodera.android.MainActivity an intent filter outside the allowlist"

merged_fresh; printf '<manifest' > "$work/merged.xml"
run_merged
printf '%s\n' "$_out" | grep -qF "Nothing was checked." || fail "--merged: a malformed manifest was not reported as unreadable
  actual output: $_out"
[ "$_status" -eq 2 ] || fail "--merged: a malformed manifest exited $_status, not 2"
cases=$((cases + 1)); printf '  ok  --merged: a malformed manifest is could not look (exit 2)\n'

# Native call service exceptions remain protected by the exact system binder permission.
fresh; replace $M/AndroidManifest.xml 'android.permission.BIND_TELECOM_CONNECTION_SERVICE' 'android.permission.INTERNET'
expect_refusal "a call service with a weaker binder permission" 2 "AndroidManifest.xml exports a service"
fresh; replace $M/AndroidManifest.xml 'android.telecom.ConnectionService' 'android.intent.action.VIEW'
expect_refusal "a call service accepting another intent" 1 "Call service must carry only the Telecom binder action"
fresh; replace $M/AndroidManifest.xml 'phoneCall|microphone|camera' 'location'
expect_refusal "a call service with unrelated foreground ownership" 1 "Call service must declare exactly phoneCall|microphone|camera"

# The native action receiver cannot be opened to arbitrary applications.
fresh; replace $M/AndroidManifest.xml 'android:name=".calls.NativeCallActionReceiver" android:exported="false"' 'android:name=".calls.NativeCallActionReceiver" android:exported="true"'
expect_refusal "an exported call action receiver" 1 "AndroidManifest.xml exports a receiver"

call_merged() {
  merged_fresh
}
call_merged; run_merged
[ "$_status" -eq 0 ] || fail "the approved merged call service was refused: $_out"
cases=$((cases + 1)); printf '  ok  --merged: approved native call service\n'
call_merged; replace $F 'android.permission.BIND_TELECOM_CONNECTION_SERVICE' 'android.permission.INTERNET'
expect_merged_refusal "a call service without its system binder permission" 1 "merged manifest exports io.kodera.android.calls.KoderaConnectionService without requiring android.permission.BIND_TELECOM_CONNECTION_SERVICE"
call_merged; replace $F 'phoneCall|microphone|camera' 'location'
expect_merged_refusal "a call service with unrelated merged foreground ownership" 1 "merged call service must declare exactly phoneCall|microphone|camera"
call_merged; replace $F 'android:name="io.kodera.android.calls.KoderaConnectionService"' 'android:name="io.kodera.android.calls.OtherService"'; replace $F 'android:exported="true"
            android:foregroundServiceType="phoneCall|microphone|camera"' 'android:exported="false"
            android:foregroundServiceType="phoneCall|microphone|camera"'
expect_merged_refusal "merged manifest missing KoderaConnectionService" 1 "merged call service must declare exactly phoneCall|microphone|camera"
call_merged; replace $F 'android:exported="true"
            android:foregroundServiceType="phoneCall|microphone|camera"' 'android:exported="false"
            android:foregroundServiceType="location"'; replace $F '<intent-filter>
                <action android:name="android.telecom.ConnectionService" />
            </intent-filter>' ''
expect_merged_refusal "non-exported merged KoderaConnectionService with wrong foregroundServiceType" 1 "merged call service must declare exactly phoneCall|microphone|camera"

# Camera V1 source & merged manifest pins (optional camera feature, PiP opt-in, ScreenCaptureService removal).
fresh; replace $M/AndroidManifest.xml '<uses-feature android:name="android.hardware.camera" android:required="false"/>' ''
expect_refusal "missing optional camera uses-feature" 1 'AndroidManifest.xml must declare <uses-feature android:name="android.hardware.camera" android:required="false"/>'
fresh; replace $M/AndroidManifest.xml '<uses-feature android:name="android.hardware.camera" android:required="false"/>' '<uses-feature android:name="android.hardware.camera" android:required="true"/>'
expect_refusal "required camera uses-feature" 1 'AndroidManifest.xml must declare <uses-feature android:name="android.hardware.camera" android:required="false"/>'
fresh; replace $M/AndroidManifest.xml 'android:supportsPictureInPicture="true"' 'android:supportsPictureInPicture="false"'
expect_refusal "MainActivity without PiP opt-in" 1 'AndroidManifest.xml MainActivity must set android:supportsPictureInPicture="true"'
fresh; replace $M/AndroidManifest.xml '<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION" tools:node="remove"/>' ''
expect_refusal "missing forbidden permission removal in source manifest" 1 'AndroidManifest.xml must keep tools:node="remove" for forbidden permissions'
fresh; replace $M/AndroidManifest.xml 'io.livekit.android.room.track.screencapture.ScreenCaptureService' 'io.kodera.android.UnusedService'
expect_refusal "missing ScreenCaptureService removal in source manifest" 2 'AndroidManifest.xml must keep tools:node="remove" for ScreenCaptureService'

merged_fresh; replace $F '<uses-permission android:name="android.permission.CAMERA" />' ''
expect_merged_refusal "merged manifest missing CAMERA permission" 1 "merged manifest is missing required camera permission android.permission.CAMERA"
merged_fresh; replace $F '<uses-permission android:name="android.permission.FOREGROUND_SERVICE_CAMERA" />' ''
expect_merged_refusal "merged manifest missing FOREGROUND_SERVICE_CAMERA permission" 1 "merged manifest is missing required camera permission android.permission.FOREGROUND_SERVICE_CAMERA"
merged_fresh; replace $F '<uses-feature android:name="android.hardware.camera" android:required="false" />' '<uses-feature android:name="android.hardware.camera" android:required="true" />'
expect_merged_refusal "merged manifest with required camera feature" 1 'merged manifest must declare <uses-feature android:name="android.hardware.camera" android:required="false"/>'
merged_fresh; replace $F 'android:supportsPictureInPicture="true"' ''
expect_merged_refusal "merged manifest MainActivity without PiP opt-in" 1 'merged manifest MainActivity must set android:supportsPictureInPicture="true"'
merged_fresh; replace $F '</application>' '<service android:name="io.livekit.android.room.track.screencapture.ScreenCaptureService" android:exported="false" /></application>'
expect_merged_refusal "merged manifest retaining non-exported ScreenCaptureService" 1 "merged manifest retains forbidden service io.livekit.android.room.track.screencapture.ScreenCaptureService"

# UnifiedPush connector receiver & <queries> source & merged manifest pins.
fresh; replace $M/AndroidManifest.xml '<queries>
        <intent>
            <action android:name="org.unifiedpush.android.distributor.REGISTER" />
        </intent>
    </queries>' ''
expect_refusal "source manifest missing UnifiedPush <queries>" 1 "AndroidManifest.xml must declare exactly one UnifiedPush distributor <queries> intent"
fresh; replace $M/AndroidManifest.xml '</queries>' '<package android:name="com.example.other" /></queries>'
expect_refusal "source manifest with unreviewed <queries> package" 1 "AndroidManifest.xml <queries> declares unreviewed entry <package>"
fresh; replace $M/AndroidManifest.xml '<receiver
            android:name=".push.UnifiedPushBroadcastReceiver"
            android:exported="true">
            <intent-filter>
                <action android:name="org.unifiedpush.android.connector.MESSAGE" />
                <action android:name="org.unifiedpush.android.connector.NEW_ENDPOINT" />
                <action android:name="org.unifiedpush.android.connector.REGISTRATION_FAILED" />
                <action android:name="org.unifiedpush.android.connector.UNREGISTERED" />
            </intent-filter>
        </receiver>' ''
expect_refusal "source manifest missing UnifiedPush receiver" 1 "AndroidManifest.xml must declare exactly one exported UnifiedPushBroadcastReceiver with one intent-filter"
fresh; replace $M/AndroidManifest.xml 'android:name=".push.UnifiedPushBroadcastReceiver"
            android:exported="true"' 'android:name=".push.UnifiedPushBroadcastReceiver"
            android:exported="false"'
expect_refusal "source manifest non-exported UnifiedPush receiver" 2 "AndroidManifest.xml must declare exactly one exported UnifiedPushBroadcastReceiver with one intent-filter"
fresh; replace $M/AndroidManifest.xml 'org.unifiedpush.android.connector.UNREGISTERED' 'android.intent.action.BOOT_COMPLETED'
expect_refusal "UnifiedPush receiver accepting another action" 1 "UnifiedPush receiver must carry only the standard connector actions"
fresh; replace $M/AndroidManifest.xml '<action android:name="org.unifiedpush.android.connector.UNREGISTERED" />' '<action android:name="org.unifiedpush.android.connector.UNREGISTERED" /><category android:name="android.intent.category.DEFAULT" />'
expect_refusal "UnifiedPush receiver with a category" 1 "UnifiedPush receiver must carry only the standard connector actions"
fresh; replace $M/AndroidManifest.xml '<action android:name="org.unifiedpush.android.connector.UNREGISTERED" />' '<action android:name="org.unifiedpush.android.connector.UNREGISTERED" /><data android:scheme="https" />'
expect_refusal "UnifiedPush receiver with a data element" 1 "UnifiedPush receiver must carry only the standard connector actions"
merged_fresh; replace $F '<intent>
            <action android:name="org.unifiedpush.android.distributor.REGISTER" />
        </intent>' ''
expect_merged_refusal "merged manifest missing UnifiedPush <queries>" 1 "merged manifest must declare exactly one UnifiedPush distributor <queries> intent"
merged_fresh; replace $F '</queries>' '<package android:name="com.example.other" /></queries>'
expect_merged_refusal "merged manifest with unreviewed <queries> package" 1 "merged manifest <queries> declares unreviewed entry <package>"
merged_fresh; replace $F '<receiver
            android:name="io.kodera.android.push.UnifiedPushBroadcastReceiver"
            android:exported="true">
            <intent-filter>
                <action android:name="org.unifiedpush.android.connector.MESSAGE" />
                <action android:name="org.unifiedpush.android.connector.NEW_ENDPOINT" />
                <action android:name="org.unifiedpush.android.connector.REGISTRATION_FAILED" />
                <action android:name="org.unifiedpush.android.connector.UNREGISTERED" />
            </intent-filter>
        </receiver>' ''
expect_merged_refusal "merged manifest missing UnifiedPush receiver" 1 "merged manifest must retain exactly one exported UnifiedPushBroadcastReceiver with one intent-filter"
merged_fresh; replace $F 'android:name="io.kodera.android.push.UnifiedPushBroadcastReceiver"
            android:exported="true"' 'android:name="io.kodera.android.push.UnifiedPushBroadcastReceiver"
            android:exported="false"'
expect_merged_refusal "merged manifest non-exported UnifiedPush receiver" 1 "merged manifest must retain exactly one exported UnifiedPushBroadcastReceiver with one intent-filter"
merged_fresh; replace $F 'org.unifiedpush.android.connector.UNREGISTERED' 'android.intent.action.BOOT_COMPLETED'
expect_merged_refusal "merged UnifiedPush receiver accepting another action" 1 "merged manifest gives io.kodera.android.push.UnifiedPushBroadcastReceiver an intent filter outside the allowlist"
merged_fresh; replace $F '<receiver
            android:name="io.kodera.android.push.UnifiedPushBroadcastReceiver"
            android:exported="true">' '<service
            android:name="io.kodera.android.push.UnifiedPushBroadcastReceiver"
            android:exported="true">'
replace $F '<action android:name="org.unifiedpush.android.connector.UNREGISTERED" />
            </intent-filter>
        </receiver>' '<action android:name="org.unifiedpush.android.connector.UNREGISTERED" />
            </intent-filter>
        </service>'
expect_merged_refusal "merged UnifiedPush receiver exported as service" 2 "merged manifest exports io.kodera.android.push.UnifiedPushBroadcastReceiver as <service>, not <receiver>"

# A harness that aborted early, or a case list that shrank, must not pass.
expected_cases=287
[ "$cases" -eq "$expected_cases" ] || fail "ran $cases cases, expected $expected_cases"
echo "self-test passed: $cases cases, each proved by its own message, finding count AND exit status"
