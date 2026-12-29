package com.eddyizm.tempus.util

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.datasource.DataSource
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import java.io.IOException
import org.junit.Test
import org.mockito.Mockito.doNothing
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * The fix for #383 is an invariant about which source a period is built from. Looping exposes it,
 * because the player builds the next loop before it releases the finishing one.
 */
class TranscodingMediaSourceTest {

    private val allocator = mock<Allocator>()
    private val periodId = MediaSource.MediaPeriodId(Any())

    private class Child(val source: ProgressiveMediaSource, val period: MediaPeriod)

    private class Factory {
        val children = mutableListOf<Child>()

        val mock: ProgressiveMediaSource.Factory = mock<ProgressiveMediaSource.Factory>().also {
            whenever(it.createMediaSource(any())).thenAnswer {
                val source = mock<ProgressiveMediaSource>()
                val period = mock<MediaPeriod>()
                whenever(source.createPeriod(any(), any(), any())).thenReturn(period)
                children.add(Child(source, period))
                source
            }
        }

        val base get() = children[0]
        val seekChild get() = children[1]
    }

    private fun prepared(
            factory: Factory,
            item: MediaItem = MediaItem.Builder().setMediaId("song-1").build()
    ): TranscodingMediaSource {
        val source = TranscodingMediaSource(item, mock<DataSource.Factory>(), factory.mock)
        source.prepareSource(mock<MediaSource.MediaSourceCaller>(), null, PlayerId.UNSET)
        return source
    }

    /** The composite base class reaches for these while the source is prepared. */
    private fun withAndroidLooper(body: () -> Unit) {
        mockStatic(Looper::class.java).use { looper ->
            looper.`when`<Looper> { Looper.myLooper() }.thenReturn(mock<Looper>())
            mockConstruction(Handler::class.java).use { body() }
        }
    }

    // A transcode the player cannot seek reports an adjusted position of zero, which forces reload.
    private fun seek(period: MediaPeriod, factory: Factory) {
        whenever(factory.base.period.getAdjustedSeekPositionUs(any(), any<SeekParameters>()))
                .thenReturn(0L)
        mockStatic(MusicUtil::class.java).use { music ->
            music.`when`<Uri> { MusicUtil.getStreamUri(any(), any()) }.thenReturn(mock<Uri>())
            period.seekToUs(6_000_000L)
        }
    }

    @Test
    fun everyLoopIsBuiltFromTheOneBaseSource() = withAndroidLooper {
        val factory = Factory()
        val source = prepared(factory)

        source.createPeriod(periodId, allocator, 0)
        source.createPeriod(periodId, allocator, 0)

        assertEquals(1, factory.children.size)
        verify(factory.base.source, times(2)).createPeriod(any(), any(), any())
    }

    @Test
    fun aLoopBuiltAfterASeekStillComesFromTheBaseSource() = withAndroidLooper {
        val factory = Factory()
        val source = prepared(factory)

        seek(source.createPeriod(periodId, allocator, 0), factory)
        source.createPeriod(periodId, allocator, 0)

        assertEquals(2, factory.children.size)
        // The base served the first playthrough and the loop; before the fix the loop came off
        // the seek source instead.
        verify(factory.base.source, times(2)).createPeriod(any(), any(), any())
        verify(factory.seekChild.source, times(1)).createPeriod(any(), any(), any())
    }

