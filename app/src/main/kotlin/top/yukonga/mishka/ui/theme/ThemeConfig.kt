package top.yukonga.mishka.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import top.yukonga.mishka.platform.PlatformStorage
import top.yukonga.mishka.platform.StorageKeys
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.Colors
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeColorSpec
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.theme.ThemePaletteStyle
import top.yukonga.miuix.kmp.theme.platformDynamicColors
import top.yukonga.miuix.kmp.utils.PagerInterceptionMode

data class ThemeConfig(
    val colorMode: Int = 0,
    val pureBlack: Boolean = false,
    val useMonet: Boolean = false,
    val paletteStyle: ThemePaletteStyle = ThemePaletteStyle.TonalSpot,
    val colorSpec: ThemeColorSpec = ThemeColorSpec.Spec2025,
    val accentColor: ThemeAccentColor = ThemeAccentColor.Default,
    val blurEnabled: Boolean = true,
    val topBarBlurStyle: TopBarBlurStyle = TopBarBlurStyle.Gaussian,
    val floatingBottomBarStyle: FloatingBottomBarStyle = FloatingBottomBarStyle.Glass,
    val pagerInterceptionMode: PagerInterceptionMode = PagerInterceptionMode.CrossAxis,
    val densityScale: Float = DefaultDensityScale,
)

const val MinDensityScale = 0.8f
const val MaxDensityScale = 1.1f
const val DefaultDensityScale = 1f

/** colorMode → 深色判定的唯一权威实现；systemDark 由调用方传入所在平台的系统深色状态 */
fun ThemeConfig.resolveIsDark(systemDark: Boolean): Boolean = when (colorMode) {
    1 -> false
    2 -> true
    else -> systemDark
}

@Composable
internal fun MishkaTheme(config: ThemeConfig, isDark: Boolean, content: @Composable () -> Unit) {
    MiuixTheme(controller = rememberThemeController(config, isDark)) {
        MiuixTheme(colors = themeBackground(MiuixTheme.colorScheme, config, isDark), content = content)
    }
}

@Composable
internal fun rememberThemeColors(config: ThemeConfig, isDark: Boolean): Colors =
    themeBackground(rememberThemeController(config, isDark).currentColors(), config, isDark)

@Composable
private fun rememberThemeController(config: ThemeConfig, isDark: Boolean): ThemeController {
    val colorSchemeMode = when {
        config.useMonet && isDark -> ColorSchemeMode.MonetDark
        config.useMonet -> ColorSchemeMode.MonetLight
        isDark -> ColorSchemeMode.Dark
        else -> ColorSchemeMode.Light
    }
    val keyColor = when {
        !config.useMonet -> null
        config.accentColor == ThemeAccentColor.Default -> platformDynamicColors(isDark).primary
        else -> config.accentColor.seedColor
    }
    return remember(colorSchemeMode, keyColor, config.paletteStyle, config.colorSpec) {
        ThemeController(
            colorSchemeMode = colorSchemeMode,
            keyColor = keyColor,
            colorSpec = config.colorSpec,
            paletteStyle = config.paletteStyle,
        )
    }
}

private fun themeBackground(colors: Colors, config: ThemeConfig, isDark: Boolean): Colors =
    if (config.useMonet && config.pureBlack && isDark) {
        colors.copy(background = Color.Black, surface = Color.Black)
    } else {
        colors
    }

fun normalizeDensityScale(value: Float): Float =
    if (value.isFinite()) value.coerceIn(MinDensityScale, MaxDensityScale) else DefaultDensityScale


enum class FloatingBottomBarStyle(val storageValue: String) {
    Glass("glass"),
    IosLike("ios_like");

    companion object {
        fun fromStorage(value: String): FloatingBottomBarStyle =
            entries.firstOrNull { it.storageValue == value } ?: Glass
    }
}


enum class TopBarBlurStyle(val storageValue: String) {
    Gaussian("gaussian"),
    Progressive("progressive");

    companion object {
        fun fromStorage(value: String): TopBarBlurStyle =
            entries.firstOrNull { it.storageValue == value } ?: Gaussian
    }
}

enum class ThemeAccentColor(
    val storageValue: String,
    val seedColor: Color,
) {
    Default("default", Color(0xFF3482FF)),
    Blue("blue", Color(0xFF3482FF)),
    Purple("purple", Color(0xFF6750A4)),
    Pink("pink", Color(0xFFB0006D)),
    Red("red", Color(0xFFBA1A1A)),
    Orange("orange", Color(0xFFB65D00)),
    Yellow("yellow", Color(0xFF7D5700)),
    Green("green", Color(0xFF006D3B)),
    Teal("teal", Color(0xFF006A6A));

    companion object {
        fun fromStorage(value: String): ThemeAccentColor =
            entries.firstOrNull { it.storageValue == value } ?: Default
    }
}

