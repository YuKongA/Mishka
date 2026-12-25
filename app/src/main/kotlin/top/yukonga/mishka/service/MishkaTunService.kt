package top.yukonga.mishka.service

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.ResultReceiver
import android.os.SystemClock
import android.system.OsConstants
import android.util.Log
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import top.yukonga.mishka.MishkaApplication
import top.yukonga.mishka.R
import top.yukonga.mishka.data.database.SelectionDao
import top.yukonga.mishka.data.repository.OverrideJsonStore
import top.yukonga.mishka.data.repository.SubscriptionRepositoryImpl
import top.yukonga.mishka.domain.model.resolveExternalController
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProxyServiceBridge
import top.yukonga.mishka.platform.ProxyServiceController
import top.yukonga.mishka.platform.ProxyServiceStatus
import top.yukonga.mishka.platform.ProxyState
import top.yukonga.mishka.platform.StartupProgress
import top.yukonga.mishka.platform.StartupStage
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.mishka.platform.SystemDnsObserver
import top.yukonga.mishka.platform.TailscalePhase
import top.yukonga.mishka.platform.TailscaleRuntime
import top.yukonga.mishka.service.TransitionWakeLock.releaseQuietly
import top.yukonga.mishka.util.describe
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import kotlin.time.Clock

@SuppressLint("VpnServicePolicy")
class MishkaTunService : VpnService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifetime = VpnRuntimeHandoff.claim()
    private val lifecycleLock = Any()
    private var destroyed = false
    private var foregroundFailure: ProxyServiceStatus? = null
    private val storage by lazy { PlatformStorage(this) }
    private val controller by lazy { ProxyServiceController(this) }
    private val dynamicNotification by lazy {
        DynamicNotificationManager(this, scope, MishkaApplication.instance.connectionManager)
    }

    // 取 Koin 单例而非自建：store 的内存值是权威值，自建实例读不到 UI 侧刚落的设置
    private val overrideStore: OverrideJsonStore by inject()
    private val subscriptionRepository: SubscriptionRepositoryImpl by inject()
    private val selectionDao: SelectionDao by inject()
    private var foregroundReady = false
    private var commandJob: Job? = null
    private var notificationRefreshJob: Job? = null
    // 仅命令消费方预留和停止原生会话，join 后由清理路径接管。
    private var reservedSessionId: String? = null
    // 启动中等待 READY；排空后等待 RESUME_RESTART。
    private var pendingRestart: VpnRestart? = null
    private var lastRestart: VpnRestart? = null
    private var restartReadNanos = 0L
    private var revision: ProfileRevision? = null

    private data class VpnCommand(
        val action: String,
        val subscriptionId: String? = null,
        val startId: Int = 0,
        val reloadRequestNanos: Long = 0L,
        val generation: Long = -1,
        val error: String? = null,
        val ready: ProxyServiceStatus? = null,
        val wakeLock: PowerManager.WakeLock? = null,
        val signOutResult: ResultReceiver? = null,
    )

    // START 只启动可取消任务；STOP/RESTART 在同一个消费方等待它收敛，不能各自并发清理 fd。
    private val commands = Channel<VpnCommand>(Channel.UNLIMITED) {
        it.wakeLock.releaseQuietly()
        it.signOutResult?.send(Activity.RESULT_CANCELED, null)
    }
    private var startJob: Job? = null
    private var generation = 0L
    private var activeStartId = 0
    @Volatile
    private var latestStartId = 0

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.createChannels(this)
        try {
            startForeground(
                NotificationHelper.NOTIFICATION_ID_VPN,
                NotificationHelper.buildLoadingNotification(this),
            )
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            foregroundFailure = ProxyServiceStatus(
                ProxyState.Error,
                errorMessage = getString(R.string.error_foreground_failed, e.message ?: e.javaClass.simpleName),
            )
            stopSelf()
            return
        }
        foregroundReady = true
        commandJob = scope.launch {
            lifetime.awaitPredecessor()
            for (command in commands) {
                try {
                    when (command.action) {
                        ACTION_START -> startRequestedSession(command)
                        ACTION_RESTART -> restartRequestedSession(command)
                        ACTION_RECONFIGURE, ACTION_RESTART_SUBSCRIPTION -> requestReload(command)
                        ACTION_RESUME_RESTART -> if (generation == command.generation) resumeRestart()
                        ACTION_STOP -> stopProxy(command.startId)
                        ACTION_TAILSCALE_SIGN_OUT -> signOutTailscale(command)
                        ACTION_FAILED -> if (generation == command.generation) stopProxy(activeStartId, command.error)
                        ACTION_READY -> if (generation == command.generation && publishReady(requireNotNull(command.ready))) {
                            pendingRestart?.let { drainForRestart(it) }
                        }
                        ACTION_REFRESH -> if (ProxyServiceBridge.state.value.state == ProxyState.Running) {
                            dynamicNotification.stop()
                            dynamicNotification.startOrFallbackStatic(storage, ProxyServiceBridge.state.value.standaloneTailscale)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "VPN command failed", e)
                    stopProxy(command.startId.takeIf { it > 0 } ?: activeStartId, e.describe())
                } finally {
                    command.wakeLock.releaseQuietly()
                }
            }
        }
        // 监听动态通知设置变化，实时切换通知样式
        notificationRefreshJob = scope.launch {
            lifetime.awaitPredecessor()
            ProxyServiceBridge.notificationRefresh.collect {
                commands.trySend(VpnCommand(ACTION_REFRESH))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val signOutResult = intent?.takeIf { it.action == ACTION_TAILSCALE_SIGN_OUT }?.let {
            IntentCompat.getParcelableExtra(it, EXTRA_SIGN_OUT_RESULT, ResultReceiver::class.java)
        }
        if (!foregroundReady) {
            TransitionWakeLock.releaseHandoff(intent)
            signOutResult?.send(Activity.RESULT_CANCELED, null)
            return START_NOT_STICKY
        }
        latestStartId = startId
        try {
            val command = when (intent?.action) {
                ACTION_START, ACTION_STOP, ACTION_RESTART, ACTION_RECONFIGURE, ACTION_RESTART_SUBSCRIPTION,
                ACTION_TAILSCALE_SIGN_OUT -> VpnCommand(
                    action = requireNotNull(intent.action),
                    subscriptionId = intent.getStringExtra(ProxyServiceController.EXTRA_SUBSCRIPTION_ID),
                    startId = startId,
                    reloadRequestNanos = intent.getLongExtra(EXTRA_RELOAD_REQUEST_NANOS, 0L),
                    wakeLock = TransitionWakeLock.acquire(
                        this,
                        WAKELOCK_TAG_COMMAND,
                        TransitionWakeLock.SERVICE_COMMAND_TIMEOUT_MS,
                    ),
                    signOutResult = signOutResult,
                )

                null, SERVICE_INTERFACE -> VpnCommand(
                    action = ACTION_START,
                    startId = startId,
                    wakeLock = TransitionWakeLock.acquire(
                        this,
                        WAKELOCK_TAG_COMMAND,
                        TransitionWakeLock.SERVICE_COMMAND_TIMEOUT_MS,
                    ),
                )

                else -> null
            }
            if (command != null && commands.trySend(command).isFailure) {
                command.wakeLock.releaseQuietly()
                command.signOutResult?.send(Activity.RESULT_CANCELED, null)
            }
        } finally {
            TransitionWakeLock.releaseHandoff(intent)
        }
        val state = ProxyServiceBridge.state.value.state
        val sticky = intent?.action != ACTION_STOP &&
            (intent?.action != ACTION_TAILSCALE_SIGN_OUT || (state != ProxyState.Stopped && state != ProxyState.Error))
        return if (sticky) START_STICKY else START_NOT_STICKY
    }

    private fun startRequestedSession(command: VpnCommand) {
        val requestedId = command.subscriptionId
        val id = if (requestedId == ProxyServiceController.STANDALONE_ID) {
            val target = controller.startableSessionId(requestedId)
            if (target == null) {
                ignoreStart(command.startId)
                return
            }
            controller.authorizeVpnStart(target)
        } else {
            controller.prepareVpnStart(requestedId)
        }
        if (id == null) stopSelfResult(command.startId) else startProxy(id, command.startId)
    }

    private suspend fun restartRequestedSession(command: VpnCommand) {
        activeStartId = command.startId
        drainForRestart(VpnRestart.Explicit)
    }

    private suspend fun requestReload(command: VpnCommand) {
        if (reservedSessionId == null && pendingRestart == null) {
            ignoreStart(command.startId)
            return
        }
        activeStartId = command.startId
        val incoming = if (command.action == ACTION_RECONFIGURE) {
            VpnRestart.Current
        } else {
            if (reservedSessionId == null || reservedSessionId == ProxyServiceController.STANDALONE_ID ||
                command.subscriptionId?.let { !controller.isActiveSubscription(it) } == true
            ) return
            VpnRestart.Subscription
        }
        // Android 投递可能滞后于已读取最新设置的重启。
        if (lastRestart?.includes(incoming, command.reloadRequestNanos, restartReadNanos) == true) return
        val pending = pendingRestart?.followedBy(incoming) ?: incoming
        if (reservedSessionId != null && ProxyServiceBridge.state.value.state == ProxyState.Running) {
            drainForRestart(pending)
        } else {
            pendingRestart = pending
        }
    }

    private suspend fun drainForRestart(restart: VpnRestart) {
        if (restart == VpnRestart.Subscription && controller.subscriptionRestartTarget() == null) {
            pendingRestart = null
            return
        }
        stopSession()
        pendingRestart = restart
        // 排空期间收到的命令先执行：重新配置会合并，STOP 可取消重启。
        val wakeLock = TransitionWakeLock.acquire(this, WAKELOCK_TAG_COMMAND, TransitionWakeLock.SERVICE_COMMAND_TIMEOUT_MS)
        if (commands.trySend(VpnCommand(ACTION_RESUME_RESTART, generation = generation, wakeLock = wakeLock)).isFailure) {
            wakeLock.releaseQuietly()
        }
    }

    private fun resumeRestart() {
        val restart = pendingRestart ?: return
        pendingRestart = null
        val readNanos = SystemClock.elapsedRealtimeNanos()
        val id = restart.resolve(
            current = { controller.startableSessionId()?.let(controller::authorizeVpnStart) },
            // 仅订阅重载不回退到仅 Tailscale 会话。
            subscription = { controller.startableSubscriptionId()?.let(controller::authorizeVpnStart) },
            explicit = { controller.prepareVpnStart(null) },
        )
        if (id == null) {
            ProxyServiceBridge.markStoppedUnlessError()
            stopSelfResult(activeStartId)
        } else {
            startProxy(id, activeStartId)
            lastRestart = restart
            restartReadNanos = readNanos
        }
    }

    private fun publishReady(ready: ProxyServiceStatus): Boolean = synchronized(lifecycleLock) {
        if (destroyed) return false
        ProxyServiceBridge.updateState(ready)
        storage.putString(StorageKeys.SERVICE_WAS_RUNNING, "true")
        dynamicNotification.startOrFallbackStatic(storage, ready.standaloneTailscale)
        true
    }

    private fun ignoreStart(startId: Int) {
        if (reservedSessionId != null || pendingRestart != null) activeStartId = startId else stopSelfResult(startId)
    }

    private fun startProxy(subscriptionId: String, startId: Int) {
        activeStartId = startId
        if (reservedSessionId != null) return
        pendingRestart = null
        // Reserve before launching so stop() also cancels a start that hasn't entered JNI yet.
        try {
            check(EmbeddedVpnNative.prepare()) { "VPN core already reserved" }
        } catch (e: LinkageError) {
            throw IllegalStateException("Could not load embedded VPN core", e)
        }
        reservedSessionId = subscriptionId
        val runGeneration = ++generation
        ProxyServiceBridge.updateState(
            ProxyServiceStatus(ProxyState.Starting, standaloneTailscale = subscriptionId == ProxyServiceController.STANDALONE_ID),
            StartupProgress(StartupStage.Preparing),
        )
        val startWakeLock = TransitionWakeLock.acquire(
            this,
            WAKELOCK_TAG_START,
            TransitionWakeLock.SERVICE_START_TIMEOUT_MS,
        )
        val job = scope.launch {
            try {
                val ready = startSession(subscriptionId)
                ensureActive()
                commands.trySend(VpnCommand(ACTION_READY, generation = runGeneration, ready = ready))
            } catch (e: CancellationException) {
                // A cancelled dependency can fail a start while its generation is still active.
                if (isActive) commands.trySend(
                    VpnCommand(ACTION_FAILED, generation = runGeneration, error = e.describe())
                )
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "VPN startup failed", e)
                commands.trySend(
                    VpnCommand(
                        ACTION_FAILED,
                        generation = runGeneration,
                        error = getString(R.string.error_generic_start_failed, e.describe()),
                    )
                )
            }
        }
        job.invokeOnCompletion { startWakeLock.releaseQuietly() }
        startJob = job
    }

    private suspend fun startSession(subscriptionId: String): ProxyServiceStatus {
        ProfileFileOps.prepareBundledGeodata(this)
        val standalone = subscriptionId == ProxyServiceController.STANDALONE_ID
        val workRoot = ProfileFileOps.getWorkDir(this)
        val (workDir, ageSecretKey, selections) = if (standalone) {
            val dir = File(workRoot, "tailscale-session")
            require(!Files.isSymbolicLink(dir.toPath())) { "Unsafe standalone session directory" }
            Files.createDirectories(dir.toPath())
            Triple(dir, "", emptyMap<String, String>())
        } else subscriptionRepository.withProfileLock {
            val subscription = checkNotNull(subscriptionRepository.queryImported(subscriptionId)) {
                "Profile $subscriptionId not found"
            }
            val lease = ProfileRevision.acquire(this, subscriptionId).also { revision = it }
            val selections = selectionDao.queryByUUID(subscriptionId).associate { it.proxy to it.selected }
            Triple(lease.workDir, subscription.ageSecretKey, selections)
        }
        currentCoroutineContext().ensureActive()
        val userOverride = overrideStore.load()

        val ipv6 = storage.getString(StorageKeys.VPN_ALLOW_IPV6, "false") == "true"
        val tailscale = RuntimeOverrideBuilder.tailscaleConfig(storage, workRoot, ipv6)
        check(!standalone || tailscale != null) { "Tailscale was disabled during startup" }
        if (tailscale != null) TailscaleRuntime.update(TailscalePhase.Connecting)
        val splitTailnet = standalone && tailscale?.exitNode.isNullOrEmpty()
        val bypassPrivate = if (standalone) tailscale?.exitNodeAllowLanAccess == true else
            storage.getString(StorageKeys.VPN_BYPASS_PRIVATE_NETWORK, "true") == "true"
        val network = SystemDnsObserver(this).snapshot()
        val controllerAddress = userOverride.resolveExternalController()
        val request = ConfigGenerator.SessionConfig(
            workDir = workDir.canonicalPath,
            override = RuntimeOverrideBuilder.build(
                userOverride,
                runtimeMode = storage.getString(StorageKeys.WIFI_POLICY_RUNTIME_MODE, ""),
            ),
            ageSecretKey = ageSecretKey,
            externalController = controllerAddress,
            fallbackSecret = UUID.randomUUID().toString(),
            profileEgress = "@mishka-profile-${UUID.randomUUID()}",
            allowProfileLan = userOverride.allowLan == true,
            tun = RuntimeOverrideBuilder.tunConfig(
                userOverride.tun?.stack,
                ipv6,
                hijack = !standalone && storage.getString(StorageKeys.VPN_DNS_HIJACKING, "true") == "true",
            ),
            networkHandle = network.handle,
            networkInterface = network.interfaceName,
            networkGateway = network.gateway,
            systemDns = network.servers,
            selections = selections,
            tailscale = tailscale,
            standalone = standalone,
        )
        val config = ConfigGenerator.encode(request)
        val httpListener = if (!standalone && storage.getString(StorageKeys.VPN_SYSTEM_PROXY, "true") != "false") {
            val fd = EmbeddedVpnNative.createHttpListener()
            check(fd >= 0) { "Cannot bind system HTTP proxy listener" }
            ParcelFileDescriptor.adoptFd(fd)
        } else null
        val result = httpListener.use { http ->
            val proxyAddress = http?.let {
                val host = EmbeddedVpnNative.httpListenerAddress(it.fd)
                val port = EmbeddedVpnNative.httpListenerPort(it.fd)
                check(host != null && port in 1..65535) { "Invalid system HTTP listener address" }
                host to port
            }
            currentCoroutineContext().ensureActive()
            ProxyServiceBridge.updateStartupProgress(StartupProgress(StartupStage.EstablishingVpn))
            val tun = establishVpn(storage, ipv6, proxyAddress, tailscale?.routes.orEmpty(), splitTailnet, bypassPrivate)
                ?: error(getString(R.string.error_vpn_denied))
            tun.use {
                currentCoroutineContext().ensureActive()
                ProxyServiceBridge.updateStartupProgress(StartupProgress(StartupStage.StartingCore))
                EmbeddedVpnNative.start(config, it.fd, http?.fd ?: -1, VpnCallbacks(this))
            }
        }
        val session = ConfigGenerator.decodeResult(result)
        return ProxyServiceStatus(
            ProxyState.Running, secret = session.secret, externalController = controllerAddress,
            startTime = Clock.System.now().toEpochMilliseconds(),
            profileEgress = session.profileEgress,
            profileTrustCertificates = session.trustCertificates,
            standaloneTailscale = standalone,
            tailscaleEnabled = tailscale != null,
            tailscaleRoutes = tailscale?.routes.orEmpty(),
        )
    }

    private fun establishVpn(
        storage: PlatformStorage,
        ipv6: Boolean,
        proxyAddress: Pair<String, Int>?,
        tailscaleRoutes: List<String>,
        splitTailnet: Boolean,
        bypassPrivate: Boolean,
    ): ParcelFileDescriptor? = Builder().apply {
        addAddress(RuntimeOverrideBuilder.VPN_GATEWAY, RuntimeOverrideBuilder.VPN_PREFIX)
        setMtu(RuntimeOverrideBuilder.VPN_TUN_MTU)
        setSession("Mishka")
        setBlocking(false)
        if (splitTailnet) {
            addRoute(RuntimeOverrideBuilder.VPN_DNS, 32)
        } else if (bypassPrivate) {
            resources.getStringArray(R.array.bypass_private_route).forEach { cidr ->
                val (address, prefix) = cidr.split("/")
                addRoute(address, prefix.toInt())
            }
            addRoute(RuntimeOverrideBuilder.VPN_DNS, 32)
        } else {
            addRoute("0.0.0.0", 0)
        }
        if (ipv6) {
            addAddress(RuntimeOverrideBuilder.VPN_GATEWAY6, RuntimeOverrideBuilder.VPN_PREFIX6)
            if (splitTailnet) {
                addRoute(RuntimeOverrideBuilder.VPN_DNS6, 128)
            } else if (bypassPrivate) {
                resources.getStringArray(R.array.bypass_private_route6).forEach { cidr ->
                    val (address, prefix) = cidr.split("/")
                    addRoute(address, prefix.toInt())
                }
                addRoute(RuntimeOverrideBuilder.VPN_DNS6, 128)
            } else {
                addRoute("::", 0)
            }
        } else if (splitTailnet) {
            allowFamily(OsConstants.AF_INET6)
        }
        tailscaleRoutes.forEach { cidr ->
            val separator = cidr.indexOf('/')
            addRoute(cidr.substring(0, separator), cidr.substring(separator + 1).toInt())
        }
        // 开关控制的是额外 DNS 的劫持范围，虚拟 DNS 本身始终对应用可用。
        addDnsServer(RuntimeOverrideBuilder.VPN_DNS)
        if (ipv6) addDnsServer(RuntimeOverrideBuilder.VPN_DNS6)
        if (storage.getString(StorageKeys.VPN_ALLOW_BYPASS, "true") == "true") allowBypass()

        val packages = storage.getStringSet(StorageKeys.APP_PROXY_PACKAGES, emptySet())
        when (storage.getString(StorageKeys.APP_PROXY_MODE, "AllowAll")) {
            "AllowSelected" -> {
                // self 必须绕过：空/已卸载名单不能退化为默认全允许。
                val installed = packages.filter { pkg ->
                    try {
                        packageManager.getApplicationInfo(pkg, 0).uid != android.os.Process.myUid()
                    } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                        false
                    }
                }
                check(installed.isNotEmpty()) { getString(R.string.error_vpn_no_selected_apps) }
                installed.forEach { addAllowedApplication(it) }
            }

            "DenySelected" -> {
                addDisallowedApplication(packageName)
                packages.filter { it != packageName }.forEach { pkg ->
                    try {
                        addDisallowedApplication(pkg)
                    } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                        // 用户可能在配置名单后卸载应用。
                    }
                }
            }

            else -> addDisallowedApplication(packageName)
        }
        setMetered(false)
        proxyAddress?.let { (address, port) ->
            val exclusions = HTTP_PROXY_BLACK_LIST + if (bypassPrivate) HTTP_PROXY_LOCAL_LIST else emptyList()
            setHttpProxy(android.net.ProxyInfo.buildDirectProxy(address, port, exclusions))
        }
    }.establish()

    private suspend fun stopSession() {
        ++generation
        pendingRestart = null
        lastRestart = null
        while (true) {
            try {
                val wasReserved = reservedSessionId != null
                if (wasReserved) {
                    val previous = ProxyServiceBridge.state.value
                    ProxyServiceBridge.updateState(
                        ProxyServiceStatus(
                            ProxyState.Stopping,
                            standaloneTailscale = previous.standaloneTailscale,
                            tailscaleEnabled = previous.tailscaleEnabled,
                        ),
                    )
                    startJob?.cancel()
                    EmbeddedVpnNative.stop() // Interrupt a blocking start before joining it.
                    reservedSessionId = null
                }
                startJob?.join()
                startJob = null
                if (wasReserved) TailscaleRuntime.update(TailscalePhase.Stopped)
                dynamicNotification.stop()
                revision?.release()
                revision = null
                storage.putString(StorageKeys.SERVICE_WAS_RUNNING, "false")
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep the revision and handoff barrier while any resource still needs cleanup.
                Log.e(TAG, "VPN cleanup is still pending", e)
                ProxyServiceBridge.markError(e.describe())
                delay(250)
            }
        }
    }

    private suspend fun signOutTailscale(command: VpnCommand) {
        var result = Activity.RESULT_CANCELED
        try {
            val previous = ProxyServiceBridge.state.value
            val hadPendingRestart = pendingRestart
            val restartDrained = reservedSessionId == null && hadPendingRestart != null
            pendingRestart = null
            val stop = reservedSessionId != null && (previous.state != ProxyState.Running || previous.tailscaleEnabled)
            // 等启动和原生节点完全退出，避免退出过程中把旧身份重新写回磁盘。
            if (stop) stopSession()
            val clearedSettings = storage.clearTailscaleSignIn()
            val clearedIdentity = try {
                AppOwnedFiles.delete(TailscaleIdentity.directory(ProfileFileOps.getWorkDir(this)))
                true
            } catch (e: IOException) {
                Log.e(TAG, "Could not clear Tailscale identity", e)
                false
            }
            if (clearedSettings && clearedIdentity) result = Activity.RESULT_OK

            // 清设置失败时不重拉会话，避免仍启用的 Tailscale 将已删身份重新写回；
            // 仅在排空重启或原非独立会话时恢复纯订阅。
            val shouldRestoreSubscription = clearedSettings && (stop || restartDrained) &&
                (hadPendingRestart != null || !previous.standaloneTailscale)
            val subscriptionId = if (shouldRestoreSubscription) {
                controller.startableSubscriptionId()?.let(controller::authorizeVpnStart)
            } else null
            if (subscriptionId != null) {
                startProxy(subscriptionId, command.startId)
            } else if (reservedSessionId != null) {
                activeStartId = command.startId
            } else {
                ProxyServiceBridge.markStoppedUnlessError()
                stopSelfResult(command.startId)
            }
        } finally {
            command.signOutResult?.send(result, null)
        }
    }

    private suspend fun stopProxy(startId: Int = 0, error: String? = null) {
        stopSession()
        if (error == null) {
            ProxyServiceBridge.markStoppedUnlessError()
        } else {
            if (storage.getString(StorageKeys.TAILSCALE_FEATURE_ENABLED, "false") == "true" &&
                storage.getString(StorageKeys.TAILSCALE_ENABLED, "false") == "true"
            ) {
                TailscaleRuntime.update(TailscalePhase.Error)
            }
            ProxyServiceBridge.markError(error)
        }
        // 新的 START 已投递时不能终止承载它的 Service。
        if (startId > 0) stopSelfResult(startId) else stopSelf()
    }

    override fun onDestroy() {
        synchronized(lifecycleLock) { destroyed = true }
        foregroundReady = false
        commands.cancel()
        notificationRefreshJob?.cancel()
        // onDestroy must return promptly, even if the native call or an older Service is draining.
        val teardown = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        teardown.launch {
            commandJob?.join()
            lifetime.awaitPredecessor()
            stopSession()
            scope.cancel()
            scope.coroutineContext[Job]?.join()
            foregroundFailure?.let(ProxyServiceBridge::updateState)
                ?: ProxyServiceBridge.markStoppedUnlessError()
            lifetime.finish()
            teardown.cancel()
            Log.i(TAG, "VPN Service resources released")
        }
        Log.i(TAG, "MishkaTunService destroyed")
        super.onDestroy()
    }

    override fun onRevoke() {
        Log.i(TAG, "VPN revoked by system")
        commands.trySend(VpnCommand(ACTION_STOP, startId = latestStartId))
    }

    companion object {
        private const val TAG = "MishkaTunService"

        const val ACTION_START = "top.yukonga.mishka.START"
        const val ACTION_STOP = "top.yukonga.mishka.STOP"
        const val ACTION_RESTART = "top.yukonga.mishka.RESTART"
        internal const val ACTION_RECONFIGURE = "top.yukonga.mishka.RECONFIGURE"
        internal const val ACTION_RESTART_SUBSCRIPTION = "top.yukonga.mishka.RESTART_SUBSCRIPTION"
        private const val ACTION_RESUME_RESTART = "resume-restart"
        internal const val ACTION_TAILSCALE_SIGN_OUT = "top.yukonga.mishka.TAILSCALE_SIGN_OUT"
        internal const val EXTRA_SIGN_OUT_RESULT = "tailscale_sign_out_result"
        internal const val EXTRA_RELOAD_REQUEST_NANOS = "reload_request_nanos"
        private const val ACTION_READY = "session-ready"
        private const val ACTION_FAILED = "session-failed"
        private const val ACTION_REFRESH = "notification-refresh"
        private const val WAKELOCK_TAG_COMMAND = "mishka:vpn-command"
        private const val WAKELOCK_TAG_START = "mishka:vpn-start"

        private val HTTP_PROXY_LOCAL_LIST = listOf(
            "localhost", "*.local", "127.*", "10.*", "172.16.*",
            "172.17.*", "172.18.*", "172.19.*", "172.20.*",
            "172.21.*", "172.22.*", "172.23.*", "172.24.*",
            "172.25.*", "172.26.*", "172.27.*", "172.28.*",
            "172.29.*", "172.30.*", "172.31.*", "192.168.*",
        )

        private val HTTP_PROXY_BLACK_LIST = listOf(
            "*zhihu.com", "*zhimg.com", "*jd.com", "*360buyimg.com",
            "100ime-iat-api.xfyun.cn",
        )
    }
}

internal enum class VpnRestart {
    Current,
    Subscription,
    Explicit;

    fun followedBy(reload: VpnRestart): VpnRestart = if (reload == Subscription) this else reload

    fun includes(reload: VpnRestart, requestedAt: Long, readAt: Long): Boolean =
        requestedAt > 0L && requestedAt < readAt && (this != Subscription || reload == Subscription)

    inline fun resolve(current: () -> String?, subscription: () -> String?, explicit: () -> String?): String? =
        when (this) {
            Current -> current()
            Subscription -> subscription()
            Explicit -> explicit()
        }
}
