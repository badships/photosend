# PhotoSend

> **Early Work in Progress (Pre-v0.1)** — Architecture and initial implementation are underway.

**PhotoSend** is a minimal, direct photo & video sync tool across ecosystems: push camera media from mobile devices (Android, and later iOS) directly over LAN or Tailscale to a receiver on macOS, Windows, Linux, or NAS — with native **Apple Photos (iCloud) + Live Photo** import on macOS and universal **local folder** sinks everywhere else.

## Design Principles

- **End-to-end single hop**: Mobile sender straight to receiver. No cloud storage, no accounts, no middleman container required.
- **One-way receiver-is-truth**: Each receiver maintains an independent fingerprint ledger. Deleted photos on the receiving side never resurrect.
- **Two universal sinks**:
  1. **Apple Photos (macOS)**: Native PhotoKit ingestion (silent, zero Apple ID login spoofing), including lossless Android Motion Photo to native Apple Live Photo conversion.
  2. **Local Folder (macOS / Windows / Linux / NAS)**: Atomic move with preserved original capture timestamps — drop directly into OneDrive, Google Drive, Dropbox, Immich External Library, or any NAS backup folder.
- **Network delegated to LAN / Tailscale**: No built-in public internet exposure, reverse proxy, or certificate gymnastics.

See [docs/v0.1-architecture.md](docs/v0.1-architecture.md) for the v0.1 architecture and scope.
