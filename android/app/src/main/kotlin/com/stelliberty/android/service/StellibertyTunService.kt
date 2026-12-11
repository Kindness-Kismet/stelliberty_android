package com.stelliberty.android.service

import android.annotation.SuppressLint
import android.content.Intent
import android.os.SystemClock
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.stelliberty.android.R
import com.stelliberty.android.StellibertyApplication
import com.stelliberty.android.data.repository.OverrideJsonStore
import com.stelliberty.android.data.repository.ProfileProcessor
import com.stelliberty.android.data.store.ProfileTransformWriter
import com.stelliberty.android.data.store.SubscriptionStore
import com.stelliberty.android.domain.model.AppProxyMode
import com.stelliberty.android.domain.model.resolveExternalController
import com.stelliberty.android.platform.PlatformStorage
import com.stelliberty.android.platform.ProxyServiceBridge
import com.stelliberty.android.platform.ProxyServiceController
import com.stelliberty.android.platform.ProxyServiceStatus
import com.stelliberty.android.platform.ProxyState
import com.stelliberty.android.platform.StorageKeys
import com.stelliberty.android.platform.TunMode
import com.stelliberty.android.util.AppLogger
import com.stelliberty.android.util.OperationFeedback
import java.io.File
import java.io.IOException
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject

@SuppressLint("VpnServicePolicy")
class StellibertyTunService : VpnService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runner by lazy { MihomoRunner(this) }
    private val dynamicNotification by lazy {
        DynamicNotificationManager(this, scope, StellibertyApplication.instance.connectionManager)
    }

    private val serviceController: ProxyServiceController by inject()
    private val overrideStore: OverrideJsonStore by inject()
    private val subscriptionStore: SubscriptionStore by inject()
    private val transformWriter: ProfileTransformWriter by inject()
    private val tunnelLock = Any()
    private var tunDescriptor: ParcelFileDescriptor? = null
    private var socketProtection: VpnSocketProtection? = null
    private var monitorJob: Job? = null
    private var restartJob: Job? = null
    private var stopJob: Job? = null
    private val cleanupMutex = Mutex()

    @Volatile
    private var startJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createChannels(this)
        try {
            startForeground(
                NotificationHelper.NOTIFICATION_ID_VPN,
                NotificationHelper.buildLoadingNotification(this),
            )
        } catch (e: Exception) {
            AppLogger.error(TAG, "startForeground failed", e)
            ProxyServiceBridge.updateState(
                ProxyServiceStatus(
                    ProxyState.Error,
                    errorMessage = getString(R.string.error_foreground_failed, e.message ?: e.javaClass.simpleName),
                    tunMode = TunMode.Vpn,
                )
            )
            stopSelf()
            return
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            if (serviceController.restoreAfterProcessDeath(TunMode.Vpn)) return START_STICKY
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_START -> {
                val subscriptionId = intent.getStringExtra(ProxyServiceController.EXTRA_SUBSCRIPTION_ID)
                startProxy(subscriptionId)
            }

            ACTION_STOP -> {
                stopProxy()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                val subscriptionId = intent.getStringExtra(ProxyServiceController.EXTRA_SUBSCRIPTION_ID)
                restartProxy(subscriptionId)
            }
            ACTION_RELOAD -> {
                val subscriptionId = intent.getStringExtra(ProxyServiceController.EXTRA_SUBSCRIPTION_ID)
                reloadProxy(subscriptionId)
            }
        }
        return START_STICKY
    }

    // 开机自启和「打开应用自动连接」会在几百毫秒内各发一次启动，正在启动时再来一律忽略；
    // 停止和重启之前也必须先等这条协程收尾。
    private fun startProxy(subscriptionId: String? = null) {
        if (startJob?.isActive == true) {
            AppLogger.info(TAG, "Start already in progress, ignoring duplicate START")
            return
        }
        startJob = scope.launch {
            val startupStartedAt = SystemClock.elapsedRealtime()
            AppLogger.info(TAG, "Starting proxy, subscription: $subscriptionId")
            // 带了订阅编号就必须能读到它的配置，读不到说明文件坏了或没落盘，属于错误。
            // 没带编号是「一条订阅都没有」，写一份内置配置照常启动，流量直连。
            if (subscriptionId == null) {
                ConfigGenerator.writeFallbackConfig(this@StellibertyTunService)
            } else if (!ProfileFileOps.hasValidConfig(this@StellibertyTunService, subscriptionId)) {
                AppLogger.error(TAG, "No valid subscription config (id=$subscriptionId), aborting start")
                ProxyServiceBridge.updateState(
                    ProxyServiceStatus(
                        ProxyState.Error,
                        errorMessage = getString(R.string.error_no_active_profile),
                        tunMode = TunMode.Vpn,
                    )
                )
                stopSelf()
                return@launch
            }
            ProxyServiceBridge.updateState(ProxyServiceStatus(ProxyState.Starting, tunMode = TunMode.Vpn))

            if (runner.isRunning) {
                runner.stop()
            }

            val storage = PlatformStorage(this@StellibertyTunService)
            val hadRootPid = storage.getString(StorageKeys.ROOT_MIHOMO_PID, "").isNotEmpty()
            val hasRoot = storage.getString(StorageKeys.HAS_ROOT, "false") == "true"
            if (hadRootPid || hasRoot) {
                val residualTun = storage.getString(StorageKeys.ROOT_TUN_DEVICE, RuntimeOverrideBuilder.DEFAULT_TUN_DEVICE)
                if (!RootHelper.stopMihomo(residualTun)) {
                    ProxyServiceBridge.updateState(
                        ProxyServiceStatus(ProxyState.Error, errorMessage = getString(R.string.error_root_stop_failed), tunMode = TunMode.Vpn)
                    )
                    stopSelf()
                    return@launch
                }
                ProfileFileOps.cleanupAllRootRuntime(this@StellibertyTunService)
                storage.putString(StorageKeys.ROOT_MIHOMO_PID, "")
                storage.putString(StorageKeys.ROOT_MIHOMO_SECRET, "")
                storage.putString(StorageKeys.ROOT_ACTIVE_SUBSCRIPTION_ID, "")
            }

            val userOverride = overrideStore.load()
            val bypassPrivate = storage.getString(StorageKeys.VPN_BYPASS_PRIVATE_NETWORK, "true") == "true"
            val allowIpv6 = storage.getString(StorageKeys.VPN_ALLOW_IPV6, "false") == "true"
            val dnsHijacking = storage.getString(StorageKeys.VPN_DNS_HIJACKING, "true") == "true"
            val allowBypass = storage.getString(StorageKeys.VPN_ALLOW_BYPASS, "true") == "true"
            val systemProxy = storage.getString(StorageKeys.VPN_SYSTEM_PROXY, "true") == "true"
            val proxyMode = AppProxyMode.parse(storage.getString(StorageKeys.APP_PROXY_MODE, ""))
            val packages = storage.getStringSet(StorageKeys.APP_PROXY_PACKAGES, emptySet())
            val subMixedPort = subscriptionId?.let {
                ConfigGenerator.readSubscriptionMixedPort(this@StellibertyTunService, it)
            }
            // 系统代理指向 mixed-port，开启时内核必须监听它。
            val mixedPort = RuntimeOverrideBuilder.resolveMixedPort(userOverride, subMixedPort)
            AppLogger.info(
                TAG,
                "VPN options: ipv6=$allowIpv6, bypassPrivate=$bypassPrivate, dnsHijacking=$dnsHijacking, " +
                    "allowBypass=$allowBypass, systemProxy=$systemProxy, mixedPort=$mixedPort, " +
                    "appProxy=$proxyMode(${packages.size})",
            )

            val tunnel = try {
                val builder = Builder().apply {
                    addAddress(TUN_GATEWAY, TUN_SUBNET_PREFIX)
                    setMtu(RuntimeOverrideBuilder.VPN_TUN_MTU)
                    setSession("Stelliberty")
                    setBlocking(false)

                    if (bypassPrivate) {
                        resources.getStringArray(R.array.bypass_private_route).forEach { cidr ->
                            val parts = cidr.split("/")
                            addRoute(parts[0], parts[1].toInt())
                        }
                        addRoute(TUN_DNS, 32)
                    } else {
                        addRoute("0.0.0.0", 0)
                    }

                    if (allowIpv6) {
                        addAddress(RuntimeOverrideBuilder.TUN_GATEWAY6, RuntimeOverrideBuilder.TUN_SUBNET_PREFIX6)
                        if (bypassPrivate) {
                            resources.getStringArray(R.array.bypass_private_route6).forEach { cidr ->
                                val parts = cidr.split("/")
                                addRoute(parts[0], parts[1].toInt())
                            }
                            addRoute(TUN_DNS6, 128)
                        } else {
                            addRoute("::", 0)
                        }
                    }

                    if (dnsHijacking) {
                        addDnsServer(TUN_DNS)
                        if (allowIpv6) addDnsServer(TUN_DNS6)
                    }

                    if (allowBypass) {
                        allowBypass()
                    }

                    // 系统栈的本地监听需要 VPN 回程，只有出站套接字经 protect 绕过。
                    when (proxyMode) {
                        AppProxyMode.AllowSelected -> {
                            var hasAllowedApp = false
                            for (pkg in packages) {
                                if (pkg != packageName && runCatching { addAllowedApplication(pkg) }.isSuccess) {
                                    hasAllowedApp = true
                                }
                            }
                            if (hasAllowedApp) addAllowedApplication(packageName)
                        }

                        AppProxyMode.DenySelected -> packages.filter { it != packageName }.forEach { pkg ->
                            runCatching { addDisallowedApplication(pkg) }
                        }

                        AppProxyMode.AllowAll -> Unit
                    }

                    setMetered(false)

                    if (systemProxy && mixedPort != null) {
                        setHttpProxy(
                            android.net.ProxyInfo.buildDirectProxy(
                                "127.0.0.1",
                                mixedPort,
                                listOf(
                                    "localhost", "*.local", "127.*", "10.*", "172.16.*",
                                    "172.17.*", "172.18.*", "172.19.*", "172.20.*",
                                    "172.21.*", "172.22.*", "172.23.*", "172.24.*",
                                    "172.25.*", "172.26.*", "172.27.*", "172.28.*",
                                    "172.29.*", "172.30.*", "172.31.*", "192.168.*"
                                ),
                            )
                        )
                    }
                }
                synchronized(tunnelLock) {
                    ensureActive()
                    val protection = VpnSocketProtection.open(this@StellibertyTunService, scope, ::onProtectionFailure)
                    socketProtection = protection
                    builder.establish()?.let {
                        tunDescriptor = it
                        it to protection.path
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                closeTunnel()
                AppLogger.error(TAG, "Failed to establish VPN", e)
                ProxyServiceBridge.updateState(
                    ProxyServiceStatus(ProxyState.Error, errorMessage = getString(R.string.error_vpn_failed, e.message ?: ""))
                )
                stopSelf()
                return@launch
            }

            if (tunnel == null) {
                closeTunnel()
                AppLogger.error(TAG, "VPN establish returned null (permission denied?)")
                ProxyServiceBridge.updateState(
                    ProxyServiceStatus(ProxyState.Error, errorMessage = getString(R.string.error_vpn_denied))
                )
                stopSelf()
                return@launch
            }

            val (descriptor, protectSocket) = tunnel
            val fd = try {
                synchronized(tunnelLock) {
                    ensureActive()
                    val flags = Os.fcntlInt(descriptor.fileDescriptor, OsConstants.F_GETFD, 0)
                    Os.fcntlInt(descriptor.fileDescriptor, OsConstants.F_SETFD, flags and OsConstants.FD_CLOEXEC.inv())
                    descriptor.fd
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.error(TAG, "Failed to make TUN descriptor inheritable", e)
                closeTunnel()
                ProxyServiceBridge.updateState(
                    ProxyServiceStatus(
                        ProxyState.Error,
                        errorMessage = getString(R.string.error_fd_setup_failed, e.message ?: e.javaClass.simpleName),
                        tunMode = TunMode.Vpn,
                    )
                )
                stopSelf()
                return@launch
            }

            AppLogger.info(TAG, "VPN established, fd=$fd")
            val secret = ConfigGenerator.resolveSecret(this@StellibertyTunService, userOverride, subscriptionId)
            val extCtl = userOverride.resolveExternalController()
            val overrideFile = RuntimeOverrideBuilder.buildAndWriteForRun(
                context = this@StellibertyTunService,
                userOverride = userOverride,
                tunFd = fd,
                tunMode = TunMode.Vpn,
                subscriptionMixedPort = subMixedPort,
                vpnAllowIpv6 = allowIpv6,
            )

            val subscription = subscriptionId?.let(subscriptionStore::findImported)
            val success = runner.start(
                subscriptionId = subscriptionId,
                useRoot = false,
                overrideJsonPath = overrideFile.absolutePath,
                secret = secret,
                externalController = extCtl,
                ageSecretKey = subscription?.ageSecretKey.orEmpty(),
                transformPath = transformWriter.writeRuntime(subscription),
                vpnProtectSocket = protectSocket,
            )
            ensureActive()
            if (!success) {
                val errorMsg = runner.errorMessage.ifBlank { getString(R.string.error_start_failed) }
                AppLogger.error(TAG, "Failed to start mihomo: $errorMsg")
                ProxyServiceBridge.updateState(
                    ProxyServiceStatus(ProxyState.Error, errorMessage = errorMsg)
                )
                closeTunnel()
                stopSelf()
                return@launch
            }

            ProxyServiceBridge.updateState(
                ProxyServiceStatus(
                    ProxyState.Running,
                    secret = runner.secret,
                    externalController = extCtl,
                    tunMode = TunMode.Vpn,
                    startTime = Clock.System.now().toEpochMilliseconds(),
                    mihomoPid = runner.pid
                )
            )

            dynamicNotification.start(storage)
            PlatformStorage(this@StellibertyTunService).putString(StorageKeys.SERVICE_WAS_RUNNING, "true")
            AppLogger.info(TAG, "Proxy running, fd=$fd startup=${SystemClock.elapsedRealtime() - startupStartedAt}ms")

            val monitorWorkDir = if (subscriptionId != null) {
                ProfileFileOps.getSubscriptionDir(this@StellibertyTunService, subscriptionId)
            } else {
                ConfigGenerator.getWorkDir(this@StellibertyTunService)
            }
            startProcessMonitor(monitorWorkDir)
        }
    }

    @SuppressLint("StringFormatInvalid")
    private fun startProcessMonitor(workDir: File) {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            delay(10_000)
            while (runner.isRunning) {
                delay(5_000)
            }
            val logContent = File(workDir, "mihomo.log").readLastLines(DEATH_LOG_LINES)
            ensureActive()
            val errorMsg = if (logContent.isNotBlank()) {
                getString(R.string.error_mihomo_start_failed, logContent)
            } else {
                getString(R.string.error_mihomo_exited)
            }
            AppLogger.error(TAG, "mihomo process died unexpectedly: $errorMsg")
            ProxyServiceBridge.updateState(ProxyServiceStatus(ProxyState.Error, errorMessage = errorMsg))
            closeTunnel()
            PlatformStorage(this@StellibertyTunService).putString(StorageKeys.SERVICE_WAS_RUNNING, "false")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun restartProxy(subscriptionId: String?) {
        if (stopJob?.isActive == true) return
        restartJob?.cancel()
        AppLogger.info(TAG, "Restarting proxy...")
        ProxyServiceBridge.updateState(ProxyServiceStatus(ProxyState.Stopping, tunMode = TunMode.Vpn))
        dynamicNotification.stop()
        restartJob = scope.launch {
            cleanupMutex.withLock {
                startJob?.cancelAndJoin()
                monitorJob?.cancelAndJoin()
                runner.stop()
                closeTunnel()
                withContext(Dispatchers.Main) {
                    startProxy(subscriptionId)
                }
            }
        }
    }

    private fun reloadProxy(subscriptionId: String?) {
        scope.launch {
            cleanupMutex.withLock {
                if (ProxyServiceBridge.state.value.state != ProxyState.Running ||
                    runner.activeSubscriptionId != subscriptionId
                ) return@withLock
                try {
                    ProfileProcessor.withProcessLock {
                        if (ProxyServiceBridge.state.value.state != ProxyState.Running ||
                            subscriptionStore.currentId() != subscriptionId
                        ) return@withProcessLock
                        transformWriter.writeRuntime(subscriptionStore.current())
                        withContext(NonCancellable) { runner.reload() }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.error(TAG, "Failed to reload proxy configuration", e)
                    OperationFeedback.show(R.string.operation_reload_failed)
                }
            }
        }
    }

    private fun stopProxy() {
        restartJob?.cancel()
        if (stopJob?.isActive == true) return
        PlatformStorage(this).putString(StorageKeys.SERVICE_WAS_RUNNING, "false")
        AppLogger.info(TAG, "Stopping proxy...")
        ProxyServiceBridge.updateState(ProxyServiceStatus(ProxyState.Stopping, tunMode = TunMode.Vpn))
        dynamicNotification.stop()
        stopJob = scope.launch {
            cleanupMutex.withLock {
                startJob?.cancelAndJoin()
                monitorJob?.cancelAndJoin()
                runner.stop()
                closeTunnel()
                ProxyServiceBridge.markStopped(TunMode.Vpn)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun onProtectionFailure(error: IOException) {
        AppLogger.error(TAG, "VPN socket protection is unavailable", error)
        ProxyServiceBridge.updateState(
            ProxyServiceStatus(
                ProxyState.Error,
                errorMessage = getString(R.string.error_vpn_failed, error.message ?: error.javaClass.simpleName),
                tunMode = TunMode.Vpn,
            )
        )
        stopSelf()
    }

    private fun closeTunnel() = synchronized(tunnelLock) {
        runCatching { tunDescriptor?.close() }
            .onFailure { AppLogger.warn(TAG, "Failed to close TUN descriptor", it) }
        tunDescriptor = null
        runCatching { socketProtection?.close() }
            .onFailure { AppLogger.warn(TAG, "Failed to close VPN socket protection", it) }
        socketProtection = null
    }

    override fun onDestroy() {
        startJob?.cancel()
        monitorJob?.cancel()
        dynamicNotification.stop()
        runner.stop()
        closeTunnel()
        PlatformStorage(this).putString(StorageKeys.SERVICE_WAS_RUNNING, "false")
        ProxyServiceBridge.markStoppedUnlessError(TunMode.Vpn)
        scope.cancel()
        AppLogger.info(TAG, "StellibertyTunService destroyed")
        super.onDestroy()
    }

    override fun onRevoke() {
        AppLogger.info(TAG, "VPN revoked by system")
        stopProxy()
    }

    companion object {
        private const val TAG = "StellibertyTunService"

        private const val DEATH_LOG_LINES = 10
        const val ACTION_START = "com.stelliberty.android.START"
        const val ACTION_STOP = "com.stelliberty.android.STOP"
        const val ACTION_RESTART = "com.stelliberty.android.RESTART"
        const val ACTION_RELOAD = "com.stelliberty.android.RELOAD"

        private const val TUN_SUBNET_PREFIX = 30
        private const val TUN_GATEWAY = "198.18.0.1"
        private const val TUN_DNS = "198.18.0.2"
        private const val TUN_DNS6 = "fdfe:dcba:9876::2"
    }
}
