package top.yukonga.mishka.service

import top.yukonga.mishka.platform.ProxyServiceController
import top.yukonga.mishka.platform.resolveVpnSessionId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StandaloneVpnRestartTest {
    @Test
    fun turningOnlyOffBeforeResumeRestoresTheLatestSubscription() {
        val settings = SessionSettings(only = true, active = "A")
        val restart = VpnRestart.Current
        assertEquals(ProxyServiceController.STANDALONE_ID, settings.resolve(restart))

        settings.only = false
        settings.active = "B"
        assertEquals("B", settings.resolve(restart))
    }

    @Test
    fun selectingAnotherSubscriptionBeforeResumeDoesNotRestartTheOldOne() {
        val settings = SessionSettings(active = "A")
        val restart = VpnRestart.Explicit
        assertEquals("A", settings.resolve(restart))

        settings.active = "B"
        assertEquals("B", settings.resolve(restart))
        assertEquals("B", settings.resolve(restart.followedBy(VpnRestart.Current)))
    }

    @Test
    fun turningOnlyOffWithoutAnActiveSubscriptionUsesTheAvailableFallback() {
        val settings = SessionSettings(only = true)
        val restart = VpnRestart.Current
        settings.only = false
        assertEquals(ProxyServiceController.STANDALONE_ID, settings.resolve(restart))

        settings.available = false
        assertNull(settings.resolve(restart))
    }

    @Test
    fun profileRefreshCannotReplacePendingGeneralModeChange() {
        val settings = SessionSettings(only = true, active = "A")
        val modeChange = VpnRestart.Current
        val profileRefresh = VpnRestart.Subscription
        assertEquals(ProxyServiceController.STANDALONE_ID, settings.resolve(modeChange.followedBy(profileRefresh)))
        assertEquals(ProxyServiceController.STANDALONE_ID, settings.resolve(profileRefresh.followedBy(modeChange)))
    }

    @Test
    fun subscriptionOnlyReloadNeverFallsBackToStandalone() {
        val settings = SessionSettings(only = true, active = "A")
        assertEquals("A", settings.resolve(VpnRestart.Subscription))

        settings.active = null
        assertNull(settings.resolve(VpnRestart.Subscription))
    }

    @Test
    fun delayedReloadIsRedundantOnlyIfTheRestartAlreadyReadItsSettings() {
        assertTrue(VpnRestart.Current.includes(VpnRestart.Current, requestedAt = 50, readAt = 100))
        assertTrue(VpnRestart.Explicit.includes(VpnRestart.Subscription, requestedAt = 50, readAt = 100))
        assertFalse(VpnRestart.Subscription.includes(VpnRestart.Current, requestedAt = 50, readAt = 100))
        assertFalse(VpnRestart.Current.includes(VpnRestart.Current, requestedAt = 150, readAt = 100))
    }

    @Test
    fun staleExplicitStandaloneStartCannotFallBackToSubscription() {
        val target = resolveVpnSessionId(
            requestedId = ProxyServiceController.STANDALONE_ID,
            standaloneAvailable = false,
            standaloneOnly = true,
            subscription = { "A" },
        )
        assertNull(target)
    }

    private class SessionSettings(var only: Boolean = false, var active: String? = null, var available: Boolean = true) {
        fun resolve(restart: VpnRestart): String? {
            fun latestSession() = resolveVpnSessionId(null, available, only) { active }
            return restart.resolve(::latestSession, { active }, ::latestSession)
        }
    }
}
