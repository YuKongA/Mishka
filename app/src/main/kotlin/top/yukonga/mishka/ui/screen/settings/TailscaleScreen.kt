package top.yukonga.mishka.ui.screen.settings

import android.Manifest
import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.CapturedAnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import top.yukonga.mishka.R
import top.yukonga.mishka.platform.ProxyState
import top.yukonga.mishka.platform.TailscaleDevice
import top.yukonga.mishka.platform.TailscaleExitPhase
import top.yukonga.mishka.platform.TailscaleExitStatus
import top.yukonga.mishka.platform.TailscalePhase
import top.yukonga.mishka.platform.TailscaleStatus
import top.yukonga.mishka.service.RuntimeOverrideBuilder
import top.yukonga.mishka.ui.component.AdaptiveTopAppBar
import top.yukonga.mishka.ui.component.AppSymbols
import top.yukonga.mishka.ui.component.CardItem
import top.yukonga.mishka.ui.component.GlassDialogTextButton
import top.yukonga.mishka.ui.component.TopBarIconButton
import top.yukonga.mishka.ui.component.blur.BlurredBar
import top.yukonga.mishka.ui.component.blur.LocalPageBackdrop
import top.yukonga.mishka.ui.component.blur.PageBackdropBox
import top.yukonga.mishka.ui.component.blur.rememberBlurBackdrop
import top.yukonga.mishka.ui.component.groupedCardItems
import top.yukonga.mishka.ui.component.overScrollVertical
import top.yukonga.mishka.ui.platform.setPlainText
import top.yukonga.mishka.ui.theme.RunState
import top.yukonga.mishka.ui.theme.StatusColors
import top.yukonga.mishka.ui.util.horizontalCutoutPadding
import top.yukonga.mishka.viewmodel.TailscaleSetting
import top.yukonga.mishka.viewmodel.TailscaleSettingsViewModel
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.squircle.squircleBackground
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import java.net.URI
import java.net.URISyntaxException

@Composable
internal fun TailscaleScreen(
    viewModel: TailscaleSettingsViewModel,
    onSettings: () -> Unit,
    bottomPadding: Dp,
) {
    val settings by viewModel.state.collectAsStateWithLifecycle()
    val session by viewModel.session.collectAsStateWithLifecycle()
    val exitStatus by viewModel.exitState.collectAsStateWithLifecycle()
    val vpnStatus by viewModel.vpnStatus.collectAsStateWithLifecycle()
    val hasSavedIdentity by viewModel.hasSavedIdentity.collectAsStateWithLifecycle()
    val signingOut by viewModel.signingOut.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel, session.phase, signingOut) { viewModel.refreshSavedIdentity() }
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val requestNetwork = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        viewModel.connect()
    }
    val routeSetting = settings[TailscaleSetting.Routes].orEmpty().takeIf {
        (settings[TailscaleSetting.AcceptRoutes] ?: TailscaleSetting.AcceptRoutes.default) == "true"
    }.orEmpty()
    val subnets = remember(routeSetting) { RuntimeOverrideBuilder.parseTailscaleRoutes(routeSetting).orEmpty() }
    val activeRoutes = vpnStatus.tailscaleRoutes
    val inactiveIpv6 = remember(subnets, activeRoutes, vpnStatus.state, session.phase) {
        if (vpnStatus.state == ProxyState.Running && session.phase == TailscalePhase.Connected) {
            subnets.filter { ':' in it && it !in activeRoutes }.joinToString(", ")
        } else ""
    }
    TailscaleContent(
        enabled = settings[TailscaleSetting.Enabled] == "true",
        session = session,
        exitStatus = exitStatus,
        vpnState = vpnStatus.state,
        configuredSubnets = remember(subnets) { subnets.joinToString(", ") },
        inactiveIpv6 = inactiveIpv6,
        hasSavedIdentity = hasSavedIdentity,
        bottomPadding = bottomPadding,
        onSettings = onSettings,
        onConnect = {
            if (context.canUseTailscaleLocalNetwork()) viewModel.connect()
            else requestNetwork.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        },
        onDisconnect = viewModel::disconnect,
        onOpenLogin = { url ->
            try {
                uriHandler.openUri(url)
                true
            } catch (_: ActivityNotFoundException) {
                false
            } catch (_: IllegalArgumentException) {
                false
            } catch (_: SecurityException) {
                false
            }
        },
        isDeviceCurrent = { device, generation ->
            viewModel.state.value[TailscaleSetting.Enabled] == "true" &&
                viewModel.vpnStatus.value.state != ProxyState.Stopping &&
                viewModel.session.value.contains(device, generation)
        },
        onProbe = viewModel::probeDevice,
    )
}

