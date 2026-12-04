# 项目交接说明 — superagent-android

## 2026-12-04 合入 12/10 Android 17 试用候选

- Astra 补丁以 e8c8eb0 为父版本重放，内容核对后合入本地 main 的 e70c7eb。配套控制面为本地 next 的 b4453e6。试用包使用独立包名 superagent.android.trial。
- 「Superagent 任务」加入通知与日历预览、本人确认签名、Windows 读取结果、任务跟踪与另行交办。通知默认只带应用和时间，用户可逐条选择符合条件的公开标题。进入 Windows 的项目协作是单独授权的路径。
- Debug 和 Trial 构建可截图，保留原有系统授权检查。阿里云 Maven 镜像优先。Windows 主机用 JDK 17、Gradle 9.3.1 与 Android SDK 37.0 复验。78 个 JVM 套件共 769 项通过，Trial Lint 0 错误、134 个警告，Trial APK 构建成功。
- 随包签名 APK 的 SHA-256 为 076375e00aa324f62991a196e7d0e44b02444473ddf79c6142de7ca2ad1a32a9，v2 签名已独立核对。该文件对应 Astra 候选。本地构建的试用 APK 含截图修正，尚未签名。本轮未装机，未启动真实 DSH / M4 试用。

## 2026-12-04 Android Phase 6 主机交付与暂停点

- 原生界面可执行、取消和查看本地任务与工具记录，记录可跨进程查看。已中断的历史任务不会自行重跑。工作意图可离线确认入队，重连按原 ID 查回执并同步。记忆页显示候选审核状态、实际下发与本地缓存状态。
- 权限按会话和资源生效。可信界面可扩缩权、编辑范围和有效期、撤销及处理双端冲突。冲突页显示两端规则，可由当前安装密钥签署用户选择。同步传入的收紧会落盘并中断目标会话的运行中回合。单资源有效期在本机执行。
- 原生日常能力已接入 Intent / HTTPS Deep Link、日历、通知摘要、系统文件及媒体选择、WorkManager 提醒和可降级的精确闹钟。Phone Use 提供有界界面结构和滚动，可对获准会话、应用和资源执行一次用户确认的点击，动作前核对窗口和覆盖层，动作后复核。调试包可截图，ADB 可用 adb shell content call --uri content://superagent.android.debug.adb --method phase6-status 读取验收状态。
- 主机验收通过 79 个套件共 767 项，含真实 Kotlin / TypeScript 本机 HTTPS 的单资源撤销与跨节点工作意图回执对账。调试包 app/build/outputs/apk/debug/superagent-android-phase6-20261204-debug.apk 的包名为 superagent.android.debug，APK v2 签名通过，SHA-256 为 8D89B051962CC65F36773BFC8E847321CA7AE6117D3827F4414908EC97CB1117。
- 按本轮暂停要求，在主机验证及签名检查后停。下一轮从同一包的真机验收开始，重点是系统授权缺失与撤回、双端冲突裁决、运行中撤权、精确闹钟降级、受保护窗口及分屏和悬浮层拒绝动作。本轮未装机。

## 2026-12-04 Android Phase 6 原生日常能力与跨节点意图

- 「节点连接」已接入「本机工具」「本机提醒」和「提交到控制面」。本机工具支持用户选定的 Intent / HTTPS 入口、Calendar Provider、通知摘要和系统 SAF/媒体选择。日历读取可由本人只授权给下一次本地回合。授权绑定会话及日历选择，回合结束后撤回。
- 本机提醒经 WorkManager 持久调度。Android 允许精确闹钟时可走 AlarmManager，权限不足时页面显示大致时间。两条通知通道采用同一持久认领；系统拒绝通知时不会标为送达。
- 手机可在离线时明确确认本人原话并入队，重连先查同 UUID 的回执，控制面以独立域签名验真并转交现有 Router。手机显示待发、接收和路由状态，不预造工单。
- 权限页可为指定会话与规则编辑范围和有效期。本机到期即在下一次许可判定中拒绝，不回落到旧授权。单资源有效期仅本机，整项能力变更可用现有 change_expiry 同步。来向期限、裁决和运行中中断另有后续。
- Android 70 个套件共 674 项全部通过（含精确撤销本机 HTTPS 联调）。控制面类型检查和 35 项定向测试通过。调试 APK 为 app/build/outputs/apk/debug/superagent-android-native-phase6-20261204-debug.apk，v2 签名通过，SHA-256 为 E7557FE9630E6850514CE371A274AF724770E7BBF0D8EFB0FB5CAD893CB6866B。实机系统授权、精确提醒和界面未验。

## 2026-12-04 Android Phase 6 跨端单项撤销

- 「权限管理」收回指定控制面会话的一项工具或应用资源，先落本机会话策略，重连后用原 change ID 同步。控制面只减去指定资源，保留其他资源和有效期。已有冲突仍待用户裁决。老控制面未声明支持时，手机保留原待发记录及序号。新版控制面仍能给旧客户端返回可读的权限快照。
- Claude Code 用 MiniMax M4、low 实现，用时 6 分 53 秒。按 20 分钟检查点接手，复核时保留显式先前变更的因果检查，避免重放已经被较新授予替代的撤销。
- Android 52 个套件共 548 项通过，含真 Kotlin 客户端进入本地离线待发、重开后经固定证书 HTTPS 提交到 TypeScript 控制面、丢回执并按原 ID 重提。控制面只收回目标资源，保留仅控制面知道的同能力资源、原有效期与另一会话。
- 调试 APK 位于 app/build/outputs/apk/debug/superagent-android-exact-revoke-phase6-20261204-debug.apk，APK v2 签名通过。SHA-256 为 695E4A6E2677D06F1520EB698F2762FDBF1D21A3503B3A133CC0E99E2CDB05D5。本轮未装机。

## 2026-12-04 Android Phase 6 权限管理

- 「节点连接 → 权限管理」显示本机会话和当前配对账号的会话规则。可确认后撤销整段会话，也可收回一项手机现有的许可。换配对或目标规则变化后，旧确认会失效。应用包名授权按系统解析的准确应用身份和指定会话写入。
- 单项收回立即写入手机的会话策略，后续调用会被拒绝。它仅作用于本机。现有线上缩权操作传的是整份保留清单，手机无法完整获知其中的其他资源，跨端单项收回还需要支持按指定资源撤销的同步语义。整段会话撤销仍走现有同步规则。
- 控制面区块按当前配对读取持久同步游标、待发队列、上次拉取的权限和未决冲突。页面提供手动刷新并保留输入。出队记录没有可靠签收证据时显示未知，损坏的同步文件也显示状态未知。同步客户端仍可处理队列中完整的记录。
- Claude Code 使用 MiniMax M4、low 在隔离源码快照实现，用时 5 分 4 秒。固定 20 分钟检查后由主代理独立审查，补上运行中会话的账号隔离、单项撤销边界和队列读取兼容性。Android 主机 51 个套件共 532 项全部通过。
- 调试 APK 为 app/build/outputs/apk/debug/superagent-android-permissions-phase6-20261204-debug.apk，包名 superagent.android.debug，APK v2 签名校验通过。SHA-256 为 B93D2DEA37A9275CEB8972FFDF48017BC6CC06609C308D146FC4F4AFF8F64CD3。本轮未装机。真机界面、跨端单项撤销、有效期编辑和冲突分支裁决待续。

## 2026-12-04 Phase 6 本地任务入口

- 正常启动入口「节点连接 → 本地任务」支持输入、运行、取消、查看结果和近期记录。任务使用现有 `LocalTaskController` 向设备上配置的 HTTPS 模型发送请求，控制面断开时仍可运行。界面分别显示手机联网、控制面连接和模型配置状态。
- 一次运行只接收一个请求。取消会停止在途模型请求，晚到的结果不会覆盖取消状态。应用进程内保留 20 条近期记录，退出进程后重新开始。首轮运行只调用模型，日常设备能力后续接入。
- 「模型设置」复用现有 Keystore 存储及地址校验，保存设置时不会访问模型。调试版支持粘贴密钥和截图。有效期、范围和权限冲突裁决仍属 Phase 6 后续。Phase 4 原有两项真机验收继续推后。
- 主机共 50 个套件、509 项通过。使用本机固定证书的 HTTPS 模型端点执行真实 Kotlin Runtime，确认返回结果并验证取消会关闭在途 HTTP 请求。本轮未装机，Android 界面和 Keystore 设置流程待真机验收。
- 调试 APK 为 `app/build/outputs/apk/debug/superagent-android-local-task-phase6-20261204-debug.apk`，包名 `superagent.android.debug`，v2 签名通过。SHA-256 为 `891A951CE09DAAEBA820F1790F11A2FB2745514E3AB4CA242F52867D42ABDCB4`。

## 2026-12-03 独立仓库建立

