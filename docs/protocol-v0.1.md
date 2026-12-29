# PhotoSend Wire Protocol v0.1

This document specifies the exact HTTP/1.1 wire contract shared by all PhotoSend receivers (`server/`) and senders (`android/`, future `ios/`). It conforms to [docs/v0.1-architecture.md](docs/v0.1-architecture.md) and is designed so receiver and sender implementations can proceed in parallel without ambiguity.

- **Protocol Version**: `0.1`
- **Base Path Prefix**: `/api/v1`
- **Transport**: Plain `HTTP/1.1` (no self-signed TLS/CA)
- **Example Addresses**: All IP addresses and hostnames in this document are illustrative examples (`192.168.1.20`, `100.64.0.10`, `receiver.example.ts.net`, and RFC 5737 documentation address `198.51.100.1`).

---

## 1. Transport, Encoding & Network Allowlist

### 1.1 Transport & Content Types

- All endpoints use **plain `HTTP/1.1`**. Self-signed HTTPS certificates, custom CAs, DDNS, reverse proxies, and public internet exposure are explicitly out of scope for v0.1.
- Receivers bind all local interfaces (`0.0.0.0:<port>`) so both local Wi-Fi LAN and Tailscale traffic reach the same listener.
- JSON request and response bodies use `Content-Type: application/json; charset=utf-8`.
- Binary upload chunk bodies use `Content-Type: application/octet-stream`.
- All JSON field names are `snake_case` and case-sensitive.

### 1.2 Sender Cleartext HTTP Allowlist (Hard Boundary)

Before sending **any** HTTP request (including health probes and pairing), the sender MUST validate the target host against the following allowlist and reject all others:

| Allowed Class | Rule | Example (Allowed) |
|---|---|---|
| RFC 1918 Private IPv4 | `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16` | `192.168.1.20` |
| Loopback IPv4 | `127.0.0.0/8` | `127.0.0.1` |
| Tailscale IPv4 (CGNAT) | `100.64.0.0/10` | `100.64.0.10` |
| Tailscale MagicDNS | Hostname ending in `.ts.net` (case-insensitive, non-empty label before `.ts.net`) | `receiver.example.ts.net` |

Public IP addresses (e.g., `198.51.100.1`) and non-`*.ts.net` public domain names (e.g., `example.com`) MUST be refused client-side without initiating a network connection.

### 1.3 LAN-First Probe & Tailscale Fallback

When initiating a foreground sync session:

1. Probe `http://<lan_host>:<port>/api/v1/health` with a **2-second** timeout.
2. If the LAN probe fails or times out and `tailscale_host` is configured, probe `http://<tailscale_host>:<port>/api/v1/health`.
3. Proceed with the first reachable address for the session.

---

## 2. Authentication

| Endpoint | Auth Requirement |
|---|---|
| `GET /api/v1/health` | Optional |
| `POST /api/v1/pair` | `pairing_token` in JSON request body |
| `POST /api/v1/fingerprints/check` | `Authorization: Bearer <device_token>` |
| `POST /api/v1/fingerprints/baseline` | `Authorization: Bearer <device_token>` |
| `GET /api/v1/uploads/{upload_id}` | `Authorization: Bearer <device_token>` |
| `PUT /api/v1/uploads/{upload_id}/chunks` | `Authorization: Bearer <device_token>` |
| `POST /api/v1/uploads/{upload_id}/commit` | `Authorization: Bearer <device_token>` |

- Each paired device receives an independent, revocable, high-entropy random `device_token`.
- All three core sync endpoint groups require `Authorization: Bearer <device_token>`.
- A missing, malformed, unknown, or revoked token returns `401 Unauthorized`:

```json
{
  "error": {
    "code": "unauthorized",
    "message": "Missing or invalid device token"
  }
}
```

- Clients MUST store `device_token` in OS-protected storage (e.g., Android Keystore) and MUST NOT log tokens in plaintext.

---

## 3. Error Envelope & Standard Error Codes

All non-2xx responses return a JSON object with an `error` object:

```json
{
  "error": {
    "code": "offset_mismatch",
    "message": "Chunk offset does not match received byte count",
    "received_bytes": 1048576
  }
}
```

