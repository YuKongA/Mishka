package top.yukonga.mishka.viewmodel

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.ktor.http.Url
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.mishka.R
import top.yukonga.mishka.data.api.MihomoConnectionManager
import top.yukonga.mishka.data.api.RuleLatencyTester
import top.yukonga.mishka.data.repository.OverrideJsonStore
import top.yukonga.mishka.domain.model.ConnectionInfo
import top.yukonga.mishka.domain.model.DelayResult
import top.yukonga.mishka.domain.model.MihomoConfig
import top.yukonga.mishka.domain.model.ProvidersResponse
import top.yukonga.mishka.domain.model.Subscription
import top.yukonga.mishka.domain.model.SubscriptionInfo
import top.yukonga.mishka.domain.model.TunOverride
import top.yukonga.mishka.domain.repository.MihomoRepository
import top.yukonga.mishka.platform.ExternalProxyAction
import top.yukonga.mishka.platform.ExternalProxyOutcome
import top.yukonga.mishka.platform.NetworkAddressType
import top.yukonga.mishka.platform.PlatformSystemInfo
import top.yukonga.mishka.platform.ProxyServiceController
import top.yukonga.mishka.platform.ProxyState
import top.yukonga.mishka.platform.StartupProgress
import top.yukonga.mishka.platform.TailscaleExitPhase
import top.yukonga.mishka.platform.TailscaleRuntime
import top.yukonga.mishka.platform.showToast
import top.yukonga.mishka.util.FormatUtils
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** 低频状态：mihomo 运行状态、配置、代理组、延迟、错误等；改变频率与生命周期事件相当 */
@Immutable
data class HomeUiState(
    val isRunning: Boolean = false,
    val isStarting: Boolean = false,
    val isStopping: Boolean = false,
    val isRestarting: Boolean = false,
    val standaloneTailscale: Boolean = false,
    // 设置偏好可先于会话切换；实际运行态见 standaloneTailscale。
    val tailscaleOnly: Boolean = false,
    val tailscaleEnabled: Boolean = false,
    val tailscaleExitNode: String? = null,
    @StringRes val tailscaleExitStatusMessage: Int? = null,
    val mode: String = "--",
    val tunStack: String = "",
    val ipv6: Boolean = false,
    val config: MihomoConfig? = null,
    val subscription: SubscriptionInfo? = null,
    val providerTraffic: ImmutableList<ProviderTrafficInfo> = persistentListOf(),
    val isProviderTrafficLoading: Boolean = false,
    val providerTrafficLoadFailed: Boolean = false,
    val latencyXiaomi: Int = -1,
    val latencyCloudflare: Int = -1,
    val latencyGoogle: Int = -1,
    val isTestingLatency: Boolean = false,
    // false = 本轮退回了组拨测、未经规则引擎，UI 据此标注
    val latencyViaRules: Boolean = true,
    val version: String = "",
    val errorMessage: String = "",
)

@Immutable
data class ProviderTrafficInfo(
    val id: String,
    val name: String,
    val nodeCount: Int,
    val updatedAt: String,
    // subscription-userinfo 缺失时 false：UI 仅隐藏流量面板，不整卡过滤
    val hasTraffic: Boolean,
    val upload: Long,
    val download: Long,
    val total: Long,
    val expire: Long,
)

// mihomo 的 "default" 特殊 provider（proxies: 段运行时聚合）的 vehicleType，非订阅集合，展示与更新都排除
private const val VEHICLE_TYPE_COMPATIBLE = "Compatible"

/**
 * 流量历史窗口：最近 [HomeViewModel.TRAFFIC_HISTORY_CAPACITY] 个采样点的原始字节速率，用于绘制折线图。
 * [seq] 单调递增，UI 侧既拿它作滑入动画的 key 也作动画目标值——比对 list 内容无法区分「新点与上一点等值」。
 */
@Immutable
data class TrafficHistory(
    val up: ImmutableList<Long> = persistentListOf(),
    val down: ImmutableList<Long> = persistentListOf(),
    val seq: Int = 0,
)

/** 高频流量快照：每 100–500ms 更新，独立 Flow 隔离重组 */
@Immutable
data class SpeedSnapshot(
    val uploadSpeed: String = "-- B/s",
    val downloadSpeed: String = "-- B/s",
    val history: TrafficHistory = TrafficHistory(),
)