- 独立仓库的分支为 `main`。首个提交 `754c823` 导入 154 个文件、41,636 行，随后以 `272e072` 补充交接文档。当前无远端。
- 入库内容：`app/`（142 个文件）、`project_handoff.md`、`settings.gradle.kts`、`gradle.properties`、`.gitignore`、`.gitattributes`、中英文 `README.md` 与 `README.en.md`、GPL-3.0-or-later 的 `LICENSE`、Gradle 8.11.1 wrapper。
- `.gitignore` 扩到覆盖 `.tmp/`、`.tmp-*`、探测脚本、`*.apk` 和 Android Studio 文件；这些文件仍在磁盘上，只是不入库。
- 仓库级 git 身份设为 `imx123 <96425710+imx123@users.noreply.github.com>`，全局未配置。
- 本轮没有跑 Gradle 构建：wrapper 由本机 Gradle 8.11.1 生成，下载地址与本机缓存一致。最近一次主机测试报告是 18:52 的 476 项通过，早于本次改动。
- 第三方 NOTICE（`cc.noharry:agent-runtime`）仍待复核。
- 私有远端与推送安排待用户确认。线格式与 ADR 在控制面仓库的 `docs/roadmap/android-native/`。

## 2026-12-03 Phase 5B 原生记忆闭环

- 「节点连接 → 记忆」支持用户确认声明、复制安装公钥和提交已有外部观察处置记录。声明用 Android Keystore 的 P-256 密钥签名，连线前也可落盘。节点服务重连后优先查原意图的回执，候选交由控制面现有审核流程处理。
- 「记忆 → 已审核记忆」支持中文关键词离线检索。后台节点服务启动、重连和定期核对有效清单，只下载缺失或变化的正文。SQLite 正文与 FTS5 索引在一次事务中更新，按新的完整清单清理删除或不再授权的记忆。首版关键词检索使用 AndroidX bundled SQLite 2.6.0。
- 主机回归 45 个套件、476 项通过。真实 Kotlin 和 TypeScript 控制面经本机 HTTPS 联调，通过离线持久入队、首个回执丢失后重开按原 ID 查回执、人工审核、实际 FTS5 中文离线检索、正文增量下载和删除后的对账。联调用 Windows JVM P-256 签名替代设备 Keystore。
- 调试 APK 为 `app/build/outputs/apk/debug/superagent-android-memory-phase5b-20261203-debug.apk`，包名 `superagent.android.debug`，版本码 1，APK v2 签名通过。SHA-256 为 `32AFB8C80C8D4B64DDEA72E626AA8EE55C2EFCE8458FC474AFD506BCD13EDB1B`。
- 调试包允许截图。ADB 使用 `adb shell content call --uri content://superagent.android.debug.adb --method memory-status` 查看状态、候选计数及最近同步时间。将方法改成 `memory-refresh` 可唤醒运行中的记忆客户端。
- 一加 PJZ110（Android 17）的已安装 APK 与上述 SHA-256 一致。用户在原生页面亲自确认，ADB 记录到 1 条离线候选。Tailscale 无法建立 TCP 8443 后，临时经 USB 把原意图和原签名提交给同一隔离控制面。控制面验签通过，只接收 1 条待人工审核候选。审核后手机下载成功，真机 SQLite 有 1 条正文和 1 条中文 FTS5 命中。
- 续验使用同一 APK、控制面数据库和 USB 证书。恢复前手机原库仍有 1 条记忆；USB 转发未开启且手机的验收端口不可达时，用户在原生「已审核记忆」界面用「青竹」查到原测试记忆。控制面删除后恢复 USB，客户端对账成功，真机 SQLite 正文和 FTS5 命中都变为 0，数据库文件不再含测试正文。
- 移动数据经 Tailscale 复验通过。Windows 主机直接监听 8443 后，手机 TCP 探测通过。复用原节点、公钥和控制面，移除 USB 转发，使用 ADB 确认蜂窝和应用的 `tailscale0` 路由。手机完成注册、上传 1 条新签名候选、审核后的增量下载，以及删除后的正文和 FTS5 清理。已删除的旧意图被控制面拒绝，返回 HTTP 410。
- 复验后已关闭隔离控制面及临时监听，通过 ADB 卸载 `superagent.android.debug` 并核对包已移除。Phase 4 的 JobScheduler 与系统重建节点服务仍按用户安排另验。

## 2026-12-03 Phase 5A 原生权限同步客户端

- 节点服务启动后带起 Android 原生权限同步线程，重连先全量对账，在线按游标轮询。受信权限页在写入控制面会话的变更时保存因果基准。客户端按原 ID 和设备序重试，上传确认不会移动下行游标。
- 来向只应用能够归属到本机运行中控制面会话的收紧或撤权。冲突按能力隔离，已有本机策略日志、调试操作及本机会话没有被重新标记为用户同步意图。旧安装纪元和历史缺口有状态可查。
- Android 主机共 406 项通过，其中 53 项权限同步 JVM 用例与 1 项 Kotlin／TypeScript 本机 HTTPS 联调。实测手机身份提交控制面会话变更、桌面身份上行另一条记录、手机客户端重开后按原安装纪元拉取，两条记录各生效一次。
- 调试 APK 为 `app/build/outputs/apk/debug/superagent-android-permission-sync-20261203-debug.apk`，包名 `superagent.android.debug`，版本码 1，APK v2 签名通过。SHA-256 为 `2E488A74C264CDB46684C68B8AC8A6CD043B86F7490B3F83D69AC3721F2B5AB2`。调试状态命令为 `adb shell content call --uri content://superagent.android.debug.adb --method permission-sync-status`。本轮未操作手机。
- 待接范围包括本机会话的持久 Task／Session 绑定、用户冲突裁决、桌面正式客户端及历史缺口中的撤权事实。Android 系统定时器与自动重建服务的 r5 真机验收按用户安排推后。

## 2026-12-03 原生本地定时触发 r5

- r5 独立验收包 `app/build/outputs/apk/debug/superagent-android-acceptance-20261203-r5.apk`，包名 `superagent.android.acceptance`，versionCode 5，签名 v2 已核验，SHA-256 `EF40042E490A48DD300D183E40AD21DF55CE45B8904A2C5A11CB4B5A3F29C03B`。主机常规 Android JVM 测试 352 项通过。
- `LocalTriggerJobs` 和 `LocalTriggerJobService` 已接入 Android JobScheduler 和 `LocalTaskController`。规则由应用预先提供，认领持久化先于执行。电脑用例覆盖同编号防重、规则版本变更和撤回、进程中断、账本压实与无外部模型的调试回合。调试 ADB 方法为 `trigger-schedule`、`trigger-status`、`trigger-cancel`。
- 桌面工作树的 `.artifacts/android-phase4-device-recovery-20261203/interop` 保存恢复驱动。主机双进程、固定 HTTPS 模型响应及控制面对账通过，旧回执在 503 后以原字节重投并只应用一次。本轮没有操作手机。后续用 r5 验证系统实际执行 JobService 和记住用户启停状态后的服务重建。
- 05:18 续接后完成恢复驱动主机复验。六种模拟 ADB 路径和成功、未出现新进程两条主机对账回放均符合预期。未出现新 PID 时驱动返回状态 3，控制面提前结束。r5 APK 的散列仍与上面一致。

## 2026-12-03 独立验收包 r4

- 独立调试包 `superagent-android-acceptance-20261203-r4.apk`，包名 `superagent.android.acceptance`，versionCode 4，APK v2 签名通过，SHA-256 `7F29546CC66A0385AA72914083BD94D1F80A33CE17B4DE7B9B8DD909C85C8B0A`。Android JVM 回归 346 项通过。
- Android 13 起，验收页在用户开始时申请通知权限。停止取消当前请求，结束后只清理该轮验收写入的配置。真机验证可以截图，停止后用新码重开。r4 调试构建的节点连接、权限和验收页均未启用防截图。测试包优先保证测试方便、可重复和结果可分享。
- 一加 13 经 USB 回环以及 r4 的移动数据和 Tailscale 均通过六步：注册、派工、报告、指定回合中断、断流重连和回执重投。r4 记录一条业务报告、一条终局回执，待确认停止为零。验收后经 ADB 卸载临时 APK 并确认移除。服务端记录见桌面工作树的 Phase 4 记录。

## 2026-12-02 Phase 4 集成状态与手机验收入口

- 当前包使用独立包名 `superagent.android.acceptance`。APK v2 签名通过，SHA-256 为 `7743530FA07B7A0883DFFE457E45DEEA9C9AB95CF79F2234054CFF184200F776`。安装包在 `app/build/outputs/apk/debug/superagent-android-acceptance-20261202-r2.apk`。
- 原生服务已将 `control_report` 持久化和重投、短凭据交换、逐会话本地撤权、归档回执与权限收窄接入同一 Worker 生命周期。前台服务每次真正重建使用新运行标识，网络断流继续使用原标识。本地任务调试入口接入应用私有的持久策略存储。Headless 预授权规则入口已有用例，系统定时接线尚未接入。
- 最终构建 `:app:assembleDebug :app:testDebugUnitTest` 通过，31 个套件共 345 项。控制面类型检查及 61 项定向回归通过。使用真实控制面和 Kotlin 传输、Runtime 的本机 TLS 回放通过六步，包括报告确认与停止回执重投。历史分段记录里的“未构建”和“待接线”保留其原始时间点。
- 手机用移动数据及 Tailscale 打开「节点验收」，粘贴电脑主机提供的本轮配对码，保持默认测试模型并点「开始验收」。桌面工作树的 `tooling/android-native/TAILNET-ACCEPTANCE.zh-CN.md` 有启动方式。r2 只启用「节点验收」启动入口，重试时显示当前连接错误。首次手机尝试未注册到主机，电脑侧 HTTPS 200、对手机的 Tailscale ping 和定向 8443 防火墙规则已核对。实际切网、长时锁屏、Doze、系统进程回收、服务限额和真实模型另验。

