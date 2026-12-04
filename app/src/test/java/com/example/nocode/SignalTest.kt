package com.example.nocode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SignalTest {
    private val minute = 60_000L
    private val walk = 100 * minute
    private val run = walk + 5 * minute

    @Test
    fun safeNeedsAMarginBeforeTheWalkingDeadline() {
        assertEquals(Signal.SAFE, signalFor(walk, run, walk - 3 * minute))
        assertEquals(Signal.SAFE, signalFor(walk, run, walk - SAFE_MARGIN))
        // 걷기 마감 2분 안쪽: 아직 걸어서 탈 수 있지만 여유가 없어 '위험'
        assertEquals(Signal.WARNING, signalFor(walk, run, walk - SAFE_MARGIN + 1))
        assertEquals(Signal.WARNING, signalFor(walk, run, walk))
    }

    @Test
    fun runningAndMissed() {
        assertEquals(Signal.WARNING, signalFor(walk, run, walk + minute))
        assertEquals(Signal.WARNING, signalFor(null, run, run - minute))
        assertEquals(Signal.MISSED, signalFor(walk, run, run + 1))
        assertNull(signalFor(null, null, walk))
    }
}
