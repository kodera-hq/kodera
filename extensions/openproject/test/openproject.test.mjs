import { execFileSync } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import assert from 'node:assert/strict';
import {
  ExtensionSdkError,
  WebhookVerificationError,
  createExtensionTestHarness,
} from '@kodera/extension-sdk';
import {
  createDurableReplayStore,
  DEFAULT_TIMELESS_REPLAY_RETENTION_SECONDS,
  createOpenprojectWebhookHandler,
  extensionManifest,
  handleWorkCommand,
  normalizeSovereignWorkItem,
  signWorkWebhookPayload,
  validateOpenprojectManifest,
  validateWorkTrackerUrl,
  verifyWorkWebhookSignature,
} from '../index.mjs';

const TEST_SECRET = 'whsec_openproject_jira_secret_0123456789abcdef';

test('openproject manifest validates cleanly and rejects SSRF webhookUrl overrides', () => {
  assert.equal(extensionManifest.canonicalId, 'io.kodera.ext.openproject');
  assert.equal(extensionManifest.slug, 'openproject');
  assert.equal(extensionManifest.commands[0].name, 'work');

  assert.throws(
    () => validateOpenprojectManifest({ ...extensionManifest, webhookUrl: 'https://192.168.1.25/hook' }),
    (err) => err instanceof ExtensionSdkError && err.code === 'SSRF_FORBIDDEN_IP'
  );
  assert.throws(
    () => validateWorkTrackerUrl('https://127.0.0.1/work_packages/1'),
    (err) => err instanceof ExtensionSdkError && err.code === 'SSRF_FORBIDDEN_IP'
  );
});

test('OpenProject HAL+JSON work_package:created and work_package:updated normalize cleanly and correlate threads', async () => {
  const postedMessages = [];
  const threadReplies = [];
  const mockClient = {
    async postChannelMessage(msg) {
      const id = `msg_op_${postedMessages.length + 1}`;
      postedMessages.push({ id, ...msg });
      return { id };
    },
    async postThreadReply(reply) {
      const id = `reply_op_${threadReplies.length + 1}`;
      threadReplies.push({ id, ...reply });
      return { id };
    },
  };

  const handler = createOpenprojectWebhookHandler({
    secret: TEST_SECRET,
    defaultChannelId: 'chan_roadmap',
    client: mockClient,
    allowEphemeralReplayStore: true,
  });

  const createdPayload = {
    action: 'work_package:created',
    work_package: {
      id: 1042,
      subject: 'Harden Matrix federation ingress <img src=x onerror=alert(1)>',
      htmlUrl: 'https://openproject.example.org/work_packages/1042',
      _embedded: {
        project: { identifier: 'core-sec' },
        status: { name: 'New' },
        priority: { name: 'High' },
        assignee: { name: 'Nadia Moreau', email: 'nadia.secret@example.org' },
        version: { name: 'Release 2.4' },
      },
    },
  };
  const createdRaw = JSON.stringify(createdPayload);
  const createdSig = signWorkWebhookPayload(TEST_SECRET, createdRaw);

  const createdRes = await handler({
    rawBody: createdRaw,
    headers: {
      'x-openproject-signature': createdSig,
      'x-openproject-delivery': 'op_deliv_1',
    },
    nowUnixSeconds: 1_763_150_000,
  });

  assert.equal(createdRes.ok, true);
  assert.equal(postedMessages.length, 1);
  assert.equal(postedMessages[0].blocks[0].provider, 'openproject');
  assert.equal(postedMessages[0].blocks[0].itemKey, 'CORE-SEC-1042');
  assert.equal(postedMessages[0].blocks[0].statusBadge, '[NEW]');
  assert.equal(postedMessages[0].blocks[0].sprintContext, 'Release 2.4');
  assert.ok(!postedMessages[0].text.includes('<img'));
  assert.ok(!JSON.stringify(postedMessages[0]).includes('nadia.secret@example.org'));

  // Subsequent work_package:updated threads onto msg_op_1
  const updatedPayload = {
    ...createdPayload,
    action: 'work_package:updated',
    work_package: {
      ...createdPayload.work_package,
      _embedded: {
        ...createdPayload.work_package._embedded,
        status: { name: 'In Progress' },
      },
    },
  };
  const updatedRaw = JSON.stringify(updatedPayload);
  await handler({
    rawBody: updatedRaw,
    headers: {
      'x-openproject-signature': signWorkWebhookPayload(TEST_SECRET, updatedRaw),
      'x-openproject-delivery': 'op_deliv_2',
    },
    nowUnixSeconds: 1_763_150_010,
  });

  assert.equal(threadReplies.length, 1);
  assert.equal(threadReplies[0].threadRootId, 'msg_op_1');
  assert.equal(threadReplies[0].blocks[0].statusBadge, '[IN PROGRESS]');
});

