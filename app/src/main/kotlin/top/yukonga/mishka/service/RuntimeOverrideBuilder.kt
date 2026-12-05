package top.yukonga.mishka.service

import top.yukonga.mishka.domain.model.ConfigurationOverride
import top.yukonga.mishka.domain.model.resolveSecretOrNull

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
        runtimeMode: String,
    ): ConfigurationOverride {
        val wifiRuntimeMode = runtimeMode
            .takeIf { it == "rule" || it == "global" || it == "direct" }
        return userOverride.copy(
            externalController = null,
            secret = userOverride.resolveSecretOrNull(),
            mode = wifiRuntimeMode ?: userOverride.mode,
        )
    }

    internal fun tunConfig(stack: String?, ipv6: Boolean, hijack: Boolean): ConfigGenerator.TunConfig =
        ConfigGenerator.TunConfig(
            gateway = buildString {
                append("$VPN_GATEWAY/$VPN_PREFIX")
                if (ipv6) append(",$VPN_GATEWAY6/$VPN_PREFIX6")
            },
            stack = stack ?: "mips",
            dnsHijack = buildList {
                add(if (hijack) "0.0.0.0:53" else "$VPN_DNS:53")
                if (ipv6 && !hijack) add("[$VPN_DNS6]:53")
            },
            mtu = VPN_TUN_MTU,
        )
}
