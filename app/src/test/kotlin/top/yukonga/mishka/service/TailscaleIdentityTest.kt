package top.yukonga.mishka.service

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TailscaleIdentityTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun stateCreatedBeforeAuthorizationIsNotAnIdentity() {
        val root = folder.root
        assertFalse(TailscaleIdentity.isSaved(root))

        val state = File(TailscaleIdentity.directory(root).apply { mkdir() }, "tailscaled.state")
        state.writeText("""{"_machinekey":"fixture-machine"}""")
        assertFalse(TailscaleIdentity.isSaved(root))

        state.writeText("""{"_current-profile":null}""")
        assertFalse(TailscaleIdentity.isSaved(root))
    }

    @Test
    fun savedProfileIsDetectedWithoutRunningNodeAndDisappearsAfterSignOut() {
        val root = folder.root
        val dir = TailscaleIdentity.directory(root).apply { mkdir() }
        File(dir, "tailscaled.state").writeText(
            """{"_current-profile":"cHJvZmlsZS1hYmNk","profile-abcd":"e30="}""",
        )
        assertTrue(TailscaleIdentity.isSaved(root))

        AppOwnedFiles.delete(dir)
        assertFalse(TailscaleIdentity.isSaved(root))
    }
}
