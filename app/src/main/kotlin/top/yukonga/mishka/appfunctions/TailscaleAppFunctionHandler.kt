package top.yukonga.mishka.appfunctions

import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import androidx.appfunctions.AppFunctionElementNotFoundException
import androidx.appfunctions.AppFunctionInvalidArgumentException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import top.yukonga.mishka.platform.ExternalProxyOutcome
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProxyServiceController
import top.yukonga.mishka.platform.ProxyServiceStatus
import top.yukonga.mishka.platform.ProxyState
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.mishka.platform.TailscaleDevice
import top.yukonga.mishka.platform.TailscaleExitPhase
import top.yukonga.mishka.platform.TailscaleExitStatus
import top.yukonga.mishka.platform.TailscalePhase
import top.yukonga.mishka.platform.TailscaleRuntime
import top.yukonga.mishka.platform.TailscaleStatus
import top.yukonga.mishka.service.EmbeddedVpnNative
import top.yukonga.mishka.service.RuntimeOverrideBuilder
import top.yukonga.mishka.viewmodel.TailscaleSettingsViewModel

/**
 * 托管 Tailscale 组网的 AppFunctions 实现。
 *
 * 严格隔离身份与控制面：不读写 authKey / controlUrl，不暴露登录 URL，不提供退出登录，
 * 也不允许通过 AppFunctions 静默打开「设置 → 通用」中的 Tailscale 总开关。
 */
