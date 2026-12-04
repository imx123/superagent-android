# superagent-android

Personal Super-agent 的 Android 副节点。手机主动连接桌面控制面，接收派工并执行 Worker 回合，同时提供原生权限同步和本地记忆。

English: [README.en.md](README.en.md)

## 状态

开发中。Phase 6 已通过 Windows 主机验收，Android JVM 测试共 767 项。系统权限、运行中撤权和受保护窗口仍待 Phase 6 真机验收。逐轮记录见 [project_handoff.md](project_handoff.md)。

## 与控制面仓库的关系

- 控制面和节点协议在 [Superagent 控制面仓库的 next 分支](https://github.com/imx123/super-personal-assistant/tree/next)。
- 线格式、ADR 和验收决策在控制面仓库的 `docs/roadmap/android-native/`。
- 本仓库只放 Android 实现、测试和交接记录。改动协议时，两边都要记录对方的提交。

## 构建

需要 JDK 17 和 Android SDK 37。仓库使用 Gradle 9.3.1，依赖优先从阿里云镜像获取（见 `settings.gradle.kts`）。

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

调试包的包名是 `superagent.android.debug`。加 `-PsuperagentAcceptance=true` 构建独立验收包，包名 `superagent.android.acceptance`。12/10 候选可用 `./gradlew :app:assembleTrial` 构建独立试用包，见 [Android 17 试用指南](TRIAL-ANDROID-17.zh-CN.md)。

## 目录

| 路径 | 内容 |
| --- | --- |
| `app/src/main/kotlin/superagent/android/node/` | 节点连接、命令与事件、令牌交换 |
| `app/src/main/kotlin/superagent/android/worker/` | Worker 运行时、模型路由、报告与回执 |
| `app/src/main/kotlin/superagent/android/permission/`、`policy/` | 权限同步、逐会话策略与电话使用网关 |
| `app/src/main/kotlin/superagent/android/memory/` | 记忆候选上行、已审核记忆下行与 FTS5 检索 |
| `app/src/main/kotlin/superagent/android/local/` | 本地任务与定时触发 |
| `app/src/debug/`、`app/src/testDebug/` | 调试入口与主机测试 |
| `project_handoff.md` | 逐轮交接与验收记录 |

## 第三方依赖

`cc.noharry:agent-runtime`、`com.squareup.okhttp3:okhttp`、`androidx.sqlite:sqlite-bundled`、`androidx.work:work-runtime`、`junit:junit`，版本见 `app/build.gradle.kts`。正式 NOTICE 待在集成时复核。

## 许可证

GPL-3.0-or-later，见 [LICENSE](LICENSE)。
