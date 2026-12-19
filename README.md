# S1Scope Mobile

[![CI](https://github.com/madebymaybe/s1scope-mobile/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/madebymaybe/s1scope-mobile/actions/workflows/ci.yml)

The S1Scope Mobile Android phone app for the S1 scooter, plus the optional
self-hosted S1Scope Relay that routes readings between the scooter and paired
phones.

This is one of three repositories split out of the earlier combined checkout:

| Repository | Contents |
|------------|----------|
| [s1scope-node](https://github.com/madebymaybe/s1scope-node) | S1Scope Node Android head-unit service |
| **s1scope-mobile** (this one) | S1Scope Mobile Android phone app and optional S1Scope Relay |
| [s1scope-protocol](https://github.com/madebymaybe/s1scope-protocol) | Shared record/protocol code and design documents |
| [ola-ha](https://github.com/madebymaybe/ola-ha) | S1Scope for Home Assistant integration (legacy repo name) |

## Layout

- `phone-app/` - the S1Scope Mobile Android phone app. It connects to the scooter's local
  LAN API, shows live telemetry, records ride sessions, lists ride history, and
  can sync through a relay. It only issues `GET /api/v1/health`,
  `GET /api/v1/state`, and `POST /api/v1/pair`; it never sends commands to the
  scooter. The scooter advertises `_ola-telemetry._tcp` over mDNS; the app
  discovers it on the connection screen (tap a found scooter to fill in host and
  port) while manual entry remains available.
  Relay settings show this phone's routing-only phone ID (the value provisioned
  on the head unit), and the ride history lists rides recorded on the phone as
  well as rides synced from the relay.
- `relay/` - the optional standalone S1Scope Relay (Kotlin/JVM gRPC). It routes and
  temporarily queues batches between a scooter and its paired phones. It has no
  accounts. Relay streams use TLS and authenticated device identities;
  payload-level end-to-end encryption is not implemented yet.

Each subproject keeps its own README, Gradle wrapper, and `.gitignore`:
[`phone-app/README.md`](phone-app/README.md) and
[`relay/README.md`](relay/README.md).

## Build

### Phone app

```bash
cd phone-app
./gradlew :app:assembleDebug        # gradlew.bat on Windows
```

The app consumes the shared protocol project as a Gradle composite build.
`phone-app/settings.gradle.kts` includes it at `../../s1scope-protocol`, so the
protocol repository must be checked out as a sibling of this repository:

```text
s1scope-mobile/
s1scope-protocol/
```

`local.properties` with `sdk.dir=...` (or `ANDROID_HOME`) is required and is not
committed.

### Relay

```bash
cd relay
./gradlew installDist              # output: build/install/ola-relay/bin/ola-relay
```

The relay does not depend on the protocol composite build. See
[`relay/README.md`](relay/README.md) for Docker, configuration
(`relay.conf.example`), and operations.

### CI

[`.github/workflows/ci.yml`](.github/workflows/ci.yml) has two jobs:

- **phone-app** - JDK 25 (Temurin) and the Android SDK (platform 37); runs
  `:app:assembleDebug :app:testDebugUnitTest`. The workflow checks both
  repositories out as siblings so `../../s1scope-protocol` resolves, and it
  needs a repository secret named **`S1SCOPE_PROTOCOL_TOKEN`**: a repo-scoped
  personal access token with read access to the private
  `madebymaybe/s1scope-protocol`. Without it the job stops with an explicit
  "missing token" error instead of failing inside Gradle.
- **relay** - JDK 25 only; runs `./gradlew build` in `relay/`. It has no protocol
  dependency and needs no token.

GitHub Actions cannot be run locally; reproduce the jobs with:

```bash
cd phone-app && ./gradlew :app:assembleDebug :app:testDebugUnitTest
cd relay && ./gradlew build
```

## Related documentation

Shared design documents live in the protocol repository:
[ARCHITECTURE.md](https://github.com/madebymaybe/s1scope-protocol/blob/main/docs/ARCHITECTURE.md),
[CONTRACT_SPEC.md](https://github.com/madebymaybe/s1scope-protocol/blob/main/docs/CONTRACT_SPEC.md),
[SECURITY_CONTRACT.md](https://github.com/madebymaybe/s1scope-protocol/blob/main/docs/SECURITY_CONTRACT.md),
and the [ADRs](https://github.com/madebymaybe/s1scope-protocol/tree/main/docs/adr).
Note that `relay/README.md` still refers to those documents as `../docs/...`,
a path from the pre-split combined checkout.

## Provenance and license

The phone app and relay are this project's own work, not upstream code. The
`LICENSE` and `NOTICE` files were carried over from the combined checkout
(originally from [`madebymaybe/ola-ha`](https://github.com/madebymaybe/ola-ha),
GPL-3.0). See the protocol repository's provenance notes and the node
repository's
[`docs/PROVENANCE.md`](https://github.com/madebymaybe/s1scope-node/blob/main/docs/PROVENANCE.md)
for the snapshot record.

This project is GPL-3.0. Keep `LICENSE` and `NOTICE` with redistributed source
and binaries. It is an independent community interoperability project, not
affiliated with, endorsed by, or supported by Ola Electric.
