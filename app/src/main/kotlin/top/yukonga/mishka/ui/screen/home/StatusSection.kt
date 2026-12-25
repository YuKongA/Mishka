package top.yukonga.mishka.ui.screen.home

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColor
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.mishka.BuildConfig
import top.yukonga.mishka.R
import top.yukonga.mishka.platform.StartupProgress
import top.yukonga.mishka.platform.StartupStage
import top.yukonga.mishka.ui.component.AppSymbols
import top.yukonga.mishka.ui.component.GlassDialogTextButton
import top.yukonga.mishka.ui.component.TunStackOptions
import top.yukonga.mishka.ui.component.blur.LocalPageBackdrop
import top.yukonga.mishka.ui.component.mirrorInRtl
import top.yukonga.mishka.ui.theme.ActionKind
import top.yukonga.mishka.ui.theme.ActionPalette
import top.yukonga.mishka.ui.theme.LocalAppMonetEnabled
import top.yukonga.mishka.ui.theme.RunState
import top.yukonga.mishka.ui.theme.StatusColors
import top.yukonga.mishka.viewmodel.HomeUiState
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonColors
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.preference.RadioButtonLocation
import top.yukonga.miuix.kmp.preference.RadioButtonPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import kotlin.math.ceil

fun LazyListScope.statusSection(
    state: HomeUiState = HomeUiState(),
    uptime: String = "",
    startupProgress: StartupProgress? = null,
    onSwitchMode: (String) -> Unit = {},
    onSwitchTunStack: (String) -> Unit = {},
    onRestart: () -> Unit = {},
    onStop: () -> Unit = {},
    onStart: () -> Unit = {},
) {
    item(key = "status") {
        StatusContent(
            state = state,
            uptime = uptime,
            startupProgress = startupProgress,
            onSwitchMode = onSwitchMode,
            onSwitchTunStack = onSwitchTunStack,
            onRestart = onRestart,
            onStop = onStop,
            onStart = onStart,
        )
    }
}

