package top.yukonga.mishka.data.backup

import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import top.yukonga.mishka.platform.StorageKeys
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class BackupSnapshotTest {
    @get:Rule val folder = TemporaryFolder()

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
            StorageKeys.TAILSCALE_AUTH_KEY to "private-auth-key",
            StorageKeys.WEBDAV_PASSWORD to "private",
        )

        assertEquals(
            tailscaleDefaults + (StorageKeys.THEME_PALETTE_STYLE to "Vibrant"),
            BackupManager.portableStringPrefs(prefs),
        )
    }

    @Test
    fun tailscalePreferenceSurvivesArchiveRoundTripWithoutSignInCredentials() {
        val stored = mapOf(
            StorageKeys.TAILSCALE_ENABLED to "true",
            StorageKeys.TAILSCALE_EXIT_NODE to "home.example.ts.net",
            StorageKeys.TAILSCALE_AUTH_KEY to "private-auth-key",
        )
        val archive = archive(snapshot().copy(stringPrefs = BackupManager.portableStringPrefs(stored)))

        val restored = BackupManager.extractToStaging(archive, folder.newFolder())

        assertEquals(tailscaleDefaults + (stored - StorageKeys.TAILSCALE_AUTH_KEY), restored.stringPrefs)
    }

    @Test
    fun newBackupResetsTargetTailscaleOverridesWithoutChangingLegacyPartialRestore() {
        val existing = mapOf(
            StorageKeys.TAILSCALE_ONLY to "true",
            StorageKeys.TAILSCALE_EXIT_NODE to "old.example.ts.net",
            StorageKeys.TAILSCALE_MAGIC_DNS_SUFFIX to "old.example.net",
            StorageKeys.TAILSCALE_ACCEPT_ROUTES to "false",
        )
        val source = mapOf(StorageKeys.TAILSCALE_FEATURE_ENABLED to "true", StorageKeys.TAILSCALE_ENABLED to "true")
        val legacy = snapshot().copy(stringPrefs = source)
        val current = snapshot().copy(stringPrefs = BackupManager.portableStringPrefs(source))

        val restoredLegacy = BackupManager.extractToStaging(archive(legacy), folder.newFolder())
        val restoredCurrent = BackupManager.extractToStaging(archive(current), folder.newFolder())

        assertEquals(existing + source, existing + restoredLegacy.stringPrefs)
        assertEquals(tailscaleDefaults + source, existing + restoredCurrent.stringPrefs)
    }

    private val tailscaleDefaults = mapOf(
        StorageKeys.TAILSCALE_FEATURE_ENABLED to "false",
        StorageKeys.TAILSCALE_ENABLED to "false",
        StorageKeys.TAILSCALE_ONLY to "false",
        StorageKeys.TAILSCALE_HOSTNAME to "",
        StorageKeys.TAILSCALE_CONTROL_URL to "",
        StorageKeys.TAILSCALE_ACCEPT_ROUTES to "true",
        StorageKeys.TAILSCALE_EXIT_NODE to "",
        StorageKeys.TAILSCALE_EXIT_NODE_ALLOW_LAN to "false",
        StorageKeys.TAILSCALE_UDP to "true",
        StorageKeys.TAILSCALE_ROUTES to "",
        StorageKeys.TAILSCALE_MAGIC_DNS_SUFFIX to "ts.net",
    )

    @Test
    fun misspelledPendingTreeIsRejectedBeforeRestoreCanPublish() {
        val path = "files/pendng/$PROFILE_ID/config.yaml"
        val archive = archive(snapshot(pending = listOf(profile("File"))), path to "mode: rule")
        assertRejected(archive, path)
    }

    @Test
    fun unknownDirectoryEntryIsRejectedEvenWithoutFiles() {
        val path = "files/unexpected/"
        assertRejected(archive(snapshot(), path to ""), path)
    }

    @Test
    fun standaloneFileDraftRequiresItsConfigEvenWithKnownArchiveEntries() {
        val archive = archive(snapshot(pending = listOf(profile("File"))))
        assertRejected(archive, "pending/$PROFILE_ID/config.yaml")
    }

    @Test
    fun retiredOverridesAreDiscardedButFileDraftAndGlobalOverrideAreRestored() {
        val draft = "pending/$PROFILE_ID/config.yaml"
        val archive = archive(
            snapshot(pending = listOf(profile("File"))),
            "files/$draft" to "mode: rule",
            "files/overrides/" to "",
            "files/overrides/legacy.js" to "old script",
            "files/override.user.json" to """{"mixed-port":7890}""",
        )
        val staging = folder.newFolder()

        BackupManager.extractToStaging(archive, staging)

        assertEquals("mode: rule", File(staging, draft).readText())
        assertEquals("""{"mixed-port":7890}""", File(staging, "override.user.json").readText())
        assertFalse(File(staging, "overrides").exists())
    }

    @Test
    fun linkDraftCanRecoverFromUrlWithoutStagedConfig() {
        val draft = profile("Url").copy(source = "https://example.org/config.yaml")
        val archive = archive(snapshot(pending = listOf(draft)))

        val restored = BackupManager.extractToStaging(archive, folder.newFolder())

        assertEquals(draft, restored.pending.single())
    }

    @Test
    fun fileDraftOfImportedProfileCanReuseExistingImportedConfig() {
        val draft = profile("File")
        val archive = archive(
            snapshot(imported = listOf(draft), pending = listOf(draft.copy(name = "edited"))),
            "files/imported/$PROFILE_ID/config.yaml" to "mode: direct",
            "files/imported/$PROFILE_ID/.revision" to PROFILE_ID,
        )
        val staging = folder.newFolder()

        val restored = BackupManager.extractToStaging(archive, staging)

        assertEquals("edited", restored.pending.single().name)
        assertEquals("mode: direct", File(staging, "imported/$PROFILE_ID/config.yaml").readText())
    }

    private fun assertRejected(input: ByteArrayInputStream, path: String) {
        val error = assertFailsWith<BackupException> {
            BackupManager.extractToStaging(input, folder.newFolder())
        }
        assertContains(error.message.orEmpty(), path)
    }

    private fun profile(type: String) = BackupProfile(PROFILE_ID, "draft", type, "", createdAt = 0)

    private fun snapshot(imported: List<BackupProfile> = emptyList(), pending: List<BackupProfile> = emptyList()) =
        BackupSnapshot(BackupManager.BACKUP_VERSION, createdAt = 0, imported = imported, pending = pending)

    private fun archive(snapshot: BackupSnapshot, vararg files: Pair<String, String>): ByteArrayInputStream {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            fun addEntry(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
            addEntry("backup.json", Json.encodeToString(snapshot))
            for ((name, content) in files) addEntry(name, content)
        }
        return bytes.toByteArray().inputStream()
    }

    private companion object {
        const val PROFILE_ID = "2e01d53b-d0a8-4c03-bbcc-df717dbec343"
    }
}
