# superagent-android

The Android secondary node of Personal Super-agent. The phone dials out to the desktop control plane, receives assignments and runs Worker turns, and adds native permission sync and local memory.

中文: [README.md](README.md)

## Status

In development. Phase 6 passed 767 Android JVM tests on a Windows host. Device acceptance still covers Android permissions, revocation during running tasks, and protected windows. See [project_handoff.md](project_handoff.md) for the per-round records.

## Relation to the control-plane repository

- The control plane and node protocol live on the [next branch of the Superagent control-plane repository](https://github.com/imx123/super-personal-assistant/tree/next).
- Wire formats, ADRs and acceptance decisions live in `docs/roadmap/android-native/` of that repository.
- This repository holds the Android implementation, its tests and the handoff records. When the protocol changes, record the other side's commit on both sides.

## Build

JDK 17 and Android SDK 37 are required. The repository uses Gradle 9.3.1 and checks the Aliyun dependency mirrors first (see `settings.gradle.kts`).

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

The debug package is `superagent.android.debug`. Add `-PsuperagentAcceptance=true` for the standalone acceptance package `superagent.android.acceptance`. Run `./gradlew :app:assembleTrial` to build the separate 12/10 trial package. See the [Android 17 trial guide](TRIAL-ANDROID-17.zh-CN.md).

## Layout

| Path | Contents |
| --- | --- |
| `app/src/main/kotlin/superagent/android/node/` | Node connection, commands and events, token exchange |
| `app/src/main/kotlin/superagent/android/worker/` | Worker runtime, model routing, report and receipt outboxes |
| `app/src/main/kotlin/superagent/android/permission/`, `policy/` | Permission sync, per-session policy and the phone-use gateway |
| `app/src/main/kotlin/superagent/android/memory/` | Candidate uplink, approved-memory downlink and FTS5 search |
| `app/src/main/kotlin/superagent/android/local/` | Local tasks and scheduled triggers |
| `app/src/debug/`, `app/src/testDebug/` | Debug entry points and host tests |
| `project_handoff.md` | Per-round handoff and acceptance records |

## Third-party dependencies

`cc.noharry:agent-runtime`, `com.squareup.okhttp3:okhttp`, `androidx.sqlite:sqlite-bundled`, `androidx.work:work-runtime` and `junit:junit`; see `app/build.gradle.kts` for the versions. The formal NOTICE is still to be reviewed at integration.

## License

GPL-3.0-or-later, see [LICENSE](LICENSE).
