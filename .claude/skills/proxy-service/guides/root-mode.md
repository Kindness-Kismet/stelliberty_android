# ROOT 模式约束

适用于 ROOT 路径：`StellibertyRootService` / `RootHelper` / `RootTetherHijacker` / `RootTproxyApplier` / `MihomoRunner` 的 root 分支。改这些文件、写 `su -c` 命令、动 iptables 或 ip rule 之前先读本文件；三模式共有的启动链与状态回报见 [lifecycle.md](lifecycle.md)，override 注入见 [override.md](override.md)。

## 内核绕过与系统 DNS

ROOT 内核通过 `su -g <应用 UID>` 保持 UID 0 并使用应用 UID 作为主 GID；iptables 按这个 GID 排除内核、按应用 UID 排除应用自身。系统 netd 同样使用 UID 0，按 UID 0 整体放行会漏掉系统 DNS。

`RootDnsCoordinator` 为两个 ROOT 模式统一安装、核对与更新 `RootDnsHijacker` 的 DNS 规则，本机 TCP / UDP 53 转到 mihomo 的双栈 1053 监听，内核自己的 DNS 按 GID 绕过以免循环。ROOT TUN 只挂 OUTPUT，热点的 Bypass 策略保持有效；ROOT TPROXY 另挂 PREROUTING 接管转发 DNS。停止与模式切换统一清理两个地址族的 DNS 链及 IPv6 回退过滤链。

DNS 的 IPv6 处理独立于 `VPN_ALLOW_IPV6`：ip6tables NAT 可用时安装 IPv6 REDIRECT；明确缺少 NAT 表时，仅在同一非 VPN、具有 INTERNET 能力的网络同时提供 IPv4 / IPv6 DNS 时，按该网络接口拒绝 IPv6 TCP / UDP 53，促使 netd 改用已劫持的 IPv4 DNS。只提供 IPv6 DNS 的接口保持放行。核心 GID 与应用 UID 始终绕过；su 超时、锁等待与执行异常按能力未知处理，不能记成缺少 NAT。

启动与 attach 在发布 Running 前强制刷新一次 DNS 规则并清理 Android resolver 网络缓存，安装、核对与缓存清理在单次 `su` 内完成；`dns.flush_cache` 只清 mihomo 缓存。`Network.networkHandle` 高 32 位提供 netId，稳定 `IDnsResolver` AIDL 的事务 11 为 `flushNetworkCache`；只接受无异常的零值 Parcel，su 退出 0 不代表 Binder 调用成功。

ROOT 模式下应用选点、解除固定或配置重载成功后，按当前核心 PID 合并刷新请求。仅对已启用 IPv6 DNS 回退的网络重置 Android resolver 的缓存与服务器健康记录，复用 DNS 串行锁和 Parcel 校验，不重装规则；旧出口的失败统计会让系统跳过全部 IPv4 DNS。刷新失败只记日志，保留已生效的选择。

DNS 与 TPROXY 安装和内核加载并行，启动成功等待两者完成，失败或取消等待安装收敛后清理规则。ROOT TUN 的热点规则依赖内核创建的 goto 目标，在内核就绪后安装。DNS 清理先查询自有链，存在时再撤销挂接、清空和删除。

配置变换文件在并行任务之前生成；IPv6 NAT 探测与内核加载并行，规则安装先等待探测结束，避免自身批量安装占用 xtables 锁使能力探测失败。

DNS 回调按 DNS / 接口快照去重，ROOT TPROXY 的 IPv6 入口另按默认路由 / 直连网段快照刷新，二者与启动刷新共用串行锁；停止先注销普通与默认网络回调、等待进行中的刷新，再拆规则，销毁时注销并取消回调任务。应用被杀后的 ROOT 内核保留规则，重新打开时 attach 刷新当前网络。

ROOT 的 DNS 增强模式固定为 `redir-host`，netd 代查无法按应用区分；分应用排除项及应用自身必须拿到真实地址，不能收到无法直连的 Fake-IP。DNS 映射仍为内核提供域名分流信息。

DNS 与 TPROXY 安装脚本在清理旧规则后启用 `set -e`，关键命令失败即停止安装；Service 清理内核与规则并报告 Error。重连检查包括主链挂接、内核 GID 放行及 DNS 重定向，TPROXY 另核对策略路由，缺失时重装。

