package top.yukonga.mishka.appfunctions

import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import top.yukonga.mishka.platform.ExternalProxyOutcome
import top.yukonga.mishka.platform.ProxyServiceController
import top.yukonga.mishka.platform.ProxyServiceStatus
import top.yukonga.mishka.platform.needsTailscaleConnectReload
import top.yukonga.mishka.platform.ProxyState
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.mishka.platform.TailscaleDevice
import top.yukonga.mishka.platform.TailscaleExitPhase
import top.yukonga.mishka.platform.TailscaleExitStatus
import top.yukonga.mishka.platform.TailscalePhase
import top.yukonga.mishka.platform.TailscaleStatus
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TailscaleAppFunctionHandlerTest {

    @Test
    fun getTailscaleStatusNeverExposesSecretsAndOnlyIncludesAuthIntentOnNeedsLogin() = runBlocking<Unit> {
        val env = Fixture(
            prefs = mutableMapOf(
                StorageKeys.TAILSCALE_FEATURE_ENABLED to "true",
                StorageKeys.TAILSCALE_ENABLED to "true",
                StorageKeys.TAILSCALE_ONLY to "true",
                StorageKeys.TAILSCALE_AUTH_KEY to "tskey-auth-secret-never-return",
                StorageKeys.TAILSCALE_CONTROL_URL to "https://headscale.private.example",
                StorageKeys.TAILSCALE_EXIT_NODE to "home-mac",
                StorageKeys.TAILSCALE_EXIT_NODE_ALLOW_LAN to "true",
                StorageKeys.TAILSCALE_ACCEPT_ROUTES to "true",
                StorageKeys.TAILSCALE_ROUTES to "192.168.1.5/24",
                StorageKeys.TAILSCALE_MAGIC_DNS_SUFFIX to "tail.example",
            ),
            hasSavedIdentity = true,
            runtime = TailscaleStatus(
                phase = TailscalePhase.Connected,
                loginUrl = "https://login.tailscale.com/a/secret-token",
                selfAddress = "100.64.0.10",
            ),
            exit = TailscaleExitStatus(phase = TailscaleExitPhase.Active, node = "home-mac.tail.example"),
            vpn = ProxyServiceStatus(state = ProxyState.Running, standaloneTailscale = true),
        )

        val connected = env.handler.getTailscaleStatus()
        assertTrue(connected.featureEnabled)
        assertTrue(connected.enabled)
        assertTrue(connected.standaloneOnly)
        assertEquals("connected", connected.phase)
        assertEquals("running", connected.vpnState)
        assertTrue(connected.runningStandalone)
        assertTrue(connected.hasSavedIdentity)
        assertEquals("100.64.0.10", connected.selfAddress)
        assertEquals("home-mac", connected.exitNodeConfigured)
        assertEquals("active", connected.exitNodePhase)
        assertEquals("home-mac.tail.example", connected.exitNodeActive)
        assertTrue(connected.exitNodeAllowLan)
        assertTrue(connected.acceptRoutes)
        assertEquals(listOf("192.168.1.0/24"), connected.routes)
        assertEquals("tail.example", connected.magicDnsSuffix)
        assertNull(connected.authorizationIntent)
        assertEquals(0, env.mainIntentRequests)
        assertFalse(connected.toString().contains("tskey-auth-secret"))
        assertFalse(connected.toString().contains("headscale.private.example"))
        assertFalse(connected.toString().contains("secret-token"))

        env.runtime = TailscaleStatus(
            phase = TailscalePhase.NeedsLogin,
            loginUrl = "https://login.tailscale.com/a/secret-token",
        )
        val loginStatus = env.handler.getTailscaleStatus()
        assertEquals("needs_login", loginStatus.phase)
        assertEquals(1, env.mainIntentRequests)
        assertFalse(loginStatus.toString().contains("secret-token"))
    }

    @Test
    fun masterSwitchDisabledBlocksAllMutationsAndDeviceQueries() = runBlocking<Unit> {
        val env = Fixture(
            prefs = mutableMapOf(
                StorageKeys.TAILSCALE_FEATURE_ENABLED to "false",
                StorageKeys.TAILSCALE_ENABLED to "false",
            ),
        )
        assertFalse(env.handler.getTailscaleStatus().featureEnabled)

        assertFailsWith<NoSuchElementException> {
            env.handler.listTailscaleDevices(query = null, onlineOnly = false)
        }
        assertFailsWith<NoSuchElementException> {
            env.handler.probeTailscaleDevice("mac")
        }
        assertFailsWith<NoSuchElementException> {
            env.handler.setTailscaleEnabled(enabled = true, standaloneOnly = true)
        }
        assertFailsWith<NoSuchElementException> {
            env.handler.setTailscaleRouting(exitNode = "mac", exitNodeAllowLan = true, acceptRoutes = true, routes = listOf("10.0.0.0/24"))
        }

        assertEquals("false", env.prefs[StorageKeys.TAILSCALE_FEATURE_ENABLED])
        assertEquals("false", env.prefs[StorageKeys.TAILSCALE_ENABLED])
        assertNull(env.prefs[StorageKeys.TAILSCALE_EXIT_NODE])
        assertEquals(0, env.syncCount)
    }

    @Test
    fun signingOutInProgressBlocksMutations() = runBlocking<Unit> {
        val env = Fixture(
            prefs = mutableMapOf(StorageKeys.TAILSCALE_FEATURE_ENABLED to "true"),
            signingOut = true,
        )
        assertFailsWith<IllegalArgumentException> {
            env.handler.setTailscaleEnabled(enabled = true, standaloneOnly = null)
        }
        assertFailsWith<IllegalArgumentException> {
            env.handler.setTailscaleRouting(exitNode = "mac", exitNodeAllowLan = null, acceptRoutes = null, routes = null)
        }
        assertEquals(0, env.syncCount)
    }

    @Test
    fun listTailscaleDevicesFiltersByOnlineStateAndQuery() = runBlocking<Unit> {
        val env = Fixture(
            prefs = mutableMapOf(StorageKeys.TAILSCALE_FEATURE_ENABLED to "true"),
            runtime = TailscaleStatus(
                phase = TailscalePhase.Connected,
                devices = persistentListOf(
                    TailscaleDevice("n1", "Home-Mac", "100.64.0.2", "home-mac.tail.ts.net", "macOS", true),
                    TailscaleDevice("n2", "Home-NAS", "100.64.0.3", "home-nas.tail.ts.net", "linux", false),
                    TailscaleDevice("n3", "AppleTV", "100.64.0.4", "appletv.tail.ts.net", "tvOS", null),
                ),
            ),
        )

        val all = env.handler.listTailscaleDevices(query = null, onlineOnly = false)
        assertEquals(listOf("online", "offline", "unknown"), all.map { it.online })

        val online = env.handler.listTailscaleDevices(query = null, onlineOnly = true)
        assertEquals(listOf("Home-Mac"), online.map { it.name })

        val byIp = env.handler.listTailscaleDevices(query = "100.64.0.3", onlineOnly = false)
        assertEquals(listOf("Home-NAS"), byIp.map { it.name })

        val byOs = env.handler.listTailscaleDevices(query = "macos", onlineOnly = false)
        assertEquals(listOf("Home-Mac"), byOs.map { it.name })

        env.runtime = TailscaleStatus(phase = TailscalePhase.Connected, devices = null)
        assertFailsWith<NoSuchElementException> {
            env.handler.listTailscaleDevices(query = null, onlineOnly = false)
        }

        env.runtime = TailscaleStatus(phase = TailscalePhase.Connecting)
        assertFailsWith<NoSuchElementException> {
            env.handler.listTailscaleDevices(query = null, onlineOnly = false)
        }
    }

    @Test
    fun probeTailscaleDeviceResolvesTargetsAndDistinguishesStaleVsCallerCancellation() = runBlocking<Unit> {
        val mac = TailscaleDevice("n1", "Home-Mac", "100.64.0.2", "home-mac.tail.ts.net", "macOS", true)
        val nas = TailscaleDevice("n2", "Home-NAS", "100.64.0.3", "home-nas.tail.ts.net", "linux", true)
        val env = Fixture(
            prefs = mutableMapOf(StorageKeys.TAILSCALE_FEATURE_ENABLED to "true"),
            runtime = TailscaleStatus(
                phase = TailscalePhase.Connected,
                generation = 7L,
                devices = persistentListOf(mac, nas),
            ),
        )

        env.probeHandler = { device, isCurrent ->
            assertTrue(isCurrent())
            if (device.id == "n1") 18L else null
        }

        val reachable = env.handler.probeTailscaleDevice("home-mac.tail.ts.net.")
        assertEquals("n1", reachable.deviceId)
        assertTrue(reachable.reachable)
        assertEquals(18L, reachable.delayMs)

        val unreachable = env.handler.probeTailscaleDevice("100.64.0.3")
        assertEquals("n2", unreachable.deviceId)
        assertFalse(unreachable.reachable)
        assertEquals(-1L, unreachable.delayMs)

        // Ambiguous partial match ("Home") must fail with InvalidArgument so caller picks an exact target.
        assertFailsWith<IllegalArgumentException> {
            env.handler.probeTailscaleDevice("Home")
        }

        // Unambiguous partial match ("NAS") resolves cleanly.
        assertEquals("n2", env.handler.probeTailscaleDevice("NAS").deviceId)

        // Dot-only selectors must not match empty dnsName or every device via empty substring.
        env.runtime = env.runtime.copy(
            devices = persistentListOf(
                mac,
                TailscaleDevice("n3", "NoDnsPeer", "100.64.0.9", "", "linux", true),
            ),
        )
        assertFailsWith<NoSuchElementException> { env.handler.probeTailscaleDevice(".") }
        assertFailsWith<NoSuchElementException> { env.handler.probeTailscaleDevice("...") }

        // Stale device cancellation from native probe translates to ElementNotFound.
        env.probeHandler = { _, _ -> throw CancellationException("Tailscale device changed") }
        assertFailsWith<NoSuchElementException> {
            env.handler.probeTailscaleDevice("Home-Mac")
        }

        // Caller coroutine cancellation must propagate as CancellationException, not ElementNotFound.
        env.probeHandler = { _, _ -> awaitCancellation() }
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            env.handler.probeTailscaleDevice("Home-Mac")
        }
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
    }

    @Test
    fun setTailscaleEnabledHandlesConnectModesPermissionsAndDisconnect() = runBlocking<Unit> {
        val env = Fixture(
            prefs = mutableMapOf(
                StorageKeys.TAILSCALE_FEATURE_ENABLED to "true",
                StorageKeys.TAILSCALE_ENABLED to "false",
                StorageKeys.TAILSCALE_ONLY to "false",
            ),
        )

        env.connectOutcome = ExternalProxyOutcome.NeedVpnPermission("@tailscale")
        val needPerm = env.handler.setTailscaleEnabled(enabled = true, standaloneOnly = true)
        assertEquals("permission_required", needPerm.state)
        assertEquals("@tailscale", env.lastPermissionSessionId)
        assertEquals("true", env.prefs[StorageKeys.TAILSCALE_ENABLED])
        assertEquals("true", env.prefs[StorageKeys.TAILSCALE_ONLY])
        assertEquals(1, env.syncCount)

        // Already enabled + NeedsLogin returns login_required with Mishka launch intent.
        env.connectOutcome = ExternalProxyOutcome.AlreadyRunning
        env.runtime = TailscaleStatus(phase = TailscalePhase.NeedsLogin)
        val needLogin = env.handler.setTailscaleEnabled(enabled = true, standaloneOnly = null)
        assertEquals("login_required", needLogin.state)
        assertEquals(1, env.mainIntentRequests)
        assertFalse(env.lastConnectChanged)

        // Switching standaloneOnly while already enabled triggers reload with configChanged = true.
        env.connectOutcome = ExternalProxyOutcome.Restarted
        val reloaded = env.handler.setTailscaleEnabled(enabled = true, standaloneOnly = false)
        assertEquals("restarting", reloaded.state)
        assertTrue(env.lastConnectChanged)
        assertEquals("false", env.prefs[StorageKeys.TAILSCALE_ONLY])

        // Disconnect in coexisting mode reloads subscription; in standalone mode stops VPN.
        env.disconnectOutcome = ExternalProxyOutcome.Restarted
        val coexistDisconnect = env.handler.setTailscaleEnabled(enabled = false, standaloneOnly = null)
        assertEquals("restarting", coexistDisconnect.state)
        assertEquals("false", env.prefs[StorageKeys.TAILSCALE_ENABLED])

        // Coexisting VPN with Tailscale still active must still disconnect even if pref was already false.
        env.prefs[StorageKeys.TAILSCALE_ENABLED] = "false"
        env.vpn = ProxyServiceStatus(state = ProxyState.Running, standaloneTailscale = false, tailscaleEnabled = true)
        env.disconnectOutcome = ExternalProxyOutcome.Restarted
        val driftDisconnect = env.handler.setTailscaleEnabled(enabled = false, standaloneOnly = null)
        assertEquals("restarting", driftDisconnect.state)

        env.prefs[StorageKeys.TAILSCALE_ENABLED] = "true"
        env.vpn = ProxyServiceStatus(state = ProxyState.Running, standaloneTailscale = true, tailscaleEnabled = true)
        env.disconnectOutcome = ExternalProxyOutcome.Stopped
        val standaloneDisconnect = env.handler.setTailscaleEnabled(enabled = false, standaloneOnly = null)
        assertEquals("stopping", standaloneDisconnect.state)

        // StartRejected rolls back persisted enable/standaloneOnly flags.
        env.prefs[StorageKeys.TAILSCALE_ENABLED] = "false"
        env.prefs[StorageKeys.TAILSCALE_ONLY] = "false"
        env.connectOutcome = ExternalProxyOutcome.StartRejected
        assertFailsWith<NoSuchElementException> {
            env.handler.setTailscaleEnabled(enabled = true, standaloneOnly = true)
        }
        assertEquals("false", env.prefs[StorageKeys.TAILSCALE_ENABLED])
        assertEquals("false", env.prefs[StorageKeys.TAILSCALE_ONLY])
    }

    @Test
    fun connectReloadReconcilesRunningDriftAndErrorRetry() {
        val runningCoexist = ProxyServiceStatus(
            state = ProxyState.Running,
            standaloneTailscale = false,
            tailscaleEnabled = true,
        )
        // Steady connected or waiting for login in matching mode does not reload.
        assertFalse(needsTailscaleConnectReload(runningCoexist, TailscalePhase.Connected, "sub-1", configChanged = false))
        assertFalse(needsTailscaleConnectReload(runningCoexist, TailscalePhase.NeedsLogin, "sub-1", configChanged = false))

        // Tailscale Error or Stopped while VPN is Running triggers reconnect reload.
        assertTrue(needsTailscaleConnectReload(runningCoexist, TailscalePhase.Error, "sub-1", configChanged = false))
        assertTrue(needsTailscaleConnectReload(runningCoexist, TailscalePhase.Stopped, "sub-1", configChanged = false))

        // Mode drift (want standalone, running coexist) or tailscaleEnabled=false triggers reload.
        assertTrue(
            needsTailscaleConnectReload(
                runningCoexist,
                TailscalePhase.Connected,
                ProxyServiceController.STANDALONE_ID,
                configChanged = false,
            ),
        )
        assertTrue(
            needsTailscaleConnectReload(
                runningCoexist.copy(tailscaleEnabled = false),
                TailscalePhase.Stopped,
                "sub-1",
                configChanged = false,
            ),
        )

        // While Starting with no config change, do not spuriously schedule another reload.
        assertFalse(
            needsTailscaleConnectReload(
                ProxyServiceStatus(state = ProxyState.Starting),
                TailscalePhase.Stopped,
                "sub-1",
                configChanged = false,
            ),
        )
        assertTrue(
            needsTailscaleConnectReload(
                ProxyServiceStatus(state = ProxyState.Starting),
                TailscalePhase.Stopped,
                "sub-1",
                configChanged = true,
            ),
        )
    }

    @Test
    fun setTailscaleRoutingValidatesAtomicallyAndOnlyRestartsWhenEnabledAndChanged() = runBlocking<Unit> {
        val env = Fixture(
            prefs = mutableMapOf(
                StorageKeys.TAILSCALE_FEATURE_ENABLED to "true",
                StorageKeys.TAILSCALE_ENABLED to "true",
                StorageKeys.TAILSCALE_AUTH_KEY to "tskey-keep-untouched",
                StorageKeys.TAILSCALE_CONTROL_URL to "https://control.keep.example",
                StorageKeys.TAILSCALE_EXIT_NODE to "old-exit",
                StorageKeys.TAILSCALE_EXIT_NODE_ALLOW_LAN to "false",
                StorageKeys.TAILSCALE_ACCEPT_ROUTES to "true",
                StorageKeys.TAILSCALE_ROUTES to "192.168.1.0/24",
            ),
        )

        // Invalid CIDR must fail before mutating exitNode or any other key.
        assertFailsWith<IllegalArgumentException> {
            env.handler.setTailscaleRouting(
                exitNode = "new-exit",
                exitNodeAllowLan = true,
                acceptRoutes = false,
                routes = listOf("10.0.0.0/24", "not-a-cidr"),
            )
        }
        assertEquals("old-exit", env.prefs[StorageKeys.TAILSCALE_EXIT_NODE])
        assertEquals("false", env.prefs[StorageKeys.TAILSCALE_EXIT_NODE_ALLOW_LAN])
        assertEquals("true", env.prefs[StorageKeys.TAILSCALE_ACCEPT_ROUTES])
        assertEquals("192.168.1.0/24", env.prefs[StorageKeys.TAILSCALE_ROUTES])
        assertEquals(0, env.restartCount)

        // Valid update normalizes host bits, deduplicates CIDRs, and triggers restart.
        val updated = env.handler.setTailscaleRouting(
            exitNode = "auto:any",
            exitNodeAllowLan = true,
            acceptRoutes = null,
            routes = listOf("192.168.10.9/24", "192.168.10.20/24", "10.0.0.1/8"),
        )
        assertEquals("auto:any", updated.exitNode)
        assertTrue(updated.exitNodeAllowLan)
        assertTrue(updated.acceptRoutes)
        assertEquals(listOf("192.168.10.0/24", "10.0.0.0/8"), updated.routes)
        assertTrue(updated.restartedProxy)
        assertEquals(1, env.restartCount)
        assertEquals("tskey-keep-untouched", env.prefs[StorageKeys.TAILSCALE_AUTH_KEY])
        assertEquals("https://control.keep.example", env.prefs[StorageKeys.TAILSCALE_CONTROL_URL])

        // Clearing exitNode ("") and routes (emptyList()) while disabled persists without restarting.
        env.prefs[StorageKeys.TAILSCALE_ENABLED] = "false"
        val cleared = env.handler.setTailscaleRouting(
            exitNode = "",
            exitNodeAllowLan = null,
            acceptRoutes = false,
            routes = emptyList(),
        )
        assertEquals("", cleared.exitNode)
        assertTrue(cleared.exitNodeAllowLan)
        assertFalse(cleared.acceptRoutes)
        assertEquals(emptyList(), cleared.routes)
        assertFalse(cleared.restartedProxy)
        assertEquals(1, env.restartCount)

        // Control characters in exitNode are rejected.
        assertFailsWith<IllegalArgumentException> {
            env.handler.setTailscaleRouting(exitNode = "bad\nnode", exitNodeAllowLan = null, acceptRoutes = null, routes = null)
        }
    }

    private class Fixture(
        val prefs: MutableMap<String, String> = mutableMapOf(),
        var signingOut: Boolean = false,
        var hasSavedIdentity: Boolean = false,
        var runtime: TailscaleStatus = TailscaleStatus(),
        var exit: TailscaleExitStatus = TailscaleExitStatus(),
        var vpn: ProxyServiceStatus = ProxyServiceStatus(),
    ) {
        var syncCount = 0
        var restartCount = 0
        var mainIntentRequests = 0
        var lastPermissionSessionId: String? = null
        var lastConnectChanged = false
        var connectOutcome: ExternalProxyOutcome = ExternalProxyOutcome.Started
        var disconnectOutcome: ExternalProxyOutcome = ExternalProxyOutcome.Stopped
        var probeHandler: suspend (TailscaleDevice, () -> Boolean) -> Long? = { _, _ -> 10L }

        val handler = TailscaleAppFunctionHandler(
            readString = { key, default -> prefs[key] ?: default },
            writeString = { key, value -> prefs[key] = value },
            isFeatureEnabled = { prefs[StorageKeys.TAILSCALE_FEATURE_ENABLED] == "true" },
            isSigningOut = { signingOut },
            hasSavedIdentity = { hasSavedIdentity },
            syncSettings = { syncCount++ },
            runtimeState = { runtime },
            exitState = { exit },
            vpnStatus = { vpn },
            connectTailscale = { changed ->
                lastConnectChanged = changed
                connectOutcome
            },
            disconnectTailscale = { disconnectOutcome },
            restartWhenReady = {
                restartCount++
                true
            },
            probeDevice = { device, isCurrent -> probeHandler(device, isCurrent) },
            parseRoutes = ::parseJvmNumericRoutes,
            createVpnPermissionIntent = { sessionId ->
                lastPermissionSessionId = sessionId
                null
            },
            createMainActivityIntent = {
                mainIntentRequests++
                null
            },
            elementNotFound = ::NoSuchElementException,
            invalidArgument = ::IllegalArgumentException,
        )
    }

    private companion object {
        private val separator = Regex("[,;\\s]+")
        private val ipv4Pattern = Regex("""\d{1,3}(\.\d{1,3}){3}""")

        fun parseJvmNumericRoutes(value: String): List<String>? {
            if (value.isBlank()) return emptyList()
            return value.trim().split(separator).map { cidr ->
                val host = cidr.substringBefore('/')
                val prefix = cidr.substringAfter('/', "").toIntOrNull() ?: return null
                if ('%' in host) return null
                val address = when {
                    ':' in host -> runCatching { InetAddress.getByName(host) as? Inet6Address }.getOrNull() ?: return null
                    ipv4Pattern.matches(host) -> runCatching { InetAddress.getByName(host) as? Inet4Address }.getOrNull() ?: return null
                    else -> return null
                }
                val maxBits = if (address is Inet6Address) 128 else 32
                if (prefix !in 1..maxBits) return null
                val bytes = address.address
                for (i in prefix / 8 until bytes.size) {
                    val networkBits = (prefix - i * 8).coerceAtLeast(0)
                    bytes[i] = (bytes[i].toInt() and (0xff shl (8 - networkBits))).toByte()
                }
                "${InetAddress.getByAddress(bytes).hostAddress}/$prefix"
            }.distinct()
        }
    }
}
