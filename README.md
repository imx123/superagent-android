# superagent-android

Personal Super-agent 的 Android 副节点。手机主动连接桌面控制面，接收派工并执行 Worker 回合，同时提供原生权限同步、本地记忆，以及按你选择授权的本机工具（文件、日历、通知、提醒）。

English: [README.en.md](README.en.md)

## 状态

开发中（alpha）。主机侧验证：92 个测试类共 838 项 JVM 测试通过，`lintTrial` 0 错误。首个公开预发布 [v0.2.0-alpha.1](https://github.com/imx123/superagent-android/releases/tag/v0.2.0-alpha.1) 只包含 debug 构建。

真机验收尚未完成：ColorOS 授权、通知监听、切后台、真实模型链路、端到端配对都没有在设备上跑过。逐轮记录见 [project_handoff.md](project_handoff.md)。

## 与控制面仓库的关系

- 控制面和节点协议在 [Superagent 控制面仓库](https://github.com/imx123/super-personal-assistant) 的 `main` 分支。
- 线格式、ADR 和验收决策在控制面仓库的 `docs/roadmap/android-native/`；手机来源与通知共享的接口说明在 `docs/phone-native-sources.zh-CN.md`。
- 本仓库只放 Android 实现、测试和交接记录。改动协议时，两边都要记录对方的提交。

## 构建

需要 JDK 17 和 Android SDK 37。仓库使用 Gradle 9.3.1，依赖优先从阿里云镜像获取（见 `settings.gradle.kts`）。最低支持 Android 7.0（API 24），目标 API 37。

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

调试包的包名是 `superagent.android.debug`。加 `-PsuperagentAcceptance=true` 构建独立验收包，包名 `superagent.android.acceptance`。`./gradlew :app:assembleTrial` 构建独立试用包，包名 `superagent.android.trial`，见 [Android 17 试用指南](TRIAL-ANDROID-17.zh-CN.md)。

部分能力有系统版本下限：通知标题与正文的共享需要 Android 12（API 31），更早的版本只发应用名和时间；对已选文档的安全写入需要 Android 11（API 30），更早的版本只能读取。

## 发布

[v0.2.0-alpha.1](https://github.com/imx123/superagent-android/releases/tag/v0.2.0-alpha.1) 是预发布，只含 debug 构建：可调试，用调试密钥签名，没有做发布加固，适合试用和验收，不适合长期日常使用。

## 目录

| 路径 | 内容 |
| --- | --- |
| `app/src/main/kotlin/superagent/android/node/` | 节点连接、命令与事件、令牌交换与连接凭据 |
| `app/src/main/kotlin/superagent/android/worker/` | Worker 运行时、模型路由、报告与回执 |
| `app/src/main/kotlin/superagent/android/permission/`、`policy/` | 权限同步（含单资源期限）、逐会话策略与电话使用网关 |
| `app/src/main/kotlin/superagent/android/memory/` | 记忆候选上行、已审核记忆下行与 FTS5 检索 |
| `app/src/main/kotlin/superagent/android/nativecapability/` | 本机工具、通知来源与共享、已选文档的读取与补丁写入、日历 |
| `app/src/main/kotlin/superagent/android/local/` | 本地任务与定时触发 |
| `app/src/main/kotlin/superagent/android/phone/` | 界面（Jetpack Compose）、六位码配对与配对传输 |
| `app/src/main/kotlin/superagent/android/phoneuse/`、`nativeschedule/` | 受控手机使用与本机提醒 |
| `app/src/debug/`、`app/src/testDebug/` | 调试入口与主机测试 |
| `project_handoff.md` | 逐轮交接与验收记录 |

## 第三方依赖

`cc.noharry:agent-runtime`、`com.squareup.okhttp3:okhttp`、`androidx.sqlite:sqlite-bundled`、`androidx.work:work-runtime`、`junit:junit`，版本见 `app/build.gradle.kts`。正式 NOTICE 待在集成时复核。

## 许可证

GPL-3.0-or-later，见 [LICENSE](LICENSE)。
