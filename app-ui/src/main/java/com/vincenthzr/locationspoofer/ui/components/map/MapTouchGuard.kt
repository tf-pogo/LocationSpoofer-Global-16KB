package com.vincenthzr.locationspoofer.ui.components.map

import android.content.Context
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import java.util.concurrent.ConcurrentHashMap

/**
 * 窗口坐标系下的矩形区域（与 Compose `boundsInWindow()` 和 View `getLocationInWindow()` 对齐）。
 * 使用纯 Kotlin 字段而非 android.graphics.RectF，便于在纯 JVM JUnit 单元测试中直接验证。
 */
data class WindowRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    fun contains(x: Float, y: Float): Boolean =
        x >= left && x <= right && y >= top && y <= bottom
}

/**
 * 地图悬浮交互控件的触控排除注册表。
 *
 * 解决多指操作冲突：
 * 当用户一只手指正在拖动底层地图（AndroidView），另一只手指点击上方悬浮的 Compose 按钮
 * （例如路线页的「添加起点 / 添加第 N 个点」、底部控制栏、悬浮按钮等）时，
 * Compose 的 PointerInteropFilter 会把包含全部活动触点的原始 MotionEvent（pointerCount >= 2）
 * 同步转发给底层地图 View，导致地图 SDK 误判为「双指单击缩小」或「双指捏合缩小」。
 *
 * 上方悬浮交互容器通过 [excludeFromMapTouch] 登记自身的窗口坐标区域，
 * [MapTouchGuardLayout] 在把 MotionEvent 派发给地图 View 之前，剔除所有落入悬浮控件区域内的触点，
 * 让底层地图只看到真正落在地图画布上的手指，同时完全保留地图空白区域的正常双指缩放。
 */
class MapOverlayTouchBlocker {
    private val excludedRects = ConcurrentHashMap<String, WindowRect>()

    fun updateRect(key: String, left: Float, top: Float, right: Float, bottom: Float) {
        if (right > left && bottom > top) {
            excludedRects[key] = WindowRect(left, top, right, bottom)
        } else {
            excludedRects.remove(key)
        }
    }

    fun removeRect(key: String) {
        excludedRects.remove(key)
    }

    fun contains(windowX: Float, windowY: Float): Boolean {
        for (rect in excludedRects.values) {
            if (rect.contains(windowX, windowY)) return true
        }
        return false
    }
}

val LocalMapOverlayTouchBlocker = staticCompositionLocalOf { MapOverlayTouchBlocker() }

/**
 * 将当前 Compose 容器的窗口区域登记为「不向底层地图泄漏多指事件」的悬浮交互区。
 */
fun Modifier.excludeFromMapTouch(key: String): Modifier = composed {
    val blocker = LocalMapOverlayTouchBlocker.current
    DisposableEffect(blocker, key) {
        onDispose { blocker.removeRect(key) }
    }
    this.onGloballyPositioned { coords ->
        if (coords.isAttached) {
            val rect = coords.boundsInWindow()
            if (!rect.isEmpty) {
                blocker.updateRect(key, rect.left, rect.top, rect.right, rect.bottom)
            } else {
                blocker.removeRect(key)
            }
        }
    }
}

internal enum class TouchAction {
    DOWN,
    POINTER_DOWN,
    MOVE,
    POINTER_UP,
    UP,
    CANCEL
}

internal sealed interface FilterDecision {
    /** 没有任何需要屏蔽的触点，零拷贝直接透传原始 MotionEvent。 */
    data object PassThrough : FilterDecision

    /** 丢弃事件，不向地图派发。 */
    data class Drop(val consumed: Boolean) : FilterDecision

    /** 重建仅包含 [keptIndices] 对应触点的 MotionEvent 后派发给地图。 */
    data class Rewrite(
        val action: TouchAction,
        val actionIndex: Int,
        val keptIndices: IntArray,
        val useSyntheticDownTime: Boolean
    ) : FilterDecision
}

/**
 * 纯 Kotlin 多指过滤状态机：跟踪落入悬浮控件区域内的 pointerId，
 * 保证底层地图始终收到合法、连续、downTime 一致的 MotionEvent 序列。
 */
internal class MapMultiTouchFilter {
    private val ignoredIds = HashSet<Int>()
    private var activeMapPointers = 0
    private var hasSyntheticDown = false

    val activePointerCount: Int get() = activeMapPointers

    fun reset() {
        ignoredIds.clear()
        activeMapPointers = 0
        hasSyntheticDown = false
    }