## 2026-12-02 Phase 4 Android Worker 适配器契约补全：`session.archive` 与 `permission.set`

本轮只做 Kotlin 原生半边的**线路与应用接线**：`node/OutboundNodeClient.kt`、`node/NodeWire.kt`、
`node/NodeCommandProcessor.kt`（外加两个新文件 `node/NodeWorkerSeams.kt`、
`node/NodeWorkerPermission.kt`）与 `node` 相关测试。

**未触碰**：`worker/AndroidWorkerRuntime.kt`（Codex 所有）、`NodeTransport`、`NodeConnectionService`、
调试 UI、策略、TypeScript。DSH 范围未变（本项目内无 DSH 文件）。本轮**没有**跑测试、构建、ADB、
Git、网络——新增测试按要求只写不执行。

### 改动文件（精确路径）

- `app/src/main/kotlin/superagent/android/node/NodeWire.kt`
  - 新增命令词表 `session.archive`（`TYPE_SESSION_ARCHIVE` / `isSessionArchive`）与
    `permission.set`（`TYPE_PERMISSION_SET` / `isPermissionSet`），两者都纳入 `carriesWork`，
    因此解码器保留整段命令体，供共同信封、`sessionId` 与 `permission` 校验使用。
  - 新增节点级错误码/文案：
    `archive-not-confirmed`、`permission-refused`、`permission-not-confirmed`，
    以及 `MESSAGE_SESSION_NOT_OWNED` / `MESSAGE_ARCHIVE_NOT_CONFIRMED` /
    `MESSAGE_PERMISSION_REFUSED` / `MESSAGE_PERMISSION_NOT_CONFIRMED` / `MESSAGE_SESSION_TERMINAL`。
  - 新增状态词 `STATUS_ARCHIVED = "archived"`（与回执词表里的 `archived` 同一个词）。
  - `capabilities(workerAvailable, receiptStoreAvailable)` 与 `status(..., receiptStoreAvailable)`：
    - 基础能力不变：`worker.create`、`session.message`、`session.cancel`（既有证明路径保持原样）。
    - 有 Worker 时追加：`turn-interrupt`、`session-inspect`、`permission.set`。
    - **有 Worker 且有回执库时**才追加 `session.archive`（归档必须先落盘终局回执再应答）。
    - 不公布桌面 Git 评审、持久会话续跑、投递证据：本节点一个都不做（用能力表与测试固定）。
  - `NodeWorkerWire` 新增 `permissionOf(payload)`（读命令体根部的 `permission`）与
    `profilePermissionOf(payload)`（读 `profile.permission`，即会话创建时的权限权威）。

- `app/src/main/kotlin/superagent/android/node/NodeWorkerPermission.kt`（新增）
  - 协议权限词表与阶梯：`read-only`（最窄）< `workspace-write`。
  - `rank` / `isSupported` / `narrows(current, requested)`：`narrows` 只在“同级或更窄”时为真，
    未知模式一律 false（未知模式绝不被读成别的模式）。

- `app/src/main/kotlin/superagent/android/node/NodeWorkerSeams.kt`（新增）
  - `NodeWorkerArchiveBridge.stoppedBindingOf(sessionId)`：给“已经停掉的会话”的绑定。
  - `NodeWorkerPermissionBridge.permissionOf(sessionId)` / `applyPermission(sessionId, permission)`。
  - `archiveBridgeOf(candidate)` / `permissionBridgeOf(candidate)`：按形状发现桥接，
    所以 **Codex 在 Runtime 里实现这两个接口后不需要改任何装配代码**。

- `app/src/main/kotlin/superagent/android/node/NodeCommandProcessor.kt`
  - `decideWork` 新增准入：`session.archive` 必须带 `sessionId`；`permission.set` 必须带
    `sessionId` 且 `permission` 必须是协议支持的模式，否则按 `invalid-work-command` /
    `permission-refused` 拒绝（不进 Worker 运行时）。
  - 构造函数新增 `receiptStoreAvailable: Boolean = false`（默认不破坏既有调用），
    状态体据此公布能力。

- `app/src/main/kotlin/superagent/android/node/OutboundNodeClient.kt`
  - 构造函数新增两个**可选**参数（都在 `onStatus` 之前，既有调用点不变）：
    `archiveBridge: NodeWorkerArchiveBridge? = null`、`permissionBridge: NodeWorkerPermissionBridge? = null`；
    传 null 时自动按形状取 Worker 自己实现的桥接。
  - 新增运行期内存状态（换节点时清空）：`stoppedSessions`（本轮真停过的会话绑定）、
    `archivedSessions`（本轮真归档过的会话绑定）、`sessionPermissions`（已知会话的权限）。
  - `runWork` 新增分派：`session.archive` → `archiveSession(...)`；
    `permission.set` → `applyPermission(...)`；`worker.create` 成功后记下
    `profile.permission` 作为该会话的权限权威。
  - `archiveSession`：用运行时停掉会话（回合真的结束、运行时真的释放），
    **停掉之前先写 `status="archived"` 的终局回执**，回执落盘成功才应答；
    已停过的会话（运行时只写一次停止记录）从运行期内存或 `NodeWorkerArchiveBridge` 取绑定，
    取不到就以 `archive-not-confirmed` 拒绝（**不伪造归档成功**）。
  - `persistReceipt/receiptCandidate/receiptKey` 增加 `status` 参数：停止回执与归档回执
    是两张不同身份的回执，互不覆盖；两者都走同一条 outbox + uploader 持久投递流水线。
  - `inspectSession` 叠加归档状态：本轮真归档过的会话回报 `archived`，不再回报 `stopped`；
    本节点不拥有的会话仍然是 `found=false`（未知）。
  - `applyPermission`：只允许**收窄**（`narrows`）；未知模式、想放宽、未知会话、
    终态会话（stopped/stopping/archived）、读不到当前权限，全部以明确错误码拒绝；
    有桥接时运行时先接受才应答；桥接不存在时只在本轮内存里记录收窄结果。
    **远端策略不会清除手机上的持久本地撤权，不会改用户设置、不会改本地任务权限、不会解锁任何工具。**

- 新增测试（按要求**只写不执行**）：
  - `app/src/testDebug/kotlin/superagent/android/node/NodeSessionArchiveTest.kt`
  - `app/src/testDebug/kotlin/superagent/android/node/NodePermissionSetTest.kt`
  - 扩充 `app/src/testDebug/kotlin/superagent/android/node/NodeCommandProcessorTest.kt`
  - 扩充 `app/src/testDebug/kotlin/superagent/android/node/NodeWireTest.kt`

### 线格式（与控制面的约定）

```json
{"protocolVersion":1,"nodeId":"...","idempotencyKey":"...","at":"...","type":"session.archive","sessionId":"..."}
{"protocolVersion":1,"nodeId":"...","idempotencyKey":"...","at":"...","type":"permission.set","sessionId":"...","permission":"read-only"}
```

归档后的会话读取（`session.inspected` 的 `inspection.status`）为 `"archived"`。

### 需要 Codex 在 Runtime 里落的补丁（精确）

`worker/AndroidWorkerRuntime.kt` 里 `stopSession` 的 `persist` **只在第一次**被调用，
所以“已停会话”的绑定必须由运行时给出。请让运行时实现 node 侧的两个接口
（`superagent.android.node.NodeWorkerArchiveBridge` / `NodeWorkerPermissionBridge`）：

```kotlin
internal class AndroidWorkerRuntime(
    private val resolveModel: (provider: String?, model: String?) -> ModelClient?,
) : AutoCloseable, NodeWorkerArchiveBridge, NodeWorkerPermissionBridge {

    /** 已停会话的绑定；停止未落盘或会话未知时返回 null。 */
    override fun stoppedBindingOf(sessionId: String): AndroidWorkerStopped? = synchronized(lock) {
        val session = sessions[sessionId] ?: return@synchronized null
        if (!session.saved) return@synchronized null
        session.stopBinding ?: session.stoppedBinding().also { session.stopBinding = it }
    }

    /** 会话当前的权限；会话未知时返回 null。 */
    override fun permissionOf(sessionId: String): String? = synchronized(lock) {
        sessions[sessionId]?.permission
    }

    /** 只允许收窄；放宽、未知模式、未知会话、终态会话一律 false。 */
    override fun applyPermission(sessionId: String, permission: String): Boolean = synchronized(lock) {
        val session = sessions[sessionId] ?: return@synchronized false
        if (session.stopped) return@synchronized false
        val wanted = NodeWorkerPermission.rank(permission) ?: return@synchronized false
        val current = NodeWorkerPermission.rank(session.permission) ?: return@synchronized false
        if (wanted > current) return@synchronized false
        session.permission = permission
        true
    }
}
```

