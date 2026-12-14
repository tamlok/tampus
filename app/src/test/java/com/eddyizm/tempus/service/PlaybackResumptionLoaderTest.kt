package com.eddyizm.tempus.service

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.eddyizm.tempus.model.Queue
import com.eddyizm.tempus.subsonic.models.Child
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor

class PlaybackResumptionLoaderTest {

    private val directExecutor = Executor { it.run() }
    private fun mockChild(id: String): Child {
        val child = mock(Child::class.java)
        `when`(child.id).thenReturn(id)
        return child
    }

    private fun mockQueue(id: String): Queue {
        val queue = mock(Queue::class.java)
        `when`(queue.id).thenReturn(id)
        return queue
    }

    private fun mockMediaItem(): MediaItem = mock(MediaItem::class.java)

    @Test
    fun whenPlayerAlreadyLoaded_returnsCurrentQueueIndexAndPositionWithoutDbLoad() {
        val item0 = mockMediaItem()
        val item1 = mockMediaItem()
        val player = mock(Player::class.java)
        `when`(player.mediaItemCount).thenReturn(2)
        `when`(player.getMediaItemAt(0)).thenReturn(item0)
        `when`(player.getMediaItemAt(1)).thenReturn(item1)
        `when`(player.currentMediaItemIndex).thenReturn(1)
        `when`(player.currentPosition).thenReturn(42_000L)
        `when`(player.playbackState).thenReturn(Player.STATE_READY)

        var dbCalled = false
        val loader = PlaybackResumptionLoader(
            executor = directExecutor,
            loadStoredQueue = {
                dbCalled = true
                emptyList()
            }
        )

        val result = loader.load(player, isForPlayback = true).get()
        assertEquals(listOf(item0, item1), result.mediaItems)
        assertEquals(1, result.startIndex)
        assertEquals(42_000L, result.startPositionMs)
        assertTrue(!dbCalled)
    }

    @Test
    fun whenPlayerAlreadyLoadedAndEnded_resetsPositionToZero() {
        val item0 = mockMediaItem()
        val player = mock(Player::class.java)
        `when`(player.mediaItemCount).thenReturn(1)
        `when`(player.getMediaItemAt(0)).thenReturn(item0)
        `when`(player.currentMediaItemIndex).thenReturn(C.INDEX_UNSET)
        `when`(player.currentPosition).thenReturn(99_000L)
        `when`(player.playbackState).thenReturn(Player.STATE_ENDED)

        val loader = PlaybackResumptionLoader(executor = directExecutor)
        val result = loader.load(player, isForPlayback = true).get()

        assertEquals(0, result.startIndex)
        assertEquals(0L, result.startPositionMs)
    }

    @Test
    fun whenPlayerEmpty_loadsPersistedQueueAndLastPlayedPosition() {
        val player = mock(Player::class.java)
        `when`(player.mediaItemCount).thenReturn(0)
        val child0 = mockChild("s0")
        val child1 = mockChild("s1")
        val lastPlayed = mockQueue("s1")
        val item0 = mockMediaItem()
        val item1 = mockMediaItem()

        val loader = PlaybackResumptionLoader(
            executor = directExecutor,
            pingsOutstanding = { false },
            loadStoredQueue = { listOf(child0, child1) },
            loadLastPlayed = { lastPlayed },
            mapItems = { listOf(item0, item1) },
            findIndexByMediaId = { _, id -> if (id == "s1") 1 else -1 },
            resumePositionFor = { 123_456L }
        )

        val result = loader.load(player, isForPlayback = true).get()
        assertEquals(listOf(item0, item1), result.mediaItems)
        assertEquals(1, result.startIndex)
        assertEquals(123_456L, result.startPositionMs)
    }

    @Test
    fun whenNotForPlayback_doesNotWaitOnOutstandingPings() {
        val player = mock(Player::class.java)
        `when`(player.mediaItemCount).thenReturn(0)

        var slept = false
        val child0 = mockChild("s0")
        val item0 = mockMediaItem()

        val loader = PlaybackResumptionLoader(
            executor = directExecutor,
            pingsOutstanding = { true },
            sleepMs = { slept = true },
            loadStoredQueue = { listOf(child0) },
            loadLastPlayed = { null },
            mapItems = { listOf(item0) }
        )

        val result = loader.load(player, isForPlayback = false).get()
        assertEquals(listOf(item0), result.mediaItems)
        assertEquals(0, result.startIndex)
        assertEquals(0L, result.startPositionMs)
        assertTrue(!slept)
    }

    @Test
    fun whenForPlaybackAndPingsStayOutstanding_boundsWaitToDeadline() {
        val player = mock(Player::class.java)
        `when`(player.mediaItemCount).thenReturn(0)

        var fakeClock = 1_000L
        var sleepCount = 0
        val child0 = mockChild("s0")
        val item0 = mockMediaItem()

        val loader = PlaybackResumptionLoader(
            executor = directExecutor,
            pingsOutstanding = { true },
            sleepMs = { ms ->
                sleepCount++
                fakeClock += ms
            },
            nowMs = { fakeClock },
            loadStoredQueue = { listOf(child0) },
            loadLastPlayed = { null },
            mapItems = { listOf(item0) },
            maxPingWaitMs = 100L
        )

        val result = loader.load(player, isForPlayback = true).get()
        assertEquals(listOf(item0), result.mediaItems)
        assertEquals(4, sleepCount)
    }

    @Test
    fun whenStoredQueueEmpty_failsFuture() {
        val player = mock(Player::class.java)
        `when`(player.mediaItemCount).thenReturn(0)

        val loader = PlaybackResumptionLoader(
            executor = directExecutor,
            pingsOutstanding = { false },
            loadStoredQueue = { emptyList() }
        )

        try {
            loader.load(player, isForPlayback = true).get()
            fail("Expected ExecutionException when saved queue is empty")
        } catch (e: ExecutionException) {
            assertTrue(e.cause is NoSuchElementException)
        }
    }

    @Test
    fun whenLoaderThrows_failsFutureInsteadOfHanging() {
        val player = mock(Player::class.java)
        `when`(player.mediaItemCount).thenReturn(0)

        val loader = PlaybackResumptionLoader(
            executor = directExecutor,
            pingsOutstanding = { false },
            loadStoredQueue = { throw IllegalStateException("db error") }
        )

        try {
            loader.load(player, isForPlayback = true).get()
            fail("Expected ExecutionException when DB throws")
        } catch (e: ExecutionException) {
            assertTrue(e.cause is IllegalStateException)
        }
    }
}
