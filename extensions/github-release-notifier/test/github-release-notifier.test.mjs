import test from 'node:test';
import assert from 'node:assert/strict';
import { performance } from 'node:perf_hooks';
import {
  ExtensionSdkError,
  WebhookVerificationError,
  createExtensionTestHarness,
} from '@kodera/extension-sdk';
import {
  createReleaseNotifierWebhookHandler,
  extensionManifest,
  sanitizeReleaseNotes,
  validateReleaseTag,
} from '../src/index.mjs';

const SECRET = 'whsec_github_release_notifier_0123456789';

test('github-release-notifier manifest validates cleanly against kodera.extension.v1', () => {
  assert.equal(extensionManifest.id, 'github-release-notifier');
  assert.ok(extensionManifest.scopes.includes('messages:write'));
  assert.ok(extensionManifest.events.includes('release.published'));
});

test('publishes structured release card with sanitized markdown and deterministic idempotency key', async () => {
  const handler = createReleaseNotifierWebhookHandler({
    secret: SECRET,
    defaultChannelId: 'chan_releases',
  });
  const harness = createExtensionTestHarness({
    secret: SECRET,
    handler,
    nowSeconds: 1_762_520_200,
  });

  await harness.sendWebhook({
    event: 'release.published',
    deliveryId: 'gh_deliv_101',
    payload: {
      repository: 'kodera-hq/kodera',
      tag: '1.4.2',
      author: 'zxxma',
      htmlUrl: 'https://github.com/kodera-hq/kodera/releases/tag/v1.4.2',
      body: '### Security Fixes\n<script>alert("xss")</script>\n- Upgraded TLS pinning\n- [Exploit](javascript:alert(1))',
    },
  });

  assert.equal(harness.recordedCalls.length, 1);
  const call = harness.recordedCalls[0];
  assert.equal(call.idempotencyKey, 'release:kodera-hq/kodera:v1.4.2');
  assert.equal(call.path, '/api/v1/extensions/channels/chan_releases/messages');
  assert.ok(!String(call.body.text).includes('<script>'));
  assert.ok(!String(call.body.text).includes('javascript:alert'));
  assert.ok(String(call.body.text).includes('kodera-hq/kodera v1.4.2'));
});

test('publishes CI workflow failure alert and rejects SSRF or invalid tags', async () => {
  const handler = createReleaseNotifierWebhookHandler({
    secret: SECRET,
    defaultChannelId: 'chan_ci_alerts',
  });
  const harness = createExtensionTestHarness({
    secret: SECRET,
    handler,
    nowSeconds: 1_762_520_300,
  });

  await harness.sendWebhook({
    event: 'ci.workflow_failed',
    deliveryId: 'gh_deliv_202',
    payload: {
      repository: 'kodera-hq/kodera',
      workflow: 'ci-security',
      branch: 'main',
      runId: '998877',
      runUrl: 'https://github.com/kodera-hq/kodera/actions/runs/998877',
      failureSummary: 'Cargo audit reported 1 advisory in transitive crate.',
    },
  });

  assert.equal(harness.recordedCalls.length, 1);
  assert.equal(harness.recordedCalls[0].idempotencyKey, 'ci-failure:kodera-hq/kodera:998877');

  // Reject non-SemVer tag
  await assert.rejects(
    () =>
      harness.sendWebhook({
        event: 'release.published',
        deliveryId: 'gh_deliv_bad_tag',
        payload: {
          repository: 'kodera-hq/kodera',
          tag: 'latest-branch-snapshot; rm -rf /',
        },
      }),
    (err) => err instanceof ExtensionSdkError && err.code === 'INVALID_RELEASE_TAG'
  );

  // Reject SSRF htmlUrl pointing to cloud metadata
  await assert.rejects(
    () =>
      harness.sendWebhook({
        event: 'release.published',
        deliveryId: 'gh_deliv_ssrf',
        payload: {
          repository: 'kodera-hq/kodera',
          tag: 'v1.5.0',
          htmlUrl: 'https://169.254.169.254/latest/meta-data/',
        },
      }),
    (err) => err instanceof ExtensionSdkError && err.code === 'SSRF_FORBIDDEN_IP'
  );

  // Reject replay of deliveryId gh_deliv_202
  await assert.rejects(
    () =>
      harness.sendWebhook({
        event: 'ci.workflow_failed',
        deliveryId: 'gh_deliv_202',
        payload: {
          repository: 'kodera-hq/kodera',
          workflow: 'ci-security',
          runId: '998877',
        },
      }),
    (err) => err instanceof WebhookVerificationError && err.code === 'REPLAY_DETECTED'
  );
});

