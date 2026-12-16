# Optional self-hosted relay

A standalone Kotlin/JVM gRPC relay for Ola companion sync. It routes and
temporarily queues **opaque, end-to-end-encrypted** batches between a scooter
and its paired phones. It has no accounts and never parses, decrypts, or logs
payloads.

The relay is **routing-only** by design (ADR-0004): it is untrusted for data
authenticity, deletion authorization, and loss assertion. It may route, store
ciphertext, deduplicate exact retries, and enforce TTL/quota. Phone
acknowledgements are forwarded to the scooter unchanged; only the scooter can
decide whether they authorize anything.

## Status

Core functionality is implemented and tested. Relay stream authentication and
the end-to-end ack authenticator are placeholders pending security review
(`docs/CONTRACT_SPEC.md` §3.5/§10), as are the exact envelope and pairing
cryptography. No end-to-end encryption is implemented by the relay itself -
that is the scooter/phone's job, and the relay only ever sees ciphertext.

## Architecture

```
scooter ── ScooterRelay.Connect ──┐
                                 ├── RelayServer ── SqliteRelayStore ── data dir
phone   ── PhoneRelay.Connect ────┘                       │
                                                         ├── relay.db (metadata)
                                                         └── ciphertext/ (opaque files)
```

Source layout (`src/main/kotlin/com/olaha/relay`):

| Path | Purpose |
|---|---|
| `Main.kt` | Process entry point: config, recovery, server, TTL reaper, metrics logger, shutdown |
| `RelayServer.kt` | Wires services, session registries, Netty server (optional TLS) |
| `config/RelayConfig.kt` | File/env configuration with safe defaults |
| `grpc/ScooterRelayService.kt` | `ScooterRelay.Connect`: hello/challenge/auth, phone registration/revocation, batch upload, `RelayStored`/`PhoneStored` delivery |
| `grpc/PhoneRelayService.kt` | `PhoneRelay.Connect`: hello/challenge/auth, per-phone delivery, advisory gaps, opaque stored-ack forwarding |
| `grpc/Sessions.kt` | Outbound frame buffers, per-device sessions, supersession registry |
| `grpc/RelayStatuses.kt` | Stable error codes and `ola-error-code`/`retry-after-ms` trailers |
| `grpc/ProtocolVersions.kt` | Protocol generation negotiation (`P = 1`) |
| `storage/SqliteRelayStore.kt` | SQLite metadata, ciphertext files, dedupe, quota, acks, expiry, recovery |
| `storage/StorageModels.kt` | Storage result and record types |
| `metrics/RelayMetrics.kt` | Aggregate counters (no payload data) |

The protobuf contract is **copied unmodified** from
`scooter-service/app/src/main/proto/sync.proto` into
`relay/src/main/proto/sync.proto`. Never edit the copy by hand: update the
original, then re-copy it.

## Protocol behavior

Both streams follow `NEW → HELLO → CHALLENGED → AUTHENTICATED → TERMINATED`
(CONTRACT_SPEC §3). Exactly one Hello first, one challenge, one authentication;
operational frames before authentication are rejected; a newer authenticated
stream for the same device supersedes the old one (`superseded`).

- **Scooter stream**
  - `hello` → challenge → `authentication`
  - `register_phone` / `revoke_phone` → `phone_registration` (routing metadata
    only; the relay is not authoritative for acks or deletion)
  - `batch` → `RelayStored` only after the metadata and ciphertext are durably
    committed
  - `live_telemetry` → forwarded ephemerally to currently connected phones
    registered for the authenticated scooter (empty `phone_id` = broadcast,
    non-empty = only that phone), with the payload opaque and byte-identical.
    It is never stored, deduplicated, quota-accounted, or acknowledged, never
    advances any cursor, and is dropped (and counted) when no addressed phone
    is connected or a phone's outgoing buffer is full/closed.
- **Phone stream**
  - `hello` → challenge → `authentication`
  - receives queued `batch` frames addressed to it, advisory `gap` frames, and
    ephemeral `live_telemetry` frames (latest-wins display hints only)
  - `stored_ack` → forwarded to the owning scooter as `PhoneStored` with
    `through_sequence` and `ack_authenticator` byte-identical

Relay-asserted gaps are always advisory (`relay_ttl_expired` or
`relay_not_received`); they never assert loss or advance a cursor.

