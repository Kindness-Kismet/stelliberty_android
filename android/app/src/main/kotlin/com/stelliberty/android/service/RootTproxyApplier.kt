package com.stelliberty.android.service

import com.stelliberty.android.domain.model.AppProxyMode
import com.stelliberty.android.util.AppLogger

object RootTproxyApplier {

    private const val TAG = "RootTproxyApplier"

    internal const val MARK = 0x01000000
    internal const val MASK = 0x01000000
    internal const val TABLE = 2024
    internal const val PRIORITY = 7999
    private const val IPV6_INITIAL_PRIORITY = 7998
    private const val IPV6_INITIAL_TABLE = 2025

    // 端口的唯一定义在热点劫持那边，这里只是转出来给别处用，不要另写一个数字。
    internal const val TPROXY_PORT = RootTetherHijacker.TPROXY_PORT

    private const val CHAIN_PRE = "stelliberty_tproxy_pre"
    private const val CHAIN_OUT = "stelliberty_tproxy_out"
    private const val CHAIN_DIVERT = "stelliberty_tproxy_divert"

    private val MANGLE_CHAINS = listOf(CHAIN_PRE, CHAIN_OUT, CHAIN_DIVERT)

    internal const val COMMENT_TAG_PREFIX = "stelliberty:tproxy:"

    private fun tag(label: String): String = "-m comment --comment \"$COMMENT_TAG_PREFIX$label\""

    private val unmarkedLoopbackReturn = "-i lo -m mark ! --mark $MARK/$MASK -j RETURN ${tag("pre-unmarked-loopback")}"

    fun probeTproxySupport(): Boolean = RootTetherHijacker.probeTproxySupport()

    fun apply(
        appUid: Int,
        selectedUids: Set<Int>,
        mode: AppProxyMode,
        tetherIfaces: List<String>,
        ipv6Enabled: Boolean,
    ): Boolean {
        AppLogger.info(TAG, "apply: appUid=$appUid mode=$mode selected=${selectedUids.size} ifaces=$tetherIfaces ipv6=$ipv6Enabled")
        val script = IptablesBatch.apply(buildApplyScript(appUid, selectedUids, mode, tetherIfaces, ipv6Enabled))
        val code = RootHelper.runRootScriptHeredoc(script, timeoutSeconds = 20)
        AppLogger.info(TAG, "apply finished code=$code")
        return code == 0
    }

    fun teardown() {
        AppLogger.info(TAG, "teardown")
        val code = RootHelper.runRootScriptHeredoc(buildTeardownScript(), timeoutSeconds = 15)
        AppLogger.info(TAG, "teardown finished code=$code")
    }

    // 重连时用它判断规则是否还齐全，齐全就跳过重装。规则可能被第三方模块清掉，所以不能假定还在。
    fun rulesPresent(appUid: Int, ipv6Enabled: Boolean): Boolean {
        val w = RootTetherHijacker.IPT_WAIT_SECONDS
        val script = buildString {
            appendLine("#!/system/bin/sh")
            appendLine("set -e")
            for (ipt in if (ipv6Enabled) TABLES else V4_ONLY_TABLES) {
                appendLine("$ipt -t mangle -C PREROUTING -j $CHAIN_PRE")
                appendLine("$ipt -t mangle -C OUTPUT -j $CHAIN_OUT")
                appendLine("$ipt -t mangle -C $CHAIN_PRE $unmarkedLoopbackReturn")
                appendLine("$ipt -t mangle -C $CHAIN_OUT -m owner --gid-owner $appUid -j RETURN ${tag("out-bypass-core")}")
            }
            appendLine("ip rule show | grep -q '^$PRIORITY:.*fwmark 0x1000000/0x1000000 lookup $TABLE'")
            appendLine("ip route show table $TABLE | grep -q '^local default dev lo'")
            if (ipv6Enabled) {
                appendLine("ip -6 rule show | grep -q '^$PRIORITY:.*fwmark 0x1000000/0x1000000 lookup $TABLE'")
                appendLine("ip -6 route show table $TABLE | grep -q '^local default dev lo'")
            }
        }
        val code = RootHelper.runRootScriptHeredoc(script, timeoutSeconds = w + 5L)
        return code == 0
    }