配套要求：

1. `WorkerSession` 增加 `var permission: String`（创建时取 `profile.permission`）。
2. `WorkerPolicyHook` 保持现有安全边界：内置的 `read_file`（读虚拟工具 schema）与 `finish`
   仍然放行；收窄权限**只允许继续收紧**，不得解锁任何工具，也不得动手机上的持久本地撤权、
   用户设置与本地任务权限。
3. 运行时实现这两个接口后，**无需改 `NodeConnectionService`**：节点按形状发现桥接。
   若运行时短期内不实现，节点仍然可用：已停会话的绑定来自本轮内存
   （节点自己写过停止回执，绑定就是它写回执时拿到的），权限收窄记在本轮内存里。

### 关键不变量

1. **先落盘再应答**：归档回执写进 outbox 之后才发 ACK；落盘失败一律 `archive-not-confirmed`。
2. **终态唯一且稳定**：同一会话的停止回执与归档回执是两张不同身份的回执，互不覆盖；
   重复归档在同一次运行内只写一张回执（outbox 侧同身份同内容只留一份文件）。
3. **不伪造终态**：运行时短路（会话早已停掉）且拿不到绑定时，归档被明确拒绝，而不是假装成功。
4. **读取说真话**：归档过的会话回报 `archived`，不再回报 `stopped`；未知会话回报 `found=false`。
5. **权限只收窄**：`read-only` < `workspace-write`；放宽、未知模式、终态会话一律拒绝并给出明确错误码。
6. **不碰本地**：远端权限不改变用户设置、不改本地任务权限、不清除手机上的持久本地撤权、
   不解锁工具；终态会话不再接消息、不再接权限。
7. **能力表说真话**：不公布桌面 Git 评审、持久续跑、投递证据；没有回执库就不公布 `session.archive`。

### 限制与待办

- 本轮新增/修改的测试**按要求未执行**；`:app:assembleDebug :app:testDebugUnitTest`、ADB、真机、
  与真实 TypeScript 控制面的联调都未做，需要在合并后由验收方补跑。
- `session.archive` 与 `permission.set` 的控制面侧实现不在本轮（TypeScript 未读未改）；
  控制面若用别的命令名或别的 `permission` 取值，本轮会按“不支持的模式/命令”明确拒绝。
- 真机蜂窝网络经 Tailscale 的验收、Android 前台服务限额后的恢复、真实模型、逐会话撤权与
  系统安全界面网关仍待完成。
- `session.cancel` 仍在基础能力列表里（既有证明路径未改）；严格说没有回执库时停止无法落盘，
  这一条与本轮无关，未改。

## 上一轮：生产 Worker STOP 与其持久化投递接线

本轮负责的叶子范围：`node/{OutboundNodeClient, NodeConnectionService, NodeWire, NodeCommandProcessor}.kt`
及 `node` 相关测试。其他所有者并行负责：`NodeTransport`（回执 HTTP 端点与应答分类）、
回执 DTO/存储（`worker/AndroidWorkerReceiptOutbox.kt`）、Worker 运行时
（`worker/AndroidWorkerRuntime.kt` 的 `stopSession` 与 `AndroidWorkerStopped`）。

### 改动文件（精确路径）

- `app/src/main/kotlin/superagent/android/node/NodeWire.kt`
  - 新增命令词表 `session.cancel`（`TYPE_SESSION_CANCEL` / `isSessionCancel`），并把它纳入 `carriesWork`，
    这样解码器会保留整段命令体，供共同信封与 `sessionId` 校验使用。
  - 新增节点级错误码 `stop-not-confirmed` 与对应文案，供“无法确认的停止”使用（不泄露 worker 内部词汇）。
  - 能力列表补上 `session.cancel`：节点现在真的会回答它，能力列表不应再隐瞒它。

- `app/src/main/kotlin/superagent/android/node/NodeCommandProcessor.kt`
  - `decideWork` 对 `session.cancel` 额外要求命令体带 `sessionId`；缺失即按非法工作命令拒绝。
  - 注册校验、共同信封（nodeId / idempotencyKey）校验沿用原逻辑，未放宽。

- `app/src/main/kotlin/superagent/android/node/OutboundNodeClient.kt`
  - 构造函数新增可选参数 `receiptOutbox: AndroidWorkerReceiptOutbox? = null`，放在 `onStatus` 之前，
    因此既有的尾随 `onStatus` lambda 调用形式保持不变。
  - `runWork` 识别 `session.cancel`，改走 `runtime.stopSession(...)` 而不是 `runtime.handle(...)`。
  - 停止路径：worker 运行时在真正停掉会话之后调用 `persist`，`persist` 把回执**先落盘**再返回 true；
    运行时只在 persist 返回 true 时才确认停止，因此“回执未落盘”永远不会得到成功应答。
  - 回执身份按“会话 + 两个 epoch”记忆（`receiptCandidates`），同一会话的重试始终复用同一身份，
    应用侧写盘失败不会让后续重试分配出另一个身份。
  - 新增单个有界的 `ReceiptUploader` 线程：按 `pending(nodeId, backendId, limit)` 取出待发回执，
    逐个发送（一轮最多 `UPLOAD_LIMIT` 个，同一时刻只有一个在途），失败不阻塞常规应答。
    - `ACCEPTED` → `acknowledge`（只有被接受的回执才离开 outbox）
    - `PERMANENT_REFUSAL` → `deadLetter(NOT_ACCEPTED)`
    - `INVALID_RECEIPT` → `deadLetter(INVALID_RECEIPT)`
    - `RETRYABLE` / `CREDENTIAL` → 保留在 outbox，按有界指数退避重试
    - 存储读失败或上传失败只影响本轮，不影响节点，也不丢待发项。
  - 生命周期：上传器随客户端启停；传输取消（`transport.cancel()`）会中断在途上传。

- `app/src/main/kotlin/superagent/android/node/NodeConnectionService.kt`
  - 生产装配：在 `noBackupFilesDir` 下按 **控制端 origin + nodeId 的 SHA256** 分目录创建
    `AndroidWorkerReceiptOutbox` 并注入客户端。摘要**不含凭据**，所以凭据轮换不会让未发回执“消失”。
    origin 归一化取 scheme/host/port，去掉路径、查询与片段。

- `app/src/testDebug/kotlin/superagent/android/node/NodeReceiptDeliveryTest.kt`（新增）
  - 覆盖：回执在成功应答之前已落盘；发出的报文与落盘内容一致；未接受的回执仍留在 outbox；
    被接受的回执离开 outbox；缺少 `sessionId` 的停止被拒绝且不写任何东西。

- `app/src/testDebug/kotlin/superagent/android/node/NodeCommandProcessorTest.kt`
  - 能力列表断言随 `session.cancel` 更新；新增停止分派的三个用例（正常分派、缺会话被拒、未注册被拒）。

### 关键不变量（实现中的取舍）

1. **先落盘再应答**：回执写入 outbox 发生在运行时确认停止之前，成功应答因此只在回执可证明存在时出现。
2. **不重复声明终态**：本切片以 HTTP 回执为权威终态来源，不经观测通道再发布一次终态事件。
3. **身份稳定**：同一被停会话的重试复用同一 `eventId`/候选回执，避免同一终态出现两个身份。
4. **失败即拒答**：落盘失败、身份不符、未注册等都以节点自己的错误码/文案拒绝，不泄露内部细节。

### 集成状态（2026-12-01）

- `AndroidWorkerReceiptOutbox` 使用 `Long` 事件 ID 和与控制面一致的 `receiptId` 摘要。应用私有存储按控制面地址和节点 ID 区分。
- OkHttp 已接通 `POST /v1/nodes/receipts`，使用节点凭据。成功接受的回执从待发队列移除，临时失败按原报文重投，明确的永久拒绝转入死信。
- `:app:assembleDebug :app:testDebugUnitTest` 主机验收通过，共 136 项。调试 APK 通过 v2 签名验证，SHA-256 为 `04E8E81C2D8D66DD9D64F67C2B29A4ECF5F5EE736F80D0170DDAEECF017AB989`。
- 额外的主机联调使用真实 TypeScript 控制面、真实 Kotlin 节点传输与 Runtime，以及确定性模型夹具。原生节点注册、派工、消息执行、运行中停止均通过。模拟一次 HTTP 503 后，Android 重发相同报文并收到 200，控制面仅持久化并应用一条停止回执。
- 真机蜂窝网络经 Tailscale 的 Worker 验收、运行中任务遇到进程回收后的恢复、`session.interrupt`、Token Exchange 和系统安全界面网关仍待完成或验收。

### 2026-12-01 回合中断与 Worker 凭据交换

