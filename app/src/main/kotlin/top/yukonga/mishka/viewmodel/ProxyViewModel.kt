package top.yukonga.mishka.viewmodel

import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.collections.immutable.toPersistentMap
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import top.yukonga.mishka.data.database.SelectionDao
import top.yukonga.mishka.data.database.SelectionEntity
import top.yukonga.mishka.domain.model.DelayResult
import top.yukonga.mishka.domain.model.ProxyNode
import top.yukonga.mishka.domain.repository.MihomoRepository
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.mishka.util.describe

@Immutable
data class ProxyGroupUi(
    val name: String = "",
    val type: String = "",
    val now: String = "",
    val all: ImmutableList<String> = persistentListOf(),
    val delays: ImmutableMap<String, Int> = persistentMapOf(),
    val nodeTypes: ImmutableMap<String, String> = persistentMapOf(),
    val icon: String = "",
    val fixed: String = "",
    val testUrl: String = "",
    val expectedStatus: String = "",
) {
    /** 对应 mihomo 的 `outboundgroup.SelectAble`；LoadBalance / Relay 不实现，PUT 返回 400 */
    val isSelectable: Boolean
        get() = isSelector ||
                type.equals("URLTest", ignoreCase = true) ||
                type.equals("Fallback", ignoreCase = true)

    /** 选中写 now；其余可选组写 fixed（now 仍是自动择优结果） */
    val isSelector: Boolean get() = type.equals("Selector", ignoreCase = true)

    val isFixed: Boolean get() = fixed.isNotEmpty()
}

@Immutable
data class ProxyUiState(
    val groups: ImmutableList<ProxyGroupUi> = persistentListOf(),
    val testingGroups: ImmutableSet<String> = persistentSetOf(),
    val testingNodes: ImmutableSet<String> = persistentSetOf(),
    val error: String = "",
    // mihomo 出站模式，小写；取不到配置时为空串
    val mode: String = "",
)