test('supports /release-notes slash command invocation with flag parsing', async () => {
  const handler = createReleaseNotifierWebhookHandler({ secret: SECRET });
  const harness = createExtensionTestHarness({ secret: SECRET, handler });

  const { response } = await harness.sendWebhook({
    event: 'command.invoked',
    deliveryId: 'gh_cmd_1',
    payload: {
      args: 'v2.0.0-rc.1 --repo=kodera-hq/kodera --channel=releases',
      channelId: 'chan_eng',
      actorId: 'usr_zxxma',
    },
  });

  const res = /** @type {{ result: { text: string, ephemeral: boolean } }} */ (response);
  assert.ok(res.result.text.includes('kodera-hq/kodera@v2.0.0-rc.1'));
  assert.equal(validateReleaseTag('2.1.0'), 'v2.1.0');
  assert.equal(sanitizeReleaseNotes('<iframe src="evil"></iframe>Clean note'), 'Clean note');
});

test('release tags enforce core, prerelease and build SemVer identifiers', () => {
  for (const tag of [
    '01.2.3', '1.02.3', '1.2.03', '1.2.3-rc..1', '1.2.3-02', '1.2.3-rc.02',
    '1.2.3-', '1.2.3-.rc', '1.2.3-rc.', '1.2.3+', '1.2.3+build..1',
    '1.2.3+build.', '1.2.3+méta', '1.2.3.4', 'V1.2.3',
    '1.2.3+build+other', '1.2.3-rc+build+other', '1.2.3-rc_1',
    '1.2.3-rc.01+build', '1.2.3-rc..1+build', '1.2.3+build.-.é',
    '', 'v', '1.2', '1.2.3-α', '1.2.3-rc\n.1', '1.2.3\n-rc', '1.2.3-rc\n+build', '1.2.3+meta\n.1',
  ]) {
    assert.throws(() => validateReleaseTag(tag),
      (err) => err instanceof ExtensionSdkError && err.code === 'INVALID_RELEASE_TAG', tag);
  }
  for (const tag of [
    '0.0.0', '1.2.3', '1.2.3-0', '1.2.3-rc.1', '1.2.3-02a', '1.2.3-x-y-z.--',
    '1.2.3+001', '1.2.3-rc.1+build.002.sha-abc',
    '1.2.3-000a', '1.2.3-0a0', '1.2.3+-', '1.2.3-0-0+00.---',
    '999999999999999999999.2.3',
  ]) {
    assert.equal(validateReleaseTag(tag), `v${tag}`);
    assert.equal(validateReleaseTag(`v${tag}`), `v${tag}`);
  }
});

test('bounds release tags and preserves trimmed input normalization', () => {
  for (const tag of [null, undefined, 123, {}, '1.2.3-' + 'a'.repeat(65_536)]) {
    assert.throws(() => validateReleaseTag(tag),
      (err) => err instanceof ExtensionSdkError && err.code === 'INVALID_RELEASE_TAG');
  }
  assert.equal(validateReleaseTag('  v1.2.3-rc.1+build.001  '), 'v1.2.3-rc.1+build.001');
  const atLimit = '1.2.3-' + 'a'.repeat(65_536 - 6);
  assert.equal(validateReleaseTag(atLimit), `v${atLimit}`);
  assert.throws(() => validateReleaseTag(atLimit + 'a'),
    (err) => err instanceof ExtensionSdkError && err.code === 'INVALID_RELEASE_TAG');
});

test('rejects a 50,000-character malformed prerelease in under 50ms', () => {
  // Both inputs are below the length bound and force identifier validation. The
  // first exercises the old overlapping numeric/alphanumeric prerelease runs.
  for (const identifier of ['0'.repeat(50_000), 'a'.repeat(49_999) + '!']) {
    const tag = `1.2.3-${identifier}`;
    const started = performance.now();
    assert.throws(() => validateReleaseTag(tag),
      (err) => err instanceof ExtensionSdkError && err.code === 'INVALID_RELEASE_TAG');
    const elapsed = performance.now() - started;
    assert.ok(elapsed < 50, `Malformed prerelease took ${elapsed.toFixed(2)}ms`);
  }
});
