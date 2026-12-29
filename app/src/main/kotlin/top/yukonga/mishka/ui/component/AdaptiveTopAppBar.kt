package top.yukonga.mishka.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import top.yukonga.mishka.R
import top.yukonga.mishka.ui.component.blur.LocalBlurEnabled
import top.yukonga.mishka.ui.component.blur.LocalTopAppBarBackdrop
import top.yukonga.mishka.ui.component.blur.LocalTopAppBarCenterObstructionStart
import top.yukonga.mishka.ui.component.blur.LocalTopAppBarTitleAlpha
import top.yukonga.mishka.ui.component.blur.LocalTopBarExtraTopInset
import top.yukonga.mishka.ui.component.blur.LocalTopBarStartInset
import top.yukonga.mishka.ui.util.LocalHorizontalCutoutSides
import top.yukonga.mishka.ui.util.horizontalCutoutPadding
import top.yukonga.mishka.ui.util.rememberIsWideScreen
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassNavigationRailDefaults
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical as miuixOverScrollVertical

private fun Modifier.topBarStartInset(startInset: () -> Dp): Modifier = layout { measurable, constraints ->
    val insetPx = startInset().roundToPx().coerceIn(0, constraints.maxWidth)
    if (insetPx == 0) {
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
    } else {
        val placeable = measurable.measure(constraints.offset(horizontal = -insetPx))
        layout(placeable.width + insetPx, placeable.height) {
            placeable.placeRelative(insetPx, 0)
        }
    }
}

private fun Modifier.topBarExtraTopInset(extraTopInset: () -> Dp): Modifier = layout { measurable, constraints ->
    val extraPx = extraTopInset().roundToPx().coerceAtLeast(0)
    val placeable = measurable.measure(constraints)
    layout(placeable.width, placeable.height + extraPx) {
        placeable.placeRelative(0, extraPx)
    }
}

/**
 * 顶栏自适应：手机默认可折叠大标题，宽屏固定小标题；同时根据 [LocalTopBarStyle]
 * 在 [GlassTopAppBar]（默认）与原版 [TopAppBar] / [SmallTopAppBar] 间切换。
 */
@Composable
fun AdaptiveTopAppBar(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String = "",
    contentModifier: Modifier = Modifier,
    expandable: Boolean = !rememberIsWideScreen(),
    titleColor: Color = MiuixTheme.colorScheme.onSurface,
    titleAlpha: () -> Float = { titleColor.alpha },
    defaultWindowInsetsPadding: Boolean = true,
    scrollBehavior: ScrollBehavior? = null,
    isContentScrolled: Boolean? = null,
    navigationIcon: @Composable () -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
    bottomContent: @Composable () -> Unit = {},
) {
    val backdrop = LocalTopAppBarBackdrop.current
    val barTitleAlpha = LocalTopAppBarTitleAlpha.current
    val centerObstructionStart = LocalTopAppBarCenterObstructionStart.current
    val startInset = LocalTopBarStartInset.current
    val extraTopInset = LocalTopBarExtraTopInset.current
    val horizontalCutoutSides = LocalHorizontalCutoutSides.current
    val overrideHorizontalInsets = defaultWindowInsetsPadding && horizontalCutoutSides != WindowInsetsSides.Horizontal
    val effectiveDefaultWindowInsetsPadding = if (overrideHorizontalInsets) false else defaultWindowInsetsPadding
    val alignedTopInsets = if (!effectiveDefaultWindowInsetsPadding) {
        val systemBars = WindowInsets.systemBars
        val captionBar = WindowInsets.captionBar
        val displayCutout = WindowInsets.displayCutout
        remember(systemBars, captionBar, displayCutout) {
            systemBars.union(captionBar).union(displayCutout)
                .union(WindowInsets(top = GlassNavigationRailDefaults.MinTopInset))
                .only(WindowInsetsSides.Top)
        }
    } else {
        null
    }
    val surfaceColor = MiuixTheme.colorScheme.surface
    val bandBrush = remember(surfaceColor) { GlassTopAppBarDefaults.bandBrush(surfaceColor) }
    val resolvedContentScrolled by remember(scrollBehavior, isContentScrolled) {
        computedStateOf {
            val overscrolled = scrollBehavior?.state?.let { it.overscrollOffset < -1f } ?: false
            (isContentScrolled ?: (scrollBehavior?.state?.let { it.contentOffset < -1f } ?: false)) || overscrolled
        }
    }
    val blurEnabled = LocalBlurEnabled.current
    GlassTopAppBar(
        title = title,
        subtitle = subtitle,
        isContentScrolled = resolvedContentScrolled,
        modifier = modifier,
        contentModifier = contentModifier
            .then(if (overrideHorizontalInsets) Modifier.horizontalCutoutPadding(applySidebarInset = false) else Modifier)
            .topBarExtraTopInset(extraTopInset)
            .topBarStartInset(startInset)
            .then(if (alignedTopInsets != null) Modifier.windowInsetsPadding(alignedTopInsets) else Modifier),
        expandable = expandable,
        progressiveBlur = blurEnabled,
        backdrop = backdrop,
        scrollBehavior = scrollBehavior,
        bandBrush = bandBrush,
        bandOverhang = GlassTopAppBarDefaults.BandOverhang,
        defaultWindowInsetsPadding = effectiveDefaultWindowInsetsPadding,
        titleAlpha = { titleAlpha() * barTitleAlpha() },
        centerObstructionStart = centerObstructionStart,
        navigationIcon = navigationIcon,
        actions = { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { actions() } },
        bottomContent = bottomContent,
    )
}

@Composable
fun BackNavigationIcon(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    GlassIconButton(
        onClick = onClick,
        modifier = modifier,
    ) {
        Icon(
            imageVector = AppSymbols.ChevronBackward,
            contentDescription = stringResource(R.string.common_back),
            tint = MiuixTheme.colorScheme.onSurface,
            modifier = Modifier
                .size(28.dp)
                .mirrorInRtl(LocalLayoutDirection.current),
        )
    }
}

@Composable
fun TopBarIconButton(
    onClick: () -> Unit,
    glassIcon: ImageVector,
    contentDescription: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isLoading: Boolean = false,
    showBackground: Boolean = true,
) {
    val tint = MiuixTheme.colorScheme.onSurface
    if (!enabled || isLoading) {
        Box(
            modifier = modifier
                .size(GlassTopAppBarDefaults.ButtonSize)
                .then(
                    if (showBackground) Modifier.background(GlassTopAppBarDefaults.buttonFill(), CircleShape)
                    else Modifier,
                )
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    disabled()
                    this.contentDescription = contentDescription
                },
            contentAlignment = Alignment.Center,
        ) {
            if (isLoading) {
                CircularProgressIndicator(size = 20.dp, strokeWidth = 2.dp)
            } else {
                Icon(
                    imageVector = glassIcon,
                    contentDescription = null,
                    tint = tint.copy(alpha = 0.38f),
                    modifier = Modifier.size(28.dp),
                )
            }
        }
        return
    }

    GlassIconButton(
        onClick = onClick,
        modifier = modifier,
        surfaceAlpha = if (showBackground) 1f else 0f,
    ) {
        Icon(
            imageVector = glassIcon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(28.dp),
        )
    }
}

@Composable
fun Modifier.overScrollVertical(scrollBehavior: ScrollBehavior): Modifier {
    val state = scrollBehavior.state
    val onOffsetChanged: (Float) -> Unit = remember(state) {
        { state.overscrollOffset = it }
    }
    return miuixOverScrollVertical(onOffsetChanged = onOffsetChanged)
}
