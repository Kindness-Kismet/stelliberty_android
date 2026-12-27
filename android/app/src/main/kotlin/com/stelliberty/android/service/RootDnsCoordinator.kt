package com.stelliberty.android.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.RouteInfo
import com.stelliberty.android.platform.ProxyServiceBridge
import com.stelliberty.android.platform.ProxyState
import com.stelliberty.android.util.AppLogger
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class RootDnsCoordinator(context: Context, parentScope: CoroutineScope) {
    private data class DnsNetwork(val netId: Int, val interfaceName: String?, val servers: List<InetAddress>) {
        val hasDualStackDns: Boolean
            get() = interfaceName != null && servers.any { it is Inet4Address } && servers.any { it is Inet6Address }
    }

    private data class Ipv6Routing(val hasDefaultRoute: Boolean, val localNetworks: List<String>)

    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val mutex = Mutex()
    private var registered = false
    private var defaultRegistered = false
    private var appUid = -1
    private var includeForwarded = false
    private var ipv6Nat = false
    private var previousNetworks: List<DnsNetwork>? = null
    private var previousLocalAddresses: Set<String>? = null
    private var previousIpv6Routing: Ipv6Routing? = null
    private var refreshLocalReturns: (() -> Boolean)? = null
    private var refreshIpv6Routing: ((Boolean, List<String>) -> Boolean)? = null

    @Volatile
    private var observing = false

    init {
        scope.launch {
            ProxyServiceBridge.rootDnsRefresh.collectLatest { pid ->
                // 批量恢复各组选择时只刷新一次，避免逐组启动 su。
                delay(200)
                mutex.withLock {
                    val status = ProxyServiceBridge.state.value
                    if (!observing || ipv6Nat || status.state != ProxyState.Running || status.mihomoPid != pid) return@withLock
                    // 系统仍可能跳过旧出口下失效的 IPv4 DNS，此时 IPv6 回退会耗尽可用服务器。
                    val ids = previousNetworks.orEmpty().filter { it.hasDualStackDns }.map { it.netId }
                    RootDnsHijacker.flushNetworkCaches(ids)
                }
            }
        }
    }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = scheduleRefresh()
        override fun onLost(network: Network) = scheduleRefresh()
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = scheduleRefresh()
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = scheduleRefresh()
    }

    private val defaultCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = scheduleRefresh()
        override fun onLost(network: Network) = scheduleRefresh()
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = scheduleRefresh()
    }

    suspend fun start(
        appUid: Int,
        includeForwarded: Boolean,
        refreshIpv6Routing: ((Boolean, List<String>) -> Boolean)? = null,
        ipv6NatSupport: Boolean? = RootDnsHijacker.probeIpv6Nat(),
        refreshLocalReturns: (() -> Boolean)? = null,
    ): Boolean = mutex.withLock {
        try {
            currentCoroutineContext().ensureActive()
            this.appUid = appUid
            this.includeForwarded = includeForwarded
            this.refreshLocalReturns = refreshLocalReturns
            this.refreshIpv6Routing = refreshIpv6Routing
            previousLocalAddresses = null
            previousIpv6Routing = null
            val supported = ipv6NatSupport ?: return@withLock false
            currentCoroutineContext().ensureActive()
            ipv6Nat = supported
            beginObserving()
            val success = refresh(force = true)
            if (!success) stopObserving()
            success
        } catch (e: CancellationException) {
            stopObserving()
            throw e
        } catch (e: Exception) {
            stopObserving()
            AppLogger.warn(TAG, "Cannot start system DNS interception", e)
            false
        }
    }

    @Synchronized
    private fun beginObserving() {
        if (!registered) {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .apply {
                    if (refreshLocalReturns == null) addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                }
                .build()
            connectivity.registerNetworkCallback(request, callback)
            registered = true
        }
        if (refreshIpv6Routing != null && !defaultRegistered) {
            connectivity.registerDefaultNetworkCallback(defaultCallback)
            defaultRegistered = true
        }
        observing = true
    }

    @Synchronized
    fun stopObserving() {
        observing = false
        if (registered) {
            registered = false
            runCatching { connectivity.unregisterNetworkCallback(callback) }
                .onFailure { AppLogger.warn(TAG, "Cannot unregister system DNS network callback", it) }
        }
        if (defaultRegistered) {
            defaultRegistered = false
            runCatching { connectivity.unregisterNetworkCallback(defaultCallback) }
                .onFailure { AppLogger.warn(TAG, "Cannot unregister default network callback", it) }
        }
    }

    // 先封住新回调，再等待已进入 su 的刷新结束；调用方随后拆规则，停止后不会被旧刷新重新装回。
    suspend fun stop() {
        stopObserving()
        mutex.withLock {
            previousNetworks = null
            previousLocalAddresses = null
            previousIpv6Routing = null
            refreshLocalReturns = null
            refreshIpv6Routing = null
        }
    }

    fun close() {
        stopObserving()
        scope.cancel()
    }

    private fun scheduleRefresh() {
        if (!observing) return
        scope.launch {
            mutex.withLock {
                if (!observing) return@withLock
                try {
                    if (!refresh(force = false) && observing) AppLogger.warn(TAG, "System DNS interception refresh failed")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.warn(TAG, "System DNS interception refresh failed", e)
                }
            }
        }
    }

    private suspend fun refresh(force: Boolean): Boolean {
        val networks = dnsNetworks()
        currentCoroutineContext().ensureActive()
        if (!observing) return false
        refreshLocalReturns?.let { refreshRules ->
            val addresses = connectivity.allNetworks.flatMap { network ->
                connectivity.getLinkProperties(network)?.linkAddresses.orEmpty()
            }.mapTo(mutableSetOf()) { it.toString() }
            if (force || addresses != previousLocalAddresses) {
                if (!refreshRules()) return false
                currentCoroutineContext().ensureActive()
                if (!observing) return false
                previousLocalAddresses = addresses
            }
        }
        // 默认路由可能单独过期，不能用 DNS 快照跳过路由刷新。
        refreshIpv6Routing?.let { refreshRouting ->
            val routing = ipv6Routing()
            if (force || previousIpv6Routing != routing) {
                if (!refreshRouting(routing.hasDefaultRoute, routing.localNetworks)) return false
                currentCoroutineContext().ensureActive()
                if (!observing) return false
                previousIpv6Routing = routing
            }
        }
        if (!force && networks == previousNetworks) return true
        val fallbackInterfaces = if (ipv6Nat) emptyList() else networks
            .filter { it.hasDualStackDns }
            .mapNotNull { it.interfaceName }
            .distinct()
            .sorted()
        previousNetworks = null
        val installed = RootDnsHijacker.apply(appUid, ipv6Nat, fallbackInterfaces, includeForwarded, networks.map { it.netId })
        currentCoroutineContext().ensureActive()
        if (!observing || !installed) return false
        previousNetworks = networks
        AppLogger.info(TAG, "System DNS interception ready: ipv6Nat=$ipv6Nat fallbackInterfaces=$fallbackInterfaces networks=${networks.size}")
        return true
    }

    private fun dnsNetworks(): List<DnsNetwork> = connectivity.allNetworks.mapNotNull { network ->
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        ) return@mapNotNull null
        val properties = connectivity.getLinkProperties(network) ?: return@mapNotNull null
        // Android 的 Network handle 高 32 位是 netId，低 32 位是固定标记。
        DnsNetwork((network.networkHandle ushr 32).toInt(), properties.interfaceName, properties.dnsServers.toList())
    }.sortedBy { it.netId }

    private fun ipv6Routing(): Ipv6Routing {
        val hasDefaultRoute = connectivity.activeNetwork?.let(connectivity::getLinkProperties)?.routes
            ?.any { it.isDefaultRoute && it.destination.address is Inet6Address } == true
        val localNetworks = connectivity.allNetworks.flatMap { network ->
            val capabilities = connectivity.getNetworkCapabilities(network)
            if (capabilities == null || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@flatMap emptyList()
            connectivity.getLinkProperties(network)?.routes.orEmpty()
                .filter {
                    it.type == RouteInfo.RTN_UNICAST && !it.hasGateway() &&
                        it.destination.prefixLength > 0 && it.destination.address is Inet6Address
                }
                .map { it.destination.toString() }
        }.distinct().sorted()
        return Ipv6Routing(hasDefaultRoute, localNetworks)
    }

    private companion object {
        const val TAG = "RootDnsCoordinator"
    }
}
