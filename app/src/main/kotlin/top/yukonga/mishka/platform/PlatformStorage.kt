package top.yukonga.mishka.platform

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

object StorageKeys {
    // 服务状态
    const val SERVICE_WAS_RUNNING = "service_was_running"

    // 打开应用时自动连接。与开机自启（BootStartManager 的组件位）相互独立：后者只在关机前
    // 代理在运行时恢复，这个不看上次状态，只要有可用订阅就启动
    const val AUTO_CONNECT_ON_LAUNCH = "auto_connect_on_launch"

    // 订阅
    const val ACTIVE_PROFILE_UUID = "active_profile_uuid"
    const val ACTIVE_PROFILE_NAME = "active_profile_name"
    const val SUBSCRIPTION_UPDATE_VIA_PROXY = "subscription_update_via_proxy"

    // 更新 active 订阅后自动重启代理，默认开；理由见 ProxyServiceController.restartAfterProfileUpdate
    const val RESTART_AFTER_PROFILE_UPDATE = "restart_after_profile_update"

    // Wi-Fi 自动切换
    const val WIFI_POLICY_ENABLED = "wifi_policy_enabled"
    const val WIFI_POLICY_SSIDS = "wifi_policy_ssids"
    const val WIFI_POLICY_ACTION = "wifi_policy_action"
    const val WIFI_POLICY_MATCHED = "wifi_policy_matched"
    const val WIFI_POLICY_MATCHED_ACTION = "wifi_policy_matched_action"
    const val WIFI_POLICY_PENDING_RESTART = "wifi_policy_pending_restart"
    const val WIFI_POLICY_RUNTIME_MODE = "wifi_policy_runtime_mode"
    const val WIFI_POLICY_NOTIFY_SWITCH = "wifi_policy_notify_switch"
    const val WIFI_POLICY_HIDE_MONITOR_NOTIFICATION = "wifi_policy_hide_monitor_notification"

    // VPN 设置
    const val VPN_BYPASS_PRIVATE_NETWORK = "vpn_bypass_private_network"
    const val VPN_ALLOW_BYPASS = "vpn_allow_bypass"
    const val VPN_DNS_HIJACKING = "vpn_dns_hijacking"
    const val VPN_SYSTEM_PROXY = "vpn_system_proxy"
    const val VPN_ALLOW_IPV6 = "vpn_allow_ipv6"

    const val TAILSCALE_FEATURE_ENABLED = "tailscale_feature_enabled"
    const val TAILSCALE_ENABLED = "tailscale_enabled"
    const val TAILSCALE_ONLY = "tailscale_only"
    const val TAILSCALE_AUTH_KEY = "tailscale_auth_key"
    const val TAILSCALE_HOSTNAME = "tailscale_hostname"
    const val TAILSCALE_CONTROL_URL = "tailscale_control_url"
    const val TAILSCALE_ACCEPT_ROUTES = "tailscale_accept_routes"
    const val TAILSCALE_EXIT_NODE = "tailscale_exit_node"
    const val TAILSCALE_EXIT_NODE_ALLOW_LAN = "tailscale_exit_node_allow_lan"
    const val TAILSCALE_UDP = "tailscale_udp"
    const val TAILSCALE_ROUTES = "tailscale_routes"
    const val TAILSCALE_MAGIC_DNS_SUFFIX = "tailscale_magic_dns_suffix"

    // 外部应用能否通过 intent 控制代理，默认关。四个导出 action 没有调用方校验，任何应用都能发；
    // 磁贴由系统绑定、内部跳板走应用内调用，两者都不经过此开关
    const val EXTERNAL_CONTROL_ALLOWED = "external_control_allowed"

    // Android 16+ AppFunctions 开关，默认关。开启后同步系统索引并允许受系统授权的 AI 助手调用
    const val APP_FUNCTIONS_ENABLED = "app_functions_enabled"

    // 分应用代理
    const val APP_PROXY_MODE = "app_proxy_mode"
    const val APP_PROXY_PACKAGES = "app_proxy_packages"

    // 代理页设置
    const val PROXY_NODE_SORT_OPTION = "proxy_node_sort_option"
    const val PROXY_GROUP_SHOW_ICONS = "proxy_group_show_icons"

    // 节点单列显示，默认 false（每行 2 个）
    const val PROXY_NODE_SINGLE_COLUMN = "proxy_node_single_column"

    // 通用设置
    const val DARK_MODE = "dark_mode"
    const val THEME_PURE_BLACK = "theme_pure_black"
    const val THEME_MONET = "theme_monet"
    const val THEME_PALETTE_STYLE = "theme_palette_style"
    const val THEME_COLOR_SPEC = "theme_color_spec"
    const val THEME_ACCENT_COLOR = "theme_accent_color"
    const val THEME_BLUR = "theme_blur"
    const val THEME_BLUR_STYLE = "theme_blur_style"
    const val THEME_FLOATING_BOTTOM_BAR_STYLE = "theme_floating_bottom_bar_style"
    const val THEME_PAGER_GESTURE_MODE = "theme_pager_gesture_mode"
    const val THEME_DENSITY_SCALE = "theme_density_scale"
    const val NAV_RAIL_EXPANDED = "nav_rail_expanded"
    const val DYNAMIC_NOTIFICATION = "dynamic_notification"
    const val PREDICTIVE_BACK = "predictive_back"

    // 横移返回手势，默认启用；由 AppNavigation 持有状态实时生效，这里只作持久化
    const val SWIPE_DISMISS = "swipe_dismiss"
    const val HIDE_TASK_CARD = "hide_task_card"

    // WebDAV 备份
    const val WEBDAV_URL = "webdav_url"
    const val WEBDAV_USERNAME = "webdav_username"
    const val WEBDAV_PASSWORD = "webdav_password"
}

class PlatformStorage(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("mishka_prefs", Context.MODE_PRIVATE)

    fun getString(key: String, default: String): String =
        prefs.getString(key, default) ?: default

    fun putString(key: String, value: String) {
        prefs.edit { putString(key, value) }
    }

    internal fun clearTailscaleSignIn(): Boolean = prefs.edit()
        .putString(StorageKeys.TAILSCALE_ENABLED, "false")
        .remove(StorageKeys.TAILSCALE_AUTH_KEY)
        .commit()

    fun getStringSet(key: String, default: Set<String>): Set<String> =
        prefs.getStringSet(key, default) ?: default

    fun putStringSet(key: String, value: Set<String>) {
        prefs.edit { putStringSet(key, value) }
    }

    /** 全量导出（WebDAV 备份用）；Mishka 只写 String / Set<String> 两种类型。 */
    fun dumpAll(): Map<String, Any?> = prefs.all
}
