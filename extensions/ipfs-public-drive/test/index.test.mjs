import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { ExtensionSdkError, createExtensionTestHarness } from '@kodera/extension-sdk';
import {
  CIDV1_SHA2_256_LENGTH,
  EXPERIMENTAL_BADGE,
  assertPublicIpfsRoom,
  buildIpfsArtifactCard,
  buildIpfsGatewayUrl,
  cidMatchesSha256Hex,
  computeRawCidV1,
  createExtensionWebhookHandler,
  createIpfsPublicDriveWebhookHandler,
  decodeBase32Lower,
  encodeBase32Lower,
  extensionManifest,
  handleIpfsCidCommand,
  ipfsCidCommand,
  ipfsUri,
  manifest,
  parseCidV1,
  respondToIpfsCidCommand,
  sanitizeArtifactName,
  slashCommand,
  validateIpfsGatewayOrigin,
  validateIpfsPublicDriveManifest,
  verifyBytesMatchCidV1,
} from '../index.mjs';

const SECRET = 'whsec_ipfs_public_drive_0123456789abcdef';
const PUBLIC_ROOM = Object.freeze({
  roomId: '!pub:community.example.org',
  channelId: 'chan_commons',
  audience: 'all',
  denied: [],
  roomBoundary: 'community',
});
const utf8 = (text) => new TextEncoder().encode(text);

// Published, independently reproducible vectors: the raw-block CIDv1 of the empty input and of
// "hello world" (also checked below against Node's SHA-256 and a from-scratch base32 encoder).
const EMPTY_CID = 'bafkreihdwdcefgh4dqkjv67uzcmw7ojee6xedzdetojuzjevtenxquvyku';
const HELLO_CID = 'bafkreifzjut3te2nhyekklss27nh3k72ysco7y32koao5eei66wof36n5e';
const EMPTY_DAG_PB_CID = 'bafybeihdwdcefgh4dqkjv67uzcmw7ojee6xedzdetojuzjevtenxquvyku';
const EMPTY_SHA256 = 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855';

const codeOf = (code) => (err) => err instanceof ExtensionSdkError && err.code === code;

/** Builds a `b`-multibase string from arbitrary bytes, for malformed-CID cases. */
const cidFromBytes = (bytes) => `b${encodeBase32Lower(Uint8Array.from(bytes))}`;
const sha256 = (text) => [...createHash('sha256').update(text).digest()];

test('manifest validates against kodera.extension.v1, is labelled Experimental and declares /ipfs-cid', () => {
  assert.equal(manifest.schemaVersion, 'kodera.extension.v1');
  assert.equal(manifest.canonicalId, 'io.kodera.ext.ipfs-public-drive');
  assert.equal(extensionManifest.id, 'ipfs-public-drive');
  assert.match(manifest.name, /Experimental/);
  assert.match(manifest.description, /^Expérimental/);
  assert.equal(manifest.commands.length, 1);
  assert.equal(manifest.commands[0].command, '/ipfs-cid');
  assert.equal(ipfsCidCommand.name, 'ipfs-cid');
  assert.throws(
    () => validateIpfsPublicDriveManifest({ ...manifest, webhookUrl: 'https://10.0.0.5/hooks/ipfs' }),
    codeOf('SSRF_FORBIDDEN_IP')
  );
});

test('computeRawCidV1 reproduces the published raw sha2-256 CIDv1 vectors', () => {
  assert.equal(computeRawCidV1(new Uint8Array()), EMPTY_CID);
  assert.equal(computeRawCidV1(utf8('hello world')), HELLO_CID);
  assert.equal(EMPTY_CID.length, CIDV1_SHA2_256_LENGTH);
  // Independent construction: header bytes + Node SHA-256, encoded by the module's encoder and
  // decoded back byte for byte.
  const rebuilt = cidFromBytes([0x01, 0x55, 0x12, 0x20, ...sha256('hello world')]);
  assert.equal(rebuilt, HELLO_CID);
  assert.deepEqual([...decodeBase32Lower(HELLO_CID.slice(1))], [0x01, 0x55, 0x12, 0x20, ...sha256('hello world')]);
  assert.throws(() => computeRawCidV1('hello'), codeOf('IPFS_BYTES_INVALID'));
});

test('parseCidV1 accepts raw and dag-pb sha2-256 CIDv1 only', () => {
  const raw = parseCidV1(EMPTY_CID);
  assert.equal(raw.codec, 'raw');
  assert.equal(raw.version, 1);
  assert.equal(raw.multihash, 'sha2-256');
  assert.equal(raw.digestHex, EMPTY_SHA256);
  assert.equal(parseCidV1(EMPTY_DAG_PB_CID).codec, 'dag-pb');
  assert.equal(ipfsUri(HELLO_CID), `ipfs://${HELLO_CID}`);
});