    fun process(
        action: TouchAction,
        actionIndex: Int,
        pointerIds: IntArray,
        isActionPointerInOverlay: Boolean
    ): FilterDecision {
        if (pointerIds.isEmpty()) return FilterDecision.Drop(consumed = false)
        val safeActionIndex = actionIndex.coerceIn(0, pointerIds.lastIndex)
        val actionPointerId = pointerIds[safeActionIndex]

        return when (action) {
            TouchAction.DOWN -> {
                ignoredIds.clear()
                activeMapPointers = 0
                hasSyntheticDown = false
                if (isActionPointerInOverlay) {
                    ignoredIds.add(actionPointerId)
                    FilterDecision.Drop(consumed = false)
                } else {
                    activeMapPointers = 1
                    FilterDecision.PassThrough
                }
            }

            TouchAction.POINTER_DOWN -> {
                if (isActionPointerInOverlay) {
                    ignoredIds.add(actionPointerId)
                    FilterDecision.Drop(consumed = activeMapPointers > 0)
                } else if (ignoredIds.isEmpty() && !hasSyntheticDown) {
                    activeMapPointers = pointerIds.size
                    FilterDecision.PassThrough
                } else {
                    val kept = keptIndices(pointerIds)
                    if (activeMapPointers == 0) {
                        activeMapPointers = 1
                        hasSyntheticDown = true
                        FilterDecision.Rewrite(
                            action = TouchAction.DOWN,
                            actionIndex = 0,
                            keptIndices = intArrayOf(safeActionIndex),
                            useSyntheticDownTime = true
                        )
                    } else {
                        val newActionIdx = kept.indexOf(safeActionIndex).coerceAtLeast(0)
                        activeMapPointers = kept.size
                        FilterDecision.Rewrite(
                            action = TouchAction.POINTER_DOWN,
                            actionIndex = newActionIdx,
                            keptIndices = kept,
                            useSyntheticDownTime = hasSyntheticDown
                        )
                    }
                }
            }

            TouchAction.MOVE -> {
                if (activeMapPointers == 0) {
                    FilterDecision.Drop(consumed = false)
                } else if (ignoredIds.isEmpty() && !hasSyntheticDown) {
                    FilterDecision.PassThrough
                } else {
                    val kept = keptIndices(pointerIds)
                    if (kept.isEmpty()) {
                        FilterDecision.Drop(consumed = false)
                    } else {
                        FilterDecision.Rewrite(
                            action = TouchAction.MOVE,
                            actionIndex = 0,
                            keptIndices = kept,
                            useSyntheticDownTime = hasSyntheticDown
                        )
                    }
                }
            }

            TouchAction.POINTER_UP -> {
                if (ignoredIds.remove(actionPointerId)) {
                    FilterDecision.Drop(consumed = activeMapPointers > 0)
                } else if (activeMapPointers == 0) {
                    FilterDecision.Drop(consumed = false)
                } else if (ignoredIds.isEmpty() && !hasSyntheticDown) {
                    activeMapPointers = (pointerIds.size - 1).coerceAtLeast(0)
                    FilterDecision.PassThrough
                } else {
                    val kept = keptIndices(pointerIds)
                    if (kept.isEmpty()) {
                        activeMapPointers = 0
                        hasSyntheticDown = false
                        FilterDecision.Drop(consumed = false)
                    } else if (kept.size == 1) {
                        val useSynth = hasSyntheticDown
                        activeMapPointers = 0
                        hasSyntheticDown = false
                        FilterDecision.Rewrite(
                            action = TouchAction.UP,
                            actionIndex = 0,
                            keptIndices = kept,
                            useSyntheticDownTime = useSynth
                        )
                    } else {
                        val newActionIdx = kept.indexOf(safeActionIndex).coerceAtLeast(0)
                        activeMapPointers = (kept.size - 1).coerceAtLeast(0)
                        FilterDecision.Rewrite(
                            action = TouchAction.POINTER_UP,
                            actionIndex = newActionIdx,
                            keptIndices = kept,
                            useSyntheticDownTime = hasSyntheticDown
                        )
                    }
                }
            }

            TouchAction.UP -> {
                val wasIgnored = ignoredIds.remove(actionPointerId)
                val hadOtherIgnored = ignoredIds.isNotEmpty()
                ignoredIds.clear()
                val prevActive = activeMapPointers
                val useSynth = hasSyntheticDown
                activeMapPointers = 0
                hasSyntheticDown = false

                when {
                    prevActive == 0 -> FilterDecision.Drop(consumed = false)
                    wasIgnored -> FilterDecision.Rewrite(
                        action = TouchAction.CANCEL,
                        actionIndex = 0,
                        keptIndices = intArrayOf(safeActionIndex),
                        useSyntheticDownTime = useSynth
                    )
                    !hadOtherIgnored && !useSynth -> FilterDecision.PassThrough
                    else -> FilterDecision.Rewrite(
                        action = TouchAction.UP,
                        actionIndex = 0,
                        keptIndices = intArrayOf(safeActionIndex),
                        useSyntheticDownTime = useSynth
                    )
                }
            }

            TouchAction.CANCEL -> {
                val prevActive = activeMapPointers
                val hadIgnored = ignoredIds.isNotEmpty()
                val useSynth = hasSyntheticDown
                ignoredIds.clear()
                activeMapPointers = 0
                hasSyntheticDown = false

                when {
                    prevActive == 0 -> FilterDecision.Drop(consumed = false)
                    !hadIgnored && !useSynth -> FilterDecision.PassThrough
                    else -> FilterDecision.Rewrite(
                        action = TouchAction.CANCEL,
                        actionIndex = 0,
                        keptIndices = IntArray(pointerIds.size) { it },
                        useSyntheticDownTime = useSynth
                    )
                }
            }
        }
    }

