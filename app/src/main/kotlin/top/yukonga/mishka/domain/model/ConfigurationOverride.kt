package top.yukonga.mishka.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.net.UnknownHostException

/**
 * 用户覆写按 mihomo RawConfig 的 JSON 字段命名；会话启动时再叠加 VPN 平台约束。
 *
 * 序列化时 null 字段不应输出，mihomo decode 跳过未提及字段即保留 RawConfig 原值。
 *
 * 全树只读：[OverrideJsonStore] 把同一个实例作为 StateFlow 的值发布出去，就地改字段会让
 * StateFlow 的相等去重把这次更新静默吞掉。修改一律经 `copy()`。
 */
@Serializable
data class ConfigurationOverride(
    @SerialName("port") val httpPort: Int? = null,
    @SerialName("socks-port") val socksPort: Int? = null,
    @SerialName("mixed-port") val mixedPort: Int? = null,
    @SerialName("allow-lan") val allowLan: Boolean? = null,
    @SerialName("ipv6") val ipv6: Boolean? = null,
    @SerialName("bind-address") val bindAddress: String? = null,
    @SerialName("log-level") val logLevel: String? = null,
    @SerialName("mode") val mode: String? = null,
    @SerialName("external-controller") val externalController: String? = null,
    @SerialName("secret") val secret: String? = null,
    @SerialName("unified-delay") val unifiedDelay: Boolean? = null,
    @SerialName("geodata-mode") val geodataMode: Boolean? = null,
    @SerialName("tcp-concurrent") val tcpConcurrent: Boolean? = null,
    @SerialName("find-process-mode") val findProcessMode: String? = null,
    @SerialName("dns") val dns: DnsOverride? = null,
    @SerialName("sniffer") val sniffer: SnifferOverride? = null,
    @SerialName("tun") val tun: TunOverride? = null,
    @SerialName("profile") val profile: ProfileOverride? = null,
)

@Serializable
data class DnsOverride(
    @SerialName("enable") val enable: Boolean? = null,
    @SerialName("ipv6") val ipv6: Boolean? = null,
    @SerialName("prefer-h3") val preferH3: Boolean? = null,
    @SerialName("use-hosts") val useHosts: Boolean? = null,
    @SerialName("enhanced-mode") val enhancedMode: String? = null,
    @SerialName("nameserver") val nameserver: List<String>? = null,
    @SerialName("fallback") val fallback: List<String>? = null,
    @SerialName("default-nameserver") val defaultNameserver: List<String>? = null,
    @SerialName("fake-ip-filter") val fakeIpFilter: List<String>? = null,
)

@Serializable
data class SnifferOverride(
    @SerialName("enable") val enable: Boolean? = null,
    @SerialName("force-dns-mapping") val forceDnsMapping: Boolean? = null,
    @SerialName("parse-pure-ip") val parsePureIp: Boolean? = null,
    @SerialName("override-destination") val overrideDestination: Boolean? = null,
    @SerialName("force-domain") val forceDomain: List<String>? = null,
    @SerialName("skip-domain") val skipDomain: List<String>? = null,
)

@Serializable
data class TunOverride(
    @SerialName("stack") val stack: String? = null,
    @SerialName("auto-route") val autoRoute: Boolean? = null,
    @SerialName("auto-detect-interface") val autoDetectInterface: Boolean? = null,
    @SerialName("inet6-address") val inet6Address: List<String>? = null,
    @SerialName("dns-hijack") val dnsHijack: List<String>? = null,
    @SerialName("mtu") val mtu: Int? = null,
)

@Serializable
data class ProfileOverride(
    @SerialName("store-selected") val storeSelected: Boolean? = null,
    @SerialName("store-fake-ip") val storeFakeIp: Boolean? = null,
)

internal const val DEFAULT_CONTROLLER = "127.0.0.1:9090"

internal fun parseLoopbackController(value: String): String? {
    val address = value.trim()
    val uri = try {
        URI("//$address").parseServerAuthority()
    } catch (_: URISyntaxException) {
        return null
    }
    if (uri.rawAuthority != address || uri.rawUserInfo != null || uri.port !in 1..65535 ||
        address.substringAfterLast(':').any { it !in '0'..'9' }
    ) return null

    val host = uri.host ?: return null
    val numeric = when {
        host.equals("localhost", ignoreCase = true) -> "127.0.0.1"
        host.startsWith("127.") -> {
            val octets = host.split('.')
            if (octets.size != 4 || octets.any { octet ->
                    val n = octet.toIntOrNull()
                    n == null || n !in 0..255 || n.toString() != octet
                }) return null
            host
        }
        host.startsWith('[') && '%' !in host -> {
            // URI 已验证方括号内是 IPv6 字面量；不能对订阅或用户提供的主机名做 DNS 查询。
            val ip = try {
                InetAddress.getByName(host)
            } catch (_: UnknownHostException) {
                return null
            }
            if (!ip.isLoopbackAddress) return null
            if (ip is Inet6Address) "[::1]" else ip.hostAddress ?: return null
        }
        else -> return null
    }
    return "$numeric:${uri.port}"
}

fun ConfigurationOverride.resolveExternalController(): String =
    externalController?.let(::parseLoopbackController) ?: DEFAULT_CONTROLLER

/**
 * 解析用户的 secret：trim、空字符串视为未设置（让调用方 fallback 到 random 生成值）。
 */
fun ConfigurationOverride.resolveSecretOrNull(): String? =
    secret?.trim()?.takeIf { it.isNotEmpty() }
