# Decisions

Numbered, dated, append-only.

- **D1 (2026-12-26) Stack: Kotlin + Jetpack Compose, single `app` module, minSdk 26, target 35.**
  Native Android was the user's request. Compose keeps the two views simple. One module is
  enough until the backend lands.
- **D2 (2026-12-26) Storage: JSON files via kotlinx.serialization, not Room.**
  The data is small: one programme and a few dozen results. JSON matches the import format
  and the future upload payload. Writes are atomic (temp file + rename). Revisit if querying grows.
- **D3 (2026-12-26) Task state lives on the cloud Spec Server** (project `elastic-trainer`, writer role,
  enrolled from a single-use link the user gave). SPEC.md is the /export mirror. The backlog was seeded
  with individual POSTs, not /import (/import silently overwrites).
- **D4 (2026-12-26) The session engine is a pure Kotlin state machine with injected time.**
  This makes timing and rep counting deterministically testable. The ViewModel ticks it.
- **D5 (2026-12-26) Upload keep-list.** Only `ResultExport.UPLOAD_FIELDS` may leave the device,
  enforced by a test. Peer agents recommended deciding this before the backend exists.
- **D6 (2026-12-26) No auto-commit hook** (the agent-harness has one). The user asked for atomic
  commits, and a peer reported that the hook landed unreviewed work.
