package top.yukonga.mishka.platform

/**
 * 订阅配置文件操作接口。三阶段目录：
 *
 * - pending/{uuid}/    草稿，create/edit 阶段写入
 * - processing/        导入阶段的私有暂存区
 * - imported/{uuid}/   已提交的订阅，运行时另持独立目录租约
 */
interface ProfileFileManager {
    // === per-uuid pending ===
    fun savePendingConfig(uuid: String, content: String)
    fun releasePending(uuid: String)

    /** mihomo 运行时工作目录（files/mihomo/），存放 override.user.json 等通用文件。 */
    fun getMihomoWorkDir(): String

    /** 读 mihomo workDir 下的文件（如 override.user.json），文件不存在返回 null。 */
    fun readMihomoFile(relativePath: String): String?

    /** 写 mihomo workDir 下的文件（原子覆盖：temp + rename）。 */
    fun writeMihomoFile(relativePath: String, content: String)

    /** 把文件改名为 `<name>.bak`（覆盖旧备份）。用于保住解析失败的原文。 */
    fun backupMihomoFile(relativePath: String)

    // === imported 目录操作 ===
    fun getDirectoryLastModified(uuid: String, pending: Boolean): Long?
    fun listImportedFiles(uuid: String): List<String>
    fun readImportedFile(uuid: String, relativePath: String): String?

    /**
     * 删除应用拥有的订阅目录，活跃会话的缓存等待租约释放后清理。
     * 遇到不可访问的旧文件时保留并抛错，调用方不得删除对应订阅记录。
     */
    suspend fun deleteDirs(uuid: String)

    /** 删除 imported/ 与 pending/ 下不属于 [knownUuids] 的目录（启动时清孤儿），返回被删的 uuid。 */
    suspend fun deleteOrphanDirs(knownUuids: Set<String>): List<String>
}