test('Jira issue and sprint fixtures normalize into identical sovereign card contract and reject forged signatures', async () => {
  const postedMessages = [];
  const threadReplies = [];
  const mockClient = {
    async postChannelMessage(msg) {
      const id = `msg_jira_${postedMessages.length + 1}`;
      postedMessages.push({ id, ...msg });
      return { id };
    },
    async postThreadReply(reply) {
      const id = `reply_jira_${threadReplies.length + 1}`;
      threadReplies.push({ id, ...reply });
      return { id };
    },
  };

  const handler = createOpenprojectWebhookHandler({
    secret: TEST_SECRET,
    defaultChannelId: 'chan_sprint',
    client: mockClient,
    allowEphemeralReplayStore: true,
  });

  // 1. Jira issue created + updated
  const issueCreatedRaw = JSON.stringify({
    webhookEvent: 'jira:issue_created',
    issue: {
      key: 'OPS-208',
      browseUrl: 'https://jira.example.org/browse/OPS-208',
      fields: {
        summary: 'Rotate cluster ingress certificates',
        status: { name: 'Selected for Development' },
        priority: { name: 'Highest' },
        assignee: { displayName: 'Marc Lefevre' },
        sprint: { name: 'Sprint 14' },
      },
    },
  });
  await handler({
    rawBody: issueCreatedRaw,
    headers: {
      'x-hub-signature-256': signWorkWebhookPayload(TEST_SECRET, issueCreatedRaw),
      'x-atlassian-webhook-identifier': 'jira_deliv_1',
    },
    nowUnixSeconds: 1_763_151_000,
  });

  const issueUpdatedRaw = JSON.stringify({
    webhookEvent: 'jira:issue_updated',
    issue: {
      key: 'OPS-208',
      browseUrl: 'https://jira.example.org/browse/OPS-208',
      fields: {
        summary: 'Rotate cluster ingress certificates',
        status: { name: 'Done' },
        priority: { name: 'Highest' },
        assignee: { displayName: 'Marc Lefevre' },
        sprint: { name: 'Sprint 14' },
      },
    },
  });
  await handler({
    rawBody: issueUpdatedRaw,
    headers: {
      'x-hub-signature-256': signWorkWebhookPayload(TEST_SECRET, issueUpdatedRaw),
      'x-atlassian-webhook-identifier': 'jira_deliv_2',
    },
    nowUnixSeconds: 1_763_151_020,
  });

  assert.equal(postedMessages.length, 1);
  assert.equal(postedMessages[0].blocks[0].provider, 'jira');
  assert.equal(postedMessages[0].blocks[0].itemKey, 'OPS-208');
  assert.equal(postedMessages[0].blocks[0].sprintContext, 'Sprint 14');
  assert.equal(threadReplies.length, 1);
  assert.equal(threadReplies[0].threadRootId, 'msg_jira_1');
  assert.equal(threadReplies[0].blocks[0].statusBadge, '[DONE]');

  // 2. Jira sprint_started & sprint_closed normalization
  const sprintStarted = normalizeSovereignWorkItem('sprint_started', {
    sprint: { id: 14, name: 'Sprint 14', goal: 'Zero-trust connector rollout' },
  });
  assert.equal(sprintStarted.itemKey, 'SPRINT-14');
  assert.equal(sprintStarted.statusBadge, '[SPRINT ACTIVE]');

  const sprintClosed = normalizeSovereignWorkItem('sprint_closed', {
    sprint: { id: 14, name: 'Sprint 14', goal: 'Zero-trust connector rollout' },
  });
  assert.equal(sprintClosed.statusBadge, '[SPRINT CLOSED]');

  // 3. Forged signature rejected
  assert.throws(
    () =>
      verifyWorkWebhookSignature({
        secret: TEST_SECRET,
        rawBody: issueCreatedRaw,
        signatureHeader: signWorkWebhookPayload('whsec_attacker_wrong_secret_00000000', issueCreatedRaw),
      }),
    (err) => err instanceof WebhookVerificationError && err.code === 'SIGNATURE_MISMATCH'
  );

  // 4. /work command direct + harness execution
  const triage = handleWorkCommand({ rawCommand: '/work triage --key=OPS-208 --status=Done' });
  assert.equal(triage.subcommand, 'triage');
  assert.equal(triage.itemKey, 'OPS-208');

  const harness = createExtensionTestHarness({
    secret: TEST_SECRET,
    handler,
  });
  const cmdRes = await harness.sendWebhook({
    event: 'command.invoked',
    payload: {
      type: 'command.invoked',
      command: 'work',
      args: 'inspect --key=OP-1042',
      channelId: 'chan_roadmap',
      actorId: 'usr_pm',
    },
  });
  assert.equal(cmdRes.response.result.itemKey, 'OP-1042');
});

