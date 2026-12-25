// Copyright 2026, compose-miuix-ui contributors
// SPDX-License-Identifier: Apache-2.0

package top.yukonga.mishka.ui.component.liquid

// Adapted from Kyant0/AndroidLiquidGlass — https://github.com/Kyant0/AndroidLiquidGlass (Apache 2.0).

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Alignment.Companion.CenterHorizontally
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.launch
import top.yukonga.mishka.ui.component.animation.DampedDragAnimation
import top.yukonga.mishka.ui.component.animation.InteractiveHighlight
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.NavigationItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.blur
import top.yukonga.miuix.kmp.blur.drawBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.internal.InternalNavigationBarApi
import top.yukonga.miuix.kmp.internal.navigationBarBottomPadding
import top.yukonga.miuix.kmp.material.EdgeLightSource
import top.yukonga.miuix.kmp.material.EdgePeak
import top.yukonga.miuix.kmp.material.EdgeStroke
import top.yukonga.miuix.kmp.material.drawEdgeStroke
import top.yukonga.miuix.kmp.material.sensor.rememberDeviceTilt
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.TAU
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

private val LocalIosTabScale = staticCompositionLocalOf { { 1f } }

private val iosIndicatorSpecular: EdgeStroke = EdgeStroke(
    width = 1.dp,
    bevel = 2.0.dp,
    color = Color.White.copy(alpha = 0.12f),
    primary = EdgeLightSource(
        x = 0.5f,
        y = -0.3f,
        z = -0.05f,
        color = Color.White,
        intensity = 1f,
    ),
    secondary = EdgeLightSource(
        x = 0.5f,
        y = 0.8f,
        z = -0.5f,
        color = Color.White,
        intensity = 0.4f,
    ),
    peak = EdgePeak.Axial,
)

private const val LIGHT_REF_X = 0.5f
private const val LIGHT_REF_Y = 0.7f
private const val GRAVITY_DIR_THRESHOLD_SQ = 0.01f // |g_xy| > 0.1，约 6° 倾斜
private val GRAVITY_ANGLE_STEP_RAD = (TAU / 120).toFloat() // 3° 量化步进，过滤传感器微抖动

// 返回 State 而不在组合期读值：tilt 以约 50Hz 写入，仅在绘制阶段的 onDrawFront 读取以把失效限制在 draw 阶段。
@Composable
private fun rememberQuantizedGravityAngle(): State<Float> {
    val tiltState = rememberDeviceTilt()
    return remember(tiltState) {
        computedStateOf {
            val tilt = tiltState.value
            val gx = tilt.gravityX
            val gy = tilt.gravityY
            if (gx * gx + gy * gy > GRAVITY_DIR_THRESHOLD_SQ) {
                (atan2(gy, gx) / GRAVITY_ANGLE_STEP_RAD).roundToInt() * GRAVITY_ANGLE_STEP_RAD
            } else {
                // 近水平放置时平面重力分量方向不稳定，固定指向 (0, -1)。
                (-TAU / 4).toFloat()
            }
        }
    }
}

@Composable
private fun rememberGravityRotatedStroke(
    gravityAngle: State<Float>,
    base: EdgeStroke,
    extraDegrees: Float,
): State<EdgeStroke> = remember(gravityAngle, base, extraDegrees) {
    computedStateOf {
        val rad = gravityAngle.value + (extraDegrees * (TAU / 360)).toFloat()
        val opposite = rad + (TAU / 2).toFloat()
        base.copy(
            primary = base.primary.copy(
                x = LIGHT_REF_X + cos(rad),
                y = LIGHT_REF_Y + sin(rad),
            ),
            secondary = base.secondary.copy(
                x = LIGHT_REF_X + cos(opposite),
                y = LIGHT_REF_Y + sin(opposite),
            ),
        )
    }
}