/** 主页连通性体检的三个探针；URL 一律用 http 明文，避免 TLS 握手把测量口径拉长 */
enum class LatencyProbe(val url: String) {
    Xiaomi("http://connect.rom.miui.com/generate_204"),
    Cloudflare("http://www.cloudflare.com/cdn-cgi/trace"),
    Google("http://www.google.com/generate_204"),
}

/**
 * 单条连接的瞬时速率，由相邻两次 `/connections` 快照的累计字节差分得出。
 * mihomo 只给累计量，不给速率——长连接的累计值会一直很大，据此排序看不出「此刻谁在跑」。
 */
@Immutable
data class ConnectionRate(
    val id: String,
    val host: String,
    val node: String,
    val uploadRate: Long,
    val downloadRate: Long,
)

/** VPN 网卡与应用进程采样，前台每 2 秒更新。 */
@Immutable
data class SystemInfoSnapshot(
    val localIp: String = "--",
    val interfaceName: String = "--",
    val addressType: NetworkAddressType = NetworkAddressType.Unknown,
    val cpuUsage: String = "--%",
    val memoryPss: String = "--",
)

class HomeViewModel(
    private val serviceController: ProxyServiceController,
    private val overrideStore: OverrideJsonStore,
    private val connectionManager: MihomoConnectionManager,
    private val latencyTester: RuleLatencyTester,
    private val systemInfo: PlatformSystemInfo,
    private val getActiveSubscriptionId: () -> String? = { null },
    private val activeSubscription: StateFlow<Subscription?> = MutableStateFlow(null).asStateFlow(),
    private val onLiveProviderInfo: (subscriptionId: String?, info: SubscriptionInfo?) -> Unit = { _, _ -> },
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        HomeUiState(mode = persistedMode(), tailscaleOnly = serviceController.prefersStandaloneTailscale())
    )
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private val _speedState = MutableStateFlow(SpeedSnapshot())
    val speedState: StateFlow<SpeedSnapshot> = _speedState.asStateFlow()

    private val _systemInfoState = MutableStateFlow(SystemInfoSnapshot())
    val systemInfoState: StateFlow<SystemInfoSnapshot> = _systemInfoState.asStateFlow()

    // 秒；-1 表示尚未启动/已重置（UI 层格式化时转为空串）
    private val _uptimeState = MutableStateFlow(-1L)
    val uptimeState: StateFlow<Long> = _uptimeState.asStateFlow()
    val startupProgress: StateFlow<StartupProgress?> = serviceController.startupProgress

    // 折线图的滑动窗口缓冲，仅在 viewModelScope(Main) 的 traffic collect 内访问，无需加锁
    private val upHistory = ArrayDeque<Long>(TRAFFIC_HISTORY_CAPACITY)
    private val downHistory = ArrayDeque<Long>(TRAFFIC_HISTORY_CAPACITY)
    private var trafficSeq = 0

    // null = 首轮差分未完成，空表 = 确实无活跃连接；UI 据此区分加载与空态
    private val _topConnectionRates = MutableStateFlow<ImmutableList<ConnectionRate>?>(null)
    val topConnectionRates: StateFlow<ImmutableList<ConnectionRate>?> = _topConnectionRates.asStateFlow()

    // 上一次 /connections 快照：id → [累计上传, 累计下载]，仅在 connectionRateJob 内访问
    private var prevConnectionBytes = emptyMap<String, LongArray>()
    private var prevConnectionAtMillis = 0L

    private var repository: MihomoRepository? = null
    private var latencyJob: Job? = null
    private var connectionRateJob: Job? = null
    private var trafficJob: Job? = null
    private var systemInfoJob: Job? = null
    private var runtimeConfigJob: Job? = null
    private var initialLoadJob: Job? = null
    private var providerTrafficJob: Job? = null
    private var providerTrafficRequestId = 0L
    private var repositorySubscriptionId: String? = null
    private var startTime: Long = 0
    private var uptimeJob: Job? = null

    /** UI 是否在前台，由 MainActivity 的 onStart/onStop 驱动，门控各轮询循环 */
    private val uiVisible = MutableStateFlow(true)

    // 已弹过 toast 的错误消息，用于抑制同一失败的重复提示；回到 Stopped 时清空
    private var lastErrorToast: String? = null

    init {
        // mihomo 客户端实例由 connectionManager 统一持有，HomeViewModel 不自建
        viewModelScope.launch {
            serviceController.status.collect { status ->
                when (status.state) {
                    ProxyState.Starting -> {
                        _uiState.value = _uiState.value.copy(
                            isRunning = false,
                            isStarting = true,
                            isStopping = false,
                            standaloneTailscale = status.standaloneTailscale,
                            tailscaleOnly = serviceController.prefersStandaloneTailscale(),
                            tailscaleEnabled = status.tailscaleEnabled,
                            subscription = activeSubscriptionInfo(),
                        )
                    }

                    ProxyState.Running -> {
                        _uiState.value = _uiState.value.copy(
                            isStarting = false,
                            isStopping = false,
                            isRestarting = false,
                            isRunning = true,
                            standaloneTailscale = status.standaloneTailscale,
                            tailscaleOnly = serviceController.prefersStandaloneTailscale(),
                            tailscaleEnabled = status.tailscaleEnabled,
                            subscription = activeSubscriptionInfo(),
                        )
                        startTime = if (status.startTime > 0) status.startTime else Clock.System.now().toEpochMilliseconds()
                    }

                    ProxyState.Stopping -> {
                        _uiState.value = _uiState.value.copy(
                            isRunning = false,
                            isStarting = false,
                            isStopping = true,
                            standaloneTailscale = status.standaloneTailscale,
                            tailscaleOnly = serviceController.prefersStandaloneTailscale(),
                            tailscaleEnabled = status.tailscaleEnabled,
                            tailscaleExitNode = null,
                            tailscaleExitStatusMessage = null,
                        )
                    }

                    ProxyState.Stopped -> {
                        _uiState.value = HomeUiState(
                            mode = persistedMode(),
                            tailscaleOnly = serviceController.prefersStandaloneTailscale(),
                        )
                        lastErrorToast = null
                        resetHotStates()
                    }

                    ProxyState.Error -> {
                        // errorMessage 不在首页渲染，Error 与 Stopped 视觉上无差别，失败必须弹出来。
                        // 跳过发布方已提示过的，同一条也只弹一次（Error 可能重复 emit）
                        val message = status.errorMessage
                        if (message.isNotBlank() && !status.errorNotified && message != lastErrorToast) {
                            lastErrorToast = message
                            showToast(message, long = true)
                        }
                        _uiState.value = HomeUiState(
                            errorMessage = message,
                            mode = persistedMode(),
                            tailscaleOnly = serviceController.prefersStandaloneTailscale(),
                        )
                        resetHotStates()
                    }
                }
            }
        }
        viewModelScope.launch {
            TailscaleRuntime.exitState.collect { exit ->
                val state = serviceController.status.value.state
                if (state != ProxyState.Starting && state != ProxyState.Running) return@collect
                val message = when (exit.phase) {
                    TailscaleExitPhase.Pending -> R.string.tailscale_exit_pending
                    TailscaleExitPhase.Error -> R.string.tailscale_exit_error
                    TailscaleExitPhase.Active, TailscaleExitPhase.Inactive -> null
                }
                _uiState.update {
                    it.copy(
                        tailscaleExitNode = exit.node.takeIf { exit.phase == TailscaleExitPhase.Active },
                        tailscaleExitStatusMessage = message,
                    )
                }
            }
        }
        // 订阅共享 connectionManager.repository：非 null 表示 mihomo Running，触发数据收集；
        // null 表示已停止，cancel 流并重置数据。close 由 manager 负责，此处不调用。
        viewModelScope.launch {
            connectionManager.repository.collect { repo ->
                repository = repo
                latencyJob?.cancel()
                latencyJob = null
                _uiState.update {
                    it.copy(
                        latencyXiaomi = -1,
                        latencyCloudflare = -1,
                        latencyGoogle = -1,
                        latencyViaRules = true,
                        isTestingLatency = false,
                    )
                }
                if (repo != null) {
                    connectToMihomo()
                } else {
                    disconnectStreams()
                }
            }
        }
        // activeSubscription 变化的两个驱动源：① 用户切 active 订阅 ② Repository merge 进
        // mihomo live provider 后 emit 新值。两种情况主页流量栏都需要即时刷新。
        viewModelScope.launch {
            activeSubscription.collect {
                if (_uiState.value.isRunning || _uiState.value.isStarting) {
                    _uiState.value = _uiState.value.copy(subscription = activeSubscriptionInfo())
                }
                if (repository != null && getActiveSubscriptionId() != repositorySubscriptionId) {
                    clearProviderTraffic()
                }
            }
        }
    }

    private fun connectToMihomo() {
        val repo = repository ?: return
        val subscriptionId = if (serviceController.status.value.standaloneTailscale) null else getActiveSubscriptionId()
        repositorySubscriptionId = subscriptionId
        // 立即用 DB 缓存填充流量栏；provider 流量随后由独立请求覆盖。
        _uiState.value = _uiState.value.copy(subscription = activeSubscriptionInfo())
        startTrafficCollection()
        startSystemInfoCollection()
        startRuntimeConfigRefresh()
        startUptimeCounter()
        initialLoadJob?.cancel()
        initialLoadJob = viewModelScope.launch {
            val config = loadConfig(repo)
            if (repository === repo && !hidesLatency()) startLatencyTest(repo, config, automatic = true)
        }
        refreshProviderTraffic(repo, subscriptionId)
    }

    private suspend fun loadConfig(repo: MihomoRepository): MihomoConfig? {
        val config = repo.getConfig().getOrNull()
        if (config != null && repository === repo) {
            _uiState.update {
                it.copy(
                    isRunning = true,
                    mode = config.mode,
                    tunStack = config.tun?.stack ?: "",
                    ipv6 = config.ipv6,
                    config = config,
                )
            }
        }
        repo.getVersion().onSuccess { version ->
            if (repository !== repo) return@onSuccess
            _uiState.update { it.copy(version = version.version) }
        }
        return config
    }

    /**
     * Provider 流量既用于主页汇总，也供底部弹窗逐项展示。每次连接和打开弹窗时刷新；
     * 请求 token 与 repository identity 双重校验，避免旧订阅的 HTTP 响应覆盖新订阅。
     */
    fun refreshProviderTraffic() {
        val repo = repository ?: return
        val subscriptionId = repositorySubscriptionId
        if (getActiveSubscriptionId() != subscriptionId) return
        refreshProviderTraffic(repo, subscriptionId)
    }

    private fun refreshProviderTraffic(repo: MihomoRepository, subscriptionId: String?) {
        providerTrafficJob?.cancel()
        val requestId = ++providerTrafficRequestId
        setProviderTrafficLoading(repo, subscriptionId, requestId)
        providerTrafficJob = viewModelScope.launch {
            loadProviderTrafficSnapshot(repo, subscriptionId, requestId)
        }
    }

    /**
     * 更新全部 provider：mihomo 仅在 provider 重新拉订阅时刷新 subscription-userinfo，
     * 纯 GET 读到的永远是上次更新的旧快照。逐个 PUT 触发更新（单个失败不中断，
     * 该 provider 保持旧数据），全部完成后统一重读快照并把聚合推回 Repository。
     */
    fun updateAllProviders() {
        val repo = repository ?: return
        val subscriptionId = repositorySubscriptionId
        if (getActiveSubscriptionId() != subscriptionId) return
        providerTrafficJob?.cancel()
        val requestId = ++providerTrafficRequestId
        setProviderTrafficLoading(repo, subscriptionId, requestId)
        providerTrafficJob = viewModelScope.launch {
            val names = repo.getProviders().getOrNull()?.providers.orEmpty()
                .filterValues { !it.vehicleType.equals(VEHICLE_TYPE_COMPATIBLE, ignoreCase = true) }
                .map { (fallbackName, provider) -> provider.name.ifBlank { fallbackName } }
            if (!isCurrentProviderTrafficRequest(repo, subscriptionId, requestId)) return@launch
            // 各 provider 拉取彼此独立，串行会把多源订阅的刷新耗时叠成总和
            names.map { name -> async { repo.updateProvider(name) } }.awaitAll()
            if (!isCurrentProviderTrafficRequest(repo, subscriptionId, requestId)) return@launch
            loadProviderTrafficSnapshot(repo, subscriptionId, requestId)
        }
    }

    private fun setProviderTrafficLoading(repo: MihomoRepository, subscriptionId: String?, requestId: Long) {
        _uiState.update { state ->
            if (!isCurrentProviderTrafficRequest(repo, subscriptionId, requestId)) state else state.copy(
                isProviderTrafficLoading = true,
                providerTrafficLoadFailed = false,
            )
        }
    }

    private suspend fun loadProviderTrafficSnapshot(
        repo: MihomoRepository,
        subscriptionId: String?,
        requestId: Long,
    ) {
        val result = repo.getProviders()
        if (!isCurrentProviderTrafficRequest(repo, subscriptionId, requestId)) return
        result.onSuccess { providers ->
            _uiState.update { state ->
                if (!isCurrentProviderTrafficRequest(repo, subscriptionId, requestId)) state else state.copy(
                    providerTraffic = providerTrafficInfo(providers),
                    isProviderTrafficLoading = false,
                    providerTrafficLoadFailed = false,
                )
            }
            if (isCurrentProviderTrafficRequest(repo, subscriptionId, requestId)) {
                onLiveProviderInfo(subscriptionId, aggregateProviderInfo(providers))
            }
        }.onFailure {
            _uiState.update { state ->
                if (!isCurrentProviderTrafficRequest(repo, subscriptionId, requestId)) state else state.copy(
                    isProviderTrafficLoading = false,
                    providerTrafficLoadFailed = true,
                )
            }
        }
    }

    private fun isCurrentProviderTrafficRequest(
        repo: MihomoRepository,
        subscriptionId: String?,
        requestId: Long,
    ): Boolean = repository === repo &&
            repositorySubscriptionId == subscriptionId &&
            getActiveSubscriptionId() == subscriptionId &&
            providerTrafficRequestId == requestId

    private fun clearProviderTraffic() {
        providerTrafficJob?.cancel()
        providerTrafficRequestId++
        _uiState.update {
            it.copy(
                providerTraffic = persistentListOf(),
                isProviderTrafficLoading = false,
                providerTrafficLoadFailed = false,
            )
        }
    }

    /**
     * 多订阅源（yaml 含多个 proxy-provider）时聚合所有有 subscription-userinfo header
     * 的 provider：流量求和、过期时间取最近。单源场景退化为单值；全部无 userinfo 返回 null
     * 让 Repository 走 DB 回退（File 类型订阅或服务端不返回 header 时）。
     */
    private fun aggregateProviderInfo(providers: ProvidersResponse): SubscriptionInfo? {
        val valid = providers.providers.values.mapNotNull { info ->
            info.subscriptionInfo?.takeIf { it.Total > 0 }
        }
        if (valid.isEmpty()) return null
        if (valid.size == 1) return valid.first()
        return SubscriptionInfo(
            Upload = valid.sumOf { it.Upload },
            Download = valid.sumOf { it.Download },
            Total = valid.sumOf { it.Total },
            Expire = valid.filter { it.Expire > 0 }.minOfOrNull { it.Expire } ?: 0,
        )
    }

    private fun providerTrafficInfo(providers: ProvidersResponse): ImmutableList<ProviderTrafficInfo> {
        val nonCompatible = providers.providers.filterValues {
            !it.vehicleType.equals(VEHICLE_TYPE_COMPATIBLE, ignoreCase = true)
        }
        val sub = activeSubscription.value
        // 单 provider 场景且内核未读到其 subscriptionInfo 时，以主订阅 DB 流量兜底（模板订阅提取自该唯一 provider）
        val fallbackSubInfo = if (nonCompatible.size == 1 && sub != null && sub.total > 0) sub else null
        return nonCompatible
            .map { (fallbackName, provider) ->
                val info = provider.subscriptionInfo
                val hasTraffic = info != null || fallbackSubInfo != null
                val upload = info?.Upload ?: fallbackSubInfo?.upload ?: 0
                val download = info?.Download ?: fallbackSubInfo?.download ?: 0
                val total = info?.Total ?: fallbackSubInfo?.total ?: 0
                val expire = info?.Expire ?: fallbackSubInfo?.expire ?: 0
                ProviderTrafficInfo(
                    id = fallbackName,
                    name = provider.name.ifBlank { fallbackName },
                    nodeCount = provider.proxies.size,
                    updatedAt = provider.updatedAt,
                    hasTraffic = hasTraffic,
                    upload = upload,
                    download = download,
                    total = total,
                    expire = expire,
                )
            }
            .sortedBy { it.name.lowercase() }
            .toPersistentList()
    }

    /**
     * 当前活跃订阅的视图流量信息。Repository 已合并 mihomo runtime live data 到 active
     * Subscription，本函数只做 model 转换。
     *
     * `total<=0`（不限量套餐，或 header 根本没给 total）时配额语义不成立：这里返回 null，
     * UI 侧据此退回 "--"、不画用量水印。各卡片的处理都以本注释为准，别再各写一份。
     */
    private fun activeSubscriptionInfo(): SubscriptionInfo? {
        if (serviceController.status.value.standaloneTailscale) return null
        val sub = activeSubscription.value ?: return null
        if (sub.total <= 0) return null
        return SubscriptionInfo(
            Upload = sub.upload,
            Download = sub.download,
            Total = sub.total,
            Expire = sub.expire,
        )
    }

    private fun startTrafficCollection() {
        trafficJob?.cancel()
        trafficJob = viewModelScope.launch {
            repository?.trafficFlow()
                ?.collect { traffic ->
                    upHistory.addLast(traffic.up)
                    downHistory.addLast(traffic.down)
                    while (upHistory.size > TRAFFIC_HISTORY_CAPACITY) upHistory.removeFirst()
                    while (downHistory.size > TRAFFIC_HISTORY_CAPACITY) downHistory.removeFirst()
                    _speedState.value = SpeedSnapshot(
                        uploadSpeed = FormatUtils.formatSpeed(traffic.up),
                        downloadSpeed = FormatUtils.formatSpeed(traffic.down),
                        history = TrafficHistory(
                            up = upHistory.toPersistentList(),
                            down = downHistory.toPersistentList(),
                            seq = ++trafficSeq,
                        ),
                    )
                    if (!_uiState.value.isRunning) {
                        _uiState.value = _uiState.value.copy(isRunning = true)
                    }
                }
        }
    }

    /**
     * 订阅 `/connections` 并差分出各连接的瞬时速率。**只在速度卡详情打开期间调用**——每次 collect 新建一条 WS，
     * 而这条流每秒推全量连接列表，常驻订阅代价不小；UI 关闭详情即调 [stopConnectionRateTracking]。
     */
    fun startConnectionRateTracking() {
        val repo = repository ?: return
        if (connectionRateJob?.isActive == true) return
        prevConnectionBytes = emptyMap()
        prevConnectionAtMillis = 0L
        _topConnectionRates.value = null
        connectionRateJob = viewModelScope.launch {
            repo.connectionsFlow()
                .collect { response ->
                    if (repository !== repo) return@collect
                    updateConnectionRates(response.connections)
                }
        }
    }

    fun stopConnectionRateTracking() {
        connectionRateJob?.cancel()
        connectionRateJob = null
        prevConnectionBytes = emptyMap()
        prevConnectionAtMillis = 0L
        _topConnectionRates.value = null
    }

    private fun updateConnectionRates(connections: List<ConnectionInfo>) {
        val now = Clock.System.now().toEpochMilliseconds()
        val snapshot = connections.associate { it.id to longArrayOf(it.upload, it.download) }
        val elapsedMillis = now - prevConnectionAtMillis
        // 首轮只留基准：此时每条连接的累计量都还没有对照，全当成速率会把长连接的历史总量算成瞬时值
        if (prevConnectionAtMillis == 0L || elapsedMillis <= 0) {
            prevConnectionBytes = snapshot
            prevConnectionAtMillis = now
            return
        }

        val perSecond = elapsedMillis / 1000.0
        val rates = connections.mapNotNull { conn ->
            val prev = prevConnectionBytes[conn.id]
            // prev 缺失说明这条连接是上一轮之后新建的，其累计量就是这段间隔内传的
            val upDelta = (conn.upload - (prev?.get(0) ?: 0L)).coerceAtLeast(0L)
            val downDelta = (conn.download - (prev?.get(1) ?: 0L)).coerceAtLeast(0L)
            if (upDelta == 0L && downDelta == 0L) return@mapNotNull null
            ConnectionRate(
                id = conn.id,
                host = conn.metadata.host.ifEmpty {
                    "${conn.metadata.destinationIP}:${conn.metadata.destinationPort}"
                },
                // mihomo 的 chains 由内向外，首项即最终出站节点
                node = conn.chains.firstOrNull().orEmpty(),
                uploadRate = (upDelta / perSecond).toLong(),
                downloadRate = (downDelta / perSecond).toLong(),
            )
        }

        prevConnectionBytes = snapshot
        prevConnectionAtMillis = now
        _topConnectionRates.value = rates
            .sortedByDescending { it.uploadRate + it.downloadRate }
            .take(TOP_CONNECTION_COUNT)
            .toPersistentList()
    }

    /**
     * 轮询骨架：UI 不可见时挂在 [uiVisible] 上。这些循环由 viewModelScope 驱动，
     * 不感知生命周期，门控避免后台持续采样与请求本地 HTTP。
     */
    private fun pollWhileVisible(interval: Duration, block: suspend () -> Unit): Job =
        viewModelScope.launch {
            while (true) {
                uiVisible.first { it }
                block()
                delay(interval)
            }
        }

    fun setUiVisible(visible: Boolean) {
        uiVisible.value = visible
        if (visible) refreshTailscaleOnly()
    }

    /** 设置页切换「仅使用 Tailscale」不经过 service status，切回主页时补一次刷新。 */
    fun refreshTailscaleOnly() {
        val tailscaleOnly = serviceController.prefersStandaloneTailscale()
        _uiState.update { if (it.tailscaleOnly == tailscaleOnly) it else it.copy(tailscaleOnly = tailscaleOnly) }
    }

    private fun startUptimeCounter() {
        uptimeJob?.cancel()
        uptimeJob = pollWhileVisible(1000.milliseconds) {
            _uptimeState.value = (Clock.System.now().toEpochMilliseconds() - startTime) / 1000
        }
    }

    private fun startSystemInfoCollection() {
        systemInfoJob?.cancel()
        systemInfoJob = pollWhileVisible(2000.milliseconds) {
            val currentState = _uiState.value
            val standalone = currentState.standaloneTailscale || serviceController.prefersStandaloneTailscale()
            val tailscaleAddress = TailscaleRuntime.state.value.selfAddress
            val showTailscaleAddress = currentState.isRunning && standalone && tailscaleAddress.isNotBlank()
            val snapshot = withContext(Dispatchers.IO) {
                val networkInfo = systemInfo.getNetworkInfo()
                val cpu = systemInfo.getCpuUsage()
                val pss = systemInfo.getMemoryUsageBytes()
                SystemInfoSnapshot(
                    localIp = when {
                        showTailscaleAddress -> tailscaleAddress
                        standalone -> "--"
                        else -> networkInfo.localIp
                    },
                    interfaceName = networkInfo.interfaceName,
                    addressType = when {
                        showTailscaleAddress -> NetworkAddressType.Tailscale
                        standalone -> NetworkAddressType.Unknown
                        else -> networkInfo.addressType
                    },
                    cpuUsage = if (cpu >= 0) "${cpu.toInt()}%" else "--%",
                    memoryPss = if (pss >= 0) FormatUtils.formatBytes(pss) else "--",
                )
            }
            _systemInfoState.value = snapshot
        }
    }

    private fun startRuntimeConfigRefresh() {
        runtimeConfigJob?.cancel()
        runtimeConfigJob = pollWhileVisible(2000.milliseconds) { refreshRuntimeConfig() }
    }

    private suspend fun refreshRuntimeConfig() {
        repository?.getConfig()?.onSuccess { config ->
            val current = _uiState.value
            if (!current.isRunning || current.config == config) return@onSuccess
            _uiState.value = current.copy(
                mode = config.mode,
                tunStack = config.tun?.stack ?: "",
                ipv6 = config.ipv6,
                config = config,
            )
        }
    }

    private fun resetHotStates() {
        upHistory.clear()
        downHistory.clear()
        trafficSeq = 0
        _speedState.value = SpeedSnapshot()
        _systemInfoState.value = SystemInfoSnapshot()
        _uptimeState.value = -1L
    }

    fun startProxy() {
        val outcome = serviceController.applyExternalAction(ExternalProxyAction.Start)
        if (outcome is ExternalProxyOutcome.NeedVpnPermission) {
            serviceController.requestVpnPermission(outcome.subscriptionId)
        }
    }

    fun stopProxy() {
        if (serviceController.status.value.state != ProxyState.Running || _uiState.value.isRestarting) return
        serviceController.stop()
    }

    fun restartProxy() {
        if (serviceController.status.value.state != ProxyState.Running || _uiState.value.isRestarting) return
        if (serviceController.restart()) {
            _uiState.update { it.copy(isRestarting = true) }
        }
    }

    /**
     * active 订阅变更后调用（切换或删除）：把运行中的代理切到新 active 订阅。
     * 删除路径必须等 DB 与文件落定后才调，见 `SubscriptionViewModel.removeSubscription`。
     * 重启时机的决策（权威状态、过渡态挂起）收在 [ProxyServiceController.restartWhenReady]。
     */
    fun onActiveSubscriptionChanged() {
        if (serviceController.status.value.standaloneTailscale && serviceController.prefersStandaloneTailscale()) return
        // 没有可用会话时直接停止，避免把删除订阅变成启动错误。
        if (!serviceController.hasStartableSession()) {
            val state = serviceController.status.value.state
            if (state == ProxyState.Running || state == ProxyState.Starting) serviceController.stop()
            return
        }
        serviceController.restartWhenReady()
    }

    /**
     * 停止态展示的 mode：`/configs` 只在 Running 时有值，停了就回退 override 里「下次启动生效」
     * 的那个。override 未显式设置时生效值来自订阅 yaml、app 侧不可见，仍是 "--"。
     */
    private fun persistedMode(): String = overrideStore.load().mode?.takeIf { it.isNotBlank() } ?: "--"

    /**
     * 停止态也可切：写 override 与运行态无关，重启交给 [ProxyServiceController.restartWhenReady]
     * 判定（Stopped/Error 下什么都不做，下次启动自然读到新值），别退回 `restart()`——
     * 那会把用户没打算启动的代理拉起来。
     */
    fun switchMode(mode: String) {
        if (serviceController.status.value.standaloneTailscale) return
        val current = overrideStore.load()
        overrideStore.save(current.copy(mode = mode))
        _uiState.value = _uiState.value.copy(mode = mode)
        serviceController.restartWhenReady()
    }

    fun switchTunStack(stack: String) {
        overrideStore.update { current ->
            current.copy(tun = (current.tun ?: TunOverride()).copy(stack = stack))
        }
        _uiState.update { it.copy(tunStack = stack) }
        serviceController.restartWhenReady()
    }

    fun reloadConfig() {
        serviceController.restart()
    }

    fun testLatency() {
        val repo = repository ?: return
        if (hidesLatency()) return
        startLatencyTest(repo)
    }

    private fun hidesLatency(): Boolean =
        _uiState.value.standaloneTailscale || serviceController.prefersStandaloneTailscale()

    private fun startLatencyTest(repo: MihomoRepository, initialConfig: MihomoConfig? = null, automatic: Boolean = false) {
        if (latencyJob?.isActive == true) return
        _uiState.update { it.copy(isTestingLatency = true) }

        latencyJob = viewModelScope.launch {
            try {
                val config = initialConfig ?: repo.getConfig().getOrElse {
                    if (it is CancellationException) throw it
                    return@launch
                }
                if (repository !== repo) return@launch
                val proxyPort = config.mixedPort.takeIf { it in 1..65535 }
                    ?: config.port.takeIf { it in 1..65535 }
                _uiState.update { it.copy(latencyViaRules = proxyPort != null) }
                coroutineScope {
                    for (probe in LatencyProbe.entries) launch {
                        if (automatic && proxyPort != null) {
                            repo.awaitStartupEgress(Url(probe.url).host).onFailure {
                                if (it is CancellationException) throw it
                            }
                        }
                        val delay = measureLatency(repo, proxyPort, probe)
                        if (repository === repo) {
                            _uiState.update {
                                when (probe) {
                                    LatencyProbe.Xiaomi -> it.copy(latencyXiaomi = delay)
                                    LatencyProbe.Cloudflare -> it.copy(latencyCloudflare = delay)
                                    LatencyProbe.Google -> it.copy(latencyGoogle = delay)
                                }
                            }
                        }
                    }
                }
            } finally {
                if (repository === repo) _uiState.update { it.copy(isTestingLatency = false) }
            }
        }
    }

    private suspend fun measureLatency(
        repo: MihomoRepository,
        proxyPort: Int?,
        probe: LatencyProbe,
    ): Int {
        if (proxyPort != null) return latencyTester.measure(proxyPort, probe.url, LATENCY_TIMEOUT_MILLIS)

        // 无 HTTP 代理入口时回退到 GLOBAL，整轮结果一并标注未经规则。
        return repo.getProxyDelay("GLOBAL", probe.url, LATENCY_TIMEOUT_MILLIS.toInt()).getOrElse {
            if (it is CancellationException) throw it
            return DelayResult.FAILED
        }.delay
    }

    /**
     * 仅 cancel 自身订阅的流；不 close repository（owner 是 connectionManager）。
     * 当 repository StateFlow 切回 null 时由收集回调调用。
     */
    private fun disconnectStreams() {
        initialLoadJob?.cancel()
        clearProviderTraffic()
        repositorySubscriptionId = null
        trafficJob?.cancel()
        systemInfoJob?.cancel()
        runtimeConfigJob?.cancel()
        uptimeJob?.cancel()
        // 旧 client 已被 close，差分基准随之失效
        stopConnectionRateTracking()
        // mihomo 断开时清掉 live provider，订阅页立即回退到 DB 数据
        onLiveProviderInfo(null, null)
    }

    companion object {
        /** 折线图窗口点数；mihomo `/traffic` 为 1Hz 推送，即约 1 分钟历史 */
        const val TRAFFIC_HISTORY_CAPACITY = 60

        private const val LATENCY_TIMEOUT_MILLIS = 5000L

        /** 速度卡详情展示的连接条数 */
        private const val TOP_CONNECTION_COUNT = 5
    }
}
