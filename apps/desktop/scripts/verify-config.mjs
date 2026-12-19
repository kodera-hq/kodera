import assert from 'node:assert/strict';
import { existsSync, readFileSync, readdirSync, realpathSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import {
  APPROVED_CONNECT_SOURCES,
  REQUIRED_BUNDLE_ICONS,
  validateTauriSecurityInvariants,
} from '../src/security-policy.mjs';
import { buildIconFiles } from './generate-icons.mjs';

const desktopDir = join(import.meta.dirname, '..');
const tauriDir = join(desktopDir, 'src-tauri');
const srcDir = join(desktopDir, 'src');
const requiredIcons = [...REQUIRED_BUNDLE_ICONS];
const requiredFiles = ['build.rs', 'src/main.rs', 'capabilities/default.json', ...requiredIcons];
const conf = JSON.parse(readFileSync(join(tauriDir, 'tauri.conf.json'), 'utf8'));
const files = new Set(requiredFiles.filter((path) => existsSync(join(tauriDir, path))));
const capability = files.has('capabilities/default.json')
  ? JSON.parse(readFileSync(join(tauriDir, 'capabilities/default.json'), 'utf8'))
  : null;

// The desktop shell is a companion surface: it sells nothing. No pricing, plan, upgrade or
// checkout wording, no billing SDK and no address that can reach a payment page may appear in its
// sources or configuration. `plan` alone is not listed: here it names the self-host deployment plan,
// and `KODERA_BILLING_ENABLED` alone is admitted solely so the Community Compose policy validator can
// pin that server flag to `"false"`.
// Stems that mean commerce wherever they stand, inside an identifier included (`open_checkout`,
// `showPaywall`), then whole words that are only commercial on their own.
const COMMERCIAL_WORDING = new RegExp([
  String.raw`pricing|upgrad(?:e|es|ed|ing)|upsell|checkout|(?:(?<!\bkodera_)billing|(?<=\bkodera_)billing(?!_enabled\b))|invoic(?:e|es|ed|ing)|payment|purchas(?:e|es|ed|ing)`,
  'paywall|subscri(?:be|bes|bed|ber|bers|ption|ptions)|premium|tarification|abonnement|facturation|paiement',
  String.raw`(?<!\p{L})(?:priced?|prices|billed|pay\s+now|free\s+trial|trial\s+period|(?:paid|pro|business|enterprise)\s+plan`
    + String.raw`|buy(?:\s+now)?|credit\s+card|per\s+(?:seat|user|month)|tarifs?|prix|mise\s+à\s+niveau|s['’]abonner`
    + String.raw`|factures?|achats?|acheter|essai\s+gratuit|carte\s+bancaire|par\s+mois)(?!\p{L})`,
].join('|'), 'iu');
const PRICE_AMOUNT = /[€$£]\s?\d|\d\s?(?:€|EUR\b|USD\b|GBP\b)/u;
const BILLING_SDK = /\b(?:stripe|paypal|revenuecat|paddle|storekit|skpaymentqueue|skproduct|billingclient)\b|com\.android\.billingclient|com\.android\.vending\.BILLING/iu;
const BILLING_PATHS = 'billing|checkout|pricing|upgrade|invoices?|orders?|subscriptions?|payments?|plans?';
const BILLING_DESTINATION = new RegExp(
  '(?:https?:)?//[^\\s"\'<>)]*\\b(?:' + BILLING_PATHS + ')\\b'
  + '|["\'`]/(?:' + BILLING_PATHS + ')(?:[/?#"\'`]|$)',
  'iu');
const COMPANION_RULES = [
  [COMMERCIAL_WORDING, 'carries commercial wording'],
  [PRICE_AMOUNT, 'states a price'],
  [BILLING_SDK, 'names a billing provider or store purchase API'],
  [BILLING_DESTINATION, 'names a billing destination'],
];

function collectRustSources(dir, relPrefix = 'src') {
  const results = [];
  for (const entry of readdirSync(dir, { withFileTypes: true }).sort((a, b) => a.name.localeCompare(b.name))) {
    const rel = `${relPrefix}/${entry.name}`;
    const full = join(dir, entry.name);
    if (entry.isDirectory()) {
      results.push(...collectRustSources(full, rel));
    } else if (entry.isFile() && entry.name.endsWith('.rs')) {
      results.push(rel);
    }
  }
  return results;
}

function companionSurface() {
  const surface = new Map();
  const addTauri = (path) => surface.set(path, readFileSync(join(tauriDir, path), 'utf8'));
  for (const relPath of collectRustSources(join(tauriDir, 'src'))) {
    addTauri(relPath);
  }
  for (const name of readdirSync(join(tauriDir, 'capabilities')).sort()) {
    addTauri(`capabilities/${name}`);
  }
  if (existsSync(srcDir)) {
    for (const name of readdirSync(srcDir).sort()) {
      if (name.endsWith('.mjs') || name.endsWith('.d.ts')) {
        surface.set(`../src/${name}`, readFileSync(join(srcDir, name), 'utf8'));
      }
    }
  }
  for (const path of ['tauri.conf.json', 'Cargo.toml', 'build.rs', '../package.json']) {
    addTauri(path);
  }
  return surface;
}

function verifyCompanionSurface(surface) {
  assert.ok(
    surface.size >= 10
      && surface.has('src/commands.rs')
      && surface.has('src/gui/ipc_bridge.rs')
      && surface.has('../src/bridge.mjs'),
    'companion surface must include the desktop Rust (including nested submodules) and TypeScript sources',
  );
  for (const [path, text] of surface) {
    for (const [pattern, finding] of COMPANION_RULES) {
      const match = pattern.exec(text);
      assert.equal(match, null, `${path} ${finding}: ${JSON.stringify(match?.[0])}; the desktop shell sells nothing`);
    }
  }
}

function verifyBundleIconBinaries() {
  const pngSig = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);
  for (const rel of ['icons/32x32.png', 'icons/128x128.png', 'icons/128x128@2x.png', 'icons/icon.png']) {
    const bytes = readFileSync(join(tauriDir, rel));
    assert.ok(bytes.length > 32 && bytes.subarray(0, 8).equals(pngSig), `${rel} must have a valid PNG header`);
  }
  const expected = buildIconFiles();
  const icnsDisk = readFileSync(join(tauriDir, 'icons/icon.icns'));
  assert.equal(icnsDisk.subarray(0, 4).toString('ascii'), 'icns', 'icons/icon.icns must have an Apple ICNS header');
  assert.equal(icnsDisk.readUInt32BE(4), icnsDisk.length, 'icons/icon.icns length field must match file size');
  assert.ok(icnsDisk.equals(expected.icns), 'icons/icon.icns must match deterministic generator output');

  const icoDisk = readFileSync(join(tauriDir, 'icons/icon.ico'));
  assert.deepEqual([...icoDisk.subarray(0, 4)], [0x00, 0x00, 0x01, 0x00], 'icons/icon.ico must have a Windows ICO header');
  assert.ok(icoDisk.readUInt16LE(4) >= 1, 'icons/icon.ico must contain at least one icon directory entry');
  assert.ok(icoDisk.equals(expected.ico), 'icons/icon.ico must match deterministic generator output');
}

