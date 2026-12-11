- Fixed IPv6 TCP timeouts in VPN mode with the System and Mixed stacks
- Fixed connection stalls after IPv6 address changes in ROOT TPROXY mode
- Fixed ROOT TPROXY intercepting traffic that should bypass the proxy
- Fixed ROOT TUN capturing IPv6 traffic after IPv6 was disabled
- Fixed startup conflicts when switching between VPN and ROOT modes

---

- 修复 VPN 模式下 System 和 Mixed 栈的 IPv6 TCP 连接超时
- 修复 ROOT TPROXY 模式下 IPv6 地址变化后的连接卡顿
- 修复 ROOT TPROXY 误接管本应直连的流量
- 修复 ROOT TUN 关闭 IPv6 后仍接管 IPv6 流量的问题
- 修复在 VPN 和 ROOT 模式之间切换时的启动冲突
