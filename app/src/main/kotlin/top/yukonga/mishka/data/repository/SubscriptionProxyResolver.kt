package top.yukonga.mishka.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import top.yukonga.mishka.data.api.MihomoConnectionManager
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProxyServiceBridge
import top.yukonga.mishka.platform.ProxyState
import top.yukonga.mishka.platform.StorageKeys
import java.io.File

/** 订阅校验使用 VPN 内核的内部出站；测速和图标仍使用 HTTP 入口。 */
class SubscriptionProxyResolver(
    private val storage: PlatformStorage,
    private val connections: MihomoConnectionManager,
) {
    // null 表示直连；空字符串表示请求走代理但通道未就绪，只有拨号时才报错。
    internal fun prepareProfileEgress(stage: File): String? {
        if (storage.getString(StorageKeys.SUBSCRIPTION_UPDATE_VIA_PROXY, "true") != "true") return null
        val status = ProxyServiceBridge.state.value
        if (status.state != ProxyState.Running) return null
        val egress = status.profileEgress ?: return ""
        if (status.profileTrustCertificates.isNotEmpty()) {
            File(stage, ".mishka/trust.json").writeText(Json.encodeToString(status.profileTrustCertificates))
        }
        return egress
    }

    suspend fun resolveMixedPort(): String? {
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
