# 启动、停止与状态

## 启动校验单点

所有「启动代理」路径经 [ProxyServiceController.start / restart](../../../../android/app/src/main/kotlin/com/stelliberty/android/platform/ProxyServiceController.kt)，两个 Service 因此只暴露 action 常量、没有 `start` / `stop` 静态入口。`resolveStartSubscriptionId()` 校验 active 订阅与 `imported/{uuid}/config.yaml` 已写入，失败时一次完成 toast + `updateState(Error)` + 清除 `SERVICE_WAS_RUNNING` + Running 时发 STOP。

- Intent 用类对象与 Service 自己的 action / extra 常量构造，重命名时编译器能一并检查（字面量写错会让 attach-only 静默变成全新启动）。
- 新增入口（Wear / shortcut / 自动化）一律经 controller；Service 内的 `ProfileFileOps.hasValidConfig` 兜住 ADB 与第三方 Intent。
- Tile / 通知等没有 Activity 上下文的入口在 VPN 模式下经 [VpnPermissionActivity](../../../../android/app/src/main/kotlin/com/stelliberty/android/service/VpnPermissionActivity.kt) 弹授权（`VpnService.prepare()` 需要 Activity context）。

## 最近任务与进程恢复

- 两个代理 Service 显式设置 `stopWithTask=false`，任务卡片移除与「清除所有」保持前台服务和核心运行。
- `START_STICKY` 重建收到空 Intent 时，经 Koin 单例 `ProxyServiceController.restoreAfterProcessDeath` 校验当前配置并发送启动指令；只恢复 `SERVICE_WAS_RUNNING=true` 的会话，VPN 授权撤销时保持停止。
- 恢复采用服务所属的运行模式，ROOT 子模式读取 `ROOT_SUBMODE_ACTIVE`；已有 ROOT 内核沿用进程归属与 API 身份校验，接管后继续监控与维护规则。
- 主动停止返回 `START_NOT_STICKY`；VPN 停止与授权撤销在清理前清除运行标记，避免清理期间进程死亡又被恢复。

## 幂等串行

`ProxyServiceController` 在分派全新启动或 attach-only 的 Intent 前先发布对应模式的 Starting。另一模式须等旧服务停止后启动；同一模式的 fresh START 仍可交给 Service 抢占 attach-only。Intent 分派失败时仅撤销自己的待启动状态。

`StellibertyRootService` / `StellibertyTunService` 用 `startJob`（`@Volatile`，主线程与 IO 协程共用）守门：已有启动在进行时，新的 `ACTION_START` 直接忽略。`stopProxy` / `restartProxy` / `onRevoke` 依次等待 `startJob?.cancelAndJoin()`、`monitorJob?.cancelAndJoin()`，再停止内核；监控由启动末尾创建，必须先等启动结束才能取消到它。

启动与监控在阻塞操作后、发布结果前检查 `ensureActive()`；ROOT 规则安装结果在取消检查后处理，死亡监控在清理结束后再检查，避免被取消的任务发布状态或停止接替它的服务。

`ACTION_START` 会在数百毫秒内到达两次：「打开应用自动连接」发一次，[BootReceiver](../../../../android/app/src/main/kotlin/com/stelliberty/android/service/BootReceiver.kt) 收到补发的 BOOT_COMPLETED 再发一次（HyperOS 等 ROM 等进程起来后才补投广播，两个入口共用 Koin 单例 Controller）。两条启动协程并发跑 iptables 会互抢 `/system/etc/xtables.lock`，ROOT TPROXY 下启动卡死。BootReceiver 只在 `state == Running` 时跳过（Starting 仍发送，下述抢占才能生效），去重统一由 Service 负责。

**唯一例外：fresh START 抢占进行中的 attach-only**（cancel 后在新协程里 `join()` 等它收敛）。attach-only 失败时保持停止，fresh 请求表达「必须跑起来」；`AUTO_CONNECT_ON_LAUNCH` 关、开机自启开时，`reattachRoot` 可能先占住 startJob，抢占保证开机自启生效。attach-only 从入口到 `stopSelf()` 没有 suspend 点，`cancel()` 打断不了它，因此该分支显式检查 `isActive` 并主动让位，接替的协程得以继续。

## 停止态与模式回报