- `AndroidWorkerRuntime` 为每个回合持有独立的子协程。指定回合的中断等待实际退出，同一会话随后可继续执行。终局停止仍先写私有 Outbox 再确认。
- `OutboundNodeClient` 在节点重新注册并且驻留 Worker 的令牌过期后调用 `POST /v1/nodes/token/exchange`。请求以节点凭据鉴权，按协议携带三个代际。换发令牌仅留内存，并校对当前 Worker 绑定、节点和凭据版本。
- 本机 HTTPS 走真实控制面及 Kotlin 传输，使用测试模型。断线过期换令牌、指定回合中断、会话继续执行及终局回执重投均通过。
- `:app:assembleDebug :app:testDebugUnitTest` 通过，14 个套件共 154 项，含上述 HTTPS 联调。调试 APK 通过 v2 签名校验，SHA-256 为 `3813F052C0805485FAB90E071D2B438E09D77E8FE799C4FBDE60B702FBC23EB6`。本轮 ADB 未检测到测试手机。
- Worker 报告工具、进程回收后的任务对账、逐会话撤权及系统安全界面网关仍待实现或验收。

## 2026-12-02 Phase 4 原生 Worker 会话检查和进程回收对账

本轮只做 Kotlin 原生半边：控制面用一个已认证的节点命令读取本节点 Worker 会话的真实状态。
TypeScript 控制面的改动由另一个 Claude 任务负责；本轮没有读取也没有改动 TypeScript 检出。

### 改动文件（精确路径）

- `app/src/main/kotlin/superagent/android/node/NodeWire.kt`
  - 新增命令词表 `session.inspect`（`TYPE_SESSION_INSPECT` / `isSessionInspect`），并把它纳入 `carriesWork`，
    因此解码器保留整段命令体，供共同信封与 `sessionId` 校验使用。
  - 新增能力字面量 `session-inspect`（`CAPABILITY_SESSION_INSPECT`）。它与命令名不同，
    只在 `workerAvailable == true`（节点真的持有 Worker 运行时）时随 `node.status` 的 `capabilities` 一起公布。
  - 新增事件类型 `session.inspected`（`TYPE_SESSION_INSPECTED`）与构造器 `NodeObservations.sessionInspected(...)`。
    外层包装沿用 `NodeObservations` 既有约定 `{"kind":"event","event":{...}}`（`KIND_EVENT`），不是 `kind:"observation"`。
  - 新增 `NodeWorkerWire.inspectRouterDetailsOf(payload)`：`routerDetails` 可缺省；出现时只接受字面量 `true`，
    其他取值（`false`、字符串、数字、null）一律判为“意外的 routerDetails”。
  - 新增节点级错误码 `inspect-not-confirmed` 与文案，用于“读不到状态”的拒答。

- `app/src/main/kotlin/superagent/android/worker/AndroidWorkerRuntime.kt`
  - 新增 `AndroidWorkerInspection`（读取结果的数据形状）。
  - 新增状态常量 `STATUS_STOPPING`、`STATUS_STOPPED`。
  - 新增 `inspectSession(sessionId)`：只读，不启动、不恢复、不停止任何会话。
    在 `lock` 与会话的 `turnMonitor` 下读取，所以看到的回合是真正在登记的回合，停止是真正被受理的停止。
    - 未持有的会话 → `found=false`，`projectId` 为空，无 `assignmentId`，无 status/turn/backendSessionId/ready。
    - 在跑的回合 → `status="running"`，`turn` 为当前回合号。
    - 已受理但回执尚未落盘的停止 → `status="stopping"`；只有回执已耐久落盘（`session.saved`）才是 `status="stopped"`。
    - `backendSessionId` 是运行时自己的线程 id（后端会话名），只在线程真的还在时给出（`!runtimeReleased`）。
    - `ready` 表示会话还能接活：未停止且运行时未释放。

- `app/src/main/kotlin/superagent/android/node/NodeCommandProcessor.kt`
  - `decideWork` 对 `session.inspect` 要求命令体带 `sessionId`，缺失按非法工作命令拒绝；
    `routerDetails` 不是 `true` 同样按非法工作命令拒绝。注册校验（not-registered）、
    节点身份校验（identity-mismatch）与幂等键校验沿用原逻辑，未放宽。

- `app/src/main/kotlin/superagent/android/node/OutboundNodeClient.kt`
  - `runWork` 识别 `session.inspect`，改走 `inspectSession(...)`，不再走 `runtime.handle(...)`。
  - `inspectSession` 在同一个 `observationLock` 下先入队 ACK、再入队观测：ACK 带 `eventId`（会推进命令游标），
    观测不带（不推进游标），与既有工作命令的同步方式一致。
  - 观测使用 `runState.nextStatusSequence()` 的单调序号，时间戳用 `NodeProcess.now()`，没有引入新时钟。
  - 节点没有 Worker 运行时时同样应答：会话确实不在本机，报 `found=false`（新起的应用进程就是这种情况）。
  - 读取在运行时内部抛错时不猜状态，用 `inspect-not-confirmed` 拒答。

- `app/src/testDebug/kotlin/superagent/android/worker/AndroidWorkerSessionInspectTest.kt`（新增，按要求未执行）
- `app/src/testDebug/kotlin/superagent/android/node/NodeSessionInspectTest.kt`（新增，按要求未执行）

### 事件 JSON（与控制面的约定）

```json
{"kind":"event","event":{"protocolVersion":1,"nodeId":"...","sessionId":"...","projectId":"...",
 "assignmentId":"...","role":"worker","seq":1,"at":"...","type":"session.inspected",
 "requestId":"<命令的 idempotencyKey>","inspection":{"sessionId":"...","found":true,
 "status":"idle|running|stopping|stopped","turn":1,"backendSessionId":"...","ready":true}}}
```

缺席的会话没有 `assignmentId`，`inspection` 里没有 status/turn/backendSessionId/ready。

### 关键不变量

1. **只读**：读取不启动、不恢复、不停止会话，也不写盘、不建会话、不造回执。
2. **真实缺席**：进程重启后 Worker 会话只存在于内存，因此读到的就是真的没有（`found=false`），不合成会话。
3. **终态要有证据**：`stopped` 只在回执耐久落盘之后才出现，之前是 `stopping`。
4. **不泄漏工作**：提示词、模型、会话凭据都不在应答里。
5. **不碰本地任务**：本地任务属于 `superagent.android.local`，Worker 运行时完全不认识它，读取永远看不到它。

### 限制与待办

- `routerDetails:true` 在原生侧只作为“合法取值”被接受（其他取值拒答）。原生事件形状里没有路由字段，
  因为要求“不得把 Worker 的提示词/模型放进应答”。控制面若要路由细节，需要在共享契约里另定字段，
  由 TypeScript 任务决定；本轮没有在原生侧发明字段。
- 状态集合只产出 `idle`/`running`/`stopping`/`stopped`，没有发明 `archived`/`failed`。
- ADB 未检测到手机。蜂窝网络经 Tailscale 的真机任务恢复、Android 前台服务限额触发后的恢复、真实模型、逐会话撤权和系统安全界面拦截仍待完成或验收。

### 主机验收

- 通过真实 TypeScript 控制面和两个独立 Kotlin JVM 进程验证。第一个进程短时断网重连后，检查仍返回原回合。强制结束旧进程后，第二个进程确认旧 Worker 缺失，控制面标记任务失败并确认离线停止。此前写入的终局回执原样重投，控制面入库一次。
- TypeScript 类型检查和 61 项回归通过。Android `:app:assembleDebug :app:testDebugUnitTest` 通过，16 个套件 168 项，含双进程联调。APK v2 签名通过，SHA-256 为 `2E07A1F9F862E0DF1FD5EC6144874E36CBDE70ABE2121094224EFD40852439CD`。

## 2026-12-02 Phase 5 原生 Worker 报告工具与报告 Outbox

本轮只做 Kotlin 原生半边：Worker 会话可以通过唯一的业务操作 `control_report` 把工作状态
报告给控制面，报告先落盘再投递，投递不确定时先确认再重放。

本轮负责的叶子范围：`worker/AndroidWorkerRuntime.kt`、新增的 `worker/AndroidWorkerReport*.kt`、
`node/NodeTransport.kt`、以及本轮新增的 JVM 测试。
**没有**改动 `node/NodeConnectionService.kt` 与 `node/OutboundNodeClient.kt`（由 Codex 集成）。

### 改动文件（精确路径）

- `app/src/main/kotlin/superagent/android/worker/AndroidWorkerReport.kt`（新增）
  - `AndroidWorkerReportIdentity`：报告的规范身份（session/assignment/ticket/两个 epoch）。
  - `AndroidWorkerReportState`：`progress|ready|blocked|failed|dropped`，别的取值一律不认。
  - `AndroidWorkerReport`：模型只能给的 `state` + 非空有界 `summary` + 可选 `question`。
  - `AndroidWorkerReportRequest`：`toJsonBody()` 是发往控制面的请求体；`toConfirmBody()` 是确认体。
  - `AndroidWorkerReportCallKey`：`sha256(规范身份 + 运行时调用 id)` 的前 32 位十六进制。
  - `AndroidWorkerReportIntegration`：运行时与节点之间的接缝（Outbox、nodeId、只读授权回调）。
  - `AndroidWorkerReportScope`：应用私有目录 `worker-reports/<摘要>`，与 `worker-receipts` 同级同作用域。
