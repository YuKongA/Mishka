package top.yukonga.mishka.appfunctions

import android.app.PendingIntent
import androidx.appfunctions.AppFunctionSerializable

/** Snapshot of the VPN proxy service state and routing configuration. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class ProxyStatus(
    /** Current proxy service state: running, starting, stopping, stopped, or error. */
    val state: String,
    /** Effective routing mode: rule, global, direct, or empty when unset while stopped. */
    val routingMode: String,
    /** Display name of the active subscription profile, or empty if none is active. */
    val activeProfileName: String,
    /** Whether Android VPN permission is currently granted to Mishka. */
    val vpnPermissionGranted: Boolean,
)

/** Outcome of a proxy, subscription, provider, or connection action. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class ProxyActionResult(
    /** Machine-readable outcome status such as running, stopped, updated, deleted, ok, or permission_required. */
    val state: String,
    /** Plain-language summary of the action result. */
    val message: String,
    /** Optional PendingIntent to authorize VPN permission or open Mishka when user interaction is required. */
    val authorizationIntent: PendingIntent?,
)

/** Installed application eligible for per-app VPN proxy routing. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class ProxyableApp(
    /** Android package name of the application. */
    val packageName: String,
    /** User-visible label of the application. */
    val appName: String,
    /** Whether the application is a preinstalled system app. */
    val isSystemApp: Boolean,
    /** Android application category: game, audio, video, image, social, news, maps, productivity, accessibility, or undefined. */
    val category: String,
    /** Whether this package is currently in the per-app proxy selection list. */
    val isSelected: Boolean,
)

/** Per-app VPN proxy mode and selected package list. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class AppProxyConfig(
    /** Per-app routing mode: allow_all, allow_selected, or deny_selected. */
    val mode: String,
    /** Sorted list of selected package names. */
    val selectedPackages: List<String>,
    /** Whether a running VPN session was scheduled to restart to apply this configuration. */
    val restartedProxy: Boolean,
)

/** Summary of a visible proxy group in the running mihomo core. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class ProxyGroupSummary(
    /** Proxy group name. */
    val name: String,
    /** Proxy group type, such as Selector, URLTest, or Fallback. */
    val type: String,
    /** Currently active outbound node name. */
    val currentNode: String,
    /** Pinned node name for URLTest or Fallback groups, or empty if unpinned. */
    val fixedNode: String,
    /** Last recorded latency of the current node in milliseconds, or -1 if untested or failed. */
    val currentDelayMs: Int,
    /** Whether member nodes in this group can be selected. */
    val selectable: Boolean,
    /** Member node names in this group. */
    val nodes: List<String>,
)

/** Latency test summary for a proxy group. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class GroupLatencyResult(
    /** Name of the tested proxy group. */
    val groupName: String,
    /** Active node name after the latency test completed. */
    val currentNode: String,
    /** Delay of the active node in milliseconds, or -1 if failed or timed out. */
    val currentDelayMs: Int,
    /** Total number of member nodes in the group. */
    val testedCount: Int,
    /** Number of member nodes that returned a positive latency. */
    val reachableCount: Int,
)

/** Summary of an imported subscription profile, including traffic and expiration metadata. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class SubscriptionSummary(
    /** Stable subscription UUID. */
    val id: String,
    /** Display name of the subscription profile. */
    val name: String,
    /** Profile source type: url, file, or external. */
    val type: String,
    /** Whether this subscription is currently selected as active. */
    val isActive: Boolean,
    /** Subscription download URL for URL profiles, or empty for local file profiles. */
    val url: String,
    /** Custom HTTP User-Agent configured for this subscription, or empty when using default. */
    val userAgent: String,
    /** Whether an age decryption secret key is configured (the key itself is never returned). */
    val hasAgeSecretKey: Boolean,
    /** Auto-update interval in minutes, or 0 when auto-update is disabled. */
    val updateIntervalMinutes: Long,
    /** Uploaded bytes reported by the subscription provider, or 0 if unavailable. */
    val uploadBytes: Long,
    /** Downloaded bytes reported by the subscription provider, or 0 if unavailable. */
    val downloadBytes: Long,
    /** Total traffic quota in bytes, or 0 if unavailable. */
    val totalBytes: Long,
    /** Subscription expiration Unix timestamp in seconds, or 0 if unavailable or non-expiring. */
    val expireTimestampSec: Long,
    /** Last update timestamp in epoch milliseconds. */
    val updatedAtMillis: Long,
)

