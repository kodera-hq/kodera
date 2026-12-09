# Community stack changelog

Status: Active

## Unreleased

- Add an optional embedded call relay for filtered networks, with TLS on a
  dedicated address at port 443. The default installation keeps its existing
  ports and needs no relay certificate.
- Refuse invalid relay certificates and linked certificate paths before upgrade
  maintenance begins; exclude relay material from Docker build contexts.
- Run the native callback confirmation contract when either client's callback
  implementation changes.
