# PhotoSend Contributor Guide

This document defines the engineering conventions, architectural boundaries, verification commands, and contribution guardrails for the public PhotoSend repository.

## Source-of-Truth Documents

- [docs/v0.1-architecture.md](docs/v0.1-architecture.md) — Architecture, component split, v0.1 product scope, and explicit non-goals. Do not create a separate `docs/PRODUCT.md`.
- [docs/protocol-v0.1.md](docs/protocol-v0.1.md) — Authoritative HTTP/1.1 + JSON Wire Protocol v0.1 contract shared by receiver and mobile senders.

Keep architecture and protocol docs in sync whenever a change alters wire fields, validation rules, error codes, or scope boundaries.

## Repository Layout

- `server/` — Cross-platform receiver written in Go + MyGo (core sync engine, pairing & device auth, chunked upload staging, SQLite anti-resurrection ledger, and `Destination` sinks).
  - `server/internal/protocol/` — Pure Go standard library wire protocol types, constants, and validation helpers (zero external runtime dependencies).
  - `server/native/applephotos/swift/` — macOS in-process Swift native module (PhotoKit import & Motion Photo → Live Photo assembly) when present.
- `android/` — Pure native Kotlin Android sender using Gradle Wrapper (when present).
- `docs/` — Architecture and protocol specifications.
- `.github/workflows/ci.yml` — Public CI pipeline running exclusively on GitHub-hosted cloud runners.

## Tech Stack & Hard Boundaries

### Receiver (`server/`)

- **Language & Desktop Framework**: Go + MyGo, pinned to `github.com/egoist/mygo v1.0.0-beta.18` (invoked through `go tool mygo`).
- **Build Mode**: `CGO_ENABLED=0` for desktop and server builds and standard unit tests.
- **Ledger Storage**: Pure-Go SQLite via `modernc.org/sqlite v1.64.0`. Do not introduce CGO-dependent SQLite drivers.
- **macOS Native Integration**: PhotoKit access and native Live Photo assembly use a thin MyGo `//mygo:native` Swift module inside `server/native/applephotos/swift/` so Photos permissions belong cleanly to `PhotoSend.app`.
- **Core / UI Decoupling**: The receiver core (HTTP listener, pairing & device auth, chunked upload staging, fingerprint ledger, and `Destination` interface implementations) MUST remain completely decoupled from the MyGo desktop tray UI so a headless CLI or NAS wrapper can reuse the exact same core unchanged.

### Mobile Sender (`android/`)

- **Pure Native Only**: Kotlin + Gradle Wrapper using first-class Android media, location, and foreground notification APIs.
- **No MyGo Mobile Bridge**: Do not introduce MyGo mobile bindings or experimental cross-platform bridges in `android/`.

### Wire Protocol & Transport

- Implement strictly against [docs/protocol-v0.1.md](docs/protocol-v0.1.md).
- Plain HTTP/1.1 + Bearer token authentication is strictly restricted on senders to RFC 1918 private LAN (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`), loopback (`127.0.0.0/8`), and Tailscale (`100.64.0.0/10`, `*.ts.net`). Public IPs and non-`*.ts.net` domains must be rejected by the sender.
- Keep `original_sha256` (unstripped original file hash, anti-resurrection ledger key) distinct from `payload_sha256` (uploaded wire bytes hash, used for integrity verification).

## Local Build, Check, and Test Commands

Run commands from the repository root once the corresponding directories exist:

### Receiver (`server/`)

```sh
cd server && CGO_ENABLED=0 go test ./...
cd server && CGO_ENABLED=0 go build ./...
cd server && go tool mygo vet
```

> Note: `mygo vet` accepts an optional directory argument (default `.`). Do **not** pass `./...` to `go tool mygo vet`.

On CGO-capable hosts (such as Linux CI), also run the race detector:

```sh
cd server && go test -race ./...
```

### macOS Native Module (when `server/native/applephotos/swift/Package.swift` exists)

```sh
cd server/native/applephotos/swift && swift test
```

### Android Sender (when `android/gradlew` exists)

```sh
cd android && ./gradlew testDirectDebugUnitTest testPlayDebugUnitTest verifyPlayManifestNoInstallPackages assembleDirectDebug assemblePlayDebug assembleDirectRelease assemblePlayRelease bundlePlayRelease
```

To package local release artifacts (direct APK, Play AAB, and SHA-256 checksums) into `dist/`:

```sh
bash scripts/release-android.sh
```

> Note: Set all four signing environment variables (`ANDROID_KEYSTORE_PATH`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`) for a signed release, or leave all four unset for an unsigned verification build. Partial or blank values fail immediately.

## Public Repository CI Discipline

- `.github/workflows/ci.yml` MUST run exclusively on GitHub-hosted runners (`ubuntu-latest` and `macos-latest`).
- Top-level workflow permissions must remain `permissions: contents: read`.
- Pull request workflows run builds and unit tests only with zero repository secrets and no artifact uploads.
- Never attach self-hosted runners to this public repository.

## Example Data & Privacy Hygiene

- Never commit real private network addresses, machine names, personal network topologies, credentials, or device tokens in code, tests, fixtures, documentation, or commit messages.
- Use generic private/Tailscale examples (such as `192.168.1.20` and `100.64.0.10`) or RFC 5737 documentation ranges (such as `198.51.100.1`) in examples and test cases.

## Explicit Prohibitions

Do **not** implement or introduce any of the following in this repository:

- Self-signed TLS/CA certificate management, reverse proxy setup, DDNS, or public internet exposure.
- Deleting original photos or videos on the sender device.
- User accounts, cloud storage, cloud relay servers, billing/monetization code, or third-party cloud/photo APIs (such as OneDrive, Google Drive, Dropbox, or Immich APIs).
- Aggressive OEM background keep-alive workarounds on mobile senders.
- Ledger viewer, single-item un-delete, or manual "regret re-upload" UI (receiver deletion is permanent by design).
- Changing or replacing the repository's MIT `LICENSE` file or introducing incompatible licensing/distribution terms without explicit instruction from repository maintainers.