ROOT TPROXY 仅把带本应用标记的 `lo` 流量和配置的热点入口挂入 PREROUTING 接管链；内核未打标的回流与普通上行接口不进入接管链。热点匹配不得覆盖 `lo`；重连核对整组跳转及 TCP / UDP 接管规则，清理撤掉所有指向自有链的跳转以兼容规则升级。内核缺少 `xt_addrtype` 时，从 local 路由表排除本机与广播地址，并纳入 IPv6 接口地址以覆盖重复地址检测期间尚未生成的 local 路由；地址快照变化时先补新规则再撤旧规则。

## iptables 锁

所有 iptables / ip6tables 调用带 **`-w <秒>`**（裸 `-w` 是无限等待，撞锁会让启动链永久挂起）。秒数已并进工具令牌（`IPT4` / `IPT6` / `IPT_BINS`），新增命令一律用令牌拼接；`runWithOutput` 自动注入，只识别带数字的 `-w`，超时放宽到 `IPT_WAIT_SECONDS + 5`，等锁的时间才不会被算成 su 错误。

抢不到 xtables.lock 的退出码是 **4**（resource problem），与「内核没有该 target」相同。`probeTproxySupport()` 因此按「等锁 → 撞锁退避重试 → 重试耗尽仍是锁问题时**返回 true**」处理，交给真正的 apply 验证：误判「支持」只会让 apply 失败并留下日志，误判「不支持」会中止 ROOT TPROXY 启动。

TPROXY 与 DNS 通过 `IptablesBatch` 合并连续的静态 `-N` / `-A` / `-I` 命令，使用同一表的 `iptables-restore / ip6tables-restore --noflush -w <秒>` 保留其他规则；含 Shell 展开、接口转义与条件分支的命令按原顺序执行。restore 工具缺失时执行原命令，批量安装失败由 `set -e` 中止并交给 Service 清理。

## IPv6 门控

`RootTproxyApplier.apply(ipv6Enabled)` 由 `VPN_ALLOW_IPV6` 决定（与 VPN / ROOT TUN 同一开关）。默认 false 时跳过全部 ip6tables / `ip -6` 注入，IPv6 走内核原生路由；teardown 始终清理 v4 + v6，切换后干净无残留。原因：mihomo 默认 `ipv6: false`，TPROXY 拦下 IPv6 连接后拨号报 "ip version error"，App 随即重试，形成每秒数百连接的失败循环。VPN / ROOT TUN 由 `inet6-address` 控制是否注册 v6 默认路由，自带这层过滤。

开启 IPv6 且默认网络缺少 IPv6 默认路由时，ROOT TPROXY 用 priority 7998 / table 2025 为需要代理的 UID 补首次路由，随后仍由 OUTPUT 打标与 TPROXY 接管；UID 0 和应用自身始终排除，选中 / 排除名单与防火墙一致。独立表以 `throw` 保留内网与非 VPN 网络的直连 IPv6 网段；默认路由恢复后撤销入口，停止与模式切换清理全部入口规则及 table 2025。首次查找发生在 OUTPUT 前，只写 fwmark 规则无法接管此时已经失败的连接。

## runtime/ 沙箱

ROOT mihomo 的工作目录是独立的 `runtime/{uuid}/`（从 imported/ 复制，跳过地理数据、随后重新链接，否则会顺着链接整份拷贝），imported/ 始终属于 app UID。`providers/` 跨启动保留，否则每次启动都要在就绪前同步重下全部 provider：准备与清理只删其余内容；更新订阅刷新节点 provider 并复用未过期规则，准备时 imported/ 里较新的文件替换运行目录里的（与 VPN 模式直接读 imported/ 一致）并保留修改时间，全新启动时内核自建的 root 目录写不进去则沿用；重载时通过转义后的单次 su 批量同步失败项，复制失败终止重载，避免继续使用过期缓存；删除订阅或切到 VPN 模式时随整个目录删除。启停钩子：`startProxy` 全新启动前 `prepareRootRuntime`；stop / restart / 进程监控三条死亡路径在 `clearPersistedState` 之前 `cleanupRootRuntime`；attach 分支沿用现有目录。

## su 转义

进入 `su -c` 的外部值一律经 `escapeShellSingleQuoted`（双引号挡不住 `$(...)`）。`--secret` 来自远端 config.yaml 行扫描，`--age-secret-key` 由用户手填，device name 只做 trim，转义是唯一防线。启动日志只打印 flag 名，密钥留在 logcat 之外。