class ProxyViewModel(
    private val selectionDao: SelectionDao? = null,
    private val getActiveUuid: () -> String? = { null },
    private val storage: PlatformStorage? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ProxyUiState())
    val uiState: StateFlow<ProxyUiState> = _uiState.asStateFlow()

    // 节点排序状态：sortKeyIndex * 2 + (if reverse 1 else 0)
    // 0/1=默认 升/降，2/3=名称 升/降，4/5=延迟 升/降
    private val _sortOption = MutableStateFlow(loadInitialSortOption())
    val sortOption: StateFlow<Int> = _sortOption.asStateFlow()

    // 节点每行 1 个铺满宽度，关闭时每行 2 个
    private val _singleColumn = MutableStateFlow(loadInitialSingleColumn())
    val singleColumn: StateFlow<Boolean> = _singleColumn.asStateFlow()

    private val _showGroupIcons = MutableStateFlow(
        storage?.getString(StorageKeys.PROXY_GROUP_SHOW_ICONS, "true") != "false"
    )
    val showGroupIcons: StateFlow<Boolean> = _showGroupIcons.asStateFlow()

    private var repository: MihomoRepository? = null

    // mihomo 重启切 client 时取消旧的 loadProxies 协程，防止其 HTTP 响应已读完但 UI 写回
    // 晚于新 client 的写入，把刚切走的旧订阅代理组覆盖回来
    private var loadJob: Job? = null
    private var proxyRefreshId = 0L

    private var delayScope: CoroutineScope? = null
    private val groupTestJobs = mutableMapOf<String, Job>()

    private data class ProviderProbe(val name: String, val testUrl: String, val expectedStatus: String)
    private var providerProbes: Map<String, ProviderProbe> = emptyMap()

    fun updateSortOption(option: Int) {
        _sortOption.value = option
        storage?.putString(StorageKeys.PROXY_NODE_SORT_OPTION, option.toString())
    }

    private fun loadInitialSortOption(): Int =
        storage?.getString(StorageKeys.PROXY_NODE_SORT_OPTION, "0")?.toIntOrNull() ?: 0

    fun updateSingleColumn(enabled: Boolean) {
        _singleColumn.value = enabled
        storage?.putString(StorageKeys.PROXY_NODE_SINGLE_COLUMN, if (enabled) "true" else "false")
    }

    private fun loadInitialSingleColumn(): Boolean =
        storage?.getString(StorageKeys.PROXY_NODE_SINGLE_COLUMN, "false") == "true"

    fun updateShowGroupIcons(enabled: Boolean) {
        _showGroupIcons.value = enabled
        storage?.putString(StorageKeys.PROXY_GROUP_SHOW_ICONS, enabled.toString())
    }

    fun setRepository(repo: MihomoRepository?) {
        if (repository === repo) return
        loadJob?.cancel()
        proxyRefreshId++
        repository = repo
        groupTestJobs.clear()
        delayScope?.cancel()
        delayScope = repo?.let {
            CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext[Job]))
        }
        providerProbes = emptyMap()
        if (repo != null) {
            // 旧连接上的测速已无意义，标记留着就是永久转圈的 spinner
            _uiState.value = _uiState.value.copy(
                testingGroups = persistentSetOf(),
                testingNodes = persistentSetOf(),
            )
            loadProxies()
        } else {
            _uiState.value = ProxyUiState()
        }
    }

    fun loadProxies() {
        val repo = repository ?: return
        _uiState.value = _uiState.value.copy(error = "")

        loadJob?.cancel()
        val requestId = ++proxyRefreshId
        loadJob = viewModelScope.launch {
            fetchAndApplyProxies(repo, reportError = true, requestId = requestId)
        }
    }

    /** 仅在存在自动选择组（URLTest / Fallback）且无活跃请求时静默同步最新出口与延迟。 */
    fun refreshAutoGroups() {
        val repo = repository ?: return
        if (_uiState.value.testingGroups.isNotEmpty()) return
        if (_uiState.value.groups.none { !it.isSelector && it.isSelectable }) return
        refreshProxiesIfIdle(repo)
    }

    private fun refreshProxiesIfIdle(repo: MihomoRepository) {
        if (loadJob?.isActive == true) return
        val requestId = ++proxyRefreshId
        loadJob = viewModelScope.launch {
            fetchAndApplyProxies(repo, reportError = false, requestId = requestId)
        }
    }

    private suspend fun fetchAndApplyProxies(
        repo: MihomoRepository,
        reportError: Boolean,
        requestId: Long,
    ) = coroutineScope {
        // 四个请求彼此无依赖，串行会把切 Tab 的刷新延迟叠成四个 RTT
        val groupsDeferred = async { repo.getGroups() }
        val proxiesDeferred = async { repo.getProxies() }
        val providersDeferred = async { repo.getProviders() }
        val configDeferred = async { repo.getConfig() }
        val groupsResult = groupsDeferred.await()
        val proxiesResult = proxiesDeferred.await()
        val providersResult = providersDeferred.await()
        val mode = configDeferred.await().getOrNull()?.mode?.lowercase().orEmpty()
        ensureActive()
        if (repository !== repo || requestId != proxyRefreshId) return@coroutineScope

        groupsResult.onSuccess { groupsResponse ->
            // /proxies 只含 runtime 节点（proxies: 段 + 代理组），proxy-provider 节点
            // 的类型与延迟 history 要从 /providers/proxies 合并（runtime 优先补缺）
            val runtimeProxies = proxiesResult.getOrNull()?.proxies ?: emptyMap()
            val allProxies = runtimeProxies.toMutableMap()
            val providerOf = mutableMapOf<String, ProviderProbe>()
            providersResult.getOrNull()?.providers?.forEach { (providerName, provider) ->
                val probe = ProviderProbe(providerName, provider.testUrl, provider.expectedStatus)
                provider.proxies.forEach { node ->
                    if (allProxies.putIfAbsent(node.name, node) == null) {
                        providerOf[node.name] = probe
                    }
                }
            }
            if (repository !== repo || requestId != proxyRefreshId) return@onSuccess
            providerProbes = providerOf

            val globalGroup = groupsResponse.proxies.firstOrNull { it.name == GLOBAL_GROUP }
            val orderMap = globalGroup?.all?.withIndex()?.associate { it.value to it.index } ?: emptyMap()

            // 过滤 hidden 策略组；GLOBAL 同样遵循 hidden，但在全局模式下作为唯一生效出口强制保留
            val orderedGroups = groupsResponse.proxies
                .filter { it.name != GLOBAL_GROUP && !it.hidden }
                .sortedBy { orderMap[it.name] ?: Int.MAX_VALUE }
            val arrangedGroups = when {
                globalGroup == null || (globalGroup.hidden && mode != MODE_GLOBAL) -> orderedGroups
                mode == MODE_GLOBAL -> listOf(globalGroup) + orderedGroups
                else -> orderedGroups + globalGroup
            }

            val groups = arrangedGroups
                .map { node ->
                    val delays = mutableMapOf<String, Int>()
                    val nodeTypes = mutableMapOf<String, String>()
                    node.all.forEach { proxyName ->
                        val proxy = allProxies[proxyName]
                        val resolved = resolveDelay(proxyName, node.testUrl, allProxies)
                        if (resolved != null) delays[proxyName] = resolved
                        if (proxy != null && proxy.type.isNotEmpty()) {
                            nodeTypes[proxyName] = proxy.type
                        }
                    }
                    ProxyGroupUi(
                        name = node.name,
                        type = node.type,
                        now = node.now,
                        all = node.all.toPersistentList(),
                        delays = delays.toPersistentMap(),
                        nodeTypes = nodeTypes.toPersistentMap(),
                        icon = node.icon,
                        fixed = node.fixed,
                        testUrl = node.testUrl,
                        expectedStatus = node.expectedStatus,
                    )
                }
                .toPersistentList()
            if (repository === repo && requestId == proxyRefreshId) {
                _uiState.value = _uiState.value.copy(groups = groups, mode = mode)
            }
        }.onFailure {
            if (it is CancellationException) throw it
            if (reportError && repository === repo && requestId == proxyRefreshId) {
                // 只存原因，前缀文案由渲染方本地化；describe 兜住 Ktor 无参异常的 null message
                Log.w(TAG, "loadProxies failed", it)
                _uiState.value = _uiState.value.copy(error = it.describe())
            }
        }
    }

    fun selectProxy(group: String, proxy: String) {
        val repo = repository ?: return
        val target = groupOf(group) ?: return
        // 不可选组 PUT 必定 400，提前挡下省一个 RTT
        if (!target.isSelectable) return
        viewModelScope.launch {
            repo.selectProxy(group, proxy).onSuccess {
                if (repository !== repo) return@onSuccess
                _uiState.value = _uiState.value.copy(
                    groups = _uiState.value.groups
                        .map {
                            when {
                                it.name != group -> it
                                // 非 Selector 组的选中即固定，两个字段同步写
                                it.isSelector -> it.copy(now = proxy)
                                else -> it.copy(now = proxy, fixed = proxy)
                            }
                        }
                        .toPersistentList()
                )
                saveSelection(group, proxy)
            }
        }
    }

    /** 解除固定时清除保存的选择，否则下次启动会重新固定。 */
    fun unfixProxy(group: String) {
        val repo = repository ?: return
        viewModelScope.launch {
            repo.unfixProxy(group).onSuccess {
                // 校验先于 DB 写：clearSelection 按当前 uuid 定位，repo 切走后会误删新订阅
                if (repository !== repo) return@launch
                clearSelection(group)
                // now 由 mihomo 重新择优，本地推算不出
                loadProxies()
            }
        }
    }

    fun testGroupDelay(group: String) {
        val repo = repository ?: return
        val scope = delayScope ?: return
        if (group in _uiState.value.testingGroups || groupOf(group)?.all.isNullOrEmpty()) return
        _uiState.value = _uiState.value.copy(
            testingGroups = (_uiState.value.testingGroups + group).toPersistentSet(),
        )

        var job: Job? = null
        job = scope.launch {
            val pollJob = launch {
                while (isActive) {
                    delay(GROUP_TEST_POLL_INTERVAL_MS)
                    if (repository !== repo) break
                    refreshProxiesIfIdle(repo)
                }
            }
            try {
                repo.healthCheckGroup(group).getOrThrow()
                pollJob.cancel()
                if (repository === repo) loadProxies()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Group health check failed", e)
            } finally {
                pollJob.cancel()
                if (groupTestJobs[group] === job) {
                    groupTestJobs.remove(group)
                    if (repository === repo) {
                        _uiState.value = _uiState.value.copy(
                            testingGroups = (_uiState.value.testingGroups - group).toPersistentSet(),
                        )
                    }
                }
            }
        }
        if (group in _uiState.value.testingGroups) groupTestJobs[group] = job
    }

    fun cancelGroupDelayTest(group: String) {
        if (groupTestJobs[group] == null) return
        groupTestJobs[group]?.cancel()
        _uiState.value = _uiState.value.copy(
            testingGroups = (_uiState.value.testingGroups - group).toPersistentSet(),
        )
    }

    fun testNodeDelay(groupName: String, nodeName: String) {
        val repo = repository ?: return
        val scope = delayScope ?: return
        if (nodeName in _uiState.value.testingNodes) return
        val group = groupOf(groupName) ?: return
        val provider = providerProbes[nodeName]
        val configuredProvider = provider?.takeIf { it.testUrl.isNotEmpty() }
        val testUrl = configuredProvider?.testUrl ?: group.testUrl.ifEmpty { DEFAULT_TEST_URL }
        val expectedStatus = configuredProvider?.expectedStatus ?: group.expectedStatus
        _uiState.value = _uiState.value.copy(
            testingNodes = (_uiState.value.testingNodes + nodeName).toPersistentSet(),
        )

        scope.launch {
            try {
                val result = if (provider != null) {
                    repo.getProviderProxyDelay(provider.name, nodeName, testUrl, expectedStatus = expectedStatus)
                } else {
                    repo.getProxyDelay(nodeName, testUrl, expectedStatus = expectedStatus)
                }
                if (repository !== repo) return@launch
                val error = result.exceptionOrNull()
                if (error is CancellationException) throw error
                val delayValue = result.getOrNull()?.delay?.takeUnless { it == 0 } ?: DelayResult.FAILED

                // 单节点就地更新延迟，不全量重拉配置
                val updatedGroups = _uiState.value.groups.map { group ->
                    if (nodeName in group.all) {
                        val newDelays = group.delays.toMutableMap()
                        newDelays[nodeName] = delayValue
                        group.copy(delays = newDelays.toPersistentMap())
                    } else {
                        group
                    }
                }.toPersistentList()

                _uiState.value = _uiState.value.copy(groups = updatedGroups)
            } finally {
                if (repository === repo) {
                    _uiState.value = _uiState.value.copy(
                        testingNodes = (_uiState.value.testingNodes - nodeName).toPersistentSet(),
                    )
                }
            }
        }
    }

    private suspend fun saveSelection(group: String, proxy: String) {
        val uuid = getActiveUuid() ?: return
        val dao = selectionDao ?: return
        dao.insert(SelectionEntity(uuid = uuid, proxy = group, selected = proxy))
    }

    private fun groupOf(name: String): ProxyGroupUi? =
        _uiState.value.groups.firstOrNull { it.name == name }

    private suspend fun clearSelection(group: String) {
        val uuid = getActiveUuid() ?: return
        val dao = selectionDao ?: return
        dao.remove(uuid = uuid, proxy = group)
    }

    companion object {
        const val GLOBAL_GROUP = "GLOBAL"
        const val MODE_GLOBAL = "global"
        const val MODE_DIRECT = "direct"
        private const val DEFAULT_TEST_URL = "https://www.gstatic.com/generate_204"
        private const val GROUP_TEST_POLL_INTERVAL_MS = 1_000L
        private const val TAG = "ProxyViewModel"
    }

    private fun resolveDelay(name: String, groupTestUrl: String, allProxies: Map<String, ProxyNode>): Int? =
        resolveProxyDelay(name, groupTestUrl, allProxies) { providerProbes[it]?.testUrl }
}

