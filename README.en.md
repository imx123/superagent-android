# superagent-android

The Android secondary node of Personal Super-agent. The phone dials out to the desktop control plane, receives assignments and runs Worker turns, and adds native permission sync, local memory and native tools you authorize per source (files, calendar, notifications, reminders).

中文: [README.md](README.md)

## Status

In development (alpha). Host-side verification: 838 JVM tests in 92 test classes pass and `lintTrial` reports 0 errors. The first public pre-release, [v0.2.0-alpha.1](https://github.com/imx123/superagent-android/releases/tag/v0.2.0-alpha.1), contains the debug build only.

Device acceptance is still open: ColorOS permissions, the notification listener, background behaviour, the real model path and end-to-end pairing have not been run on a device. See [project_handoff.md](project_handoff.md) for the per-round records.

## Relation to the control-plane repository

- The control plane and node protocol live on the `main` branch of the [Superagent control-plane repository](https://github.com/imx123/super-personal-assistant).
- Wire formats, ADRs and acceptance decisions live in `docs/roadmap/android-native/` of that repository; the phone sources and notification sharing endpoints are described in `docs/phone-native-sources.zh-CN.md`.
- This repository holds the Android implementation, its tests and the handoff records. When the protocol changes, record the other side's commit on both sides.

## Build

JDK 17 and Android SDK 37 are required. The repository uses Gradle 9.3.1 and checks the Aliyun dependency mirrors first (see `settings.gradle.kts`). The minimum is Android 7.0 (API 24) and the target is API 37.

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

The debug package is `superagent.android.debug`. Add `-PsuperagentAcceptance=true` for the standalone acceptance package `superagent.android.acceptance`. Run `./gradlew :app:assembleTrial` for the separate trial package `superagent.android.trial`. See the [Android 17 trial guide](TRIAL-ANDROID-17.zh-CN.md).

Some capabilities have a system-version floor: sharing notification titles and bodies needs Android 12 (API 31), and older versions send only the application name and time; safe writes to a selected document need Android 11 (API 30), and older versions can only read.

## Releases

[v0.2.0-alpha.1](https://github.com/imx123/superagent-android/releases/tag/v0.2.0-alpha.1) is a pre-release with the debug build only: debuggable, signed with a debug key and not hardened for release. It suits trials and acceptance, not long-term daily use.

## Layout

| Path | Contents |
| --- | --- |
| `app/src/main/kotlin/superagent/android/node/` | Node connection, commands and events, token exchange and connection credentials |
| `app/src/main/kotlin/superagent/android/worker/` | Worker runtime, model routing, report and receipt outboxes |
| `app/src/main/kotlin/superagent/android/permission/`, `policy/` | Permission sync (including per-resource deadlines), per-session policy and the phone-use gateway |
| `app/src/main/kotlin/superagent/android/memory/` | Candidate uplink, approved-memory downlink and FTS5 search |
| `app/src/main/kotlin/superagent/android/nativecapability/` | Native tools, notification sources and sharing, reading and patching selected documents, calendar |
| `app/src/main/kotlin/superagent/android/local/` | Local tasks and scheduled triggers |
| `app/src/main/kotlin/superagent/android/phone/` | UI (Jetpack Compose), short-code pairing and its transport |
| `app/src/main/kotlin/superagent/android/phoneuse/`, `nativeschedule/` | Controlled phone use and local reminders |
| `app/src/debug/`, `app/src/testDebug/` | Debug entry points and host tests |
| `project_handoff.md` | Per-round handoff and acceptance records |

## Third-party dependencies

`cc.noharry:agent-runtime`, `com.squareup.okhttp3:okhttp`, `androidx.sqlite:sqlite-bundled`, `androidx.work:work-runtime` and `junit:junit`; see `app/build.gradle.kts` for the versions. The formal NOTICE is still to be reviewed at integration.

## License

GPL-3.0-or-later, see [LICENSE](LICENSE).
