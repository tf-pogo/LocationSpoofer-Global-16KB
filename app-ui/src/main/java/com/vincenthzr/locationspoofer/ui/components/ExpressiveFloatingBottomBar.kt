package com.vincenthzr.locationspoofer.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sign

data class ExpressiveNavTab(
    val icon: ImageVector,
    val label: String
)

private fun rubberBand(overshoot: Float, limit: Float): Float {
    if (overshoot == 0f || limit <= 0f) return 0f
    val pull = 1f - 1f / (abs(overshoot) * 0.55f / limit + 1f)
    return limit * pull * sign(overshoot)
}

private fun saturate(value: Float): Float = 1f - 2f / (exp(2f * value) + 1f)

/**
 * 参考 FlClash (prism_ui NavigationDock / FloatingNavigationBar) 设计的
 * Material Design 3 Expressive 悬浮胶囊底栏：
 *
 * - 紧凑悬浮胶囊比例：62.dp 高度、4.dp 内边距、21.dp 左右留白、单槽最大 86.dp、柔和宽阴影
 * - 触控弹性体验：按下整栏轻微弹性膨胀（swell）、选中胶囊微抬高并提亮、支持横向拖滑实时切换 Tab
 * - 物理细节：拖动越界橡皮筋回弹（rubberBand）、快速滑动果冻形变（jelly stretch）、
 *   跨项触觉震动反馈（haptic selection click）与轻扫惯性预测（fling projection）
 * - 色彩规范：完全遵循 Material Design 3 Expressive 动态色板（surfaceContainerHigh 底座 +
 *   色调胶囊滑块 + primary 高亮选中项 + onSurfaceVariant 未选中项）
 */