function verifyConfiguration(config, availableFiles, defaultCapability) {
  validateTauriSecurityInvariants(config, defaultCapability);
  for (const path of requiredFiles) {
    assert.ok(availableFiles.has(path), `required file missing: ${path}`);
  }
}

function verifyManifestVersionParity(expectedVersion, pkgJsonText, cargoTomlText) {
  const pkg = JSON.parse(pkgJsonText);
  assert.equal(pkg.version, expectedVersion, 'apps/desktop/package.json version must match tauri.conf.json');
  const cargoMatch = /^version\s*=\s*"([^"]+)"/mu.exec(cargoTomlText);
  assert.equal(cargoMatch?.[1], expectedVersion, 'apps/desktop/src-tauri/Cargo.toml version must match tauri.conf.json');
}

function selftest() {
  verifyConfiguration(conf, files, capability);
  verifyManifestVersionParity(
    conf.version,
    readFileSync(join(desktopDir, 'package.json'), 'utf8'),
    readFileSync(join(tauriDir, 'Cargo.toml'), 'utf8'),
  );
  assert.throws(
    () => verifyManifestVersionParity(conf.version, '{"version":"0.0.0"}', `version = "${conf.version}"`),
    /package\.json version must match/u,
  );
  assert.throws(
    () => verifyManifestVersionParity(conf.version, JSON.stringify({ version: conf.version }), 'version = "0.0.0"'),
    /Cargo\.toml version must match/u,
  );
  verifyBundleIconBinaries();
  const connectFirst = APPROVED_CONNECT_SOURCES[0];
  const mutations = [
    ['wrong identifier', /identifier must match/u, (config) => { config.identifier = 'io.invalid.desktop'; }],
    ['wrong version', /version must match/u, (config) => { config.version = '0.0.0'; }],
    ['missing tray icon', /trayIcon must configure kodera-tray/u, (config) => { delete config.app.trayIcon; }],
    ['wrong tray icon path', /trayIcon must configure kodera-tray/u, (config) => { config.app.trayIcon.iconPath = 'icons/missing.png'; }],
    ['missing media directive', /media-src must be present/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace("media-src 'self' blob:;", '');
    }],
    ['missing worker directive', /worker-src must be present/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace("worker-src 'self' blob:;", '');
    }],
    ['invalid frontend distribution', /frontendDist must use/u, (config) => { config.build.frontendDist = '../untrusted'; }],
    ['missing capability selection', /default capability must be selected/u, (config) => { config.app.security.capabilities = []; }],
    ['missing capability file', /required file missing: capabilities\/default.json/u, (_config, availableFiles) => {
      availableFiles.delete('capabilities/default.json');
    }],
    ['missing icon selection', /all bundled icons must be selected/u, (config) => { config.bundle.icon = []; }],
    ['missing png icon file', /required file missing: icons\/icon\.png/u, (_config, availableFiles) => {
      availableFiles.delete('icons/icon.png');
    }],
    ['missing icns icon file', /required file missing: icons\/icon\.icns/u, (_config, availableFiles) => {
      availableFiles.delete('icons/icon.icns');
    }],
    ['missing ico icon file', /required file missing: icons\/icon\.ico/u, (_config, availableFiles) => {
      availableFiles.delete('icons/icon.ico');
    }],
    ['expanded capability shell permission', /capability must remain least privilege/u, (_config, _files, defaultCapability) => {
      defaultCapability.permissions.push('shell:allow-execute');
    }],
    ['expanded capability fs permission', /capability must remain least privilege/u, (_config, _files, defaultCapability) => {
      defaultCapability.permissions.push('fs:allow-write-file');
    }],
    ['duplicate capability permission', /capability must remain least privilege/u, (_config, _files, defaultCapability) => {
      defaultCapability.permissions.push('core:default');
    }],
    ['wildcard default source', /default-src must use only approved sources/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace("default-src 'self'", 'default-src *');
    }],
    ['missing default source', /default-src must be present exactly once/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace("default-src 'self';", '');
    }],
    ['duplicate default directive', /default-src must be present exactly once/u, (config) => {
      config.app.security.csp += "; default-src 'self'";
    }],
    ['unsafe script evaluation', /CSP must forbid 'unsafe-eval'/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace(
        "script-src 'self' 'wasm-unsafe-eval'",
        "script-src 'self' 'wasm-unsafe-eval' 'unsafe-eval'",
      );
    }],
    ['unquoted wasm unsafe-eval token', /CSP must forbid 'unsafe-eval'/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace("'wasm-unsafe-eval'", 'wasm-unsafe-eval');
    }],
    ['external script source', /script-src must use only approved sources/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace(
        "script-src 'self' 'wasm-unsafe-eval'",
        "script-src 'self' 'wasm-unsafe-eval' https://scripts.example.org",
      );
    }],
    ['unapproved directive', /CSP must contain only approved directives/u, (config) => {
      config.app.security.csp += "; child-src 'self'";
    }],
    ['wildcard connections', /connect-src must use only approved sources/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace(`connect-src ${connectFirst}`, 'connect-src *');
    }],
    ['bare host wildcard connection without path', /connect-src must use only approved sources/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace(
        'https://*.kodera.io/_matrix/',
        'https://*.kodera.io',
      );
    }],
    ['stale collaboration websocket path', /connect-src must use only approved sources/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace(
        'wss://*.kodera.io/documents/collab',
        'wss://*.kodera.io/ws/collab/',
      );
    }],
    ['insecure connections', /connect-src must use only approved sources/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace(`connect-src ${connectFirst}`, `connect-src ${connectFirst} http: ws:`);
    }],
    ['external workers', /worker-src must use only approved sources/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace("worker-src 'self' blob:", "worker-src 'self' blob: https:");
    }],
    ['external media', /media-src must use only approved sources/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace("media-src 'self' blob:", "media-src 'self' blob: https:");
    }],
    ['insecure images', /img-src must use only approved sources/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace("img-src 'self' blob:", "img-src 'self' data: blob:");
    }],
    ['external fonts', /font-src must use only approved sources/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace("font-src 'self'", "font-src 'self' data:");
    }],
    ['inline style elements', /style-src must use only approved sources/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace("style-src 'self'", "style-src 'self' 'unsafe-inline'");
    }],
    ['missing script attribute directive', /script-src-attr must be present exactly once/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace("script-src-attr 'none';", '');
    }],
    ['inline script attributes', /script-src-attr must use only approved sources/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace("script-src-attr 'none'", "script-src-attr 'unsafe-inline'");
    }],
    ['missing style attribute directive', /style-src-attr must be present exactly once/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace("style-src-attr 'none';", '');
    }],
    ['inline style attributes', /style-src-attr must use only approved sources/u, (config) => {
      config.app.security.csp = config.app.security.csp.replace("style-src-attr 'none'", "style-src-attr 'unsafe-inline'");
    }],
    ['disabled CSP asset modification', /CSP asset modification must not be disabled/u, (config) => {
      config.app.security.dangerousDisableAssetCspModification = true;
    }],
    ['missing CSP', /CSP must be present/u, (config) => { config.app.security.csp = null; }],
    ['remote capability grant', /capability must not grant remote origins/u, (_config, _files, defaultCapability) => {
      defaultCapability.remote = { urls: ['https://*.example.org'] };
    }],
    ['disabled local capability', /capability must remain local/u, (_config, _files, defaultCapability) => {
      defaultCapability.local = false;
    }],
    ['wildcard capability window', /capability must bind only the main window/u, (_config, _files, defaultCapability) => {
      defaultCapability.windows = ['*'];
    }],
    ['extra capability webviews', /capability must contain only approved keys/u, (_config, _files, defaultCapability) => {
      defaultCapability.webviews = ['*'];
    }],
    ['unreviewed capability platforms', /capability must contain only approved keys/u, (_config, _files, defaultCapability) => {
      defaultCapability.platforms = ['windows'];
    }],
    ['missing plugins block', /plugins configuration must be present/u, (config) => {
      delete config.plugins;
    }],
    ['unapproved plugin registration', /plugins must contain only the approved deep-link handler/u, (config) => {
      config.plugins.shell = { open: true };
    }],
    ['non-object deep-link plugin config', /deep-link plugin configuration must be an object/u, (config) => {
      config.plugins['deep-link'] = true;
    }],
    ['unapproved deep-link target scope', /deep-link configuration must scope to desktop only/u, (config) => {
      config.plugins['deep-link'].mobile = [];
    }],
    ['extra deep-link desktop key', /deep-link desktop configuration must contain only schemes/u, (config) => {
      config.plugins['deep-link'].desktop.domains = ['*'];
    }],
    ['missing matrix scheme', /deep-link schemes must register exactly kodera and matrix/u, (config) => {
      config.plugins['deep-link'].desktop.schemes = ['kodera'];
    }],
    ['missing kodera scheme', /deep-link schemes must register exactly kodera and matrix/u, (config) => {
      config.plugins['deep-link'].desktop.schemes = ['matrix'];
    }],
    ['duplicate deep-link scheme', /deep-link schemes must not contain duplicates/u, (config) => {
      config.plugins['deep-link'].desktop.schemes = ['kodera', 'matrix', 'kodera'];
    }],
    ['unapproved http deep-link scheme', /deep-link schemes must register exactly kodera and matrix/u, (config) => {
      config.plugins['deep-link'].desktop.schemes = ['kodera', 'matrix', 'http'];
    }],
    ['dangerous javascript deep-link scheme', /deep-link schemes must register exactly kodera and matrix/u, (config) => {
      config.plugins['deep-link'].desktop.schemes = ['kodera', 'javascript'];
    }],
    ['non-canonical scheme delimiter', /deep-link schemes must be canonical lowercase RFC 3986 scheme names/u, (config) => {
      config.plugins['deep-link'].desktop.schemes = ['kodera://', 'matrix'];
    }],
    ['uppercase deep-link scheme', /deep-link schemes must be canonical lowercase RFC 3986 scheme names/u, (config) => {
      config.plugins['deep-link'].desktop.schemes = ['Kodera', 'matrix'];
    }],
  ];
  for (const directive of ['script-src-attr', 'connect-src', 'img-src', 'style-src', 'style-src-attr', 'object-src', 'base-uri', 'form-action', 'frame-ancestors']) {
    mutations.push([`expanded ${directive}`, new RegExp(`${directive} must use only approved sources`, 'u'), (config) => {
      config.app.security.csp = config.app.security.csp.replace(`${directive} `, `${directive} https: wss: `);
    }]);
  }
  for (const [name, diagnostic, mutate] of mutations) {
    const mutated = structuredClone(conf);
    const availableFiles = new Set(files);
    const defaultCapability = structuredClone(capability);
    mutate(mutated, availableFiles, defaultCapability);
    assert.throws(() => verifyConfiguration(mutated, availableFiles, defaultCapability), diagnostic,
      `selftest failed to reject ${name} for its own diagnostic`);
  }
  // Directive, source, permission, and scheme order have no policy meaning; equivalent policies remain admitted.
  const reordered = structuredClone(conf);
  reordered.app.security.csp = conf.app.security.csp.split(';').map((part) => part.trim()).filter(Boolean)
    .map((part) => {
      const [name, ...sources] = part.split(/\s+/u);
      return [name, ...sources.reverse()].join(' ');
    }).reverse().join('; ');
  reordered.plugins['deep-link'].desktop.schemes = [...conf.plugins['deep-link'].desktop.schemes].reverse();
  const reorderedCap = structuredClone(capability);
  reorderedCap.permissions = [...capability.permissions].reverse();
  verifyConfiguration(reordered, files, reorderedCap);
  console.log(`OK — ${mutations.length} in-memory desktop configuration mutations refused.`);

  // The same discipline for the companion rule: each reintroduction is refused for its own reason.
  const surface = companionSurface();
  verifyCompanionSurface(surface);
  const commercial = [
    ['an upgrade prompt', /src\/commands\.rs carries commercial wording: "Upgrade"/u, 'src/commands.rs', '\n// Upgrade to unlock more seats\n'],
    ['a bridge commercial label', /\.\.\/src\/bridge\.mjs carries commercial wording: "pricing"/u, '../src/bridge.mjs', '\nconst LABEL = "See pricing";\n'],
    ['a pricing label', /src\/lib\.rs carries commercial wording: "pricing"/u, 'src/lib.rs', '\nconst LABEL: &str = "See pricing";\n'],
    ['a checkout route', /src\/commands\.rs carries commercial wording: "checkout"/u, 'src/commands.rs', '\n"open_checkout" => todo!(),\n'],
    ['a billing identifier', /src\/commands\.rs carries commercial wording: "billing"/u, 'src/commands.rs', '\nconst ROUTE: &str = "open_billing";\n'],
    ['a non-disable billing env var', /src\/lib\.rs carries commercial wording: "BILLING"/u, 'src/lib.rs', '\nconst ENV_KEY: &str = "KODERA_BILLING_URL";\n'],
    ['a suffixed billing env var', /src\/lib\.rs carries commercial wording: "BILLING"/u, 'src/lib.rs', '\nconst ENV_KEY: &str = "KODERA_BILLING_ENABLED_EXTRA";\n'],
    ['a subscription notice', /tauri\.conf\.json carries commercial wording: "subscription"/u, 'tauri.conf.json', '\n"note": "Your subscription ends soon"\n'],
    ['a paid plan', /src\/lib\.rs carries commercial wording: "Pro plan"/u, 'src/lib.rs', '\n// Pro plan only\n'],
    ['French commercial wording', /src\/lib\.rs carries commercial wording: "abonnement"/u, 'src/lib.rs', '\n// abonnement requis\n'],
    ['French upgrade wording', /src\/lib\.rs carries commercial wording: "mise à niveau"/u, 'src/lib.rs', '\n// mise à niveau\n'],
    ['a price', /src\/lib\.rs states a price: "9 €"/u, 'src/lib.rs', '\n// 9 € each\n'],
    ['a dollar price', /Cargo\.toml states a price: "\$4"/u, 'Cargo.toml', '\n# $49 once\n'],
    ['a billing provider', /src\/lib\.rs names a billing provider or store purchase API: "Stripe"/u, 'src/lib.rs', '\n// Stripe session\n'],
    ['a store purchase API', /src\/main\.rs names a billing provider or store purchase API: "StoreKit"/u, 'src/main.rs', '\n// StoreKit\n'],
    ['a console orders address', /capabilities\/default\.json names a billing destination: "https:\/\/console\.example\.org\/acme\/order"/u,
      'capabilities/default.json', '\n"https://console.example.org/acme/order"\n'],
    ['a relative plans path', /src\/commands\.rs names a billing destination: "\\"\/plans\\""/u, 'src/commands.rs', '\nconst PATH: &str = "/plans";\n'],
    ['nested submodule commercial wording', /src\/gui\/ipc_bridge\.rs carries commercial wording: "upsell"/u, 'src/gui/ipc_bridge.rs', '\n// upsell modal\n'],
  ];
  for (const [name, diagnostic, path, addition] of commercial) {
    const mutated = new Map(surface);
    assert.ok(mutated.has(path), `selftest names a file outside the companion surface: ${path}`);
    mutated.set(path, mutated.get(path) + addition);
    assert.throws(() => verifyCompanionSurface(mutated), diagnostic,
      `selftest failed to reject ${name} for its own diagnostic`);
  }
  // The self-host deployment plan and its wording stay admitted.
  const admitted = new Map(surface);
  admitted.set('src/lib.rs', admitted.get('src/lib.rs') + '\n// plan_self_host derives a deployment plan; planning is local.\n');
  verifyCompanionSurface(admitted);
  assert.throws(() => verifyCompanionSurface(new Map([['src/lib.rs', '']])), /companion surface must include/u,
    'selftest failed to reject an emptied companion surface');
  console.log(`OK — ${commercial.length + 1} in-memory commercial-surface mutations refused.`);
}

function isDirectExecution(metaUrl, argv1 = process.argv[1]) {
  if (typeof argv1 !== 'string' || argv1.length === 0) {
    return false;
  }
  return pathToFileURL(realpathSync(resolve(argv1))).href === metaUrl;
}

if (isDirectExecution(import.meta.url)) {
  const args = process.argv.slice(2);
  assert.ok(args.length === 0 || (args.length === 1 && args[0] === '--selftest'), 'usage: verify-config.mjs [--selftest]');
  if (args[0] === '--selftest') selftest();
  verifyConfiguration(conf, files, capability);
  verifyManifestVersionParity(
    conf.version,
    readFileSync(join(desktopDir, 'package.json'), 'utf8'),
    readFileSync(join(tauriDir, 'Cargo.toml'), 'utf8'),
  );
  verifyBundleIconBinaries();
  verifyCompanionSurface(companionSurface());
  console.log('OK — @kodera/desktop tao/wry Tauri-compatible manifest, capabilities, and icons verified; no commercial wording or billing destination.');
}