@Composable
private fun TailscaleContent(
    enabled: Boolean,
    session: TailscaleStatus,
    exitStatus: TailscaleExitStatus,
    vpnState: ProxyState,
    configuredSubnets: String,
    inactiveIpv6: String,
    hasSavedIdentity: Boolean?,
    bottomPadding: Dp,
    onSettings: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onOpenLogin: (String) -> Boolean,
    isDeviceCurrent: (TailscaleDevice, Long) -> Boolean,
    onProbe: suspend (TailscaleDevice, () -> Boolean) -> Long?,
) {
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop()
    var deviceDialog by remember { mutableStateOf<DeviceDialogState?>(null) }
    val phase = when {
        !enabled -> TailscalePhase.Stopped
        vpnState == ProxyState.Starting && session.phase == TailscalePhase.Stopped -> TailscalePhase.Connecting
        vpnState == ProxyState.Error && session.phase == TailscalePhase.Stopped -> TailscalePhase.Error
        else -> session.phase
    }
    val showDevices = phase == TailscalePhase.Connected && vpnState != ProxyState.Stopping
    val devices = session.devices.takeIf { showDevices }
    PageBackdropBox(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            topBar = {
                BlurredBar(backdrop = backdrop, blurActive = backdrop != null) {
                    AdaptiveTopAppBar(
                        title = stringResource(R.string.nav_tailscale),
                        subtitle = stringResource(R.string.tailscale_settings_title),
                        scrollBehavior = scrollBehavior,
                        actions = {
                            TopBarIconButton(
                                onClick = onSettings,
                                glassIcon = AppSymbols.Settings,
                                contentDescription = stringResource(R.string.tailscale_configuration),
                            )
                        },
                    )
                }
            },
        ) { padding ->
            LazyColumn(
                modifier = Modifier.fillMaxSize()
                    .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                    .horizontalCutoutPadding().scrollEndHaptic().overScrollVertical(scrollBehavior)
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
                contentPadding = PaddingValues(top = padding.calculateTopPadding() + 12.dp, bottom = bottomPadding + 12.dp),
            ) {
                item("connection") {
                    TailscaleConnectionCard(
                        phase = phase,
                        selfAddress = session.selfAddress,
                        rawLoginUrl = session.loginUrl,
                        exitStatus = exitStatus,
                        vpnState = vpnState,
                        hasSavedIdentity = hasSavedIdentity,
                        onConnect = onConnect,
                        onDisconnect = onDisconnect,
                        onOpenLogin = onOpenLogin,
                    )
                }
                if (showDevices) {
                    item("devicesTitle") {
                        SmallTitle(
                            text = if (devices == null) stringResource(R.string.tailscale_devices)
                            else pluralStringResource(R.plurals.tailscale_device_count, devices.size, devices.size),
                        )
                    }
                    if (devices.isNullOrEmpty()) {
                        groupedCardItems("deviceMessage", listOf(CardItem("message") {
                            BasicComponent(title = stringResource(
                                if (devices == null) R.string.tailscale_devices_loading else R.string.tailscale_devices_empty,
                            ))
                        }))
                    } else {
                        groupedCardItems("devices", devices.map { device ->
                            CardItem(device.id) {
                                TailscaleDeviceRow(device) {
                                    deviceDialog?.dismiss()
                                    deviceDialog = DeviceDialogState(device, session.generation)
                                }
                            }
                        })
                    }
                }
                if (configuredSubnets.isNotEmpty()) {
                    item("subnetsTitle") { SmallTitle(text = stringResource(R.string.tailscale_routes)) }
                    groupedCardItems("subnets", buildList {
                        add(CardItem("configured") {
                            ArrowPreference(
                                title = stringResource(R.string.tailscale_configured_subnets),
                                summary = configuredSubnets,
                                onClick = onSettings,
                            )
                        })
                        if (inactiveIpv6.isNotEmpty()) {
                            add(CardItem("inactiveIpv6") {
                                BasicComponent(
                                    title = stringResource(R.string.tailscale_ipv6_subnets_inactive),
                                    summary = inactiveIpv6,
                                )
                            })
                        }
                    })
                }
            }
        }
        deviceDialog?.let { dialog ->
            key(dialog) {
                TailscaleDeviceDialog(
                    dialog = dialog,
                    deviceAvailable = showDevices && session.contains(dialog.device, dialog.generation),
                    isDeviceCurrent = { isDeviceCurrent(dialog.device, dialog.generation) },
                    backdrop = LocalPageBackdrop.current,
                    onProbe = onProbe,
                    onDismissFinished = { if (deviceDialog === dialog) deviceDialog = null },
                )
            }
        }
    }
}

