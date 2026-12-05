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
        val transformPath: String?,
        val ageSecretKey: String,
        val externalController: String,
        val fallbackSecret: String,
        val gateway: String,
        val networkHandle: Long,
        val systemDns: List<String>,
    )

    private val json = Json { explicitNulls = false }

    internal fun encode(config: SessionConfig): String = json.encodeToString(config)

    fun getWorkDir(context: Context): File {
        val dir = File(context.filesDir, "mihomo")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }
}
