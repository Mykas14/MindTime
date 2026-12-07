# MindTime

Family screen-time management and parental controls built on the FeedPause V1.0 offline Kotlin architecture and the MindTime SRS.

## What is included

- **Shared OOP Core (`app/src/main/kotlin/org/mindtime/app/core/`)**:
  - `UsersAndLinks.kt`: `User` → `Parent` / `Student` (inheritance & polymorphic `dashboard()`), single-use 10-minute `PairingCode`, and `FamilyLink` authorization/revocation.
  - `PolicyCore.kt`: `ProtectedApps`, `AppRule` (revision-guarded `acknowledge()`), `FocusSession`, `PolicyEnforcer`, `PolicyAgent` (merges parent rules and focus sessions), and `PolicyService`.
  - `TimeRules.kt` & `MonitoringAndReports.kt`: multi-app `AppUsageReplay`, idempotent `Intervals`, `PermissionState`, `Monitor` (continuous-scrolling + optional brightness/sound warnings), `SleepEstimator` (labels missing overnight data as `Unavailable`), `DailyUsageReport`, and `WeeklyReport`.
- **Android Application (`app/src/main/kotlin/org/mindtime/app/`)**:
  - `MainActivity.kt` & `NativeUi.kt`: Parent & Student dashboards, pairing confirmation dialog, Focus Session selector, and permission/warning settings.
  - `MonitorService.kt`: Accessibility-based app enforcement overlay (showing Parent vs Focus restriction reason), continuous-scroll check, optional light/sound checks (never saving raw audio), and background sync.
  - `SecureStore.kt`: `AndroidKeyStore` AES-GCM encrypted session/token storage.
  - `SyncClient.kt`: Supports **Local Demo Mode** (single-device Parent + Student offline) and **Local Sync Server Mode** (two-device / emulator).
- **Local Sync Server (`server/MindTimeServer.kt`)**: Zero-dependency JVM HTTP/HTTPS server sharing the exact same `PolicyService`.

## Run Tests

```powershell
.\scripts\test-core.ps1
```

Runs interval/replay checks, OOP assertions, all SRS acceptance criteria (`AC-01` through `AC-07`), and a live HTTP server test with 100 online rule-delivery trials (`NFR-04`).

## Build the Offline Android APK

```powershell
.\scripts\build-offline.ps1
```

Outputs and verifies `build\MindTime-offline-debug.apk` using Android Studio's Kotlin compiler and D8 plus your local Android SDK.

## Run the Local Sync Server (for 2-device / Emulator testing)

```powershell
.\scripts\run-server.ps1 -Port 8080
```

- On an Android Emulator, use server URL `http://10.0.2.2:8080`.
- For physical devices over LAN, pass `-TlsKeystore <jks> -TlsPassword <pass>` for HTTPS (global cleartext traffic is disabled by `network_security_config.xml`).
