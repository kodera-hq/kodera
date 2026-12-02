import { createHash, createHmac, timingSafeEqual } from 'node:crypto';
import {
  closeSync,
  fsyncSync,
  lstatSync,
  mkdirSync,
  openSync,
  readdirSync,
  readFileSync,
  unlinkSync,
  writeSync,
} from 'node:fs';
import { join } from 'node:path';
import {
  DEFAULT_MAX_SKEW_SECONDS,
  ExtensionSdkError,
  MANIFEST_SCHEMA_VERSION,
  MAX_WEBHOOK_BODY_BYTES,
  MAX_WEBHOOK_REPLAY_ENTRIES,
  SIGNATURE_HEADER,
  WebhookVerificationError,
  createExtensionClient,
  createWebhookHandler,
  defineSlashCommand,
  getHeaderValue,
  parseCommandInvocation,
  validateEndpointUrl,
  validateManifest,
} from '@kodera/extension-sdk';

const rawManifest = JSON.parse(
  readFileSync(new URL('./manifest.json', import.meta.url), 'utf8')
);

const REVERSE_DNS_ID_PREFIX = 'io.kodera.ext.';
const REVERSE_DNS_ID_PATTERN = /^io\.kodera\.ext\.([a-z0-9][a-z0-9-]{1,62})$/;
const SLUG_ID_PATTERN = /^[a-z0-9][a-z0-9-]{1,62}$/;
const WORK_SIG_PATTERN = /^(?:sha256=)?([0-9a-fA-F]{64})$/;
const WORK_SIGNED_TS_PATTERN = /^t=(\d{1,12}),id=([A-Za-z0-9_-]{1,128}),v1=([0-9a-fA-F]{64})$/;
const SAFE_WORK_KEY_PATTERN = /^[A-Za-z0-9][A-Za-z0-9_#-]{0,47}$/;
const DELIVERY_ID_PATTERN = /^[A-Za-z0-9_-]{1,128}$/;
const MAX_WORK_THREADS = 1024;

export const OPENPROJECT_EVENTS = Object.freeze([
  'work_package:created',
  'work_package:updated',
]);

export const JIRA_EVENTS = Object.freeze([
  'jira:issue_created',
  'jira:issue_updated',
  'sprint_started',
  'sprint_closed',
]);

export const SUPPORTED_WORK_EVENTS = Object.freeze([
  ...OPENPROJECT_EVENTS,
  ...JIRA_EVENTS,
]);

export const WORK_SUPPORTED_SUBCOMMANDS = Object.freeze([
  'inspect',
  'sprint',
  'triage',
  'status',
]);

export const DEFAULT_ALLOWED_WORK_HOSTS = Object.freeze([
  'openproject.example.org',
  'projects.example.org',
  'jira.example.org',
  'tracker.example.com',
]);

/**
 * Validates and normalizes the `openproject` extension manifest.
 *
 * @param {Record<string, unknown>} [input]
 * @param {{ allowLocalhostHttp?: boolean }} [options]
 */
export function validateOpenprojectManifest(input = rawManifest, options = {}) {
  if (!input || typeof input !== 'object' || Array.isArray(input)) {
    throw new ExtensionSdkError('INVALID_MANIFEST', 'Extension manifest must be a non-null JSON object.');
  }

  const schemaVersion = String(input.schemaVersion ?? input.schema ?? MANIFEST_SCHEMA_VERSION);
  const rawId = typeof input.id === 'string' ? input.id.trim() : '';
  let slugId = rawId;
  let canonicalId = rawId;

  const reverseMatch = REVERSE_DNS_ID_PATTERN.exec(rawId);
  if (reverseMatch) {
    slugId = reverseMatch[1];
    canonicalId = rawId;
  } else if (SLUG_ID_PATTERN.test(rawId)) {
    slugId = rawId;
    canonicalId = `${REVERSE_DNS_ID_PREFIX}${rawId}`;
  } else {
    throw new ExtensionSdkError(
      'INVALID_MANIFEST_ID',
      `Manifest "id" must be "io.kodera.ext.<slug>" or a lowercase slug (received "${rawId}").`
    );
  }

  const rawScopes = Array.isArray(input.scopes)
    ? input.scopes
    : Array.isArray(input.permissions)
      ? input.permissions
      : [];

  const rawCommands = Array.isArray(input.commands) ? input.commands : [];
  const normalizedCommands = rawCommands.map((entry) => {
    if (!entry || typeof entry !== 'object') return entry;
    const rec = /** @type {Record<string, unknown>} */ (entry);
    return {
      ...rec,
      name: String(rec.name ?? rec.command ?? ''),
      description: String(rec.description ?? ''),
    };
  });

  const sdkValidated = validateManifest(
    {
      ...input,
      schemaVersion,
      id: slugId,
      scopes: rawScopes,
      commands: normalizedCommands,
    },
    options
  );

  return Object.freeze({
    ...sdkValidated,
    schema: schemaVersion,
    canonicalId,
    slug: slugId,
    permissions: sdkValidated.scopes,
  });
}

export const extensionManifest = validateOpenprojectManifest(rawManifest);
export const manifest = extensionManifest;

/**
 * Linear-time plain-text sanitizer without HTML-tag regular expressions.
 * Also scrubs raw email tokens so assignee privacy is preserved.
 *
 * @param {unknown} rawValue
 * @param {string} [fallback]
 * @param {number} [maxLength]
 * @returns {string}
 */
export function sanitizeWorkText(rawValue, fallback = '', maxLength = 200) {
  if (typeof rawValue !== 'string') {
    return fallback;
  }
  const bounded = rawValue.length > 16_384 ? rawValue.slice(0, 16_384) : rawValue;
  let out = '';
  let inTag = false;
  let lastSpace = true;

  for (let i = 0; i < bounded.length; i += 1) {
    const ch = bounded[i];
    const code = bounded.charCodeAt(i);
    if (ch === '<') {
      inTag = true;
      if (!lastSpace && out.length > 0) {
        out += ' ';
        lastSpace = true;
      }
      continue;
    }
    if (ch === '>') {
      inTag = false;
      continue;
    }
    if (inTag) {
      continue;
    }
    if (code < 0x20 || code === 0x7f) {
      if ((ch === '\n' || ch === '\r' || ch === '\t') && !lastSpace && out.length > 0) {
        out += ' ';
        lastSpace = true;
      }
      continue;
    }
    if (ch === '*' || ch === '_' || ch === '`' || ch === '~' || ch === '[' || ch === ']') {
      continue;
    }
    if (ch === ' ') {
      if (!lastSpace && out.length > 0) {
        out += ' ';
        lastSpace = true;
      }
      continue;
    }
    out += ch;
    lastSpace = false;
  }

  let cleaned = out.trim();
  if (cleaned.includes('@')) {
    cleaned = cleaned
      .split(' ')
      .map((tok) => (tok.includes('@') && tok.includes('.') ? '[redacted-email]' : tok))
      .join(' ');
  }
  if (cleaned.includes(':')) {
    cleaned = cleaned
      .replaceAll(/javascript\s*:/gi, 'blocked-scheme:')
      .replaceAll(/vbscript\s*:/gi, 'blocked-scheme:')
      .replaceAll(/data\s*:/gi, 'blocked-scheme:');
  }
  if (!cleaned) {
    return fallback;
  }
  if (cleaned.length > maxLength) {
    return `${cleaned.slice(0, maxLength)}…`;
  }
  return cleaned;
}

/**
 * Validates a sovereign work-tracker HTTPS link via `validateEndpointUrl` and optional host allowlist.
 *
 * @param {unknown} rawUrl
 * @param {readonly string[]} [allowedHosts]
 * @returns {string}
 */
export function validateWorkTrackerUrl(rawUrl, allowedHosts = DEFAULT_ALLOWED_WORK_HOSTS) {
  const validated = validateEndpointUrl(String(rawUrl ?? ''), { allowLocalhostHttp: false });
  if (Array.isArray(allowedHosts) && allowedHosts.length > 0) {
    const parsed = new URL(validated);
    const host = parsed.hostname.toLowerCase().replace(/\.$/, '');
    const normalizedAllowlist = allowedHosts.map((h) => h.toLowerCase().replace(/\.$/, ''));
    if (!normalizedAllowlist.includes(host)) {
      throw new ExtensionSdkError(
        'UNTRUSTED_WORK_HOST',
        `Work tracker URL host "${host}" is outside the configured allowlist.`
      );
    }
  }
  return validated;
}

/**
 * Normalizes both OpenProject HAL+JSON (`work_package:created`, `work_package:updated`) and
 * Jira (`jira:issue_created`, `jira:issue_updated`, `sprint_started`, `sprint_closed`) payloads
 * into a unified sovereign work-item timeline card structure.
 *
 * @param {string} eventName
 * @param {Record<string, unknown>} payload
 * @param {{ allowedHosts?: readonly string[] }} [options]
 */
export function normalizeSovereignWorkItem(eventName, payload, options = {}) {
  if (!SUPPORTED_WORK_EVENTS.includes(eventName)) {
    throw new ExtensionSdkError('UNSUPPORTED_WORK_EVENT', `Unsupported work event "${eventName}".`);
  }
  const allowedHosts = options.allowedHosts ?? DEFAULT_ALLOWED_WORK_HOSTS;

  // 1. OpenProject HAL+JSON work_package payloads
  if (OPENPROJECT_EVENTS.includes(eventName)) {
    const wp = /** @type {Record<string, unknown> | undefined} */ (
      typeof payload.work_package === 'object' && payload.work_package !== null && !Array.isArray(payload.work_package)
        ? payload.work_package
        : payload
    );
    const wpId = Number(wp?.id);
    if (!Number.isSafeInteger(wpId) || wpId < 1) {
      throw new ExtensionSdkError('INVALID_WORK_PACKAGE_ID', 'OpenProject work_package.id must be a positive integer.');
    }

    const embedded = /** @type {Record<string, any>} */ (
      typeof wp?._embedded === 'object' && wp._embedded !== null ? wp._embedded : {}
    );
    const links = /** @type {Record<string, any>} */ (
      typeof wp?._links === 'object' && wp._links !== null ? wp._links : {}
    );

    const projectCode = sanitizeWorkText(
      embedded.project?.identifier ?? embedded.project?.name ?? payload.project ?? 'OP',
      'OP',
      24
    ).toUpperCase();
    const itemKey = `${projectCode.replaceAll(/[^A-Z0-9-]/g, '') || 'OP'}-${wpId}`;
    const title = sanitizeWorkText(wp?.subject ?? wp?.title ?? `Work package #${wpId}`, `Work package #${wpId}`, 160);
    const statusLabel = sanitizeWorkText(
      embedded.status?.name ?? links.status?.title ?? wp?.status ?? 'Open',
      'Open',
      40
    );
    const priority = sanitizeWorkText(
      embedded.priority?.name ?? links.priority?.title ?? wp?.priority ?? 'Normal',
      'Normal',
      32
    );
    const assignee = sanitizeWorkText(
      embedded.assignee?.name ?? links.assignee?.title ?? wp?.assignee ?? 'Unassigned',
      'Unassigned',
      60
    );
    const sprintContext = sanitizeWorkText(
      embedded.version?.name ?? links.version?.title ?? wp?.version ?? 'Backlog',
      'Backlog',
      64
    );
    const rawUrl =
      wp?.htmlUrl ??
      wp?.url ??
      payload.url ??
      `https://openproject.example.org/work_packages/${wpId}`;
    const url = validateWorkTrackerUrl(rawUrl, allowedHosts);

    return Object.freeze({
      provider: 'openproject',
      event: eventName,
      isRootEvent: eventName === 'work_package:created',
      correlationKey: `openproject:${wpId}`,
      itemKey,
      title,
      statusBadge: `[${statusLabel.toUpperCase()}]`,
      status: statusLabel,
      priority,
      assignee,
      sprintContext,
      url,
    });
  }

  // 2. Jira sprint lifecycle (`sprint_started`, `sprint_closed`)
  if (eventName === 'sprint_started' || eventName === 'sprint_closed') {
    const sprint = /** @type {Record<string, unknown> | undefined} */ (
      typeof payload.sprint === 'object' && payload.sprint !== null && !Array.isArray(payload.sprint)
        ? payload.sprint
        : payload
    );
    const sprintId = Number(sprint?.id ?? 1);
    if (!Number.isSafeInteger(sprintId) || sprintId < 1) {
      throw new ExtensionSdkError('INVALID_SPRINT_ID', 'Sprint id must be a positive integer.');
    }
    const sprintName = sanitizeWorkText(sprint?.name ?? `Sprint ${sprintId}`, `Sprint ${sprintId}`, 80);
    const goal = sanitizeWorkText(sprint?.goal ?? 'Deliver committed sprint backlog', 'Deliver committed sprint backlog', 160);
    const statusLabel = eventName === 'sprint_started' ? 'Sprint Active' : 'Sprint Closed';
    const rawUrl =
      sprint?.url ??
      payload.url ??
      `https://jira.example.org/secure/RapidBoard.jspa?sprint=${sprintId}`;
    const url = validateWorkTrackerUrl(rawUrl, allowedHosts);

    return Object.freeze({
      provider: 'jira',
      event: eventName,
      isRootEvent: eventName === 'sprint_started',
      correlationKey: `jira:sprint:${sprintId}`,
      itemKey: `SPRINT-${sprintId}`,
      title: `${sprintName} — ${goal}`,
      statusBadge: `[${statusLabel.toUpperCase()}]`,
      status: statusLabel,
      priority: 'Normal',
      assignee: sanitizeWorkText(payload.user?.displayName ?? 'Scrum Lead', 'Scrum Lead', 60),
      sprintContext: sprintName,
      url,
    });
  }

  // 3. Jira issue lifecycle (`jira:issue_created`, `jira:issue_updated`)
  const issue = /** @type {Record<string, any> | undefined} */ (
    typeof payload.issue === 'object' && payload.issue !== null && !Array.isArray(payload.issue)
      ? payload.issue
      : undefined
  );
  if (!issue) {
    throw new ExtensionSdkError('INVALID_JIRA_ISSUE', 'Missing Jira issue object in payload.');
  }
  const rawKey = String(issue.key ?? '').trim();
  if (!SAFE_WORK_KEY_PATTERN.test(rawKey)) {
    throw new ExtensionSdkError('INVALID_JIRA_KEY', `Invalid Jira issue key "${rawKey}".`);
  }
  const fields = /** @type {Record<string, any>} */ (
    typeof issue.fields === 'object' && issue.fields !== null ? issue.fields : {}
  );
  const title = sanitizeWorkText(fields.summary ?? `Issue ${rawKey}`, `Issue ${rawKey}`, 160);
  const statusLabel = sanitizeWorkText(fields.status?.name ?? 'To Do', 'To Do', 40);
  const priority = sanitizeWorkText(fields.priority?.name ?? 'Medium', 'Medium', 32);
  const assignee = sanitizeWorkText(fields.assignee?.displayName ?? 'Unassigned', 'Unassigned', 60);
  const sprintObj = Array.isArray(fields.closedSprints) && fields.closedSprints.length > 0
    ? fields.closedSprints[fields.closedSprints.length - 1]
    : fields.sprint;
  const sprintContext = sanitizeWorkText(
    sprintObj?.name ?? fields.fixVersions?.[0]?.name ?? 'Backlog',
    'Backlog',
    64
  );
  const rawUrl =
    issue.browseUrl ??
    payload.browseUrl ??
    `https://jira.example.org/browse/${encodeURIComponent(rawKey)}`;
  const url = validateWorkTrackerUrl(rawUrl, allowedHosts);

  return Object.freeze({
    provider: 'jira',
    event: eventName,
    isRootEvent: eventName === 'jira:issue_created',
    correlationKey: `jira:issue:${rawKey}`,
    itemKey: rawKey,
    title,
    statusBadge: `[${statusLabel.toUpperCase()}]`,
    status: statusLabel,
    priority,
    assignee,
    sprintContext,
    url,
  });
}

/**
 * Computes an OpenProject / Jira `sha256=<hex>` HMAC-SHA256 webhook signature over exact raw UTF-8 bytes.
 *
 * @param {string} secret
 * @param {string | Uint8Array} rawBody
 * @returns {string}
 */
export function signWorkWebhookPayload(secret, rawBody, options) {
  if (typeof secret !== 'string' || secret.length < 16) {
    throw new WebhookVerificationError('INVALID_SECRET', 'Work tracker webhook secret must be at least 16 characters.');
  }
  const bodyBuf = typeof rawBody === 'string' ? Buffer.from(rawBody, 'utf8') : Buffer.from(rawBody);
  if (options && options.timestamp !== undefined) {
    const ts = Number(options.timestamp);
    const eventId = String(options.eventId ?? '');
    if (!Number.isSafeInteger(ts) || ts <= 0) {
      throw new WebhookVerificationError('INVALID_TIMESTAMP', 'Signed work webhook timestamp must be a positive integer.');
    }
    if (!DELIVERY_ID_PATTERN.test(eventId)) {
      throw new WebhookVerificationError('INVALID_DELIVERY_ID', 'Signed work webhook eventId must match DELIVERY_ID_PATTERN.');
    }
    const prefix = Buffer.from(`${ts}.${eventId}.`, 'utf8');
    const mac = createHmac('sha256', secret).update(prefix).update(bodyBuf).digest('hex');
    return `t=${ts},id=${eventId},v1=${mac}`;
  }
  return `sha256=${createHmac('sha256', secret).update(bodyBuf).digest('hex')}`;
}

export const DEFAULT_TIMELESS_REPLAY_RETENTION_SECONDS = 30 * 24 * 60 * 60;
const DURABLE_STORE_BRAND = Symbol('kodera.durableReplayStore');

function replayExpired(rec, nowSec) {
  const expiresAt = typeof rec === 'number' ? null : rec?.expiresAt ?? null;
  return expiresAt !== null && nowSec !== null && nowSec > expiresAt;
}

function reclaimTimelessReplayCapacity(store, nowSec, timelessRetentionSeconds, options) {
  const { maxEntries = Infinity, excludeKeys = [] } = options;
  const excess = store.size - maxEntries;
  if (excess <= 0 || !Number.isFinite(nowSec)) return;
  const excluded = new Set(excludeKeys);
  const aged = Array.from(store.entries())
    .filter(([key, rec]) => !excluded.has(key) && rec?.expiresAt === null &&
      rec.recordedAt > 0 && nowSec - rec.recordedAt > timelessRetentionSeconds)
    .sort(([, a], [, b]) => a.recordedAt - b.recordedAt);
  for (const [key] of aged.slice(0, excess)) {
    store.delete(key);
  }
}

function createEphemeralReplayMapStore(backingMap, timelessRetentionSeconds) {
  return {
    get durable() {
      return false;
    },
    get size() {
      return backingMap.size;
    },
    has(key, nowSec = null) {
      const rec = backingMap.get(String(key));
      if (!rec) return false;
      if (replayExpired(rec, nowSec)) {
        backingMap.delete(String(key));
        return false;
      }
      return true;
    },
    get(key) {
      return backingMap.get(String(key));
    },
    set(key, value) {
      backingMap.set(String(key), {
        recordedAt: Number(value?.recordedAt ?? 0),
        expiresAt:
          value?.expiresAt === null || value?.expiresAt === undefined
            ? null
            : Number(value.expiresAt),
      });
      return this;
    },
    claim(key, value, nowSec) {
      if (this.has(key, nowSec)) {
        return false;
      }
      this.set(key, value);
      return true;
    },
    delete(key) {
      return backingMap.delete(String(key));
    },
    prune(nowSec, options = {}) {
      for (const [k, rec] of Array.from(backingMap.entries())) {
        if (replayExpired(rec, nowSec)) {
          backingMap.delete(k);
        }
      }
      reclaimTimelessReplayCapacity(this, nowSec, timelessRetentionSeconds, options);
    },
    *entries() {
      yield* backingMap.entries();
    },
  };
}

/**
 * Creates a multi-writer atomic directory-backed durable replay deduplication store.
 *
 * @param {string | Map<string, { recordedAt: number, expiresAt: number | null }> | undefined} [backing]
 * @param {{ scopeNamespace?: string, allowEphemeral?: boolean, timelessRetentionSeconds?: number }} [options]
 */
export function createDurableReplayStore(backing, options = {}) {
  const timelessRetentionSeconds = options.timelessRetentionSeconds === undefined
    ? DEFAULT_TIMELESS_REPLAY_RETENTION_SECONDS
    : options.timelessRetentionSeconds;
  if (!Number.isInteger(timelessRetentionSeconds) || timelessRetentionSeconds <= 0) {
    throw new RangeError('timelessRetentionSeconds must be a positive integer.');
  }
  if (backing instanceof Map) {
    return createEphemeralReplayMapStore(backing, timelessRetentionSeconds);
  }
  if (
    backing &&
    typeof backing === 'object' &&
    typeof backing.has === 'function' &&
    typeof backing.set === 'function'
  ) {
    if (backing[DURABLE_STORE_BRAND] === true) {
      return backing;
    }
    return {
      get durable() {
        return Boolean(backing[DURABLE_STORE_BRAND]);
      },
      get size() {
        return typeof backing.size === 'number' ? backing.size : 0;
      },
      has: (...args) => backing.has(...args),
      get: (...args) => (typeof backing.get === 'function' ? backing.get(...args) : undefined),
      set: (...args) => backing.set(...args),
      claim:
        typeof backing.claim === 'function'
          ? (...args) => backing.claim(...args)
          : undefined,
      delete: (...args) => (typeof backing.delete === 'function' ? backing.delete(...args) : false),
      prune:
        typeof backing.prune === 'function'
          ? (...args) => backing.prune(...args)
          : undefined,
      entries:
        typeof backing.entries === 'function'
          ? (...args) => backing.entries(...args)
          : function* empty() {},
    };
  }

  let dirPath;
  if (typeof backing === 'string' && backing.trim()) {
    const raw = backing.trim();
    dirPath = raw.endsWith('.json') ? `${raw}.entries` : raw;
  } else if (
    typeof process.env.KODERA_WEBHOOK_REPLAY_DIR === 'string' &&
    process.env.KODERA_WEBHOOK_REPLAY_DIR.trim()
  ) {
    dirPath = join(
      process.env.KODERA_WEBHOOK_REPLAY_DIR.trim(),
      'openproject',
      options.scopeNamespace ?? 'default'
    );
  } else if (options.allowEphemeral === true) {
    return createEphemeralReplayMapStore(new Map(), timelessRetentionSeconds);
  } else {
    throw new WebhookVerificationError(
      'REPLAY_STORE_NOT_DURABLE',
      'Durable work-tracker webhook replay store requires replayStoreDir, replayStorePath, or KODERA_WEBHOOK_REPLAY_DIR.'
    );
  }

  mkdirSync(dirPath, { recursive: true, mode: 0o700 });
  const dirStat = lstatSync(dirPath);
  if (!dirStat.isDirectory() || dirStat.isSymbolicLink()) {
    throw new WebhookVerificationError(
      'REPLAY_STORE_UNSAFE',
      'Replay store path must be a non-symlink directory.'
    );
  }

  const entryFile = (key) =>
    join(dirPath, `${createHash('sha256').update(String(key)).digest('hex')}.json`);

  const readRecord = (filePath) => {
    try {
      const parsed = JSON.parse(readFileSync(filePath, 'utf8'));
      if (!parsed || typeof parsed !== 'object') return null;
      return {
        key: String(parsed.key ?? ''),
        recordedAt: Number(parsed.recordedAt ?? 0),
        expiresAt:
          parsed.expiresAt === null || parsed.expiresAt === undefined
            ? null
            : Number(parsed.expiresAt),
      };
    } catch {
      return null;
    }
  };

  const listFiles = () => {
    try {
      return readdirSync(dirPath).filter((name) => name.endsWith('.json'));
    } catch {
      return [];
    }
  };

  const tryCreateExclusive = (key, value) => {
    const filePath = entryFile(key);
    const payload = Buffer.from(
      JSON.stringify({
        key: String(key),
        recordedAt: Number(value?.recordedAt ?? 0),
        expiresAt:
          value?.expiresAt === null || value?.expiresAt === undefined
            ? null
            : Number(value.expiresAt),
      }),
      'utf8'
    );
    let fd;
    try {
      fd = openSync(filePath, 'wx', 0o600);
    } catch (err) {
      if (err && /** @type {NodeJS.ErrnoException} */ (err).code === 'EEXIST') {
        return false;
      }
      throw err;
    }
    try {
      writeSync(fd, payload, 0, payload.length, 0);
      fsyncSync(fd);
    } finally {
      closeSync(fd);
    }
    return true;
  };

  return {
    [DURABLE_STORE_BRAND]: true,
    get durable() {
      return true;
    },
    dirPath,
    get size() {
      return listFiles().length;
    },
    has(key, nowSec = null) {
      const rec = readRecord(entryFile(key));
      if (!rec) return false;
      if (replayExpired(rec, nowSec)) {
        try {
          unlinkSync(entryFile(key));
        } catch {
          // Ignore concurrent unlink.
        }
        return false;
      }
      return true;
    },
    get(key) {
      const rec = readRecord(entryFile(key));
      return rec ? { recordedAt: rec.recordedAt, expiresAt: rec.expiresAt } : undefined;
    },
    set(key, value) {
      const filePath = entryFile(key);
      if (!tryCreateExclusive(key, value)) {
        try {
          unlinkSync(filePath);
        } catch {
          // Ignore concurrent unlink.
        }
        tryCreateExclusive(key, value);
      }
      return this;
    },
    claim(key, value, nowSec) {
      if (tryCreateExclusive(key, value)) {
        return true;
      }
      const filePath = entryFile(key);
      const existing = readRecord(filePath);
      if (existing && replayExpired(existing, nowSec)) {
        try {
          unlinkSync(filePath);
        } catch {
          // Ignore concurrent unlink.
        }
        return tryCreateExclusive(key, value);
      }
      return false;
    },
    delete(key) {
      try {
        unlinkSync(entryFile(key));
        return true;
      } catch {
        return false;
      }
    },
    prune(nowSec, options = {}) {
      for (const name of listFiles()) {
        const full = join(dirPath, name);
        const rec = readRecord(full);
        if (rec && replayExpired(rec, nowSec)) {
          try {
            unlinkSync(full);
          } catch {
            // Ignore concurrent unlink.
          }
        }
      }
      reclaimTimelessReplayCapacity(this, nowSec, timelessRetentionSeconds, options);
    },
    *entries() {
      for (const name of listFiles()) {
        const rec = readRecord(join(dirPath, name));
        if (rec) {
          yield [rec.key, { recordedAt: rec.recordedAt, expiresAt: rec.expiresAt }];
        }
      }
    },
  };
}

/**
 * Verifies a native OpenProject (`X-OpenProject-Signature`) or Jira (`X-Hub-Signature-256`)
 * HMAC-SHA256 signature (including timestamp + eventId controlled envelopes) in constant time.
 *
 * @param {{
 *   secret: string,
 *   rawBody: string | Uint8Array,
 *   signatureHeader: string | undefined,
 *   nowUnixSeconds?: number,
 *   maxSkewSeconds?: number,
 *   requireTimestamp?: boolean,
 * }} params
 */
export function verifyWorkWebhookSignature({
  secret,
  rawBody,
  signatureHeader,
  nowUnixSeconds,
  maxSkewSeconds = DEFAULT_MAX_SKEW_SECONDS,
  requireTimestamp = false,
}) {
  if (typeof secret !== 'string' || secret.length < 16) {
    throw new WebhookVerificationError('INVALID_SECRET', 'Work tracker webhook secret must be at least 16 characters.');
  }
  if (typeof rawBody !== 'string' && !(rawBody instanceof Uint8Array)) {
    throw new WebhookVerificationError('INVALID_BODY', 'Webhook rawBody must be a string or Uint8Array.');
  }
  const bodyBuf = typeof rawBody === 'string' ? Buffer.from(rawBody, 'utf8') : Buffer.from(rawBody);
  if (bodyBuf.byteLength === 0 || bodyBuf.byteLength > MAX_WEBHOOK_BODY_BYTES) {
    throw new WebhookVerificationError('BODY_TOO_LARGE', 'Work tracker webhook body is empty or exceeds the byte limit.');
  }

  const trimmedHeader = typeof signatureHeader === 'string' ? signatureHeader.trim() : '';
  const tsMatch = WORK_SIGNED_TS_PATTERN.exec(trimmedHeader);
  let actualBuf;
  let signedTimestamp = null;
  let signedEventId = null;

  if (tsMatch) {
    signedTimestamp = Number(tsMatch[1]);
    signedEventId = tsMatch[2];
    const prefix = Buffer.from(`${signedTimestamp}.${signedEventId}.`, 'utf8');
    const expectedBuf = createHmac('sha256', secret).update(prefix).update(bodyBuf).digest();
    actualBuf = Buffer.from(tsMatch[3], 'hex');
    if (expectedBuf.length !== actualBuf.length || !timingSafeEqual(expectedBuf, actualBuf)) {
      throw new WebhookVerificationError('SIGNATURE_MISMATCH', 'Work tracker HMAC-SHA256 signature verification failed.');
    }
    const nowSec = nowUnixSeconds ?? Math.floor(Date.now() / 1000);
    if (!Number.isSafeInteger(signedTimestamp) || Math.abs(nowSec - signedTimestamp) > maxSkewSeconds) {
      throw new WebhookVerificationError('TIMESTAMP_OUT_OF_RANGE', 'Work tracker webhook timestamp outside allowed replay window.');
    }
  } else {
    if (requireTimestamp) {
      throw new WebhookVerificationError('MISSING_TIMESTAMP', 'Controlled work webhook requires a signed timestamp envelope.');
    }
    const sigMatch = WORK_SIG_PATTERN.exec(trimmedHeader);
    if (!sigMatch) {
      throw new WebhookVerificationError('MISSING_SIGNATURE', 'Missing or malformed work tracker HMAC-SHA256 signature.');
    }
    const expectedBuf = createHmac('sha256', secret).update(bodyBuf).digest();
    actualBuf = Buffer.from(sigMatch[1], 'hex');
    if (expectedBuf.length !== actualBuf.length || !timingSafeEqual(expectedBuf, actualBuf)) {
      throw new WebhookVerificationError('SIGNATURE_MISMATCH', 'Work tracker HMAC-SHA256 signature verification failed.');
    }
  }

  let payload;
  try {
    payload = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bodyBuf));
  } catch {
    throw new WebhookVerificationError('INVALID_JSON', 'Work tracker webhook body is not valid UTF-8 JSON.');
  }
  if (!payload || typeof payload !== 'object' || Array.isArray(payload)) {
    throw new WebhookVerificationError('INVALID_JSON_OBJECT', 'Work tracker webhook payload must be a JSON object.');
  }

  const eventName = String(payload.action ?? payload.webhookEvent ?? payload.type ?? payload.event ?? '').trim();
  if (!SUPPORTED_WORK_EVENTS.includes(eventName)) {
    throw new WebhookVerificationError(
      'INVALID_EVENT',
      `Unsupported work tracker event "${eventName}"; expected one of: ${SUPPORTED_WORK_EVENTS.join(', ')}.`
    );
  }

  const eventId = signedEventId
    ? `work:id:${signedEventId}`
    : `work:body:${eventName}:${createHash('sha256').update(bodyBuf).digest('hex')}`;

  return {
    event: eventName,
    payload: /** @type {Record<string, unknown>} */ (payload),
    signature: signedTimestamp !== null ? `v1=${actualBuf.toString('hex')}` : `sha256=${actualBuf.toString('hex')}`,
    signedTimestamp,
    eventId,
  };
}

