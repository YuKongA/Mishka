package top.yukonga.mishka.platform

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.os.ResultReceiver
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import top.yukonga.mishka.R
import top.yukonga.mishka.service.MishkaTunService
import top.yukonga.mishka.service.ProfileFileOps
import top.yukonga.mishka.service.TailscaleIdentity
import top.yukonga.mishka.service.TransitionWakeLock
import kotlin.coroutines.resume

enum class ProxyState {
    Stopped,
    Starting,
    Running,
    Stopping,
    Error,
}

data class ProxyServiceStatus(
    val state: ProxyState = ProxyState.Stopped,
    val secret: String = "",
    val externalController: String = "127.0.0.1:9090",
    val errorMessage: String = "",
    val startTime: Long = 0L,
    // 发布方已自行 toast 过 errorMessage，UI 层不要重复提示
    val errorNotified: Boolean = false,
    internal val profileEgress: String? = null,
    internal val profileTrustCertificates: List<String> = emptyList(),
    internal val standaloneTailscale: Boolean = false,
    internal val tailscaleEnabled: Boolean = false,
    internal val tailscaleRoutes: List<String> = emptyList(),
)

/** 外部 intent 请求的启停动作。 */
enum class ExternalProxyAction { Start, Stop, Toggle, Restart }

/**
 * 外部启停的结果。除 [ExternalProxyOutcome.NeedVpnPermission] 外都已在 Controller 内落地，调用方
 * 按结果播报即可；授权对话框要求 Activity 上下文，故把订阅 id 交回调用方自己拉。
 */
sealed interface ExternalProxyOutcome {
    data object Started : ExternalProxyOutcome
    data object Stopped : ExternalProxyOutcome
    data object Restarted : ExternalProxyOutcome
    data object AlreadyRunning : ExternalProxyOutcome

    /** 重启只在运行中成立 —— 界面上的重启按钮同样只在运行中出现。 */
    data object NotRunning : ExternalProxyOutcome
    data object Busy : ExternalProxyOutcome
    data object StartRejected : ExternalProxyOutcome
    data class NeedVpnPermission(val subscriptionId: String) : ExternalProxyOutcome
}

class ProxyServiceController(private val context: Context) {

    private val storage by lazy { PlatformStorage(context) }

    // 见 verifyAndSyncState：自动连接每进程只消费一次
    private var launchAutoConnectConsumed = false

    val status: StateFlow<ProxyServiceStatus> = ProxyServiceBridge.state
    val startupProgress: StateFlow<StartupProgress?> = ProxyServiceBridge.startupProgress

    fun start(subscriptionId: String? = null): Boolean {
        val id = prepareVpnStart(subscriptionId) ?: return false
        startValidated(id)
        return true
    }

    fun restart(): Boolean {
        prepareVpnStart(null) ?: return false
        return dispatchRestart(MishkaTunService.ACTION_RESTART)
    }

    /** [id] 已通过订阅和 VPN 校验，别再做一次主线程磁盘 stat。 */
    private fun startValidated(id: String) {
        val intent = buildServiceIntent(MishkaTunService.ACTION_START).apply {
            putExtra(EXTRA_SUBSCRIPTION_ID, id)
        }
        val handoffToken = TransitionWakeLock.holdHandoff(context, intent)
        try {
            context.startForegroundService(intent)
        } catch (t: Throwable) {
            TransitionWakeLock.releaseHandoff(handoffToken)
            throw t
        }
    }

    internal fun restartSubscriptionIfRunning(): Boolean = restartSubscriptionWhenReady(runningOnly = true)

    private fun dispatchRestart(action: String, subscriptionId: String? = null): Boolean {
        val current = status.value.state
        val serviceRunning = current == ProxyState.Running || current == ProxyState.Starting || current == ProxyState.Stopping
        if (!serviceRunning && action != MishkaTunService.ACTION_RESTART) return false
        val intent = buildServiceIntent(action).apply {
            if (subscriptionId != null) putExtra(EXTRA_SUBSCRIPTION_ID, subscriptionId)
            if (action != MishkaTunService.ACTION_RESTART) {
                putExtra(MishkaTunService.EXTRA_RELOAD_REQUEST_NANOS, SystemClock.elapsedRealtimeNanos())
            }
        }
        val handoffToken = TransitionWakeLock.holdHandoff(context, intent)
        try {
            // Service 已在当前进程前台运行时用 startService 避免施加新的 startForeground 窗口；
            if (serviceRunning) {
                context.startService(intent)
            } else {
                context.startForegroundService(intent)
            }
        } catch (t: Throwable) {
            TransitionWakeLock.releaseHandoff(handoffToken)
            throw t
        }
        return true
    }