@Composable
fun ExpressiveFloatingBottomBar(
    tabs: List<ExpressiveNavTab>,
    selectedIndex: Int,
    onSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
    maxItemWidth: Dp = 86.dp
) {
    if (tabs.isEmpty()) return
    val count = tabs.size
    val lastIndex = count - 1
    val safeSelected = selectedIndex.coerceIn(0, lastIndex)

    val currentSelected by rememberUpdatedState(safeSelected)
    val currentOnSelected by rememberUpdatedState(onSelected)

    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val touchSlop = LocalViewConfiguration.current.touchSlop

    // FlClash 弹簧参数（映射自 prism_ui/lib/navigation_dock.dart）
    val travelSpring = remember { spring<Float>(dampingRatio = 0.72f, stiffness = 360f) }
    val followSpring = remember { spring<Float>(dampingRatio = 0.90f, stiffness = 1024f) }
    val pressSpring = remember { spring<Float>(dampingRatio = 0.593f, stiffness = 311f) }
    val liftSpring = remember { spring<Float>(dampingRatio = 0.85f, stiffness = 480f) }
    val jellySpring = remember { spring<Float>(dampingRatio = 0.45f, stiffness = 140f) }

    val lensPos = remember { Animatable(safeSelected.toFloat()) }
    val lift = remember { Animatable(0f) }
    val swell = remember { Animatable(0f) }
    val overdragPx = remember { Animatable(0f) }
    val jelly = remember { Animatable(0f) }

    var isPointerActive by remember { mutableStateOf(false) }
    var highlightedIndex by remember { mutableIntStateOf(safeSelected) }

    // 外部切换 Tab 时同步滑块位置
    LaunchedEffect(safeSelected) {
        if (!isPointerActive) {
            highlightedIndex = safeSelected
            val delta = safeSelected - lensPos.value
            if (abs(delta) > 0.01f) {
                launch {
                    jelly.animateTo(
                        targetValue = 0.14f * saturate(abs(delta)),
                        animationSpec = jellySpring
                    )
                    jelly.animateTo(0f, animationSpec = jellySpring)
                }
            }
            lensPos.animateTo(safeSelected.toFloat(), animationSpec = travelSpring)
        }
    }

    val maxDockWidth = maxItemWidth * count + 16.dp
    val barPaddingDp = 4.dp
    val barHeightDp = 62.dp

    val scheme = MaterialTheme.colorScheme
    val barBg = scheme.surfaceContainerHigh
    val lensBaseBg = scheme.primary.copy(alpha = 0.14f).compositeOver(scheme.surfaceContainerHighest)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 21.dp),
        contentAlignment = Alignment.Center
    ) {
        val barScale = 1f + 0.026f * swell.value
        val stretchScaleX = 1f + abs(overdragPx.value) / with(density) { 420.dp.toPx() } * 0.06f
        val stretchScaleY = 1f / stretchScaleX

        Surface(
            modifier = Modifier
                .widthIn(max = maxDockWidth)
                .fillMaxWidth()
                .height(barHeightDp)
                .graphicsLayer {
                    scaleX = barScale * stretchScaleX
                    scaleY = barScale * stretchScaleY
                    translationX = overdragPx.value * 0.35f
                }
                .shadow(
                    elevation = 12.dp,
                    shape = CircleShape,
                    ambientColor = Color.Black.copy(alpha = 0.22f),
                    spotColor = Color.Black.copy(alpha = 0.32f)
                ),
            shape = CircleShape,
            color = barBg,
            contentColor = scheme.onSurface,
            tonalElevation = 4.dp,
            border = BorderStroke(
                width = 0.75.dp,
                color = scheme.outlineVariant.copy(alpha = 0.32f)
            )
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(barPaddingDp)
            ) {
                val innerWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
                val innerHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
                val slotWidth = maxWidth / count
                val slotWidthPx = innerWidthPx / count
                val overdragLimitPx = with(density) { 18.dp.toPx() }
                val lensGrowthPx = with(density) { 5.dp.toPx() }

                val gestureModifier = Modifier.pointerInput(count, innerWidthPx) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        isPointerActive = true

                        val velocityTracker = VelocityTracker()
                        velocityTracker.addPosition(down.uptimeMillis, down.position)

                        fun posForX(x: Float): Float {
                            val raw = (x / slotWidthPx) - 0.5f
                            return when {
                                raw < 0f -> rubberBand(raw, 0.35f)
                                raw > lastIndex -> lastIndex + rubberBand(raw - lastIndex, 0.35f)
                                else -> raw
                            }
                        }

                        fun indexForX(x: Float): Int =
                            (x / slotWidthPx).toInt().coerceIn(0, lastIndex)

                        val pressStartX = down.position.x
                        var pressedIdx = indexForX(pressStartX)
                        highlightedIndex = pressedIdx
                        var dragging = false
                        var lastX = pressStartX
                        var lastTimeMs = down.uptimeMillis

                        scope.launch { swell.animateTo(1f, pressSpring) }
                        scope.launch { lift.animateTo(1f, liftSpring) }
                        scope.launch { lensPos.animateTo(pressedIdx.toFloat(), travelSpring) }

                        var committed = false
                        var endVelocityX = 0f

                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (change == null) {
                                break
                            }
                            if (!change.pressed) {
                                change.consume()
                                velocityTracker.addPosition(change.uptimeMillis, change.position)
                                endVelocityX = velocityTracker.calculateVelocity().x
                                committed = true
                                break
                            }

                            val x = change.position.x
                            velocityTracker.addPosition(change.uptimeMillis, change.position)

                            if (!dragging && abs(x - pressStartX) >= touchSlop) {
                                dragging = true
                            }

                            if (dragging) {
                                change.consume()
                                val overshoot = x - x.coerceIn(0f, innerWidthPx)
                                val rb = rubberBand(overshoot, overdragLimitPx)
                                scope.launch { overdragPx.snapTo(rb) }

                                val targetPos = posForX(x)
                                scope.launch { lensPos.animateTo(targetPos, followSpring) }

                                val dtMs = (change.uptimeMillis - lastTimeMs).coerceAtLeast(1L)
                                val instVel = abs((x - lastX) / slotWidthPx) / (dtMs / 1000f)
                                val targetJelly = 0.16f * saturate(instVel / 3.5f)
                                scope.launch { jelly.animateTo(targetJelly, jellySpring) }

                                val hoveredIdx = indexForX(x)
                                if (hoveredIdx != pressedIdx) {
                                    pressedIdx = hoveredIdx
                                    highlightedIndex = hoveredIdx
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            }
                            lastX = x
                            lastTimeMs = change.uptimeMillis
                        }

                        var finalIndex = if (committed) pressedIdx else currentSelected
                        if (committed && dragging) {
                            // FlClash 轻扫惯性预测（100ms 速度前推，最多跨 1 项）
                            val lead = (endVelocityX / slotWidthPx) * 0.10f
                            val projected = (lensPos.value + lead)
                                .roundToInt()
                                .coerceIn(pressedIdx - 1, pressedIdx + 1)
                                .coerceIn(0, lastIndex)
                            if (projected != finalIndex) {
                                finalIndex = projected
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }

                        isPointerActive = false
                        highlightedIndex = finalIndex

                        scope.launch { overdragPx.animateTo(0f, pressSpring) }
                        scope.launch { swell.animateTo(0f, pressSpring) }
                        scope.launch { lift.animateTo(0f, liftSpring) }
                        scope.launch { jelly.animateTo(0f, jellySpring) }
                        scope.launch { lensPos.animateTo(finalIndex.toFloat(), travelSpring) }

                        if (committed && finalIndex != currentSelected) {
                            currentOnSelected(finalIndex)
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .then(gestureModifier)
                ) {
                    // 1. 弹性胶囊透镜滑块（含抬升微放大与滑动果冻形变）
                    val liftVal = lift.value.coerceIn(0f, 1f)
                    val jellyVal = jelly.value
                    val lensW = (slotWidthPx + lensGrowthPx * liftVal) * (1f + jellyVal)
                    val lensH = (innerHeightPx + lensGrowthPx * 0.5f * liftVal) * (1f - jellyVal * 0.55f)
                    val centerPx = (lensPos.value + 0.5f) * slotWidthPx
                    val leftPx = centerPx - lensW / 2f
                    val topPx = (innerHeightPx - lensH) / 2f

                    val lensColor = scheme.onSurface
                        .copy(alpha = 0.08f * liftVal)
                        .compositeOver(lensBaseBg)

                    Box(
                        modifier = Modifier
                            .offset { IntOffset(leftPx.roundToInt(), topPx.roundToInt()) }
                            .width(with(density) { lensW.toDp() })
                            .height(with(density) { lensH.toDp() })
                            .clip(CircleShape)
                            .background(lensColor)
                    )

                    // 2. 导航目标行（对齐 FlClash 紧凑图标 + 底部标签）
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        tabs.forEachIndexed { index, tab ->
                            val isActive = index == highlightedIndex
                            val distFromLens = abs(lensPos.value - index)
                            val lensCoverage = (1f - distFromLens).coerceIn(0f, 1f)

                            val itemTint by animateColorAsState(
                                targetValue = if (isActive || lensCoverage > 0.5f) {
                                    scheme.primary
                                } else {
                                    scheme.onSurfaceVariant
                                },
                                animationSpec = spring(stiffness = 550f),
                                label = "flclash_dock_tint_$index"
                            )

                            val itemScale = 1f + 0.09f * liftVal * lensCoverage

                            Column(
                                modifier = Modifier
                                    .width(slotWidth)
                                    .fillMaxHeight()
                                    .semantics {
                                        selected = index == safeSelected
                                        role = Role.Tab
                                    }
                                    .graphicsLayer {
                                        scaleX = itemScale
                                        scaleY = itemScale
                                    },
                                verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Icon(
                                    imageVector = tab.icon,
                                    contentDescription = tab.label,
                                    tint = itemTint,
                                    modifier = Modifier.size(24.dp)
                                )
                                Text(
                                    text = tab.label,
                                    fontSize = 10.5.sp,
                                    lineHeight = 12.sp,
                                    fontWeight = if (isActive || lensCoverage > 0.5f) {
                                        FontWeight.SemiBold
                                    } else {
                                        FontWeight.Medium
                                    },
                                    color = itemTint,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