## Storage and invariants

Data directory:

```
relay.db            SQLite (WAL, synchronous=FULL)
relay.db-wal / -shm
tmp/                staging for atomic ciphertext writes
ciphertext/aa/…bin  opaque ciphertext, named by SHA-256 of the dedupe key
```

SQLite tables: `batches` (active ciphertext metadata + expiry index),
`dedupe` (tombstones that make retries idempotent after release/expiry),
`phones` (routing registration), `acks` (untrusted relay ack view),
`deliveries` (delivery ledger used to sanity-check acks),
`stream_state` (per-stream ordering high-water mark), `gaps` (advisory gap
events), `meta` (schema version).

Key invariants:

- **Opaque storage.** Ciphertext is written and read as raw bytes. The relay
  never parses it and logs only IDs, counts, byte counts, and errors.
- **Dedupe.** Key `(scooter_id, phone_id, batch_id)`. An exact retry (identical
  ciphertext and metadata) returns the original `accepted_at_unix_ms`; the same
  key with any different bytes or metadata is `batch_conflict` and is never
  replaced.
- **Per-phone delivery.** A batch is delivered only on the stream of the phone
  named in `EncryptedBatch.phone_id`.
- **Retention.** Ciphertext is released when the addressed phone's relay ack
  view covers the batch, or at TTL expiry (advisory gap). This is deliberately
  stricter than the optional CONTRACT_SPEC C7 "every registered phone" release:
  the actual recipient must ack, so a multi-phone scooter cannot lose a batch
  that one phone never received.
- **Quota.** No eviction under pressure. New batches are rejected with
  `quota_exceeded` or `global_capacity_exceeded` (retryable) when the
  per-scooter quota or global cap would be exceeded.
- **Ack sanity only.** An ack above the highest sequence ever delivered to that
  phone is rejected as `invalid_ack`. This proves nothing about authenticity
  and is never treated as deletion authority.
- **Crash safety.** Ciphertext is staged in `tmp/`, fsynced, atomically renamed,
  and only then committed in SQLite. Startup recovery expires due batches,
  deletes orphan files, and quarantines metadata whose ciphertext vanished
  (emitting an advisory gap).

## Configuration

Copy `relay.conf.example` to `relay.conf`. The relay reads `relay.conf` from the
working directory by default; pass a path as the first argument or set
`OLA_RELAY_CONFIG`. Environment variables override file values.

| Key | Env | Default |
|---|---|---|
| `listen_host` | `OLA_RELAY_LISTEN_HOST` | `127.0.0.1` (loopback) |
| `listen_port` | `OLA_RELAY_LISTEN_PORT` | `50051` |
| `data_dir` | `OLA_RELAY_DATA_DIR` | `relay-data` |
| `tls_cert` / `tls_key` | `OLA_RELAY_TLS_CERT` / `OLA_RELAY_TLS_KEY` | unset (plaintext, dev only) |
| `ttl_seconds` | `OLA_RELAY_TTL_SECONDS` | `259200` (72 h) |
| `per_scooter_quota_mib` | `OLA_RELAY_PER_SCOOTER_QUOTA_MIB` | `128` |
| `global_cap_mib` | `OLA_RELAY_GLOBAL_CAP_MIB` | `10240` |
| `max_batch_bytes` | `OLA_RELAY_MAX_BATCH_BYTES` | `1048576` |
| `max_message_bytes` | `OLA_RELAY_MAX_MESSAGE_BYTES` | `4194304` |
| `auth_deadline_seconds` | `OLA_RELAY_AUTH_DEADLINE_SECONDS` | `30` |
| `reaper_interval_seconds` | `OLA_RELAY_REAPER_INTERVAL_SECONDS` | `60` |
| `metrics_log_interval_seconds` | `OLA_RELAY_METRICS_LOG_INTERVAL_SECONDS` | `300` |
| `relay_id_hex` | `OLA_RELAY_RELAY_ID_HEX` | empty (placeholder) |
| `require_authentication` | `OLA_RELAY_REQUIRE_AUTHENTICATION` | `true` |

**Transport.** Plaintext gRPC is supported only for local development. For any
network-reachable deployment configure TLS (`tls_cert`/`tls_key`) or terminate
TLS at a reverse proxy, and do not bind `0.0.0.0` without it. The default bind
is loopback.

## Build, run, test