test('openproject BUG-0064 enforces durable replay retention across +301s, >24h & restarts plus signed timestamp freshness', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'kodera-op-replay-'));
  const storePath = join(dir, 'replay.json');
  const baseNow = 1_765_100_000;
  const posted = [];
  const client = {
    async postChannelMessage(msg) {
      posted.push(msg);
      return { id: `msg_${posted.length}` };
    },
    async postThreadReply(msg) {
      posted.push(msg);
      return { id: `rep_${posted.length}` };
    },
  };
  try {
    let handler = createOpenprojectWebhookHandler({
      secret: TEST_SECRET,
      client,
      replayStore: createDurableReplayStore(storePath),
    });

    const rawBody = JSON.stringify({
      action: 'work_package:created',
      work_package: {
        id: 2048,
        subject: 'Replay guard check',
        htmlUrl: 'https://openproject.example.org/work_packages/2048',
      },
    });
    const sig = signWorkWebhookPayload(TEST_SECRET, rawBody);

    await handler({
      rawBody,
      headers: { 'x-openproject-signature': sig, 'x-openproject-delivery': 'op_init' },
      nowUnixSeconds: baseNow,
    });
    assert.equal(posted.length, 1);

    for (const delta of [10, 301, 90_000]) {
      await assert.rejects(
        () =>
          handler({
            rawBody,
            headers: {
              'x-openproject-signature': sig,
              'x-openproject-delivery': `op_replay_${delta}`,
            },
            nowUnixSeconds: baseNow + delta,
          }),
        (err) => err instanceof WebhookVerificationError && err.code === 'REPLAY_DETECTED'
      );
    }

    // Restart handler against durable store with mutated unsigned delivery ID
    handler = createOpenprojectWebhookHandler({
      secret: TEST_SECRET,
      client,
      replayStore: createDurableReplayStore(storePath),
    });
    await assert.rejects(
      () =>
        handler({
          rawBody,
          headers: {
            'x-openproject-signature': sig,
            'x-openproject-delivery': 'op_after_restart',
          },
          nowUnixSeconds: baseNow + 100_000,
        }),
      (err) => err instanceof WebhookVerificationError && err.code === 'REPLAY_DETECTED'
    );
    assert.equal(posted.length, 1);

    // Controlled timestamp + stable eventId envelope accepts fresh and rejects stale
    const freshBody = JSON.stringify({
      action: 'work_package:created',
      work_package: {
        id: 2049,
        subject: 'Timestamped work item',
        htmlUrl: 'https://openproject.example.org/work_packages/2049',
      },
    });
    const tsNow = baseNow + 100_010;
    const tsSig = signWorkWebhookPayload(TEST_SECRET, freshBody, {
      timestamp: tsNow,
      eventId: 'evt_op_2049',
    });
    await handler({
      rawBody: freshBody,
      headers: { 'x-openproject-signature': tsSig },
      nowUnixSeconds: tsNow + 5,
    });
    assert.equal(posted.length, 2);

    const staleSig = signWorkWebhookPayload(TEST_SECRET, freshBody, {
      timestamp: tsNow - 600,
      eventId: 'evt_op_2049_stale',
    });
    await assert.rejects(
      () =>
        handler({
          rawBody: freshBody,
          headers: { 'x-openproject-signature': staleSig },
          nowUnixSeconds: tsNow,
        }),
      (err) => err instanceof WebhookVerificationError && err.code === 'TIMESTAMP_OUT_OF_RANGE'
    );
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('openproject BUG-0064 requires durable backing independently of NODE_ENV and blocks cross-process replays at +90000s', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'kodera-op-mw-'));
  const prevReplayDir = process.env.KODERA_WEBHOOK_REPLAY_DIR;
  try {
    delete process.env.KODERA_WEBHOOK_REPLAY_DIR;

    assert.equal(createDurableReplayStore(undefined, { allowEphemeral: true }).durable, false);
    assert.throws(
      () => createDurableReplayStore(),
      (err) => err instanceof WebhookVerificationError && err.code === 'REPLAY_STORE_NOT_DURABLE'
    );
    const prevNodeEnv = process.env.NODE_ENV;
    process.env.NODE_ENV = 'production';
    try {
      assert.throws(
        () => createOpenprojectWebhookHandler({ secret: TEST_SECRET }),
        (err) => err instanceof WebhookVerificationError && err.code === 'REPLAY_STORE_NOT_DURABLE'
      );
    } finally {
      if (prevNodeEnv === undefined) {
        delete process.env.NODE_ENV;
      } else {
        process.env.NODE_ENV = prevNodeEnv;
      }
    }

    const storeA = createDurableReplayStore(join(dir, 'shared'));
    const storeB = createDurableReplayStore(join(dir, 'shared'));
    assert.equal(storeA.durable, true);
    assert.equal(storeA.claim('sig:writer-a', { recordedAt: 100, expiresAt: null }, 100), true);
    assert.equal(storeB.claim('sig:writer-b', { recordedAt: 101, expiresAt: null }, 101), true);
    const storeRestarted = createDurableReplayStore(join(dir, 'shared'));
    assert.equal(storeRestarted.has('sig:writer-a'), true);
    assert.equal(storeRestarted.has('sig:writer-b'), true);

    const rawBody = JSON.stringify({
      action: 'work_package:created',
      work_package: {
        id: 3099,
        subject: 'Recreate test',
        htmlUrl: 'https://openproject.example.org/work_packages/3099',
      },
    });
    const sig = signWorkWebhookPayload(TEST_SECRET, rawBody);
    const baseNow = 1_760_100_000;

    const hMissingDurable = createOpenprojectWebhookHandler({
      secret: TEST_SECRET,
      defaultChannelId: 'chan_op_missing_durable',
    });
    await assert.rejects(
      () =>
        hMissingDurable({
          rawBody,
          headers: { 'x-openproject-signature': sig, 'x-openproject-delivery': 'op_missing_1' },
          nowUnixSeconds: baseNow,
        }),
      (err) => err instanceof WebhookVerificationError && err.code === 'REPLAY_STORE_NOT_DURABLE'
    );

    const sharedEnvDir = join(dir, 'env-replay');
    const indexUrl = new URL('../index.mjs', import.meta.url).href;
    const workerScript = `
      import { createOpenprojectWebhookHandler } from ${JSON.stringify(indexUrl)};
      const handler = createOpenprojectWebhookHandler({
        secret: process.env.TEST_WH_SECRET,
        defaultChannelId: 'chan_op_recreate',
      });
      try {
        await handler({
          rawBody: process.env.TEST_BODY,
          headers: {
            'x-openproject-signature': process.env.TEST_SIG,
            'x-openproject-delivery': process.env.TEST_DELIVERY,
          },
          nowUnixSeconds: Number(process.env.TEST_NOW),
        });
        process.stdout.write('ACCEPTED');
      } catch (err) {
        process.stdout.write(String(err.code || err.message));
      }
    `;
    const firstOut = execFileSync(process.execPath, ['--input-type=module', '-e', workerScript], {
      env: {
        ...process.env,
        NODE_ENV: 'development',
        KODERA_WEBHOOK_REPLAY_DIR: sharedEnvDir,
        TEST_WH_SECRET: TEST_SECRET,
        TEST_BODY: rawBody,
        TEST_SIG: sig,
        TEST_DELIVERY: 'op_proc_1',
        TEST_NOW: String(baseNow),
      },
      encoding: 'utf8',
    });
    assert.equal(firstOut, 'ACCEPTED');

    const secondOut = execFileSync(process.execPath, ['--input-type=module', '-e', workerScript], {
      env: {
        ...process.env,
        NODE_ENV: 'development',
        KODERA_WEBHOOK_REPLAY_DIR: sharedEnvDir,
        TEST_WH_SECRET: TEST_SECRET,
        TEST_BODY: rawBody,
        TEST_SIG: sig,
        TEST_DELIVERY: 'op_proc_2',
        TEST_NOW: String(baseNow + 90_000),
      },
      encoding: 'utf8',
    });
    assert.equal(secondOut, 'REPLAY_DETECTED');
  } finally {
    if (prevReplayDir === undefined) {
      delete process.env.KODERA_WEBHOOK_REPLAY_DIR;
    } else {
      process.env.KODERA_WEBHOOK_REPLAY_DIR = prevReplayDir;
    }
    rmSync(dir, { recursive: true, force: true });
  }
});

