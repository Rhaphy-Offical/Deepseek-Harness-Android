package ai.deepseek.dsh.android.host.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket

@RequiresApi(Build.VERSION_CODES.R)
class AdbMdns(
    context: Context, private val serviceType: String,
    private val observer: (Int) -> Unit
) {

    private var registered = false
    private var discoveryRequested = false
    private var running = false
    private var serviceName: String? = null
    /** 每次 start/stop 递增；迟到的 NsdManager 回调必须被丢弃，否则会踩掉新一轮状态。 */
    private var generation = 0
    private var listener = DiscoveryListener(this, generation)
    private val nsdManager: NsdManager = context.getSystemService(NsdManager::class.java)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun isCurrent(gen: Int): Boolean = running && gen == generation

    @Synchronized
    fun start() {
        if (running) return
        running = true
        if (!discoveryRequested) {
            val gen = ++generation
            listener = DiscoveryListener(this, gen)
            discoveryRequested = true
            nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        generation++
        serviceName = null
        // 即使 onDiscoveryStarted 尚未回调，也要停止已请求的发现，避免监听泄漏。
        if (discoveryRequested) {
            try {
                nsdManager.stopServiceDiscovery(listener)
                discoveryRequested = false
            } catch (e: Exception) {
                // 停止失败时保留标志：下一次 start() 不能重复 discoverServices 造成二次监听。
                Log.w(TAG, "stopServiceDiscovery failed: ${e.message}")
            }
        }
        registered = false
    }

    private fun onDiscoveryStart(gen: Int) {
        if (isCurrent(gen)) registered = true
    }

    private fun onDiscoveryStop(gen: Int) {
        if (!isCurrent(gen)) return
        registered = false
        discoveryRequested = false
    }

    /** 发现启动失败：复位请求标志，让下一次 start() 可以重试。 */
    private fun onDiscoveryStartFailed(gen: Int) {
        if (!isCurrent(gen)) return
        registered = false
        discoveryRequested = false
        // 同时放开 running，否则调用方再次 start() 会被早退，永远无法重试。
        running = false
    }

    private fun onServiceFound(gen: Int, info: NsdServiceInfo) {
        if (!isCurrent(gen)) return
        resolveWithRetry(gen, info, 0)
    }

    /** resolve 失败重试入口；gen 不匹配或超过次数上限时静默放弃。 */
    internal fun retryResolve(gen: Int, info: NsdServiceInfo, attempt: Int) {
        if (attempt > MAX_RESOLVE_ATTEMPTS) {
            Log.w(TAG, "resolve failed after $attempt attempts: ${info.serviceName}")
            return
        }
        mainHandler.postDelayed({
            if (isCurrent(gen)) resolveWithRetry(gen, info, attempt)
        }, RESOLVE_RETRY_DELAY_MS * attempt)
    }

    private fun resolveWithRetry(gen: Int, info: NsdServiceInfo, attempt: Int) {
        if (!isCurrent(gen)) return
        nsdManager.resolveService(info, ResolveListener(this, gen, info, attempt))
    }

    private fun onServiceLost(gen: Int, info: NsdServiceInfo) {
        // stop() 后 NsdManager 仍可能投递迟到的 lost 回调，不再通知上层。
        if (isCurrent(gen) && info.serviceName == serviceName) observer(-1)
    }

    private fun onServiceResolved(gen: Int, resolvedService: NsdServiceInfo) {
        if (!isCurrent(gen)) return
        if (NetworkInterface.getNetworkInterfaces()
                .asSequence()
                .any { networkInterface ->
                    networkInterface.inetAddresses
                        .asSequence()
                        .any { resolvedService.host.hostAddress == it.hostAddress }
                }
            && isPortAvailable(resolvedService.port)
        ) {
            serviceName = resolvedService.serviceName
            observer(resolvedService.port)
        }
    }

    private fun isPortAvailable(port: Int) = try {
        ServerSocket().use {
            it.bind(InetSocketAddress("127.0.0.1", port), 1)
            false
        }
    } catch (e: IOException) {
        true
    }

    internal class DiscoveryListener(private val adbMdns: AdbMdns, private val gen: Int) : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) {
            Log.v(TAG, "onDiscoveryStarted: $serviceType")
            adbMdns.onDiscoveryStart(gen)
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.v(TAG, "onStartDiscoveryFailed: $serviceType, $errorCode")
            // 原实现不复位标志，导致之后 start() 永远不再重试发现。
            adbMdns.onDiscoveryStartFailed(gen)
        }

        override fun onDiscoveryStopped(serviceType: String) {
            Log.v(TAG, "onDiscoveryStopped: $serviceType")
            adbMdns.onDiscoveryStop(gen)
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.v(TAG, "onStopDiscoveryFailed: $serviceType, $errorCode")
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            Log.v(TAG, "onServiceFound: ${serviceInfo.serviceName}")
            adbMdns.onServiceFound(gen, serviceInfo)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            Log.v(TAG, "onServiceLost: ${serviceInfo.serviceName}")
            adbMdns.onServiceLost(gen, serviceInfo)
        }
    }

    internal class ResolveListener(
        private val adbMdns: AdbMdns,
        private val gen: Int,
        private val info: NsdServiceInfo,
        private val attempt: Int,
    ) : NsdManager.ResolveListener {
        override fun onResolveFailed(nsdServiceInfo: NsdServiceInfo, i: Int) {
            // NsdManager 的 resolve 高频失败（ALREADY_ACTIVE / 超时都很常见）；
            // 原实现直接放弃会导致「无线调试明明开着却连不上」。小幅延迟后重试。
            adbMdns.retryResolve(gen, info, attempt + 1)
        }

        override fun onServiceResolved(nsdServiceInfo: NsdServiceInfo) {
            adbMdns.onServiceResolved(gen, nsdServiceInfo)
        }
    }

    companion object {
        const val TLS_CONNECT = "_adb-tls-connect._tcp"
        const val TLS_PAIRING = "_adb-tls-pairing._tcp"
        const val TAG = "AdbMdns"
        /** resolve 失败的最大重试次数；NsdManager 在服务刚广播时常报 ALREADY_ACTIVE。 */
        private const val MAX_RESOLVE_ATTEMPTS = 4
        /** 重试基础延迟（毫秒），按尝试次数线性退避：200/400/600/800ms。 */
        private const val RESOLVE_RETRY_DELAY_MS = 200L
    }
}