    // 地址变化时只刷新缺少 xt_addrtype 的兜底规则，先加新地址再撤旧地址。
    fun refreshLocalReturns(ipv6Enabled: Boolean): Boolean {
        val script = buildString {
            appendLine(
                $$"""
                set -e
                sync_returns() {
                    local binary=$1 chain=$2 kind=$3 label="$$COMMENT_TAG_PREFIX$4" bits=$5 rules wanted existing address
                    rules=$("$binary" -w $${RootTetherHijacker.IPT_WAIT_SECONDS} -t mangle -S "$chain")
                    if printf '%s\n' "$rules" | grep -Fq -- "--dst-type $kind "; then return 0; fi
                    wanted=$(printf '%s\n' "$routes" | awk -v kind="$kind" '
                        toupper($1) == kind && !seen[$2]++ {print $2}
                        kind == "LOCAL" && $3 == "inet6" && $0 !~ / dadfailed( |$)/ {
                            sub(/\/[0-9]+$/, "", $4)
                            if (!seen[$4]++) print $4
                        }
                    ')
                    existing=$(printf '%s\n' "$rules" | awk -v label="$label" '$3 == "-d" && $7 == "--comment" {gsub(/"/, "", $8); if ($8 == label) print $4}')
                    for address in $wanted; do
                        if ! "$binary" -w $${RootTetherHijacker.IPT_WAIT_SECONDS} -t mangle -C "$chain" -d "$address" -j RETURN -m comment --comment "$label" 2>/dev/null; then
                            "$binary" -w $${RootTetherHijacker.IPT_WAIT_SECONDS} -t mangle -I "$chain" -d "$address" -j RETURN -m comment --comment "$label"
                        fi
                    done
                    for address in $existing; do
                        if ! printf '%s\n' "$wanted" | grep -Fxq -- "${address%/$bits}"; then
                            "$binary" -w $${RootTetherHijacker.IPT_WAIT_SECONDS} -t mangle -D "$chain" -d "$address" -j RETURN -m comment --comment "$label"
                        fi
                    done
                }
                """.trimIndent()
            )
            appendLine("routes=\$(ip -4 route show table local)")
            appendLine("sync_returns iptables $CHAIN_PRE LOCAL pre-local 32")
            appendLine("sync_returns iptables $CHAIN_OUT LOCAL out-local 32")
            appendLine("sync_returns iptables $CHAIN_OUT BROADCAST out-broadcast 32")
            if (ipv6Enabled) {
                // Android 在重复地址检测结束前已上报 IPv6 地址，此时 local 路由尚未生成。
                appendLine("routes=\$(ip -6 route show table local)")
                appendLine("addresses=\$(ip -6 -o addr show)")
                appendLine("routes=\$(printf '%s\\n' \"\$routes\" \"\$addresses\")")
                appendLine("sync_returns ip6tables $CHAIN_PRE LOCAL pre-local-v6 128")
                appendLine("sync_returns ip6tables $CHAIN_OUT LOCAL out-local 128")
            }
        }
        val code = RootHelper.runRootScriptHeredoc(script)
        AppLogger.info(TAG, "Local destinations refreshed code=$code")
        return code == 0
    }

    // OUTPUT 打标晚于首次路由查找；上游没有 IPv6 默认路由时，先把选中 UID 送到本机接管。
    fun refreshIpv6InitialRoutes(
        appUid: Int,
        selectedUids: Set<Int>,
        mode: AppProxyMode,
        required: Boolean,
        localNetworks: List<String>,
    ): Boolean {
        val script = buildString {
            appendLine("#!/system/bin/sh")
            appendLine("set +e")
            appendLine("while ip -6 rule del priority $IPV6_INITIAL_PRIORITY lookup $IPV6_INITIAL_TABLE 2>/dev/null; do :; done")
            appendLine("ip -6 route flush table $IPV6_INITIAL_TABLE 2>/dev/null")
            appendLine("set -e")
            if (required) {
                appendLine("ip -6 route add local default dev lo table $IPV6_INITIAL_TABLE")
                // 独立路由表只补首次查找，内网和已连接网段继续交给系统路由。
                for (network in (IptablesIntranet.V6 + localNetworks).distinct()) {
                    appendLine("ip -6 route add throw $network table $IPV6_INITIAL_TABLE")
                }
                for (range in ipv6ProxyUidRanges(appUid, selectedUids, mode)) {
                    appendLine("ip -6 rule add priority $IPV6_INITIAL_PRIORITY uidrange ${range.first}-${range.last} lookup $IPV6_INITIAL_TABLE")
                }
            }
        }
        val code = RootHelper.runRootScriptHeredoc(script, timeoutSeconds = 15)
        AppLogger.info(TAG, "IPv6 initial routing: required=$required code=$code")
        return code == 0
    }

