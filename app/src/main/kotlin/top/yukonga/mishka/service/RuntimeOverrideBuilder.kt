package top.yukonga.mishka.service

import top.yukonga.mishka.domain.model.ConfigurationOverride
import top.yukonga.mishka.domain.model.ProfileOverride
import top.yukonga.mishka.domain.model.TunOverride

object RuntimeOverrideBuilder {

    internal const val VPN_TUN_MTU = 9000
    internal const val VPN_GATEWAY = "172.19.0.1"
    internal const val VPN_GATEWAY6 = "fdfe:dcba:9876::1"
    internal const val VPN_PREFIX = 30
    internal const val VPN_PREFIX6 = 126
    internal const val VPN_DNS = "172.19.0.2"
    internal const val VPN_DNS6 = "fdfe:dcba:9876::2"

    internal fun build(
        userOverride: ConfigurationOverride,
        ipv6: Boolean,
        hijack: Boolean,
        runtimeMode: String,
    ): ConfigurationOverride {
        val wifiRuntimeMode = runtimeMode
            .takeIf { it == "rule" || it == "global" || it == "direct" }
        return userOverride.copy(
            externalController = null,
            secret = userOverride.secret?.trim()?.takeIf(String::isNotEmpty),
            mode = wifiRuntimeMode ?: userOverride.mode,
            tun = TunOverride(
                stack = userOverride.tun?.stack,
                autoRoute = false,
                autoDetectInterface = false,
                inet6Address = if (ipv6) listOf("$VPN_GATEWAY6/$VPN_PREFIX6") else emptyList(),
                dnsHijack = buildList {
                    add(if (hijack) "0.0.0.0:53" else "$VPN_DNS:53")
                    if (ipv6) add(if (hijack) "[::]:53" else "[$VPN_DNS6]:53")
                },
                mtu = VPN_TUN_MTU,
            ),
            profile = ProfileOverride(storeSelected = false, storeFakeIp = true),
        )
    }
}