@OptIn(InternalNavigationBarApi::class)
@Composable
internal fun IosLiquidGlassNavigationBar(
    items: ImmutableList<NavigationItem>,
    selectedIndex: Int,
    onItemClick: (Int) -> Unit,
    backdrop: LayerBackdrop?,
    isBlurActive: Boolean,
    isDark: Boolean,
    showLabels: Boolean,
    modifier: Modifier = Modifier,
) {
    val tabsCount = items.size
    if (tabsCount == 0) return
    val safeSelectedIndex = selectedIndex.coerceIn(0, tabsCount - 1)
    val useGlass = isBlurActive && backdrop != null

    val accentColor = MiuixTheme.colorScheme.primary
    val tabContentColor = MiuixTheme.colorScheme.onSurface
    val surfaceContainer = MiuixTheme.colorScheme.surfaceContainer
    val containerColor = if (useGlass) surfaceContainer.copy(alpha = 0.4f) else surfaceContainer
    val containerHeight = if (showLabels) 62.dp else 56.dp
    val indicatorHeight = if (showLabels) 54.dp else 48.dp
    val preferredHorizontalPadding = if (showLabels) 24.dp else 40.dp

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .windowInsetsPadding(
                WindowInsets.displayCutout.union(WindowInsets.navigationBars)
                    .only(WindowInsetsSides.Horizontal),
            )
            .then(navigationBarBottomPadding()),
    ) {
        val density = LocalDensity.current
        val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
        val animationScope = rememberCoroutineScope()

        val horizontalPadding = preferredHorizontalPadding.coerceAtMost(
            ((maxWidth - 48.dp * tabsCount - 8.dp) / 2).coerceAtLeast(0.dp),
        )
        // 直接由约束推导胶囊宽度，避免依赖 onSizeChanged 回写导致首帧缺指示器或在 4/5 Tab 切换时漏更新。
        val pillInsetPx = with(density) { 4.dp.roundToPx() }
        val totalWidthPx = rememberUpdatedState(
            (constraints.maxWidth - 2 * with(density) { horizontalPadding.roundToPx() })
                .coerceAtLeast(0)
                .toFloat(),
        )
        val contentWidthPx = (totalWidthPx.value - pillInsetPx * 2).coerceAtLeast(0f)
        val tabWidthPx = rememberUpdatedState(contentWidthPx / tabsCount)
        val contentWidthDp = with(density) { contentWidthPx.toDp() }
        val tabWidthDp = with(density) { tabWidthPx.value.toDp() }

        val offsetAnimation = remember { Animatable(0f) }
        val rubberBandPx = with(density) { 4.dp.toPx() }
        val panelOffset by remember(rubberBandPx) {
            computedStateOf {
                val width = totalWidthPx.value
                if (width <= 0f) {
                    0f
                } else {
                    val fraction = (offsetAnimation.value / width).coerceIn(-1f, 1f)
                    rubberBandPx * fraction.sign * EaseOut.transform(abs(fraction))
                }
            }
        }

        // 与 dampedDrag 共享重建键：Tab 数量切换时同步对齐新索引，避免残留旧索引触发额外弹跳动画。
        var currentIndex by remember(animationScope, tabsCount, density, isLtr) {
            mutableIntStateOf(safeSelectedIndex)
        }
        val onItemClickUpdated by rememberUpdatedState(onItemClick)

        fun indexAt(positionX: Float): Int {
            val currentTabWidth = tabWidthPx.value
            if (currentTabWidth <= 0f) return currentIndex
            val logicalX = if (isLtr) positionX else totalWidthPx.value - positionX
            return ((logicalX - pillInsetPx) / currentTabWidth)
                .toInt()
                .coerceIn(0, tabsCount - 1)
        }

        val dampedDrag = remember(animationScope, tabsCount, density, isLtr) {
            DampedDragAnimation(
                animationScope = animationScope,
                initialValue = safeSelectedIndex.toFloat(),
                valueRange = 0f..(tabsCount - 1).toFloat(),
                visibilityThreshold = 0.001f,
                initialScale = 1f,
                pressedScale = 78f / 56f,
                canDrag = { offset -> offset.x in 0f..totalWidthPx.value },
                onDragStarted = { position -> updateValue(indexAt(position.x).toFloat()) },
                onDragStopped = {
                    val targetIndex = targetValue.roundToInt().coerceIn(0, tabsCount - 1)
                    if (currentIndex != targetIndex) {
                        currentIndex = targetIndex
                        onItemClickUpdated(targetIndex)
                    }
                    updateValue(targetIndex.toFloat())
                    animationScope.launch {
                        offsetAnimation.animateTo(0f, spring(1f, 300f, 0.5f))
                    }
                },
                onDragCancelled = {
                    updateValue(currentIndex.toFloat())
                    animationScope.launch {
                        offsetAnimation.animateTo(0f, spring(1f, 300f, 0.5f))
                    }
                },
                onDrag = { _, dragAmount ->
                    val currentTabWidth = tabWidthPx.value
                    if (currentTabWidth > 0f && dragAmount.x != 0f) {
                        updateValue(
                            (targetValue + dragAmount.x / currentTabWidth * if (isLtr) 1f else -1f)
                                .coerceIn(0f, (tabsCount - 1).toFloat()),
                        )
                        animationScope.launch {
                            offsetAnimation.snapTo(offsetAnimation.value + dragAmount.x)
                        }
                    }
                },
            )
        }

        LaunchedEffect(dampedDrag) {
            if (offsetAnimation.value != 0f) {
                offsetAnimation.snapTo(0f)
            }
        }

        LaunchedEffect(safeSelectedIndex, dampedDrag) {
            if (currentIndex != safeSelectedIndex) {
                currentIndex = safeSelectedIndex
                dampedDrag.animateToValue(safeSelectedIndex.toFloat())
            }
        }

        val currentIndexProvider = remember(dampedDrag) { { currentIndex } }
        val onActivate = remember(dampedDrag) {
            { index: Int ->
                if (index in 0 until tabsCount) {
                    if (currentIndex != index) {
                        currentIndex = index
                        onItemClickUpdated(index)
                    }
                    dampedDrag.animateToValue(index.toFloat())
                }
            }
        }

        // 仅在开启毛玻璃时注册重力传感器、光斑着色器与离屏 backdrop。
        val gravityAngle = if (useGlass) rememberQuantizedGravityAngle() else null
        val baseStroke = gravityAngle?.let { rememberGravityRotatedStroke(it, iosIndicatorSpecular, -45f) }
        val pillStroke = gravityAngle?.let { rememberGravityRotatedStroke(it, iosIndicatorSpecular, 90f) }
        val tabsBackdrop = if (useGlass) rememberLayerBackdrop() else null
        val combinedBackdrop = if (useGlass && tabsBackdrop != null) {
            rememberCombinedBackdrop(backdrop, tabsBackdrop)
        } else {
            null
        }
        val interactiveHighlight = if (useGlass) {
            // 随 dampedDrag 重建以刷新 lambda 捕获的 dampedDrag、tabWidthPx 与 panelOffset。
            remember(animationScope, dampedDrag) {
                InteractiveHighlight(
                    animationScope = animationScope,
                    position = { layerSize, _ ->
                        val currentTabWidth = tabWidthPx.value
                        Offset(
                            x = if (isLtr) {
                                (dampedDrag.value + 0.5f) * currentTabWidth + panelOffset
                            } else {
                                layerSize.width - (dampedDrag.value + 0.5f) * currentTabWidth + panelOffset
                            },
                            y = layerSize.height / 2f,
                        )
                    },
                )
            }
        } else {
            null
        }
        // 缓存给 staticCompositionLocalOf，防止切 Tab 重组时因 lambda 实例变化触发整棵 tabsBackdrop 子树重组。
        val pressedTabScale = remember(dampedDrag) { { lerp(1f, 1.2f, dampedDrag.pressProgress) } }

        Row(Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .width(horizontalPadding)
                    .height(containerHeight)
                    .pointerInput(Unit) { detectTapGestures { } },
            )
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart,
            ) {
                CompositionLocalProvider(LocalContentColor provides tabContentColor) {
                    Row(
                        modifier = Modifier
                            .selectableGroup()
                            .graphicsLayer { translationX = panelOffset }
                            .dropShadow(
                                shape = CircleShape,
                                shadow = Shadow(
                                    radius = 10.dp,
                                    color = Color.Black,
                                    alpha = if (isDark) 0.2f else 0.1f,
                                ),
                            )
                            .then(
                                if (useGlass && baseStroke != null) {
                                    Modifier.drawBackdrop(
                                        backdrop = backdrop,
                                        shape = { CircleShape },
                                        effects = {
                                            padding = maxOf(padding, 40.dp.toPx())
                                            vibrancy()
                                            blur(4.dp.toPx(), 4.dp.toPx())
                                            lens(
                                                refractionHeight = 24.dp.toPx(),
                                                refractionAmount = 24.dp.toPx(),
                                            )
                                        },
                                        onDrawFront = {
                                            drawEdgeStroke(
                                                shape = CircleShape,
                                                stroke = baseStroke.value,
                                                alpha = 0.75f,
                                            )
                                        },
                                        layerBlock = {
                                            val width = size.width.coerceAtLeast(1f)
                                            val s = lerp(1f, 1f + 16.dp.toPx() / width, dampedDrag.pressProgress)
                                            scaleX = s
                                            scaleY = s
                                        },
                                        onDrawSurface = { drawRect(containerColor) },
                                    )
                                } else {
                                    Modifier.background(containerColor, CircleShape)
                                },
                            )
                            .then(
                                if (interactiveHighlight != null) {
                                    interactiveHighlight.modifier.then(interactiveHighlight.gestureModifier)
                                } else {
                                    Modifier
                                },
                            )
                            .then(dampedDrag.modifier)
                            .height(containerHeight)
                            .padding(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IosNavBarTabs(
                            items = items,
                            showLabels = showLabels,
                            currentIndexProvider = currentIndexProvider,
                            onActivate = onActivate,
                        )
                    }
                }

                if (useGlass && tabsBackdrop != null && interactiveHighlight != null) {
                    CompositionLocalProvider(
                        LocalIosTabScale provides pressedTabScale,
                        LocalContentColor provides accentColor,
                    ) {
                        Row(
                            modifier = Modifier
                                .clearAndSetSemantics {}
                                .alpha(0f)
                                .layerBackdrop(tabsBackdrop)
                                .graphicsLayer { translationX = panelOffset }
                                .drawBackdrop(
                                    backdrop = backdrop,
                                    shape = { CircleShape },
                                    effects = {
                                        vibrancy()
                                        blur(4.dp.toPx(), 4.dp.toPx())
                                        lens(
                                            refractionHeight = 24.dp.toPx(),
                                            refractionAmount = 24.dp.toPx(),
                                        )
                                    },
                                    onDrawSurface = { drawRect(containerColor) },
                                )
                                .then(interactiveHighlight.modifier)
                                .height(indicatorHeight)
                                .padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IosNavBarTabs(
                                items = items,
                                showLabels = showLabels,
                                currentIndexProvider = currentIndexProvider,
                                onActivate = onActivate,
                            )
                        }
                    }
                }

                if (tabWidthPx.value > 0f) {
                    if (useGlass && combinedBackdrop != null && pillStroke != null) {
                        Box(
                            modifier = Modifier
                                .padding(horizontal = 4.dp)
                                .graphicsLayer {
                                    val progressOffset = dampedDrag.value * tabWidthPx.value
                                    translationX = if (isLtr) progressOffset + panelOffset else -progressOffset + panelOffset
                                }
                                .drawBackdrop(
                                    backdrop = combinedBackdrop,
                                    shape = { CircleShape },
                                    effects = {
                                        val progress = dampedDrag.pressProgress
                                        lens(
                                            refractionHeight = 10.dp.toPx() * progress,
                                            refractionAmount = 14.dp.toPx() * progress,
                                            depthEffect = true,
                                            chromaticAberration = 0.5f,
                                        )
                                    },
                                    onDrawFront = {
                                        drawEdgeStroke(
                                            shape = CircleShape,
                                            stroke = pillStroke.value,
                                            alpha = dampedDrag.pressProgress,
                                        )
                                    },
                                    layerBlock = {
                                        scaleX = dampedDrag.scaleX
                                        scaleY = dampedDrag.scaleY
                                        val v = dampedDrag.velocity / 10f
                                        scaleX /= 1f - (v * 0.75f).coerceIn(-0.2f, 0.2f)
                                        scaleY *= 1f - (v * 0.25f).coerceIn(-0.2f, 0.2f)
                                    },
                                    onDrawSurface = {
                                        val progress = dampedDrag.pressProgress
                                        drawRect(
                                            color = if (!isDark) Color.Black.copy(alpha = 0.1f) else Color.White.copy(alpha = 0.1f),
                                            alpha = 1f - progress,
                                        )
                                        drawRect(Color.Black.copy(alpha = 0.03f * progress))
                                    },
                                )
                                .innerShadow(shape = CircleShape) {
                                    InnerShadow(
                                        radius = 8.dp * dampedDrag.pressProgress,
                                        color = Color.Black.copy(alpha = 0.15f),
                                        alpha = dampedDrag.pressProgress,
                                    )
                                }
                                .height(indicatorHeight)
                                .width(tabWidthDp),
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .padding(horizontal = 4.dp)
                                .graphicsLayer {
                                    val progressOffset = dampedDrag.value * tabWidthPx.value
                                    translationX = if (isLtr) progressOffset + panelOffset else -progressOffset + panelOffset
                                }
                                .clip(CircleShape)
                                .background(accentColor.copy(alpha = 0.15f), CircleShape)
                                .height(indicatorHeight)
                                .width(tabWidthDp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            CompositionLocalProvider(LocalContentColor provides accentColor) {
                                Row(
                                    modifier = Modifier
                                        .clearAndSetSemantics {}
                                        .wrapContentWidth(align = Alignment.Start, unbounded = true)
                                        .requiredWidth(contentWidthDp)
                                        .height(indicatorHeight)
                                        .graphicsLayer {
                                            val progressOffset = dampedDrag.value * tabWidthPx.value
                                            translationX = if (isLtr) -progressOffset else progressOffset
                                        },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    IosNavBarTabs(
                                        items = items,
                                        showLabels = showLabels,
                                        currentIndexProvider = currentIndexProvider,
                                        onActivate = onActivate,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Box(
                modifier = Modifier
                    .width(horizontalPadding)
                    .height(containerHeight)
                    .pointerInput(Unit) { detectTapGestures { } },
            )
        }
    }
}

@Composable
private fun RowScope.IosNavBarTabs(
    items: ImmutableList<NavigationItem>,
    showLabels: Boolean,
    currentIndexProvider: () -> Int,
    onActivate: (Int) -> Unit,
) {
    val tabScale = LocalIosTabScale.current
    items.forEachIndexed { index, item ->
        Column(
            modifier = Modifier
                .semantics(mergeDescendants = true) {
                    selected = index == currentIndexProvider()
                    role = Role.Tab
                    onClick {
                        onActivate(index)
                        true
                    }
                }
                .onKeyEvent { event ->
                    val activationKey = event.key == Key.Enter ||
                        event.key == Key.NumPadEnter || event.key == Key.Spacebar
                    if (activationKey) {
                        if (event.type == KeyEventType.KeyUp) onActivate(index)
                        true
                    } else {
                        false
                    }
                }
                .focusable()
                .weight(1f)
                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .fillMaxHeight()
                .graphicsLayer {
                    val s = tabScale()
                    scaleX = s
                    scaleY = s
                },
            verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
            horizontalAlignment = CenterHorizontally,
        ) {
            Icon(
                modifier = Modifier.size(if (showLabels) 22.dp else 24.dp),
                imageVector = item.icon,
                // 显示 label 时图标为纯装饰，置 null 避免 TalkBack 重复朗读。
                contentDescription = if (showLabels) null else item.label,
            )
            if (showLabels) {
                Text(
                    text = item.label,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
