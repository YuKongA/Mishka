package top.yukonga.mishka.service

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.channels.FileChannel
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

/** Main-process storage owner. Worker requests receive only a unique staging directory. */
object ProfileFileOps {

    // 回滚目录带 uuid：进程死在两次 rename 之间时，靠它还原 imported/{uuid}/
    private const val COMMIT_OLD_PREFIX = "commit.old."

    internal fun getWorkDir(context: Context): File {
        val dir = File(context.filesDir.canonicalFile, "mihomo")
        require(!Files.isSymbolicLink(dir.toPath())) { "Unsafe profile root: $dir" }
        Files.createDirectories(dir.toPath())
        return dir
    }

    // === 目录访问 ===

    internal fun profileDir(context: Context, parent: String, uuid: String): File {
        require(UUID.fromString(uuid).toString() == uuid) { "Invalid subscription ID" }
        return File(getWorkDir(context), "$parent/$uuid").also {
            require(it.canonicalFile == it.absoluteFile) { "Unsafe subscription directory: $it" }
        }
    }

    fun getImportedDir(context: Context, uuid: String): File = profileDir(context, "imported", uuid)

    fun getPendingDir(context: Context, uuid: String): File {
        val dir = profileDir(context, "pending", uuid)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun hasValidConfig(context: Context, uuid: String?): Boolean {
        if (uuid.isNullOrEmpty()) return false
        val config = File(getImportedDir(context, uuid), "config.yaml")
        return Files.isRegularFile(config.toPath(), NOFOLLOW_LINKS) && config.canRead() && config.length() > 0
    }

    // === pending 写入 ===

    fun savePendingConfig(context: Context, uuid: String, content: String): File {
        val dir = getPendingDir(context, uuid)
        val file = File(dir, "config.yaml")
        writeAtomically(file, content)
        return file
    }

    fun releasePending(context: Context, uuid: String) {
        AppOwnedFiles.delete(profileDir(context, "pending", uuid))
    }

    // === processing 沙箱 ===

    private fun newRequest(context: Context): File {
        val stage = profileDir(context, "processing", UUID.randomUUID().toString())
        check(File(stage, ".mishka").mkdirs()) { "Cannot create profile staging directory" }
        try {
            check(File(stage, ".mishka/lock").createNewFile())
            return stage
        } catch (e: Throwable) {
            AppOwnedFiles.delete(stage)
            throw e
        }
    }

    fun prepareProcessing(context: Context, uuid: String, fromPending: Boolean): File {
        val stage = newRequest(context)
        try {
            val imported = getImportedDir(context, uuid)
            copyProfile(imported, stage)
            snapshotGeodata(imported, stage)
            val cache = profileDir(context, "profile-cache", uuid)
            val current = File(cache, "current")
            if (Files.isRegularFile(current.toPath(), NOFOLLOW_LINKS)) {
                snapshotGeodata(File(cache, UUID.fromString(current.readText()).toString()), stage)
            }
            if (fromPending) copyProfile(profileDir(context, "pending", uuid), stage)
            return stage
        } catch (e: Throwable) {
            AppOwnedFiles.delete(stage)
            throw e
        }
    }

    internal fun copyProfile(source: File, dest: File) {
        if (Files.notExists(source.toPath(), NOFOLLOW_LINKS)) return
        require(Files.isDirectory(source.toPath(), NOFOLLOW_LINKS)) { "Invalid profile directory: $source" }
        fun copy(file: File, target: File) {
            require(!Files.isSymbolicLink(file.toPath())) { "Unsafe profile path: $file" }
            if (file.isDirectory) {
                Files.createDirectories(target.toPath())
                for (child in file.listFiles() ?: throw IOException("Cannot read $file")) copy(child, File(target, child.name))
            } else {
                require(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) { "Invalid profile file: $file" }
                Files.copy(file.toPath(), target.toPath(), REPLACE_EXISTING)
                target.setLastModified(file.lastModified())
            }
        }
        for (file in source.listFiles() ?: throw IOException("Cannot read $source")) {
            if (file.name in GEODATA_FILES || file.name == ".mishka" || file.name == ".revision" || file.name == "mihomo.log") continue
            copy(file, File(dest, file.name))
        }
    }

    /**
     * 原子覆盖写。`writeText` 是先截断再写，中途掉电会留下半个文件——对 override.user.json
     * 这类配置，解析失败等同于用户设置全丢。同目录 rename 在 ext4/f2fs 上原子，
     * rename 前 fsync 保证内容先于目录项落盘。
     */
    fun writeAtomically(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File.createTempFile(".write-", null, target.parentFile)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(content.toByteArray())
                out.fd.sync()
            }
            Files.move(tmp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { tmp.delete() }
    }

    /** 清 processing/ 与提交残留；commit.old.{uuid} 在 imported/{uuid}/ 缺失时用于还原。 */
    fun cleanupProcessing(context: Context) {
        val workDir = getWorkDir(context)
        val processing = File(workDir, "processing")
        require(!Files.isSymbolicLink(processing.toPath())) { "Unsafe staging root: $processing" }
        for (stage in processing.listFiles().orEmpty()) {
            val lock = File(stage, ".mishka/lock")
            if (lock.canonicalFile != lock.absoluteFile || !lock.isFile) AppOwnedFiles.delete(stage) else {
                FileChannel.open(lock.toPath(), WRITE).use { channel ->
                    channel.tryLock()?.use { AppOwnedFiles.delete(stage) }
                }
            }
        }
        workDir.listFiles { f -> f.name.startsWith(COMMIT_OLD_PREFIX) && Files.isDirectory(f.toPath(), NOFOLLOW_LINKS) }
            ?.forEach { saved ->
                val imported = getImportedDir(context, saved.name.removePrefix(COMMIT_OLD_PREFIX))
                if (imported.exists()) AppOwnedFiles.delete(saved) else Files.move(saved.toPath(), imported.toPath(), ATOMIC_MOVE)
            }
    }

    /** Keep the previous committed files until the matching Room transaction returns successfully. */
    suspend fun commit(context: Context, uuid: String, stage: File, consumePending: Boolean, persist: suspend () -> Unit) {
        val work = getWorkDir(context)
        val imported = getImportedDir(context, uuid)
        val pending = profileDir(context, "pending", uuid)
        val old = File(work, "$COMMIT_OLD_PREFIX$uuid")
        if (old.exists() && !imported.exists()) Files.move(old.toPath(), imported.toPath(), ATOMIC_MOVE)
        AppOwnedFiles.delete(old)
        AppOwnedFiles.delete(File(stage, ".mishka"))
        File(stage, ".revision").writeText(stage.name)
        Files.createDirectories(imported.parentFile!!.toPath())
        if (imported.exists()) Files.move(imported.toPath(), old.toPath(), ATOMIC_MOVE)
        try {
            Files.move(stage.toPath(), imported.toPath(), ATOMIC_MOVE)
            try { persist() } catch (failure: Throwable) {
                Files.move(imported.toPath(), stage.toPath(), ATOMIC_MOVE)
                throw failure
            }
        } catch (failure: Throwable) {
            if (old.exists()) Files.move(old.toPath(), imported.toPath(), ATOMIC_MOVE)
            throw failure
        }
        AppOwnedFiles.delete(old)
        if (consumePending) AppOwnedFiles.delete(pending)
    }

    suspend fun deleteProfileDirs(context: Context, uuid: String) = withContext(Dispatchers.IO) {
        ProfileRevision.discard(context, uuid)
        AppOwnedFiles.delete(getImportedDir(context, uuid))
        AppOwnedFiles.delete(profileDir(context, "pending", uuid))
    }

    /**
     * 删除 imported/ 与 pending/ 下不属于 [knownUuids] 的目录，返回被删的 uuid。
     *
     * 删除订阅是「先删 DB 行 → 再删目录」两步，中间进程死亡就留下永远无人认领的目录；
     * 只有 DB 才知道哪些还算数，故按现存 uuid 反扫。
     */
    suspend fun deleteOrphanProfileDirs(context: Context, knownUuids: Set<String>): List<String> {
        val workDir = getWorkDir(context)
        val orphans = listOf("imported", "pending", "profile-cache")
            .flatMap { sub ->
                val root = File(workDir, sub)
                require(!Files.isSymbolicLink(root.toPath())) { "Unsafe profile directory: $root" }
                root.listFiles()?.filter { Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }.orEmpty()
            }
            .map { it.name }
            .distinct()
            .filter { it !in knownUuids }
        orphans.forEach { deleteProfileDirs(context, it) }
        return orphans
    }

    /** 读取订阅目录的最后修改时间（不创建目录）。目录不存在或 mtime <= 0 返回 null。 */
    fun getProfileDirLastModified(context: Context, uuid: String, pending: Boolean): Long? {
        val dir = profileDir(context, if (pending) "pending" else "imported", uuid)
        if (!dir.exists()) return null
        return dir.lastModified().takeIf { it > 0 }
    }

    /** 列出 imported/{uuid} 下所有普通文件的相对路径（递归）。目录不存在返回空列表。 */
    fun listImportedFiles(context: Context, uuid: String): List<String> {
        val root = getImportedDir(context, uuid)
        if (!root.exists() || !root.isDirectory) return emptyList()
        val result = mutableListOf<String>()
        root.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) && it.name !in GEODATA_FILES }.forEach { file ->
            if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.name !in PROFILE_METADATA && file.name !in GEODATA_FILES) {
                val rel = file.relativeTo(root).invariantSeparatorsPath
                result.add(rel)
            }
        }
        return result.sorted()
    }

    fun readImportedFile(context: Context, uuid: String, relativePath: String): String? {
        val root = getImportedDir(context, uuid)
        val canonicalTarget = checkedProfileFile(root, relativePath)
        if (!canonicalTarget.isFile) return null
        return runCatching { canonicalTarget.readText() }.getOrNull()
    }

    internal fun checkedProfileFile(root: File, path: String): File {
        val target = File(root, path)
        val parts = path.split('/')
        require(parts.none { it.isEmpty() || it == "." || it == ".." } && parts.first() !in GEODATA_FILES &&
            parts.first() !in PROFILE_METADATA && target.canonicalFile == target.absoluteFile &&
            target.startsWith(root)) { "Unsafe profile path: $path" }
        return target
    }

    internal const val PROVIDER_SOURCES_FILE = ".provider-sources.json"
    private val PROFILE_METADATA = setOf(".revision", ".mishka", "cache.db", PROVIDER_SOURCES_FILE)

    // === GeoIP 共享管理 ===

    internal const val GEO_CACHE = ".geodata"
    private val bundledGeo = listOf("geoip.metadb", "geosite.dat", "ASN.mmdb", "BundleMRS.7z")
    private val bundledGeoLock = Mutex()
    private val geoCacheName = Regex("(?:GeoIP\\.dat|geoip\\.metadb|ASN\\.mmdb)(?:-[0-9a-f]{64})?")

    // 备份与编辑器都排除可重新下载的数据库（包括自定义来源）。
    internal val GEODATA_FILES = listOf(
        GEO_CACHE, "geoip.db",
        "geoip.metadb",
        "Country.mmdb", "country.mmdb",
        "geoip.dat", "GeoIP.dat",
        "geosite.dat", "GeoSite.dat",
        "ASN.mmdb", "asn.mmdb",
        "BundleMRS.7z", "bundlemrs.7z",
    )

    fun getGeodataDir(context: Context): File {
        val dir = File(getWorkDir(context), "geodata")
        require(!Files.isSymbolicLink(dir.toPath())) { "Unsafe geodata root: $dir" }
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    internal suspend fun prepareBundledGeodata(context: Context) = withContext(Dispatchers.IO) {
        bundledGeoLock.withLock {
            val dir = getGeodataDir(context)
            val updateDate = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
            for (name in bundledGeo) {
                currentCoroutineContext().ensureActive()
                val target = File(dir, name)
                if (target.isFile && target.lastModified() >= updateDate && target.length() > 0) continue
                val temp = File.createTempFile("geo-", ".tmp", dir)
                try {
                    context.assets.open(name).use { input ->
                        FileOutputStream(temp).use { out ->
                            if (input.copyTo(out) == 0L) throw IOException("Empty bundled $name")
                            out.fd.sync()
                        }
                    }
                    Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                } catch (e: IOException) {
                    Log.w("ProfileFileOps", "Could not install bundled $name", e)
                } finally {
                    temp.delete()
                }
            }
        }
    }

    internal fun snapshotGeodata(source: File, dest: File) {
        val from = File(source, GEO_CACHE)
        require(from.canonicalFile == from.absoluteFile) { "Unsafe geodata directory: $from" }
        if (Files.notExists(from.toPath(), NOFOLLOW_LINKS)) return
        require(Files.isDirectory(from.toPath(), NOFOLLOW_LINKS)) { "Invalid geodata directory: $from" }
        val to = File(dest, GEO_CACHE)
        require(to.canonicalFile == to.absoluteFile) { "Unsafe geodata directory: $to" }
        Files.createDirectories(to.toPath())
        val candidate = File(to, ".snapshot").toPath()
        Files.deleteIfExists(candidate) // 进程可能死在复制与 rename 之间。
        for (file in from.listFiles() ?: throw IOException("Cannot read $from")) {
            if (!geoCacheName.matches(file.name)) continue
            val sourcePath = file.toPath()
            val target = File(to, file.name).toPath()
            try {
                val modified = Files.getLastModifiedTime(sourcePath, NOFOLLOW_LINKS)
                require(Files.isRegularFile(sourcePath, NOFOLLOW_LINKS)) { "Invalid geodata file: $file" }
                val targetModified = if (Files.exists(target, NOFOLLOW_LINKS)) {
                    require(Files.isRegularFile(target, NOFOLLOW_LINKS)) { "Invalid geodata file: $target" }
                    Files.getLastModifiedTime(target)
                } else null
                if (targetModified != null && targetModified >= modified) continue
                // Android SELinux 禁止应用创建硬链接。复制期间内核可用 rename 发布新文件。
                Files.copy(sourcePath, candidate, NOFOLLOW_LINKS, COPY_ATTRIBUTES)
                require(Files.isRegularFile(candidate, NOFOLLOW_LINKS)) { "Invalid geodata file: $file" }
                if (targetModified != null && targetModified >= Files.getLastModifiedTime(candidate)) continue
                Files.move(candidate, target, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (e: NoSuchFileException) {
                if (!Files.notExists(sourcePath, NOFOLLOW_LINKS)) throw e
            } finally {
                Files.deleteIfExists(candidate)
            }
        }
    }
}
