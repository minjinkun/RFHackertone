package com.nyangi.proctor.capture

import com.nyangi.proctor.detect.Area
import kotlin.math.PI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SweepPlanTest {
    private fun rad(deg: Double) = deg * PI / 180

    @Test
    fun `a slow turn keeps one frame every thirty degrees even across south`() {
        val plan = SweepPlan(rad(150.0))
        val slots = (0..90).mapNotNull { plan.see(rad(150.0 + it).let { a -> if (a > PI) a - 2 * PI else a }, 10.0, 100.0) }
        assertEquals((0..3).toList(), slots)
        assertEquals(90.0, plan.covered, 0.01)
        assertEquals(ScanHint.ENOUGH, plan.hint)
    }

    @Test
    fun `blurred frames are dropped and fast turns ask to slow down`() {
        val plan = SweepPlan(0.0)
        assertNull(plan.see(rad(20.0), 25.0, 100.0))
        assertEquals(ScanHint.TURN_RIGHT, plan.hint)
        assertNull(plan.see(rad(40.0), 50.0, 100.0))
        assertEquals(ScanHint.SLOWER, plan.hint)
        assertEquals(0.0, plan.covered, 0.01)
    }

    @Test
    fun `a clearly sharper frame replaces the one in the same direction`() {
        val plan = SweepPlan(0.0)
        assertEquals(0, plan.see(0.0, 5.0, 100.0))
        assertNull(plan.see(rad(1.0), 5.0, 101.0))
        assertEquals(0, plan.see(rad(2.0), 5.0, 150.0))
        assertTrue(plan.progress < 0.1f)
    }

    @Test
    fun `boxes follow the photo when it is turned`() {
        val box = Area(.1f, .2f, .3f, .6f)
        val turned = box.turned(1)
        assertEquals(.4f, turned.left, 1e-6f)
        assertEquals(.1f, turned.top, 1e-6f)
        assertEquals(.8f, turned.right, 1e-6f)
        assertEquals(.3f, turned.bottom, 1e-6f)
        assertEquals(box.left, box.turned(4).left, 1e-6f)
    }
}
