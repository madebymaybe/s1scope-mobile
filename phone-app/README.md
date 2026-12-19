# S1Scope Mobile - Android companion app

Android companion for the S1 scooter. It shows live telemetry, records rides
and keeps ride history on the phone, and can sync through the optional relay.
Relay streams use TLS and authenticated device identities; payload-level
end-to-end encryption is not implemented yet.

The app only ever issues `GET /api/v1/health`, `GET /api/v1/state` and
`POST /api/v1/pair`. It never sends commands to the scooter.

## Status

- Debug APK builds and all JVM unit tests pass (see [Tests](#tests)).
- The UI was **not** run on a device or emulator - none was available in this
  environment. Emulator-dependent tests were not written.

## Requirements

- JDK 25 (for example `C:\Users\lenovo\jdk-25\jdk-25.0.5.1+2`, or the Android
  Studio JBR).
- Android SDK with platform 37 (`compileSdk 37`) and a matching build-tools.
- `local.properties` containing `sdk.dir=<path-to-sdk>`, or `ANDROID_HOME` set.
- Gradle 9.6 via the included wrapper.

The app targets `minSdk 29`, `targetSdk 35`, `compileSdk 37`.

## Build

PowerShell from this directory:

```powershell
$env:JAVA_HOME = "C:\Users\lenovo\jdk-25\jdk-25.0.5.1+2"
.\gradlew.bat :app:assembleDebug
```

The APK is written to
`app\build\outputs\apk\debug\app-debug.apk`.

### Release build and signing

Release builds are signed with a stable release key so existing installs can
update without uninstalling. Put the credentials in a git-ignored
`keystore.properties` next to `settings.gradle.kts`, pointing at a keystore
kept outside the repository:

```properties
storeFile=C:/path/to/s1scope-mobile-release.jks
storePassword=...
keyAlias=s1scope-mobile
keyPassword=...
```

Back up the keystore and passwords separately; losing them prevents shipping
updates to existing installs. Without `keystore.properties`, release builds
are left unsigned. Bump `versionCode` and `versionName` for every published
release, then run:

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleRelease
```

The signed APK is written to `app\build\outputs\apk\release\app-release.apk`.
Publish it from this repository as `s1scope-mobile-<version>-phone.apk` with a
matching `.sha256` file, and update
`madebymaybe/ola-ha-companion/docs/releases.json` so the in-app update check
offers the new version. The app fetches that static manifest at launch and from
**Settings → App updates**; updates always require user confirmation in Android.

Unit tests:

```powershell
.\gradlew.bat :app:testDebugUnitTest
```

## Install and use

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

1. Put the phone on the same Wi-Fi network (or scooter hotspot) as the head
   unit.
2. Open **S1Scope Mobile**. The scooter is found automatically over mDNS
   (`_ola-telemetry._tcp`) and a single result is preselected; tap another
   row to choose a different one if several are listed.
3. Enter the 6-digit pairing code shown on the head unit and tap
   **Pair & connect**. Pairing is single-use; the scooter returns the API key,
   which the app saves for next time.
4. **Advanced: manual entry** (collapsed by default) lets you set the host and
   port (e.g. `192.168.1.42`, `8765`), paste an API key, or probe the
   unauthenticated `/api/v1/health` endpoint with **Check reachability**.
5. The live screen polls every ~2 s while it is visible, and samples are
   appended to the local ride log.
6. Open **Ride history** at any time to browse recorded rides and their
   samples.

The host, port and API key are persisted in SharedPreferences on the phone.

## Architecture

```
app/src/main/java/com/s1scope/mobile/
├── MainActivity.kt              Compose entry point (edge-to-edge)
├── AppViewModel.kt              Form state, connect/pair, 2 s polling, ride recorder, history
├── data/
│   ├── ScooterApi.kt            HttpURLConnection client + ApiResult error mapping + PairingResponse
│   ├── ScooterModels.kt         Health and ScooterState typed models
│   ├── StateParser.kt           org.json -> ScooterState, tolerant of unknown/missing keys
│   ├── ConnectionSettings.kt    Pure host/port/key/code normalisation and validation
│   ├── SettingsStore.kt         SharedPreferences persistence
│   ├── RideDatabase.kt          SQLiteOpenHelper: rides + ride_samples tables
│   └── RideRepository.kt        Suspend, off-main-thread access to the ride log
└── ui/
    ├── App.kt                   Tiny screen state machine (no navigation library)
    ├── ConnectionScreen.kt      Host/port, API key or pairing code, errors
    ├── TelemetryScreen.kt       Status card, overview tiles, grouped decoded signals
    ├── HistoryScreen.kt         Ride list and per-ride sample detail
    ├── Components.kt            Status pill, section card, signal rows
    ├── Format.kt                Time/duration/number formatting
    └── theme/Theme.kt           Material 3 light/dark colour schemes
```

**Data flow:** Compose screen -> `AppViewModel` -> `ScooterApi` (network on
`Dispatchers.IO`) -> `StateParser` -> `ScooterState` -> Compose state and
`RideRepository`. SQLite writes also run on `Dispatchers.IO`. Polling runs in
`viewModelScope` and is started/stopped by `LifecycleResumeEffect`, so it only
runs while the live screen is resumed.

### API contract used

| Call | Auth | Notes |
| --- | --- | --- |
| `GET /api/v1/health` | none | `{"ok":true,"connected":<bool>}` |
| `GET /api/v1/state` | `x-api-key` header | Large flat JSON; see `StateParser` |
| `POST /api/v1/pair` | 6-digit code body | `{"code":"123456"}` -> `{"api_key":"..."}`; 401 invalid code, 429 rate limited |

## Dependencies

Deliberately light:

- Android Gradle Plugin 9.4.1 with built-in Kotlin 2.2.10 and the Compose
  compiler plugin 2.2.10.
- Compose BOM `2026.09.00` (Compose 1.12.1, Material 3 1.4.0).
- `activity-compose` 1.13.0, `lifecycle-runtime-compose` /
  `lifecycle-viewmodel-compose` 2.11.1, `kotlinx-coroutines-android` 1.10.2.
- Tests: JUnit 4.13.2 and the real `org.json` implementation.
- OpenStreetMap rendering: `org.osmdroid:osmdroid-android:6.1.20` (Apache-2.0,
  the latest published release; built against compileSdk 34, consumed under
  compileSdk 37 / targetSdk 35 / minSdk 29). No API key; tiles come from the
  public OSM tile service and are disk-cached under `cacheDir/osmdroid`. The
  live scooter marker and accuracy circle on the telemetry screen use it;
  attribution ("© OpenStreetMap contributors", via osmdroid's
  `CopyrightOverlay` plus a caption under the map) is always shown.

No OkHttp/Retrofit (plain `HttpURLConnection`), no Room (plain SQLite), no
DataStore (SharedPreferences), no navigation library.

## Tests

`.\gradlew.bat :app:testDebugUnitTest` currently runs **30 tests**, all
passing:

- `StateParserTest` (7): full payload, null vs. false, defaults, nested maps,
  zero values, invalid JSON.
- `ConnectionSettingsRulesTest` (12): default port, host normalisation, port
  range, 6-digit pairing code, full validation.
- `PairingResponseTest` (5): API-key extraction from pairing responses.
- `ScooterApiTest` (6): HTTP client against a local JDK `HttpServer` - API-key
  header, parsed state, 401 mapping, malformed JSON, pairing POST body,
  connection-refused mapping.

No instrumentation or emulator tests are included.

## Scope and limitations

- **Trusted LAN only.** The scooter API is plaintext HTTP, and the app enables
  cleartext traffic (`android:usesCleartextTraffic="true"`). There is no TLS.
- The API key is stored in plain SharedPreferences - not encrypted, no
  Keystore.
- No relay, no end-to-end encryption, no crypto (intentionally deferred).
- No mDNS discovery or QR scanning; host/port and key/code are typed by hand.
- No background service: polling and ride recording stop when the live screen
  is paused. Returning to it starts a new ride row.
- Ride history is local SQLite only - no export, deletion, maps or cloud sync.
  If the process dies mid-ride, that ride has no end time and shows as
  "in progress".
- The host field accepts a hostname or IPv4 address without a port; IPv6 is
  not handled.
- Pairing is single-use. Re-pairing requires clearing the scooter service's
  app data, as documented by that service.
- The Compose BOM is pinned to `2026.09.00` because the installed SDK platform
  is `android-37.0`; Compose 1.13.x requires `compileSdk 37.1`.
- No custom launcher icon or string localisation yet.