- `app/src/main/kotlin/superagent/android/worker/AndroidWorkerReportOutbox.kt`（新增）
  - 参照终局回执 Outbox：应用私有、条目有界、staging + fsync + rename 原子写、崩溃安全、
    同一 callKey 重复写返回 `AlreadyPending`、同键异体拒绝为冲突、损坏文件拒绝而不是跳过。
  - 落盘内容是**字段**（callKey/sessionId/nodeId/backendId/ticketId/assignmentId/三个代际/report），
    请求体由同一处确定性构造，所以“发出去的请求体”和“确认里嵌的请求体”逐字节一致。
  - **不存任何令牌**：Bearer 只在发送时从会话内存里取。
- `app/src/main/kotlin/superagent/android/worker/AndroidWorkerReportTool.kt`（新增）
  - `AndroidWorkerReportTool`：`mcp__worker__control_report`，`functionTools("worker")` 提供。
  - `parse()`：只读 `state`/`summary`/`question`，**出现任何别的字段直接拒绝**（模型无法夹带
    ticket、assignment、路径、凭据）。
  - `AndroidWorkerReportGate`：真正做报告的地方。身份来自 Worker 运行时，不来自模型参数；
    先落盘再放行；本地只读授权回调不通过就拒绝。
- `app/src/main/kotlin/superagent/android/worker/AndroidWorkerReportUploader.kt`（新增）
  - 独立线程的有界上传器，一轮最多 16 条、串行发送，不阻塞观测。
  - `ACCEPTED` → 出 Outbox；`REJECTED` → 死信；`CREDENTIAL` → 留在 Outbox 等凭据轮换；
    `AMBIGUOUS` → **先 POST confirm**，控制面说有才出 Outbox，没有才按原报文重放。
- `app/src/main/kotlin/superagent/android/worker/AndroidWorkerRuntime.kt`（修改）
  - 新增 `attachReports(...)`、`reportOutbox()`、`reportNodeId()`、`isReportAuthorized(sessionId)`、
    `reportCredential(sessionId)`、`currentToolTokenVersion(sessionId)`。
  - `worker.create` 时按角色档案决定是否给该会话挂 `control_report` 工具；**其余工具仍然全部拒绝**。
  - `WorkerPolicyHook` 增加报告分支：只放行 `ToolSource.BACKEND` 的报告工具，其余一律拒绝。
- `app/src/main/kotlin/superagent/android/node/NodeTransport.kt`（修改）
  - `postWorkerReport(body, sessionBearer)`、`confirmWorkerReport(body)`，都有默认实现
    （返回 `AMBIGUOUS`），所以旧测试 transport 不受影响，也永远不会声称“已送达”。
  - `NodeUrls.workerReport` = `/v1/tools/worker/report`，
    `NodeUrls.workerReportConfirm` = `/v1/nodes/reports/confirm`，都走既有 pinned HTTPS。
  - `NodeWorkerReportResponse.classifyReport/classifyConfirm`：200 且带 `ticket` 对象才算送达；
    200 无 ticket 是未知投递；401 是凭据被拒；其余 4xx 是永久拒绝；408/429/5xx 是未知投递。

### 给 Codex 的接线 API（精确签名，NodeConnectionService / OutboundNodeClient 用）

```kotlin
// 1) 应用私有目录里的报告 Outbox（与回执 Outbox 同级、同作用域）
val reportsDirectory = AndroidWorkerReportScope.directoryOf(noBackupFilesDir, config)
val reportOutbox = AndroidWorkerReportOutbox(reportsDirectory)

// 2) 装到 Worker 运行时上（构造签名与尾随 lambda 都没动，旧调用方不受影响）
worker.attachReports(
    AndroidWorkerReportIntegration(
        outbox = reportOutbox,
        nodeId = config.nodeId,
        isAuthorized = { sessionId -> /* 只读：本节点是否允许该会话报告 */ true },
    ),
)

// 3) 上传器（自己的线程，不阻塞观测）
val uploader = AndroidWorkerReportUploader(
    outbox = reportOutbox,
    runtime = worker,
    nodeId = config.nodeId,
    transport = { /* 当前会话的 NodeTransport，没有就返回 null */ currentTransport() },
    onStatus = { text -> /* 可选：节点状态文案 */ },
)
uploader.start()   // 生命周期随客户端启停；uploader.stop() / close()
uploader.wake()    // 有新报告时立刻发一轮
```

传输层新增的两个方法（OutboundNodeClient 侧可直接用）：

```kotlin
fun postWorkerReport(body: String, sessionBearer: String): NodeWorkerReportResult
fun confirmWorkerReport(body: String): NodeWorkerReportResult
```

### 关键不变量

1. **模型只给三件事**：`report.state`、有界非空 `summary`、可选 `question`。多一个字段就整条拒绝。
2. **身份只来自运行时**：ticket、assignment、三个代际、callKey 全部由 Worker 运行时给出；
   callKey = 规范身份 + 运行时调用 id 的摘要，模型无法指定，也拿不到别的会话的键。
3. **先落盘再放行**：报告写不进 Outbox 就不放行工具，模型只会看到“未报告”，不会拿到假的成功。
4. **本地结果是 queued**：只有真的在磁盘上才是 `{"status":"queued",...}`；被控制面接收才是 delivered。
5. **不确定投递先确认再重放**：确认体带的是**原始请求对象**，临时失败保留原 Outbox 报文，不改写。
6. **永久失败不重试**：wrong target / 撤权 / 陈旧代际一律进死信，绝不按成功处理。
7. **不落盘任何令牌**：Bearer 只在发送那一刻从会话内存取出，经运行时传给传输层。

### 尚未验证 / 已知缺口（本轮按要求没有跑构建、测试、ADB、网络）

- 本轮**没有执行** `:app:assembleDebug` 和 `:app:testDebugUnitTest`，新增的四个测试文件
  （`AndroidWorkerReportOutboxTest`、`AndroidWorkerReportToolTest`、`AndroidWorkerReportUploaderTest`、
  `NodeWorkerReportTransportTest`）**未运行**，需要 Codex 或后续轮次跑一次主机验收。
- 运行时库 API 的用法只用了仓库里已有的证据（`functionTools`/`tool(...)`/`ToolProvider`/`RuntimeHook`/
  `ToolUse.argumentsJson`/`ToolSource.BACKEND`）。报告参数是在 `onPreToolUse` 钩子里读的，
  这样不依赖 provider 回调的形参形状；provider 的回调只返回本地结果。
- 角色档案里报告工具的名字接受 `control_report`、`mcp__worker__control_report`、`report` 三种；
  控制面若用别的名字，需要在这里补一个别名（`AndroidWorkerReportTool.PROFILE_NAMES`）。
- 报告必须用**会话 Bearer** 发送，所以进程被杀后旧会话的报告会一直留在 Outbox 等凭据；
  节点凭据只能用于 confirm。这与“用当前会话 Bearer”的要求一致，但意味着报告不是跨进程可投递的。
- 代际语义：报告体里带的是**做报告当时**的 `toolTokenVersion`；凭据之后轮换不会改写已落盘的报文，
  轮换后的新 Bearer 会在下一轮投递时使用。“preflight rotation”按这个语义实现（读取当前凭据、
  没有凭据就排队等待），如控制面要求在投递时刷新代际，需要在 Outbox 里加一次冻结前的刷新。
- 与真实控制面的联调（`/v1/tools/worker/report`、`/v1/nodes/reports/confirm` 的真实报文形状）
  还没有跑过，请求/应答字段名是按任务书给的契约实现的。


## 2026-12-02 无 USB Tailnet 验收的调试入口（新增，未执行构建与测试）

本轮只做 debug 侧的“节点验收”入口：用户手动安装调试 APK，点名为“节点验收”的图标，
粘贴主机给出的配对码，点“开始验收”。没有改动生产 `node/`、`worker/`、`policy/`、构建文件和
既有的 adb provider；模型运行器仍在生产包里，验收逻辑只存在于 `app/src/debug`。

### 改动文件（精确路径）

- `app/src/debug/AndroidManifest.xml`（修改）：新增 `.debug.acceptance.AcceptanceActivity`，
  label 为“节点验收”，只有 MAIN/LAUNCHER 过滤器，读取任何 extra 都不会自动开始验收。
