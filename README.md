# PhotoSend

Minimal, direct photo and video sync across ecosystems. Send camera media from Android directly over your local network or Tailscale to a receiver on macOS, with native **Apple Photos (iCloud) + Live Photo** import and a universal **Local Folder** sink.

No cloud storage. No accounts. No subscriptions. Your phone originals are never deleted.

[Download](https://badships.com/photosend) · [Releases](https://github.com/badships/photosend/releases) · [Architecture](docs/v0.1-architecture.md) · [Protocol](docs/protocol-v0.1.md) · [License](LICENSE) · [中文简览](#中文简览)

---

## Why PhotoSend

- **Lossless Motion Photo → Apple Live Photo**: Android Motion Photos are converted in-process on macOS to native Apple Live Photos and imported silently into Apple Photos / iCloud (with safe static fallback for unrecognized variants).
- **~1-second Day-1 skip**: Choose *Sync new photos only* on first pairing to capture a zero-disk-read, zero-network local dual-key snapshot in Android — start syncing only new shots right away without scanning or uploading your old library.
- **One-way anti-resurrection**: Each receiver maintains its own independent SQLite SHA-256 fingerprint ledger. Deleting a photo on the receiver (or in iCloud) never causes it to be re-uploaded, and originals on your phone are never touched.
- **Single-hop LAN / Tailscale direct**: Transfers run straight from sender to receiver over your private LAN or Tailscale — zero cloud relay, zero accounts, zero subscriptions. Supports two sinks: **Apple Photos** (macOS) and **Local Folder** (atomic move with preserved capture timestamps, architecture-ready for cross-platform receivers).

---

## Download & Install

- **Official download page**: [https://badships.com/photosend](https://badships.com/photosend)
- **GitHub Releases**: [https://github.com/badships/photosend/releases](https://github.com/badships/photosend/releases)

### Android Distribution Channels (`direct` vs. `play`)

| Channel | Where to get it | In-app update check & APK install |
| --- | --- | --- |
| `direct` | Official download page & GitHub Releases | Includes in-app update check and direct APK installation capability. |
| `play` | Google Play | Follows Play Store policy; omits in-app APK installation permission and updates through the store. |

---

## Quick Start (3 Steps)

1. **Start the receiver**: Download, open `PhotoSend.app` on macOS (menu bar app), and choose your destination — **Apple Photos** (default) or **Local Folder**.
2. **Pair your phone**: Open PhotoSend on Android and scan the pairing QR code shown by the receiver. On the same LAN or with Tailscale enabled, the endpoint is auto-detected — no manual address entry required.
3. **Choose folders & Day-1 mode**: Confirm your camera folders (defaults to `DCIM/Camera`), select **Sync new photos only** (recommended) or **Sync all existing photos**, and start syncing.

---

## FAQ

### What port does the receiver listen on?

By default, the receiver listens on **`0.0.0.0:47831`** (TCP **`47831`**). You can override the listen address with the `--listen` flag or the `PHOTOSEND_LISTEN` environment variable (supported by the macOS receiver) when configuring a firewall or Tailscale ACL.

Example generic private/Tailscale endpoints: `192.168.1.20:47831` or `100.64.0.10:47831`.

### Why does macOS show a warning on first launch?

- **Official releases** downloaded from `https://badships.com/photosend` or [GitHub Releases](https://github.com/badships/photosend/releases) are signed and Apple-notarized, so they open normally on macOS without bypassing Gatekeeper.
- **Local source builds / unsigned binaries** are not notarized by Apple, so macOS Gatekeeper will block them with an unidentified-developer warning. Only run unsigned builds you compiled yourself or explicitly verify and trust; do not disable system protections globally for unknown binaries.

### How is privacy and transport security handled?

- Plain HTTP/1.1 with a high-entropy, revocable per-device Bearer token is strictly restricted on senders to RFC 1918 private LAN ranges (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`), loopback (`127.0.0.0/8`), and Tailscale (`100.64.0.0/10`, `*.ts.net`). Public IPs and non-`*.ts.net` domains are rejected by the sender.
- There is no self-signed TLS/CA setup, reverse proxy, DDNS, cloud relay, or user account system.
- In-app update checks only make strict HTTPS read-only requests to the public GitHub Releases API.

### Why are phone originals never deleted, and why don't deleted photos come back?

PhotoSend follows a strict **one-way, receiver-is-truth** model. The receiver keys its local SQLite ledger on each item's original, unstripped SHA-256 hash (`original_sha256`). When you delete a photo on the receiver (or in iCloud), the ledger entry remains, so future sync runs skip it instead of re-uploading it. Deleting original files on your phone is always left entirely to you.

---

## Current Scope

- **Current targets**: macOS menu bar receiver (`PhotoSend.app`) with Apple Photos and Local Folder sinks, plus native Kotlin Android sender.
- **Architecture-ready (planned)**: Windows, Linux, and NAS release packaging, plus a native iOS sender.
- See [docs/v0.1-architecture.md](docs/v0.1-architecture.md) for explicit scope boundaries and non-goals.

---

## Open Source & AI for All

PhotoSend is open source because practical, local-first tools should be transparent, inspectable, and free from lock-in. We also believe access to capable AI tools and engineering workflows should not be gated behind privilege or closed silos — read our stance at [https://badships.com/ai-for-all](https://badships.com/ai-for-all).

---

## Documentation & License

- Architecture & scope: [docs/v0.1-architecture.md](docs/v0.1-architecture.md)
- Wire protocol: [docs/protocol-v0.1.md](docs/protocol-v0.1.md)
- License: [MIT License](LICENSE)

---

## 中文简览

**PhotoSend** 是一个极简、直连的跨生态照片与视频同步工具：通过局域网或 Tailscale 将手机相册直传至电脑接收端，macOS 原生写入 **Apple Photos（iCloud）+ Live Photo**，并支持通用 **Local Folder（本地文件夹）** 落点。无云存储、无账号、无订阅，绝不删除手机原图。

### 核心特性

- **Android 动态照片无损转原生 Apple Live Photo**：macOS 端本地静默写入 Apple Photos / iCloud（遇未知变体自动安全回退为静态图）。
- **约 1 秒首日跳过存量**：Android 首次配对选「仅同步新照片」时，通过零读盘、零联网的本地双键快照瞬间建立基线，立刻只传新拍内容。
- **单向防复活**：每个接收端维护独立的本地 SQLite 指纹账本；在电脑或 iCloud 删除的照片永不重复回传，手机原图永不删除。
- **局域网 / Tailscale 单跳直连**：支持 Apple Photos 与 Local Folder 两种落点（原子移动并保留原始拍摄时间），无中继、无账号、无订阅。

### 下载与渠道

- 官网下载：[https://badships.com/photosend](https://badships.com/photosend)
- GitHub Releases：[https://github.com/badships/photosend/releases](https://github.com/badships/photosend/releases)
- Android 双渠道说明：
  - **`direct` 版**（官网 / GitHub Releases）：包含应用内更新检查与直接安装 APK 能力。
  - **`play` 版**（Google Play）：遵循商店政策，不含应用内 APK 安装权限，通过商店更新。

### 3 步上手

1. 启动 macOS 菜单栏接收端 `PhotoSend.app`，选择 **Apple Photos**（默认）或 **Local Folder**。
2. Android 端打开 PhotoSend 扫描配对二维码（同局域网或已开 Tailscale 时自动探测地址，免手填）。
3. 确认同步目录（默认 `DCIM/Camera`）并选择首日模式（**仅同步新照片** / **同步全部存量**），开始同步。

### 常见问题（FAQ）

- **默认监听端口是多少？** 默认监听 `0.0.0.0:47831`（TCP `47831`）。如需配合防火墙或 Tailscale ACL，可通过启动参数 `--listen` 或环境变量 `PHOTOSEND_LISTEN`（macOS 接收端支持）覆盖。通用示例地址：`192.168.1.20:47831`、`100.64.0.10:47831`。
- **macOS 首次打开提示安全拦截怎么办？** 来自官网与 GitHub Releases 的官方发行版均已签名并经 Apple 公证，可直接正常打开。本地自行编译或未签名的构建会被 Gatekeeper 拦截；仅在你明确自行编译且信任的前提下按需放行，勿对未知二进制关闭系统防护。
- **隐私与网络安全如何保障？** 明文 HTTP/1.1 + 每设备独立可撤销 Bearer Token，发送端严格限定于 RFC 1918 私网（`10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`）、回环（`127.0.0.0/8`）及 Tailscale（`100.64.0.0/10`、`*.ts.net`），公网 IP 与非 `*.ts.net` 域名直接拒绝。应用内更新检查仅通过严格 HTTPS 只读访问公开 GitHub Releases API。
- **为什么绝不删手机原图、删除的照片也不会复活？** 采用单向「以接收端为准」设计。接收端在本地账本记录原始文件哈希（`original_sha256`），删除照片后账本记录仍在，后续同步会自动跳过；手机原图清理始终由你自己决定。

### 开源、文档与许可证

PhotoSend 坚持开源与本地优先，并支持 AI 平权立场：[https://badships.com/ai-for-all](https://badships.com/ai-for-all)。

- 架构与边界：[docs/v0.1-architecture.md](docs/v0.1-architecture.md)
- 线协议规范：[docs/protocol-v0.1.md](docs/protocol-v0.1.md)
- 许可证：[MIT License](LICENSE)