## 孤儿进程清理

`RootHelper.stopMihomo(tunDevice, pid)` 统一处理指定进程与孤儿进程，省略 PID 时用 `pidof libmihomo_runner.so` 获取候选。`RootProcessScript` 在发信号与等待退出时核对归属：`/proc/<pid>/exe` 是 `/data/app` 下的 runner（含 `(deleted)` 后缀），且 `/proc/<pid>/cmdline` 含本应用的 `/<包名>/files/mihomo/` 目录，避免匹配清理 shell 或其他应用。不按 exe 路径里的包名判断：安装包更新后旧安装目录可能被改名为 `==deleted==` 形式，残留内核既接管不上也清理不掉，新内核随即撞上端口占用。SIGTERM → 有限等待 → SIGKILL → 确认退出全部在单次 su 中完成，成功后清理 TUN 网卡。

ROOT 与 VPN 启动必须确认清理成功再继续。VPN 在 `hadRootPid || HAS_ROOT` 时清理 ROOT 进程，成功后才清除 ROOT 持久化 key 和运行目录；失败保留这些信息并报告 Error。

## attach 重连

`attachToExisting` 按同一规则校验归属，并携带已保存的 secret 请求 `/stelliberty/runtime`，只接受 200 与目标 PID。订阅一致性由 `startProxy` 在 attach 前比对持久化的与请求的 subscriptionId，不一致时 cleanup + 全新启动。

已确认归属且 API 就绪的进程还要核对可执行文件路径与主 GID；路径须匹配当前安装目录的 runner，GID 须匹配应用 UID，否则重启并重新安装规则。覆盖安装后旧 ROOT 进程仍加载旧库，必须迁移到新版才能使用新增接口；过期 PID 保持停止。

app 重新打开（`onResume` → `verifyAndSyncState`）时，ROOT 模式走 `reattachRoot()`，发送带 `EXTRA_ATTACH_ONLY=true` 的 START intent；`startProxy(attachOnly=true)` 在 attach 失败时保持停止（清状态、置 Stopped、`stopSelf`），重启后自动拉起代理只由开机自启负责。`SERVICE_WAS_RUNNING` / `ROOT_MIHOMO_PID` 存在 SharedPreferences 里、跨重启保留，而重启会杀死 root mihomo，PID 随之过期。两层防护：

1. `verifyAndSyncState` 经 [BootSession](../../../../android/app/src/main/kotlin/com/stelliberty/android/platform/BootSession.kt) 预门控：重启过即进程已死，清除标志并保持停止；
2. attach-only 兜住预门控漏判的边界。

**判据是 `Settings.Global.BOOT_COUNT`**（公开 API、免权限、每次开机递增）：精确、没有时间窗口、与时钟调整无关。基于 `elapsedRealtime` 的比较存在漏判窗口，`currentTimeMillis - elapsedRealtime` 推算的开机时刻会随 NTP 校时跳变。宁可漏判：漏判只多一次 attach 尝试，由三重校验挡下过期 PID；误判会清掉有效 PID，让活着的 mihomo 成为孤儿。取不到 BOOT_COUNT 时按「未重启」处理。`ROOT_BOOT_COUNT` 是运行时态，登记在 `BackupManager.EXCLUDED_PREF_KEYS` 里。

开机自启例外：BootReceiver 走 `start()`（全新启动），与 `reattachRoot()` 撞上时按 [lifecycle.md](lifecycle.md) 的「fresh START 抢占进行中的 attach-only」处理（fresh 优先）。「attach 失败保持停止」只约束 attach-only 请求自身。

## 热点处置

sing-tun `auto_route` 的 catch-all ip rule（priority 9002）不区分本机与转发流量，热点客户端的包（iif=wlan2 / ap0）也会被导进 TUN，而 mihomo 处理非本机源 IP 不稳定。`RootTetherHijacker` 在 sing-tun 之前插入两种处置：

