package top.yukonga.mishka.ui.component

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.icon.symbol.Backup
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Close1
import top.yukonga.miuix.kmp.icon.symbol.CloudFill
import top.yukonga.miuix.kmp.icon.symbol.ControlCenter
import top.yukonga.miuix.kmp.icon.symbol.Delete
import top.yukonga.miuix.kmp.icon.symbol.HomeScreen
import top.yukonga.miuix.kmp.icon.symbol.Import
import top.yukonga.miuix.kmp.icon.symbol.More
import top.yukonga.miuix.kmp.icon.symbol.MoreCircle
import top.yukonga.miuix.kmp.icon.symbol.Ok
import top.yukonga.miuix.kmp.icon.symbol.Pin
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Search
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.icon.symbol.Sort1
import top.yukonga.miuix.kmp.icon.symbol.Unpin
import top.yukonga.miuix.kmp.icon.symbol.Wifi73Bars
import top.yukonga.miuix.kmp.symbol.toImageVector

internal object AppSymbols {
    val Add by lazy { MiuixIcons.Symbol.Add.toImageVector(defaultSize = 28.dp) }
    val Backup by lazy { MiuixIcons.Symbol.Backup.toImageVector(defaultSize = 28.dp) }
    val ChevronBackward by lazy { MiuixIcons.Symbol.ChevronBackward.toImageVector(defaultSize = 28.dp) }
    val ChevronForward by lazy { MiuixIcons.Symbol.ChevronForward.toImageVector(defaultSize = 28.dp) }
    val Close1 by lazy { MiuixIcons.Symbol.Close1.toImageVector(defaultSize = 28.dp) }
    val CloudFill by lazy { MiuixIcons.Symbol.CloudFill.toImageVector(defaultSize = 28.dp) }
    val ControlCenter by lazy { MiuixIcons.Symbol.ControlCenter.toImageVector(defaultSize = 28.dp) }
    val Delete by lazy { MiuixIcons.Symbol.Delete.toImageVector(defaultSize = 28.dp) }
    val HomeScreen by lazy { MiuixIcons.Symbol.HomeScreen.toImageVector(defaultSize = 28.dp) }
    val Import by lazy { MiuixIcons.Symbol.Import.toImageVector(defaultSize = 28.dp) }
    val More by lazy { MiuixIcons.Symbol.More.toImageVector(defaultSize = 28.dp) }
    val MoreCircle by lazy { MiuixIcons.Symbol.MoreCircle.toImageVector(defaultSize = 28.dp) }
    val Ok by lazy { MiuixIcons.Symbol.Ok.toImageVector(defaultSize = 28.dp) }
    val Pin by lazy { MiuixIcons.Symbol.Pin.toImageVector(defaultSize = 28.dp) }
    val Refresh by lazy { MiuixIcons.Symbol.Refresh.toImageVector(defaultSize = 28.dp) }
    val Search by lazy { MiuixIcons.Symbol.Search.toImageVector(defaultSize = 28.dp) }
    val Settings by lazy { MiuixIcons.Symbol.Settings.toImageVector(defaultSize = 28.dp) }
    val Sort1 by lazy { MiuixIcons.Symbol.Sort1.toImageVector(defaultSize = 28.dp) }
    val Unpin by lazy { MiuixIcons.Symbol.Unpin.toImageVector(defaultSize = 28.dp) }
    val Wifi73Bars by lazy { MiuixIcons.Symbol.Wifi73Bars.toImageVector(defaultSize = 28.dp) }
}

internal fun Modifier.mirrorInRtl(layoutDirection: LayoutDirection): Modifier =
    if (layoutDirection == LayoutDirection.Rtl) graphicsLayer { scaleX = -1f } else this
