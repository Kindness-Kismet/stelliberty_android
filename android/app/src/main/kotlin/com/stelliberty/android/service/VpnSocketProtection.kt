package com.stelliberty.android.service

import android.net.ConnectivityManager
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import com.stelliberty.android.data.bridge.StellibertyCoreBridge
import com.stelliberty.android.util.AppLogger
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class VpnSocketProtection private constructor(
    private val service: VpnService,
    private val socketFile: File,
    private val endpoint: LocalSocket,
    private val server: LocalServerSocket,
    private val upstream: VpnUpstreamBinding,
) : Closeable {
    val path: String get() = socketFile.absolutePath

    @Volatile
    private var closed = false

    private fun serve(scope: CoroutineScope, onFailure: (IOException) -> Unit) {
        scope.launch {
            while (isActive && !closed) {
                val socket = try {
                    server.accept()
                } catch (e: IOException) {
                    if (!closed) onFailure(e)
                    return@launch
                }
                try {
                    socket.use(::protectSocket)
                } catch (e: IOException) {
                    if (!closed) AppLogger.warn(TAG, "VPN socket protection request failed", e)
                }
            }
        }
    }

    private fun protectSocket(socket: LocalSocket) {
        if (socket.peerCredentials.uid != Process.myUid()) return
        socket.soTimeout = REQUEST_TIMEOUT_MS
        val request = socket.inputStream.read()
        val descriptors = socket.ancillaryFileDescriptors.orEmpty()
        try {
            val accepted = request == PROTECT && descriptors.size == 1 &&
                ParcelFileDescriptor.dup(descriptors.single()).use { service.protect(it.fd) }
            socket.outputStream.write(if (accepted) PROTECT else 0)
        } finally {
            descriptors.forEach { Os.close(it) }
        }
    }

    override fun close() {
        closed = true
        StellibertyCoreBridge.setVpnProtectSocket(null)
        try {
            endpoint.close()
        } finally {
            socketFile.delete()
            upstream.close()
        }
    }

    companion object {
        private const val TAG = "VpnSocketProtection"
        private const val PROTECT = 1
        private const val REQUEST_TIMEOUT_MS = 3_000

        fun open(
            service: VpnService,
            scope: CoroutineScope,
            onFailure: (IOException) -> Unit,
        ): VpnSocketProtection {
            val socketFile = File(service.cacheDir, "vpn-protect.sock")
            socketFile.delete()
            val endpoint = LocalSocket()
            try {
                endpoint.bind(LocalSocketAddress(socketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                val server = LocalServerSocket(endpoint.fileDescriptor)
                val manager = checkNotNull(service.getSystemService(ConnectivityManager::class.java))
                val upstream = VpnUpstreamBinding(manager)
                return VpnSocketProtection(service, socketFile, endpoint, server, upstream).also {
                    StellibertyCoreBridge.setVpnProtectSocket(it.path)
                    it.serve(scope, onFailure)
                }
            } catch (e: Exception) {
                endpoint.close()
                socketFile.delete()
                throw e
            }
        }
    }
}

// JVM 的默认 DNS 与系统代理跟随物理网络；Go 的出站描述符单独经 protect 标记。
private class VpnUpstreamBinding(private val manager: ConnectivityManager) : Closeable {
    private val previous = manager.boundNetworkForProcess
    private var closed = false
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = bind(network)
    }

    init {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        synchronized(this) {
            manager.registerBestMatchingNetworkCallback(request, callback, Handler(Looper.getMainLooper()))
            manager.activeNetwork?.takeIf {
                manager.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true
            }?.let(::bind)
        }
    }

    @Synchronized
    private fun bind(network: Network) {
        if (!closed && !manager.bindProcessToNetwork(network)) {
            AppLogger.warn("VpnSocketProtection", "Physical network is no longer available")
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        try {
            manager.unregisterNetworkCallback(callback)
        } finally {
            if (!manager.bindProcessToNetwork(previous)) manager.bindProcessToNetwork(null)
        }
    }
}