    fun stop() {
        context.startService(buildServiceIntent(MishkaTunService.ACTION_STOP))
    }

    internal fun hasSavedTailscaleIdentity(): Boolean = TailscaleIdentity.isSaved(ProfileFileOps.getWorkDir(context))

    internal suspend fun signOutTailscale(): Boolean = suspendCancellableCoroutine { continuation ->
        val receiver = object : ResultReceiver(null) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                continuation.resume(resultCode == Activity.RESULT_OK)
            }
        }
        val current = status.value.state
        val serviceRunning = current == ProxyState.Running || current == ProxyState.Starting || current == ProxyState.Stopping
        val intent = buildServiceIntent(MishkaTunService.ACTION_TAILSCALE_SIGN_OUT)
            .putExtra(MishkaTunService.EXTRA_SIGN_OUT_RESULT, receiver)
        val handoffToken = TransitionWakeLock.holdHandoff(context, intent)
        try {
            if (serviceRunning) {
                context.startService(intent)
            } else {
                context.startForegroundService(intent)
            }
        } catch (t: Throwable) {
            TransitionWakeLock.releaseHandoff(handoffToken)
            Log.e(TAG, "Could not dispatch Tailscale sign-out", t)
            continuation.resume(false)
        }
    }

    /**
     * 外部入口的启停决策：状态判定集中在这里，别在调用方另判一套。
     * 过渡态直接忽略 —— 再发一次 start 会与 Service 内进行中的那轮启动协程并发，现象是同一个
     * Service 里出现两条 `Starting proxy`。
     */
    fun applyExternalAction(action: ExternalProxyAction): ExternalProxyOutcome {
        val state = ProxyServiceBridge.state.value.state
        if (state == ProxyState.Starting || state == ProxyState.Stopping) {
            return ExternalProxyOutcome.Busy
        }
        val running = state == ProxyState.Running
        when (action) {
            ExternalProxyAction.Stop -> {
                stop()
                return ExternalProxyOutcome.Stopped
            }

            ExternalProxyAction.Start ->
                if (running) return ExternalProxyOutcome.AlreadyRunning

            ExternalProxyAction.Toggle ->
                if (running) {
                    stop()
                    return ExternalProxyOutcome.Stopped
                }

            // 未运行不顺手拉起：界面上的重启按钮同样只在运行中出现，外部入口保持同一语义。
            ExternalProxyAction.Restart ->
                if (!running) return ExternalProxyOutcome.NotRunning
        }
        val id = resolveStartSubscriptionId() ?: return ExternalProxyOutcome.StartRejected
        if (!hasVpnPermission()) return ExternalProxyOutcome.NeedVpnPermission(id)
        if (action == ExternalProxyAction.Restart) {
            dispatchRestart(MishkaTunService.ACTION_RESTART)
            return ExternalProxyOutcome.Restarted
        }
        startValidated(id)
        return ExternalProxyOutcome.Started
    }

    /** 按最新设置和当前订阅重新配置运行中的会话。 */
    fun restartWhenReady(): Boolean = dispatchRestart(MishkaTunService.ACTION_RECONFIGURE)

    internal fun restartSubscriptionWhenReady(): Boolean = restartSubscriptionWhenReady(updatedProfileId = null)

    private fun restartSubscriptionWhenReady(updatedProfileId: String? = null, runningOnly: Boolean = false): Boolean {
        val current = status.value
        val ready = current.state == ProxyState.Running || (!runningOnly && current.state == ProxyState.Starting)
        if (!ready || current.standaloneTailscale) return false
        if (subscriptionRestartTarget() == null || !hasVpnPermission()) return false
        return dispatchRestart(MishkaTunService.ACTION_RESTART_SUBSCRIPTION, updatedProfileId)
    }

    /**
     * 订阅内容刷新后重建当前会话，让新提交的版本生效。
     *
     * active 判定收在这里而不是各调用方：前台手边是 DB、后台 Worker 只有 storage，两套判定源
     * 迟早会不一致。
     */
    fun restartAfterProfileUpdate(uuid: String): Boolean {
        if (storage.getString(StorageKeys.RESTART_AFTER_PROFILE_UPDATE, "true") != "true") return false
        if (!isActiveSubscription(uuid)) return false
        return restartSubscriptionWhenReady(uuid)
    }

    internal fun connectTailscale() {
        if (!canStartStandaloneTailscale()) return
        when (status.value.state) {
            ProxyState.Running, ProxyState.Starting -> restartWhenReady()
            ProxyState.Stopping, ProxyState.Stopped, ProxyState.Error -> {
                // 手动连接可排在 STOP 后；被动更新设置不能拉起已停止的会话。
                val id = startableSessionId() ?: return
                if (hasVpnPermission()) startValidated(id) else requestVpnPermission(id)
            }
        }
    }

    internal fun connectTailscaleExternal(configChanged: Boolean): ExternalProxyOutcome {
        if (!canStartStandaloneTailscale()) return ExternalProxyOutcome.StartRejected
        val current = status.value
        val id = startableSessionId() ?: return ExternalProxyOutcome.StartRejected
        return when (current.state) {
            ProxyState.Running -> {
                if (!needsTailscaleConnectReload(current, TailscaleRuntime.state.value.phase, id, configChanged)) {
                    ExternalProxyOutcome.AlreadyRunning
                } else {
                    if (!hasVpnPermission()) return ExternalProxyOutcome.NeedVpnPermission(id)
                    if (restartWhenReady()) ExternalProxyOutcome.Restarted else ExternalProxyOutcome.Busy
                }
            }

            ProxyState.Starting -> {
                if (!configChanged) {
                    ExternalProxyOutcome.Busy
                } else {
                    if (!hasVpnPermission()) return ExternalProxyOutcome.NeedVpnPermission(id)
                    if (restartWhenReady()) ExternalProxyOutcome.Restarted else ExternalProxyOutcome.Busy
                }
            }

            ProxyState.Stopping, ProxyState.Stopped, ProxyState.Error -> {
                if (!hasVpnPermission()) return ExternalProxyOutcome.NeedVpnPermission(id)
                startValidated(id)
                ExternalProxyOutcome.Started
            }
        }
    }

    internal fun disconnectTailscaleExternal(): ExternalProxyOutcome {
        val current = status.value
        val active = current.state == ProxyState.Running ||
            current.state == ProxyState.Starting ||
            current.state == ProxyState.Stopping
        if (!active) return ExternalProxyOutcome.NotRunning
        if (current.standaloneTailscale || !hasStartableSession()) {
            stop()
            return ExternalProxyOutcome.Stopped
        }
        return if (restartWhenReady()) ExternalProxyOutcome.Restarted else ExternalProxyOutcome.Busy
    }

    // 后台与系统恢复入口没有 Activity，不能自行弹出授权框。
    internal fun prepareVpnStart(subscriptionId: String?): String? =
        resolveStartSubscriptionId(subscriptionId)?.let(::authorizeVpnStart)

    internal fun authorizeVpnStart(id: String): String? {
        if (hasVpnPermission()) return id
        rejectStart(context.getString(R.string.error_vpn_permission_required))
        return null
    }

    private fun resolveStartSubscriptionId(subscriptionId: String? = null): String? {
        val id = startableSessionId(subscriptionId)
        // 忽略过期的仅 Tailscale 请求；rejectStart 会停止仍在运行的订阅。
        if (id == null && subscriptionId != STANDALONE_ID) {
            rejectStart(context.getString(R.string.error_no_active_profile))
        }
        return id
    }

    /**
     * 校验失败时 toast、emit Bridge.Error，并在代理仍 Running 时
     * 同步发 STOP 让状态自洽。这里直接 toast 是为了覆盖 Tile / 通知这类没有 HomeViewModel
     * 在场的入口；`errorNotified` 让 UI 层跳过同一条消息，避免前台时弹两次。
     */
    private fun rejectStart(msg: String) {
        showToast(msg, long = true)
        val wasRunning = ProxyServiceBridge.state.value.state == ProxyState.Running
        ProxyServiceBridge.updateState(
            ProxyServiceStatus(
                state = ProxyState.Error,
                errorMessage = msg,
                errorNotified = true,
            )
        )
        if (wasRunning) {
            stop()
        }
        // 防止 Boot/升级路径在订阅或授权缺失时被 BootReceiver 反复触发
        storage.putString(StorageKeys.SERVICE_WAS_RUNNING, "false")
    }

    internal fun hasStartableSession(): Boolean = startableSessionId() != null

    internal fun isTailscaleFeatureEnabled(): Boolean =
        storage.getString(StorageKeys.TAILSCALE_FEATURE_ENABLED, "false") == "true"

    internal fun canStartStandaloneTailscale(): Boolean =
        isTailscaleFeatureEnabled() && storage.getString(StorageKeys.TAILSCALE_ENABLED, "false") == "true"

    internal fun prefersStandaloneTailscale(): Boolean =
        canStartStandaloneTailscale() && storage.getString(StorageKeys.TAILSCALE_ONLY, "false") == "true"

    internal fun startableSessionId(subscriptionId: String? = null): String? = resolveVpnSessionId(
        subscriptionId,
        canStartStandaloneTailscale(),
        storage.getString(StorageKeys.TAILSCALE_ONLY, "false") == "true",
        ::startableSubscriptionId,
    )

    internal fun isActiveSubscription(id: String): Boolean = storage.getString(StorageKeys.ACTIVE_PROFILE_UUID, "") == id

    internal fun subscriptionRestartTarget(): String? =
        if (prefersStandaloneTailscale()) null else startableSubscriptionId()

    internal fun startableSubscriptionId(subscriptionId: String? = null): String? {
        val effective = subscriptionId?.takeIf { it.isNotEmpty() }
            ?: storage.getString(StorageKeys.ACTIVE_PROFILE_UUID, "").ifEmpty { null }
            ?: return null
        return effective.takeIf { ProfileFileOps.hasValidConfig(context, it) }
    }

    private fun buildServiceIntent(action: String): Intent =
        Intent(context, MishkaTunService::class.java).setAction(action)

    private var vpnPermissionLauncher: ((String) -> Unit)? = null

    fun setVpnPermissionLauncher(launcher: ((String) -> Unit)?) {
        vpnPermissionLauncher = launcher
    }

    fun requestVpnPermission(subscriptionId: String) {
        vpnPermissionLauncher?.invoke(subscriptionId)
    }

    internal fun startAfterVpnPermission(subscriptionId: String) {
        val state = status.value.state
        if (state == ProxyState.Running || state == ProxyState.Starting) return
        if (startableSessionId(subscriptionId) == subscriptionId && hasVpnPermission()) {
            startValidated(subscriptionId)
        }
    }

    // 设备重启后即使授权仍有效，也要调用 prepare 让系统重新选中本应用，否则 establish 会返回 null。
    fun hasVpnPermission(): Boolean = VpnService.prepare(context) == null

    fun verifyAndSyncState() {
        // 「打开应用时自动连接」是每次冷启动一次的意图：controller 由 Koin 以 single 提供，
        // 标记随进程存活，因此回前台的后续 onResume 不再触发——否则用户手动停止后切回来又被拉起
        val autoConnect = !launchAutoConnectConsumed &&
                storage.getString(StorageKeys.AUTO_CONNECT_ON_LAUNCH, "false") == "true"
        launchAutoConnectConsumed = true

        val wasRunning = storage.getString(StorageKeys.SERVICE_WAS_RUNNING, "false") == "true"
        val bridgeState = ProxyServiceBridge.state.value.state

        // 服务独占代次和状态，VPN 授权被收回时由 onRevoke 排空会话后发布终态。
        if (bridgeState == ProxyState.Running || bridgeState == ProxyState.Starting) {
            return
        }

        // Stopping 可能属于重启过程，终态只能由服务发布。
        if (bridgeState == ProxyState.Stopping) {
            return
        }

        if (wasRunning) {
            storage.putString(StorageKeys.SERVICE_WAS_RUNNING, "false")
        }
        if (autoConnect) launchAutoConnect()
    }

    /**
     * 冷启动没有可用会话时不打断用户；VPN 授权后再校验原会话能否启动。
     */
    private fun launchAutoConnect() {
        val id = startableSessionId() ?: return
        if (hasVpnPermission()) startValidated(id) else requestVpnPermission(id)
    }

    companion object {
        private const val TAG = "ProxyServiceController"
        const val EXTRA_SUBSCRIPTION_ID = "subscription_id"
        internal const val STANDALONE_ID = "@tailscale"
    }
}

internal fun needsTailscaleConnectReload(
    vpn: ProxyServiceStatus,
    tailscalePhase: TailscalePhase,
    targetSessionId: String,
    configChanged: Boolean,
): Boolean {
    if (configChanged) return true
    if (vpn.state == ProxyState.Starting) return false
    val wantStandalone = targetSessionId == ProxyServiceController.STANDALONE_ID
    return !vpn.tailscaleEnabled ||
        vpn.standaloneTailscale != wantStandalone ||
        tailscalePhase == TailscalePhase.Error ||
        tailscalePhase == TailscalePhase.Stopped
}

internal inline fun resolveVpnSessionId(
    requestedId: String?,
    standaloneAvailable: Boolean,
    standaloneOnly: Boolean,
    subscription: (String?) -> String?,
): String? {
    val standalone = ProxyServiceController.STANDALONE_ID.takeIf { standaloneAvailable }
    return when {
        requestedId == ProxyServiceController.STANDALONE_ID -> standalone
        standaloneOnly && standaloneAvailable -> standalone
        else -> subscription(requestedId) ?: standalone
    }
}
