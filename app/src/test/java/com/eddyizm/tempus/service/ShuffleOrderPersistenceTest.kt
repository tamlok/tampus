package com.eddyizm.tempus.service

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShuffleOrderPersistenceTest {

    @Test
    fun serializeAndParseRoundTrip() {
        val order = intArrayOf(3, 0, 4, 1, 2)
        val raw = ShuffleOrderPersistence.serialize(order)
        assertEquals("3,0,4,1,2", raw)
        assertArrayEquals(order, ShuffleOrderPersistence.parseAndValidate(raw, 5))
    }

    @Test
    fun parseRejectsWrongLengthDuplicatesOutOfBoundsAndMalformed() {
        assertNull(ShuffleOrderPersistence.parseAndValidate(null, 3))
        assertNull(ShuffleOrderPersistence.parseAndValidate("", 3))
        assertNull(ShuffleOrderPersistence.parseAndValidate("0,1", 3))
        assertNull(ShuffleOrderPersistence.parseAndValidate("0,1,2,3", 3))
        assertNull(ShuffleOrderPersistence.parseAndValidate("0,1,1", 3))
        assertNull(ShuffleOrderPersistence.parseAndValidate("0,1,3", 3))
        assertNull(ShuffleOrderPersistence.parseAndValidate("-1,0,1", 3))
        assertNull(ShuffleOrderPersistence.parseAndValidate("0,x,2", 3))
        assertNull(ShuffleOrderPersistence.parseAndValidate("0", 0))
    }

    @Test
    fun extractOrderFollowsShuffledTimelineTraversal() {
        val expected = intArrayOf(2, 0, 3, 1)
        val timeline = object : Timeline() {
            override fun getWindowCount(): Int = expected.size
            override fun getPeriodCount(): Int = expected.size
            override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window = window
            override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period = period
            override fun getIndexOfPeriod(uid: Any): Int = C.INDEX_UNSET
            override fun getUidOfPeriod(periodIndex: Int): Any = periodIndex

            override fun getFirstWindowIndex(shuffleModeEnabled: Boolean): Int =
                if (shuffleModeEnabled) expected[0] else 0

            override fun getNextWindowIndex(windowIndex: Int, repeatMode: Int, shuffleModeEnabled: Boolean): Int {
                if (!shuffleModeEnabled) {
                    return if (windowIndex + 1 < expected.size) windowIndex + 1 else C.INDEX_UNSET
                }
                val pos = expected.indexOf(windowIndex)
                return if (pos in 0 until expected.size - 1) expected[pos + 1] else C.INDEX_UNSET
            }
        }

        val extracted = ShuffleOrderPersistence.extractOrder(timeline)
        assertArrayEquals(expected, extracted)
    }

    @Test
    fun extractOrderReturnsNullForEmptyTimeline() {
        assertNull(ShuffleOrderPersistence.extractOrder(Timeline.EMPTY))
    }
}
