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
configuration: `docker-compose.yml`, `docker-compose.turn.yml`, `Caddyfile`, `livekit.yaml`,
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

The generated stack leaves the call relay disabled. To opt in, follow
[`deploy/community/README.md`, "Calls on filtered networks"](../../deploy/community/README.md#calls-on-filtered-networks).
The shipped override requires two distinct host IPv4 addresses, Compose 2.24.4 or
newer and operator-provisioned regular certificate files in the generated directory's
`turn-certs/`. From the source checkout, run
`python3 scripts/ci/check-community-deploy.py --compose /path/to/workspace/docker-compose.yml --preflight /path/to/workspace/.env`.
The checker accepts the generator's exact source-path rewrite and checks the
certificates beside that generated Compose file. `KODERA_SOURCE_DIR` must name
the checkout running the checker. Apply the override
last with `-f docker-compose.turn.yml` after preflight. It routes the relay's
advertised TLS port 443 directly to LiveKit and changes Caddy to the web address.
The disabled default adds no ports or certificate mount. Do not copy certificate
material into the source checkout's Docker build contexts.

The generator fills only the secrets it may draw at random (including a random
preflight placeholder for `ROOM_ACCESS_MATRIX_TOKEN`, which you replace with the
issued `@kodera-rooms:<domain>` Synapse access token once Synapse is running).
Credentials that an external service or enrollment command issues beforehand (the
tenant agent's token, the identity provider's `synapse` client secret) are left
empty, as are the canonical Community settings: a generated directory is an isolated
self-host. Matrix sign-in therefore stays off until you set
`KODERA_SYNAPSE_OIDC_ISSUER` and `KODERA_SYNAPSE_OIDC_CLIENT_SECRET` (see
`deploy/community/README.md`, "Matrix sign-in").

Once sign-in is configured, `configure_synapse.py` writes `sso.client_whitelist`
with only the HTTPS `/espace/callback?` URL on each configured web origin. Each
grant ends with `?` so similarly named paths cannot match. Grants are rewritten
on every start, so removing an optional web origin revokes its callback on an
existing volume too, and any old native grants are revoked.
Native apps keep Synapse's confirmation page until SRV-ADR-0027 lands (planned
native session exchange; apps/server/docs/adr/0027-matrix-session-exchange-for-native-clients.md,
in review). Whitelisting a custom scheme would let another app on the device
obtain a sign-in without the member seeing it.

For an existing generated stack, copy the updated `assets/configure_synapse.py`
into its directory and re-run configuration by recreating Synapse with
`docker compose up -d --force-recreate synapse`, using the same Compose files as
at startup, to apply the bounded web callbacks and revoke persisted native grants.
Updating the source checkout alone does not update the generated copy or the
running configuration.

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
