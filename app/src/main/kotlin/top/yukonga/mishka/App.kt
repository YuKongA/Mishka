package top.yukonga.mishka

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import top.yukonga.mishka.platform.BootStartManager
import top.yukonga.mishka.platform.FilePicker
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.WifiPolicyController
import top.yukonga.mishka.ui.component.blur.LocalBlurEnabled
import top.yukonga.mishka.ui.component.blur.LocalTopBarBlurStyle
import top.yukonga.mishka.ui.navigation.AppNavigation
import top.yukonga.mishka.ui.theme.LocalAppDarkMode
import top.yukonga.mishka.ui.theme.LocalAppMonetEnabled
import top.yukonga.mishka.ui.theme.LocalContainerSize
import top.yukonga.mishka.ui.theme.LocalPlatformDensity
import top.yukonga.mishka.ui.theme.MishkaTheme
import top.yukonga.mishka.ui.theme.ThemeConfig
import top.yukonga.mishka.ui.theme.resolveIsDark
import top.yukonga.mishka.viewmodel.AppProxyViewModel
import top.yukonga.mishka.viewmodel.AutomationViewModel
import top.yukonga.mishka.viewmodel.BackupViewModel
import top.yukonga.mishka.viewmodel.ConnectionViewModel
import top.yukonga.mishka.viewmodel.DnsQueryViewModel
import top.yukonga.mishka.viewmodel.ExternalControlViewModel
import top.yukonga.mishka.viewmodel.HomeViewModel
import top.yukonga.mishka.viewmodel.LogViewModel
import top.yukonga.mishka.viewmodel.MetaSettingsViewModel
import top.yukonga.mishka.viewmodel.NetworkSettingsViewModel
import top.yukonga.mishka.viewmodel.ProviderViewModel
import top.yukonga.mishka.viewmodel.ProxyViewModel
import top.yukonga.mishka.viewmodel.SubscriptionViewModel
import top.yukonga.mishka.viewmodel.TailscaleSettingsViewModel
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun App(
    themeConfig: ThemeConfig = ThemeConfig(),
    onThemeConfigChange: (ThemeConfig) -> Unit = {},
    homeViewModel: HomeViewModel? = null,
    subscriptionViewModel: SubscriptionViewModel? = null,
    proxyViewModel: ProxyViewModel? = null,
    logViewModel: LogViewModel? = null,
    providerViewModel: ProviderViewModel? = null,
    connectionViewModel: ConnectionViewModel? = null,
    dnsQueryViewModel: DnsQueryViewModel? = null,
    networkSettingsViewModel: NetworkSettingsViewModel? = null,
    tailscaleSettingsViewModel: TailscaleSettingsViewModel? = null,
    metaSettingsViewModel: MetaSettingsViewModel? = null,
    externalControlViewModel: ExternalControlViewModel? = null,
    automationViewModel: AutomationViewModel? = null,
    appProxyViewModel: AppProxyViewModel? = null,
    filePicker: FilePicker? = null,
    storage: PlatformStorage? = null,
    bootStartManager: BootStartManager? = null,
    mihomoVersion: String = "",
    onScanQR: ((callback: (String?) -> Unit) -> Unit)? = null,
    wifiPolicyController: WifiPolicyController? = null,
    onRequestWifiPermission: (((Boolean) -> Unit) -> Unit)? = null,
    onPredictiveBackChange: ((Boolean) -> Unit)? = null,
    onHideTaskCardChange: ((Boolean) -> Unit)? = null,
    deepLinkImport: DeepLinkImportRequest? = null,
    onDeepLinkImportConsumed: () -> Unit = {},
    backupViewModel: BackupViewModel? = null,
    onRestartApp: () -> Unit = {},
) {
    val isDark = themeConfig.resolveIsDark(isSystemInDarkTheme())
    MishkaTheme(themeConfig, isDark) {
        val currentDensity = LocalDensity.current
        val appDensity = remember(currentDensity, themeConfig.densityScale) {
            Density(
                density = currentDensity.density * themeConfig.densityScale,
                fontScale = currentDensity.fontScale,
            )
        }
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val containerSize = IntSize(constraints.maxWidth, constraints.maxHeight)
            CompositionLocalProvider(
                LocalAppDarkMode provides isDark,
                LocalAppMonetEnabled provides themeConfig.useMonet,
                LocalPlatformDensity provides currentDensity,
                LocalDensity provides appDensity,
                LocalContainerSize provides containerSize,
                LocalBlurEnabled provides themeConfig.blurEnabled,
                LocalTopBarBlurStyle provides themeConfig.topBarBlurStyle,
                LocalContentColor provides MiuixTheme.colorScheme.onBackground,
            ) {
                AppNavigation(
                    themeConfig = themeConfig,
                    onThemeConfigChange = onThemeConfigChange,
                    homeViewModel = homeViewModel,
                    subscriptionViewModel = subscriptionViewModel,
                    proxyViewModel = proxyViewModel,
                    logViewModel = logViewModel,
                    providerViewModel = providerViewModel,
                    connectionViewModel = connectionViewModel,
                    dnsQueryViewModel = dnsQueryViewModel,
                    networkSettingsViewModel = networkSettingsViewModel,
                    tailscaleSettingsViewModel = tailscaleSettingsViewModel,
                    metaSettingsViewModel = metaSettingsViewModel,
                    externalControlViewModel = externalControlViewModel,
                    automationViewModel = automationViewModel,
                    appProxyViewModel = appProxyViewModel,
                    filePicker = filePicker,
                    storage = storage,
                    bootStartManager = bootStartManager,
                    mihomoVersion = mihomoVersion,
                    onScanQR = onScanQR,
                    wifiPolicyController = wifiPolicyController,
                    onRequestWifiPermission = onRequestWifiPermission,
                    onPredictiveBackChange = onPredictiveBackChange,
                    onHideTaskCardChange = onHideTaskCardChange,
                    deepLinkImport = deepLinkImport,
                    onDeepLinkImportConsumed = onDeepLinkImportConsumed,
                    backupViewModel = backupViewModel,
                    onRestartApp = onRestartApp,
                )
            }
        }
    }
}