for (const kind of ['durable', 'ephemeral']) {
  test(`${kind} timeless records survive has, claim, ordinary prune and clock jumps`, () => {
    const dir = mkdtempSync(join(tmpdir(), 'kodera-retention-'));
    try {
      const backing = kind === 'durable' ? join(dir, 'entries') : new Map();
      const store = createDurableReplayStore(backing, { timelessRetentionSeconds: 60 });
      store.set('timeless', { recordedAt: 100, expiresAt: null });
      for (const now of [null, NaN, Infinity, -Infinity, 99, 160, 161, 10000]) {
        assert.equal(store.has('timeless', now), true);
        assert.equal(store.claim('timeless', { recordedAt: now, expiresAt: null }, now), false);
        store.prune(now);
        assert.deepEqual(store.get('timeless'), { recordedAt: 100, expiresAt: null });
      }
      store.set('legacy', { recordedAt: 0, expiresAt: null });
      store.set('expired', { recordedAt: 150, expiresAt: 160 });
      store.set('future', { recordedAt: 100, expiresAt: 200 });
      store.prune(161);
      assert.equal(store.has('expired'), false);
      assert.equal(store.has('legacy'), true);
      assert.equal(store.has('future'), true);
      if (kind === 'durable') {
        const restarted = createDurableReplayStore(backing, { timelessRetentionSeconds: 60 });
        assert.equal(restarted.has('timeless', 10000), true);
        assert.equal(restarted.claim('timeless', { recordedAt: 10000, expiresAt: null }, 10000), false);
      }
      const defaults = createDurableReplayStore(new Map());
      defaults.set('default', { recordedAt: 100, expiresAt: null });
      assert.equal(defaults.has('default', 101 + DEFAULT_TIMELESS_REPLAY_RETENTION_SECONDS), true);
      defaults.prune(101 + DEFAULT_TIMELESS_REPLAY_RETENTION_SECONDS);
      assert.equal(defaults.size, 1);
      for (const invalid of [0, -1, 1.5, NaN, Infinity, '60', null]) {
        assert.throws(() => createDurableReplayStore(backing, { timelessRetentionSeconds: invalid }), RangeError);
      }
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  test(`${kind} capacity pruning removes expired timestamps before the minimum oldest timeless records`, () => {
    const dir = mkdtempSync(join(tmpdir(), 'kodera-retention-'));
    try {
      const store = createDurableReplayStore(kind === 'durable' ? join(dir, 'entries') : new Map(), {
        timelessRetentionSeconds: 60,
      });
      for (const [key, recordedAt] of [['newer', 110], ['oldest', 100], ['excluded', 90], ['fresh', 121], ['legacy', 0]]) {
        store.set(key, { recordedAt, expiresAt: null });
      }
      store.set('expired', { recordedAt: 150, expiresAt: 160 });
      store.prune(181, { maxEntries: 5, excludeKeys: ['excluded'] });
      assert.equal(store.has('expired'), false);
      assert.equal(store.has('oldest'), true);
      for (const now of [NaN, Infinity, -Infinity, 160]) {
        store.prune(now, { maxEntries: 4, excludeKeys: ['excluded'] });
        assert.equal(store.size, 5);
      }
      store.prune(181, { maxEntries: 4, excludeKeys: ['excluded'] });
      assert.equal(store.size, 4);
      assert.equal(store.has('oldest'), false);
      for (const key of ['newer', 'excluded', 'fresh', 'legacy']) {
        assert.equal(store.has(key, 181), true);
      }
      store.prune(181, { maxEntries: 0, excludeKeys: ['excluded'] });
      assert.equal(store.has('newer'), false);
      assert.equal(store.size, 3);
      for (const key of ['excluded', 'fresh', 'legacy']) {
        assert.equal(store.has(key, 181), true);
      }
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
}

for (const [kind, reclaimAt] of [['durable', 161], ['durable', 181], ['ephemeral', 161], ['ephemeral', 181]]) {
  test(`${kind} webhook cache at ${reclaimAt} rejects aged replays and reclaims only the oldest delivery under pressure`, async () => {
    const dir = mkdtempSync(join(tmpdir(), 'kodera-replay-capacity-'));
    try {
      const store = createDurableReplayStore(kind === 'durable' ? join(dir, 'entries') : new Map(), {
        timelessRetentionSeconds: 60,
      });
      const client = {
        async postChannelMessage() { return { id: 'message' }; },
        async postThreadReply() { return { id: 'reply' }; },
      };
      const handler = createOpenprojectWebhookHandler({
        secret: TEST_SECRET, replayStore: store, maxReplayEntries: 3,
        allowEphemeralReplayStore: true, client,
      });
      const request = (index, nowUnixSeconds) => {
        const rawBody = JSON.stringify({ action: 'work_package:created', work_package: { id: index + 900, subject: 'Capacity', htmlUrl: `https://openproject.example.org/work_packages/${index + 900}` } });
        return {
          rawBody, nowUnixSeconds, client,
          headers: {  'x-openproject-signature': signWorkWebhookPayload(TEST_SECRET, rawBody), 'x-openproject-delivery': `capacity_${index}` },
        };
      };
      const snapshot = () => Array.from(store.entries()).sort(([a], [b]) => a.localeCompare(b));
      await handler(request(1, 100));
      const first = snapshot();
      for (const now of [161, 10000]) {
        await assert.rejects(() => handler(request(1, now)),
          (err) => err.code === 'REPLAY_DETECTED');
        assert.deepEqual(snapshot(), first);
      }
      await handler(request(2, 110));
      await handler(request(3, 120));
      const full = snapshot();
      assert.equal(store.size, 9);
      for (const now of [161, 10000]) {
        await assert.rejects(() => handler(request(1, now)),
          (err) => err.code === 'REPLAY_DETECTED');
        assert.deepEqual(snapshot(), full);
      }
      await assert.rejects(() => handler(request(4, 160)),
        (err) => err.code === 'REPLAY_CAPACITY_EXCEEDED');
      assert.deepEqual(snapshot(), full);
      await handler(request(4, reclaimAt));
      assert.equal(store.size, 9);
      for (const [key] of first) assert.equal(store.has(key), false);
      for (const [key, rec] of full.filter(([, rec]) => rec.recordedAt > 100)) {
        assert.deepEqual(store.get(key), rec);
      }
      const reclaimed = snapshot();
      for (const index of [2, 3, 4]) {
        await assert.rejects(() => handler(request(index, 10000)),
          (err) => err.code === 'REPLAY_DETECTED');
        assert.deepEqual(snapshot(), reclaimed);
      }
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
}
