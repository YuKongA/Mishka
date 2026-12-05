package top.yukonga.mishka.data.backup

import kotlinx.serialization.json.Json
import top.yukonga.mishka.platform.StorageKeys
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BackupSnapshotTest {
    @Test
    fun decodeAcceptsOnlyPublishedVersion() {
        fun decode(version: Int) = Json.decodeFromString<BackupSnapshot>("""{"version":$version,"createdAt":0}""")

        val current = BackupManager.BACKUP_VERSION
        assertEquals(current, decode(current).version)
        assertFailsWith<BackupException> { decode(current - 1) }
        assertFailsWith<BackupException> { decode(current + 1) }
    }

    @Test
    fun portablePreferencesIncludePaletteButNotDeviceState() {
        val prefs = mapOf(
            StorageKeys.THEME_PALETTE_STYLE to "Vibrant",
            StorageKeys.SERVICE_WAS_RUNNING to "true",
            StorageKeys.WEBDAV_PASSWORD to "private",
        )

        assertEquals(mapOf(StorageKeys.THEME_PALETTE_STYLE to "Vibrant"), BackupManager.portableStringPrefs(prefs))
    }
}