/** Outcome of updating one or all URL subscription profiles. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class SubscriptionUpdateResult(
    /** Number of subscriptions updated successfully. */
    val updatedCount: Int,
    /** Number of subscriptions that failed to update. */
    val failedCount: Int,
    /** Display names of updated subscriptions. */
    val updatedNames: List<String>,
    /** Error summaries for any failed subscriptions. */
    val errors: List<String>,
    /** Whether an active proxy session was scheduled to restart after the update. */
    val restartedProxy: Boolean,
)

/** Summary of a single active network connection inside the running mihomo core. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class ActiveConnectionItem(
    /** Unique connection identifier used for closing a specific connection. */
    val id: String,
    /** Destination hostname or sniffed host, or empty if direct IP. */
    val host: String,
    /** Destination IP address. */
    val destinationIp: String,
    /** Destination port string. */
    val destinationPort: String,
    /** Transport protocol such as tcp or udp. */
    val network: String,
    /** Originating process or Android package name when available. */
    val process: String,
    /** Matched routing rule type such as DOMAIN-SUFFIX, GEOIP, or MATCH. */
    val rule: String,
    /** Matched routing rule payload. */
    val rulePayload: String,
    /** Outbound proxy chain from final node to entry group. */
    val chains: List<String>,
    /** Total uploaded bytes on this connection. */
    val uploadBytes: Long,
    /** Total downloaded bytes on this connection. */
    val downloadBytes: Long,
)

/** Snapshot of active connections and cumulative session traffic. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class ConnectionsSummary(
    /** Total bytes downloaded in the current proxy session. */
    val downloadTotalBytes: Long,
    /** Total bytes uploaded in the current proxy session. */
    val uploadTotalBytes: Long,
    /** Total number of currently open connections before limit truncation. */
    val totalCount: Int,
    /** Filtered and bounded list of active connections sorted by traffic volume descending. */
    val connections: List<ActiveConnectionItem>,
)

/** Single DNS record returned by mihomo DNS query. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class DnsAnswerItem(
    /** Record owner name. */
    val name: String,
    /** Numeric DNS record type (for example 1 for A, 28 for AAAA, 5 for CNAME). */
    val type: Int,
    /** Time-to-live in seconds. */
    val ttl: Int,
    /** Resolved record data such as an IP address or target hostname. */
    val data: String,
)

/** Result of querying mihomo's internal DNS resolver. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class DnsQuerySummary(
    /** Queried domain name. */
    val domain: String,
    /** Requested DNS record type such as A, AAAA, CNAME, or TXT. */
    val recordType: String,
    /** DNS RCODE status (0 means NOERROR). */
    val status: Int,
    /** Answer records returned by the resolver. */
    val answers: List<DnsAnswerItem>,
)

/** Summary of a single routing rule loaded in mihomo. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class RuleSummaryItem(
    /** Zero-based evaluation order index. */
    val index: Int,
    /** Rule type such as DOMAIN-SUFFIX, IP-CIDR, RULE-SET, or MATCH. */
    val type: String,
    /** Rule match target or rule-set name. */
    val payload: String,
    /** Target proxy group or policy name (for example DIRECT, REJECT, or Proxies). */
    val proxy: String,
    /** Number of entries when the rule is a rule-set or group, otherwise 0. */
    val size: Int,
)

/** Filtered snapshot of routing rules loaded in the running mihomo core. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class RulesSummary(
    /** Total number of rules matched before applying the limit. */
    val totalCount: Int,
    /** Bounded list of routing rules. */
    val rules: List<RuleSummaryItem>,
)