**停止态一律走 `ProxyServiceBridge.markStopped(tunMode)` / `markStoppedUnlessError(tunMode)`**，终态带着刚才运行的模式（storage 存的是「用户当前选择」）。onDestroy 保留 Error 和已接替的其它模式：两个 Service 共用 `markStoppedUnlessError`，仅结束自身模式的有效状态。`HomeViewModel` 的 Error 分支弹 toast（首页不渲染 errorMessage，Error 与 Stopped 外观一致），同一条只弹一次，回到 Stopped 时清除标记；发布方已经 toast 过的（如 `resolveStartSubscriptionId`，它覆盖 Tile / 通知这类无 HomeViewModel 的入口）置 `errorNotified = true`，UI 据此跳过。

**「用户选的模式」也写入桥**：`markStopped` 覆盖「运行后停止」；冷启动尚未启动过代理、或用户在停止态改模式时，走 **`ProxyServiceBridge.setSelectedTunMode(mode)`**。调用点：`StellibertyApplication.onCreate` 在 startKoin 之后立即填一次（唯一既能拿到 storage 又早于全部读取方的位置）；系统集成页选择器、`settings.set_tun_mode`、MainActivity 的 ROOT 不可用回退各同步一次。它只改 `tunMode` 一个字段（Error 与 errorMessage 保持原样），且只在非运行态生效（运行中的 `tunMode` 表示正在跑的模式）。`HomeViewModel` 的 Stopped / Error 分支整体重建 `HomeUiState` 以清空运行期数据，要保留的字段（含 `tunMode`）逐个显式带上。

## 打开应用时自动连接

MainActivity 回到前台先串行刷新 ROOT 权限，再调用 `verifyAndSyncState`；检测超时或执行异常保留授权缓存与所选模式，明确拒绝时仅在没有正在启停或运行的 ROOT 服务时回退 VPN。

`AUTO_CONNECT_ON_LAUNCH`（设置 →「应用行为」，默认关）与开机自启是两个独立开关：BootReceiver 只在 `SERVICE_WAS_RUNNING=true` 时恢复，自动连接与上次状态无关。实现挂在 `verifyAndSyncState` 内：两者回答的都是「app 打开时代理该不该跑」，通过 Controller 的启动分派与 ROOT attach 串行。重复投递由 Service 的幂等串行处理。

1. 每进程只消费一次（controller 是 Koin single）：冷启动触发，回前台保持现状。
2. 静默校验走 `startableSubscriptionId()`（无副作用版），没有可用订阅时直接跳过。
3. VPN 缺授权时调 `requestVpnPermission()`，授权回调接续启动。ROOT 分支走 `start()`：同样先三重校验 attach 复用，attach 失败时允许全新启动，这正是该开关的意图。

## startForeground 防御

Tun / Root / ProfileWorker 的 onCreate 均 `try { startForeground() } catch (Exception)`，覆盖 API 31+ 的 `ForegroundServiceStartNotAllowedException` 与 API 34+ 的 FGS type 异常。失败路径：Tun / Root 上报 Error + `stopSelf()`；ProfileWorker 置标记，收到 Intent 后转交 `ProfileUpdateJobService` 再停止。更新任务的存活不依赖 Activity。

通知权限由「应用行为 → 应用通知」开关主动申请，首次启动不申请。开关读取 `NotificationManager.areNotificationsEnabled()`，拒绝后保持关闭；无法再次弹出授权框或用户要关闭时进入系统通知设置，返回时重新同步。前台服务仍按 Android 要求发布通知。

代理的启动中、静态与动态通知共用「关闭」动作，通过不可变的显式 PendingIntent 进入非导出的 `NotificationActionReceiver`，取消待执行重启后由 Koin 单例 controller 停止当前模式。通知随 Service 的 `STOP_FOREGROUND_REMOVE` 移除；小图标复用 `ic_tile` 缩放后的应用前景轮廓。

通知关闭也处理重启中的 Stopping：Service 取消 `restartJob`，`stopJob` 去重，重启与停止的清理共用 `cleanupMutex`，保证连续请求不会并发清理或在关闭后再次启动内核；VPN 授权撤销共用停止入口。