private val TailscaleLeadingIcon = Modifier.padding(end = 4.dp).size(28.dp)

@Composable
private fun TailscaleConnectionCard(
    phase: TailscalePhase,
    selfAddress: String,
    rawLoginUrl: String,
    exitStatus: TailscaleExitStatus,
    vpnState: ProxyState,
    hasSavedIdentity: Boolean?,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onOpenLogin: (String) -> Boolean,
) {
    val loginUrl = remember(rawLoginUrl) { browserLoginUrl(rawLoginUrl) }
    var loginOpenFailed by remember(rawLoginUrl) { mutableStateOf(false) }
    val stopping = vpnState == ProxyState.Stopping
    val title = if (stopping) R.string.home_stopping else when (phase) {
        TailscalePhase.Stopped -> R.string.tailscale_status_stopped
        TailscalePhase.Connecting -> R.string.tailscale_status_connecting
        TailscalePhase.NeedsLogin -> R.string.tailscale_login_needed
        TailscalePhase.Connected -> R.string.tailscale_status_connected
        TailscalePhase.Error -> R.string.tailscale_connection_failed
    }
    val summary = if (stopping) null else when (phase) {
        TailscalePhase.Stopped -> when (hasSavedIdentity) {
            true -> R.string.tailscale_status_signed_in
            false -> R.string.tailscale_status_not_signed_in
            null -> null
        }
        TailscalePhase.NeedsLogin -> when {
            loginUrl == null -> R.string.tailscale_login_url_invalid
            loginOpenFailed -> R.string.tailscale_login_open_failed
            else -> R.string.tailscale_status_needs_login
        }
        TailscalePhase.Error -> R.string.tailscale_status_error
        else -> null
    }
    val connectedSummary = selfAddress.takeIf {
        phase == TailscalePhase.Connected && it.isNotBlank()
    }
    val followUpAction = when {
        stopping -> null
        phase == TailscalePhase.NeedsLogin && loginUrl != null -> R.string.tailscale_sign_in
        vpnState == ProxyState.Starting -> null
        phase == TailscalePhase.NeedsLogin || phase == TailscalePhase.Error -> R.string.tailscale_retry
        else -> null
    }
    val powerState = when {
        stopping || phase == TailscalePhase.Connecting || phase == TailscalePhase.NeedsLogin -> RunState.Pending
        phase == TailscalePhase.Connected -> RunState.Running
        else -> RunState.Stopped
    }
    val powerColors = StatusColors.powerButton(powerState)
    val connect = !stopping && phase == TailscalePhase.Stopped
    val colors = MiuixTheme.colorScheme
    val tint = when (phase) {
        TailscalePhase.Connected -> StatusColors.runState(RunState.Running)
        TailscalePhase.Connecting, TailscalePhase.NeedsLogin -> StatusColors.warning
        TailscalePhase.Error -> colors.error
        TailscalePhase.Stopped -> colors.onSurfaceVariantSummary
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            BasicComponent(
                startAction = {
                    Icon(
                        if (connect) AppSymbols.NoNetwork else AppSymbols.Wifi73Bars,
                        contentDescription = null,
                        modifier = TailscaleLeadingIcon,
                        tint = tint,
                    )
                },
                endActions = {
                    IconButton(
                        onClick = if (connect) onConnect else onDisconnect,
                        modifier = Modifier.size(48.dp),
                        enabled = !stopping,
                        backgroundColor = powerColors.container,
                    ) {
                        Icon(
                            imageVector = AppSymbols.Close2,
                            contentDescription = stringResource(
                                when {
                                    stopping -> R.string.home_stopping
                                    connect -> R.string.tailscale_connect
                                    else -> R.string.tailscale_disconnect
                                },
                            ),
                            tint = powerColors.content,
                        )
                    }
                },
            ) {
                // CJK 字体在 20sp/14sp 上自带较大上下留白，负间距抵消多余行距使两行紧贴。
                Column(verticalArrangement = Arrangement.spacedBy((-3).dp)) {
                    Text(
                        text = stringResource(title),
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val description = when {
                        summary != null -> stringResource(summary)
                        connectedSummary != null -> stringResource(R.string.tailscale_local_ip, connectedSummary)
                        else -> null
                    }
                    if (description != null) {
                        Text(
                            text = description,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    if (!stopping && phase != TailscalePhase.Stopped) {
                        val exitDescription = when (exitStatus.phase) {
                            TailscaleExitPhase.Inactive -> null
                            TailscaleExitPhase.Pending -> stringResource(R.string.tailscale_exit_pending)
                            TailscaleExitPhase.Active -> exitStatus.node?.let { stringResource(R.string.home_tailscale_exit_node, it) }
                            TailscaleExitPhase.Error -> stringResource(R.string.tailscale_exit_error)
                        }
                        if (exitDescription != null) {
                            Text(
                                text = exitDescription,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (exitStatus.phase == TailscaleExitPhase.Error) colors.error else colors.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            }
        }
        if (followUpAction != null) {
            TextButton(
                text = stringResource(followUpAction),
                onClick = {
                    if (followUpAction == R.string.tailscale_sign_in && loginUrl != null) {
                        loginOpenFailed = !onOpenLogin(loginUrl)
                    } else {
                        onConnect()
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
    }
}

@Composable
private fun TailscaleDeviceRow(device: TailscaleDevice, onClick: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    val label = when (device.online) {
        true -> R.string.tailscale_device_online
        false -> R.string.tailscale_device_offline
        null -> R.string.tailscale_device_unknown
    }
    val onlineColors = if (device.online == true) StatusColors.onlineBadge() else null
    val tint = onlineColors?.content ?: colors.onSecondaryContainer
    val container = onlineColors?.container ?: colors.secondaryContainer
    BasicComponent(
        title = device.name,
        summary = when {
            device.address.isEmpty() -> device.os.ifEmpty { null }
            device.os.isEmpty() -> device.address
            else -> stringResource(R.string.tailscale_device_summary, device.address, device.os)
        },
        onClick = onClick,
        startAction = {
            Icon(tailscaleDeviceIcon(device.os), contentDescription = null, modifier = TailscaleLeadingIcon, tint = colors.onSurfaceVariantSummary)
        },
        endActions = {
            Text(
                text = stringResource(label),
                style = MiuixTheme.textStyles.body2,
                color = tint,
                modifier = Modifier.squircleBackground(container, 6.dp).padding(horizontal = 8.dp, vertical = 3.dp),
            )
        },
    )
}

private sealed interface ProbeState {
    data object Idle : ProbeState
    data object Testing : ProbeState
    data object Unreachable : ProbeState
    data class Reachable(val delayMillis: Long) : ProbeState
}

private fun TailscaleStatus.contains(device: TailscaleDevice, generation: Long): Boolean =
    phase == TailscalePhase.Connected && this.generation == generation &&
        devices?.any { it.id == device.id && it.address == device.address } == true

@Stable
private class DeviceDialogState(val device: TailscaleDevice, val generation: Long) {
    var open by mutableStateOf(true)
        private set
    var probe by mutableStateOf<ProbeState>(ProbeState.Idle)
        private set
    var displayedProbe by mutableStateOf<ProbeState>(ProbeState.Idle)
    private var probeJob: Job? = null

    fun dismiss() {
        open = false
        probeJob?.cancel()
    }

    fun startProbe(
        scope: CoroutineScope,
        isOpenTarget: () -> Boolean,
        onProbe: suspend (TailscaleDevice, () -> Boolean) -> Long?,
    ) {
        if (!isOpenTarget() || probe == ProbeState.Testing) return
        probe = ProbeState.Testing
        probeJob = scope.launch {
            try {
                val delay = onProbe(device, isOpenTarget)
                ensureActive()
                if (isOpenTarget()) {
                    probe = if (delay == null) ProbeState.Unreachable else ProbeState.Reachable(delay)
                }
            } finally {
                if (isOpenTarget() && probe == ProbeState.Testing) probe = ProbeState.Idle
            }
        }
    }
}

@Composable
private fun TailscaleDeviceDialog(
    dialog: DeviceDialogState,
    deviceAvailable: Boolean,
    isDeviceCurrent: () -> Boolean,
    backdrop: LayerBackdrop?,
    onProbe: suspend (TailscaleDevice, () -> Boolean) -> Long?,
    onDismissFinished: () -> Unit,
) {
    val device = dialog.device
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val latestIsCurrent by rememberUpdatedState(isDeviceCurrent)
    val show = dialog.open && deviceAvailable
    val isOpenTarget = { dialog.open && latestIsCurrent() }
    LaunchedEffect(deviceAvailable) {
        if (!deviceAvailable) dialog.dismiss()
    }
    GlassDialog(
        show = show,
        title = device.name,
        backdrop = backdrop,
        onDismissRequest = dialog::dismiss,
        onDismissFinished = onDismissFinished,
    ) {
        // 弹窗退场仍可重组，不能让迟到的结果覆盖最后一帧探测状态。
        val probeState = if (show) dialog.probe else dialog.displayedProbe
        SideEffect {
            if (show && dialog.probe == probeState) dialog.displayedProbe = probeState
        }
        val hasAddress = device.address.isNotEmpty()
        val hasDnsName = device.dnsName.isNotEmpty()
        if (hasAddress || hasDnsName) {
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                if (hasAddress) {
                    BasicComponent(
                        title = stringResource(R.string.tailscale_device_address),
                        summary = device.address,
                        onClick = { scope.launch { clipboard.setPlainText(device.address) } },
                        endActions = { Text(stringResource(R.string.common_copy)) },
                    )
                }
                if (hasDnsName) {
                    BasicComponent(
                        title = stringResource(R.string.tailscale_device_dns),
                        summary = device.dnsName,
                        onClick = { scope.launch { clipboard.setPlainText(device.dnsName) } },
                        endActions = { Text(stringResource(R.string.common_copy)) },
                    )
                }
            }
        }
        CapturedAnimatedVisibility(
            visible = probeState != ProbeState.Idle,
            enter = expandVertically() + fadeIn(),
        ) {
            GlassCard(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                BasicComponent(
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    title = stringResource(R.string.tailscale_probe_result),
                    summary = when (probeState) {
                        ProbeState.Idle -> null
                        ProbeState.Testing -> stringResource(R.string.tailscale_probe_running)
                        is ProbeState.Reachable -> stringResource(R.string.tailscale_probe_success, probeState.delayMillis)
                        ProbeState.Unreachable -> stringResource(R.string.tailscale_probe_failed)
                    },
                    startAction = {
                        when (probeState) {
                            ProbeState.Idle -> Unit
                            ProbeState.Testing -> CircularProgressIndicator(size = 20.dp, strokeWidth = 2.dp)
                            is ProbeState.Reachable -> Icon(
                                AppSymbols.Ok, contentDescription = null, modifier = Modifier.size(20.dp),
                                tint = StatusColors.runState(RunState.Running),
                            )
                            ProbeState.Unreachable -> Icon(
                                AppSymbols.NoNetwork, contentDescription = null, modifier = Modifier.size(20.dp),
                                tint = MiuixTheme.colorScheme.error,
                            )
                        }
                    },
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = if (hasAddress || hasDnsName) 12.dp else 0.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GlassDialogTextButton(
                text = stringResource(R.string.common_close),
                onClick = dialog::dismiss,
                modifier = Modifier.weight(1f),
            )
            if (hasAddress) {
                GlassDialogTextButton(
                    text = stringResource(R.string.tailscale_probe),
                    onClick = { dialog.startProbe(scope, isOpenTarget, onProbe) },
                    enabled = probeState != ProbeState.Testing,
                    role = GlassDialogButtonRole.Primary,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

private fun tailscaleDeviceIcon(os: String) = when (os.trim().lowercase()) {
    "macos", "windows", "linux" -> AppSymbols.Computer
    "ios" -> AppSymbols.Iphone
    "android" -> AppSymbols.MyDevice
    "tvos" -> AppSymbols.Tv
    else -> AppSymbols.Device
}

private fun browserLoginUrl(value: String): String? {
    val uri = try {
        URI(value)
    } catch (_: URISyntaxException) {
        return null
    }
    val scheme = uri.scheme?.lowercase()
    if (scheme != "http" && scheme != "https") return null
    if (uri.host.isNullOrEmpty() || uri.rawUserInfo != null || uri.port > 65535) return null
    return "$scheme:${uri.toASCIIString().substringAfter(':')}"
}
