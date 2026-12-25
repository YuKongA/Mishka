package top.yukonga.mishka.appfunctions

import android.app.PendingIntent
import android.content.Intent
import androidx.annotation.RequiresApi
import androidx.appfunctions.AppFunctionDeclaration
import androidx.appfunctions.AppFunctionDisabledException
import androidx.appfunctions.AppFunctionElementNotFoundException
import androidx.appfunctions.AppFunctionService
import androidx.appfunctions.AppFunctionServiceEntryPoint
import org.koin.android.ext.android.inject
import top.yukonga.mishka.MainActivity
import top.yukonga.mishka.data.api.MihomoConnectionManager
import top.yukonga.mishka.data.database.ImportedDao
import top.yukonga.mishka.data.database.SelectionDao
import top.yukonga.mishka.data.repository.OverrideJsonStore
import top.yukonga.mishka.data.repository.ProfileProcessor
import top.yukonga.mishka.domain.repository.MihomoRepository
import top.yukonga.mishka.domain.repository.SubscriptionRepository
import top.yukonga.mishka.platform.AppFunctionsController
import top.yukonga.mishka.platform.AppListProvider
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.ProxyServiceController
import top.yukonga.mishka.service.VpnPermissionActivity
import top.yukonga.mishka.viewmodel.AppProxyViewModel
import top.yukonga.mishka.viewmodel.LogViewModel
import top.yukonga.mishka.viewmodel.ProxyViewModel
import top.yukonga.mishka.viewmodel.TailscaleSettingsViewModel

/**
 * Android AppFunctions 薄门面：只负责声明 KSP 扫描所需的函数签名与 KDoc，
 * 具体业务委托给按领域拆分的 Handler。
 */
@RequiresApi(36)
@AppFunctionServiceEntryPoint(
    serviceName = "MishkaAppFunctionService",
    appFunctionXmlFileName = "mishka_app_function_service",
)
abstract class BaseMishkaAppFunctionService : AppFunctionService() {

    private val storage: PlatformStorage by inject()
    private val serviceController: ProxyServiceController by inject()
    private val appListProvider: AppListProvider by inject()
    private val overrideStore: OverrideJsonStore by inject()
    private val connectionManager: MihomoConnectionManager by inject()
    private val importedDao: ImportedDao by inject()
    private val selectionDao: SelectionDao by inject()
    private val subscriptionRepository: SubscriptionRepository by inject()
    private val profileProcessor: ProfileProcessor by inject()
    private val appProxyViewModel: AppProxyViewModel by inject()
    private val proxyViewModel: ProxyViewModel by inject()
    private val logViewModel: LogViewModel by inject()
    private val tailscaleViewModel: TailscaleSettingsViewModel by inject()

    private val proxyHandler by lazy {
        ProxyAppFunctionHandler(
            selfPackageName = packageName,
            storage = storage,
            serviceController = serviceController,
            appListProvider = appListProvider,
            overrideStore = overrideStore,
            connectionManager = connectionManager,
            selectionDao = selectionDao,
            appProxyViewModel = appProxyViewModel,
            proxyViewModel = proxyViewModel,
            createVpnPermissionIntent = ::createVpnPermissionIntent,
            createMainActivityIntent = ::createMainActivityIntent,
        )
    }

    private val subscriptionHandler by lazy {
        SubscriptionAppFunctionHandler(
            storage = storage,
            importedDao = importedDao,
            subscriptionRepository = subscriptionRepository,
            profileProcessor = profileProcessor,
            serviceController = serviceController,
        )
    }

    private val diagnosticsHandler by lazy {
        DiagnosticsAppFunctionHandler(
            connectionManager = connectionManager,
            proxyViewModel = proxyViewModel,
            logViewModel = logViewModel,
        )
    }

    private val tailscaleHandler by lazy {
        TailscaleAppFunctionHandler(
            storage = storage,
            serviceController = serviceController,
            tailscaleViewModel = tailscaleViewModel,
            createVpnPermissionIntent = ::createVpnPermissionIntent,
            createMainActivityIntent = ::createMainActivityIntent,
        )
    }