    private fun keptIndices(pointerIds: IntArray): IntArray {
        var count = 0
        for (id in pointerIds) {
            if (id !in ignoredIds) count++
        }
        val result = IntArray(count)
        var out = 0
        for (i in pointerIds.indices) {
            if (pointerIds[i] !in ignoredIds) {
                result[out++] = i
            }
        }
        return result
    }
}

/**
 * 包装底层地图 View（AMap / GoogleMap / TileMapCanvasView）的触控隔离容器。
 */
class MapTouchGuardLayout(
    context: Context,
    private val blocker: MapOverlayTouchBlocker
) : FrameLayout(context) {

    private val filter = MapMultiTouchFilter()
    private val windowLocation = IntArray(2)
    private var syntheticDownTime = -1L

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val touchAction = mapAction(ev.actionMasked) ?: return super.dispatchTouchEvent(ev)
        val pointerCount = ev.pointerCount
        val pointerIds = IntArray(pointerCount) { ev.getPointerId(it) }
        val actionIndex = ev.actionIndex.coerceIn(0, pointerCount - 1)

        val isInOverlay = if (touchAction == TouchAction.DOWN || touchAction == TouchAction.POINTER_DOWN) {
            getLocationInWindow(windowLocation)
            val winX = ev.getX(actionIndex) + windowLocation[0]
            val winY = ev.getY(actionIndex) + windowLocation[1]
            blocker.contains(winX, winY)
        } else {
            false
        }

        val decision = filter.process(
            action = touchAction,
            actionIndex = actionIndex,
            pointerIds = pointerIds,
            isActionPointerInOverlay = isInOverlay
        )

        if (touchAction == TouchAction.DOWN && decision is FilterDecision.PassThrough) {
            syntheticDownTime = -1L
            parent?.requestDisallowInterceptTouchEvent(true)
        }

        return when (decision) {
            FilterDecision.PassThrough -> super.dispatchTouchEvent(ev)
            is FilterDecision.Drop -> decision.consumed
            is FilterDecision.Rewrite -> {
                if (decision.action == TouchAction.DOWN && decision.useSyntheticDownTime) {
                    syntheticDownTime = ev.eventTime
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                val rewritten = buildFilteredEvent(ev, decision)
                try {
                    super.dispatchTouchEvent(rewritten)
                } finally {
                    rewritten.recycle()
                    if (decision.action == TouchAction.UP || decision.action == TouchAction.CANCEL) {
                        syntheticDownTime = -1L
                    }
                }
            }
        }
    }

    private fun buildFilteredEvent(source: MotionEvent, decision: FilterDecision.Rewrite): MotionEvent {
        val kept = decision.keptIndices
        val props = Array(kept.size) { i ->
            MotionEvent.PointerProperties().also { source.getPointerProperties(kept[i], it) }
        }
        val coords = Array(kept.size) { i ->
            MotionEvent.PointerCoords().also { source.getPointerCoords(kept[i], it) }
        }
        val encodedAction = when (decision.action) {
            TouchAction.DOWN -> MotionEvent.ACTION_DOWN
            TouchAction.MOVE -> MotionEvent.ACTION_MOVE
            TouchAction.UP -> MotionEvent.ACTION_UP
            TouchAction.CANCEL -> MotionEvent.ACTION_CANCEL
            TouchAction.POINTER_DOWN ->
                MotionEvent.ACTION_POINTER_DOWN or (decision.actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            TouchAction.POINTER_UP ->
                MotionEvent.ACTION_POINTER_UP or (decision.actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        }
        val downTime = if (decision.useSyntheticDownTime && syntheticDownTime >= 0L) {
            syntheticDownTime
        } else {
            source.downTime
        }
        return MotionEvent.obtain(
            downTime,
            source.eventTime,
            encodedAction,
            kept.size,
            props,
            coords,
            source.metaState,
            source.buttonState,
            source.xPrecision,
            source.yPrecision,
            source.deviceId,
            source.edgeFlags,
            source.source,
            source.flags
        )
    }

    private fun mapAction(actionMasked: Int): TouchAction? = when (actionMasked) {
        MotionEvent.ACTION_DOWN -> TouchAction.DOWN
        MotionEvent.ACTION_POINTER_DOWN -> TouchAction.POINTER_DOWN
        MotionEvent.ACTION_MOVE -> TouchAction.MOVE
        MotionEvent.ACTION_POINTER_UP -> TouchAction.POINTER_UP
        MotionEvent.ACTION_UP -> TouchAction.UP
        MotionEvent.ACTION_CANCEL -> TouchAction.CANCEL
        else -> null
    }
}