/**
 * Executes the `/work` slash command (`inspect`, `sprint`, `triage`, `status`).
 *
 * @param {{
 *   rawCommand?: string,
 *   args?: string,
 *   channelId?: string,
 *   actorId?: string,
 * }} input
 */
export function handleWorkCommand(input) {
  const channelId = typeof input.channelId === 'string' && input.channelId.trim()
    ? input.channelId.trim()
    : 'chan_project';
  const actorId = typeof input.actorId === 'string' && input.actorId.trim()
    ? input.actorId.trim()
    : 'usr_pm';
  const rawLine =
    typeof input.rawCommand === 'string' && input.rawCommand.trim().startsWith('/')
      ? input.rawCommand.trim()
      : `/work ${String(input.args ?? '').trim()}`.trim();

  const parsed = parseCommandInvocation(rawLine);
  const subcommand = parsed.subcommand ? parsed.subcommand.toLowerCase() : 'status';
  if (!WORK_SUPPORTED_SUBCOMMANDS.includes(subcommand)) {
    throw new ExtensionSdkError(
      'UNSUPPORTED_WORK_SUBCOMMAND',
      `Unsupported /work subcommand "${subcommand}"; expected: ${WORK_SUPPORTED_SUBCOMMANDS.join(', ')}.`
    );
  }

  if (subcommand === 'inspect') {
    const rawKey = String(parsed.flags.key ?? parsed.args[0] ?? 'OP-101').trim();
    if (!SAFE_WORK_KEY_PATTERN.test(rawKey)) {
      throw new ExtensionSdkError('INVALID_WORK_KEY', `Invalid work item key "${rawKey}".`);
    }
    return {
      text: `[Sovereign Work] Inspecting item **${rawKey}** in <#${channelId}> for <@${actorId}>.`,
      ephemeral: true,
      subcommand: 'inspect',
      itemKey: rawKey,
    };
  }

  if (subcommand === 'sprint') {
    const sprintName = sanitizeWorkText(parsed.flags.name ?? parsed.args[0] ?? 'Sprint 14', 'Sprint 14', 64);
    return {
      text: `[Sprint Timeline] Active sprint **${sprintName}** summary requested in <#${channelId}> by <@${actorId}>.`,
      ephemeral: true,
      subcommand: 'sprint',
      sprintName,
    };
  }

  if (subcommand === 'triage') {
    const rawKey = String(parsed.flags.key ?? parsed.args[0] ?? 'OP-101').trim();
    if (!SAFE_WORK_KEY_PATTERN.test(rawKey)) {
      throw new ExtensionSdkError('INVALID_WORK_KEY', `Invalid work item key "${rawKey}".`);
    }
    const status = sanitizeWorkText(parsed.flags.status ?? 'In Progress', 'In Progress', 40);
    return {
      text: `[Work Triage] **${rawKey}** marked \`${status}\` in <#${channelId}> by <@${actorId}>.`,
      ephemeral: false,
      subcommand: 'triage',
      itemKey: rawKey,
      status,
    };
  }

  return {
    text: `[OpenProject & Jira] Unified work timeline bridge ready in <#${channelId}> — subcommands: \`inspect\`, \`sprint\`, \`triage\`, \`status\`.`,
    ephemeral: true,
    subcommand: 'status',
  };
}