/** Single mihomo core log entry. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class LogEntryItem(
    /** Log level such as debug, info, warning, or error. */
    val level: String,
    /** Log message text. */
    val payload: String,
)

/** Recent mihomo core logs snapshot. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class LogsSummary(
    /** Effective log level used for collection. */
    val level: String,
    /** Source of the entries: buffer (from active log viewer) or live_sample. */
    val source: String,
    /** Collected log entries in chronological order. */
    val entries: List<LogEntryItem>,
)

/** Snapshot of Mishka's managed Tailscale state, exit node status, and non-sensitive routing settings. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class TailscaleStatusSummary(
    /** Whether the Tailscale master switch in General settings is enabled. */
    val featureEnabled: Boolean,
    /** Whether the Tailscale connection switch is currently enabled. */
    val enabled: Boolean,
    /** Whether standalone "Tailscale only" mode is enabled. */
    val standaloneOnly: Boolean,
    /** Runtime Tailscale phase: stopped, connecting, needs_login, connected, or error. */
    val phase: String,
    /** Underlying Android VPN service state: running, starting, stopping, stopped, or error. */
    val vpnState: String,
    /** Whether the active VPN session is running in standalone Tailscale mode without a subscription. */
    val runningStandalone: Boolean,
    /** Whether a signed-in Tailscale identity is saved on this device (credentials are never returned). */
    val hasSavedIdentity: Boolean,
    /** Local device tailnet IP address while connected, or empty if unavailable. */
    val selfAddress: String,
    /** Configured exit node target (node name, Tailscale IP, or auto:any), or empty when unset. */
    val exitNodeConfigured: String,
    /** Runtime exit node phase: inactive, pending, active, or error. */
    val exitNodePhase: String,
    /** Effective active exit node DNS name or IP, or empty when inactive. */
    val exitNodeActive: String,
    /** Whether LAN access is allowed while routing through an exit node. */
    val exitNodeAllowLan: Boolean,
    /** Whether subnet routes advertised by tailnet peers are accepted. */
    val acceptRoutes: Boolean,
    /** Normalized home subnet CIDRs configured for tailnet routing. */
    val routes: List<String>,
    /** Configured MagicDNS domain suffix (defaults to ts.net). */
    val magicDnsSuffix: String,
    /** Optional PendingIntent to open Mishka when browser sign-in (needs_login) is required. */
    val authorizationIntent: PendingIntent?,
)

/** Summary of a peer visible in the connected tailnet. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class TailscaleDeviceItem(
    /** Stable peer identifier. */
    val id: String,
    /** Peer hostname or display name. */
    val name: String,
    /** Primary tailnet IP address. */
    val address: String,
    /** MagicDNS fully qualified domain name without trailing dot, or empty. */
    val dnsName: String,
    /** Peer operating system reported by Tailscale (such as macOS, linux, windows, iOS, or android). */
    val os: String,
    /** Peer online status: online, offline, or unknown. */
    val online: String,
)

/** Result of a TSMP reachability probe to a connected tailnet device. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class TailscaleProbeResult(
    /** Stable peer identifier. */
    val deviceId: String,
    /** Display name of the probed device. */
    val deviceName: String,
    /** Probed tailnet IP address. */
    val address: String,
    /** Whether the peer responded to the TSMP probe. */
    val reachable: Boolean,
    /** Round-trip latency in milliseconds, or -1 if unreachable. */
    val delayMs: Long,
)

/** Persisted non-sensitive Tailscale routing settings after an update. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class TailscaleRoutingConfig(
    /** Configured exit node target, or empty when disabled. */
    val exitNode: String,
    /** Whether LAN access is allowed while using an exit node. */
    val exitNodeAllowLan: Boolean,
    /** Whether advertised subnet routes are accepted. */
    val acceptRoutes: Boolean,
    /** Normalized home subnet CIDRs configured for tailnet routing. */
    val routes: List<String>,
    /** Whether an active VPN session was scheduled to restart to apply these settings. */
    val restartedProxy: Boolean,
)