test('parseCidV1 refuses CIDv0, uppercase, other multibases, paths and malformed bytes by name', () => {
  const cases = [
    ['QmbWqxBEKC3P8tqsKc98xmWNzrzDtRLMiMPL8wBuTGsMnR', 'IPFS_CID_V0_REFUSED'],
    [EMPTY_CID.toUpperCase(), 'IPFS_CID_UPPERCASE_REFUSED'],
    [`B${EMPTY_CID.slice(1)}`, 'IPFS_CID_UPPERCASE_REFUSED'],
    [`z${EMPTY_CID.slice(1)}`, 'IPFS_CID_MULTIBASE_REFUSED'],
    [`${EMPTY_CID}/etc/passwd`, 'IPFS_CID_PATH_REFUSED'],
    [`../${EMPTY_CID}`, 'IPFS_CID_PATH_REFUSED'],
    [`${EMPTY_CID}..`, 'IPFS_CID_PATH_REFUSED'],
    [`${EMPTY_CID}?filename=x`, 'IPFS_CID_PATH_REFUSED'],
    [`${EMPTY_CID}#frag`, 'IPFS_CID_PATH_REFUSED'],
    [`${EMPTY_CID}%2f`, 'IPFS_CID_PATH_REFUSED'],
    [` ${EMPTY_CID}`, 'IPFS_CID_PATH_REFUSED'],
    ['', 'IPFS_CID_INVALID'],
    [`b${'a'.repeat(200)}`, 'IPFS_CID_INVALID'],
    [`${EMPTY_CID.slice(0, -1)}1`, 'IPFS_CID_ALPHABET'],
    // Last character changed so that its unused low bits are set: same bytes, second spelling.
    [`${EMPTY_CID.slice(0, -1)}v`, 'IPFS_CID_NON_CANONICAL'],
    // One extra zero-valued character adds bits but no whole byte: refused, not ignored.
    [`${EMPTY_CID}a`, 'IPFS_CID_NON_CANONICAL'],
    [cidFromBytes([0x00, 0x55, 0x12, 0x20, ...sha256('')]), 'IPFS_CID_VERSION'],
    [cidFromBytes([0x01, 0x71, 0x12, 0x20, ...sha256('')]), 'IPFS_CID_CODEC'],
    [cidFromBytes([0x01, 0x55, 0x13, 0x40, ...sha256(''), ...sha256('')]), 'IPFS_CID_MULTIHASH'],
    [cidFromBytes([0x01, 0x55, 0x12, 0x14, ...sha256('').slice(0, 20)]), 'IPFS_CID_MULTIHASH'],
    [cidFromBytes([0x01, 0x55, 0x12, 0x20, ...sha256('').slice(0, 31)]), 'IPFS_CID_TRUNCATED'],
    [cidFromBytes([0x01, 0x55, 0x12, 0x20, ...sha256(''), 0x00]), 'IPFS_CID_TRAILING_BYTES'],
    [cidFromBytes([0x01, 0x55]), 'IPFS_CID_TRUNCATED'],
  ];
  for (const [input, code] of cases) {
    assert.throws(() => parseCidV1(input), codeOf(code), `${JSON.stringify(input)} → ${code}`);
  }
  assert.throws(() => parseCidV1(undefined), codeOf('IPFS_CID_INVALID'));
});

test('verification rejects tampered bytes and digests, and never verifies a dag-pb CID from raw bytes', () => {
  assert.equal(verifyBytesMatchCidV1(utf8('hello world'), HELLO_CID), true);
  assert.equal(verifyBytesMatchCidV1(utf8('hello worle'), HELLO_CID), false);
  assert.equal(verifyBytesMatchCidV1(new Uint8Array(), EMPTY_DAG_PB_CID), false);
  assert.equal(cidMatchesSha256Hex(EMPTY_CID, EMPTY_SHA256), true);
  assert.equal(cidMatchesSha256Hex(EMPTY_CID, `${EMPTY_SHA256.slice(0, -1)}4`), false);
  assert.throws(() => cidMatchesSha256Hex(EMPTY_CID, EMPTY_SHA256.toUpperCase()), codeOf('IPFS_SHA256_INVALID'));
});