    private fun ipv6ProxyUidRanges(appUid: Int, selectedUids: Set<Int>, mode: AppProxyMode): List<IntRange> {
        if (mode == AppProxyMode.AllowSelected) {
            return selectedUids.filter { it != 0 && it != appUid }.sorted().map { it..it }
        }
        // UID 0 保留核心的原生出站；系统 DNS 的接管由独立规则完成。
        val excluded = (if (mode == AppProxyMode.DenySelected) selectedUids + appUid else setOf(appUid)).sorted()
        return buildList {
            var first = 1L
            for (uid in excluded) {
                if (uid < first) continue
                if (first < uid) add(first.toInt() until uid)
                first = uid.toLong() + 1
            }
            if (first <= Int.MAX_VALUE) add(first.toInt()..Int.MAX_VALUE)
        }
    }

    private fun buildApplyScript(
        appUid: Int,
        selectedUids: Set<Int>,
        mode: AppProxyMode,
        tetherIfaces: List<String>,
        ipv6Enabled: Boolean,
    ): String {
        val tables = if (ipv6Enabled) TABLES else V4_ONLY_TABLES
        val sb = StringBuilder()
        sb.appendLine("#!/system/bin/sh")
        sb.appendLine("set +e")
        sb.append(buildTeardownScript(includeShebang = false, includeDns = false))
        sb.appendLine("set -e")
        sb.appendLine()
        sb.appendLine("# === 1. ip rule + route ===")
        sb.appendLine("ip rule  add fwmark $MARK/$MASK lookup $TABLE priority $PRIORITY 2>/dev/null")
        sb.appendLine("ip  route add local default dev lo table $TABLE 2>/dev/null")
        if (ipv6Enabled) {
            sb.appendLine("ip -6 rule add fwmark $MARK/$MASK lookup $TABLE priority $PRIORITY 2>/dev/null")
            sb.appendLine("ip -6 route add local default dev lo table $TABLE 2>/dev/null")
        }

        sb.appendLine()
        sb.appendLine("# === 2. 自建 chain ===")
        for (t in tables) {
            sb.appendLine("$t -t mangle -N $CHAIN_PRE")
            sb.appendLine("$t -t mangle -N $CHAIN_OUT")
            sb.appendLine("$t -t mangle -N $CHAIN_DIVERT")
        }

        sb.appendLine()
        sb.appendLine("# === 3. DIVERT chain: ESTABLISHED 流快速通道 (MARK + ACCEPT) ===")
        for (t in tables) {
            sb.appendLine("$t -t mangle -A $CHAIN_DIVERT -j MARK --set-xmark $MARK/$MASK ${tag("divert-mark")}")
            sb.appendLine("$t -t mangle -A $CHAIN_DIVERT -j ACCEPT ${tag("divert-accept")}")
        }

        sb.appendLine()
        sb.appendLine("# === 4. PREROUTING 主链 (intranet RETURN + LOCAL RETURN + DIVERT + TPROXY) ===")
        // GID 仅在 OUTPUT 可查；回环入口用标记区分待代理流量与核心直连回流。
        for (t in tables) sb.appendLine("$t -t mangle -A $CHAIN_PRE $unmarkedLoopbackReturn")
        appendIntranetReturns(sb, table = "mangle", chain = CHAIN_PRE, tagLabel = "pre-intranet", ipv6Enabled = ipv6Enabled)
        appendAddressTypeReturn(sb, IPT4, CHAIN_PRE, "LOCAL", "-4", "pre-local")
        if (ipv6Enabled) {
            appendAddressTypeReturn(sb, IPT6, CHAIN_PRE, "LOCAL", "-6", "pre-local-v6")
        }
        for (t in tables) {
            sb.appendLine("$t -t mangle -A $CHAIN_PRE -p tcp -m socket -j $CHAIN_DIVERT ${tag("pre-divert-tcp")}")
            sb.appendLine("$t -t mangle -A $CHAIN_PRE -p udp -m socket -j $CHAIN_DIVERT ${tag("pre-divert-udp")}")
        }
        for (proto in listOf("tcp", "udp")) {
            sb.appendLine(
                "$IPT4 -t mangle -A $CHAIN_PRE -p $proto -i lo -j TPROXY --on-ip 127.0.0.1 --on-port $TPROXY_PORT --tproxy-mark $MARK/$MASK ${
                    tag(
                        "pre-tproxy-lo-$proto"
                    )
                }"
            )
            if (ipv6Enabled) {
                sb.appendLine(
                    "$IPT6 -t mangle -A $CHAIN_PRE -p $proto -i lo -j TPROXY --on-ip ::1 --on-port $TPROXY_PORT --tproxy-mark $MARK/$MASK ${
                        tag(
                            "pre-tproxy-lo-$proto-v6"
                        )
                    } 2>/dev/null"
                )
            }
        }
        for (iface in tetherIfaces) {
            val esc = RootHelper.escapeShellSingleQuoted(iface)
            for (proto in listOf("tcp", "udp")) {
                sb.appendLine(
                    "$IPT4 -t mangle -A $CHAIN_PRE -p $proto -i $esc -j TPROXY --on-ip 127.0.0.1 --on-port $TPROXY_PORT --tproxy-mark $MARK/$MASK ${
                        tag(
                            "pre-tproxy-tether-$proto"
                        )
                    }"
                )
                if (ipv6Enabled) {
                    sb.appendLine(
                        "$IPT6 -t mangle -A $CHAIN_PRE -p $proto -i $esc -j TPROXY --on-ip ::1 --on-port $TPROXY_PORT --tproxy-mark $MARK/$MASK ${
                            tag(
                                "pre-tproxy-tether-$proto-v6"
                            )
                        } 2>/dev/null"
                    )
                }
            }
        }

        sb.appendLine()
        sb.appendLine("# === 5. OUTPUT 主链 (本机按 AppProxyMode 打 mark) ===")
        for (t in tables) {
            sb.appendLine("$t -t mangle -A $CHAIN_OUT -m owner --gid-owner $appUid -j RETURN ${tag("out-bypass-core")}")
            sb.appendLine("$t -t mangle -A $CHAIN_OUT -m owner --uid-owner $appUid -j RETURN ${tag("out-bypass-self")}")
            appendAddressTypeReturn(sb, t, CHAIN_OUT, "LOCAL", if (t == IPT4) "-4" else "-6", "out-local")
            if (t == IPT4) appendAddressTypeReturn(sb, t, CHAIN_OUT, "BROADCAST", "-4", "out-broadcast")
            sb.appendLine("$t -t mangle -A $CHAIN_OUT -p udp --dport 53 -j RETURN ${tag("out-dns-udp")}")
            sb.appendLine("$t -t mangle -A $CHAIN_OUT -p tcp --dport 53 -j RETURN ${tag("out-dns-tcp")}")
        }
        appendIntranetReturns(sb, table = "mangle", chain = CHAIN_OUT, tagLabel = "out-intranet", ipv6Enabled = ipv6Enabled)

        sb.appendLine("# --- AppProxyMode: $mode ---")
        when (mode) {
            AppProxyMode.AllowAll -> {
                for (t in tables) {
                    for (proto in listOf("tcp", "udp")) {
                        sb.appendLine("$t -t mangle -A $CHAIN_OUT -p $proto -j MARK --set-xmark $MARK/$MASK ${tag("out-mark-$proto")}")
                    }
                }
            }

            AppProxyMode.AllowSelected -> {
                for (uid in selectedUids) {
                    if (uid == appUid) continue
                    for (t in tables) {
                        for (proto in listOf("tcp", "udp")) {
                            sb.appendLine(
                                "$t -t mangle -A $CHAIN_OUT -p $proto -m owner --uid-owner $uid -j MARK --set-xmark $MARK/$MASK ${
                                    tag(
                                        "out-mark-uid-$proto"
                                    )
                                }"
                            )
                        }
                    }
                }
            }

            AppProxyMode.DenySelected -> {
                for (uid in selectedUids) {
                    for (t in tables) {
                        sb.appendLine("$t -t mangle -A $CHAIN_OUT -m owner --uid-owner $uid -j RETURN ${tag("out-deny-uid")}")
                    }
                }
                for (t in tables) {
                    for (proto in listOf("tcp", "udp")) {
                        sb.appendLine("$t -t mangle -A $CHAIN_OUT -p $proto -j MARK --set-xmark $MARK/$MASK ${tag("out-mark-$proto")}")
                    }
                }
            }
        }

        sb.appendLine()
        sb.appendLine("# === 7. 挂主链 ===")
        for (t in tables) {
            sb.appendLine("$t -t mangle -I PREROUTING -j $CHAIN_PRE")
            sb.appendLine("$t -t mangle -I OUTPUT -j $CHAIN_OUT")
        }

        sb.appendLine()
        sb.appendLine("exit 0")
        return sb.toString()
    }

    private fun buildTeardownScript(includeShebang: Boolean = true, includeDns: Boolean = true): String {
        val sb = StringBuilder()
        if (includeShebang) {
            sb.appendLine("#!/system/bin/sh")
            sb.appendLine("set +e")
        }
        sb.appendLine("# === 卸主链 (没挂过 -D 返回非零，忽略) ===")
        for (t in TABLES) {
            sb.appendLine("$t -t mangle -D PREROUTING -j $CHAIN_PRE 2>/dev/null")
            sb.appendLine("$t -t mangle -D OUTPUT -j $CHAIN_OUT 2>/dev/null")
        }
        if (includeDns) RootDnsHijacker.appendTeardown(sb)
        sb.appendLine()
        // 必须先把所有链清空再统一删：`-X` 要求引用计数为 0，而 CHAIN_PRE 里挂着
        // `-j CHAIN_DIVERT`。清空与删除交替做，删 DIVERT 时 PRE 还没清，它就会被静默留下。
        sb.appendLine("# === flush 全部自建链 ===")
        for (t in TABLES) {
            for (c in MANGLE_CHAINS) sb.appendLine("$t -t mangle -F $c 2>/dev/null")
        }
        sb.appendLine()
        sb.appendLine("# === delete 全部自建链 ===")
        for (t in TABLES) {
            for (c in MANGLE_CHAINS) sb.appendLine("$t -t mangle -X $c 2>/dev/null")
        }
        sb.appendLine()
        sb.appendLine("# === ip rule + route ===")
        sb.appendLine("while ip -6 rule del priority $IPV6_INITIAL_PRIORITY lookup $IPV6_INITIAL_TABLE 2>/dev/null; do :; done")
        sb.appendLine("ip -6 route flush table $IPV6_INITIAL_TABLE 2>/dev/null")
        sb.appendLine("i=0; while [ \$i -lt 32 ] && ip rule del priority $PRIORITY 2>/dev/null; do i=\$((i+1)); done")
        sb.appendLine("i=0; while [ \$i -lt 32 ] && ip -6 rule del priority $PRIORITY 2>/dev/null; do i=\$((i+1)); done")
        sb.appendLine("ip  route flush table $TABLE 2>/dev/null")
        sb.appendLine("ip -6 route flush table $TABLE 2>/dev/null")
        if (includeShebang) {
            sb.appendLine()
            sb.appendLine("exit 0")
        }
        return sb.toString()
    }

    private fun appendIntranetReturns(
        sb: StringBuilder,
        table: String,
        chain: String,
        tagLabel: String,
        ipv6Enabled: Boolean,
    ) {
        for (net in IptablesIntranet.V4) {
            sb.appendLine("$IPT4 -t $table -A $chain -d $net -p udp ! --dport 53 -j RETURN ${tag(tagLabel)}")
            sb.appendLine("$IPT4 -t $table -A $chain -d $net ! -p udp -j RETURN ${tag(tagLabel)}")
        }
        if (ipv6Enabled) {
            for (net in IptablesIntranet.V6) {
                sb.appendLine("$IPT6 -t $table -A $chain -d $net -p udp ! --dport 53 -j RETURN ${tag("$tagLabel-v6")} 2>/dev/null")
                sb.appendLine("$IPT6 -t $table -A $chain -d $net ! -p udp -j RETURN ${tag("$tagLabel-v6")} 2>/dev/null")
            }
        }
    }

    private fun appendAddressTypeReturn(
        sb: StringBuilder,
        iptables: String,
        chain: String,
        type: String,
        family: String,
        label: String,
    ) {
        val ruleTag = tag(label)
        sb.appendLine("if ! $iptables -t mangle -A $chain -m addrtype --dst-type $type -j RETURN $ruleTag 2>/dev/null; then")
        // 部分内核没有 xt_addrtype，从 local 表保留本机与广播地址的排除规则。
        sb.appendLine("  local_routes=\$(ip $family route show table local)")
        sb.appendLine("  local_addresses=\$(printf '%s\\n' \"\$local_routes\" | awk '\$1 == \"${type.lowercase()}\" {print \$2}')")
        sb.appendLine("  for address in \$local_addresses; do")
        sb.appendLine("    $iptables -t mangle -A $chain -d \"\$address\" -j RETURN $ruleTag")
        sb.appendLine("  done")
        sb.appendLine("fi")
    }

    private val IPT4 = "iptables -w ${RootTetherHijacker.IPT_WAIT_SECONDS}"
    private val IPT6 = "ip6tables -w ${RootTetherHijacker.IPT_WAIT_SECONDS}"

    private val TABLES = listOf(IPT4, IPT6)
    private val V4_ONLY_TABLES = listOf(IPT4)
}