- `app/src/debug/kotlin/superagent/android/debug/acceptance/AcceptanceError.kt`（新增）：稳定的错误码。
- `app/src/debug/kotlin/superagent/android/debug/acceptance/AcceptancePairingCode.kt`（新增）：配对码读取与全部字段校验。
- `app/src/debug/kotlin/superagent/android/debug/acceptance/AcceptanceStatusProtocol.kt`（新增）：状态应答的严格读取与终态判定。
- `app/src/debug/kotlin/superagent/android/debug/acceptance/AcceptanceStatusClient.kt`（新增）：带证书固定的状态读取。
- `app/src/debug/kotlin/superagent/android/debug/acceptance/AcceptanceLedger.kt`（新增）：本机验收运行归属记录（不含机密）。
- `app/src/debug/kotlin/superagent/android/debug/acceptance/AcceptanceProvisioning.kt`（新增）：凭据与模型的归属判定与写入。
- `app/src/debug/kotlin/superagent/android/debug/acceptance/AcceptanceSummary.kt`（新增）：摘要与限制文案。
- `app/src/debug/kotlin/superagent/android/debug/acceptance/AcceptanceRun.kt`（新增）：准备、启动前台服务、轮询、停止。
- `app/src/debug/kotlin/superagent/android/debug/acceptance/AcceptanceRunHolder.kt`（新增）：进程内的运行持有者，屏幕退出后运行继续。
- `app/src/debug/kotlin/superagent/android/debug/acceptance/AcceptanceActivity.kt`（新增）：用户界面。
- `app/src/testDebug/kotlin/superagent/android/debug/acceptance/AcceptancePairingCodeTest.kt`（新增）
- `app/src/testDebug/kotlin/superagent/android/debug/acceptance/AcceptanceStatusProtocolTest.kt`（新增）
- `app/src/testDebug/kotlin/superagent/android/debug/acceptance/AcceptanceSummaryTest.kt`（新增）

### 配对码与状态契约

- 配对码：未填充 base64url 的 UTF-8 JSON。字段 `v=1`、`endpoint`、`nodeId`、`credential`、
  `fingerprint`、`runId`，可选 `fixtureModel`。未知字段一律拒绝。
- `endpoint`：绝对 HTTPS URL，必须写明端口，主机必须是 100.64.0.0/10 的 Tailnet IPv4；
  路径、查询、片段、内嵌账号一律拒绝。
- `fingerprint`：必须是 64 位小写十六进制、无冒号。
- `credential`：长度 32–4096、无控制字符与空白、不含运行 ID、字符熵 ≥ 3 bit/char（代理判断，不是熵证明）。
- `runId`：只允许字母数字与 `._~-`，8–128 位。
- 状态：`GET {origin}/acceptance/v1/status`，请求带节点 Bearer 与 `X-Superagent-Acceptance-Run`。
  应答严格为 `{runId,state,steps[{id,state,detail?}]}`，`state` 只取
  `waiting|running|passed|failed`，步骤状态只取 `pending|running|passed|failed|manual`；
  多余字段、缺字段、错 runId 一律按 `protocol_violation` / `run_mismatch` 拒绝。

### 关键不变量

1. **不盲信证书**：状态读取与模型读取都走 `NodeTls.pinnedTrustManager`，指纹不符立即以
   `tls_pin_mismatch` 结束运行；没有全局关闭信任校验，也没有改生产 TLS。
2. **不覆盖别人的配置**：已有 `NodeCredentialStore`（其他运行或无法解密）或已有模型配置时拒绝覆盖；
   只有完全属于同一次运行的配置才允许写入。模型走 `AndroidWorkerModelStore`，凭据走 `NodeCredentialStore`，
   都是真实存储，节点前台服务自己读凭据，机密不经过 intent。
3. **不把下载内容当命令**：步骤 id 与 detail 只作为文本渲染，不触发任何动作。
4. **不自动开始**：只有用户粘贴并点“开始验收”才启动；没有隐式 intent 配网。
5. **不写日志**：验收代码里没有任何 `Log` 调用，验收码与凭据只进加密存储。
6. **不越权宣称**：只有主机 `passed` 且没有 manual 步骤才显示“通过”；manual 步骤一直显示“需人工确认”，
   摘要固定附带限制说明。

### 超时、停止与终态规则

- 轮询节奏：主机正常应答时 3 秒一次；失败后退避到 5/7/9/10 秒，上限 10 秒。
- 单次请求：连接 15 秒、读 30 秒、整体 45 秒。
- 运行总时限 15 分钟；超时按“超时未完成”收尾，未完成步骤算未验证。
- 硬失败（不可重试）：`tls_pin_mismatch`、`credential_rejected`、`status_endpoint_missing`、
  `protocol_violation`、`run_mismatch`、`enrollment_conflict`、`enrollment_unreadable`、
  `node_id_reused`、`service_start_refused`。
- 可重试失败：`network_error`、5xx。
- 用户点“停止验收”即中止并出摘要；运行期间退到后台或锁屏不终止运行，进程被系统回收则下次打开时
  显示“上次验收没有跑完”，按未验证处理。

### 集成事项（交给主机与 Codex）

- 主机需要在同一 origin 上同时提供控制面路径（`/v1/nodes/{nodeId}/commands` 等）与
  `GET /acceptance/v1/status`，并接受 `X-Superagent-Acceptance-Run` 头。
- 模拟模型路由 base 为 `{origin}/acceptance/v1/model/v1`，provider 与 model 固定为
  `acceptance-fixture`；主机的诊断命令必须点名这两个值，否则运行时以 `model-unavailable` 拒答。
- 模拟模型的凭据与节点 Bearer 相同，指纹与配对码相同；`AndroidWorkerOpenAiClient` 已支持
  `tlsFingerprint` 固定，因此不需要给 Codex 开桥，也不需要改生产 TLS。
- `AndroidWorkerModelRouteValidator.isControlPlane` 会拒绝“host 与控制面相同”的模型路由，
  该校验只在 adb provider 里生效；验收夹具直接写 `AndroidWorkerModelStore`，故意指向节点自己的 origin。
- 生产 `OkHttpNodeTransport` 只有节点协议路径，无法在不碰生产文件的前提下扩展出验收状态接口，
  因此状态读取在 debug 侧重写了一份同配置的固定客户端（同样的固定信任管理器、不跟随跳转、有限超时）。
- 未在本轮执行构建、测试与真机验收，也没有任何物理测试结论。

## 2026-12-02 Phase 4 原生安全与权限基座（逐会话策略存储 + 电话使用网关）

本轮交付 Kotlin 原生半边：**私有的、持久的、逐会话的策略存储**（含待同步的本机非机密变更追加日志）、
**只读门（gate）与特权写者分离**、**用户操作的私有权限页**，以及**失败即拒绝的电话使用策略网关**。
本轮**没有**改动 `worker/AndroidWorkerRuntime.kt`、`node/OutboundNodeClient.kt`、
`node/NodeConnectionService.kt`、`app/src/debug/AndroidManifest.xml` 与 debug 的 Activity；
运行时接线由 Codex 在交付后完成。

### 改动文件（精确路径）

新增（`app/src/main/kotlin/superagent/android/policy/`）：

- `PolicySession.kt`：`PolicySessionNamespace`（`canonical|local`）、`PolicySessionKey`（命名空间 + 会话 id，
  存储键是 `namespace:id`）、`PolicyCapability`（`session|local-tool|tool|phone-use`）、`PolicyAuthority`
  （`local|canonical`）、`PolicyEffect`、`PolicyScopeKind`、`PolicyAppScope`（origin + nodeId，摘要做目录名）。
- `PolicyChange.kt`：`PolicyChange`（稳定 `changeId` = `chg-` + 32 位十六进制摘要、单调 `revision`、
  命名空间、能力、subject、效果、权威、scope 摘要、时刻、来源、备注）、`PolicyChangeRequest`、
  严格的 JSON 行编解码（字段集必须完全一致，身份必须能由字段重新推导出来）。
- `PolicyDecision.kt`：`PolicySource`、`PolicyReason`（全部是代码，不含自由文本）、`PolicyDecision`、
  `PolicyEntry`、`PolicySnapshot`（一个会话的**精确**生效策略）。
- `PolicyGate.kt`：**只读门** `PolicyGate`（`decide` / `effectivePolicy` / `knownSessions` /
  `localOverride`，**没有任何写方法**）、`CanonicalPolicyProvider`（本阶段 `denyAll()`）、
  `PolicyScopeConfiguration`（`localGrantConfersCanonicalAuthority`，默认 false）、
  扩展 `PolicyGate.decideTool(session, qualifiedTool)`。
- `PolicyEvaluation.kt`：纯规则。命名空间隔离、会话隔离、默认拒绝、**本机撤权压过远端允许**、
  **本机正向授权本身不构成 canonical 权威**、会话 blanket 覆盖所有能力、最后一条变更说了算。
- `PolicyWriter.kt`：`PolicyWriter`（特权写者）、`PolicyChangeRequest`、`PolicyWriteResult`
  （`Recorded` / `Refused`）、`PolicyWriteRefusal`、`PolicyOperator`（可信 UI 的门面：`revoke` / `allow`）。
