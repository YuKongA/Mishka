package top.yukonga.mishka.service

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import top.yukonga.mishka.domain.model.ConfigurationOverride
import java.io.File

object ConfigGenerator {

    @Serializable
    internal data class SessionConfig(
        val workDir: String,
        val override: ConfigurationOverride,
        val ageSecretKey: String,
        val externalController: String,
        val fallbackSecret: String,
        val profileEgress: String,
        val allowProfileLan: Boolean,
        val tun: TunConfig,
        val networkHandle: Long,
        val networkInterface: String,
        val networkGateway: String,
        val systemDns: List<String>,
        val selections: Map<String, String>,
        val tailscale: TailscaleSessionConfig? = null,
        val standalone: Boolean = false,
    )

    @Serializable
    internal data class TailscaleSessionConfig(
        val hostname: String,
        val authKey: String,
        val controlUrl: String,
        val stateDir: String,
        val acceptRoutes: Boolean,
        val exitNode: String,
        val exitNodeAllowLanAccess: Boolean,
        val udp: Boolean,
        val routes: List<String>,
        val magicDnsSuffix: String,
    )

    @Serializable
    internal data class TunConfig(
        val gateway: String,
        val stack: String,
        val dnsHijack: List<String>,
        val mtu: Int,
    )

    @Serializable
    internal data class SessionResult(
        val secret: String,
        val profileEgress: String? = null,
        val trustCertificates: List<String> = emptyList(),
    )

    private val json = Json { explicitNulls = false }

    internal fun decodeResult(result: String): SessionResult {
        if (result.startsWith("error: ")) error(result.removePrefix("error: "))
        return json.decodeFromString(result)
    }

    internal fun encode(config: SessionConfig): String = json.encodeToString(config)

    fun getWorkDir(context: Context): File {
        val dir = File(context.filesDir, "mihomo")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }
}
