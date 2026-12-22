package top.yukonga.mishka.appfunctions

import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import androidx.appfunctions.AppFunctionElementNotFoundException
import androidx.appfunctions.AppFunctionInvalidArgumentException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import top.yukonga.mishka.data.api.MihomoConnectionManager
import top.yukonga.mishka.data.database.SelectionDao
import top.yukonga.mishka.data.database.SelectionEntity
import top.yukonga.mishka.data.repository.OverrideJsonStore
import top.yukonga.mishka.platform.AppListProvider
import top.yukonga.mishka.platform.ExternalProxyAction
import top.yukonga.mishka.platform.ExternalProxyOutcome
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProxyServiceController
import top.yukonga.mishka.platform.ProxyState
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.mishka.viewmodel.AppProxyMode
import top.yukonga.mishka.viewmodel.AppProxyViewModel
import top.yukonga.mishka.viewmodel.ProxyViewModel
import top.yukonga.mishka.viewmodel.resolveProxyDelay

/** 代理启停、路由模式、分应用代理与节点组测速的 AppFunctions 实现。 */
internal class ProxyAppFunctionHandler(
    private val selfPackageName: String,
    private val storage: PlatformStorage,
    private val serviceController: ProxyServiceController,
    private val appListProvider: AppListProvider,
    private val overrideStore: OverrideJsonStore,
    private val connectionManager: MihomoConnectionManager,
    private val selectionDao: SelectionDao,
    private val appProxyViewModel: AppProxyViewModel,
    private val proxyViewModel: ProxyViewModel,
    private val createVpnPermissionIntent: (String) -> PendingIntent,
    private val createMainActivityIntent: () -> PendingIntent,
) {
    suspend fun getProxyStatus(): ProxyStatus = withContext(Dispatchers.IO) {
        buildProxyStatus()
    }

    suspend fun startProxy(): ProxyActionResult = withContext(Dispatchers.IO) {
        val outcome = try {
            serviceController.applyExternalAction(ExternalProxyAction.Start)
        } catch (_: ForegroundServiceStartNotAllowedException) {
            return@withContext ProxyActionResult(
                state = "launch_required",
                message = "Background foreground service start is restricted; open Mishka to start the proxy.",
                authorizationIntent = createMainActivityIntent(),
            )
        }
        when (outcome) {
            ExternalProxyOutcome.AlreadyRunning ->
                ProxyActionResult("running", "Proxy service is already running.", null)

            ExternalProxyOutcome.Started,
            ExternalProxyOutcome.Restarted ->
                ProxyActionResult("starting", "Proxy service start requested.", null)

            ExternalProxyOutcome.Busy -> ProxyActionResult(
                state = serviceController.status.value.state.name.lowercase(),
                message = "Proxy service is currently transitioning state.",
                authorizationIntent = null,
            )

            ExternalProxyOutcome.StartRejected -> throw AppFunctionElementNotFoundException(
                "No subscription profile is available. Import or select a subscription first.",
            )

            is ExternalProxyOutcome.NeedVpnPermission -> ProxyActionResult(
                state = "permission_required",
                message = "VPN permission is required before starting Mishka.",
                authorizationIntent = createVpnPermissionIntent(outcome.subscriptionId),
            )

            ExternalProxyOutcome.NotRunning,
            ExternalProxyOutcome.Stopped ->
                ProxyActionResult("stopped", "Proxy service is stopped.", null)
        }
    }

    suspend fun stopProxy(): ProxyActionResult = withContext(Dispatchers.IO) {
        when (serviceController.applyExternalAction(ExternalProxyAction.Stop)) {
            ExternalProxyOutcome.NotRunning ->
                ProxyActionResult("stopped", "Proxy service is already stopped.", null)

            ExternalProxyOutcome.Busy -> ProxyActionResult(
                state = serviceController.status.value.state.name.lowercase(),
                message = "Proxy service is currently transitioning state.",
                authorizationIntent = null,
            )

            else -> ProxyActionResult("stopping", "Proxy service stop requested.", null)
        }
    }

    suspend fun setRoutingMode(mode: String): ProxyStatus = withContext(Dispatchers.IO) {
        val normalized = mode.trim().lowercase()
        if (normalized !in VALID_ROUTING_MODES) {
            throw AppFunctionInvalidArgumentException(
                "Invalid routing mode '$mode'. Expected one of: rule, global, direct.",
            )
        }
        overrideStore.update { it.copy(mode = normalized) }
        storage.putString(StorageKeys.WIFI_POLICY_RUNTIME_MODE, "")
        serviceController.restartWhenReady()
        buildProxyStatus(overrideMode = normalized)
    }

    suspend fun getAppProxyConfig(): AppProxyConfig = withContext(Dispatchers.IO) {
        AppProxyConfig(
            mode = readAppProxyMode().toWireValue(),
            selectedPackages = storage.getStringSet(StorageKeys.APP_PROXY_PACKAGES, emptySet()).sorted(),
            restartedProxy = false,
        )
    }

    suspend fun listProxyableApps(
        includeSystemApps: Boolean,
        query: String?,
    ): List<ProxyableApp> = withContext(Dispatchers.IO) {
        val selected = storage.getStringSet(StorageKeys.APP_PROXY_PACKAGES, emptySet())
        val filter = query?.trim().orEmpty()
        appListProvider.getInstalledApps()
            .asSequence()
            .filter { it.packageName != selfPackageName }
            .filter { includeSystemApps || !it.isSystemApp }
            .filter {
                filter.isEmpty() ||
                    it.appName.contains(filter, ignoreCase = true) ||
                    it.packageName.contains(filter, ignoreCase = true)
            }
            .map {
                ProxyableApp(
                    packageName = it.packageName,
                    appName = it.appName,
                    isSystemApp = it.isSystemApp,
                    category = it.category,
                    isSelected = it.packageName in selected,
                )
            }
            .toList()
    }

    suspend fun setAppProxyConfig(
        mode: String,
        packages: List<String>,
        updateAction: String?,
    ): AppProxyConfig = withContext(Dispatchers.IO) {
        val targetMode = parseAppProxyMode(mode)
        val action = updateAction?.trim()?.lowercase()?.ifEmpty { "replace" } ?: "replace"
        if (action !in VALID_UPDATE_ACTIONS) {
            throw AppFunctionInvalidArgumentException(
                "Invalid updateAction '$updateAction'. Expected one of: replace, add, remove.",
            )
        }

        val previousMode = readAppProxyMode()
        val previousPackages = storage.getStringSet(StorageKeys.APP_PROXY_PACKAGES, emptySet())
        val requested = packages.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.toSet()

        val nextPackages = when (action) {
            "remove" -> previousPackages - requested
            else -> {
                val installed = appListProvider.getInstalledApps()
                    .asSequence()
                    .map { it.packageName }
                    .filter { it != selfPackageName }
                    .toSet()
                val valid = requested.filterTo(linkedSetOf()) { it in installed }
                if (action == "add") previousPackages + valid else valid
            }
        }

        val changed = targetMode != previousMode || nextPackages != previousPackages
        if (changed) {
            storage.putString(StorageKeys.APP_PROXY_MODE, targetMode.name)
            storage.putStringSet(StorageKeys.APP_PROXY_PACKAGES, nextPackages)
            appProxyViewModel.syncExternalConfig(targetMode, nextPackages)
        }
        val wasActive = serviceController.status.value.state in ACTIVE_STATES
        if (changed && wasActive) {
            serviceController.restartWhenReady()
        }
        AppProxyConfig(targetMode.toWireValue(), nextPackages.sorted(), changed && wasActive)
    }

    suspend fun listProxyGroups(): List<ProxyGroupSummary> = withContext(Dispatchers.IO) {
        val repo = connectionManager.requireRunning()
        val proxiesDeferred = async { repo.getProxies() }
        val groupsDeferred = async { repo.getGroups() }
        val providersDeferred = async { repo.getProviders() }

        val allProxies = proxiesDeferred.await().getOrElse { e ->
            throw AppFunctionElementNotFoundException("Failed to fetch proxies from running core: ${e.message}")
        }.proxies
        val groups = groupsDeferred.await().getOrElse { e ->
            throw AppFunctionElementNotFoundException("Failed to fetch proxy groups from running core: ${e.message}")
        }.proxies
        val providerTestUrls = providersDeferred.await().getOrNull()?.providers
            ?.values
            ?.flatMap { provider -> provider.proxies.map { it.name to provider.testUrl } }
            ?.toMap()
            .orEmpty()

        groups
            .filter { !it.hidden && it.name != "GLOBAL" }
            .map { group ->
                ProxyGroupSummary(
                    name = group.name,
                    type = group.type,
                    currentNode = group.now,
                    fixedNode = group.fixed,
                    currentDelayMs = resolveProxyDelay(group.now, group.testUrl, allProxies) { providerTestUrls[it] } ?: -1,
                    selectable = isSelectableGroupType(group.type),
                    nodes = group.all,
                )
            }
    }

    suspend fun selectProxyNode(groupName: String, nodeName: String?): ProxyGroupSummary = withContext(Dispatchers.IO) {
        val group = groupName.trim()
        val node = nodeName?.trim().orEmpty()
        if (group.isEmpty()) {
            throw AppFunctionInvalidArgumentException("groupName must be non-empty.")
        }
        val repo = connectionManager.requireRunning()
        val targetGroup = repo.getGroups().getOrNull()?.proxies?.firstOrNull { it.name == group }
            ?: throw AppFunctionElementNotFoundException("Proxy group '$group' was not found.")
        if (!isSelectableGroupType(targetGroup.type)) {
            throw AppFunctionInvalidArgumentException(
                "Proxy group '$group' has type '${targetGroup.type}' and cannot be manually selected.",
            )
        }

        val activeUuid = storage.getString(StorageKeys.ACTIVE_PROFILE_UUID, "").takeIf(String::isNotBlank)
        if (node.isEmpty()) {
            if (targetGroup.type.equals("Selector", ignoreCase = true)) {
                throw AppFunctionInvalidArgumentException(
                    "Proxy group '$group' is a manual Selector and cannot be unfixed; specify a nodeName.",
                )
            }
            repo.unfixProxy(group).getOrElse { e ->
                throw AppFunctionInvalidArgumentException("Failed to unfix '$group': ${e.message}")
            }
            if (activeUuid != null) {
                selectionDao.remove(activeUuid, group)
            }
        } else {
            if (node !in targetGroup.all) {
                throw AppFunctionElementNotFoundException("Node '$node' is not a member of proxy group '$group'.")
            }
            repo.selectProxy(group, node).getOrElse { e ->
                throw AppFunctionInvalidArgumentException("Failed to select '$node' in '$group': ${e.message}")
            }
            if (activeUuid != null) {
                selectionDao.insert(SelectionEntity(activeUuid, group, node))
            }
        }
        proxyViewModel.loadProxies()

        val allProxies = repo.getProxies().getOrNull()?.proxies.orEmpty()
        val updated = repo.getGroups().getOrNull()?.proxies?.firstOrNull { it.name == group } ?: targetGroup
        val effectiveNode = if (node.isEmpty()) updated.now else node
        ProxyGroupSummary(
            name = updated.name,
            type = updated.type,
            currentNode = effectiveNode,
            fixedNode = if (node.isEmpty()) "" else updated.fixed,
            currentDelayMs = resolveProxyDelay(effectiveNode, updated.testUrl, allProxies) ?: -1,
            selectable = true,
            nodes = updated.all,
        )
    }

    suspend fun testProxyGroupLatency(groupName: String): GroupLatencyResult = withContext(Dispatchers.IO) {
        val group = groupName.trim()
        if (group.isEmpty()) {
            throw AppFunctionInvalidArgumentException("groupName must be non-empty.")
        }
        val repo = connectionManager.requireRunning()
        val existing = repo.getGroups().getOrNull()?.proxies?.firstOrNull { it.name == group }
            ?: throw AppFunctionElementNotFoundException("Proxy group '$group' was not found.")

        repo.healthCheckGroup(group).getOrElse { e ->
            throw AppFunctionInvalidArgumentException("Latency test failed for '$group': ${e.message}")
        }
        proxyViewModel.loadProxies()

        val allProxies = repo.getProxies().getOrNull()?.proxies.orEmpty()
        val updated = repo.getGroups().getOrNull()?.proxies?.firstOrNull { it.name == group } ?: existing
        val providerTestUrls = repo.getProviders().getOrNull()?.providers
            ?.values
            ?.flatMap { provider -> provider.proxies.map { it.name to provider.testUrl } }
            ?.toMap()
            .orEmpty()
        val currentDelay = resolveProxyDelay(updated.now, updated.testUrl, allProxies) { providerTestUrls[it] } ?: -1
        val reachable = updated.all.count {
            (resolveProxyDelay(it, updated.testUrl, allProxies) { n -> providerTestUrls[n] } ?: -1) > 0
        }
        GroupLatencyResult(updated.name, updated.now, currentDelay, updated.all.size, reachable)
    }

    private suspend fun buildProxyStatus(overrideMode: String? = null): ProxyStatus {
        val effectiveMode = overrideMode
            ?: storage.getString(StorageKeys.WIFI_POLICY_RUNTIME_MODE, "").takeIf(String::isNotBlank)
            ?: overrideStore.load().mode?.takeIf(String::isNotBlank)
            ?: connectionManager.repository.value?.getConfig()?.getOrNull()?.mode.orEmpty()
        return ProxyStatus(
            state = serviceController.status.value.state.name.lowercase(),
            routingMode = effectiveMode,
            activeProfileName = storage.getString(StorageKeys.ACTIVE_PROFILE_NAME, ""),
            vpnPermissionGranted = serviceController.hasVpnPermission(),
        )
    }

    private fun isSelectableGroupType(type: String): Boolean =
        type.equals("Selector", ignoreCase = true) ||
            type.equals("URLTest", ignoreCase = true) ||
            type.equals("Fallback", ignoreCase = true)

    private fun readAppProxyMode(): AppProxyMode =
        runCatching { AppProxyMode.valueOf(storage.getString(StorageKeys.APP_PROXY_MODE, "AllowAll")) }
            .getOrDefault(AppProxyMode.AllowAll)

    private fun parseAppProxyMode(raw: String): AppProxyMode = when (raw.trim().lowercase()) {
        "allow_all", "allowall" -> AppProxyMode.AllowAll
        "allow_selected", "allowselected" -> AppProxyMode.AllowSelected
        "deny_selected", "denyselected" -> AppProxyMode.DenySelected
        else -> throw AppFunctionInvalidArgumentException(
            "Invalid per-app proxy mode '$raw'. Expected one of: allow_all, allow_selected, deny_selected.",
        )
    }

    private fun AppProxyMode.toWireValue(): String = when (this) {
        AppProxyMode.AllowAll -> "allow_all"
        AppProxyMode.AllowSelected -> "allow_selected"
        AppProxyMode.DenySelected -> "deny_selected"
    }

    private companion object {
        val VALID_ROUTING_MODES = setOf("rule", "global", "direct")
        val VALID_UPDATE_ACTIONS = setOf("replace", "add", "remove")
        val ACTIVE_STATES = setOf(ProxyState.Running, ProxyState.Starting)
    }
}
