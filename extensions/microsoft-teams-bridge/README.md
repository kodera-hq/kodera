# Microsoft Teams Channel & Meeting Bridge (`io.kodera.ext.microsoft-teams-bridge`)

Status: Reference implementation (`Apache-2.0`). Exercised offline against synthetic fixtures via `@kodera/extension-sdk`; no external provider credentials or hosted accounts are configured in this repository.

## Capabilities

- Validates `manifest.json` (`kodera.extension.v1`) and enforces HTTPS-only anti-SSRF URL validation on Teams thread and meeting deep links (`teams.microsoft.com`).
- Strips active HTML (`<script>`, `<style>`, `<iframe>`, `<svg>`) and neutralizes broadcast mentions (`@channel`, `@team`, `@everyone`, `@room`) before formatting Kodera channel or thread cards.
- Verifies constant-time `t=...,v1=...` HMAC-SHA256 signatures with bounded replay protection (`MAX_REPLAY_ENTRIES = 4096`) and refuses relaying into confidential end-to-end encrypted channels.
