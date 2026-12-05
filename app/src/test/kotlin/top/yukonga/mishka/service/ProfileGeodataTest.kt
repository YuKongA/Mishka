package top.yukonga.mishka.service

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProfileGeodataTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun newerLiveDatabaseSurvivesRevisionChangeWithoutMutatingWorkerSnapshot() {
        val imported = folder.newFolder("imported")
        val cache = File(imported, ProfileFileOps.GEO_CACHE).also { it.mkdir() }
        val seed = File(cache, "GeoIP.dat").apply { writeText("validated") }
        Files.setLastModifiedTime(seed.toPath(), FileTime.fromMillis(1))
        val live = folder.newFolder("live")
        val worker = folder.newFolder("worker")
        ProfileFileOps.snapshotGeodata(imported, live)
        ProfileFileOps.snapshotGeodata(live, worker)
        val liveFile = File(live, "${ProfileFileOps.GEO_CACHE}/GeoIP.dat")
        val workerFile = File(worker, "${ProfileFileOps.GEO_CACHE}/GeoIP.dat")
        assertEquals("validated", liveFile.readText())
        assertEquals("validated", workerFile.readText())

        val update = File(liveFile.parent, ".download").apply { writeText("updated") }
        Files.move(update.toPath(), liveFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        assertEquals("validated", workerFile.readText())
        assertEquals("validated", seed.readText())
        val revision = folder.newFolder("revision")
        ProfileFileOps.snapshotGeodata(worker, revision)
        ProfileFileOps.snapshotGeodata(live, revision)
        ProfileFileOps.snapshotGeodata(imported, revision)
        assertEquals("updated", File(revision, "${ProfileFileOps.GEO_CACHE}/GeoIP.dat").readText())
    }

    @Test
    fun subscriptionSnapshotsDoNotCopyLegacyGeoSite() {
        val source = folder.newFolder("source")
        val cache = File(source, ProfileFileOps.GEO_CACHE).also { it.mkdir() }
        val dest = folder.newFolder("dest")
        for (name in listOf("geosite.dat", "geosite.dat-${"a".repeat(64)}")) {
            File(cache, name).writeText("legacy database")
            ProfileFileOps.snapshotGeodata(source, dest)
            assertFalse(File(dest, "${ProfileFileOps.GEO_CACHE}/$name").exists())
        }
    }

    @Test
    fun snapshotRejectsGeodataSymlinks() {
        val source = folder.newFolder("source")
        val dest = folder.newFolder("dest")
        val outside = folder.newFolder("outside")
        val cache = File(source, ProfileFileOps.GEO_CACHE)
        Files.createSymbolicLink(cache.toPath(), outside.toPath())
        assertFailsWith<IllegalArgumentException> { ProfileFileOps.snapshotGeodata(source, dest) }
        Files.delete(cache.toPath())
        assertTrue(cache.mkdir())
        Files.createSymbolicLink(File(cache, "GeoIP.dat").toPath(), File(outside, "missing").toPath())
        assertFailsWith<IllegalArgumentException> { ProfileFileOps.snapshotGeodata(source, dest) }
    }
}
