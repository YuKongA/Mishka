package top.yukonga.mishka.data.store

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import top.yukonga.mishka.domain.model.Subscription
import top.yukonga.mishka.domain.model.orderedOverrideIds
import top.yukonga.mishka.platform.ProfileFileManager
import top.yukonga.mishka.data.repository.OverrideJsonStore
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

@Serializable
private data class TransformSpec(
    val overrides: List<OverrideSpec>,
)

/** 调用方持有 processLock 或 profileLock，从同一份已发布的覆写读取元数据和内容。 */
class ProfileTransformWriter(
    private val fileManager: ProfileFileManager,
    private val overrides: OverrideProfileStore,
    private val settings: OverrideJsonStore,
) {
    private val json = Json { explicitNulls = false }

    fun writeSnapshot(subscription: Subscription?, dir: File, replacement: OverrideReplacement? = null): File? {
        val metadata = File(dir, ".mishka")
        Files.createDirectories(metadata.toPath())
        File(metadata, "override.json").writeText(json.encodeToString(settings.load()))
        val root = File(fileManager.getMihomoWorkDir())
        val specs = subscription?.orderedOverrideIds.orEmpty().mapIndexed { index, id ->
            val profile = requireNotNull(overrides.find(id)) { "Override $id not found" }
            val candidate = replacement?.takeIf { it.id == id }
            val copy = File(metadata, "script-$index")
            if (candidate?.content != null) {
                copy.writeText(candidate.content)
            } else {
                val source = File(root, overrides.contentPath(profile))
                require(source.canonicalFile == source.absoluteFile && Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS)) {
                    "Unsafe override path: $source"
                }
                Files.copy(source.toPath(), copy.toPath())
            }
            OverrideSpec(profile.name, (candidate?.format ?: profile.format).extension, copy.path)
        }
        if (specs.isEmpty()) return null
        return File(metadata, "transform.json").apply {
            writeText(json.encodeToString(TransformSpec.serializer(), TransformSpec(specs)))
        }
    }
}
