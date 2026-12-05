package top.yukonga.mishka.data.repository

import kotlinx.coroutines.CancellationException
import top.yukonga.mishka.data.api.MihomoConnectionManager
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProxyServiceBridge
import top.yukonga.mishka.platform.ProxyState
import top.yukonga.mishka.platform.StorageKeys

/**
 * 订阅下载代理 URL 解析器。
 *
 * 返回 `http://127.0.0.1:<mixed-port>` 或 null（不走代理）。
 * 走代理的前提：① 用户开关启用 ② mihomo 正在运行 ③ mixed-port 能解析出来。
 *
 * 从当前转发会话读取实际监听端口，不把尚未应用的用户设置当作运行状态。
 */
class SubscriptionProxyResolver(
    private val storage: PlatformStorage,
    private val connections: MihomoConnectionManager,
) {
    /**
     * @param requireUserToggle 是否受 [StorageKeys.SUBSCRIPTION_UPDATE_VIA_PROXY] 开关约束。
     * 订阅下载传 true；图标等通用资源下载传 false（只要代理运行就走本机代理）。
     */
    suspend fun resolve(requireUserToggle: Boolean = true): String? {
        if (requireUserToggle) {
            val enabled = storage.getString(StorageKeys.SUBSCRIPTION_UPDATE_VIA_PROXY, "true") == "true"
            if (!enabled) return null
        }
        val bridge = ProxyServiceBridge.state.value
        if (bridge.state != ProxyState.Running) return null

        val port = connections.repository.value?.getConfig()?.getOrElse {
            if (it is CancellationException) throw it
            return null
        }?.mixedPort ?: return null
        if (port !in 1..65535) return null
        return "http://127.0.0.1:$port"
    }
}