- `PolicyStore.kt`：`PolicyChangeLog` 接口、`FilePolicyChangeLog`（追加 + fsync，末行截断容错，
  中间行损坏直接报错）、`MemoryPolicyChangeLog`、`PolicyStore`（实现 `PolicyGate`）、
  `operatorWriter()` / `policyOperator()`、`pendingChanges()`、`readChanges()`、`localOverride()`。
- `PolicyLocalBridge.kt`：本地任务与策略存储之间的桥（**门 + 写者**），`inMemory()` 默认实现。
- `PhoneUsePolicyGateway.kt`：`PhoneUseAction`（`Coordinate` / `Screenshot`）、`PhoneUseRefusal`、
  `PhoneUseTargetIdentity`（package + uid + 证书摘要 + component，`token` 是允许清单的键）、
  `PhoneUseTargetResolver`、`PhoneUseWindowType` / `PhoneUseBounds` / `PhoneUseWindowLayer` /
  `PhoneUseWindowSource`、`PhoneUseScreenState`、`PhoneUseBoundary`（显式边界常量）、
  `PhoneUsePolicyGateway`。
- `AndroidPhoneUseAdapters.kt`：`AndroidPhoneUseTargetResolver`（PackageManager 解析真实身份）、
  `AndroidPhoneUseScreenState`（KeyguardManager）、`AndroidAccessibilityWindowSource`
  （把 `AccessibilityWindowInfo` 映射成有序层，包名取自 **root**；**没有** AccessibilityService）。
- `PolicyManagementApi.kt`：`PolicyManagement`（集成 API：范围、存储、有效策略、待同步变更、打开私有页）、
  `PolicySessionDirectory`（仅显示目录，不落盘、不持决定）。
- `PolicyManagementActivity.kt`：私有权限页（FLAG_SECURE、不导出、不读 Intent extra）。

修改：

- `app/src/main/kotlin/superagent/android/local/LocalTaskController.kt`：构造函数新增可选参数
  `policy: PolicyLocalBridge = PolicyLocalBridge.inMemory()`（**旧的一参构造仍然可用**）；
  `grant`/`revoke` 语义不变（未知会话仍抛 `UnknownLocalSession`），但授权/撤权改为写入策略存储；
  `LocalPolicyHook` 只持有 `PolicyGate`（**不再持有写者**），工具是否放行由存储裁决。
- `app/src/main/AndroidManifest.xml`：新增 `.policy.PolicyManagementActivity`（`exported=false`、
  `excludeFromRecents=true`、FLAG_SECURE 由代码设置）；新增 `<queries>`（MAIN/LAUNCHER），
  让电话使用能解析**被点名**的启动类应用，而不是申请 QUERY_ALL_PACKAGES。**没有新增任何权限。**

新增测试（`app/src/testDebug/kotlin/superagent/android/policy/`，本轮**未执行**）：

- `PolicyEvaluationTest.kt`、`PolicyStoreTest.kt`、`PhoneUsePolicyGatewayTest.kt`、
  `PolicyBoundaryTest.kt`、`LocalTaskPolicyTest.kt`。

### 给 Codex 的接线 API（精确签名）

```kotlin
// 1) 只读门：运行时**只能**拿到这个
val gate: PolicyGate = PolicyStore.open(context, scope)          // 或 PolicyStore.inMemory(scope)

// 2) Worker 运行时的工具裁决（建议接在 WorkerPolicyHook 里）
gate.decide(PolicySessionKey.canonical(sessionId), PolicyCapability.TOOL, qualifiedTool)
gate.decideTool(PolicySessionKey.canonical(sessionId), qualifiedTool)

// 3) 本机撤销（可信代码；运行时不得持有 writer）
val store = PolicyStore.open(context, PolicyAppScope.account(origin, nodeId))
store.policyOperator().revoke(PolicySessionKey.canonical(sessionId), PolicyCapability.SESSION)

// 4) 运行时实现既有的 NodeWorkerPermissionBridge 时，applyPermission 必须先问门，
//    这样远端的“收窄”命令抬起不了本机的耐久撤权（node/NodeWorkerSeams.kt 的约定）
val override = gate.localOverride(PolicySessionKey.canonical(sessionId))
if (override != null && override.effect == PolicyEffect.DENY) return false  // 不许抬起

// 5) 电话使用网关（只裁决，不动作）
val gateway = PhoneUsePolicyGateway(
    gate = gate,
    resolver = AndroidPhoneUseTargetResolver(context),
    screen = AndroidPhoneUseScreenState(context),
    windows = AndroidAccessibilityWindowSource(),   // 本构建没有无障碍服务，恒为空 → 全部拒绝
    ownPackage = context.packageName,
)
gateway.authorize(PolicySessionKey.canonical(sessionId), PhoneUseAction.Coordinate(x, y), "com.example.contacts")
```

> 说明：仓库里已经有 `node/NodeWorkerPermission.kt`（协议层的 `read-only` / `workspace-write` 收窄梯子）
> 与 `node/NodeWorkerSeams.kt` 的 `NodeWorkerPermissionBridge`，其注释明确写着运行时
> “may not lift a durable local revoke”。本轮交付的耐久撤权正是这个约定的落点：
> 远端权限模式是**远端权威**，本机存储里的撤权是**本机权威**，两者由上面的 `localOverride` 合流。

### 关键不变量

1. **默认拒绝**：没有变更、远端没有策略、存储读不出来，一律拒绝。
2. **命名空间隔离**：canonical 与 local 是两套键；同名 id 也不会互相读到对方的策略。
3. **会话隔离**：授权/撤权只作用于被选中的那个会话 id。
4. **本机撤权立即生效**：每次裁决都重新读存储，撤权后的下一次调用立刻被拒，即使远端策略允许。
5. **本机正向授权不等于 canonical 权威**：默认 `localGrantConfersCanonicalAuthority = false`，
   本机 grant 对 canonical 会话只得到 `local-grant-is-not-canonical`。
6. **应用作用域隔离**：存储目录按 `sha256(常量|kind|origin|nodeId)` 分目录，每条变更都带 scope 摘要；
   外来 scope 的变更一律不读。origin 归一化取 scheme/host/port，不含凭据。
7. **运行时不可写**：`PolicyGate` 没有任何写方法；`AndroidWorkerRuntime` 与 `LocalPolicyHook` 的字段里
   都没有 `PolicyWriter`（由 `PolicyBoundaryTest` 用反射断言）。
7b. **撤权抬不起来**：`gate.localOverride(session)` 给出本机对该会话 blanket 的耐久变更；
   运行时实现 `NodeWorkerPermissionBridge.applyPermission` 时必须先问它，
   远端的收窄命令不得抬起本机撤权。
8. **私有页不可外达**：不导出、不读 Intent extra、无障碍服务不存在、debug 的 adb provider 不碰策略。
9. **电话使用失败即拒绝**：锁屏、目标解析不出、本机自身、系统权限/安全面、未在允许清单、
   窗口层未知/顺序歧义/顶层未知/有覆盖层、坐标不在目标窗口内 —— 全部拒绝。
10. **不发明远端同步**：待同步变更只落在本机，既不上传也不回读控制面。

### 尚未验证 / 已知缺口（本轮按要求没有跑构建、测试、ADB、网络）

- 本轮**没有执行** `:app:assembleDebug` 与 `:app:testDebugUnitTest`，新增的五个测试文件**未运行**。
  边界测试里有两处依赖源码树位置（`PolicySourceLocator` 会从工作目录向上找
  `src/main/kotlin/superagent/android/policy` 与 `src/main/AndroidManifest.xml`），
  若目录布局变化需要改这个定位器。
- **没有真机/模拟器验收**：权限页的 FLAG_SECURE、`<queries>` 的可见性、电话使用的 Keyguard 读取
  都只有代码层面的推理，没有设备结论。
- 电话使用的**窗口层来源**在本构建里恒为空（没有无障碍服务，也没有声明），因此网关**当前一律拒绝**；
  `AndroidAccessibilityWindowSource.layers(...)` 只提供映射，等待真正读窗口的构建接入。
- **FLAG_SECURE 的窗口无法被检测**：`AccessibilityWindowInfo` 不暴露该标记，
  所以网关无法判断目标窗口是否是安全窗口；这是已知限制，不是遗漏。
- 允许清单以 **identity token**（package|uid|证书摘要|component）为键，签名或 uid 变化会让旧条目失效，
  需要用户重新允许；这是有意的“宁可失效也不要错配”。
- 远端 canonical 策略在本阶段是 `denyAll()`，所以 canonical 会话在没有本机撤销时也是拒绝；
  远端同步属于 Phase 5，本轮没有实现，也没有发明报文格式。
- 权限页目前只提供“撤销会话”“按 id 撤销”“允许某个电话使用目标”；
  **没有**提供“允许某个工具给 canonical 会话”的入口（该路径走 `PolicyOperator.allow` 的 API）。
- `PolicySessionDirectory` 是进程内的显示目录，没有任何持久化；进程重启后未被撤销过的会话不再出现在页面上，
  除非 Codex 在接线时重新登记。
- `node/NodeConnectionActivity.kt` 本轮**没有改动**：它本来就已经设置了 FLAG_SECURE（第 151 行）。