test('validateIpfsGatewayOrigin accepts a public HTTPS domain origin only', () => {
  assert.equal(validateIpfsGatewayOrigin('https://ipfs.example.org'), 'https://ipfs.example.org');
  assert.equal(validateIpfsGatewayOrigin('https://ipfs.example.org/'), 'https://ipfs.example.org');
  assert.equal(validateIpfsGatewayOrigin('https://ipfs.example.org:443'), 'https://ipfs.example.org');
  // One trailing root dot is tolerated and canonicalized away, raw or after normalization.
  assert.equal(validateIpfsGatewayOrigin('https://ipfs.example.org./'), 'https://ipfs.example.org');
  assert.equal(validateIpfsGatewayOrigin('https://ipfs\u3002example\u3002org/'), 'https://ipfs.example.org');
  assert.equal(buildIpfsGatewayUrl('https://ipfs.example.org', HELLO_CID), `https://ipfs.example.org/ipfs/${HELLO_CID}`);

  const refusals = [
    ['http://ipfs.example.org', 'SSRF_INSECURE_PROTOCOL'],
    ['ftp://ipfs.example.org', 'SSRF_INSECURE_PROTOCOL'],
    ['https://user:pass@ipfs.example.org', 'SSRF_EMBEDDED_CREDENTIALS'],
    ['https://ipfs.example.org?x=1', 'IPFS_GATEWAY_QUERY_REFUSED'],
    ['https://ipfs.example.org/?', 'IPFS_GATEWAY_QUERY_REFUSED'],
    ['https://ipfs.example.org#top', 'IPFS_GATEWAY_QUERY_REFUSED'],
    ['https://ipfs.example.org:8443', 'IPFS_GATEWAY_PORT_REFUSED'],
    ['https://ipfs.example.org/ipfs', 'IPFS_GATEWAY_PATH_REFUSED'],
    ['https://127.0.0.1', 'SSRF_FORBIDDEN_IP'],
    ['https://2130706433', 'SSRF_FORBIDDEN_IP'],
    ['https://10.1.2.3', 'SSRF_FORBIDDEN_IP'],
    ['https://172.16.0.1', 'SSRF_FORBIDDEN_IP'],
    ['https://192.168.1.1', 'SSRF_FORBIDDEN_IP'],
    ['https://169.254.169.254', 'SSRF_FORBIDDEN_IP'],
    ['https://100.64.0.1', 'SSRF_FORBIDDEN_IP'],
    ['https://[::1]', 'SSRF_FORBIDDEN_IP'],
    ['https://[fe80::1]', 'SSRF_FORBIDDEN_IP'],
    ['https://[fd00::1]', 'SSRF_FORBIDDEN_IP'],
    ['https://8.8.8.8', 'IPFS_GATEWAY_IP_LITERAL'],
    ['https://[2606:4700:4700::1111]', 'IPFS_GATEWAY_IP_LITERAL'],
    ['https://localhost', 'SSRF_FORBIDDEN_HOST'],
    ['https://gateway.localhost', 'SSRF_FORBIDDEN_HOST'],
    ['https://nas.local', 'SSRF_FORBIDDEN_HOST'],
    ['https://ipfs.internal', 'SSRF_FORBIDDEN_HOST'],
    ['https://ipfs.lan', 'SSRF_FORBIDDEN_HOST'],
    ['https://gateway', 'SSRF_FORBIDDEN_HOST'],
    [' https://ipfs.example.org', 'IPFS_GATEWAY_INVALID'],
    // Raw authority and path are read before URL normalization could hide them.
    ['https://localhost../', 'SSRF_FORBIDDEN_HOST'],
    ['https://ipfs.example.org../', 'SSRF_FORBIDDEN_HOST'],
    ['https://a..b.example/', 'SSRF_FORBIDDEN_HOST'],
    ['https://.ipfs.example.org', 'SSRF_FORBIDDEN_HOST'],
    // A raw `@` with empty credentials parses to an empty username: refused on the raw text.
    ['https://@ipfs.example/', 'SSRF_EMBEDDED_CREDENTIALS'],
    ['https://:@ipfs.example/', 'SSRF_EMBEDDED_CREDENTIALS'],
    ['https://ipfs.example@/', 'SSRF_EMBEDDED_CREDENTIALS'],
    // Percent-encoding and fullwidth dots only become empty labels after URL normalization.
    ['https://a%2e%2eb.example/', 'SSRF_FORBIDDEN_HOST'],
    ['https://localhost\u3002\u3002/', 'SSRF_FORBIDDEN_HOST'],
    ['https://ipfs\u3002example\u3002org\u3002\u3002/', 'SSRF_FORBIDDEN_HOST'],
    ['https://gateway\u3002localhost/', 'SSRF_FORBIDDEN_HOST'],
    ['https://ipfs%2einternal/', 'SSRF_FORBIDDEN_HOST'],
    ['https://ipfs.example/a/..', 'IPFS_GATEWAY_PATH_REFUSED'],
    ['https://ipfs.example/..', 'IPFS_GATEWAY_PATH_REFUSED'],
    ['https://ipfs.example//', 'IPFS_GATEWAY_PATH_REFUSED'],
    ['https://ipfs.example/./', 'IPFS_GATEWAY_PATH_REFUSED'],
    ['https://ipfs.example\\evil', 'IPFS_GATEWAY_PATH_REFUSED'],
    // Without `//`, URL parsing would invent an authority; the raw shape is refused instead.
    ['https:ipfs.example.org', 'IPFS_GATEWAY_INVALID'],
    ['https:/ipfs.example.org', 'IPFS_GATEWAY_INVALID'],
    ['', 'IPFS_GATEWAY_INVALID'],
  ];
  for (const [input, code] of refusals) {
    assert.throws(() => validateIpfsGatewayOrigin(input), codeOf(code), `${input} → ${code}`);
  }
  // Several trailing dots are named as such, not only as an empty label.
  for (const input of ['https://localhost\u3002\u3002/', 'https://ipfs.example.org%2e%2e/']) {
    assert.throws(() => validateIpfsGatewayOrigin(input), /more than one trailing dot/u, input);
  }
});

