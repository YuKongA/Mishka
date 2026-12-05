package top.yukonga.mishka.service

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import top.yukonga.mishka.data.bridge.MishkaCoreBridge
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

/** A live session never opens files in imported/. Only its private revision receives provider and cache writes. */
class ProfileRevision private constructor(private val uuid: String, val workDir: File) {
    private var discardOnRelease = false

    suspend fun release() = withContext(NonCancellable + Dispatchers.IO) {
        synchronized(leaseLock) {
            if (active !== this@ProfileRevision) return@synchronized
            try {
                if (discardOnRelease) AppOwnedFiles.delete(workDir.parentFile!!)
                else AppOwnedFiles.delete(File(workDir, ".mishka"))
            } finally { active = null }
        }
    }

    companion object {
        // 获取、删除和备份在 profileLock 下协调。释放只需要 leaseLock。
        private val leaseLock = Any()
        private var active: ProfileRevision? = null

        fun requireStopped() = synchronized(leaseLock) {
            check(active == null) { "Stop the VPN before backing up or restoring profile caches" }
        }

        internal fun discard(context: Context, uuid: String) = synchronized(leaseLock) {
            val cache = ProfileFileOps.profileDir(context, "profile-cache", uuid)
            val lease = active
            if (lease?.uuid == uuid) lease.discardOnRelease = true else AppOwnedFiles.delete(cache)
        }

        internal fun readRevisionId(imported: File): String {
            val marker = File(imported, ".revision")
            require(Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) && marker.length() == 36L) { "Invalid revision marker: $marker" }
            val revision = marker.readText()
            require(UUID.fromString(revision).toString() == revision) { "Invalid revision marker: $marker" }
            return revision
        }

        /** 调用方在 IO 持有 profileLock，直至租约交给 VPN 启动协程。 */
        internal fun acquire(context: Context, subscriptionId: String, prepare: (File) -> Unit): ProfileRevision {
            requireStopped()
            val imported = ProfileFileOps.getImportedDir(context, subscriptionId)
            check(ProfileFileOps.hasValidConfig(context, subscriptionId)) { "Missing profile configuration: $imported" }
            val revision = readRevisionId(imported)
            val cache = ProfileFileOps.profileDir(context, "profile-cache", subscriptionId)
            Files.createDirectories(cache.toPath())
            val work = File(cache, revision)
            val last = File(cache, "current")
            if (!work.exists()) {
                val temp = Files.createTempDirectory(cache.toPath(), ".prepare-").toFile()
                try {
                    ProfileFileOps.copyProfile(imported, temp)
                    if (Files.isRegularFile(last.toPath(), NOFOLLOW_LINKS)) {
                        val previous = File(cache, UUID.fromString(last.readText()).toString())
                        if (Files.isDirectory(previous.toPath(), NOFOLLOW_LINKS)) migrateCache(previous, temp, imported)
                    }
                    Files.move(temp.toPath(), work.toPath(), ATOMIC_MOVE)
                } finally { AppOwnedFiles.delete(temp) }
            }
            require(work.canonicalFile == work.absoluteFile) { "Unsafe revision: $work" }
            ProfileFileOps.snapshotGeodata(imported, work)
            AppOwnedFiles.delete(File(work, ".mishka"))
            prepare(work)
            ProfileFileOps.writeAtomically(last, revision)
            for (entry in cache.listFiles().orEmpty()) if (entry != work && entry != last) AppOwnedFiles.delete(entry)
            return ProfileRevision(subscriptionId, work).also { synchronized(leaseLock) { active = it } }
        }

        private fun migrateCache(previous: File, dest: File, imported: File) {
            ProfileFileOps.snapshotGeodata(previous, dest)
            val oldSources = readProviderSources(previous)
            val newSources = readProviderSources(dest)
            previous.walkTopDown().onEnter {
                !Files.isSymbolicLink(it.toPath()) && it.name != ".mishka" && it.name != ProfileFileOps.GEO_CACHE
            }.forEach { source ->
                if (!Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS)) return@forEach
                val path = source.relativeTo(previous).invariantSeparatorsPath
                if (path == "config.yaml" || path == ".revision" || path in ProfileFileOps.GEODATA_FILES) return@forEach
                val target = File(dest, path)
                if (path != "cache.db") {
                    val provider = newSources[path] ?: return@forEach
                    if (provider != oldSources[path]) return@forEach
                    if (target.exists() && (!provider.defaultPath || source.lastModified() <= target.lastModified())) return@forEach
                }
                target.parentFile!!.mkdirs()
                source.copyTo(target, overwrite = true)
                if (path == "cache.db") {
                    val seed = File(imported, path)
                    if (seed.isFile) MishkaCoreBridge.mergeSubscriptionInfo(seed.path, target.path)
                }
                target.setLastModified(source.lastModified())
            }
        }

        private fun readProviderSources(dir: File): Map<String, ProviderSource> {
            val file = File(dir, ProfileFileOps.PROVIDER_SOURCES_FILE)
            if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) return emptyMap()
            return Json.decodeFromString<Map<String, ProviderSource>>(file.readText())
        }

        @Serializable
        private data class ProviderSource(val fingerprint: String, val defaultPath: Boolean)
    }
}
