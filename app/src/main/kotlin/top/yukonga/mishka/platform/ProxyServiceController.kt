package top.yukonga.mishka.platform

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import androidx.activity.result.ActivityResultLauncher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import top.yukonga.mishka.R
import top.yukonga.mishka.service.MishkaTunService
import top.yukonga.mishka.service.ProfileFileOps
import top.yukonga.mishka.service.TransitionWakeLock
import top.yukonga.mishka.service.TransitionWakeLock.releaseQuietly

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

    // 不接外部 scope：Koin 的那个实例随进程存活，其余入口（Tile / BootReceiver /
    // VpnPermissionActivity）是只发 start/stop 的短命自建实例，两者都没有可级联取消的宿主
    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Default) }

    @Volatile
    private var pendingRestartJob: Job? = null

    val status: StateFlow<ProxyServiceStatus> = ProxyServiceBridge.state
    val startupProgress: StateFlow<StartupProgress?> = ProxyServiceBridge.startupProgress

    fun start(subscriptionId: String? = null): Boolean {
        val id = prepareVpnStart(subscriptionId) ?: return false
        startValidated(id)
        return true
    }

    fun restart(subscriptionId: String? = null): Boolean {
        val id = prepareVpnStart(subscriptionId) ?: return false
        restartValidated(id)
        return true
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

    private fun restartValidated(id: String) {
        val intent = buildServiceIntent(MishkaTunService.ACTION_RESTART).apply {
            putExtra(EXTRA_SUBSCRIPTION_ID, id)
        }
        val serviceRunning = ProxyServiceBridge.state.value.state.let {
            it == ProxyState.Running || it == ProxyState.Starting || it == ProxyState.Stopping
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
    }

    fun stop() {
        context.startService(buildServiceIntent(MishkaTunService.ACTION_STOP))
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
            restartValidated(id)
            return ExternalProxyOutcome.Restarted
        }
        startValidated(id)
        return ExternalProxyOutcome.Started
    }

    /**
     * 「配置变了，代理在跑就重启让它生效」的统一入口。决策必须基于 [ProxyServiceBridge] 而非
     * 调用方的 UI 标志——后者在启动窗口（约 10s）内仍是「未运行」，据此决策会漏掉重启，表现
     * 成「界面已是新配置、代理仍跑旧的」。
     *
     * 过渡态直接重启会与 Service 内进行中的启动协程并发，故挂起等状态收敛：落到 Running 才补
     * 一次，落到 Stopped / Error 就放弃——用户中途手动停了代理，不该被这次重启又拉起来。
     */
    @Synchronized
    fun restartWhenReady(subscriptionId: String? = null) {
        pendingRestartJob?.cancel()
        pendingRestartJob = null
        when (ProxyServiceBridge.state.value.state) {
            ProxyState.Running -> restart(subscriptionId)

            ProxyState.Starting, ProxyState.Stopping -> {
                val waitWakeLock = TransitionWakeLock.acquire(
                    context,
                    WAKELOCK_TAG_PENDING_RESTART,
                    TransitionWakeLock.SERVICE_START_TIMEOUT_MS,
                )
                val job = scope.launch {
                    val settled = ProxyServiceBridge.state.first {
                        it.state != ProxyState.Starting && it.state != ProxyState.Stopping
                    }
                    if (settled.state != ProxyState.Running) return@launch
                    // 这条协程不在任何 UI 宿主下，异常逸出会走默认 handler 打崩进程
                    runCatching { restart(subscriptionId) }
                        .onFailure { Log.e(TAG, "pending restart failed", it) }
                }
                job.invokeOnCompletion { waitWakeLock.releaseQuietly() }
                pendingRestartJob = job
            }

            ProxyState.Stopped, ProxyState.Error -> Unit
        }
    }

    /** 重启的前提已消失（如订阅被删光、没有配置可切）时放弃挂起中的那次。 */
    @Synchronized
    fun cancelPendingRestart() {
        pendingRestartJob?.cancel()
        pendingRestartJob = null
    }

    /**
     * 订阅内容刷新后重建当前会话，让新提交的版本生效。
     *
     * active 判定收在这里而不是各调用方：前台手边是 DB、后台 Worker 只有 storage，两套判定源
     * 迟早会不一致。
     */
    fun restartAfterProfileUpdate(uuid: String) {
        if (storage.getString(StorageKeys.RESTART_AFTER_PROFILE_UPDATE, "true") != "true") return
        if (uuid != storage.getString(StorageKeys.ACTIVE_PROFILE_UUID, "")) return
        restartWhenReady(uuid)
    }

    // 后台与系统恢复入口没有 Activity，不能自行弹出授权框。
    internal fun prepareVpnStart(subscriptionId: String?): String? {
        val id = resolveStartSubscriptionId(subscriptionId) ?: return null
        if (hasVpnPermission()) return id
        rejectStart(context.getString(R.string.error_vpn_permission_required))
        return null
    }

    private fun resolveStartSubscriptionId(subscriptionId: String? = null): String? {
        startableSubscriptionId(subscriptionId)?.let { return it }
        rejectStart(context.getString(R.string.error_no_active_profile))
        return null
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

    /** 是否还有可启动的 active 订阅。无副作用，供「删光后该停还是该重启」这类决策使用。 */
    fun hasStartableSubscription(): Boolean = startableSubscriptionId() != null

    private fun startableSubscriptionId(subscriptionId: String? = null): String? {
        val effective = subscriptionId
            ?: storage.getString(StorageKeys.ACTIVE_PROFILE_UUID, "").ifEmpty { null }
            ?: return null
        return effective.takeIf { ProfileFileOps.hasValidConfig(context, it) }
    }

    private fun buildServiceIntent(action: String): Intent =
        Intent(context, MishkaTunService::class.java).setAction(action)

    // 由宿主 Activity（MainActivity）在 onCreate 注册后注入，替代已弃用的 startActivityForResult
    private var vpnPermissionLauncher: ActivityResultLauncher<Intent>? = null

    fun setVpnPermissionLauncher(launcher: ActivityResultLauncher<Intent>?) {
        vpnPermissionLauncher = launcher
    }

    fun requestVpnPermission() {
        // prepare 返回 null 表示已授权，无需弹窗
        val intent = VpnService.prepare(context) ?: return
        vpnPermissionLauncher?.launch(intent)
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

        // Stopping 可能是正在进行的后台重启/停止，不能在 onResume 时强行抹成 Stopped（会中断
        // pendingRestartJob 并在界面闪现假停止态）；Service 销毁时 onDestroy 会负责发布终态。
        if (bridgeState == ProxyState.Stopping) {
            return
        }

        if (wasRunning) {
            storage.putString(StorageKeys.SERVICE_WAS_RUNNING, "false")
        }
        if (autoConnect) launchAutoConnect()
    }

    /**
     * 冷启动时按用户设置自动连接。无可用订阅时静默返回——用户只是打开了 app，不该用错误 toast
     * 打断；VPN 缺授权时弹系统授权框，授权回调（MainActivity 的 launcher）会重新发起启动。
     */
    private fun launchAutoConnect() {
        val id = startableSubscriptionId() ?: return
        val permissionIntent = VpnService.prepare(context)
        if (permissionIntent == null) {
            startValidated(id)
        } else {
            vpnPermissionLauncher?.launch(permissionIntent)
        }
    }

    companion object {
        private const val WAKELOCK_TAG_PENDING_RESTART = "mishka:pending-restart"
        private const val TAG = "ProxyServiceController"
        const val EXTRA_SUBSCRIPTION_ID = "subscription_id"
    }
}
