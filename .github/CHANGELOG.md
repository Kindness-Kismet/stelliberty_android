- Improved subscription import, rule loading, and ROOT startup speed
- Added proxy mode selection before individual subscription updates
- Changed active subscription updates to reload without restarting the core or tunnel
- Fixed overlapping subscription progress dialogs
- Fixed subscription downloads through system HTTP proxies
- Fixed subscription and override downloads falling back to direct connections when the running core is unavailable
- Changed ROOT sessions to use the new core after app upgrades
- Fixed proxy sessions not recovering after background process termination

---

- 优化订阅导入、规则加载与 ROOT 启动速度
- 新增单条订阅更新前选择代理模式
- 当前订阅更新后改为直接重载，保留核心进程与隧道
- 修复订阅操作进度弹窗重叠
- 修复通过系统 HTTP 代理下载订阅失败
- 修复运行中的核心不可用时，订阅与覆写下载回退到直连
- 调整 ROOT 会话在应用升级后切换至新版核心
- 修复后台进程被清理后代理会话未恢复