| Field | Type | Required | Notes |
|---|---|---|---|
| `error.code` | `string` | Yes | One of the enumerated error codes below. Clients MUST branch on `code`, not `message`. |
| `error.message` | `string` | Yes | Non-empty human-readable description for diagnostics. |
| `error.received_bytes` | `int64` | Conditional | Included on `offset_mismatch` (`409`) responses so the client can resynchronize its upload offset immediately; omitted otherwise. |

### Error Code Enum

| Code | HTTP Status | Description |
|---|---|---|
| `unauthorized` | `401 Unauthorized` | Missing, invalid, or revoked Bearer `device_token`, or invalid/expired `pairing_token`. |
| `invalid_request` | `400 Bad Request` | Malformed JSON, missing required field, invalid enum/format/hash/filename/`upload_id`, invalid GPS coordinate, batch size outside `1..1000`, or invalid companion field combination. |
| `offset_mismatch` | `409 Conflict` | `offset` query parameter does not equal current server byte count for `part`. Response includes `error.received_bytes`. |
| `checksum_mismatch` | `422 Unprocessable Entity` | Staged `primary` file SHA-256 differs from `payload_sha256` (or staged `companion` differs from `companion_payload_sha256`). |
| `quota_exceeded` | `507 Insufficient Storage` | Accepting the chunk would exceed the receiver's staging disk quota. |
| `not_found` | `404 Not Found` | Unknown, expired, or already cleaned `upload_id`. |
| `destination_error` | `500 Internal Server Error` | `Destination.Ingest` failed (e.g., PhotoKit permission denied, target folder unwritable, disk error). Item is **not** recorded in the ledger and may be retried. |
| `internal_error` | `500 Internal Server Error` | Unexpected receiver failure (e.g., SQLite ledger error). Item is **not** recorded in the ledger. |

---

## 4. Shared Types & Validation Rules

### 4.1 Enumerations

| Type | Allowed Values | Description |
|---|---|---|
| `media_type` | `photo`, `video`, `motion_photo`, `live_photo_pair` | `photo`: single still image. `video`: single video. `motion_photo`: single file containing an image plus embedded video tail (optionally stripped to static image by sender). `live_photo_pair`: paired primary image + companion video uploaded as two parts. |
| `part` | `primary`, `companion` | Chunk target on `PUT /api/v1/uploads/{upload_id}/chunks`. Defaults to `primary` if omitted. |
| `status` | `imported`, `duplicate` | Commit outcome status. |
| `destination` | `apple_photos`, `local_folder` | Target sink that persisted the media item. |

### 4.2 Field Formats & Constraints

