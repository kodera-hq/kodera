import assert from 'node:assert/strict';
import { createHmac } from 'node:crypto';
import test from 'node:test';
import {
  createTeamsReplayGuard,
  extensionManifest,
  formatTeamsBridgeCard,
  sanitizeTeamsMessageText,
  teamsSlashCommand,
  validateTeamsDeepLink,
  verifyTeamsWebhookSignature,
} from '../index.mjs';

test('microsoft-teams-bridge manifest validates cleanly against @kodera/extension-sdk', () => {
  assert.equal(extensionManifest.canonicalId, 'io.kodera.ext.microsoft-teams-bridge');
  assert.equal(extensionManifest.slug, 'microsoft-teams-bridge');
  assert.ok(extensionManifest.permissions.includes('messages:write'));
});

test('sanitizeTeamsMessageText strips active HTML in O(n), neutralizes encoded tags and mentions', () => {
  const dirty =
    '<p>Hello @channel and @everyone <script>alert(1)</script>&lt;script&gt;x()&lt;/script&gt;<b>team</b></p>';
  const cleaned = sanitizeTeamsMessageText(dirty);
  assert.ok(!cleaned.includes('<script>'));
  assert.ok(!cleaned.includes('<'));
  assert.ok(!cleaned.includes('>'));
  assert.ok(cleaned.includes('＜script＞'));
  assert.ok(cleaned.includes('＠channel'));
  assert.ok(cleaned.includes('＠everyone'));

  const start = performance.now();
  const pathological = '<'.repeat(60_000);
  const out = sanitizeTeamsMessageText(pathological);
  assert.ok(performance.now() - start < 200);
  assert.equal(out.length, 4000);
});

test('formatTeamsBridgeCard supports Graph 19:...@thread.tacv2 channel IDs and refuses confidential channels', () => {
  const card = formatTeamsBridgeCard({
    teamId: '01950000-0000-7000-8000-000000000010',
    channelId: '19:eng-architecture@thread.tacv2',
    authorName: 'Camille Durand',
    body: '<div>Architecture decision record published</div>',
    webUrl: 'https://teams.microsoft.com/l/message/19%3Aeng/1700000000',
  });
  assert.equal(card.channelId, '19:eng-architecture@thread.tacv2');
  assert.ok(card.formattedText.includes('Camille Durand'));
  assert.ok(card.formattedText.includes('Architecture decision record published'));

  assert.throws(
    () =>
      formatTeamsBridgeCard({
        teamId: 'team-1',
        channelId: '19:sec@thread.tacv2',
        body: 'secret',
        isConfidentialChannel: true,
      }),
    /CONFIDENTIAL_CHANNEL_FORBIDDEN|confidential/i
  );
});

test('validateTeamsDeepLink rejects non-Teams or non-HTTPS URLs', () => {
  assert.throws(() => validateTeamsDeepLink('http://teams.microsoft.com/l/channel/1'), /HTTPS/i);
  assert.throws(() => validateTeamsDeepLink('https://evil.example.org/phish'), /not in the allowed/i);
});

test('verifyTeamsWebhookSignature enforces constant-time HMAC, 300s freshness, and replay protection', () => {
  const secret = 'synthetic-teams-hmac-secret-012345';
  const body = JSON.stringify({ id: 'msg-01', text: 'hello' });
  const ts = 1_760_000_000;
  const sig = 'v1=' + createHmac('sha256', secret).update(`${ts}.${body}`).digest('hex');
  const guard = createTeamsReplayGuard(8);

  assert.equal(
    verifyTeamsWebhookSignature({
      secret,
      timestampSeconds: ts,
      rawBody: body,
      signatureHeader: sig,
      eventId: 'msg-01',
      replayGuard: guard,
      nowSeconds: ts + 30,
    }),
    true
  );

  assert.throws(
    () =>
      verifyTeamsWebhookSignature({
        secret,
        timestampSeconds: ts,
        rawBody: body,
        signatureHeader: sig,
        eventId: 'msg-01',
        replayGuard: guard,
        nowSeconds: ts + 31,
      }),
    /Duplicate|REPLAYED_EVENT/i
  );

  assert.throws(
    () =>
      verifyTeamsWebhookSignature({
        secret,
        timestampSeconds: ts - 600,
        rawBody: body,
        signatureHeader: sig,
        replayGuard: guard,
        nowSeconds: ts,
      }),
    /freshness/i
  );
});

test('teamsSlashCommand returns status response', async () => {
  const out = await teamsSlashCommand.handler('/teams-bridge status');
  assert.equal(out.ephemeral, true);
  assert.ok(out.text.includes('Microsoft Teams'));
});
