package top.yukonga.mishka.appfunctions

import androidx.appfunctions.AppFunctionAppUnknownException
import androidx.appfunctions.AppFunctionElementNotFoundException
import androidx.appfunctions.AppFunctionInvalidArgumentException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import top.yukonga.mishka.data.api.MihomoConnectionManager
import top.yukonga.mishka.domain.repository.MihomoRepository
import top.yukonga.mishka.viewmodel.LogViewModel
import top.yukonga.mishka.viewmodel.ProxyViewModel

/** 运行期连接、DNS、规则、提供者与日志诊断的 AppFunctions 实现。 */
internal class DiagnosticsAppFunctionHandler(
    private val connectionManager: MihomoConnectionManager,
    private val proxyViewModel: ProxyViewModel,
    private val logViewModel: LogViewModel,
) {
    suspend fun listActiveConnections(query: String?, limit: Int): ConnectionsSummary = withContext(Dispatchers.IO) {
        val repo = connectionManager.requireRunning()
        val resp = repo.getConnections().getOrElse { e ->
            throw AppFunctionAppUnknownException("Failed to fetch active connections: ${e.message}")
        }
        val filter = query?.trim().orEmpty()
        val boundedLimit = limit.coerceIn(1, MAX_CONNECTIONS_LIMIT)
        val matched = resp.connections
            .asSequence()
            .filter { conn ->
                filter.isEmpty() ||
                    conn.metadata.host.contains(filter, ignoreCase = true) ||
                    conn.metadata.sniffHost.contains(filter, ignoreCase = true) ||
                    conn.metadata.destinationIP.contains(filter, ignoreCase = true) ||
                    conn.metadata.process.contains(filter, ignoreCase = true) ||
                    conn.metadata.processPath.contains(filter, ignoreCase = true) ||
                    conn.rule.contains(filter, ignoreCase = true) ||
                    conn.rulePayload.contains(filter, ignoreCase = true) ||
                    conn.chains.any { it.contains(filter, ignoreCase = true) }
            }
            .sortedByDescending { it.upload + it.download }
            .toList()

        ConnectionsSummary(
            downloadTotalBytes = resp.downloadTotal,
            uploadTotalBytes = resp.uploadTotal,
            totalCount = matched.size,
            connections = matched.take(boundedLimit).map { conn ->
                ActiveConnectionItem(
                    id = conn.id,
                    host = conn.metadata.host.ifEmpty { conn.metadata.sniffHost },
                    destinationIp = conn.metadata.destinationIP,
                    destinationPort = conn.metadata.destinationPort,
                    network = conn.metadata.network,
                    process = conn.metadata.process.ifEmpty { conn.metadata.processPath },
                    rule = conn.rule,
                    rulePayload = conn.rulePayload,
                    chains = conn.chains,
                    uploadBytes = conn.upload,
                    downloadBytes = conn.download,
                )
            },
        )
    }

    suspend fun closeConnections(connectionId: String?): ProxyActionResult = withContext(Dispatchers.IO) {
        val repo = connectionManager.requireRunning()
        val id = connectionId?.trim().orEmpty()
        if (id.isEmpty()) {
            repo.closeAllConnections().getOrElse { e ->
                throw AppFunctionAppUnknownException("Failed to close all connections: ${e.message}")
            }
            ProxyActionResult("closed_all", "Closed all active connections.", null)
        } else {
            repo.closeConnection(id).getOrElse { e ->
                throw AppFunctionElementNotFoundException("Failed to close connection '$id': ${e.message}")
            }
            ProxyActionResult("closed", "Closed connection '$id'.", null)
        }
    }

    suspend fun queryDns(domain: String, recordType: String?): DnsQuerySummary = withContext(Dispatchers.IO) {
        val cleanDomain = domain.trim()
        if (cleanDomain.isEmpty()) {
            throw AppFunctionInvalidArgumentException("domain must be non-empty.")
        }
        val type = recordType?.trim()?.uppercase()?.ifEmpty { "A" } ?: "A"
        if (type !in VALID_DNS_RECORD_TYPES) {
            throw AppFunctionInvalidArgumentException(
                "Unsupported recordType '$type'. Expected one of: ${VALID_DNS_RECORD_TYPES.joinToString(", ")}.",
            )
        }
        val repo = connectionManager.requireRunning()
        val resp = repo.queryDns(cleanDomain, type).getOrElse { e ->
            throw AppFunctionAppUnknownException("DNS query failed for '$cleanDomain': ${e.message}")
        }
        DnsQuerySummary(
            domain = cleanDomain,
            recordType = type,
            status = resp.Status,
            answers = resp.Answer.map { DnsAnswerItem(it.name, it.type, it.TTL, it.data) },
        )
    }

    suspend fun listRules(query: String?, limit: Int): RulesSummary = withContext(Dispatchers.IO) {
        val repo = connectionManager.requireRunning()
        val resp = repo.getRules().getOrElse { e ->
            throw AppFunctionAppUnknownException("Failed to fetch routing rules: ${e.message}")
        }
        val filter = query?.trim().orEmpty()
        val boundedLimit = limit.coerceIn(1, MAX_RULES_LIMIT)
        val matched = resp.rules.filter {
            filter.isEmpty() ||
                it.type.contains(filter, ignoreCase = true) ||
                it.payload.contains(filter, ignoreCase = true) ||
                it.proxy.contains(filter, ignoreCase = true)
        }
        RulesSummary(
            totalCount = matched.size,
            rules = matched.take(boundedLimit).map { RuleSummaryItem(it.index, it.type, it.payload, it.proxy, it.size) },
        )
    }

    suspend fun updateProviders(providerName: String?, kind: String?): ProxyActionResult = withContext(Dispatchers.IO) {
        val normalizedKind = kind?.trim()?.lowercase()?.ifEmpty { "all" } ?: "all"
        if (normalizedKind !in VALID_PROVIDER_KINDS) {
            throw AppFunctionInvalidArgumentException("Invalid kind '$kind'. Expected one of: all, proxy, rule.")
        }
        val targetName = providerName?.trim().orEmpty()
        val repo = connectionManager.requireRunning()
        val updated = mutableListOf<String>()
        val failed = mutableListOf<String>()

        if (normalizedKind == "all" || normalizedKind == "proxy") {
            val httpProviders = repo.getProviders().getOrNull()?.providers.orEmpty()
                .filterValues { it.vehicleType.equals("HTTP", ignoreCase = true) }
            selectNames(httpProviders.keys, targetName).forEach { name ->
                repo.updateProvider(name)
                    .onSuccess { updated += "proxy:$name" }
                    .onFailure { failed += "proxy:$name (${it.message})" }
            }
        }
        if (normalizedKind == "all" || normalizedKind == "rule") {
            val httpRuleProviders = repo.getRuleProviders().getOrNull()?.providers.orEmpty()
                .filterValues { it.vehicleType.equals("HTTP", ignoreCase = true) }
            selectNames(httpRuleProviders.keys, targetName).forEach { name ->
                repo.updateRuleProvider(name)
                    .onSuccess { updated += "rule:$name" }
                    .onFailure { failed += "rule:$name (${it.message})" }
            }
        }

        if (targetName.isNotEmpty() && updated.isEmpty() && failed.isEmpty()) {
            throw AppFunctionElementNotFoundException("Updatable HTTP provider '$targetName' was not found.")
        }
        if (updated.isNotEmpty()) {
            proxyViewModel.loadProxies()
        }
        val summary = buildString {
            append("Updated ${updated.size} provider(s)")
            if (failed.isNotEmpty()) append("; ${failed.size} failed: ${failed.joinToString(", ")}")
        }
        ProxyActionResult(if (failed.isEmpty()) "updated" else "partial", summary, null)
    }

    suspend fun getRecentLogs(level: String?, sampleMs: Int, limit: Int): LogsSummary = withContext(Dispatchers.IO) {
        val repo = connectionManager.requireRunning()
        val effectiveLevel = level?.trim()?.lowercase()?.ifEmpty { "info" } ?: "info"
        if (effectiveLevel !in VALID_LOG_LEVELS) {
            throw AppFunctionInvalidArgumentException(
                "Invalid log level '$level'. Expected one of: debug, info, warning, error.",
            )
        }
        val configuredLevel = repo.getConfig().getOrNull()?.logLevel?.trim()?.lowercase()
        if (configuredLevel == "silent") {
            return@withContext LogsSummary("silent", "disabled", emptyList())
        }
        val boundedLimit = limit.coerceIn(1, MAX_LOGS_LIMIT)
        val buffered = logViewModel.logs.value
            .filter { matchesMinLogLevel(it.message.type, effectiveLevel) }
            .takeLast(boundedLimit)
        if (buffered.isNotEmpty()) {
            return@withContext LogsSummary(
                level = effectiveLevel,
                source = "buffer",
                entries = buffered.map { LogEntryItem(it.message.type, it.message.payload) },
            )
        }

        val collected = mutableListOf<LogEntryItem>()
        withTimeoutOrNull(sampleMs.coerceIn(MIN_LOG_SAMPLE_MS, MAX_LOG_SAMPLE_MS).toLong()) {
            repo.logsFlow(effectiveLevel).take(boundedLimit).collect { msg ->
                collected += LogEntryItem(msg.type, msg.payload)
            }
        }
        LogsSummary(effectiveLevel, "live_sample", collected)
    }

    private fun selectNames(available: Set<String>, target: String): List<String> =
        if (target.isEmpty()) available.toList() else listOfNotNull(available.firstOrNull { it == target })

    private fun matchesMinLogLevel(entryLevel: String, minLevel: String): Boolean {
        val actual = LOG_LEVEL_ORDER[entryLevel.lowercase()] ?: 1
        val min = LOG_LEVEL_ORDER[minLevel.lowercase()] ?: 1
        return actual >= min
    }

    private companion object {
        val VALID_DNS_RECORD_TYPES = setOf("A", "AAAA", "CNAME", "TXT", "MX", "HTTPS", "NS", "PTR", "SRV")
        val VALID_PROVIDER_KINDS = setOf("all", "proxy", "rule")
        val VALID_LOG_LEVELS = setOf("debug", "info", "warning", "error")
        val LOG_LEVEL_ORDER = mapOf("debug" to 0, "info" to 1, "warning" to 2, "warn" to 2, "error" to 3)
        const val MAX_CONNECTIONS_LIMIT = 100
        const val MAX_RULES_LIMIT = 200
        const val MAX_LOGS_LIMIT = 100
        const val MIN_LOG_SAMPLE_MS = 300
        const val MAX_LOG_SAMPLE_MS = 5000
    }
}