@Composable
internal fun StatusContent(
    state: HomeUiState,
    uptime: String,
    startupProgress: StartupProgress? = null,
    onSwitchMode: (String) -> Unit,
    onSwitchTunStack: (String) -> Unit,
    onRestart: () -> Unit,
    onStop: () -> Unit,
    onStart: () -> Unit,
) {
    val isRunning = state.isRunning
    val isStarting = state.isStarting
    val isStopping = state.isStopping

    val runState = when {
        isStarting || isStopping || state.isRestarting -> RunState.Pending
        isRunning -> RunState.Running
        else -> RunState.Stopped
    }
    val standalone = state.standaloneTailscale
    val statusSnapshot = HomeStatusCardState(
        standalone = standalone,
        runState = runState,
        isRunning = isRunning,
        isStarting = isStarting,
        isStopping = isStopping,
        isRestarting = state.isRestarting,
        tailscaleEnabled = state.tailscaleEnabled,
        tailscaleExitNode = state.tailscaleExitNode,
        tailscaleExitStatusMessage = state.tailscaleExitStatusMessage,
        version = state.version,
        uptime = uptime,
    )

    var showModeDialog by remember(state.standaloneTailscale) { mutableStateOf(false) }
    var showTunStackDialog by remember(state.standaloneTailscale) { mutableStateOf(false) }
    val chevronModifier = Modifier
        .size(18.dp)
        .mirrorInRtl(LocalLayoutDirection.current)
    val modeAnchorContent = @Composable { rowModifier: Modifier ->
        Row(
            modifier = rowModifier.fillMaxSize(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.home_mode),
                    fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Text(
                    text = modeLabel(state.mode),
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = MiuixTheme.colorScheme.onSurface,
                )
            }
            Icon(
                imageVector = AppSymbols.ChevronForward,
                contentDescription = null,
                modifier = chevronModifier,
                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.6f),
            )
        }
    }
    val tunStackAnchorContent = @Composable { rowModifier: Modifier ->
        Row(
            modifier = rowModifier.fillMaxSize(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.home_tun),
                    fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Text(
                    text = tunStackLabel(state.tunStack),
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = MiuixTheme.colorScheme.onSurface,
                )
            }
            if (isRunning) {
                Icon(
                    imageVector = AppSymbols.ChevronForward,
                    contentDescription = null,
                    modifier = chevronModifier,
                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.6f),
                )
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(LocalHomeCardHorizontalPadding.current)
            .padding(top = 12.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val modeCard = @Composable { modifier: Modifier ->
            Card(
                modifier = modifier,
                insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                onClick = if (standalone) null else { { showModeDialog = true } },
                showIndication = !standalone,
                pressFeedbackType = if (standalone) PressFeedbackType.None else PressFeedbackType.Sink,
            ) {
                modeAnchorContent(Modifier)
            }
        }
        val tunStackCard = @Composable { modifier: Modifier ->
            Card(
                modifier = modifier,
                insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                onClick = if (standalone) null else { { if (isRunning) showTunStackDialog = true } },
                showIndication = !standalone && isRunning,
                pressFeedbackType = if (!standalone && isRunning) PressFeedbackType.Sink else PressFeedbackType.None,
            ) {
                tunStackAnchorContent(Modifier)
            }
        }
        val action = when {
            state.isRestarting -> HomeActionContent(
                mode = HomeActionMode.Running,
                label = when {
                    startupProgress != null -> startupProgressLabel(startupProgress)
                    isStopping -> stringResource(R.string.home_stopping_btn)
                    else -> stringResource(R.string.home_restarting)
                },
            )
            isStopping -> HomeActionContent(HomeActionMode.Stopping, stringResource(R.string.home_stopping_btn))
            isRunning -> HomeActionContent(HomeActionMode.Running, stringResource(R.string.home_stop))
            else -> HomeActionContent(
                mode = HomeActionMode.Start,
                label = when {
                    isStarting && startupProgress != null -> startupProgressLabel(startupProgress)
                    isStarting -> stringResource(R.string.home_starting_btn)
                    else -> stringResource(R.string.home_start)
                },
            )
        }
        val canStart by rememberUpdatedState(runState == RunState.Stopped)
        val canStopOrRestart by rememberUpdatedState(runState == RunState.Running)
        val actionButtons = @Composable {
            AnimatedContent(
                targetState = action,
                contentKey = { it.mode },
                transitionSpec = { (fadeIn(tween(220)) togetherWith fadeOut(tween(220))) using null },
                label = "homeActionButtons",
            ) { content ->
                val isCurrent = content.mode == action.mode
                Box(modifier = if (isCurrent) Modifier else Modifier.clearAndSetSemantics {}) {
                    when (content.mode) {
                        HomeActionMode.Running -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Button(
                                    onClick = { if (canStopOrRestart) onStop() },
                                    modifier = Modifier.weight(1f),
                                    enabled = isCurrent && canStopOrRestart,
                                    colors = StatusColors.actionButton(ActionKind.Stop).asButtonColors(),
                                ) {
                                    Text(
                                        text = content.label,
                                        style = MiuixTheme.textStyles.button,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                val restartColors = StatusColors.actionButton(ActionKind.Restart)
                                val rotation = remember { Animatable(0f) }
                                LaunchedEffect(state.isRestarting) {
                                    if (state.isRestarting) {
                                        while (true) {
                                            rotation.animateTo(
                                                targetValue = rotation.value + 360f,
                                                animationSpec = tween(durationMillis = 800, easing = LinearEasing),
                                            )
                                        }
                                    } else if (rotation.value % 360f != 0f) {
                                        val target = ceil(rotation.value / 360f) * 360f
                                        rotation.animateTo(
                                            targetValue = target,
                                            animationSpec = tween(durationMillis = 300, easing = FastOutSlowInEasing),
                                        )
                                        rotation.snapTo(0f)
                                    }
                                }
                                IconButton(
                                    onClick = { if (canStopOrRestart) onRestart() },
                                    modifier = Modifier.size(48.dp),
                                    enabled = isCurrent && canStopOrRestart,
                                    backgroundColor = restartColors.container,
                                ) {
                                    Icon(
                                        imageVector = AppSymbols.Refresh,
                                        contentDescription = stringResource(R.string.home_restart),
                                        modifier = Modifier.graphicsLayer { rotationZ = rotation.value },
                                        tint = restartColors.content,
                                    )
                                }
                            }
                        }

                        HomeActionMode.Stopping -> TextButton(
                            text = content.label,
                            onClick = {},
                            modifier = Modifier.fillMaxWidth(),
                            enabled = false,
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                        )

                        HomeActionMode.Start -> {
                            Button(
                                onClick = { if (canStart) onStart() },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = isCurrent && canStart,
                                colors = ButtonDefaults.buttonColorsPrimary(),
                            ) {
                                Text(
                                    text = content.label,
                                    style = MiuixTheme.textStyles.button,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }

        AnimatedContent(
            targetState = statusSnapshot,
            contentKey = { it.standalone },
            modifier = Modifier.fillMaxWidth(),
            transitionSpec = {
                (fadeIn(tween(260)) togetherWith fadeOut(tween(260))) using
                    SizeTransform(clip = false) { _, _ -> tween(260) }
            },
            label = "standaloneLayout",
        ) { target ->
            val modifier = Modifier.fillMaxWidth()
                .then(if (target.standalone == standalone) Modifier else Modifier.clearAndSetSemantics {})
            if (target.standalone) {
                HomeStatusCard(snapshot = target, fullWidth = true, modifier = modifier)
            } else {
                Row(
                    modifier = modifier.height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HomeStatusCard(snapshot = target, fullWidth = false, modifier = Modifier.weight(1f).fillMaxHeight())
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        modeCard(Modifier.fillMaxWidth().weight(1f))
                        Spacer(Modifier.height(12.dp))
                        tunStackCard(Modifier.fillMaxWidth().weight(1f))
                    }
                }
            }
        }

        actionButtons()
    }

    OptionSelectDialog(
        show = showModeDialog,
        title = stringResource(R.string.home_switch_mode),
        options = MODE_OPTIONS,
        current = state.mode,
        onSelect = onSwitchMode,
        onDismiss = { showModeDialog = false },
    )

    OptionSelectDialog(
        show = showTunStackDialog,
        title = stringResource(R.string.home_switch_tun_stack),
        options = TunStackOptions,
        current = state.tunStack,
        onSelect = onSwitchTunStack,
        onDismiss = { showTunStackDialog = false },
    )
}

@Immutable
private data class HomeStatusCardState(
    val standalone: Boolean,
    val runState: RunState,
    val isRunning: Boolean,
    val isStarting: Boolean,
    val isStopping: Boolean,
    val isRestarting: Boolean,
    val tailscaleEnabled: Boolean,
    val tailscaleExitNode: String?,
    val tailscaleExitStatusMessage: Int?,
    val version: String,
    val uptime: String,
)

@Composable
private fun HomeStatusCard(
    snapshot: HomeStatusCardState,
    fullWidth: Boolean,
    modifier: Modifier = Modifier,
) {
    val colorTransition = updateTransition(targetState = snapshot.runState, label = "statusColors")
    val colorSpec: @Composable androidx.compose.animation.core.Transition.Segment<RunState>.() -> androidx.compose.animation.core.FiniteAnimationSpec<Color> = {
        tween(240)
    }
    val useMonet = LocalAppMonetEnabled.current
    val animatedStatusContainer by colorTransition.animateColor(transitionSpec = colorSpec, label = "statusContainer") {
        StatusColors.runStateContainer(it)
    }
    val animatedStatusTint by colorTransition.animateColor(transitionSpec = colorSpec, label = "statusTint") {
        StatusColors.runState(it)
    }
    val animatedSummaryColor by colorTransition.animateColor(transitionSpec = colorSpec, label = "statusSummaryColor") {
        if (useMonet && it != RunState.Pending) StatusColors.runState(it) else MiuixTheme.colorScheme.onSurfaceVariantSummary
    }
    val animatedIconTint by colorTransition.animateColor(transitionSpec = colorSpec, label = "statusIconTint") {
        if (useMonet && it == RunState.Stopped) MiuixTheme.colorScheme.error else StatusColors.runState(it)
    }

    Card(
        modifier = modifier,
        colors = CardDefaults.defaultColors(color = animatedStatusContainer, contentColor = animatedStatusTint),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .offset(if (fullWidth) 27.dp else 30.dp, if (fullWidth) 31.dp else 36.dp),
                contentAlignment = Alignment.BottomEnd,
            ) {
                Crossfade(
                    targetState = snapshot.isRunning,
                    animationSpec = tween(220),
                    label = "statusIcon",
                ) { running ->
                    Icon(
                        modifier = Modifier.size(if (fullWidth) 110.dp else 136.dp),
                        imageVector = if (running) CheckCircleOutlineIcon else RemoveCircleOutlineIcon,
                        tint = animatedIconTint,
                        contentDescription = null,
                    )
                }
            }
            val topPadding = if (fullWidth) 14.dp else 16.dp
            Column(
                modifier = Modifier.fillMaxSize().padding(
                    start = 16.dp,
                    top = topPadding,
                    end = 16.dp,
                    bottom = if (snapshot.uptime.isNotBlank()) 10.dp else topPadding,
                ),
            ) {
                val title = when {
                    snapshot.isRestarting -> stringResource(R.string.home_restarting)
                    snapshot.isStopping -> stringResource(R.string.home_stopping)
                    snapshot.isStarting -> stringResource(R.string.home_starting)
                    snapshot.isRunning && fullWidth -> stringResource(R.string.home_tailscale_running)
                    snapshot.isRunning -> stringResource(R.string.home_running)
                    else -> stringResource(R.string.home_stopped)
                }
                Crossfade(targetState = title, animationSpec = tween(220), label = "statusTitle") { text ->
                    Text(
                        text = text,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Spacer(Modifier.height(2.dp))
                val summary = when {
                    fullWidth && snapshot.tailscaleExitNode != null ->
                        stringResource(R.string.home_tailscale_exit_node, snapshot.tailscaleExitNode)
                    fullWidth && snapshot.tailscaleExitStatusMessage != null ->
                        stringResource(snapshot.tailscaleExitStatusMessage)
                    fullWidth -> stringResource(R.string.home_tailscale_split)
                    snapshot.tailscaleEnabled -> stringResource(R.string.home_subscription_with_tailscale)
                    else -> snapshot.version.ifBlank { BuildConfig.MIHOMO_VERSION }
                }
                Crossfade(targetState = summary, animationSpec = tween(220), label = "statusSummary") { text ->
                    Text(
                        text = text,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = animatedSummaryColor,
                    )
                }
                if (snapshot.uptime.isNotBlank()) {
                    if (!fullWidth) Spacer(Modifier.weight(1f))
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = snapshot.uptime,
                        fontSize = if (fullWidth) 16.sp else 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = animatedSummaryColor,
                    )
                }
            }
        }
    }
}

private enum class HomeActionMode { Start, Stopping, Running }

private data class HomeActionContent(val mode: HomeActionMode, val label: String)

private fun ActionPalette.asButtonColors(): ButtonColors = ButtonColors(
    color = container,
    disabledColor = container.copy(alpha = 0.5f),
    contentColor = content,
    disabledContentColor = content.copy(alpha = 0.5f),
)

// value（mihomo 侧小写标识）to label（展示名），同时供卡片取值与选择弹窗列举
private val MODE_OPTIONS = listOf("rule" to "Rule", "global" to "Global", "direct" to "Direct")

private fun modeLabel(mode: String): String =
    MODE_OPTIONS.firstOrNull { it.first == mode.lowercase() }?.second ?: mode.ifEmpty { "--" }

private fun tunStackLabel(stack: String): String =
    TunStackOptions.firstOrNull { it.first == stack.lowercase() }?.second ?: stack.ifEmpty { "--" }

@Composable
private fun startupProgressLabel(progress: StartupProgress): String = when (progress.stage) {
    StartupStage.Preparing -> stringResource(R.string.home_startup_preparing)
    StartupStage.EstablishingVpn -> stringResource(R.string.home_startup_establishing_vpn)
    StartupStage.StartingCore -> stringResource(R.string.home_startup_starting_core)
    StartupStage.ParsingConfig -> stringResource(R.string.home_startup_parsing_config)
    StartupStage.DownloadingGeo -> stringResource(R.string.home_startup_downloading_geo, progress.detail)
    StartupStage.LoadingGeo -> if (progress.current > 0) {
        stringResource(R.string.home_startup_loading_geo_count, progress.detail, progress.current)
    } else {
        stringResource(R.string.home_startup_loading_geo, progress.detail)
    }

    StartupStage.ApplyingRules -> stringResource(R.string.home_startup_applying_rules)
    StartupStage.StartingDns -> stringResource(R.string.home_startup_starting_dns)
    StartupStage.StartingListeners -> stringResource(R.string.home_startup_starting_listeners)
    StartupStage.LoadingProxyProviders -> if (progress.detail.isEmpty()) {
        stringResource(R.string.home_startup_proxy_provider_count, progress.current, progress.total)
    } else {
        stringResource(R.string.home_startup_proxy_provider, progress.current, progress.total, progress.detail)
    }

    StartupStage.LoadingRuleProviders -> if (progress.detail.isEmpty()) {
        stringResource(R.string.home_startup_rule_provider_count, progress.current, progress.total)
    } else {
        stringResource(R.string.home_startup_rule_provider, progress.current, progress.total, progress.detail)
    }
}

/**
 * 单选弹窗：点选即生效并自行关闭，底部只留取消。
 */
@Composable
private fun OptionSelectDialog(
    show: Boolean,
    title: String,
    options: List<Pair<String, String>>,
    current: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val currentOnSelect by rememberUpdatedState(onSelect)
    val selected = current.lowercase()

    GlassDialog(
        show = show,
        backdrop = LocalPageBackdrop.current,
        title = title,
        onDismissRequest = onDismiss,
    ) {
        Column(modifier = Modifier.heightIn(max = 500.dp)) {
            GlassCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
            ) {
                options.forEach { (value, label) ->
                    RadioButtonPreference(
                        title = label,
                        selected = value == selected,
                        radioButtonLocation = RadioButtonLocation.End,
                        onClick = {
                            if (value != selected) {
                                currentOnSelect(value)
                            }
                            onDismiss()
                        },
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            GlassDialogTextButton(
                text = stringResource(R.string.common_cancel),
                modifier = Modifier.fillMaxWidth(),
                onClick = onDismiss,
            )
        }
    }
}

private val CheckCircleOutlineIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "CheckCircleOutline",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).path(fill = SolidColor(Color.Black)) {
        moveTo(12f, 2f)
        curveTo(6.48f, 2f, 2f, 6.48f, 2f, 12f)
        reflectiveCurveToRelative(4.48f, 10f, 10f, 10f)
        reflectiveCurveToRelative(10f, -4.48f, 10f, -10f)
        reflectiveCurveTo(17.52f, 2f, 12f, 2f)
        close()
        moveTo(12f, 20f)
        curveToRelative(-4.41f, 0f, -8f, -3.59f, -8f, -8f)
        reflectiveCurveToRelative(3.59f, -8f, 8f, -8f)
        reflectiveCurveToRelative(8f, 3.59f, 8f, 8f)
        reflectiveCurveToRelative(-3.59f, 8f, -8f, 8f)
        close()
        moveTo(15.88f, 8.29f)
        lineTo(10f, 14.17f)
        lineToRelative(-1.88f, -1.88f)
        curveToRelative(-0.39f, -0.39f, -1.02f, -0.39f, -1.41f, 0f)
        curveToRelative(-0.39f, 0.39f, -0.39f, 1.02f, 0f, 1.41f)
        lineToRelative(2.59f, 2.59f)
        curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
        lineToRelative(6.59f, -6.59f)
        curveToRelative(0.39f, -0.39f, 0.39f, -1.02f, 0f, -1.41f)
        curveToRelative(-0.39f, -0.39f, -1.03f, -0.39f, -1.42f, 0f)
        close()
    }.build()
}

private val RemoveCircleOutlineIcon: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "RemoveCircleOutline",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).path(fill = SolidColor(Color.Black)) {
        moveTo(7f, 12f)
        curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f)
        horizontalLineToRelative(8f)
        curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f)
        reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
        horizontalLineTo(8f)
        curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f)
        close()
        moveTo(12f, 2f)
        curveTo(6.48f, 2f, 2f, 6.48f, 2f, 12f)
        reflectiveCurveToRelative(4.48f, 10f, 10f, 10f)
        reflectiveCurveToRelative(10f, -4.48f, 10f, -10f)
        reflectiveCurveTo(17.52f, 2f, 12f, 2f)
        close()
        moveTo(12f, 20f)
        curveToRelative(-4.41f, 0f, -8f, -3.59f, -8f, -8f)
        reflectiveCurveToRelative(3.59f, -8f, 8f, -8f)
        reflectiveCurveToRelative(8f, 3.59f, 8f, 8f)
        reflectiveCurveToRelative(-3.59f, 8f, -8f, 8f)
        close()
    }.build()
}
