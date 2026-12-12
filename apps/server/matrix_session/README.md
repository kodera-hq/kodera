# `matrix_session`: the Matrix session exchange for native clients

Status: Dark. The code ships in Core's image; no VM runs the process until the enablement slices (E1, FL4, FL5) deliver a tenant's flag. Decision record: [SRV-ADR-0027](../docs/adr/0027-matrix-session-exchange-for-native-clients.md); slices: [B1 implementation plan](../../../docs/mobile/b1-implementation-plan.md) (M1 to M3).

One process per tenant VM, a sibling of `room_access`. It turns a native client's Keycloak ID token into a Matrix session on the tenant's own Synapse, without a browser round trip. It imports nothing from Django or `apps/`.

## Trust model

- **It holds no credential.** No signing key, no Synapse administrator token, no Matrix account, no Core credential, no LiveKit key. It parses attacker-supplied tokens, so it is given nothing that could sign a login on its own. Its configuration has no setting for a credential, any `MATRIX_SESSION_*` variable outside the table below stops the process, and so does any credential-shaped `KODERA_*`, `SYNAPSE_*` or `LIVEKIT_*` variable (a name with a `TOKEN`, `KEY`, `SECRET`, `SEED`, `PASSWORD`, `PASSPHRASE`, `CREDENTIAL` or `PRIVATE` part, such as `KODERA_SYNAPSE_ADMIN_TOKEN` or `KODERA_EXCHANGE_SIGNING_KEY`). The message names the variable, never its value.
- **The tenant agent signs.** The service asks the agent, over a Unix socket shared only by the two processes, to `admit` a verified ID token. The agent returns a short-lived login assertion, which the service presents to Synapse as it is. The service can neither sign nor alter one, and never returns or logs it.
- **One issuer.** The service admits exactly one Kodera-operated Keycloak realm. Zero or several stop the process.
- **The client's address** comes only from the `X-Forwarded-For` header a configured edge address sends, and is forwarded to Synapse on the internal listener that trusts it (`x_forwarded` on port 8008). A client-supplied value never reaches Synapse.

## Endpoints

| Listener | Route | Answer |
|---|---|---|
| Exchange (`MATRIX_SESSION_BIND`:`MATRIX_SESSION_PORT`), published by the edge on the homeserver's client-API origin only while the flag is on | `POST /_kodera/matrix/session` | `200` with `user_id`, `device_id`, `access_token`, `refresh_token`, `expires_in_ms`; or a problem document (`matrix-session.openapi.yaml`) |
| | `POST /_kodera/matrix/session/sign-out` | `204` only once the agent confirms the installation's `app` and `notifications` devices and their pushers gone; otherwise `503` |
| Health (`MATRIX_SESSION_HEALTH_BIND`:`MATRIX_SESSION_HEALTH_PORT`), internal only, never published by the edge | `GET /health` | `200 {"status": "ok"}` with `Cache-Control: no-store` while the process serves. Every other request is `404` or `405`. It reveals no configuration |

The agent's outcomes map to answers: `ready` to the Synapse login; `not-ready` to `409` (`Retry-After: 30`); `signed-out` to `409` with `Retry-After: max(1, watermark + 31 − min(now, iat))` seconds on the VM's clock; `ended` to `403`; `replayed` to `401`; `unavailable`, an unreachable or silent agent, and any malformed answer (a `ready` whose user ID is not a well-formed Matrix user ID included, refused before the login budget is charged) to `503` (`Retry-After: 15`). On `/sign-out`, only `done` is `204`: every other agent answer, `replayed` included, is `503` (`Retry-After: 15`), which the client retries once with a fresh ID token; a sign-out's `401` comes only from the ID-token verification before the agent is reached.

The login is `POST /_matrix/client/v3/login` with `type: org.matrix.login.jwt`, the assertion, `refresh_token: true`, the derived `device_id` and, when the client sent one, `initial_device_display_name`. It carries only `Content-Type`, `Accept`, `Content-Length` and `X-Forwarded-For`, goes directly to the configured URL (no environment proxy, no redirect) and has one 20 s deadline. Past it the answer is `503` and no token is delivered, and a login worker that reaches Synapse only after the deadline (a slow resolver or connect) sends nothing. A Synapse `429` is always passed on as `429`, with its `retry_after_ms` (or `Retry-After` in seconds) rounded up to whole seconds and honoured however long, capped only at 2³¹ − 1 seconds; when Synapse gives no wait this service can read, `Retry-After` is 15. Every other Synapse answer, and a `200` whose `user_id`, `device_id`, tokens or `expires_in_ms` do not match, is `503`.

## Configuration

Read once from the environment at start. An invalid value stops the process with status 2; the message names the setting, never its value.

| Variable | Required | Default | Meaning |
|---|---|---|---|
| `MATRIX_SESSION_ISSUER` | yes | — | The one `https` issuer URL of the organisation's Keycloak realm, on a DNS host. Zero or several entries are refused |
| `MATRIX_SESSION_SERVER_NAME` | yes | — | The homeserver's lower-case server name: DNS labels of at most 63 characters that neither start nor end with `-`, with an optional port from 1 to 65535; an input of the `device_id` derivation |
| `MATRIX_SESSION_SYNAPSE_URL` | yes | — | `http(s)://host[:port]`, with no path, not even `/`, of the Synapse listener that trusts `X-Forwarded-For`, on the VM's internal network (`http://synapse:8008`). The host must be on the VM: a single-label name (a Compose service such as `synapse`, or `localhost`), a name under `.internal`, `.local` or `.localhost`, or a loopback or RFC 1918 IPv4 literal. A public name or address is refused, so the assertion and the client's address never leave the VM |
| `MATRIX_SESSION_AGENT_SOCKET` | yes | — | Absolute path of the tenant agent's exchange socket |
| `MATRIX_SESSION_TRUSTED_EDGES` | yes | — | Comma-separated IP addresses of the edge, the only peers whose `X-Forwarded-For` is read |
| `MATRIX_SESSION_BIND` | no | `127.0.0.1` | The exchange listener's IP address: one loopback or private IPv4 or IPv6 address, never public and never unspecified (`0.0.0.0`, `::`) |
| `MATRIX_SESSION_PORT` | no | `8097` | The exchange listener's port |
| `MATRIX_SESSION_HEALTH_BIND` | no | `127.0.0.1` | The health listener's IP address: one loopback or private IPv4 or IPv6 address, never unspecified |
| `MATRIX_SESSION_HEALTH_PORT` | no | `8098` | The health listener's port; never the exchange's |

## Running

```sh
python -m matrix_session
```

`SIGTERM` or `SIGINT` stops both listeners and exits with status 0. A listener that cannot bind exits with status 1.

## Logging

One JSON completion record per answer (`matrix_session.server`), plus one record per agent or Synapse failure (`matrix_session.agent`, `matrix_session.synapse`) carrying a fixed cause and, for Synapse, its status code. Never logged: the `Authorization` header, any token, the assertion, the `installation_id`, a request or response body, the socket path, or an upstream's raw text. No record carries `exc_info`.

## Modules

| Module | Role |
|---|---|
| `server.py` | The bounded HTTP transport, the order of checks, the device lock |
| `id_token.py`, `jwks.py` | ID token verification and the issuer's key cache (IC-8) |
| `limits.py`, `device.py`, `problems.py`, `logging.py` | Rate limits, `device_id` derivation, problem documents, the completion record |
| `agent_client.py` | The agent's socket: framing, deadline, outcome mapping |
| `synapse_login.py` | The JWT login at Synapse |
| `config.py`, `__main__.py` | Settings, the entry point and the health listener |
