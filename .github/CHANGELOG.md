- Fixed IPv6 TCP timeouts with the VPN System and Mixed stacks while honoring per-node outbound interface and routing-mark settings
- Fixed ROOT TPROXY connection stalls after local IPv6 addresses change
- Fixed ROOT TPROXY intercepting traffic outside the configured capture scope
- Fixed ROOT TUN capturing IPv6 traffic when IPv6 proxying is disabled
- Fixed startup conflicts when switching between VPN and ROOT modes

---

- 修复 VPN 的 System 和 Mixed 栈 IPv6 TCP 连接超时，并保留节点级出站网卡和路由标记设置
- 修复 ROOT TPROXY 在本机 IPv6 地址变化后出现的连接卡顿
- 修复 ROOT TPROXY 误接管代理范围之外的流量
- 修复 ROOT TUN 关闭 IPv6 代理后仍接管 IPv6 流量的问题
- 修复在 VPN 和 ROOT 模式之间切换时的启动冲突