test('the room guard fails closed on confidential, restricted, private, direct and unknown rooms', () => {
  assert.deepEqual(assertPublicIpfsRoom(PUBLIC_ROOM), {
    roomId: PUBLIC_ROOM.roomId,
    channelId: 'chan_commons',
    audience: 'all',
    boundary: 'community',
  });
  const open = { id: 'chan_open', audience: 'all', denied: [], roomBoundary: 'ordinary' };
  assert.equal(assertPublicIpfsRoom(open).boundary, 'ordinary');
  assert.equal(assertPublicIpfsRoom(open).channelId, 'chan_open');
  // Agent API shape for a channel open to everyone: empty `members` and `denied`, explicitly
  // unencrypted flags, a public visibility, and `public: true` standing in for a boundary.
  assert.equal(
    assertPublicIpfsRoom({ channel_id: 'x', channelId: 'chan_all', audience: 'all', members: [], denied: [], confidential: false, public: true, visibility: 'public' }).channelId,
    'chan_all'
  );
  assert.equal(assertPublicIpfsRoom({ ...open, confidential: null, is_confidential: '' }).channelId, 'chan_open');
  const refused = [
    [undefined, 'missing-room-context'],
    [null, 'missing-room-context'],
    [[], 'missing-room-context'],
    [{}, 'boundary-unknown'],
    // Affirmative proof: an `audience: 'all'` room with no boundary and no `public: true` is refused.
    [{ id: 'chan_x', audience: 'all' }, 'boundary-unknown'],
    [{ ...open, audience: undefined }, 'audience-unknown'],
    [{ ...open, audience: 'everyone' }, 'audience-unknown'],
    [{ ...open, audience: 'listed' }, 'restricted'],
    [{ ...open, private: true }, 'restricted'],
    [{ ...open, restricted: true }, 'restricted'],
    [{ ...open, public: false }, 'restricted'],
    [{ ...open, public: 'yes' }, 'restricted'],
    [{ ...open, visibility: 'private' }, 'restricted'],
    // Core's channel visibility for a channel only some members see.
    [{ ...open, visibility: 'restricted' }, 'restricted'],
    [{ ...open, visibility: 'organisation-only' }, 'restricted'],
    // `audience: 'all'` in the Agent API can still exclude members through `denied`.
    [{ ...open, denied: ['user_1'] }, 'members-denied'],
    [{ ...open, denied: 'user_1' }, 'members-denied'],
    [{ ...open, denied: {} }, 'members-denied'],
    // A partial `audience: 'all'` object must still say, explicitly, that it denies no one.
    [{ ...open, denied: undefined }, 'members-unknown'],
    [{ ...open, denied: null }, 'members-unknown'],
    [{ id: 'chan_open', audience: 'all', roomBoundary: 'ordinary' }, 'members-unknown'],
    [{ id: 'chan_open', audience: 'all', public: true, members: [] }, 'members-unknown'],
    [{ ...open, members: ['user_1'] }, 'audience-conflict'],
    [{ ...open, isDirect: true }, 'direct-message'],
    [{ ...open, kind: 'dm' }, 'direct-message'],
    [{ ...open, confidential: true }, 'confidential'],
    // Core sends the confidential algorithm as a string for an MLS channel.
    [{ ...open, confidential: 'io.kodera.mls.v1' }, 'confidential'],
    [{ ...open, confidential: 'false' }, 'confidential'],
    [{ ...open, confidential: 1 }, 'confidential'],
    [{ ...open, confidential: {} }, 'confidential'],
    [{ ...open, is_confidential: true }, 'confidential'],
    [{ ...open, isConfidential: 'io.kodera.mls.v1' }, 'confidential'],
    [{ ...open, encrypted: true }, 'confidential'],
    [{ ...open, encrypted: 'm.megolm.v1.aes-sha2' }, 'confidential'],
    [{ ...open, encryption: { algorithm: 'm.megolm.v1.aes-sha2' } }, 'confidential'],
    [{ ...open, encryption: null }, 'confidential'],
    [{ ...open, creationContent: { 'io.kodera.room.confidential': 'io.kodera.mls.v1' } }, 'confidential'],
    [{ ...open, creationContent: 'opaque' }, 'confidential'],
    [{ ...open, roomBoundary: 'confidential-unavailable' }, 'boundary-not-plaintext'],
    [{ ...open, roomBoundary: 'invalid' }, 'boundary-not-plaintext'],
    [{ ...open, roomBoundary: 'unknown' }, 'boundary-not-plaintext'],
    [{ ...open, roomBoundary: null }, 'boundary-not-plaintext'],
    [{ ...open, boundary: 'confidential-unavailable' }, 'boundary-not-plaintext'],
    [{ ...open, boundary: 'community' }, 'boundary-conflict'],
    [{ ...open, public: true, roomBoundary: 'confidential-unavailable' }, 'boundary-not-plaintext'],
    // Identity: the channel must be named explicitly and consistently.
    [{ audience: 'all', denied: [], roomBoundary: 'ordinary' }, 'channel-unknown'],
    [{ ...open, id: '' }, 'channel-unknown'],
    [{ ...open, id: '   ' }, 'channel-unknown'],
    [{ ...open, id: 42 }, 'channel-unknown'],
    [{ ...open, channelId: '' }, 'channel-unknown'],
    [{ ...open, channelId: 'chan_other' }, 'channel-conflict'],
  ];
  for (const [room, reason] of refused) {
    assert.throws(
      () => assertPublicIpfsRoom(room),
      (err) => err instanceof ExtensionSdkError && err.code === 'IPFS_ROOM_REFUSED' && err.reason === reason && err.status === 403,
      `${JSON.stringify(room)} → ${reason}`
    );
  }
});