    private fun song(uri: Uri, title: String) =
            MediaItem.Builder()
                    .setMediaId("song-1")
                    .setUri(uri)
                    .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build())
                    .build()

    @Test
    fun aChangeToTheDetailsOnlyIsUpdatedInPlace() {
        val uri = mock<Uri>()
        val source = TranscodingMediaSource(song(uri, "a"), mock<DataSource.Factory>(), Factory().mock)

        assertTrue(source.canUpdateMediaItem(song(uri, "b")))
    }

    @Test
    fun aNewStreamAddressIsNotUpdatedInPlace() {
        val source = TranscodingMediaSource(song(mock<Uri>(), "a"), mock<DataSource.Factory>(), Factory().mock)

        assertFalse(source.canUpdateMediaItem(song(mock<Uri>(), "a")))
    }

    @Test
    fun anUpdateIsKeptAndPassedToTheBaseSource() = withAndroidLooper {
        val uri = mock<Uri>()
        val factory = Factory()
        val source = prepared(factory, song(uri, "a"))
        val starred = song(uri, "b")

        source.updateMediaItem(starred)

        assertSame(starred, source.mediaItem)
        verify(factory.base.source).updateMediaItem(starred)
    }

    @Test
    fun preparingAtNonZeroPositionOnUnseekableStreamReloadsWithTimeOffset() = withAndroidLooper {
        val factory = Factory()
        val source = prepared(factory)
        val resumeUs = 125 * C.MICROS_PER_SECOND
        val period = source.createPeriod(periodId, allocator, resumeUs)
        val callback = mock<MediaPeriod.Callback>()
        val baseCallbackCaptor = argumentCaptor<MediaPeriod.Callback>()
        val offsetCallbackCaptor = argumentCaptor<MediaPeriod.Callback>()

        whenever(factory.base.period.getAdjustedSeekPositionUs(resumeUs, SeekParameters.DEFAULT))
                .thenReturn(0L)

        period.prepare(callback, resumeUs)
        verify(factory.base.period).prepare(baseCallbackCaptor.capture(), eq(resumeUs))

        mockStatic(MusicUtil::class.java).use { music ->
            val offsetUri = mock<Uri>()
            music.`when`<Uri> { MusicUtil.getStreamUri("song-1", 125) }.thenReturn(offsetUri)
            baseCallbackCaptor.firstValue.onPrepared(factory.base.period)
            music.verify { MusicUtil.getStreamUri("song-1", 125) }
        }

        assertEquals(2, factory.children.size)
        verify(callback, never()).onPrepared(any())
        verify(factory.seekChild.period).prepare(offsetCallbackCaptor.capture(), eq(0L))

        // Errors during the initial-resume reload must still propagate so ExoPlayer doesn't hang.
        period.maybeThrowPrepareError()
        verify(factory.seekChild.period).maybeThrowPrepareError()

        // Loading requests during initial-resume preparation must forward to ExoPlayer and delegate to the offset child.
        offsetCallbackCaptor.firstValue.onContinueLoadingRequested(factory.seekChild.period)
        verify(callback, times(1)).onContinueLoadingRequested(period)
        val loadingInfoCaptor = argumentCaptor<LoadingInfo>()
        whenever(factory.seekChild.period.continueLoading(loadingInfoCaptor.capture())).thenReturn(true)
        val loadingInfo = LoadingInfo.Builder().setPlaybackPositionUs(resumeUs).build()
        assertTrue(period.continueLoading(loadingInfo))
        assertEquals(0L, loadingInfoCaptor.firstValue.playbackPositionUs)

        offsetCallbackCaptor.firstValue.onPrepared(factory.seekChild.period)
        verify(callback, times(1)).onPrepared(period)
        verify(callback, times(1)).onContinueLoadingRequested(period)

        whenever(factory.seekChild.period.selectTracks(any(), any(), any(), any(), eq(0L)))
                .thenReturn(0L)
        val selectedPos = period.selectTracks(
                arrayOfNulls<ExoTrackSelection>(1),
                BooleanArray(1),
                arrayOfNulls<SampleStream>(1),
                BooleanArray(1),
                resumeUs
        )
        assertEquals(resumeUs, selectedPos)
        verify(factory.seekChild.period).selectTracks(any(), any(), any(), any(), eq(0L))
    }

    @Test
    fun preparingAtNonZeroPositionOnSeekableStreamDoesNotReload() = withAndroidLooper {
        val factory = Factory()
        val source = prepared(factory)
        val resumeUs = 60 * C.MICROS_PER_SECOND
        val period = source.createPeriod(periodId, allocator, resumeUs)
        val callback = mock<MediaPeriod.Callback>()
        val baseCallbackCaptor = argumentCaptor<MediaPeriod.Callback>()

        whenever(factory.base.period.getAdjustedSeekPositionUs(resumeUs, SeekParameters.DEFAULT))
                .thenReturn(resumeUs)

        period.prepare(callback, resumeUs)
        verify(factory.base.period).prepare(baseCallbackCaptor.capture(), eq(resumeUs))
        baseCallbackCaptor.firstValue.onPrepared(factory.base.period)

        assertEquals(1, factory.children.size)
        verify(callback, times(1)).onPrepared(period)
    }

    @Test
    fun preparingUnderOneSecondDoesNotReload() = withAndroidLooper {
        val factory = Factory()
        val source = prepared(factory)
        val resumeUs = 500_000L
        val period = source.createPeriod(periodId, allocator, resumeUs)
        val callback = mock<MediaPeriod.Callback>()
        val baseCallbackCaptor = argumentCaptor<MediaPeriod.Callback>()

        whenever(factory.base.period.getAdjustedSeekPositionUs(resumeUs, SeekParameters.DEFAULT))
                .thenReturn(0L)

        period.prepare(callback, resumeUs)
        verify(factory.base.period).prepare(baseCallbackCaptor.capture(), eq(resumeUs))
        baseCallbackCaptor.firstValue.onPrepared(factory.base.period)

        assertEquals(1, factory.children.size)
        verify(callback, times(1)).onPrepared(period)
    }

    @Test
    fun seekAfterPreparedRestoresTracksAndNotifiesContinueLoadingWithoutReNotifyingPrepared() = withAndroidLooper {
        val factory = Factory()
        val source = prepared(factory)
        val period = source.createPeriod(periodId, allocator, 0L)
        val callback = mock<MediaPeriod.Callback>()
        val baseCallbackCaptor = argumentCaptor<MediaPeriod.Callback>()
        val seekCallbackCaptor = argumentCaptor<MediaPeriod.Callback>()

        period.prepare(callback, 0L)
        verify(factory.base.period).prepare(baseCallbackCaptor.capture(), eq(0L))
        baseCallbackCaptor.firstValue.onPrepared(factory.base.period)
        verify(callback, times(1)).onPrepared(period)

        val selection = mock<ExoTrackSelection>()
        val baseStream = mock<SampleStream>()
        whenever(factory.base.period.selectTracks(any(), any(), any(), any(), eq(0L))).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            val streams = it.arguments[2] as Array<SampleStream?>
            streams[0] = baseStream
            0L
        }
        period.selectTracks(
                arrayOf(selection),
                booleanArrayOf(false),
                arrayOfNulls<SampleStream>(1),
                BooleanArray(1),
                0L
        )

        seek(period, factory)
        verify(factory.seekChild.period).prepare(seekCallbackCaptor.capture(), eq(0L))
        seekCallbackCaptor.firstValue.onPrepared(factory.seekChild.period)

        verify(factory.seekChild.period).selectTracks(any(), any(), any(), any(), eq(0L))
        verify(callback, times(1)).onContinueLoadingRequested(period)
        verify(callback, times(1)).onPrepared(period)
    }

    private fun fakeSampleStream(vararg sampleTimesUs: Long): SampleStream {
        var index = 0
        return object : SampleStream {
            override fun isReady(): Boolean = index < sampleTimesUs.size
            override fun maybeThrowError() {}
            override fun readData(
                    formatHolder: FormatHolder,
                    buffer: DecoderInputBuffer,
                    readFlags: Int
            ): Int {
                if (index >= sampleTimesUs.size) return C.RESULT_NOTHING_READ
                buffer.timeUs = sampleTimesUs[index]
                if ((readFlags and SampleStream.FLAG_PEEK) == 0) {
                    index++
                }
                return C.RESULT_BUFFER_READ
            }
            override fun skipData(positionUs: Long): Int = 0
        }
    }

    private fun bindSingleStream(childPeriod: MediaPeriod, childStream: SampleStream, expectedPosUs: Long = 0L) {
        whenever(childPeriod.selectTracks(any(), any(), any(), any(), eq(expectedPosUs))).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            val streams = it.arguments[2] as Array<SampleStream?>
            streams[0] = childStream
            expectedPosUs
        }
    }

    @Test
    fun deferredRetryReloadsAtLastDeliveredTimeOffsetAndDropsOverlappingSamples() = withAndroidLooper {
        val factory = Factory()
        val source = prepared(factory)
        val period = source.createPeriod(periodId, allocator, 0L)
        val callback = mock<MediaPeriod.Callback>()
        val baseCallbackCaptor = argumentCaptor<MediaPeriod.Callback>()
        val reloadCallbackCaptor = argumentCaptor<MediaPeriod.Callback>()

        period.prepare(callback, 0L)
        verify(factory.base.period).prepare(baseCallbackCaptor.capture(), eq(0L))
        baseCallbackCaptor.firstValue.onPrepared(factory.base.period)

        // Base child delivers samples up to 125.840s; peek at 130s must NOT advance watermark.
        bindSingleStream(factory.base.period, fakeSampleStream(125_840_000L, 130_000_000L))
        val streams = arrayOfNulls<SampleStream>(1)
        period.selectTracks(arrayOf(mock<ExoTrackSelection>()), booleanArrayOf(false), streams, BooleanArray(1), 0L)

        val holder = FormatHolder()
        val buf = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED)
        assertEquals(C.RESULT_BUFFER_READ, streams[0]!!.readData(holder, buf, 0))
        assertEquals(125_840_000L, buf.timeUs)
        // Peek next sample: should not move watermark to 130s
        assertEquals(C.RESULT_BUFFER_READ, streams[0]!!.readData(holder, buf, SampleStream.FLAG_PEEK))
        assertEquals(130_000_000L, buf.timeUs)

        // Child signals deferred retry discontinuity at 0L
        whenever(factory.base.period.readDiscontinuity()).thenReturn(0L)
        mockStatic(MusicUtil::class.java).use { music ->
            music.`when`<Uri> { MusicUtil.getStreamUri("song-1", 125) }.thenReturn(mock<Uri>())
            assertEquals(C.TIME_UNSET, period.readDiscontinuity())
            music.verify { MusicUtil.getStreamUri("song-1", 125) }
        }
        assertEquals(2, factory.children.size)
        verify(factory.seekChild.period).prepare(reloadCallbackCaptor.capture(), eq(0L))

        // Prepare failure during reload propagates through wrapper maybeThrowError()
        val ioError = IOException("network down")
        doThrow(ioError).`when`(factory.seekChild.period).maybeThrowPrepareError()
        assertThrows(IOException::class.java) { streams[0]!!.maybeThrowError() }
        doNothing().`when`(factory.seekChild.period).maybeThrowPrepareError()
        // Replacement child starts at timeOffset=125s with child timestamps 0.0s, 0.840s, 0.860s
        bindSingleStream(factory.seekChild.period, fakeSampleStream(0L, 840_000L, 860_000L))
        reloadCallbackCaptor.firstValue.onPrepared(factory.seekChild.period)
        verify(callback, times(1)).onContinueLoadingRequested(period)

        // Peek immediately after replacement preparation skips overlapping samples consistently
        // without consuming the first valid sample (125.860s).
        assertEquals(C.RESULT_BUFFER_READ, streams[0]!!.readData(holder, buf, SampleStream.FLAG_PEEK))
        assertEquals(125_860_000L, buf.timeUs)
        // Consuming read now returns that same 125.860s sample.
        assertEquals(C.RESULT_BUFFER_READ, streams[0]!!.readData(holder, buf, 0))
        assertEquals(125_860_000L, buf.timeUs)
    }

    @Test
    fun explicitSeekToZeroDoesNotInterceptSubsequentZeroDiscontinuity() = withAndroidLooper {
        val factory = Factory()
        val source = prepared(factory)
        val period = source.createPeriod(periodId, allocator, 0L)
        val callback = mock<MediaPeriod.Callback>()
        val baseCallbackCaptor = argumentCaptor<MediaPeriod.Callback>()

        period.prepare(callback, 0L)
        verify(factory.base.period).prepare(baseCallbackCaptor.capture(), eq(0L))
        baseCallbackCaptor.firstValue.onPrepared(factory.base.period)

        bindSingleStream(factory.base.period, fakeSampleStream(30_000_000L))
        val streams = arrayOfNulls<SampleStream>(1)
        period.selectTracks(arrayOf(mock<ExoTrackSelection>()), booleanArrayOf(false), streams, BooleanArray(1), 0L)
        val buf = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED)
        streams[0]!!.readData(FormatHolder(), buf, 0)

        whenever(factory.base.period.seekToUs(0L)).thenReturn(0L)
        assertEquals(0L, period.seekToUs(0L))

        whenever(factory.base.period.readDiscontinuity()).thenReturn(0L)
        assertEquals(0L, period.readDiscontinuity())
        assertEquals(1, factory.children.size)
    }

    @Test
    fun seekToZeroWhileAutomaticReloadIsPendingSupersedesReloadWithoutCrashing() = withAndroidLooper {
        val factory = Factory()
        val source = prepared(factory)
        val period = source.createPeriod(periodId, allocator, 0L)
        val callback = mock<MediaPeriod.Callback>()
        val baseCallbackCaptor = argumentCaptor<MediaPeriod.Callback>()
        val autoReloadCallbackCaptor = argumentCaptor<MediaPeriod.Callback>()
        val userSeekCallbackCaptor = argumentCaptor<MediaPeriod.Callback>()

        period.prepare(callback, 0L)
        verify(factory.base.period).prepare(baseCallbackCaptor.capture(), eq(0L))
        baseCallbackCaptor.firstValue.onPrepared(factory.base.period)

        bindSingleStream(factory.base.period, fakeSampleStream(45_000_000L))
        val streams = arrayOfNulls<SampleStream>(1)
        period.selectTracks(arrayOf(mock<ExoTrackSelection>()), booleanArrayOf(false), streams, BooleanArray(1), 0L)
        streams[0]!!.readData(FormatHolder(), DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED), 0)

        // Trigger automatic deferred-retry reload
        whenever(factory.base.period.readDiscontinuity()).thenReturn(0L)
        mockStatic(MusicUtil::class.java).use { music ->
            music.`when`<Uri> { MusicUtil.getStreamUri(any(), any()) }.thenReturn(mock<Uri>())
            assertEquals(C.TIME_UNSET, period.readDiscontinuity())
            verify(factory.children[1].period).prepare(autoReloadCallbackCaptor.capture(), eq(0L))

            // User seeks to 0 while child[1] is still unprepared: must not call getAdjustedSeekPositionUs on child[1]
            assertEquals(0L, period.seekToUs(0L))
            verify(factory.children[1].period, never()).getAdjustedSeekPositionUs(any(), any())
            music.verify { MusicUtil.getStreamUri("song-1", 0) }
        }
        assertEquals(3, factory.children.size)
        verify(factory.children[2].period).prepare(userSeekCallbackCaptor.capture(), eq(0L))

        // Stale onPrepared from superseded child[1] must be ignored
        autoReloadCallbackCaptor.firstValue.onPrepared(factory.children[1].period)
        verify(factory.children[1].period, never()).selectTracks(any(), any(), any(), any(), any())

        // Active child[2] prepares and restores tracks
        bindSingleStream(factory.children[2].period, fakeSampleStream(0L))
        userSeekCallbackCaptor.firstValue.onPrepared(factory.children[2].period)
        verify(factory.children[2].period).selectTracks(any(), any(), any(), any(), eq(0L))
    }

    @Test
    fun deferredRetryCapSurfacesErrorInsteadOfRestartingFromZero() = withAndroidLooper {
        val factory = Factory()
        val source = prepared(factory)
        val resumeUs = 60_000_000L
        val period = source.createPeriod(periodId, allocator, resumeUs)
        val callback = mock<MediaPeriod.Callback>()
        val baseCallbackCaptor = argumentCaptor<MediaPeriod.Callback>()
        val cb1 = argumentCaptor<MediaPeriod.Callback>()
        val cb2 = argumentCaptor<MediaPeriod.Callback>()
        val cb3 = argumentCaptor<MediaPeriod.Callback>()

        whenever(factory.base.period.getAdjustedSeekPositionUs(resumeUs, SeekParameters.DEFAULT)).thenReturn(0L)
        period.prepare(callback, resumeUs)
        verify(factory.base.period).prepare(baseCallbackCaptor.capture(), eq(resumeUs))

        mockStatic(MusicUtil::class.java).use { music ->
            music.`when`<Uri> { MusicUtil.getStreamUri(any(), any()) }.thenReturn(mock<Uri>())
            // Initial resume reload to 60s -> child[1]
            baseCallbackCaptor.firstValue.onPrepared(factory.base.period)
            verify(factory.children[1].period).prepare(cb1.capture(), eq(0L))
            cb1.firstValue.onPrepared(factory.children[1].period)

            bindSingleStream(factory.children[1].period, fakeSampleStream(10_000_000L))
            val streams = arrayOfNulls<SampleStream>(1)
            period.selectTracks(arrayOf(mock<ExoTrackSelection>()), booleanArrayOf(false), streams, BooleanArray(1), resumeUs)
            val holder = FormatHolder()
            val buf = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED)
            // Delivers 60s + 10s = 70s
            assertEquals(C.RESULT_BUFFER_READ, streams[0]!!.readData(holder, buf, 0))
            assertEquals(70_000_000L, buf.timeUs)

            // 1st deferred retry -> child[2] at 70s
            whenever(factory.children[1].period.readDiscontinuity()).thenReturn(0L)
            assertEquals(C.TIME_UNSET, period.readDiscontinuity())
            verify(factory.children[2].period).prepare(cb2.capture(), eq(0L))
            bindSingleStream(factory.children[2].period, fakeSampleStream(5_000_000L))
            cb2.firstValue.onPrepared(factory.children[2].period)
            assertEquals(C.RESULT_BUFFER_READ, streams[0]!!.readData(holder, buf, 0))
            assertEquals(75_000_000L, buf.timeUs)

            // 2nd deferred retry -> child[3] at 75s
            whenever(factory.children[2].period.readDiscontinuity()).thenReturn(0L)
            assertEquals(C.TIME_UNSET, period.readDiscontinuity())
            verify(factory.children[3].period).prepare(cb3.capture(), eq(0L))
            bindSingleStream(factory.children[3].period, fakeSampleStream(5_000_000L))
            cb3.firstValue.onPrepared(factory.children[3].period)
            assertEquals(C.RESULT_BUFFER_READ, streams[0]!!.readData(holder, buf, 0))
            assertEquals(80_000_000L, buf.timeUs)

            // 3rd deferred retry exceeds cap: does not create a 5th child and surfaces IOException
            whenever(factory.children[3].period.readDiscontinuity()).thenReturn(0L)
            assertEquals(C.TIME_UNSET, period.readDiscontinuity())
            assertEquals(4, factory.children.size)
            assertFalse(streams[0]!!.isReady)

            // Track reselection between cap exhaustion and maybeThrowError() must not delegate
            // inconsistent state to the child period.
            val reselectStreams = arrayOf<SampleStream?>(streams[0])
            period.selectTracks(
                arrayOf(mock<ExoTrackSelection>()),
                booleanArrayOf(true),
                reselectStreams,
                BooleanArray(1),
                80_000_000L
            )
            verify(factory.children[3].period, times(1)).selectTracks(any(), any(), any(), any(), any())
            assertThrows(IOException::class.java) { reselectStreams[0]!!.maybeThrowError() }
        }
    }

    @Test
    fun subSecondInterruptionsAfterAutomaticRecoveryStillEnforceRetryCap() = withAndroidLooper {
        val factory = Factory()
        val source = prepared(factory)
        val period = source.createPeriod(periodId, allocator, 0L)
        val callback = mock<MediaPeriod.Callback>()
        val baseCb = argumentCaptor<MediaPeriod.Callback>()
        val cb1 = argumentCaptor<MediaPeriod.Callback>()
        val cb2 = argumentCaptor<MediaPeriod.Callback>()

        period.prepare(callback, 0L)
        verify(factory.base.period).prepare(baseCb.capture(), eq(0L))
        baseCb.firstValue.onPrepared(factory.base.period)

        bindSingleStream(factory.base.period, fakeSampleStream(125_840_000L))
        val streams = arrayOfNulls<SampleStream>(1)
        period.selectTracks(arrayOf(mock<ExoTrackSelection>()), booleanArrayOf(false), streams, BooleanArray(1), 0L)
        val holder = FormatHolder()
        val buf = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED)
        assertEquals(C.RESULT_BUFFER_READ, streams[0]!!.readData(holder, buf, 0))
        assertEquals(125_840_000L, buf.timeUs)

        mockStatic(MusicUtil::class.java).use { music ->
            music.`when`<Uri> { MusicUtil.getStreamUri(any(), any()) }.thenReturn(mock<Uri>())
            // 1st deferred retry at 125.840s -> child[1] at timeOffset=125s
            whenever(factory.base.period.readDiscontinuity()).thenReturn(0L)
            assertEquals(C.TIME_UNSET, period.readDiscontinuity())
            verify(factory.children[1].period).prepare(cb1.capture(), eq(0L))
            bindSingleStream(factory.children[1].period, fakeSampleStream(860_000L))
            cb1.firstValue.onPrepared(factory.children[1].period)
            // Replacement only delivers 125.860s (< 125s + 1s threshold) before dropping again!
            assertEquals(C.RESULT_BUFFER_READ, streams[0]!!.readData(holder, buf, 0))
            assertEquals(125_860_000L, buf.timeUs)

            // 2nd deferred retry must STILL be intercepted (< 1s progress in replacement)
            whenever(factory.children[1].period.readDiscontinuity()).thenReturn(0L)
            assertEquals(C.TIME_UNSET, period.readDiscontinuity())
            verify(factory.children[2].period).prepare(cb2.capture(), eq(0L))
            bindSingleStream(factory.children[2].period, fakeSampleStream(880_000L))
            cb2.firstValue.onPrepared(factory.children[2].period)
            assertEquals(C.RESULT_BUFFER_READ, streams[0]!!.readData(holder, buf, 0))
            assertEquals(125_880_000L, buf.timeUs)

            // 3rd deferred retry (< 1s progress) must hit cap and surface IOException, not rewind to 125s
            whenever(factory.children[2].period.readDiscontinuity()).thenReturn(0L)
            assertEquals(C.TIME_UNSET, period.readDiscontinuity())
            assertEquals(3, factory.children.size)
            assertThrows(IOException::class.java) { streams[0]!!.maybeThrowError() }
        }
    }

    @Test
    fun selectTracksDuringPendingReloadDefersUntilChildPrepared() = withAndroidLooper {
        val factory = Factory()
        val source = prepared(factory)
        val period = source.createPeriod(periodId, allocator, 0L)
        val callback = mock<MediaPeriod.Callback>()
        val baseCb = argumentCaptor<MediaPeriod.Callback>()
        val reloadCb = argumentCaptor<MediaPeriod.Callback>()

        period.prepare(callback, 0L)
        verify(factory.base.period).prepare(baseCb.capture(), eq(0L))
        baseCb.firstValue.onPrepared(factory.base.period)

        bindSingleStream(factory.base.period, fakeSampleStream(30_840_000L))
        val streams = arrayOfNulls<SampleStream>(2)
        val sel0 = mock<ExoTrackSelection>()
        period.selectTracks(arrayOf(sel0, null), booleanArrayOf(false, false), streams, BooleanArray(2), 0L)
        streams[0]!!.readData(FormatHolder(), DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED), 0)
        // Start automatic reload -> child[1] is unprepared
        whenever(factory.base.period.readDiscontinuity()).thenReturn(0L)
        mockStatic(MusicUtil::class.java).use { music ->
            music.`when`<Uri> { MusicUtil.getStreamUri(any(), any()) }.thenReturn(mock<Uri>())
            assertEquals(C.TIME_UNSET, period.readDiscontinuity())
        }
        verify(factory.children[1].period).prepare(reloadCb.capture(), eq(0L))

        // Reselect tracks while child[1] is still unprepared: retain slot 0, add slot 1
        val sel1 = mock<ExoTrackSelection>()
        val resetFlags = BooleanArray(2)
        val originalWrapper0 = streams[0]
        assertEquals(30_000_000L, period.selectTracks(arrayOf(sel0, sel1), booleanArrayOf(true, false), streams, resetFlags, 30_000_000L))
        verify(factory.children[1].period, never()).selectTracks(any(), any(), any(), any(), any())
        assertSame(originalWrapper0, streams[0])
        assertFalse(resetFlags[0])
        assertTrue(streams[1] != null)
        assertTrue(resetFlags[1])

        // Once child[1] prepares, restoreTracks() binds both latest selections with independent
        // overlap cutoffs (30.840s -> server timeOffset=30s).
        val childStream0 = fakeSampleStream(0L, 860_000L)
        val childStream1 = fakeSampleStream(0L, 840_000L, 900_000L)
        whenever(factory.children[1].period.selectTracks(any(), any(), any(), any(), eq(0L))).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            val out = it.arguments[2] as Array<SampleStream?>
            out[0] = childStream0
            out[1] = childStream1
            0L
        }
        reloadCb.firstValue.onPrepared(factory.children[1].period)
        verify(factory.children[1].period, times(1)).selectTracks(any(), any(), any(), any(), eq(0L))
        assertTrue(streams[0]!!.isReady)
        assertTrue(streams[1]!!.isReady)

        // Consuming stream 0's first valid sample (30.860s) must NOT clear stream 1's cutoff.
        val holder = FormatHolder()
        val buf = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED)
        assertEquals(C.RESULT_BUFFER_READ, streams[0]!!.readData(holder, buf, 0))
        assertEquals(30_860_000L, buf.timeUs)

        // Post-preparation reselection replacing stream 1's child before its first valid read
        // must preserve stream 1's outstanding overlap cutoff.
        val replacementChildStream1 = fakeSampleStream(0L, 840_000L, 900_000L)
        whenever(factory.children[1].period.selectTracks(any(), any(), any(), any(), any())).thenAnswer {
            @Suppress("UNCHECKED_CAST")
            val out = it.arguments[2] as Array<SampleStream?>
            out[0] = childStream0
            out[1] = replacementChildStream1
            0L
        }
        period.selectTracks(arrayOf(sel0, sel1), booleanArrayOf(true, false), streams, BooleanArray(2), 30_860_000L)

        // Replaced stream 1 still drops 30.000s and 30.840s on peek and consuming read, returning 30.900s.
        assertEquals(C.RESULT_BUFFER_READ, streams[1]!!.readData(holder, buf, SampleStream.FLAG_PEEK))
        assertEquals(30_900_000L, buf.timeUs)
        assertEquals(C.RESULT_BUFFER_READ, streams[1]!!.readData(holder, buf, 0))
        assertEquals(30_900_000L, buf.timeUs)
    }
}