/** 子组沿 now 取当前出口；叶子尚无记录时回退到子组自身测速历史，步数上限防配置环。 */
internal fun resolveProxyDelay(
    name: String,
    groupTestUrl: String,
    allProxies: Map<String, ProxyNode>,
    providerTestUrlOf: (String) -> String? = { null },
): Int? {
    fun readOwnDelay(proxy: ProxyNode, nodeName: String, testUrl: String): Int? {
        val delay = proxy.extra[testUrl]?.history?.lastOrNull()?.delay
            ?: providerTestUrlOf(nodeName)?.let { proxy.extra[it] }?.history?.lastOrNull()?.delay
            ?: proxy.history.lastOrNull()?.delay
            ?: return null
        return if (delay > 0) delay else DelayResult.FAILED
    }

    var current = name
    var testUrl = groupTestUrl
    var remaining = allProxies.size + 1
    while (remaining-- > 0) {
        val proxy = allProxies[current] ?: return null
        if (proxy.now.isNotEmpty()) {
            testUrl = proxy.testUrl.ifEmpty { testUrl }
            current = proxy.now
            continue
        }
        val leafDelay = readOwnDelay(proxy, current, testUrl)
        if (leafDelay != null) return leafDelay
        break
    }
    val origin = allProxies[name] ?: return null
    return if (origin.now.isNotEmpty()) readOwnDelay(origin, name, groupTestUrl) else null
}