val ThemePaletteStyles: List<ThemePaletteStyle> = ThemePaletteStyle.entries.toList()

fun themePaletteStyleFromStorage(value: String): ThemePaletteStyle =
    ThemePaletteStyles.firstOrNull { it.name == value } ?: ThemePaletteStyle.TonalSpot

val ThemeColorSpecs: List<ThemeColorSpec> = ThemeColorSpec.entries.toList()

fun themeColorSpecFromStorage(value: String): ThemeColorSpec =
    ThemeColorSpecs.firstOrNull { it.name == value } ?: ThemeColorSpec.Spec2025

fun readThemeConfig(storage: PlatformStorage): ThemeConfig {
    val colorMode = when (storage.getString(StorageKeys.DARK_MODE, "system")) {
        "light" -> 1
        "dark" -> 2
        else -> 0
    }
    return ThemeConfig(
        colorMode = colorMode,
        pureBlack = storage.getString(StorageKeys.THEME_PURE_BLACK, "false") == "true",
        useMonet = storage.getString(StorageKeys.THEME_MONET, "false") == "true",
        paletteStyle = themePaletteStyleFromStorage(
            storage.getString(StorageKeys.THEME_PALETTE_STYLE, ThemePaletteStyle.TonalSpot.name),
        ),
        colorSpec = themeColorSpecFromStorage(
            storage.getString(StorageKeys.THEME_COLOR_SPEC, ThemeColorSpec.Spec2025.name),
        ),
        accentColor = ThemeAccentColor.fromStorage(
            storage.getString(StorageKeys.THEME_ACCENT_COLOR, ThemeAccentColor.Default.storageValue),
        ),
        blurEnabled = storage.getString(StorageKeys.THEME_BLUR, "true") != "false",
        topBarBlurStyle = TopBarBlurStyle.fromStorage(
            storage.getString(StorageKeys.THEME_BLUR_STYLE, TopBarBlurStyle.Gaussian.storageValue),
        ),
        floatingBottomBarStyle = FloatingBottomBarStyle.fromStorage(
            storage.getString(StorageKeys.THEME_FLOATING_BOTTOM_BAR_STYLE, FloatingBottomBarStyle.Glass.storageValue),
        ),
        pagerInterceptionMode = pagerInterceptionModeFromStorage(
            storage.getString(
                StorageKeys.THEME_PAGER_GESTURE_MODE,
                PagerInterceptionMode.CrossAxis.name,
            ),
        ),
        densityScale = normalizeDensityScale(
            storage.getString(StorageKeys.THEME_DENSITY_SCALE, DefaultDensityScale.toString()).toFloatOrNull()
                ?: DefaultDensityScale,
        ),
    )
}

fun writeThemeConfig(storage: PlatformStorage, config: ThemeConfig) {
    storage.putString(
        StorageKeys.DARK_MODE,
        when (config.colorMode) {
            1 -> "light"
            2 -> "dark"
            else -> "system"
        },
    )
    storage.putString(StorageKeys.THEME_PURE_BLACK, config.pureBlack.toString())
    storage.putString(StorageKeys.THEME_MONET, config.useMonet.toString())
    storage.putString(StorageKeys.THEME_PALETTE_STYLE, config.paletteStyle.name)
    storage.putString(StorageKeys.THEME_COLOR_SPEC, config.colorSpec.name)
    storage.putString(StorageKeys.THEME_ACCENT_COLOR, config.accentColor.storageValue)
    storage.putString(StorageKeys.THEME_BLUR, config.blurEnabled.toString())
    storage.putString(StorageKeys.THEME_BLUR_STYLE, config.topBarBlurStyle.storageValue)
    storage.putString(StorageKeys.THEME_FLOATING_BOTTOM_BAR_STYLE, config.floatingBottomBarStyle.storageValue)
    storage.putString(StorageKeys.THEME_PAGER_GESTURE_MODE, config.pagerInterceptionMode.name)
    storage.putString(StorageKeys.THEME_DENSITY_SCALE, normalizeDensityScale(config.densityScale).toString())
}

private fun pagerInterceptionModeFromStorage(value: String): PagerInterceptionMode = when (value) {
    "CrossAxisInterceptor" -> PagerInterceptionMode.CrossAxis
    else -> PagerInterceptionMode.entries.firstOrNull { it.name == value } ?: PagerInterceptionMode.CrossAxis
}