Requires a JDK 17+ (the wrapper is Gradle 9.6 from scooter-service).

```powershell
# from relay/
.\gradlew.bat build          # compile + tests
.\gradlew.bat test           # JUnit 4 integration and storage tests
.\gradlew.bat installDist    # build/install/ola-relay/bin/ola-relay
.\gradlew.bat run            # run with relay.conf from the working directory
```

The distribution can be started directly:

```powershell
build\install\ola-relay\bin\ola-relay.bat
```

Docker (optional, quick):

```powershell
docker compose up --build
```

The compose file mounts a data volume and binds the published port to host
loopback. Configure TLS before exposing it to a LAN.

## Tests

`src/test/kotlin/com/olaha/relay`:

- `RelayIntegrationTest` runs the real gRPC services on an in-process server
  against a temporary data directory: upload → phone fetch → ack, exact-retry
  idempotency, batch-ID conflict, per-phone isolation, TTL advisory gap, quota
  rejection without eviction, restart persistence + dedupe, byte-identical ack
  forwarding, ack-beyond-delivery rejection, and unregistered-phone rejection.
- `LiveTelemetryIntegrationTest` covers ephemeral live forwarding: addressed
  and broadcast byte-identical delivery to registered connected phones only,
  wrong-scooter/unregistered/pre-auth drops, no store rows/files/quota or
  payload logging, disconnected-phone drops without replay, and a full
  phone buffer dropping without blocking the scooter stream.
- `SqliteRelayStoreTest` covers the storage layer directly: byte-exact
  ciphertext, dedupe/conflict, quota, ordering, monotonic/bounded acks and
  release, expiry gaps, re-upload after expiry, crash recovery (orphans and
  missing files), and registration/revocation.

## Metrics

Aggregate counters are logged periodically (`relay metrics: ...`): active
batches/bytes, registered phones, pending gaps, stored, duplicates, conflicts,
quota rejections, delivered batches/gaps, acks accepted/stale/rejected/forwarded/
not-forwarded, expired batches/bytes, stream errors, and live telemetry
received/forwarded/dropped-no-phone/dropped-backpressure/invalid (forwarded and
backpressure counted per phone delivery). There is no metrics HTTP endpoint
yet, and no per-payload data.

## Known limitations and open questions

- **No E2EE yet.** The relay stores and forwards ciphertext only; envelope
  cryptography is the scooter/phone's responsibility and is still pending
  security review.
- **Relay authentication pending.** Hello/challenge/authentication framing is
  enforced, but the challenge response is not cryptographically verified
  (`TODO(security)` in both services). Any client with the right IDs can
  currently connect. Device identity keys are stored at registration but not
  yet bound to streams.
- **Ack authority pending.** The phone ack authenticator is forwarded
  byte-identically but not verified by the relay (it cannot be) and the scooter
  does not verify it yet. The relay ack view is untrusted.
- **Ack forwarding is best-effort.** If the scooter stream is disconnected when
  an ack arrives, the relay persists its ack view but drops the `PhoneStored`
  notification (counted). The phone must re-ack after reconnecting for the
  scooter to hear it.
- **Multi-phone retention** uses the addressed phone's ack rather than the
  optional "all registered phones" release in C7. Revoking a phone does not
  delete its already-queued ciphertext; it expires by TTL.
- **Dedupe tombstones are retained indefinitely** (small metadata rows) so late
  byte-identical retries stay idempotent. There is no pruning command yet.
- **Quota accounting** counts ciphertext bytes only; metadata overhead is not
  counted (CONTRACT_SPEC Q6).
- **Gap events** are marked delivered when queued to a stream, not when the
  phone processes them; they are advisory by definition.
- **No rate limiting**, no metrics endpoint, no backup/restore tooling, and no
  relay-side auth lockout yet (Q11, Q13, Q15).
- One relay process per data directory (SQLite WAL + ciphertext files are not
  coordinated across processes).
- `LocalPairing` is not served by the relay (it is a local-network ceremony).

## Related documents

- `../docs/CONTRACT_SPEC.md` - normative framing/lifecycle semantics
- `../docs/SECURITY_CONTRACT.md` - cryptographic proposal (pending review)
- `../docs/ARCHITECTURE.md` - system architecture
- `../docs/adr/0002-single-service-independent-pipelines.md`
- `../docs/adr/0004-relay-trust-model.md`
