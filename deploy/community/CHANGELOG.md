# Community stack changelog

Status: Active

## Unreleased

- Validate relay certificates beside generated stacks and reject relay hostnames
  already used by the web or call-signalling endpoints before maintenance.
- Bind relay UDP replies to the relay address; document stopping services before
  changing port bindings and reject unsafe wildcard certificate matches.
- Add an optional embedded call relay for filtered networks, with TLS on a
  dedicated address at port 443. The default installation keeps its existing
  ports and needs no relay certificate.
- Refuse invalid relay certificates and linked certificate paths before upgrade
  maintenance begins; exclude relay material from Docker build contexts.