export const workCommand = defineSlashCommand({
  name: '/work',
  description: 'Inspect OpenProject work packages, Jira issues, or active sprint timelines',
  scopes: ['messages:write', 'commands:register'],
  handler: ({ args, channelId, actorId }) => handleWorkCommand({ args, channelId, actorId }),
});

export const slashCommand = workCommand;

/**
 * Formats and dispatches normalized OpenProject or Jira events to Kodera channels and item threads.
 *
 * @param {string} eventName
 * @param {Record<string, unknown>} payload
 * @param {{
 *   defaultChannelId: string,
 *   allowedHosts: readonly string[],
 *   workThreads: Map<string, string>,
 *   client?: ReturnType<typeof createExtensionClient>,
 * }} state
 */
async function processWorkEvent(eventName, payload, state) {
  const { defaultChannelId, allowedHosts, workThreads, client } = state;
  const item = normalizeSovereignWorkItem(eventName, payload, { allowedHosts });
  const channelId = String(payload.channelId ?? defaultChannelId);
  const providerTag = item.provider === 'openproject' ? 'OpenProject' : 'Jira';

  const text =
    `${item.statusBadge} **${item.itemKey}** (${providerTag}) ${item.title}\n` +
    `Assignee: **${item.assignee}** · Priority: \`${item.priority}\` · Sprint/Version: \`${item.sprintContext}\`\n` +
    `${item.url}`;

  const idempotencyKey = `work:${item.provider}:${item.event}:${item.itemKey}:${item.status}`;
  const blocks = [
    {
      type: 'sovereign_work_item_card',
      provider: item.provider,
      event: item.event,
      itemKey: item.itemKey,
      title: item.title,
      statusBadge: item.statusBadge,
      status: item.status,
      priority: item.priority,
      assignee: item.assignee,
      sprintContext: item.sprintContext,
      url: item.url,
    },
  ];

  const rememberThread = (key, threadId) => {
    if (workThreads.size >= MAX_WORK_THREADS && !workThreads.has(key)) {
      const oldest = workThreads.keys().next().value;
      if (oldest !== undefined) workThreads.delete(oldest);
    }
    workThreads.set(key, threadId);
  };

  if (client) {
    const existingThread = workThreads.get(item.correlationKey);
    if (existingThread && !item.isRootEvent) {
      const delivery = await client.postThreadReply({
        channelId,
        threadRootId: existingThread,
        text,
        blocks,
        idempotencyKey,
      });
      return { posted: true, threaded: true, item, idempotencyKey, delivery };
    }

    const delivery = await client.postChannelMessage({ channelId, text, blocks, idempotencyKey });
    if (typeof delivery.id === 'string') {
      rememberThread(item.correlationKey, delivery.id);
    }
    return { posted: true, threaded: false, item, idempotencyKey, delivery };
  }

  return { posted: false, item, idempotencyKey, text, blocks };
}

