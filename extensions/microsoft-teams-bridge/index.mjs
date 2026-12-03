import { createHmac, timingSafeEqual } from 'node:crypto';
import { readFileSync } from 'node:fs';
import {
  ExtensionSdkError,
  MANIFEST_SCHEMA_VERSION,
  createWebhookHandler,
  defineSlashCommand,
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
const TEAMS_CHANNEL_ID_PATTERN =
  /^(?:[A-Za-z0-9_.-]{1,128}|19:[A-Za-z0-9_.-]{1,80}@thread\.[a-z0-9]{2,16})$/;
const TEAMS_WORKSPACE_ID_PATTERN = /^[A-Za-z0-9_.-]{1,128}$/;

export const ALLOWED_TEAMS_HOSTS = Object.freeze(['teams.microsoft.com']);
export const MAX_REPLAY_ENTRIES = 4096;
export const FRESHNESS_WINDOW_SECONDS = 300;
const SKIPPED_HTML_BLOCKS = new Set(['script', 'style', 'iframe', 'object', 'svg', 'math']);
const BLOCK_NEWLINE_TAGS = new Set(['br', 'p', 'div', 'li', 'tr']);

export function validateTeamsBridgeManifest(input = rawManifest, options = {}) {
  if (!input || typeof input !== 'object' || Array.isArray(input)) {
    throw new ExtensionSdkError(
      'INVALID_MANIFEST',
      'Extension manifest must be a non-null JSON object.'
    );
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
    return {
      ...entry,
      name: String(entry.name ?? entry.command ?? ''),
      description: String(entry.description ?? ''),
    };
  });

  const sdkValidated = validateManifest(
    {
      ...input,
      schemaVersion,
      id: slugId,
      description:
        typeof input.description === 'string' && input.description.trim().length > 0
          ? input.description.trim()
          : `${String(input.name ?? slugId)} extension`,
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

export const extensionManifest = validateTeamsBridgeManifest(rawManifest);
export const manifest = extensionManifest;

/**
 * Single-pass O(n) HTML stripper and plain-text sanitizer with zero backtracking regexes.
 * Suppresses `<script>`, `<style>`, `<iframe>`, `<object>`, `<svg>`, `<math>` blocks (even
 * unclosed), neutralizes `<`/`>` and `&lt;`/`&gt;` to fullwidth `＜`/`＞`, and disarms `@channel`/etc.
 */
export function sanitizeTeamsMessageText(rawHtmlOrText, maxLength = 4000) {
  if (typeof rawHtmlOrText !== 'string') {
    throw new ExtensionSdkError('INVALID_PAYLOAD', 'Teams message text must be a string.');
  }
  if (rawHtmlOrText.length > 60_000) {
    throw new ExtensionSdkError('PAYLOAD_TOO_LARGE', 'Teams message text exceeds 60000 characters.');
  }
  const len = rawHtmlOrText.length;
  const out = [];
  let skipDepth = 0;
  let i = 0;

  while (i < len) {
    const ch = rawHtmlOrText[i];
    if (ch !== '<') {
      if (skipDepth === 0) out.push(ch);
      i += 1;
      continue;
    }
    const closeAngle = rawHtmlOrText.indexOf('>', i + 1);
    if (closeAngle === -1) {
      // Unclosed `<` tail: emit fullwidth `＜` for `<` and scan remaining chars without quadratic rescan.
      if (skipDepth === 0) out.push('＜');
      i += 1;
      continue;
    }
    const inside = rawHtmlOrText.slice(i + 1, closeAngle).trim();
    const isClosing = inside.startsWith('/');
    const isSelfClosing = inside.endsWith('/');
    const nameBody = isClosing ? inside.slice(1).trimStart() : inside;
    let tagEnd = 0;
    while (tagEnd < nameBody.length) {
      const c = nameBody.charCodeAt(tagEnd);
      const isAlphaNum =
        (c >= 48 && c <= 57) || (c >= 65 && c <= 90) || (c >= 97 && c <= 122);
      if (!isAlphaNum) break;
      tagEnd += 1;
    }
    const tagName = nameBody.slice(0, tagEnd).toLowerCase();
    if (SKIPPED_HTML_BLOCKS.has(tagName)) {
      if (isClosing) {
        skipDepth = Math.max(0, skipDepth - 1);
      } else if (!isSelfClosing) {
        skipDepth += 1;
      }
    } else if (skipDepth === 0 && BLOCK_NEWLINE_TAGS.has(tagName)) {
      out.push('\n');
    }
    i = closeAngle + 1;
  }

  const decoded = out
    .join('')
    .replace(/&lt;/gi, '＜')
    .replace(/&gt;/gi, '＞')
    .replace(/&quot;/gi, '"')
    .replace(/&#39;/gi, "'")
    .replace(/&amp;/gi, '&')
    .replace(/</g, '＜')
    .replace(/>/g, '＞')
    .replace(/@(room|everyone|here|channel|team)\b/gi, '＠$1')
    .trim();
  return decoded.slice(0, maxLength);
}

export function validateTeamsDeepLink(url) {
  const checked = validateEndpointUrl(url);
  const parsed = new URL(checked);
  if (!ALLOWED_TEAMS_HOSTS.includes(parsed.hostname.toLowerCase())) {
    throw new ExtensionSdkError(
      'FORBIDDEN_TEAMS_HOST',
      `Teams deep link host "${parsed.hostname}" is not in the allowed host list.`
    );
  }
  return parsed.toString();
}

export function formatTeamsBridgeCard(event) {
  if (!event || typeof event !== 'object') {
    throw new ExtensionSdkError('INVALID_PAYLOAD', 'Teams bridge event must be an object.');
  }
  if (event.isConfidentialChannel === true) {
    throw new ExtensionSdkError(
      'CONFIDENTIAL_CHANNEL_FORBIDDEN',
      'Relaying external Microsoft Teams events into a confidential channel is forbidden.'
    );
  }
  const teamId = String(event.teamId ?? '').trim();
  const channelId = String(event.channelId ?? '').trim();
  if (!TEAMS_WORKSPACE_ID_PATTERN.test(teamId) || !TEAMS_CHANNEL_ID_PATTERN.test(channelId)) {
    throw new ExtensionSdkError(
      'INVALID_EXTERNAL_IDS',
      'Invalid Microsoft Teams teamId or channelId format.'
    );
  }
  const authorName = sanitizeTeamsMessageText(String(event.authorName ?? 'Teams Member'), 120);
  const body = sanitizeTeamsMessageText(String(event.body ?? ''), 4000);
  const deepLink = event.webUrl ? validateTeamsDeepLink(String(event.webUrl)) : null;
  const header = `[Microsoft Teams · ${authorName}]`;
  const linkSuffix = deepLink ? `\nSource: ${deepLink}` : '';
  return {
    teamId,
    channelId,
    replyToId: event.replyToId ? String(event.replyToId).trim() : null,
    formattedText: `${header}\n${body}${linkSuffix}`.trim(),
  };
}

export function createTeamsReplayGuard(maxEntries = MAX_REPLAY_ENTRIES) {
  const seen = new Map();
  const pruneExpired = (nowSeconds) => {
    for (const [key, exp] of seen) {
      if (exp !== null && exp <= nowSeconds) {
        seen.delete(key);
      }
    }
  };
  return {
    claim(key, nowSeconds = Math.floor(Date.now() / 1000)) {
      pruneExpired(nowSeconds);
      if (seen.has(key)) {
        return false;
      }
      if (seen.size >= maxEntries) {
        const oldestKey = seen.keys().next().value;
        if (oldestKey !== undefined) seen.delete(oldestKey);
      }
      seen.set(key, nowSeconds + FRESHNESS_WINDOW_SECONDS + 60);
      return true;
    },
    get size() {
      return seen.size;
    },
  };
}

const defaultReplayGuard = createTeamsReplayGuard();

export function verifyTeamsWebhookSignature({
  secret,
  timestampSeconds,
  rawBody,
  signatureHeader,
  eventId,
  replayGuard = defaultReplayGuard,
  nowSeconds,
}) {
  if (typeof secret !== 'string' || secret.length < 16) {
    throw new ExtensionSdkError('INVALID_SECRET', 'Webhook signing secret must be at least 16 chars.');
  }
  const ts = Number(timestampSeconds);
  const now = Number(nowSeconds ?? Math.floor(Date.now() / 1000));
  if (!Number.isInteger(ts) || Math.abs(now - ts) > FRESHNESS_WINDOW_SECONDS) {
    throw new ExtensionSdkError('STALE_TIMESTAMP', 'Webhook timestamp outside 300s freshness window.');
  }
  if (typeof signatureHeader !== 'string' || !signatureHeader.startsWith('v1=')) {
    throw new ExtensionSdkError('INVALID_SIGNATURE', 'Expected v1=<hex> signature header.');
  }
  const providedHex = signatureHeader.slice(3);
  if (!/^[0-9a-f]{64}$/.test(providedHex)) {
    throw new ExtensionSdkError('INVALID_SIGNATURE', 'Malformed SHA-256 hex digest.');
  }
  const bodyText =
    typeof rawBody === 'string' ? rawBody : Buffer.from(rawBody).toString('utf8');
  const expectedHex = createHmac('sha256', secret).update(`${ts}.${bodyText}`).digest('hex');
  const ok = timingSafeEqual(Buffer.from(expectedHex, 'hex'), Buffer.from(providedHex, 'hex'));
  if (!ok) {
    throw new ExtensionSdkError('INVALID_SIGNATURE', 'HMAC-SHA256 verification failed.');
  }
  if (replayGuard) {
    const replayKey = eventId ? `evt:${String(eventId)}` : `sig:${ts}:${providedHex}`;
    if (!replayGuard.claim(replayKey, now)) {
      throw new ExtensionSdkError('REPLAYED_EVENT', 'Duplicate Microsoft Teams webhook event refused.');
    }
  }
  return true;
}

export const teamsSlashCommand = defineSlashCommand({
  name: 'teams-bridge',
  description: 'Share a Microsoft Teams thread summary or inspect channel coexistence status',
  handler(input) {
    const rawText =
      typeof input === 'string'
        ? input
        : `/teams-bridge ${String(input?.args ?? '')}`.trim();
    const parsed = parseCommandInvocation(rawText);
    const sub = parsed.args[0] ?? 'status';
    if (sub === 'status') {
      return {
        ephemeral: true,
        text: 'Microsoft Teams coexistence bridge reference handler ready (HMAC-SHA256 300s window, confidential channels refused).',
      };
    }
    return {
      ephemeral: true,
      text: 'Usage: /teams-bridge status',
    };
  },
});

export const slashCommand = teamsSlashCommand;

export function createExtensionWebhookHandler(config) {
  const defaultChannelId = config.defaultChannelId ?? 'chan_general';
  return createWebhookHandler({
    secret: config.secret,
    client: config.client,
    handlers: {
      'message.created': async (payload, { client }) => {
        const card = formatTeamsBridgeCard({
          teamId: payload.teamId ?? 'team_default',
          channelId: payload.teamsChannelId ?? '19:general@thread.tacv2',
          authorName: payload.authorName ?? 'Teams Member',
          body: payload.body ?? '',
          replyToId: payload.replyToId ?? null,
          webUrl: payload.webUrl ?? null,
          isConfidentialChannel: payload.isConfidentialChannel === true,
        });
        const activeClient = client ?? config.client;
        const targetChannel = String(payload.channelId ?? defaultChannelId);
        if (activeClient) {
          const delivery = await activeClient.postChannelMessage({
            channelId: targetChannel,
            text: card.formattedText,
          });
          return { posted: true, ...card, delivery };
        }
        return { posted: false, ...card };
      },
      'command.invoked': async (payload) => {
        return teamsSlashCommand.handler({
          command: 'teams-bridge',
          args: String(payload.args ?? ''),
          channelId: String(payload.channelId ?? defaultChannelId),
          actorId: String(payload.actorId ?? 'usr_member'),
        });
      },
    },
  });
}
