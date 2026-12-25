package top.yukonga.mishka.service

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.VpnService
import android.system.OsConstants
import androidx.annotation.Keep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import top.yukonga.mishka.platform.ProxyServiceBridge
import top.yukonga.mishka.platform.StartupProgress
import top.yukonga.mishka.platform.StartupStage
import top.yukonga.mishka.platform.TailscalePhase
import top.yukonga.mishka.platform.TailscaleRuntime
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicLong

private const val TAILSCALE_DEVICE_SNAPSHOT = 5
private const val TAILSCALE_EXIT_STATUS = 6

internal fun resolveUidPackageName(uid: Int, packageInfos: Collection<PackageInfo>): String {
    val groups = packageInfos
        .asSequence()
        .filter { it.applicationInfo?.uid == uid && it.packageName.isNotBlank() }
        .groupBy { info ->
            info.sharedUserId?.takeIf { it.isNotBlank() } ?: info.packageName
        }

    if (groups.size != 1) return ""

    val group = groups.entries.single()
    return if (group.value.size == 1) {
        group.value.single().packageName
    } else {
        group.key
    }
}

/** Called synchronously from the native session, including on Go worker threads. */
@Keep
class VpnCallbacks(private val vpn: VpnService) {
    private val connectivity = requireNotNull(vpn.getSystemService(ConnectivityManager::class.java))

    fun reportStartup(stage: Int, detail: ByteArray?, current: Int, total: Int) {
        val phase = StartupStage.entries[stage]
        ProxyServiceBridge.updateStartupProgress(StartupProgress(phase, detail?.decodeToString().orEmpty(), current, total))
    }

    fun reportTailscale(phase: Int, detail: ByteArray?) {
        when (phase) {
            TAILSCALE_DEVICE_SNAPSHOT -> {
                TailscaleRuntime.updateDevices(detail)
                return
            }
            TAILSCALE_EXIT_STATUS -> {
                detail?.let(TailscaleRuntime::updateExit)
                return
            }
        }
        val status = TailscalePhase.entries.getOrNull(phase) ?: return
        val loginUrl = if (status == TailscalePhase.NeedsLogin) detail?.decodeToString().orEmpty() else ""
        TailscaleRuntime.update(status, loginUrl)
    }

    fun protectSocket(fd: Int): Boolean = try {
        vpn.protect(fd)
    } catch (_: SecurityException) {
        false
    }

    fun ownerUid(protocol: Int, source: String, target: String): Int {
        if (protocol != OsConstants.IPPROTO_TCP && protocol != OsConstants.IPPROTO_UDP) return -1
        val local = parseEndpoint(source) ?: return -1
        val remote = parseEndpoint(target) ?: return -1
        return try {
            connectivity.getConnectionOwnerUid(protocol, local, remote)
        } catch (_: SecurityException) {
            -1
        } catch (_: IllegalArgumentException) {
            -1
        }
    }

    fun packageForUid(uid: Int): String {
        if (uid < 0) return ""

        val packageNames = try {
            vpn.packageManager.getPackagesForUid(uid).orEmpty()
        } catch (_: SecurityException) {
            return ""
        }

        val packageInfos = packageNames
            .asSequence()
            .distinct()
            .mapNotNull { packageName ->
                try {
                    vpn.packageManager.getPackageInfo(packageName, 0)
                } catch (_: PackageManager.NameNotFoundException) {
                    null
                } catch (_: SecurityException) {
                    null
                }
            }
            .toList()

        return resolveUidPackageName(uid, packageInfos)
    }

    private fun parseEndpoint(value: String): InetSocketAddress? {
        val bracketed = value.startsWith('[')
        val separator = if (bracketed) {
            value.indexOf("]:").takeIf { it >= 0 }?.plus(1) ?: -1
        } else value.indexOf(':')
        if (separator <= 0 || separator >= value.lastIndex) return null
        val host = if (bracketed) value.substring(1, separator - 1) else value.substring(0, separator)
        val portText = value.substring(separator + 1)
        if (portText.any { it !in '0'..'9' }) return null
        val port = portText.toIntOrNull()?.takeIf { it in 0..65535 } ?: return null
        val zone = host.substringAfter('%', "")
        if (zone.any { it !in '0'..'9' }) return null
        val scopeId = if ('%' in host) zone.toIntOrNull()?.takeIf { it >= 0 } ?: return null else 0
        val address = try {
            InetAddresses.parseNumericAddress(host.substringBefore('%'))
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (!bracketed && address is Inet6Address) return null
        if ('%' in host && address !is Inet6Address) return null
        val scoped = if (address is Inet6Address && scopeId != 0) {
            Inet6Address.getByAddress(null, address.address, scopeId)
        } else address
        return InetSocketAddress(scoped, port)
    }
}

@Keep
object EmbeddedVpnNative {
    init {
        System.loadLibrary("mihomo")
        System.loadLibrary("mishka_jni")
    }

    external fun prepare(): Boolean

    /** JNI duplicates both borrowed descriptors before transferring ownership to the core. */
    external fun start(config: String, tunFd: Int, httpFd: Int, platform: VpnCallbacks): String
    external fun stop()

    private const val PROBE_STALE = -2L
    private val probeTokens = AtomicLong()
    private val probeMutex = Mutex()

    internal suspend fun probeTailscaleDevice(id: String, address: String, isCurrent: () -> Boolean): Long? =
        // 直到 JNI 返回且取消协程收尾才释放预约，重新打开弹窗时不会与上一轮拨测冲突。
        probeMutex.withLock {
            coroutineScope {
                ensureActive()
                if (!isCurrent()) throw CancellationException("Tailscale device changed")
                val token = probeTokens.incrementAndGet()
                if (!prepareTailscaleProbe(token)) throw CancellationException("Tailscale probe unavailable")
                // 协程取消时 JNI 仍可能在等应答，须从另一条协程取消 Go 上下文。
                val canceller = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelTailscaleProbe(token)
                    }
                }
                try {
                    val elapsed = withContext(Dispatchers.IO) {
                        runTailscaleProbe(token, id.encodeToByteArray(), address.encodeToByteArray())
                    }
                    if (elapsed == PROBE_STALE) throw CancellationException("Tailscale device changed")
                    elapsed.takeIf { it >= 0 }
                } finally {
                    canceller.cancel()
                }
            }
        }

    private external fun prepareTailscaleProbe(token: Long): Boolean
    private external fun runTailscaleProbe(token: Long, id: ByteArray, address: ByteArray): Long
    private external fun cancelTailscaleProbe(token: Long)

    external fun createHttpListener(): Int
    external fun httpListenerAddress(fd: Int): String?
    external fun httpListenerPort(fd: Int): Int
}