| Field | Validation Rule |
|---|---|
| SHA-256 hashes (`original_sha256`, `payload_sha256`, `companion_original_sha256`, `companion_payload_sha256`, `hashes[]`) | Exactly 64 lowercase hexadecimal characters (`^[0-9a-f]{64}$`). Uppercase hex is rejected with `invalid_request`. |
| `taken_at` | RFC 3339 timestamp **with explicit timezone offset** (e.g., `2026-01-02T15:04:05+08:00`) or UTC `Z` (e.g., `2026-01-02T07:04:05Z`). Naive local timestamps without offset are rejected. |
| `filename`, `companion_filename` | Non-empty base filename only. Must NOT contain path separators (`/` or `\`), ASCII control characters (`0x00`–`0x1F`, `0x7F`), or equal `.` or `..`. |
| `upload_id` | Non-empty identifier matching `^[A-Za-z0-9_-]{1,128}$` (UUID v4 recommended). |
| `gps` (optional object) | If present: `latitude` finite float64 in `[-90, 90]`; `longitude` finite float64 in `[-180, 180]`; `altitude` optional finite float64 (meters). `NaN`, `+Inf`, and `-Inf` are rejected. |
| Companion fields on commit | **Mutual exclusion**: when `media_type` is `live_photo_pair`, ALL three of `companion_filename`, `companion_original_sha256`, and `companion_payload_sha256` MUST be present and valid. For `photo`, `video`, and `motion_photo`, ALL three MUST be omitted (or empty). |
| `companion_original_sha256` on baseline | Optional. When non-empty, MUST be a valid 64-char lowercase hex SHA-256. SHOULD be provided for `live_photo_pair` so companion video hashes are recorded alongside the primary image; MUST be omitted (or empty) for single-file types. |
| `stripped_static` | Optional boolean (defaults to `false`). When `true`, indicates the sender safely stripped the embedded video tail from a `motion_photo` before upload. |

---

## 5. Pairing QR Code JSON Payload (`v: 1`)

Receivers render a QR code whose content is a single UTF-8 JSON object:

```json
{
  "v": 1,
  "name": "Living Room Mac",
  "lan_host": "192.168.1.20",
  "tailscale_host": "100.64.0.10",
  "port": 47831,
  "pairing_token": "8f1d4e2a9b7c6051e3d2c4b5a69788f0a1b2c3d4e5f60718"
}
```

| Field | Type | Required | Constraints |
|---|---|---|---|
| `v` | `int` | Yes | MUST equal `1`. |
| `name` | `string` | Yes | Non-empty human-readable receiver name. |
| `lan_host` | `string` | Yes | Non-empty LAN host address (must satisfy Section 1.2). |
| `tailscale_host` | `string` | No | Tailscale IPv4 (`100.64.0.0/10`) or `*.ts.net` hostname; may be omitted or `""`. If non-empty, must satisfy Section 1.2. |
| `port` | `int` | Yes | TCP listening port in `1..65535` (port `47831` above is illustrative). |
| `pairing_token` | `string` | Yes | Non-empty high-entropy random token generated by the receiver. |

---

## 6. Auxiliary Endpoints

### 6.1 `GET /api/v1/health`

Lightweight reachability probe used for the 2-second LAN check and Tailscale fallback. Authentication is optional.

- **Response `200 OK`**:

```json
{
  "status": "ok",
  "version": "0.1",
  "receiver_name": "Living Room Mac"
}
```

| Field | Type | Description |
|---|---|---|
| `status` | `string` | Always `"ok"` when receiver is ready. |
| `version` | `string` | Protocol version string (`"0.1"`). |
| `receiver_name` | `string` | Human-readable receiver name. |

### 6.2 `POST /api/v1/pair`

Exchanges a receiver `pairing_token` for a dedicated per-device Bearer `device_token` stored in the receiver's multi-device pairing table.

- **Request Body**:

```json
{
  "pairing_token": "8f1d4e2a9b7c6051e3d2c4b5a69788f0a1b2c3d4e5f60718",
  "device_id": "550e8400-e29b-41d4-a716-446655440000",
  "device_name": "Pixel 9"
}
```

All three fields are required and non-empty. `device_id` is a sender-generated UUID string.

- **Behavior**:
  - Validates `pairing_token` (constant-time comparison recommended).
  - Writes or updates the device entry in the multi-device pairing table and issues a new high-entropy random `device_token` dedicated to this `device_id`.
- **Response `200 OK`**:

```json
{
  "device_id": "550e8400-e29b-41d4-a716-446655440000",
  "device_token": "c4f9b2a1e7d6054321fedcba9876543210abcdef0123456789abcdef01234567",
  "receiver_name": "Living Room Mac"
}
```

- **Errors**:
  - `400 Bad Request` (`invalid_request`) — missing/empty fields or malformed JSON.
  - `401 Unauthorized` (`unauthorized`) — invalid or expired `pairing_token`.

---

## 7. Core Sync Endpoints (Bearer Token Required)

### 7.1 `POST /api/v1/fingerprints/check`

Checks which candidate `original_sha256` hashes already exist in this receiver's anti-resurrection ledger.

- **Request Body**:

```json
{
  "hashes": [
    "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
    "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
  ]
}
```

| Field | Type | Constraints |
|---|---|---|
| `hashes` | `string[]` | Required. Length `1..1000`. Each element MUST be a valid 64-char lowercase hex SHA-256 (`original_sha256`). |

- **Response `200 OK`**:

```json
{
  "existing": [
    "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
  ],
  "missing": [
    "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210"
  ]
}
```

- Both `existing` and `missing` MUST always be non-null JSON arrays (`[]`, never `null`).
- All returned strings are lowercase 64-char hex `original_sha256` values.
- Duplicate hashes in the request are deduplicated in the response; each unique hash appears in either `existing` or `missing`.
- Responses intentionally do not distinguish between items currently present in the destination library and items previously deleted on the receiver (one-way receiver-is-truth).

- **Errors**: `401` (`unauthorized`), `400` (`invalid_request`).

---

### 7.2 `POST /api/v1/fingerprints/baseline`

Idempotently registers Day-1 baseline fingerprints when a newly paired sender chooses **"Sync new photos only"**. Zero media bytes are uploaded.

> **Endpoint Status & Android v0.1 Note**: `POST /api/v1/fingerprints/baseline` remains a first-class protocol endpoint for senders that build server-side baselines and for registering companion video fingerprints (e.g., when uploading only the static image for Motion Photos / Live Photos). For near-instant Day-1 initialization under **"Sync new photos only"**, Android v0.1 instead captures a zero-disk-read, zero-network local physical-file dual-key snapshot (per-target, fail-closed, with no timestamp watermark) rather than hashing existing media and calling this endpoint during onboarding; the client retains `POST /api/v1/fingerprints/baseline` for companion video fingerprint registration in static-only mode.

- **Request Body**:

```json
{
  "items": [
    {
      "original_sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
      "media_type": "photo",
      "taken_at": "2026-01-02T15:04:05+08:00",
      "filename": "IMG_001.jpg"
    },
    {
      "original_sha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
      "companion_original_sha256": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
      "media_type": "live_photo_pair",
      "taken_at": "2026-01-02T15:05:10+08:00",
      "filename": "IMG_002.heic"
    }
  ]
}
```

| Field | Type | Required | Constraints |
|---|---|---|---|
| `items` | `BaselineItem[]` | Yes | Length `1..1000`. |
| `items[].original_sha256` | `string` | Yes | 64-char lowercase hex SHA-256 of the unstripped primary file. |
| `items[].companion_original_sha256` | `string` | No | 64-char lowercase hex SHA-256 of the paired companion video (`live_photo_pair` only; omit or leave empty for other types). |
| `items[].media_type` | `string` | Yes | One of `photo`, `video`, `motion_photo`, `live_photo_pair`. |
| `items[].taken_at` | `string` | Yes | RFC 3339 timestamp with explicit timezone offset or `Z`. |
| `items[].filename` | `string` | Yes | Safe base filename (Section 4.2). |

- **Behavior**:
  - Inserts each item's `original_sha256` (and optional `companion_original_sha256` when provided) into the receiver's fingerprint ledger idempotently with zero media storage.
  - Hashes that already exist in the ledger are not modified and are counted under `already_existed`.

- **Response `200 OK`**:

```json
{
  "recorded": 1,
  "already_existed": 1
}
```

| Field | Type | Description |
|---|---|---|
| `recorded` | `int` | Count of new ledger entries written by this call. |
| `already_existed` | `int` | Count of items already present in the ledger. |

- **Errors**: `401` (`unauthorized`), `400` (`invalid_request`).

---

### 7.3 Chunked Upload & Commit

Uploads stream bytes sequentially into receiver-managed temporary staging files (random UUID filenames, enforcing staging disk quota and 24-hour orphan cleanup).

#### 7.3.1 `GET /api/v1/uploads/{upload_id}`

Queries how many bytes the receiver has durably staged for an in-progress upload.

- **Path Parameter**: `upload_id` matching `^[A-Za-z0-9_-]{1,128}$`.
- **Response `200 OK`**:

```json
{
  "upload_id": "2c6b8f24-6b3e-4e92-a3e8-9f9d6d0e1a11",
  "primary_received_bytes": 1048576,
  "companion_received_bytes": 0
}
```

- **Errors**:
  - `401` (`unauthorized`)
  - `400` (`invalid_request`) — invalid `upload_id` syntax.
  - `404` (`not_found`) — no staging session exists for `upload_id`.

#### 7.3.2 `PUT /api/v1/uploads/{upload_id}/chunks?part=primary|companion&offset=<int64>`

Appends a contiguous byte chunk to the staging file for the specified `part`.

- **Path Parameter**: `upload_id` matching `^[A-Za-z0-9_-]{1,128}$`.
- **Query Parameters**:
  - `part` (optional, default `primary`): `primary` or `companion`.
  - `offset` (required): non-negative `int64` (`>= 0`) indicating the exact byte offset where this chunk starts.
- **Request Header**: `Content-Type: application/octet-stream`.
- **Request Body**: Raw binary chunk bytes.
- **Semantics**:
  - When `upload_id` has no staging session yet and `offset == 0`, the receiver creates a new staging session backed by random UUID temp files.
  - The receiver strictly enforces `offset == current_received_bytes` for the selected `part`.
  - If `offset != current_received_bytes`, the receiver MUST discard the body without mutating staged data and return `409 Conflict` with `error.code = "offset_mismatch"` and `error.received_bytes = <current_received_bytes>`.
  - If writing the chunk would exceed the receiver's staging disk quota, return `507 Insufficient Storage` (`quota_exceeded`).
  - No fixed chunk size is mandated by the protocol (1 MiB–4 MiB chunks are recommended for LAN/Tailscale responsiveness).
- **Response `200 OK`**:

```json
{
  "upload_id": "2c6b8f24-6b3e-4e92-a3e8-9f9d6d0e1a11",
  "part": "primary",
  "received_bytes": 2097152
}
```

- **Errors**:
  - `401` (`unauthorized`)
  - `400` (`invalid_request`) — invalid `upload_id`, `part`, or negative/missing `offset`.
  - `409` (`offset_mismatch`) — includes `error.received_bytes`.
  - `507` (`quota_exceeded`) — staging quota exceeded.

#### 7.3.3 `POST /api/v1/uploads/{upload_id}/commit`

Verifies staged payload integrity, enforces anti-resurrection deduplication, ingests into the configured `Destination` sink, atomically commits ledger hashes, and removes staging files.

- **Path Parameter**: `upload_id` matching `^[A-Za-z0-9_-]{1,128}$`.
- **Request Body**:

```json
{
  "media_type": "live_photo_pair",
  "filename": "IMG_002.heic",
  "original_sha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
  "payload_sha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
  "companion_filename": "IMG_002.mov",
  "companion_original_sha256": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
  "companion_payload_sha256": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
  "taken_at": "2026-01-02T15:05:10+08:00",
  "gps": {
    "latitude": 35.6812,
    "longitude": 139.7671,
    "altitude": 12.5
  },
  "device_name": "Pixel 9",
  "stripped_static": false
}
```

| Field | Type | Required | Constraints |
|---|---|---|---|
| `media_type` | `string` | Yes | `photo`, `video`, `motion_photo`, or `live_photo_pair`. |
| `filename` | `string` | Yes | Safe base filename (Section 4.2). |
| `original_sha256` | `string` | Yes | 64-char lowercase hex SHA-256 of the **unstripped original** primary file. Always used as the ledger primary key. |
| `payload_sha256` | `string` | Yes | 64-char lowercase hex SHA-256 of the **actual uploaded** `primary` bytes. |
| `companion_filename` | `string` | Conditional | Required for `live_photo_pair` (safe base filename). MUST be omitted/empty for all other `media_type` values. |
| `companion_original_sha256` | `string` | Conditional | Required for `live_photo_pair` (64-char lowercase hex). MUST be omitted/empty for all other `media_type` values. |
| `companion_payload_sha256` | `string` | Conditional | Required for `live_photo_pair` (64-char lowercase hex). MUST be omitted/empty for all other `media_type` values. |
| `taken_at` | `string` | Yes | RFC 3339 timestamp with explicit timezone offset or `Z`. |
| `gps` | `object` | No | Optional `{ "latitude", "longitude", "altitude?" }` validated per Section 4.2. |
| `device_name` | `string` | Yes | Non-empty sender device name (used by Local Folder `<device>/YYYY/MM/` layout when enabled). |
| `stripped_static` | `bool` | No | Defaults to `false`. Set `true` when sender stripped the embedded video tail from a `motion_photo`. |

- **Hard Commit Semantics (Executed in Order)**:
  1. **Validate request**: Enforce all Section 4 rules, including companion field mutual exclusion. On error, return `400 Bad Request` (`invalid_request`).
  2. **Anti-resurrection check**: Look up `original_sha256` in the receiver ledger. If already present, immediately delete any staging files for `upload_id` (never call `Destination.Ingest`) and return `200 OK`:

     ```json
     {
       "status": "duplicate",
       "original_sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
     }
     ```

  3. **Verify staged payload checksums**: Confirm the staging session exists (otherwise return `404` `not_found`). Hash the staged `primary` file and verify it equals `payload_sha256`. When `media_type == "live_photo_pair"`, confirm the staged `companion` file exists and verify its SHA-256 equals `companion_payload_sha256`. On mismatch, return `422 Unprocessable Entity` (`checksum_mismatch`).
     - **`original_sha256` vs `payload_sha256` rule**: `original_sha256` is always the hash of the unstripped original file and is the sole anti-resurrection key. When `stripped_static` is `true`, `payload_sha256` is the hash of the stripped static image bytes actually transmitted; `payload_sha256 != original_sha256` is **valid and expected** in that case.
  4. **Ingest into destination sink**: Invoke `Destination.Ingest` (`apple_photos` or `local_folder`).
     - On `apple_photos`, if an unstripped `motion_photo` uses an unknown container variant that cannot be converted losslessly into a native Apple Live Photo, the sink falls back to importing the static image and reports `degraded_static: true`.
     - On `local_folder`, the sink moves staged files atomically and preserves `taken_at` as file `mtime`.
     - On sink failure, return `500 Internal Server Error` (`destination_error`) and leave the ledger unchanged so the sender may retry.
  5. **Atomic ledger commit & cleanup**: Atomically insert `original_sha256` (and `companion_original_sha256` when `media_type == "live_photo_pair"`, preventing paired companion videos from being re-uploaded as standalone videos) into SQLite, delete the temporary staging files immediately, and return `200 OK`:

     ```json
     {
       "status": "imported",
       "original_sha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
       "destination": "apple_photos",
       "degraded_static": false
     }
     ```

| Field | Type | Presence | Description |
|---|---|---|---|
| `status` | `string` | Always | `"imported"` or `"duplicate"`. |
| `original_sha256` | `string` | Always | Echoed 64-char lowercase hex primary ledger key. |
| `destination` | `string` | On `"imported"` | `"apple_photos"` or `"local_folder"`. |
| `degraded_static` | `bool` | On `"imported"` | `true` only when a `motion_photo` fell back to static image import. |

- **Errors**: `401` (`unauthorized`), `400` (`invalid_request`), `404` (`not_found`), `422` (`checksum_mismatch`), `500` (`destination_error`, `internal_error`).

---

## 8. End-to-End Flow Summary

1. **Pair**: Sender scans QR (`v: 1`), validates `lan_host` / `tailscale_host` against Section 1.2, calls `POST /api/v1/pair`, stores `device_token` securely.
2. **Day-1 Choice**:
   - *"Sync new photos only"* (default): zero media bytes are uploaded. As the first-class protocol flow, senders may hash existing camera media and call `POST /api/v1/fingerprints/baseline` in batches of up to 1000 items. In Android v0.1, this choice instead captures a zero-disk-read, zero-network local physical-file dual-key snapshot (per-target, fail-closed) for near-instant initialization, while keeping `POST /api/v1/fingerprints/baseline` active for other clients and for registering companion video fingerprints in static-only mode.
   - *"Sync all existing photos"*: sender skips baseline and proceeds straight to sync.
3. **Sync Cycle**:
   - Probe `GET /api/v1/health` on `lan_host` (2s timeout), falling back to `tailscale_host` if unreachable.
   - Batch-query candidate hashes via `POST /api/v1/fingerprints/check`.
   - For each hash in `missing`: upload `primary` (and `companion` if `live_photo_pair`) with `PUT /api/v1/uploads/{upload_id}/chunks`, resuming via `GET /api/v1/uploads/{upload_id}` or `error.received_bytes` on `409`, then finalize with `POST /api/v1/uploads/{upload_id}/commit`.
4. **Independence**: Each receiver owns an isolated ledger. Re-pairing the same phone with a second receiver tracks deduplication independently per target.
