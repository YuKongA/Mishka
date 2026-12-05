package top.yukonga.mishka.service

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class ProfileStorageTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun readRevisionRequiresPublishedMarker() {
        val imported = folder.newFolder("imported")
        val marker = File(imported, ".revision")
        assertFailsWith<IllegalArgumentException> { ProfileRevision.readRevisionId(imported) }
        assertFalse(marker.exists())

        val revision = UUID.randomUUID().toString()
        marker.writeText(revision)
        assertEquals(revision, ProfileRevision.readRevisionId(imported))
    }

    @Test
    fun deletingProfileTreeDoesNotFollowLinks() {
        val profile = folder.newFolder("profile")
        val external = folder.newFolder("outside")
        val sentinel = File(external, "config.yaml").apply { writeText("keep") }
        Files.createSymbolicLink(File(profile, "providers").toPath(), external.toPath())
        Files.createSymbolicLink(File(profile, "missing").toPath(), File(external, "missing").toPath())

        AppOwnedFiles.delete(profile)

        assertFalse(profile.exists())
        assertEquals("keep", sentinel.readText())
    }
}
