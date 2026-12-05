package top.yukonga.mishka.service

import android.content.Context
import top.yukonga.mishka.platform.ProfileFileManager
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

class AndroidProfileFileManager(private val context: Context) : ProfileFileManager {

    override fun savePendingConfig(uuid: String, content: String) {
        ProfileFileOps.savePendingConfig(context, uuid, content)
    }

    override fun releasePending(uuid: String) {
        ProfileFileOps.releasePending(context, uuid)
    }

    override fun getMihomoWorkDir(): String = ProfileFileOps.getWorkDir(context).path

    private fun managedFile(relativePath: String): File {
        val root = File(getMihomoWorkDir())
        val file = File(root, relativePath)
        require(relativePath.isNotBlank() && !File(relativePath).isAbsolute &&
            relativePath.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
            generateSequence(file) { if (it == root) null else it.parentFile }
                .none { Files.isSymbolicLink(it.toPath()) }) { "Invalid managed file: $relativePath" }
        return file
    }

    override fun readMihomoFile(relativePath: String): String? {
        val file = managedFile(relativePath)
        return if (Files.notExists(file.toPath(), NOFOLLOW_LINKS)) null else file.readText()
    }

    override fun writeMihomoFile(relativePath: String, content: String) {
        val target = managedFile(relativePath)
        ProfileFileOps.writeAtomically(target, content)
    }

    override fun backupMihomoFile(relativePath: String) {
        val file = managedFile(relativePath)
        if (Files.notExists(file.toPath(), NOFOLLOW_LINKS)) return
        val backup = managedFile("$relativePath.bak")
        Files.move(file.toPath(), backup.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    override fun getDirectoryLastModified(uuid: String, pending: Boolean): Long? {
        return ProfileFileOps.getProfileDirLastModified(context, uuid, pending)
    }

    override fun listImportedFiles(uuid: String): List<String> {
        return ProfileFileOps.listImportedFiles(context, uuid)
    }

    override fun readImportedFile(uuid: String, relativePath: String): String? {
        return ProfileFileOps.readImportedFile(context, uuid, relativePath)
    }

    override suspend fun deleteDirs(uuid: String) {
        ProfileFileOps.deleteProfileDirs(context, uuid)
    }

    override suspend fun deleteOrphanDirs(knownUuids: Set<String>): List<String> {
        return ProfileFileOps.deleteOrphanProfileDirs(context, knownUuids)
    }
}
