# create-kodera

Status: Local pre-release package; not published to a registry

A Node-only configuration generator and explicit Cloud claim client. Its `engines`
range is `^22.22.2 || ^24.15.0 || >=26.0.0`, so `23.x` and `25.x` are refused. Runtime
uses only the Node standard library; no install or build step is needed to run the
checked-out executable.

```sh
node packages/create-kodera/bin/create-kodera.mjs --selftest
node packages/create-kodera/bin/create-kodera.mjs --self-host \
  --domain chat.example.org --oidc-issuer https://id.example.org/realms/studio \
  --oidc-client-id console --template audiovisual-production --dry-run
```

For a real generated directory, also supply `--trust-file public-trust.json`,
`--source-dir /path/to/community-checkout` and `--output-dir /new/directory`.
The external issuer trust registry must contain public keys, a generation label
and a future expiry. No identity provider or signing trust is invented. The new
output directory contains a mode-0600 environment file, portable Compose assets
and a template intent manifest. Secrets never appear in stdout. Existing directories
are refused. The source checkout is needed to build the actual Community runtime
images; this generator neither publishes images nor runs Docker. An operator starts
Compose explicitly from the generated directory. The template manifest is a
provisioning intent; it does not assert that remote channels already exist, and
the extensions it names are reference implementations that nothing installs.

## One stack, one source

The Compose assets in `assets/` are copies of `deploy/community`, never a second
configuration: `docker-compose.yml`, `Caddyfile`, `livekit.yaml`,
`configure_synapse.py` and `.env.example`. `assets.manifest.json` lists them and the
single rewrite a generated directory needs: build contexts point at
`KODERA_SOURCE_DIR`, because the directory sits outside the checkout. So a generated
stack has the same hardening as `deploy/community`: Synapse on PostgreSQL,
federation closed, rate limits, no public route to the agent API.

```sh
npm --workspace create-kodera run sync-assets    # after changing deploy/community
npm --workspace create-kodera run check-assets   # refuses a copy that differs
```

`npm --workspace create-kodera test` and `scripts/ci/check-community-deploy.py`
both refuse a drifted, missing or unlisted asset, and a manifest that admits
another difference.

The generator fills only the secrets it may draw at random (including a random
preflight placeholder for `ROOM_ACCESS_MATRIX_TOKEN`, which you replace with the
issued `@kodera-rooms:<domain>` Synapse access token once Synapse is running).
Credentials that an external service or enrollment command issues beforehand (the
tenant agent's token, the identity provider's `synapse` client secret) are left
empty, as are the canonical Community settings: a generated directory is an isolated
self-host. Matrix sign-in therefore stays off until you set
`KODERA_SYNAPSE_OIDC_ISSUER` and `KODERA_SYNAPSE_OIDC_CLIENT_SECRET` (see
`deploy/community/README.md`, "Matrix sign-in").

TURN is recommended for filtered networks and defaults off (`LIVEKIT_TURN_ENABLED=false`),
including on upgrades without certificates. Run `mkdir -p turn-certs` before the
first start so Docker does not create it root-owned. Before enabling it, copy a trusted
certificate for
`KODERA_DOMAIN` as `turn-certs/fullchain.pem` and its matching key as
`turn-certs/privkey.pem` beside the generated Compose file. Embedded TURN terminates
TLS on 5349/tcp and also uses 3478/udp. The inclusive relay range is configured by
`LIVEKIT_TURN_RELAY_RANGE_START` / `LIVEKIT_TURN_RELAY_RANGE_END` (51000–51200 by
default, 201 allocations at most; allow headroom for several per participant).
The Docker mapping is literal; widening requires a local Compose override and a
matching firewall change. These host ports are reserved even with TURN off; free
them before upgrading to avoid preventing LiveKit from starting. Copy renewed
files in a deploy hook instead of linking outside `turn-certs/`.
The generator does not issue or renew certificates. See
[`deploy/community/README.md`, "Call relay"](../../deploy/community/README.md#call-relay)
for permissions, renewal and filtered-network verification.

Set `LIVEKIT_TURN_ENABLED=true` after provisioning. Always run the preflight
command printed in the generated README before starting: it refuses missing, empty
or unreadable certificate/key files before services start. Certificate contents
and compatibility are validated by LiveKit at startup.

## Templates

`audiovisual-production`, `tech-studio`, `b2b-advisory`, `public-sector`,
`proximity` and `community`, the definitions of
`deploy/community/workspace-templates.json`. `crisis-cell` is a permanent alias of
`proximity`: it stays accepted and selects the same template, and the intent
manifest and the Cloud request then carry `proximity`.

`--cloud --org Cinema --template audiovisual-production --dry-run` prints a stable
request plan without allocating a tenant. A real allocation requires an explicit
HTTPS Core `--api-url` ending at its API base, for example `/api/v1`, and optionally
`--token-file` pointing to a standalone access-token file, never an environment file.
The endpoint is `/workspaces/instant-claim`. `--idempotency-key` allows checking the
same intent after an uncertain response. Redirects are refused; requests have a
2500ms timeout, including response-body reads. No automatic Cloud retry is made.

After the official package is published, its two bin names are `create-kodera` and
`kodera-deploy`. Commands shown in the console are previews; they do not download
or execute a registry package. No registry publication occurs in this lane.
