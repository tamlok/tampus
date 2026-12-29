package com.eddyizm.tempus.util

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.datasource.DataSource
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
import org.junit.Test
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
}
