package top.yukonga.mishka.service

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** 调用方已限定父目录；递归删除不能沿符号链接离开该目录。 */
internal object AppOwnedFiles {
    fun delete(file: File) {
        val path = file.toPath()
        if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
            val children = file.listFiles() ?: throw IOException("Cannot list $file")
            children.forEach(::delete)
        }
        Files.deleteIfExists(path)
    }
}
