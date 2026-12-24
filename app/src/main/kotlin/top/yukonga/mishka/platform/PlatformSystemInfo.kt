package top.yukonga.mishka.platform

import android.os.Debug
import android.os.Process
import android.os.SystemClock
import top.yukonga.mishka.service.RuntimeOverrideBuilder
import java.net.NetworkInterface

enum class NetworkAddressType { Unknown, Tun, Tailscale }

data class NetworkInfoData(
    val localIp: String = "--",
    val interfaceName: String = "--",
    val addressType: NetworkAddressType = NetworkAddressType.Unknown,
)

class PlatformSystemInfo {
    private var previousCpuTime = 0L
    private var previousElapsed = -1L

    fun getNetworkInfo(): NetworkInfoData {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return NetworkInfoData()
            for (networkInterface in interfaces) {
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                for (address in networkInterface.inetAddresses) {
                    if (address.hostAddress == RuntimeOverrideBuilder.VPN_GATEWAY) {
                        return NetworkInfoData(RuntimeOverrideBuilder.VPN_GATEWAY, networkInterface.name, NetworkAddressType.Tun)
                    }
                }
            }
        } catch (_: java.net.SocketException) {
            // 接口可能已在枚举途中断开。
        }
        return NetworkInfoData()
    }

    /** 应用主进程在采样间隔内占用的单核百分比。首个样本没有比较基准。 */
    @Synchronized
    fun getCpuUsage(): Float {
        val cpu = Process.getElapsedCpuTime()
        val now = SystemClock.elapsedRealtime()
        val usage = if (previousElapsed >= 0L && now > previousElapsed) {
            (cpu - previousCpuTime) * 100f / (now - previousElapsed)
        } else -1f
        previousCpuTime = cpu
        previousElapsed = now
        return usage
    }

    /** 应用主进程的 PSS，包含原生核心和与其他进程按比例分摊的共享页。 */
    fun getMemoryUsageBytes(): Long = Debug.getPss() * 1024L
}
