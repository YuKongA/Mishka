package top.yukonga.mishka.service

import android.net.InetAddresses
import top.yukonga.mishka.domain.model.ConfigurationOverride
import top.yukonga.mishka.domain.model.resolveSecretOrNull
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.StorageKeys
import java.io.File
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.file.Files

object RuntimeOverrideBuilder {

    internal const val VPN_TUN_MTU = 9000
    internal const val VPN_GATEWAY = "172.19.0.1"
    internal const val VPN_GATEWAY6 = "fdfe:dcba:9876::1"
    internal const val VPN_PREFIX = 30
    internal const val VPN_PREFIX6 = 126
    internal const val VPN_DNS = "172.19.0.2"
    internal const val VPN_DNS6 = "fdfe:dcba:9876::2"

    private val routeSeparator = Regex("[,;\\s]+")

    internal fun tailscaleConfig(
        storage: PlatformStorage,
        workRoot: File,
        ipv6: Boolean,
    ): ConfigGenerator.TailscaleSessionConfig? {
        if (storage.getString(StorageKeys.TAILSCALE_FEATURE_ENABLED, "false") != "true" ||
            storage.getString(StorageKeys.TAILSCALE_ENABLED, "false") != "true"
        ) return null
        val stateDir = TailscaleIdentity.directory(workRoot)
        require(!Files.isSymbolicLink(stateDir.toPath())) { "Unsafe Tailscale state directory" }
        Files.createDirectories(stateDir.toPath())
        val acceptRoutes = storage.getString(StorageKeys.TAILSCALE_ACCEPT_ROUTES, "true") == "true"
        val routes = buildSet {
            add("100.64.0.0/10")
            if (ipv6) add("fd7a:115c:a1e0::/48")
            if (acceptRoutes) {
                val configured = parseTailscaleRoutes(storage.getString(StorageKeys.TAILSCALE_ROUTES, "")).orEmpty()
                configured.filterTo(this) { ipv6 || ':' !in it }
            }
        }
        return ConfigGenerator.TailscaleSessionConfig(
            hostname = storage.getString(StorageKeys.TAILSCALE_HOSTNAME, "").trim(),
            authKey = storage.getString(StorageKeys.TAILSCALE_AUTH_KEY, "").trim(),
            controlUrl = storage.getString(StorageKeys.TAILSCALE_CONTROL_URL, "").trim(),
            stateDir = stateDir.absolutePath,
            acceptRoutes = acceptRoutes,
            exitNode = storage.getString(StorageKeys.TAILSCALE_EXIT_NODE, "").trim(),
            exitNodeAllowLanAccess = storage.getString(StorageKeys.TAILSCALE_EXIT_NODE_ALLOW_LAN, "false") == "true",
            udp = storage.getString(StorageKeys.TAILSCALE_UDP, "true") == "true",
            routes = routes.toList(),
            magicDnsSuffix = storage.getString(StorageKeys.TAILSCALE_MAGIC_DNS_SUFFIX, "ts.net").trim(),
        )
    }

    internal fun parseTailscaleRoutes(value: String): List<String>? {
        if (value.isBlank()) return emptyList()
        return value.trim().split(routeSeparator).map { cidr ->
            val host = cidr.substringBefore('/')
            val prefix = cidr.substringAfter('/', "").toIntOrNull() ?: return null
            if ('%' in host) return null
            val address = try {
                InetAddresses.parseNumericAddress(host)
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (address is Inet6Address) {
                if (prefix !in 1..128) return null
            } else if (':' in host || prefix !in 1..32) return null
            // Builder.addRoute 拒绝主机位非零的前缀。
            val bytes = address.address
            for (i in prefix / 8 until bytes.size) {
                val networkBits = (prefix - i * 8).coerceAtLeast(0)
                bytes[i] = (bytes[i].toInt() and (0xff shl (8 - networkBits))).toByte()
            }
            "${InetAddress.getByAddress(bytes).hostAddress}/$prefix"
        }.distinct()
    }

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

    internal const val DEFAULT_TUN_STACK = "mips"

    internal fun tunConfig(stack: String?, ipv6: Boolean, hijack: Boolean): ConfigGenerator.TunConfig =
        ConfigGenerator.TunConfig(
            gateway = buildString {
                append("$VPN_GATEWAY/$VPN_PREFIX")
                if (ipv6) append(",$VPN_GATEWAY6/$VPN_PREFIX6")
            },
            stack = stack ?: DEFAULT_TUN_STACK,
            dnsHijack = buildList {
                add(if (hijack) "0.0.0.0:53" else "$VPN_DNS:53")
                if (ipv6 && !hijack) add("[$VPN_DNS6]:53")
            },
            mtu = VPN_TUN_MTU,
        )
}
