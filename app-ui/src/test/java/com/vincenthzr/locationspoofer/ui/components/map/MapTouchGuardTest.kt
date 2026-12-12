package com.vincenthzr.locationspoofer.ui.components.map

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MapTouchGuardTest {

    @Test
    fun draggingMapWhileTappingOverlayButtonNeverExposesSecondPointerToMap() {
        val filter = MapMultiTouchFilter()

        // 1. 手指 0 按下并拖动地图
        assertEquals(
            FilterDecision.PassThrough,
            filter.process(TouchAction.DOWN, 0, intArrayOf(0), isActionPointerInOverlay = false)
        )
        assertEquals(
            FilterDecision.PassThrough,
            filter.process(TouchAction.MOVE, 0, intArrayOf(0), isActionPointerInOverlay = false)
        )

        // 2. 手指 0 未离开，手指 1 点击下方「添加第 N 个点」按钮（位于悬浮控件区内）
        val pDown = filter.process(
            TouchAction.POINTER_DOWN,
            actionIndex = 1,
            pointerIds = intArrayOf(0, 1),
            isActionPointerInOverlay = true
        )
        assertEquals(FilterDecision.Drop(consumed = true), pDown)
        assertEquals(1, filter.activePointerCount)

        // 3. 手指 1 按住按钮期间产生 MOVE：底层地图只能看到手指 0（1 个触点）
        val moveWhileHolding = filter.process(
            TouchAction.MOVE,
            actionIndex = 0,
            pointerIds = intArrayOf(0, 1),
            isActionPointerInOverlay = false
        ) as FilterDecision.Rewrite
        assertEquals(TouchAction.MOVE, moveWhileHolding.action)
        assertArrayEquals(intArrayOf(0), moveWhileHolding.keptIndices)
        assertFalse(moveWhileHolding.useSyntheticDownTime)

        // 4. 手指 1 抬起离开按钮：直接丢弃，不向地图派发 POINTER_UP
        val pUp = filter.process(
            TouchAction.POINTER_UP,
            actionIndex = 1,
            pointerIds = intArrayOf(0, 1),
            isActionPointerInOverlay = false
        )
        assertEquals(FilterDecision.Drop(consumed = true), pUp)
        assertEquals(1, filter.activePointerCount)

        // 5. 手指 0 继续拖动并可以再次多次点击按钮
        assertEquals(
            FilterDecision.PassThrough,
            filter.process(TouchAction.MOVE, 0, intArrayOf(0), isActionPointerInOverlay = false)
        )
        assertEquals(
            FilterDecision.Drop(consumed = true),
            filter.process(TouchAction.POINTER_DOWN, 1, intArrayOf(0, 2), isActionPointerInOverlay = true)
        )
        assertEquals(
            FilterDecision.Drop(consumed = true),
            filter.process(TouchAction.POINTER_UP, 1, intArrayOf(0, 2), isActionPointerInOverlay = false)
        )

        // 6. 手指 0 最终抬起
        assertEquals(
            FilterDecision.PassThrough,
            filter.process(TouchAction.UP, 0, intArrayOf(0), isActionPointerInOverlay = false)
        )
        assertEquals(0, filter.activePointerCount)
    }

    @Test
    fun liftingMapFingerWhileOverlayFingerStillHeldSynthesizesCleanUp() {
        val filter = MapMultiTouchFilter()

        filter.process(TouchAction.DOWN, 0, intArrayOf(0), isActionPointerInOverlay = false)
        filter.process(TouchAction.POINTER_DOWN, 1, intArrayOf(0, 1), isActionPointerInOverlay = true)

        // 手指 0 先离开地图，而手指 1 仍按在按钮上：应为地图合成干净的 ACTION_UP
        val mapFingerUp = filter.process(
            TouchAction.POINTER_UP,
            actionIndex = 0,
            pointerIds = intArrayOf(0, 1),
            isActionPointerInOverlay = false
        ) as FilterDecision.Rewrite
        assertEquals(TouchAction.UP, mapFingerUp.action)
        assertArrayEquals(intArrayOf(0), mapFingerUp.keptIndices)
        assertEquals(0, filter.activePointerCount)

        // 剩余的按钮手指 1 移动与抬起均被丢弃
        assertEquals(
            FilterDecision.Drop(consumed = false),
            filter.process(TouchAction.MOVE, 0, intArrayOf(1), isActionPointerInOverlay = false)
        )
        assertEquals(
            FilterDecision.Drop(consumed = false),
            filter.process(TouchAction.UP, 0, intArrayOf(1), isActionPointerInOverlay = false)
        )
    }

    @Test
    fun normalTwoFingerPinchOnOpenMapPassesThroughUntouched() {
        val filter = MapMultiTouchFilter()

        assertEquals(
            FilterDecision.PassThrough,
            filter.process(TouchAction.DOWN, 0, intArrayOf(0), isActionPointerInOverlay = false)
        )
        assertEquals(
            FilterDecision.PassThrough,
            filter.process(TouchAction.POINTER_DOWN, 1, intArrayOf(0, 1), isActionPointerInOverlay = false)
        )
        assertEquals(2, filter.activePointerCount)
        assertEquals(
            FilterDecision.PassThrough,
            filter.process(TouchAction.MOVE, 0, intArrayOf(0, 1), isActionPointerInOverlay = false)
        )
        assertEquals(
            FilterDecision.PassThrough,
            filter.process(TouchAction.POINTER_UP, 1, intArrayOf(0, 1), isActionPointerInOverlay = false)
        )
        assertEquals(1, filter.activePointerCount)
        assertEquals(
            FilterDecision.PassThrough,
            filter.process(TouchAction.UP, 0, intArrayOf(0), isActionPointerInOverlay = false)
        )
        assertEquals(0, filter.activePointerCount)
    }

    @Test
    fun startingOnOverlayThenTouchingMapSynthesizesConsistentDownSequence() {
        val filter = MapMultiTouchFilter()

        // 手指 0 先按在按钮上
        assertEquals(
            FilterDecision.Drop(consumed = false),
            filter.process(TouchAction.DOWN, 0, intArrayOf(0), isActionPointerInOverlay = true)
        )

        // 手指 1 按到地图上：应为地图合成 ACTION_DOWN（启用 syntheticDownTime）
        val mapDown = filter.process(
            TouchAction.POINTER_DOWN,
            actionIndex = 1,
            pointerIds = intArrayOf(0, 1),
            isActionPointerInOverlay = false
        ) as FilterDecision.Rewrite
        assertEquals(TouchAction.DOWN, mapDown.action)
        assertArrayEquals(intArrayOf(1), mapDown.keptIndices)
        assertTrue(mapDown.useSyntheticDownTime)

        // 按钮手指 0 抬起
        assertEquals(
            FilterDecision.Drop(consumed = true),
            filter.process(TouchAction.POINTER_UP, 0, intArrayOf(0, 1), isActionPointerInOverlay = false)
        )

        // 地图手指 1 移动与抬起：继续保持 syntheticDownTime 一致
        val move = filter.process(
            TouchAction.MOVE,
            actionIndex = 0,
            pointerIds = intArrayOf(1),
            isActionPointerInOverlay = false
        ) as FilterDecision.Rewrite
        assertEquals(TouchAction.MOVE, move.action)
        assertTrue(move.useSyntheticDownTime)

        val up = filter.process(
            TouchAction.UP,
            actionIndex = 0,
            pointerIds = intArrayOf(1),
            isActionPointerInOverlay = false
        ) as FilterDecision.Rewrite
        assertEquals(TouchAction.UP, up.action)
        assertTrue(up.useSyntheticDownTime)
        assertEquals(0, filter.activePointerCount)
    }

    @Test
    fun overlayTouchBlockerTracksAndRemovesExclusionRects() {
        val blocker = MapOverlayTouchBlocker()
        blocker.updateRect("route_bottom_panel", 40f, 1800f, 1040f, 2100f)

        assertTrue(blocker.contains(500f, 1950f))
        assertFalse(blocker.contains(500f, 900f))

        blocker.removeRect("route_bottom_panel")
        assertFalse(blocker.contains(500f, 1950f))
    }
}
