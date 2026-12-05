package top.yukonga.mishka.service

import android.annotation.SuppressLint
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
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
import top.yukonga.mishka.service.TransitionWakeLock.releaseQuietly
import top.yukonga.mishka.util.describe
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
    // Only the command consumer reserves/stops the native session. Teardown takes over after join.
    private var reserved = false
    private var revision: ProfileRevision? = null

    private data class VpnCommand(
        val action: String,
        val subscriptionId: String? = null,
        val startId: Int = 0,
        val generation: Long = -1,
        val error: String? = null,
        val ready: ProxyServiceStatus? = null,
        val wakeLock: PowerManager.WakeLock? = null,
    )

    // START 只启动可取消任务；STOP/RESTART 在同一个消费方等待它收敛，不能各自并发清理 fd。
    private val commands = Channel<VpnCommand>(Channel.UNLIMITED) { it.wakeLock.releaseQuietly() }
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
                        ACTION_START, ACTION_RESTART -> {
                            if (command.action == ACTION_RESTART) stopSession()
                            val id = controller.resolveStartSubscriptionId(command.subscriptionId)
                            if (id == null) stopSelfResult(command.startId) else startProxy(id, command.startId)
                        }

                        ACTION_STOP -> stopProxy(command.startId)
                        ACTION_FAILED -> if (generation == command.generation) stopProxy(activeStartId, command.error)
                        ACTION_READY -> if (generation == command.generation) synchronized(lifecycleLock) {
                            if (!destroyed) {
                                ProxyServiceBridge.updateState(requireNotNull(command.ready))
                                storage.putString(StorageKeys.SERVICE_WAS_RUNNING, "true")
                                dynamicNotification.startOrFallbackStatic(storage)
                            }
                        }
                        ACTION_REFRESH -> if (ProxyServiceBridge.state.value.state == ProxyState.Running) {
                            dynamicNotification.stop()
                            dynamicNotification.startOrFallbackStatic(storage)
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
        if (!foregroundReady) {
            TransitionWakeLock.releaseHandoff(intent)
            return START_NOT_STICKY
        }
        latestStartId = startId
        try {
            val command = when (intent?.action) {
                ACTION_START, ACTION_STOP, ACTION_RESTART -> VpnCommand(
                    action = requireNotNull(intent.action),
                    subscriptionId = intent.getStringExtra(ProxyServiceController.EXTRA_SUBSCRIPTION_ID),
                    startId = startId,
                    wakeLock = TransitionWakeLock.acquire(
                        this,
                        WAKELOCK_TAG_COMMAND,
                        TransitionWakeLock.SERVICE_COMMAND_TIMEOUT_MS,
                    ),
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
            }
        } finally {
            TransitionWakeLock.releaseHandoff(intent)
        }
        return START_STICKY
    }

    private fun startProxy(subscriptionId: String, startId: Int) {
        activeStartId = startId
        if (reserved) return
        // Reserve before launching so stop() also cancels a start that hasn't entered JNI yet.
        try {
            check(EmbeddedVpnNative.prepare()) { "VPN core already reserved" }
        } catch (e: LinkageError) {
            throw IllegalStateException("Could not load embedded VPN core", e)
        }
        reserved = true
        val runGeneration = ++generation
        ProxyServiceBridge.updateState(
            ProxyServiceStatus(ProxyState.Starting), StartupProgress(StartupStage.Preparing),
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
        val (lease, ageSecretKey, selections) = subscriptionRepository.withProfileLock {
            val subscription = checkNotNull(subscriptionRepository.queryImported(subscriptionId)) {
                "Profile $subscriptionId not found"
            }
            val lease = ProfileRevision.acquire(this, subscriptionId).also { revision = it }
            val selections = selectionDao.queryByUUID(subscriptionId).associate { it.proxy to it.selected }
            Triple(lease, subscription.ageSecretKey, selections)
        }
        currentCoroutineContext().ensureActive()
        val userOverride = overrideStore.load()

        val ipv6 = storage.getString(StorageKeys.VPN_ALLOW_IPV6, "false") == "true"
        val network = SystemDnsObserver(this).snapshot()
        val controllerAddress = userOverride.resolveExternalController()
        val request = ConfigGenerator.SessionConfig(
            workDir = lease.workDir.canonicalPath,
            override = RuntimeOverrideBuilder.build(
                userOverride, ipv6,
                hijack = storage.getString(StorageKeys.VPN_DNS_HIJACKING, "true") == "true",
                runtimeMode = storage.getString(StorageKeys.WIFI_POLICY_RUNTIME_MODE, ""),
            ),
            ageSecretKey = ageSecretKey,
            externalController = controllerAddress,
            fallbackSecret = UUID.randomUUID().toString(),
            profileEgress = "@mishka-profile-${UUID.randomUUID()}",
            gateway = buildString {
                append("${RuntimeOverrideBuilder.VPN_GATEWAY}/${RuntimeOverrideBuilder.VPN_PREFIX}")
                if (ipv6) append(",${RuntimeOverrideBuilder.VPN_GATEWAY6}/${RuntimeOverrideBuilder.VPN_PREFIX6}")
            },
            networkHandle = network.handle,
            systemDns = network.servers,
            selections = selections,
        )
        val config = ConfigGenerator.encode(request)
        val httpListener = if (storage.getString(StorageKeys.VPN_SYSTEM_PROXY, "true") != "false") {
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
            val tun = establishVpn(storage, ipv6, proxyAddress) ?: error(getString(R.string.error_vpn_denied))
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
        )
    }

    private fun establishVpn(
        storage: PlatformStorage,
        ipv6: Boolean,
        proxyAddress: Pair<String, Int>?,
    ): ParcelFileDescriptor? = Builder().apply {
        addAddress(RuntimeOverrideBuilder.VPN_GATEWAY, RuntimeOverrideBuilder.VPN_PREFIX)
        setMtu(RuntimeOverrideBuilder.VPN_TUN_MTU)
        setSession("Mishka")
        setBlocking(false)
        val bypassPrivate = storage.getString(StorageKeys.VPN_BYPASS_PRIVATE_NETWORK, "true") == "true"
        if (bypassPrivate) {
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
            if (bypassPrivate) {
                resources.getStringArray(R.array.bypass_private_route6).forEach { cidr ->
                    val (address, prefix) = cidr.split("/")
                    addRoute(address, prefix.toInt())
                }
                addRoute(RuntimeOverrideBuilder.VPN_DNS6, 128)
            } else {
                addRoute("::", 0)
            }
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
        while (true) {
            try {
                if (reserved) {
                    ProxyServiceBridge.updateState(ProxyServiceStatus(ProxyState.Stopping))
                    startJob?.cancel()
                    EmbeddedVpnNative.stop() // Interrupt a blocking start before joining it.
                    reserved = false
                }
                startJob?.join()
                startJob = null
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

    private suspend fun stopProxy(startId: Int = 0, error: String? = null) {
        stopSession()
        if (error == null) ProxyServiceBridge.markStoppedUnlessError() else ProxyServiceBridge.markError(error)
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