    // === Proxy Control ===

    /**
     * Retrieves the current VPN proxy state, effective routing mode, active profile name, and VPN permission status.
     *
     * @return Current [ProxyStatus] snapshot.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun getProxyStatus(): ProxyStatus = requireEnabled { proxyHandler.getProxyStatus() }

    /**
     * Starts the VPN proxy service using the active subscription profile.
     *
     * If VPN permission is not granted, returns `permission_required` with an authorization intent.
     *
     * @return [ProxyActionResult] describing whether startup succeeded or requires user interaction.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun startProxy(): ProxyActionResult = requireEnabled { proxyHandler.startProxy() }

    /**
     * Stops the VPN proxy service if it is running.
     *
     * @return [ProxyActionResult] confirming the stop request.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun stopProxy(): ProxyActionResult = requireEnabled { proxyHandler.stopProxy() }

    /**
     * Sets the proxy routing mode and restarts the VPN session if it is running.
     *
     * @param mode Target routing mode: `rule`, `global`, or `direct`.
     * @return Updated [ProxyStatus] after applying the routing mode.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun setRoutingMode(mode: String): ProxyStatus = requireEnabled { proxyHandler.setRoutingMode(mode) }

    // === Per-App Proxy ===

    /**
     * Retrieves the current per-app VPN proxy mode and selected package names.
     *
     * @return Current [AppProxyConfig].
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun getAppProxyConfig(): AppProxyConfig = requireEnabled { proxyHandler.getAppProxyConfig() }

    /**
     * Lists installed applications eligible for per-app VPN proxy routing along with their category and selection state.
     *
     * @param includeSystemApps Whether to include preinstalled system apps. Defaults to false.
     * @param query Optional case-insensitive substring matching app name or package name. Null or empty returns all matching apps.
     * @return List of [ProxyableApp] items sorted alphabetically by app name.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun listProxyableApps(
        includeSystemApps: Boolean = false,
        query: String? = null,
    ): List<ProxyableApp> = requireEnabled { proxyHandler.listProxyableApps(includeSystemApps, query) }

    /**
     * Updates the per-app VPN proxy mode and package selection, restarting an active VPN session if the configuration changed.
     *
     * @param mode Per-app routing mode: `allow_all`, `allow_selected`, or `deny_selected`.
     * @param packages Package names to apply according to [updateAction]. Uninstalled packages and Mishka itself are ignored on add or replace.
     * @param updateAction How to apply [packages]: `replace` (default when null or empty), `add`, or `remove`.
     * @return Updated [AppProxyConfig] reflecting the persisted selection.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun setAppProxyConfig(
        mode: String,
        packages: List<String> = emptyList(),
        updateAction: String? = null,
    ): AppProxyConfig = requireEnabled { proxyHandler.setAppProxyConfig(mode, packages, updateAction) }

    // === Proxy Groups & Latency ===

    /**
     * Lists visible proxy groups, their active outbound node, current delay, and candidate nodes from the running mihomo core.
     *
     * @return List of [ProxyGroupSummary] items.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun listProxyGroups(): List<ProxyGroupSummary> = requireEnabled { proxyHandler.listProxyGroups() }

    /**
     * Selects an outbound node in the specified proxy group, or unfixes a pinned URLTest/Fallback group back to automatic selection.
     *
     * @param groupName Exact name of the target proxy group.
     * @param nodeName Exact name of the candidate node within [groupName], or null/empty to unfix a URLTest or Fallback group back to automatic selection.
     * @return Updated [ProxyGroupSummary] for the modified group.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun selectProxyNode(
        groupName: String,
        nodeName: String? = null,
    ): ProxyGroupSummary = requireEnabled { proxyHandler.selectProxyNode(groupName, nodeName) }

    /**
     * Runs a latency health check for the specified proxy group and returns the updated active node and reachability summary.
     *
     * @param groupName Exact name of the proxy group to test.
     * @return [GroupLatencyResult] summarizing delays after the check completes.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun testProxyGroupLatency(groupName: String): GroupLatencyResult =
        requireEnabled { proxyHandler.testProxyGroupLatency(groupName) }

    // === Subscriptions ===

    /**
     * Lists all imported subscription profiles along with active status, traffic usage, quota, and expiration metadata.
     *
     * Secret keys (such as age decryption keys) are never returned in plaintext.
     *
     * @return List of [SubscriptionSummary] items.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun listSubscriptions(): List<SubscriptionSummary> =
        requireEnabled { subscriptionHandler.listSubscriptions() }

    /**
     * Switches the active subscription profile by UUID or exact name, restarting the VPN session if it is running.
     *
     * @param subscriptionIdOrName Exact subscription UUID or case-insensitive display name.
     * @return [ProxyActionResult] describing the active profile switch.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun switchSubscription(subscriptionIdOrName: String): ProxyActionResult =
        requireEnabled { subscriptionHandler.switchSubscription(subscriptionIdOrName) }

    /**
     * Refreshes one or all URL subscription profiles from their remote sources and restarts the proxy if the active profile changed.
     *
     * @param subscriptionIdOrName Optional subscription UUID or name. Pass null or empty to update the active subscription, or `all` to update every URL subscription.
     * @return [SubscriptionUpdateResult] with counts, updated names, and any errors.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun updateSubscription(subscriptionIdOrName: String? = null): SubscriptionUpdateResult =
        requireEnabled { subscriptionHandler.updateSubscription(subscriptionIdOrName) }

    /**
     * Imports a new URL subscription or edits an existing subscription's metadata and re-validates it.
     *
     * Leave [subscriptionIdOrName] null to import a new subscription from [url]; pass an existing UUID or name to edit it
     * (omitted/null string fields and `updateIntervalMinutes = -1` preserve current values).
     *
     * @param subscriptionIdOrName Existing subscription UUID or display name to edit, or null/empty to import a new URL subscription.
     * @param url HTTP or HTTPS subscription URL (required when importing; optional when editing).
     * @param name Optional display name (when importing with null/empty, auto-named from response or host).
     * @param updateIntervalMinutes Auto-update interval in minutes (`0` disables, `>= 15` enables; `-1` keeps current value when editing).
     * @param userAgent Optional custom HTTP User-Agent header.
     * @param ageSecretKey Optional age decryption secret key for encrypted subscriptions.
     * @return Created or updated [SubscriptionSummary].
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun saveSubscription(
        subscriptionIdOrName: String? = null,
        url: String? = null,
        name: String? = null,
        updateIntervalMinutes: Long = -1L,
        userAgent: String? = null,
        ageSecretKey: String? = null,
    ): SubscriptionSummary = requireEnabled {
        subscriptionHandler.saveSubscription(
            subscriptionIdOrName, url, name, updateIntervalMinutes, userAgent, ageSecretKey,
        )
    }

    /**
     * Permanently deletes a subscription profile and its stored selections.
     *
     * Destructive operation: call only when the user explicitly requests deletion.
     *
     * @param subscriptionIdOrName Exact subscription UUID or case-insensitive display name.
     * @return [ProxyActionResult] confirming deletion and any proxy state change.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun deleteSubscription(subscriptionIdOrName: String): ProxyActionResult =
        requireEnabled { subscriptionHandler.deleteSubscription(subscriptionIdOrName) }

    // === Connections, Rules, Providers, DNS & Logs ===

    /**
     * Lists active network connections in the running mihomo core, optionally filtered by host, IP, process, rule, or chain.
     *
     * @param query Optional case-insensitive substring filter across host, destination IP, process, rule, and proxy chain.
     * @param limit Maximum number of connections to return (1 to 100, defaults to 30).
     * @return [ConnectionsSummary] sorted by total connection traffic descending.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun listActiveConnections(
        query: String? = null,
        limit: Int = 30,
    ): ConnectionsSummary = requireEnabled { diagnosticsHandler.listActiveConnections(query, limit) }

    /**
     * Closes either a single active connection by ID or all active connections inside the running mihomo core.
     *
     * @param connectionId Optional connection ID from [listActiveConnections]. Null or empty closes all connections.
     * @return [ProxyActionResult] confirming the operation.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun closeConnections(connectionId: String? = null): ProxyActionResult =
        requireEnabled { diagnosticsHandler.closeConnections(connectionId) }

    /**
     * Queries mihomo's internal DNS resolver for a domain name and record type.
     *
     * @param domain Domain name to resolve (for example `example.com`).
     * @param recordType Optional DNS record type: `A` (default), `AAAA`, `CNAME`, `TXT`, `MX`, `HTTPS`, `NS`, `PTR`, or `SRV`.
     * @return [DnsQuerySummary] containing the DNS status and answer records.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun queryDns(
        domain: String,
        recordType: String? = null,
    ): DnsQuerySummary = requireEnabled { diagnosticsHandler.queryDns(domain, recordType) }

    /**
     * Lists routing rules currently loaded in the running mihomo core, optionally filtered by keyword.
     *
     * @param query Optional case-insensitive substring matching rule type, payload, or target proxy group.
     * @param limit Maximum number of rules to return (1 to 200, defaults to 50).
     * @return [RulesSummary] with total match count and bounded rule list.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun listRules(
        query: String? = null,
        limit: Int = 50,
    ): RulesSummary = requireEnabled { diagnosticsHandler.listRules(query, limit) }

    /**
     * Updates proxy providers and/or rule providers inside the running mihomo core.
     *
     * @param providerName Optional exact provider name. Null or empty updates all HTTP providers of the chosen [kind].
     * @param kind Optional provider category: `all` (default), `proxy`, or `rule`.
     * @return [ProxyActionResult] summarizing updated providers.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun updateProviders(
        providerName: String? = null,
        kind: String? = null,
    ): ProxyActionResult = requireEnabled { diagnosticsHandler.updateProviders(providerName, kind) }

    /**
     * Collects recent mihomo core log entries from the in-memory log buffer or a brief live stream sample.
     *
     * When Mishka's log viewer screen is not open, this samples live incoming log events for up to [sampleMs] milliseconds;
     * an empty list means no new log events occurred during the sampling window (mihomo does not retain historical logs on disk).
     *
     * @param level Optional log level: `debug`, `info` (default), `warning`, or `error`.
     * @param sampleMs Maximum live sampling window in milliseconds when buffer is empty (300 to 5000, defaults to 1500).
     * @param limit Maximum number of log entries to return (1 to 100, defaults to 50).
     * @return [LogsSummary] containing recent log entries.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun getRecentLogs(
        level: String? = null,
        sampleMs: Int = 1500,
        limit: Int = 50,
    ): LogsSummary = requireEnabled { diagnosticsHandler.getRecentLogs(level, sampleMs, limit) }

    // === Tailscale Mesh ===

    /**
     * Retrieves the current managed Tailscale status, local tailnet IP, exit node state, and non-sensitive routing settings.
     *
     * Credentials (auth keys), control server URLs, and login URLs are never returned.
     *
     * @return Current [TailscaleStatusSummary].
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun getTailscaleStatus(): TailscaleStatusSummary =
        requireEnabled { tailscaleHandler.getTailscaleStatus() }

    /**
     * Lists peers currently visible in the connected tailnet, optionally filtered by keyword or online state.
     *
     * Requires the Tailscale master switch in Mishka General settings to be enabled and Tailscale to be connected.
     *
     * @param query Optional case-insensitive substring matching device name, tailnet IP, MagicDNS name, OS, or ID.
     * @param onlineOnly When true, returns only devices currently marked online. Defaults to false.
     * @return List of [TailscaleDeviceItem] peers.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun listTailscaleDevices(
        query: String? = null,
        onlineOnly: Boolean = false,
    ): List<TailscaleDeviceItem> = requireEnabled { tailscaleHandler.listTailscaleDevices(query, onlineOnly) }

    /**
     * Probes reachability and TSMP latency to a connected tailnet device by exact name, IP address, MagicDNS name, or ID.
     *
     * Call [listTailscaleDevices] first to obtain exact device names or tailnet IPs.
     *
     * @param deviceNameOrAddress Exact device ID, tailnet IP, MagicDNS name, or unambiguous device name.
     * @return [TailscaleProbeResult] with reachability and latency in milliseconds.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun probeTailscaleDevice(deviceNameOrAddress: String): TailscaleProbeResult =
        requireEnabled { tailscaleHandler.probeTailscaleDevice(deviceNameOrAddress) }

    /**
     * Connects or disconnects Mishka's managed Tailscale session and optionally updates "Tailscale only" standalone mode.
     *
     * Requires the Tailscale master switch to already be enabled in Mishka General settings. Never modifies saved identity or control server settings.
     *
     * @param enabled True to connect Tailscale, false to disconnect it (stopping a standalone session or reloading a coexisting subscription).
     * @param standaloneOnly Optional override for "Tailscale only" mode; pass null to keep the current setting.
     * @return [ProxyActionResult] describing the resulting VPN transition or required authorization.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun setTailscaleEnabled(
        enabled: Boolean,
        standaloneOnly: Boolean? = null,
    ): ProxyActionResult = requireEnabled { tailscaleHandler.setTailscaleEnabled(enabled, standaloneOnly) }

    /**
     * Updates non-sensitive Tailscale routing settings (exit node, LAN access, accept-routes, and home subnet CIDRs).
     *
     * Omitted/null parameters preserve current values. Pass an empty string for [exitNode] to clear the exit node, or an empty list for [routes] to clear configured home subnets.
     * Does not expose or modify auth keys, control server URLs, or saved identity.
     *
     * @param exitNode Optional exit node name, tailnet IP, `auto:any`, or empty string to disable; null keeps current value.
     * @param exitNodeAllowLan Optional flag allowing local LAN access when an exit node is active; null keeps current value.
     * @param acceptRoutes Optional flag enabling acceptance of advertised tailnet subnet routes; null keeps current value.
     * @param routes Optional list of home subnet CIDRs (for example `192.168.1.0/24`); empty list clears all, null keeps current value.
     * @return Updated [TailscaleRoutingConfig] reflecting persisted values and whether the active VPN session was reloaded.
     */
    @AppFunctionDeclaration(isDescribedByKDoc = true, isEnabled = false)
    suspend fun setTailscaleRouting(
        exitNode: String? = null,
        exitNodeAllowLan: Boolean? = null,
        acceptRoutes: Boolean? = null,
        routes: List<String>? = null,
    ): TailscaleRoutingConfig = requireEnabled {
        tailscaleHandler.setTailscaleRouting(exitNode, exitNodeAllowLan, acceptRoutes, routes)
    }

    // 纵深防御：即使系统索引同步存在异步窗口或被外部强制启用，关闭开关后仍立即拒绝所有调用。
    private inline fun <T> requireEnabled(block: () -> T): T {
        if (!AppFunctionsController.isEnabled(storage)) {
            throw AppFunctionDisabledException("AppFunctions is disabled in Mishka settings.")
        }
        return block()
    }

    private fun createVpnPermissionIntent(subscriptionId: String): PendingIntent {
        val intent = VpnPermissionActivity.createIntent(this, subscriptionId)
        return PendingIntent.getActivity(
            this,
            REQUEST_CODE_VPN_PERMISSION,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun createMainActivityIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            this,
            REQUEST_CODE_OPEN_APP,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private companion object {
        const val REQUEST_CODE_VPN_PERMISSION = 4001
        const val REQUEST_CODE_OPEN_APP = 4002
    }
}

internal fun MihomoConnectionManager.requireRunning(): MihomoRepository =
    repository.value
        ?: throw AppFunctionElementNotFoundException("Mishka proxy core is not running. Call startProxy first.")