test('/ipfs-cid inspects and verifies in a public room, and refuses before parsing elsewhere', () => {
  const inspected = handleIpfsCidCommand({
    rawCommand: `/ipfs-cid inspect ${HELLO_CID} --gateway=https://ipfs.example.org`,
    channelId: 'chan_commons',
    room: PUBLIC_ROOM,
  });
  assert.match(inspected.text, /<#chan_commons>/);
  assert.equal(inspected.cid, HELLO_CID);
  assert.equal(inspected.codec, 'raw');
  assert.equal(inspected.ipfsUri, `ipfs://${HELLO_CID}`);
  assert.equal(inspected.gatewayUrl, `https://ipfs.example.org/ipfs/${HELLO_CID}`);
  assert.equal(inspected.verified, null);
  assert.equal(inspected.experimental, true);
  assert.ok(inspected.text.startsWith(EXPERIMENTAL_BADGE));

  const verified = handleIpfsCidCommand({ args: `verify ${EMPTY_CID} --sha256=${EMPTY_SHA256}`, room: PUBLIC_ROOM });
  assert.equal(verified.verified, true);
  const mismatch = handleIpfsCidCommand({ args: `verify ${HELLO_CID} --sha256=${EMPTY_SHA256}`, room: PUBLIC_ROOM });
  assert.equal(mismatch.verified, false);
  assert.match(mismatch.text, /DIFFÉRENTE/);

  // The room is refused even when the command line is itself malformed: nothing is parsed first.
  for (const room of [
    undefined,
    { ...PUBLIC_ROOM, audience: 'listed' },
    { ...PUBLIC_ROOM, isDirect: true },
    { ...PUBLIC_ROOM, confidential: true },
    { ...PUBLIC_ROOM, confidential: 'io.kodera.mls.v1' },
    { ...PUBLIC_ROOM, visibility: 'restricted' },
    { ...PUBLIC_ROOM, denied: ['user_1'] },
  ]) {
    assert.throws(() => handleIpfsCidCommand({ args: 'inspect "unclosed', room }), codeOf('IPFS_ROOM_REFUSED'));
  }
  // The answer names the verified room's channel; a command claiming another one is refused.
  const noChannel = handleIpfsCidCommand({ args: `inspect ${HELLO_CID}`, room: PUBLIC_ROOM });
  assert.match(noChannel.text, /<#chan_commons>/);
  assert.doesNotMatch(noChannel.text, /chan_public/);
  assert.throws(
    () => handleIpfsCidCommand({ args: `inspect ${HELLO_CID}`, channelId: 'chan_secret', room: PUBLIC_ROOM }),
    (err) => err instanceof ExtensionSdkError && err.code === 'IPFS_ROOM_REFUSED' && err.reason === 'channel-mismatch'
  );
  assert.throws(() => handleIpfsCidCommand({ args: 'pin QmbWqxBEKC3P8tqsKc98xmWNzrzDtRLMiMPL8wBuTGsMnR', room: PUBLIC_ROOM }), codeOf('IPFS_COMMAND_UNKNOWN'));
  assert.throws(() => handleIpfsCidCommand({ args: 'inspect QmbWqxBEKC3P8tqsKc98xmWNzrzDtRLMiMPL8wBuTGsMnR', room: PUBLIC_ROOM }), codeOf('IPFS_CID_V0_REFUSED'));
  assert.throws(() => handleIpfsCidCommand({ args: `inspect ${HELLO_CID} --gateway=https://192.168.0.10`, room: PUBLIC_ROOM }), codeOf('SSRF_FORBIDDEN_IP'));
});

test('the slash command answers a refused room with an ephemeral refusal and nothing else', async () => {
  assert.equal(slashCommand, ipfsCidCommand);
  assert.equal(createExtensionWebhookHandler, createIpfsPublicDriveWebhookHandler);
  for (const room of [undefined, { ...PUBLIC_ROOM, audience: 'listed' }, { ...PUBLIC_ROOM, confidential: true }]) {
    const refused = respondToIpfsCidCommand({ args: `inspect ${HELLO_CID}`, room });
    assert.equal(refused.refused, true);
    assert.equal(refused.ephemeral, true);
    assert.ok(refused.text.startsWith(EXPERIMENTAL_BADGE));
    assert.match(refused.text, /chiffré de bout en bout/);
    assert.equal(refused.cid, undefined, 'a refused room never sees an identifier');
  }
  const viaSdk = await ipfsCidCommand.handler({ command: 'ipfs-cid', args: `inspect ${HELLO_CID}`, channelId: 'c', actorId: 'a' });
  assert.equal(viaSdk.refused, true, 'the SDK context carries no room, so the command refuses');
  const allowed = await ipfsCidCommand.handler({ command: 'ipfs-cid', args: `inspect ${HELLO_CID}`, channelId: 'chan_commons', actorId: 'a', room: PUBLIC_ROOM });
  assert.equal(allowed.cid, HELLO_CID);
  const elsewhere = await ipfsCidCommand.handler({ command: 'ipfs-cid', args: `inspect ${HELLO_CID}`, channelId: 'c', actorId: 'a', room: PUBLIC_ROOM });
  assert.equal(elsewhere.refused, true, 'an SDK context naming another channel than the room is refused');
  assert.equal(elsewhere.reason, 'channel-mismatch');
  // Other errors still surface: a public room with a CIDv0 is a usage error, not a refusal.
  assert.throws(() => respondToIpfsCidCommand({ args: 'inspect QmbWqxBEKC3P8tqsKc98xmWNzrzDtRLMiMPL8wBuTGsMnR', room: PUBLIC_ROOM }), codeOf('IPFS_CID_V0_REFUSED'));

  // Over a signed webhook, a room-less command.invoked answers with the refusal.
  const handler = createIpfsPublicDriveWebhookHandler({ secret: SECRET });
  const harness = createExtensionTestHarness({ secret: SECRET, handler, nowSeconds: 1_764_700_000 });
  const delivery = await harness.sendWebhook({
    event: 'command.invoked',
    deliveryId: 'ipfs_cmd_1',
    payload: { command: 'ipfs-cid', args: `inspect ${HELLO_CID}`, channelId: 'c', actorId: 'a' },
  });
  assert.equal(delivery.response.result.refused, true);
  assert.equal(harness.recordedCalls.length, 0);
});

test('artifact.published posts a checked Experimental card for public rooms and refuses everything else', async () => {
  const handler = createIpfsPublicDriveWebhookHandler({
    secret: SECRET,
    gatewayOrigin: 'https://ipfs.example.org',
  });
  const harness = createExtensionTestHarness({ secret: SECRET, handler, nowSeconds: 1_764_700_000 });

  await harness.sendWebhook({
    event: 'artifact.published',
    deliveryId: 'ipfs_deliv_1',
    payload: {
      room: PUBLIC_ROOM,
      artifact: { name: 'Guide <script>x</script> **public**.md', cid: HELLO_CID, contentBase64: Buffer.from('hello world').toString('base64') },
    },
  });
  await harness.sendWebhook({
    event: 'artifact.published',
    deliveryId: 'ipfs_deliv_2',
    payload: { room: PUBLIC_ROOM, artifact: { name: 'Vide', cid: EMPTY_CID, sha256: EMPTY_SHA256 } },
  });
  assert.equal(harness.recordedCalls.length, 2);
  const first = harness.recordedCalls[0].body;
  // Delivered to the verified room's own channel, never to a fallback.
  assert.equal(first.channelId, 'chan_commons');
  assert.equal(harness.recordedCalls[1].body.channelId, 'chan_commons');
  assert.ok(String(first.text).startsWith(EXPERIMENTAL_BADGE));
  assert.ok(String(first.text).includes(`ipfs://${HELLO_CID}`));
  assert.ok(String(first.text).includes(`https://ipfs.example.org/ipfs/${HELLO_CID}`));
  assert.ok(!String(first.text).includes('<script>'));
  assert.equal(first.blocks[0].verifiedBy, 'content');
  assert.equal(first.blocks[0].experimental, true);
  assert.equal(harness.recordedCalls[1].body.blocks[0].verifiedBy, 'sha256');

  const refusedRooms = [
    { ...PUBLIC_ROOM, audience: 'listed' },
    { ...PUBLIC_ROOM, isDirect: true },
    { ...PUBLIC_ROOM, creationContent: { 'io.kodera.room.confidential': 'io.kodera.mls.v1' } },
    { ...PUBLIC_ROOM, confidential: 'io.kodera.mls.v1' },
    { ...PUBLIC_ROOM, visibility: 'restricted' },
    { ...PUBLIC_ROOM, denied: ['user_1'] },
    { audience: 'all', denied: [], roomBoundary: 'community' },
    { ...PUBLIC_ROOM, denied: undefined },
    { ...PUBLIC_ROOM, denied: null },
    undefined,
  ];
  let seq = 10;
  for (const room of refusedRooms) {
    await assert.rejects(
      harness.sendWebhook({
        event: 'artifact.published',
        deliveryId: `ipfs_deliv_${(seq += 1)}`,
        payload: { room, artifact: { name: 'Secret', cid: HELLO_CID, contentBase64: Buffer.from('hello world').toString('base64') } },
      }),
      codeOf('IPFS_ROOM_REFUSED')
    );
  }
  assert.equal(harness.recordedCalls.length, 2, 'a refused room posts nothing');
});

test('buildIpfsArtifactCard refuses tampered, unverifiable and malformed artifacts', () => {
  const base = { room: PUBLIC_ROOM };
  assert.throws(
    () => buildIpfsArtifactCard({ ...base, artifact: { cid: HELLO_CID, contentBase64: Buffer.from('hello worle').toString('base64') } }),
    codeOf('IPFS_CID_MISMATCH')
  );
  assert.throws(
    () => buildIpfsArtifactCard({ ...base, artifact: { cid: HELLO_CID, sha256: EMPTY_SHA256 } }),
    codeOf('IPFS_CID_MISMATCH')
  );
  assert.throws(() => buildIpfsArtifactCard({ ...base, artifact: { cid: HELLO_CID } }), codeOf('IPFS_ARTIFACT_UNVERIFIED'));
  assert.throws(
    () => buildIpfsArtifactCard({ ...base, artifact: { cid: EMPTY_DAG_PB_CID, sha256: EMPTY_SHA256 } }),
    codeOf('IPFS_CID_CODEC_UNVERIFIABLE')
  );
  assert.throws(
    () => buildIpfsArtifactCard({ ...base, artifact: { cid: HELLO_CID, contentBase64: 'aGVsbG8gd29ybGQ' } }),
    codeOf('IPFS_ARTIFACT_ENCODING')
  );
  assert.throws(
    () => buildIpfsArtifactCard({ ...base, gateway: 'https://nas.local', artifact: { cid: EMPTY_CID, sha256: EMPTY_SHA256 } }),
    codeOf('SSRF_FORBIDDEN_HOST')
  );
  assert.equal(sanitizeArtifactName('[x](javascript:alert(1)) `y`‮', 'f'), 'xjavascript:alert1 y');
  assert.equal(sanitizeArtifactName(42, 'fallback'), 'fallback');
});

test('artifact.published delivers only to the verified room channel: a mismatch posts nothing', async () => {
  const content = Buffer.from('hello world').toString('base64');
  const handler = createIpfsPublicDriveWebhookHandler({ secret: SECRET });
  const harness = createExtensionTestHarness({ secret: SECRET, handler, nowSeconds: 1_764_700_000 });
  // A signed event with a public room cannot carry its card into an unchecked channel.
  await assert.rejects(
    harness.sendWebhook({
      event: 'artifact.published',
      deliveryId: 'ipfs_mismatch_1',
      payload: { room: PUBLIC_ROOM, channelId: 'chan_secret', artifact: { name: 'x', cid: HELLO_CID, contentBase64: content } },
    }),
    (err) => err instanceof ExtensionSdkError && err.code === 'IPFS_ROOM_REFUSED' && err.reason === 'channel-mismatch'
  );
  for (const [deliveryId, room] of [
    ['ipfs_mismatch_2', { ...PUBLIC_ROOM, channelId: undefined }],
    ['ipfs_mismatch_3', { ...PUBLIC_ROOM, channelId: '' }],
    ['ipfs_mismatch_4', { ...PUBLIC_ROOM, id: 'chan_secret' }],
  ]) {
    await assert.rejects(
      harness.sendWebhook({ event: 'artifact.published', deliveryId, payload: { room, artifact: { name: 'x', cid: HELLO_CID, contentBase64: content } } }),
      codeOf('IPFS_ROOM_REFUSED')
    );
  }
  assert.equal(harness.recordedCalls.length, 0, 'a mismatched or unnamed channel posts nothing');

  // A matching payload.channelId is accepted and the post goes to the room's channel.
  await harness.sendWebhook({
    event: 'artifact.published',
    deliveryId: 'ipfs_match_1',
    payload: { room: PUBLIC_ROOM, channelId: 'chan_commons', artifact: { name: 'x', cid: HELLO_CID, contentBase64: content } },
  });
  assert.equal(harness.recordedCalls.length, 1);
  assert.equal(harness.recordedCalls[0].body.channelId, 'chan_commons');

  // An installation pinned to one channel refuses every other room, public or not.
  const pinned = createIpfsPublicDriveWebhookHandler({ secret: SECRET, channelId: 'chan_pinned' });
  const pinnedHarness = createExtensionTestHarness({ secret: SECRET, handler: pinned, nowSeconds: 1_764_700_000 });
  await assert.rejects(
    pinnedHarness.sendWebhook({
      event: 'artifact.published',
      deliveryId: 'ipfs_pinned_1',
      payload: { room: PUBLIC_ROOM, artifact: { name: 'x', cid: HELLO_CID, contentBase64: content } },
    }),
    (err) => err instanceof ExtensionSdkError && err.code === 'IPFS_ROOM_REFUSED' && err.reason === 'channel-mismatch'
  );
  const pinnedCommand = await pinnedHarness.sendWebhook({
    event: 'command.invoked',
    deliveryId: 'ipfs_pinned_cmd_1',
    payload: { command: 'ipfs-cid', args: `inspect ${HELLO_CID}`, room: PUBLIC_ROOM },
  });
  assert.equal(pinnedCommand.response.result.refused, true);
  assert.equal(pinnedCommand.response.result.reason, 'channel-mismatch');
  assert.equal(pinnedHarness.recordedCalls.length, 0);
  assert.throws(() => createIpfsPublicDriveWebhookHandler({ secret: SECRET, channelId: '' }), codeOf('IPFS_CONFIG_INVALID'));
  assert.throws(
    () => buildIpfsArtifactCard({ room: PUBLIC_ROOM, artifact: { cid: HELLO_CID, contentBase64: content } }, { channelId: 'chan_pinned' }),
    codeOf('IPFS_ROOM_REFUSED')
  );
});

test('validateIpfsGatewayOrigin checks credentials itself, independently of the SDK', () => {
  for (const input of ['https://user@ipfs.example.org', 'https://:pass@ipfs.example.org', 'https://user:pass@ipfs.example.org/']) {
    // The extension's own check answers, before the SDK's ("Endpoint URL must not …") is reached.
    assert.throws(
      () => validateIpfsGatewayOrigin(input),
      (err) => codeOf('SSRF_EMBEDDED_CREDENTIALS')(err) && err.message === 'Gateway origin must not embed credentials.',
      input
    );
  }
  // One trailing dot is the DNS root of a valid name, and normalizes away.
  assert.equal(validateIpfsGatewayOrigin('https://ipfs.example.org./'), 'https://ipfs.example.org');
});
