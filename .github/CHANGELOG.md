- Updated mihomo to v1.19.34 with support for Snell v6 and multi-user Shadowsocks listeners
- Fixed imports of encrypted proxy providers that use the subscription's age key
- Fixed HTTP Upgrade transport settings being lost when importing proxy links
- Fixed data loss when an HTTP proxy sends tunnel data with its CONNECT response
- Sped up GeoSite rule loading when the database is unchanged
- Fixed configuration reloads waiting for ongoing automatic health checks
- Fixed slow node switching during latency tests

---

- 更新 mihomo 至 v1.19.34，新增 Snell v6 和 Shadowsocks 入站多用户支持
- 修复使用订阅的 age 密钥时无法导入加密代理集的问题
- 修复导入代理分享链接时丢失 HTTP Upgrade 传输设置的问题
- 修复 HTTP 代理随 CONNECT 响应一并发送的隧道数据丢失的问题
- 加快 GeoSite 数据库未变化时的规则加载
- 修复重载配置时等待自动健康检查结束的问题
- 修复测速期间切换节点迟缓的问题