internal class TailscaleAppFunctionHandler(
    private val readString: (key: String, default: String) -> String,
    private val writeString: (key: String, value: String) -> Unit,
    private val isFeatureEnabled: () -> Boolean,
    private val isSigningOut: () -> Boolean,
    private val hasSavedIdentity: () -> Boolean,
    private val syncSettings: () -> Unit,
    private val runtimeState: () -> TailscaleStatus,
    private val exitState: () -> TailscaleExitStatus,
    private val vpnStatus: () -> ProxyServiceStatus,
    private val connectTailscale: (configChanged: Boolean) -> ExternalProxyOutcome,
    private val disconnectTailscale: () -> ExternalProxyOutcome,
    private val restartWhenReady: () -> Boolean,
    private val probeDevice: suspend (TailscaleDevice, () -> Boolean) -> Long?,
    private val parseRoutes: (String) -> List<String>?,
    private val createVpnPermissionIntent: (String) -> PendingIntent?,
    private val createMainActivityIntent: () -> PendingIntent?,
    private val elementNotFound: (String) -> Throwable = ::AppFunctionElementNotFoundException,
    private val invalidArgument: (String) -> Throwable = ::AppFunctionInvalidArgumentException,
) {
    constructor(
        storage: PlatformStorage,
        serviceController: ProxyServiceController,
        tailscaleViewModel: TailscaleSettingsViewModel,
        createVpnPermissionIntent: (String) -> PendingIntent,
        createMainActivityIntent: () -> PendingIntent,
    ) : this(
        readString = storage::getString,
        writeString = storage::putString,
        isFeatureEnabled = serviceController::isTailscaleFeatureEnabled,
        isSigningOut = { tailscaleViewModel.signingOut.value },
        hasSavedIdentity = serviceController::hasSavedTailscaleIdentity,
        syncSettings = tailscaleViewModel::reload,
        runtimeState = { TailscaleRuntime.state.value },
        exitState = { TailscaleRuntime.exitState.value },
        vpnStatus = { serviceController.status.value },
        connectTailscale = serviceController::connectTailscaleExternal,
        disconnectTailscale = serviceController::disconnectTailscaleExternal,
        restartWhenReady = serviceController::restartWhenReady,
        probeDevice = { device, isCurrent ->
            EmbeddedVpnNative.probeTailscaleDevice(device.id, device.address, isCurrent)
        },
        parseRoutes = RuntimeOverrideBuilder::parseTailscaleRoutes,
        createVpnPermissionIntent = createVpnPermissionIntent,
        createMainActivityIntent = createMainActivityIntent,
    )

    suspend fun getTailscaleStatus(): TailscaleStatusSummary = withContext(Dispatchers.IO) {
        val status = runtimeState()
        val exit = exitState()
        val vpn = vpnStatus()
        TailscaleStatusSummary(
            featureEnabled = isFeatureEnabled(),
            enabled = readString(StorageKeys.TAILSCALE_ENABLED, "false") == "true",
            standaloneOnly = readString(StorageKeys.TAILSCALE_ONLY, "false") == "true",
            phase = status.phase.toWireValue(),
            vpnState = vpn.state.name.lowercase(),
            runningStandalone = vpn.standaloneTailscale,
            hasSavedIdentity = hasSavedIdentity(),
            selfAddress = status.selfAddress,
            exitNodeConfigured = readString(StorageKeys.TAILSCALE_EXIT_NODE, "").trim(),
            exitNodePhase = exit.phase.toWireValue(),
            exitNodeActive = exit.node.orEmpty(),
            exitNodeAllowLan = readString(StorageKeys.TAILSCALE_EXIT_NODE_ALLOW_LAN, "false") == "true",
            acceptRoutes = readString(StorageKeys.TAILSCALE_ACCEPT_ROUTES, "true") == "true",
            routes = parseRoutes(readString(StorageKeys.TAILSCALE_ROUTES, "")).orEmpty(),
            magicDnsSuffix = readString(StorageKeys.TAILSCALE_MAGIC_DNS_SUFFIX, "ts.net").trim(),
            authorizationIntent = if (status.phase == TailscalePhase.NeedsLogin) createMainActivityIntent() else null,
        )
    }

    suspend fun listTailscaleDevices(
        query: String?,
        onlineOnly: Boolean,
    ): List<TailscaleDeviceItem> = withContext(Dispatchers.IO) {
        requireFeatureEnabled()
        val devices = requireConnectedDevices().second
        val filter = query?.trim().orEmpty()
        devices.asSequence()
            .filter { !onlineOnly || it.online == true }
            .filter { device ->
                filter.isEmpty() ||
                    device.name.contains(filter, ignoreCase = true) ||
                    device.address.contains(filter, ignoreCase = true) ||
                    device.dnsName.contains(filter, ignoreCase = true) ||
                    device.os.contains(filter, ignoreCase = true) ||
                    device.id.equals(filter, ignoreCase = true)
            }
            .map { it.toAppFunctionItem() }
            .toList()
    }

    suspend fun probeTailscaleDevice(deviceNameOrAddress: String): TailscaleProbeResult = withContext(Dispatchers.IO) {
        requireFeatureEnabled()
        val selector = deviceNameOrAddress.trim()
        if (selector.isEmpty()) {
            throw invalidArgument("deviceNameOrAddress must not be empty.")
        }
        val (snapshot, devices) = requireConnectedDevices()
        val target = resolveDevice(selector, devices)
        val generation = snapshot.generation
        val delay = try {
            probeDevice(target) {
                val current = runtimeState()
                current.phase == TailscalePhase.Connected &&
                    current.generation == generation &&
                    current.devices?.any { it.id == target.id && it.address == target.address } == true
            }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw elementNotFound(
                "Tailscale device '${target.name}' changed or disconnected during probe.",
            )
        }
        TailscaleProbeResult(
            deviceId = target.id,
            deviceName = target.name,
            address = target.address,
            reachable = delay != null,
            delayMs = delay ?: -1L,
        )
    }

    suspend fun setTailscaleEnabled(
        enabled: Boolean,
        standaloneOnly: Boolean?,
    ): ProxyActionResult = withContext(Dispatchers.IO) {
        requireFeatureEnabled()
        requireNotSigningOut()

        val previousEnabled = readString(StorageKeys.TAILSCALE_ENABLED, "false") == "true"
        val previousOnly = readString(StorageKeys.TAILSCALE_ONLY, "false") == "true"
        val targetOnly = standaloneOnly ?: previousOnly

        var changed = false
        if (enabled != previousEnabled) {
            writeString(StorageKeys.TAILSCALE_ENABLED, enabled.toString())
            changed = true
        }
        if (targetOnly != previousOnly) {
            writeString(StorageKeys.TAILSCALE_ONLY, targetOnly.toString())
            changed = true
        }
        if (changed) syncSettings()

        if (!enabled) {
            val currentVpn = vpnStatus()
            if (!previousEnabled && !currentVpn.standaloneTailscale && !currentVpn.tailscaleEnabled) {
                return@withContext ProxyActionResult("stopped", "Tailscale is already disabled.", null)
            }
            return@withContext when (disconnectTailscale()) {
                ExternalProxyOutcome.Stopped ->
                    ProxyActionResult("stopping", "Disconnected Tailscale and requested VPN stop.", null)

                ExternalProxyOutcome.Restarted ->
                    ProxyActionResult("restarting", "Disconnected Tailscale and scheduled subscription reload.", null)

                ExternalProxyOutcome.Busy -> ProxyActionResult(
                    state = vpnStatus().state.name.lowercase(),
                    message = "Saved Tailscale disabled state while VPN is transitioning.",
                    authorizationIntent = null,
                )

                ExternalProxyOutcome.NotRunning,
                ExternalProxyOutcome.AlreadyRunning,
                ExternalProxyOutcome.Started,
                ExternalProxyOutcome.StartRejected,
                is ExternalProxyOutcome.NeedVpnPermission ->
                    ProxyActionResult("stopped", "Disabled Tailscale.", null)
            }
        }

        fun rollbackConnectPrefs() {
            if (!changed) return
            writeString(StorageKeys.TAILSCALE_ENABLED, previousEnabled.toString())
            writeString(StorageKeys.TAILSCALE_ONLY, previousOnly.toString())
            syncSettings()
        }

        val outcome = try {
            connectTailscale(changed)
        } catch (_: ForegroundServiceStartNotAllowedException) {
            rollbackConnectPrefs()
            return@withContext ProxyActionResult(
                state = "launch_required",
                message = "Background foreground service start is restricted; open Mishka to connect Tailscale.",
                authorizationIntent = createMainActivityIntent(),
            )
        }
        when (outcome) {
            ExternalProxyOutcome.AlreadyRunning -> {
                if (runtimeState().phase == TailscalePhase.NeedsLogin) {
                    ProxyActionResult(
                        state = "login_required",
                        message = "Tailscale is waiting for browser sign-in in Mishka.",
                        authorizationIntent = createMainActivityIntent(),
                    )
                } else {
                    ProxyActionResult("running", "Tailscale is already enabled on the active VPN session.", null)
                }
            }

            ExternalProxyOutcome.Started ->
                ProxyActionResult("starting", "Tailscale connection requested.", null)

            ExternalProxyOutcome.Restarted ->
                ProxyActionResult("restarting", "Updated Tailscale mode and scheduled VPN session reload.", null)

            ExternalProxyOutcome.Busy -> {
                val state = vpnStatus().state
                ProxyActionResult(
                    state = state.name.lowercase(),
                    message = if (state == ProxyState.Starting && !changed) {
                        "Tailscale connection is already starting."
                    } else {
                        "Saved Tailscale settings while VPN is transitioning state."
                    },
                    authorizationIntent = null,
                )
            }

            is ExternalProxyOutcome.NeedVpnPermission -> ProxyActionResult(
                state = "permission_required",
                message = "VPN permission is required before starting Mishka.",
                authorizationIntent = createVpnPermissionIntent(outcome.subscriptionId),
            )

            ExternalProxyOutcome.StartRejected -> {
                rollbackConnectPrefs()
                throw elementNotFound("Tailscale cannot start right now. Check Mishka settings.")
            }

            ExternalProxyOutcome.NotRunning,
            ExternalProxyOutcome.Stopped ->
                ProxyActionResult("stopped", "VPN service is stopped.", null)
        }
    }

    suspend fun setTailscaleRouting(
        exitNode: String?,
        exitNodeAllowLan: Boolean?,
        acceptRoutes: Boolean?,
        routes: List<String>?,
    ): TailscaleRoutingConfig = withContext(Dispatchers.IO) {
        requireFeatureEnabled()
        requireNotSigningOut()

        val previousExitNode = readString(StorageKeys.TAILSCALE_EXIT_NODE, "").trim()
        val previousAllowLan = readString(StorageKeys.TAILSCALE_EXIT_NODE_ALLOW_LAN, "false") == "true"
        val previousAcceptRoutes = readString(StorageKeys.TAILSCALE_ACCEPT_ROUTES, "true") == "true"
        val previousRoutesRaw = readString(StorageKeys.TAILSCALE_ROUTES, "").trim()
        val previousRoutes = parseRoutes(previousRoutesRaw).orEmpty()

        val nextExitNode = if (exitNode != null) {
            val trimmed = exitNode.trim()
            if (trimmed.any(Char::isISOControl)) {
                throw invalidArgument("exitNode contains invalid control characters.")
            }
            trimmed
        } else {
            previousExitNode
        }
        val nextAllowLan = exitNodeAllowLan ?: previousAllowLan
        val nextAcceptRoutes = acceptRoutes ?: previousAcceptRoutes
        val nextRoutes = if (routes != null) {
            validateAndNormalizeRoutes(routes)
        } else {
            previousRoutes
        }
        val nextRoutesRaw = if (routes != null) nextRoutes.joinToString("\n") else previousRoutesRaw

        var changed = false
        if (nextExitNode != previousExitNode) {
            writeString(StorageKeys.TAILSCALE_EXIT_NODE, nextExitNode)
            changed = true
        }
        if (nextAllowLan != previousAllowLan) {
            writeString(StorageKeys.TAILSCALE_EXIT_NODE_ALLOW_LAN, nextAllowLan.toString())
            changed = true
        }
        if (nextAcceptRoutes != previousAcceptRoutes) {
            writeString(StorageKeys.TAILSCALE_ACCEPT_ROUTES, nextAcceptRoutes.toString())
            changed = true
        }
        if (routes != null && nextRoutesRaw != previousRoutesRaw) {
            writeString(StorageKeys.TAILSCALE_ROUTES, nextRoutesRaw)
            changed = true
        }

        if (changed) syncSettings()
        val tailscaleEnabled = readString(StorageKeys.TAILSCALE_ENABLED, "false") == "true"
        val restarted = changed && tailscaleEnabled && restartWhenReady()

        TailscaleRoutingConfig(
            exitNode = nextExitNode,
            exitNodeAllowLan = nextAllowLan,
            acceptRoutes = nextAcceptRoutes,
            routes = nextRoutes,
            restartedProxy = restarted,
        )
    }

    private fun requireFeatureEnabled() {
        if (!isFeatureEnabled()) {
            throw elementNotFound(
                "Tailscale is disabled in Mishka General settings. Enable it in Mishka first.",
            )
        }
    }

    private fun requireNotSigningOut() {
        if (isSigningOut()) {
            throw invalidArgument("Tailscale sign-out is in progress. Try again once it finishes.")
        }
    }

    private fun requireConnectedDevices(): Pair<TailscaleStatus, List<TailscaleDevice>> {
        val status = runtimeState()
        if (status.phase != TailscalePhase.Connected) {
            throw elementNotFound(
                "Tailscale is not connected (current phase: ${status.phase.toWireValue()}). Connect Tailscale first.",
            )
        }
        val devices = status.devices
            ?: throw elementNotFound("Tailscale peer list is still loading. Try again shortly.")
        return status to devices
    }

    private fun resolveDevice(selector: String, devices: List<TailscaleDevice>): TailscaleDevice {
        val normalizedDns = selector.trimEnd('.')
        devices.firstOrNull { it.id == selector }?.let { return it }
        devices.firstOrNull { it.address.equals(selector, ignoreCase = true) }?.let { return it }
        if (normalizedDns.isNotEmpty()) {
            devices.firstOrNull {
                it.dnsName.isNotEmpty() && it.dnsName.trimEnd('.').equals(normalizedDns, ignoreCase = true)
            }?.let { return it }
        }
        val exactNames = devices.filter { it.name.equals(selector, ignoreCase = true) }
        if (exactNames.size == 1) return exactNames.single()
        if (exactNames.size > 1) {
            throw invalidArgument(
                "Multiple Tailscale devices share the name '$selector': ${exactNames.joinToString { "${it.name} (${it.address})" }}. Specify an IP address or ID.",
            )
        }
        val partial = devices.filter {
            it.name.contains(selector, ignoreCase = true) ||
                (normalizedDns.isNotEmpty() && it.dnsName.contains(normalizedDns, ignoreCase = true))
        }
        return when (partial.size) {
            1 -> partial.single()
            0 -> throw elementNotFound(
                "Tailscale device '$selector' not found. Call listTailscaleDevices first.",
            )

            else -> throw invalidArgument(
                "Multiple Tailscale devices match '$selector': ${partial.joinToString { "${it.name} (${it.address})" }}. Specify an exact name or IP address.",
            )
        }
    }

    private fun validateAndNormalizeRoutes(routes: List<String>): List<String> {
        val normalized = LinkedHashSet<String>()
        for (raw in routes) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                throw invalidArgument("Subnet route entries must not be blank.")
            }
            val parsed = parseRoutes(trimmed)
            if (parsed == null || parsed.size != 1) {
                throw invalidArgument(
                    "Invalid subnet CIDR '$raw'. Expected a single IPv4 or IPv6 CIDR such as 192.168.1.0/24.",
                )
            }
            normalized += parsed.single()
        }
        return normalized.toList()
    }

    private fun TailscaleDevice.toAppFunctionItem() = TailscaleDeviceItem(
        id = id,
        name = name,
        address = address,
        dnsName = dnsName,
        os = os,
        online = when (online) {
            true -> "online"
            false -> "offline"
            null -> "unknown"
        },
    )

    private fun TailscalePhase.toWireValue(): String = when (this) {
        TailscalePhase.Stopped -> "stopped"
        TailscalePhase.Connecting -> "connecting"
        TailscalePhase.NeedsLogin -> "needs_login"
        TailscalePhase.Connected -> "connected"
        TailscalePhase.Error -> "error"
    }

    private fun TailscaleExitPhase.toWireValue(): String = when (this) {
        TailscaleExitPhase.Inactive -> "inactive"
        TailscaleExitPhase.Pending -> "pending"
        TailscaleExitPhase.Active -> "active"
        TailscaleExitPhase.Error -> "error"
    }
}
