package com.vincenthzr.locationspoofer.utils

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteMotionTest {

    @Test
    fun `fatigue factor is bounded and non-increasing`() {
        var prev = Double.MAX_VALUE
        var km = 0.0
        while (km <= 12.0) {
            val f = RouteMotion.fatigueFactor(km)
            assertTrue("fatigue $f at km=$km", f in 0.80 - 1e-9..1.03 + 1e-9)
            assertTrue(f <= prev + 1e-12)
            prev = f
            km += 0.05
        }
        assertEquals(1.03, RouteMotion.fatigueFactor(0.0), 1e-12)
        assertEquals(1.03, RouteMotion.fatigueFactor(0.5), 1e-12)
        assertEquals(0.80, RouteMotion.fatigueFactor(12.0), 1e-12)
    }

    @Test
    fun `dip factor stays within bounds and is deterministic`() {
        // 深度 8~16%；两个凹陷理论上可叠加，最坏 (1-0.16)^2 = 0.7056，故用 0.7 下界留余量。
        for (seed in longArrayOf(0L, 1L, 0x5EED5EEDL, -7L)) {
            for (t in 0..1200) {
                val d = RouteMotion.dipFactor(t.toDouble(), seed, 600.0)
                assertTrue("dip $d at t=$t seed=$seed", d in 0.70 - 1e-9..1.0 + 1e-9)
            }
            assertEquals(RouteMotion.dipFactor(300.0, seed, 600.0), RouteMotion.dipFactor(300.0, seed, 600.0), 0.0)
        }
        // 窗口外恒 1
        assertEquals(1.0, RouteMotion.dipFactor(1_000_000.0, 0L, 600.0), 0.0)
    }

    @Test
    fun `pace envelope is the exact product of fatigue and dip`() {
        val seed = 42L
        val pace = RouteMotion.paceEnvelope(120.0, seed, 900.0, 1.5)
        val expected = RouteMotion.fatigueFactor(1.5) * RouteMotion.dipFactor(120.0, seed, 900.0)
        assertEquals(expected, pace, 0.0)
    }

    @Test
    fun `lateral offset is bounded deterministic smooth and tapers to zero`() {
        val seed = 0x5EED5EEDL
        val total = 1000.0
        val amp = RouteMotion.DEFAULT_LATERAL_AMPLITUDE_M
        var maxAbs = 0.0
        var prev = 0.0
        for (d in 0..1000) {
            val traveled = d.toDouble()
            val off = RouteMotion.lateralOffsetM(seed, traveled, total, amp)
            assertTrue("offset $off at $traveled", abs(off) <= amp + 1e-9)
            // 确定性：同 seed 同位置必须同值（跨进程一致性的硬约束）
            assertEquals(off, RouteMotion.lateralOffsetM(seed, traveled, total, amp), 0.0)
            if (d > 0) {
                // 1m 步长平滑：Catmull-Rom C1 连续，偏移变化远小于幅度（无导数跳变）
                assertTrue("1m step ${abs(off - prev)} at $traveled", abs(off - prev) < amp * 0.5)
            }
            maxAbs = maxOf(maxAbs, abs(off))
            prev = off
        }
        // 起终点 taper 到 0（起点/终点仍精确落在路线上）
        assertEquals(0.0, RouteMotion.lateralOffsetM(seed, 0.0, total, amp), 1e-12)
        assertEquals(0.0, RouteMotion.lateralOffsetM(seed, total, total, amp), 1e-12)
        // 中间确有实际偏移（不是恒 0 退化）
        assertTrue("maxAbs=$maxAbs", maxAbs > amp * 0.2)
    }
}