/**
 * Creates a webhook handler supporting canonical Kodera `x-kodera-signature-256` envelopes
 * and native OpenProject (`X-OpenProject-Signature`) / Jira (`X-Hub-Signature-256`) webhooks.
 *
 * @param {{
 *   secret: string,
 *   workSecret?: string,
 *   defaultChannelId?: string,
 *   allowedHosts?: readonly string[],
 *   maxSkewSeconds?: number,
 *   maxReplayEntries?: number,
 *   client?: ReturnType<typeof createExtensionClient>,
 * }} config
 */
export function createOpenprojectWebhookHandler(config) {
  if (!config || typeof config.secret !== 'string' || config.secret.length < 16) {
    throw new WebhookVerificationError('INVALID_SECRET', 'Webhook handler requires a secret of at least 16 characters.');
  }

  const workSecret = config.workSecret ?? config.secret;
  const defaultChannelId = config.defaultChannelId ?? 'chan_project';
  const allowedHosts = config.allowedHosts ?? DEFAULT_ALLOWED_WORK_HOSTS;
  const maxSkewSeconds = config.maxSkewSeconds ?? DEFAULT_MAX_SKEW_SECONDS;
  const maxReplayEntries = config.maxReplayEntries ?? MAX_WEBHOOK_REPLAY_ENTRIES;
  const requireSignedTimestamp = Boolean(config.requireSignedTimestamp);

  /** @type {Map<string, string>} */
  const workThreads = new Map();
  const scopeNamespace = createHmac('sha256', workSecret)
    .update(`openproject:${defaultChannelId}`)
    .digest('hex')
    .slice(0, 32);
  const nativeReplayStore = createDurableReplayStore(
    config.replayStore ?? config.replayStoreDir ?? config.replayStorePath,
    { scopeNamespace, allowEphemeral: true, timelessRetentionSeconds: config.timelessRetentionSeconds }
  );
  if (
    process.env.NODE_ENV === 'production' &&
    !nativeReplayStore.durable &&
    config.allowEphemeralReplayStore !== true
  ) {
    throw new WebhookVerificationError(
      'REPLAY_STORE_NOT_DURABLE',
      'Production work-tracker webhook handler requires replayStoreDir, replayStorePath, or KODERA_WEBHOOK_REPLAY_DIR.'
    );
  }

  const pruneNativeReplay = (nowSec, options) => {
    if (typeof nativeReplayStore.prune === 'function') {
      nativeReplayStore.prune(nowSec, options);
      return;
    }
    for (const [key, entry] of Array.from(nativeReplayStore.entries())) {
      const expiresAt = typeof entry === 'number' ? null : entry?.expiresAt ?? null;
      if (expiresAt !== null && nowSec > expiresAt) {
        nativeReplayStore.delete(key);
      }
    }
  };

  const stateBase = {
    defaultChannelId,
    allowedHosts,
    workThreads,
  };

  const koderaHandler = createWebhookHandler({
    secret: config.secret,
    maxSkewSeconds,
    maxReplayEntries,
    client: config.client,
    handlers: {
      'work_package:created': (payload, { client }) =>
        processWorkEvent('work_package:created', payload, { ...stateBase, client }),
      'work_package:updated': (payload, { client }) =>
        processWorkEvent('work_package:updated', payload, { ...stateBase, client }),
      'jira:issue_created': (payload, { client }) =>
        processWorkEvent('jira:issue_created', payload, { ...stateBase, client }),
      'jira:issue_updated': (payload, { client }) =>
        processWorkEvent('jira:issue_updated', payload, { ...stateBase, client }),
      sprint_started: (payload, { client }) =>
        processWorkEvent('sprint_started', payload, { ...stateBase, client }),
      sprint_closed: (payload, { client }) =>
        processWorkEvent('sprint_closed', payload, { ...stateBase, client }),
      'command.invoked': async (payload) =>
        workCommand.handler({
          command: 'work',
          args: String(payload.args ?? ''),
          channelId: String(payload.channelId ?? defaultChannelId),
          actorId: String(payload.actorId ?? 'usr_pm'),
        }),
    },
  });

  return async function handleIncomingWorkWebhook(req) {
    const koderaSig = getHeaderValue(req.headers, SIGNATURE_HEADER);
    const nativeSig =
      getHeaderValue(req.headers, 'x-openproject-signature') ??
      getHeaderValue(req.headers, 'x-hub-signature-256');

    if (koderaSig !== undefined || nativeSig === undefined) {
      return koderaHandler(req);
    }

    const nowSec = req.nowUnixSeconds ?? req.nowSeconds ?? Math.floor(Date.now() / 1000);
    const deliveryId =
      getHeaderValue(req.headers, 'x-openproject-delivery') ??
      getHeaderValue(req.headers, 'x-atlassian-webhook-identifier') ??
      getHeaderValue(req.headers, 'x-request-id');

    if (deliveryId !== undefined && !DELIVERY_ID_PATTERN.test(deliveryId)) {
      throw new WebhookVerificationError('INVALID_DELIVERY_ID', 'Work tracker delivery identifier must be bounded ASCII.');
    }

    const { event, payload, signature, signedTimestamp, eventId } = verifyWorkWebhookSignature({
      secret: workSecret,
      rawBody: req.rawBody,
      signatureHeader: nativeSig,
      nowUnixSeconds: nowSec,
      maxSkewSeconds,
      requireTimestamp: requireSignedTimestamp,
    });

    const expiresAt = signedTimestamp !== null ? signedTimestamp + maxSkewSeconds : null;
    if (expiresAt === null && !nativeReplayStore.durable && config.allowEphemeralReplayStore !== true) {
      throw new WebhookVerificationError(
        'REPLAY_STORE_NOT_DURABLE',
        'Timeless work-tracker webhook signatures require replayStoreDir, replayStorePath, or KODERA_WEBHOOK_REPLAY_DIR.'
      );
    }

    const keysToClaim = [`sig:${signature}`, `evt:${eventId}`];
    if (deliveryId !== undefined) {
      keysToClaim.push(`deliv:${deliveryId}`);
    }
    if (keysToClaim.some((key) => nativeReplayStore.has(key, nowSec))) {
      throw new WebhookVerificationError('REPLAY_DETECTED', 'Duplicate work tracker webhook delivery rejected.');
    }
    const capacityLimit = maxReplayEntries * 3;
    if (nativeReplayStore.size + keysToClaim.length > capacityLimit) {
      pruneNativeReplay(nowSec, {
        maxEntries: capacityLimit - keysToClaim.length,
        excludeKeys: keysToClaim,
      });
    }
    if (nativeReplayStore.size + keysToClaim.length > capacityLimit) {
      throw new WebhookVerificationError('REPLAY_CAPACITY_EXCEEDED', 'Work tracker replay cache is full.');
    }
    const record = { recordedAt: nowSec, expiresAt };
    const claimed = [];
    for (const key of keysToClaim) {
      const ok =
        typeof nativeReplayStore.claim === 'function'
          ? nativeReplayStore.claim(key, record, nowSec)
          : !nativeReplayStore.has(key) && Boolean(nativeReplayStore.set(key, record));
      if (!ok) {
        for (const prior of claimed) {
          nativeReplayStore.delete(prior);
        }
        throw new WebhookVerificationError('REPLAY_DETECTED', 'Duplicate work tracker webhook delivery rejected.');
      }
      claimed.push(key);
    }

    const activeClient = req.client ?? config.client;
    const result = await processWorkEvent(event, payload, { ...stateBase, client: activeClient });
    return {
      ok: true,
      status: 200,
      event,
      deliveryId,
      result,
    };
  };
}

export const createExtensionWebhookHandler = createOpenprojectWebhookHandler;

export default {
  manifest,
  extensionManifest,
  slashCommand,
  workCommand,
  handleWorkCommand,
  normalizeSovereignWorkItem,
  validateWorkTrackerUrl,
  signWorkWebhookPayload,
  verifyWorkWebhookSignature,
  createOpenprojectWebhookHandler,
  createExtensionWebhookHandler,
};
