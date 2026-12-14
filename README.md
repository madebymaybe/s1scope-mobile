# s1scope-mobile

The Android companion app for the S1 scooter, plus the optional self-hosted
relay that forwards encrypted telemetry between the scooter and paired phones.

This is one of three repositories split out of the earlier combined checkout:

| Repository | Contents |
|------------|----------|
| [s1scope-node](https://github.com/madebymaybe/s1scope-node) | Android head-unit service |
| **s1scope-mobile** (this one) | Android companion app and optional relay |
| [s1scope-protocol](https://github.com/madebymaybe/s1scope-protocol) | Shared record/protocol code and design documents |
| [ola-ha](https://github.com/madebymaybe/ola-ha) | Home Assistant integration |

## Layout

- `phone-app/` - the Android companion app. It connects to the scooter's local
  LAN API, shows live telemetry, records ride sessions, lists ride history, and
  can sync through a relay. It only issues `GET /api/v1/health`,
  `GET /api/v1/state`, and `POST /api/v1/pair`; it never sends commands to the
  scooter.
- `relay/` - an optional standalone Kotlin/JVM gRPC relay. It routes and
  temporarily queues opaque, end-to-end-encrypted batches between a scooter and
  its paired phones. It has no accounts and never parses, decrypts, or logs
  payloads.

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