通知 STOP 的不可变 Intent 携带所属服务类型，避免设置模式改变后停止错误服务；ROOT 停止不覆盖当前子模式，系统重建后从持久化状态恢复模式，并通过带进程归属校验的入口停止原内核。

`DynamicNotificationManager` 在三种模式下统一管理刷新和权限广播。关闭动态通知、应用或渠道禁止通知、划掉通知时取消 `/traffic` 订阅；划掉状态保持到下次启动服务。权限广播与偏好事件驱动重新判断，不轮询通知状态；停止服务时一并取消监听器，通知发布在主线程串行执行。

## 重启与订阅重载

决策单点是 [ProxyServiceController.restartWhenReady](../../../../android/app/src/main/kotlin/com/stelliberty/android/platform/ProxyServiceController.kt)，读 ProxyServiceBridge：`uiState.isRunning` 在 Starting 窗口内仍为 false（同步加载 provider 时可达一分钟），以它为准会漏掉重启。前台状态核对不得把 Stopping 强制改成 Stopped，终态由 Service 发布。Starting / Stopping 过渡态挂起等待收敛：落到 Running 补一次重启，落到 Stopped / Error 放弃（尊重用户中途的手动停止）。两个调用方：

- `onActiveSubscriptionChanged()`：切换或删除 active；删光最后一条时改为 stop + `cancelPendingRestart()`。
- 服务、隧道、端口与用户覆写设置变更。

当前订阅更新通过 `reloadAfterProfileUpdate(uuid)`，首页热重载通过 `reload`。Service 持清理锁与订阅处理锁，重新核对活跃订阅和 Running 状态后调用内核；已发出的重载请求等待结果再允许停止或重启。配置重载保持 Running，仅置 `isReloading`，成功递增 `configurationRevision`；详见 `subscription/guides/lifecycle.md`。

重启是整进程重来：VPN 杀进程并重建 TUN fd；ROOT 另清 `runtime/{uuid}/` 沙箱（provider 缓存保留）与持久化 PID，强制全新启动读取新配置。

## 日志尾读

mihomo.log 在 debug 级别可达数十 MB，一律尾读：[readLastLines](../../../../android/app/src/main/kotlin/com/stelliberty/android/service/LogTail.kt) 从尾部回读固定字节窗口，窗口起点未到文件开头时丢弃首行（它可能切在半行或半个 UTF-8 字符上）。ROOT 路径用 `su tail -n`。

启动日志另留开头 100 行（`readEndLines` / `RootHelper.readLogEnds`，总行数不超过两段之和时取全文）：provider 多时加载日志会把解析配置阶段挤出末尾窗口。开头按行数读取，不随文件大小增长。

## 启动就绪与停止等待

- `MihomoRunner` 启动与 ROOT 重连共用 `MihomoApiProbe`：携带 secret 请求 `/stelliberty/runtime`，禁止跟随重定向。native 在 TUN 与 provider 初始化结束前返回 503、完成后返回 200，两者都带当前进程号；只有目标 PID 的 200 算就绪，相同 secret 的其他内核也不能冒充。ROOT 重连只接受就绪。
- 启动等待按探测结果分段：控制接口 15s 内须应答；目标 PID 应答 503 后时限放宽到 60s，缺缓存的 provider 要在就绪前同步下载，代理与规则两批串行、单个最长 20s；应答来自其他进程（401 / 404 / PID 不符）说明控制端口被占用，目标进程已无法绑定，立即失败。超时文案区分「没有响应」与「加载 provider 超时」，只附带日志里的错误行。
- 就绪检查间隔 100ms，单次连接与读取超时 500ms；目标 PID 的初始化响应直接确认存活，无响应时 ROOT 判活间隔 2s（每次都要启动 su）。su 超时或执行异常表示判活未知，启动继续受 15s / 60s 总时限约束，运行中监控等待下次检查，只有确认退出才清理状态；重连仍须确认进程归属。日志等级与滚动不影响就绪判据。
- ROOT 停止时，发信号、判活与网卡清理在同一次 su 中完成，轮询 100ms，正常退出立即返回；SIGTERM 最多等 3s，SIGKILL 最多等 2s。确认进程退出后再完成服务清理并上报停止。
- ROOT 清理失败时阻止继续启动；停止或重启失败时保留 PID 与持久化状态，报告 Error，供后续重试。