- **BYPASS（默认）**：`ip rule priority 8000/8002` 去程与回程均 action=`goto 9010`（sing-tun 的 nop marker）。去程越过 catch-all 后命中 Android 原生 iif forward rule，走 wlan0 / rmnet；回程命中 local_network / main 里的连接路由。
- **PROXY**：内核态 TPROXY，绕开 sing-tun 的用户态 TCP 栈。`mangle PREROUTING -i <tether> -j stelliberty_tether` 把 TCP + UDP 导向 mihomo 的 `--on-port 7895 --tproxy-mark 0x01000000/0x01000000`（IP_TRANSPARENT socket）；`ip rule fwmark ... lookup 2024 priority 7999` + `ip route add local default dev lo table 2024` 让带 mark 的包在 PREROUTING 被判定为本机投递。**这条 local default 是关键**，带 mark 的包靠它找到接收 socket。常量（bit 24 / table 2024 / priority 7999）与 box_for_magisk 一类方案一致，避开 Netd 使用的低 16 位 mark。chain 顺序：① `--ctstate INVALID -j DROP`；② `IptablesIntranet` v4 / v6 CIDR `-j RETURN`（DNS 除外，交给 mihomo 处理 fake-ip）；③ `-m socket -j stelliberty_tether_divert`（已建立的流只打 fwmark + ACCEPT）；④ 新连接 `-j TPROXY`。
- **PROXY 降级**：`xt_TPROXY` 不可用时改用去程 + 回程对称的 `lookup 2022`（双向进 sing-tun，性能次于 TPROXY）。`probeTproxySupport()` 在运行时探测，结果驱动 `buildAndWriteForRun(tproxyForTether = ...)` 决定是否写 `tproxy-port`；`ROOT_TPROXY_KERNEL_CAPABLE` 保存探测结果，RootSettingsScreen 据此显示降级告警卡片。
- **attach 路径**：tproxy-port 是否监听在 mihomo 启动时就已确定，app 被杀期间若用户改了 tether mode，规则会与实际错位。`ROOT_TETHER_MODE_ACTIVE` 保存启动成功时的快照，attach 前比对，不一致时走 fresh restart。attach 后按需 re-apply：先用 `anyRulesPresent()` 探测锚点（依次按 xt_comment 前缀 `stelliberty:tether:` / `stelliberty:tproxy:`、chain 名、priority），存在则跳过，缺失才 re-apply，覆盖系统重启或与 box_for_magisk 共存时规则被清的情况。`ROOT_ATTACH_FORCE_REAPPLY=true` 强制重建（诊断开关）。
- **接口识别（手填）**：用户在 RootSettingsScreen 填 CSV（`ROOT_TETHER_IFACES`，默认 `wlan1,wlan2`），编辑对话框的「检测当前接口」列出候选（`NetworkInterface` 中 UP、有 site-local IPv4、不在蜂窝 / 隧道黑名单的接口，默认排除 `wlan0`）。采用手填：`TETHER_STATE_CHANGED` 的 extras 在 Android 11+ 属于 @hide，正则白名单也覆盖不全 OEM 命名。
- **回程规则按 InterfaceAddress 计算 CIDR**：Android main 表没有 default route，回程规则由 `NetworkInterface.getByName` 读 InterfaceAddress + prefix 算出网段。接口未就绪（热点后开）时 WARN 并跳过，重启代理后重新 apply。`ip rule add iif <name>` 可按名预注册、接口出现即生效；`ip rule add to <subnet>` 需要 apply 时已有地址。生命周期：startProxy（含 attach）后 apply；stop / restart / 死亡三条路径 teardown（NonCancellable），两类规则都执行，任意前置状态都能清干净，末尾 `verifyClean()` 扫描锚点，有残留再重试一轮。本机流量的全 TPROXY 牵涉 AppProxy、DNS、fake-ip、IPv6 DNS 防泄漏整条链，属于独立重构，本模式只覆盖热点。
- **root 批量操作走单次 su**：`teardown`（ip rule 删到失败为止 + `-S` 转 `-D`）、`verifyClean` 与 apply 的同一阶段命令合并调用；有数据依赖的两步操作也在 shell 里完成（`iptables -S PREROUTING | grep | sed 's/^-A/-D/' | while read`）。多条查询用 `echo '--- <key>'` 分段，在 Kotlin 侧切回。`MihomoRunner.waitForReady` 的 ROOT 判活间隔固定 2s，与控制接口的 100ms 就绪轮询分开（判活要 fork su）。

## 通知

VPN / ROOT TUN / ROOT TPROXY 共用 `DYNAMIC_NOTIFICATION` 偏好与 `DynamicNotificationManager`，按内核 `/traffic` 推送刷新累计流量和速率。后台与息屏刷新受 Android 调度约束，不为通知持有唤醒锁或轮询保活；通知被划掉、应用或渠道禁用时取消通知流量订阅，重新启动服务后恢复本次会话的通知显示。
