package top.yukonga.mishka.service

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal object TailscaleIdentity {
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class State(@SerialName("_current-profile") val currentProfile: String? = null)

    fun directory(workRoot: File): File = File(workRoot, "tailscale")

    @OptIn(ExperimentalSerializationApi::class)
    fun isSaved(workRoot: File): Boolean {
        val dir = directory(workRoot).toPath()
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) return false
        val state = dir.resolve("tailscaled.state")
        if (!Files.isRegularFile(state, NOFOLLOW_LINKS)) return false
        // tsnet 会在授权前创建状态文件；只有保存了已注册的默认 profile，才会写入此字段。
        return try {
            Files.newInputStream(state).use { !json.decodeFromStream<State>(it).currentProfile.isNullOrEmpty() }
        } catch (_: IOException) {
            false
        } catch (_: SerializationException) {
            false
        }
    }
}
