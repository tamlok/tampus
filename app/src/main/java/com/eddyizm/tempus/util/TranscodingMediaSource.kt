package com.eddyizm.tempus.util
import android.util.Log

import androidx.annotation.GuardedBy
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.CompositeMediaSource
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import java.io.IOException

@OptIn(UnstableApi::class)
class TranscodingMediaSource(
        mediaItem: MediaItem,
        private val dataSourceFactory: DataSource.Factory,
        private val progressiveMediaSourceFactory: ProgressiveMediaSource.Factory
) : CompositeMediaSource<Int>() {

    @GuardedBy("this")
    private var mediaItem: MediaItem = mediaItem

    private var durationUs: Long = C.TIME_UNSET

    // One child for the whole track, prepared once and kept until the source is released. Every
    // period starts from it, so a repeat one loop never starts from a seeked stream. A seek gets
    // its own child, owned by the period that seeked. See #383.
    private var baseSource: MediaSource? = null
    private var nextSeekChildId = BASE_CHILD_ID + 1

    init {
        val extras = mediaItem.mediaMetadata.extras
        val uri = mediaItem.localConfiguration?.uri
        val isLocal = uri?.scheme == "content" || uri?.scheme == "file"

        // Only apply the override if it's NOT a local file
        if (!isLocal && extras != null && extras.containsKey("duration")) {
            val seconds = extras.getInt("duration")
            if (seconds > 0) {
                durationUs = Util.msToUs(seconds * 1000L)
            }
        }
    }

    @Synchronized
    override fun getMediaItem() = mediaItem

    override fun canUpdateMediaItem(mediaItem: MediaItem): Boolean {
        val current = getMediaItem().localConfiguration ?: return false
        val next = mediaItem.localConfiguration ?: return false
        return next.uri == current.uri &&
                next.imageDurationMs == current.imageDurationMs &&
                next.customCacheKey == current.customCacheKey
    }

    override fun updateMediaItem(mediaItem: MediaItem) {
        synchronized(this) { this.mediaItem = mediaItem }
        baseSource?.updateMediaItem(mediaItem)
    }

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        super.prepareSourceInternal(mediaTransferListener)
        val source = progressiveMediaSourceFactory.createMediaSource(getMediaItem())
        // Assigned before the child is prepared, because the first timeline refresh can call
        // createPeriod through the player's masking source before this method returns.
        baseSource = source
        prepareChildSource(BASE_CHILD_ID, source)
    }

    override fun releaseSourceInternal() {
        super.releaseSourceInternal()
        baseSource = null
    }

    override fun onChildSourceInfoRefreshed(
            childSourceId: Int?,
            mediaSource: MediaSource,
            newTimeline: Timeline
    ) {
        // A seek child streams from an offset, so its window is only the remainder of the track.
        // Only the base child describes the whole track.
        if (childSourceId != BASE_CHILD_ID) return
        val timeline =
                if (durationUs != C.TIME_UNSET) {
                    DurationOverridingTimeline(newTimeline, durationUs)
                } else {
                    newTimeline
                }
        refreshSourceInfo(timeline)
    }

    override fun createPeriod(
            id: MediaSource.MediaPeriodId,
            allocator: Allocator,
            startPositionUs: Long
    ): MediaPeriod {
        val source = baseSource ?: throw IllegalStateException("Source not ready")
        val childPeriod = source.createPeriod(id, allocator, startPositionUs)
        return TranscodingMediaPeriod(childPeriod, source, id, allocator)
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        (mediaPeriod as TranscodingMediaPeriod).release()
    }

    override fun getMediaPeriodIdForChildMediaPeriodId(
            childSourceId: Int?,
            mediaPeriodId: MediaSource.MediaPeriodId
    ) = mediaPeriodId

    private inner class TranscodingMediaPeriod(
            private var currentPeriod: MediaPeriod,
            private var source: MediaSource,
            private val id: MediaSource.MediaPeriodId,
            private val allocator: Allocator
    ) : MediaPeriod, MediaPeriod.Callback {

        private var localCallback: MediaPeriod.Callback? = null
        internal var currentOffsetUs: Long = 0
        private var isReloading = false
        private var hasNotifiedPrepared = false
        private var pendingInitialSeekUs: Long = C.TIME_UNSET
        private var seekChildId: Int? = null
        private var lastDeliveredPositionUs: Long = 0L
        private var minAllowedSampleTimeUs: Long = C.TIME_UNSET
        private var deferredRetryReloadCount: Int = 0
        private var pendingDeferredRetryError: IOException? = null
        private var lastSelections: Array<out ExoTrackSelection?>? = null
        private var lastMayRetainStreamFlags: BooleanArray? = null
        private var activeWrappers: Array<OffsetSampleStream?> = emptyArray()

        fun release() {
            source.releasePeriod(currentPeriod)
            seekChildId?.let { releaseChildSource(it) }
            seekChildId = null
        }

        override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
            localCallback = callback
            pendingInitialSeekUs = if (positionUs >= C.MICROS_PER_SECOND) positionUs else C.TIME_UNSET
            currentPeriod.prepare(this, positionUs)
        }

        override fun maybeThrowPrepareError() {
            if (!isReloading || !hasNotifiedPrepared) currentPeriod.maybeThrowPrepareError()
        }

        override fun getTrackGroups() = currentPeriod.trackGroups

        override fun getStreamKeys(trackSelections: MutableList<ExoTrackSelection>) =
                currentPeriod.getStreamKeys(trackSelections)

        override fun selectTracks(
                selections: Array<out ExoTrackSelection?>,
                mayRetainStreamFlags: BooleanArray,
                streams: Array<SampleStream?>,
                streamResetFlags: BooleanArray,
                positionUs: Long
        ): Long {
            lastSelections = selections.copyOf()
            lastMayRetainStreamFlags = mayRetainStreamFlags.copyOf()

            if (isReloading || pendingDeferredRetryError != null) {
                val newWrappers = arrayOfNulls<OffsetSampleStream>(streams.size)
                for (i in streams.indices) {
                    if (selections[i] == null) {
                        streams[i] = null
                    } else {
                        val existing = streams[i] as? OffsetSampleStream
                        if (existing != null && mayRetainStreamFlags[i]) {
                            existing.childStream = null
                            newWrappers[i] = existing
                        } else {
                            val wrapper = OffsetSampleStream(null)
                            newWrappers[i] = wrapper
                            streams[i] = wrapper
                            streamResetFlags[i] = true
                        }
                    }
                }
                activeWrappers = newWrappers
                return positionUs
            }

            val childStreams = arrayOfNulls<SampleStream>(streams.size)
            streams.forEachIndexed { i, stream ->
                childStreams[i] = (stream as? OffsetSampleStream)?.childStream
            }

            val startPos =
                    currentPeriod.selectTracks(
                            selections,
                            mayRetainStreamFlags,
                            childStreams,
                            streamResetFlags,
                            positionUs - currentOffsetUs
                    )

            val newWrappers = arrayOfNulls<OffsetSampleStream>(streams.size)
            for (i in streams.indices) {
                val child = childStreams[i]
                if (child == null) {
                    streams[i] = null
                } else {
                    val existingWrapper = streams[i] as? OffsetSampleStream
                    if (existingWrapper != null && existingWrapper.childStream === child) {
                        newWrappers[i] = existingWrapper
                    } else {
                        val inheritedCutoff = existingWrapper?.dropUpToUs ?: C.TIME_UNSET
                        val wrapper = OffsetSampleStream(child, inheritedCutoff)
                        newWrappers[i] = wrapper
                        streams[i] = wrapper
                    }
                }
            }
            activeWrappers = newWrappers

            return startPos + currentOffsetUs
        }

        override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {
            if (!isReloading) {
                currentPeriod.discardBuffer(positionUs - currentOffsetUs, toKeyframe)
            }
        }

        override fun readDiscontinuity(): Long {
            if (isReloading || pendingDeferredRetryError != null) return C.TIME_UNSET
            val discontinuity = currentPeriod.readDiscontinuity()
            if (discontinuity == C.TIME_UNSET) return C.TIME_UNSET

            // Media3's ProgressiveMediaPeriod triggers a deferred retry from byte 0 (discontinuity == 0)
            // when a chunked unknown-length transcode drops mid-stream and the buffered samples drain.
            // Intercept it and reload via OpenSubsonic timeOffset at the last delivered position
            // instead of silently restarting the track from 0:00.
            val shouldInterceptDeferredRetry = discontinuity == 0L &&
                hasNotifiedPrepared &&
                (deferredRetryReloadCount > 0 ||
                    lastDeliveredPositionUs >= currentOffsetUs + DEFERRED_RETRY_RESUME_THRESHOLD_US)
            if (shouldInterceptDeferredRetry) {
                if (deferredRetryReloadCount < MAX_DEFERRED_RETRY_RELOADS) {
                    deferredRetryReloadCount++
                    Log.w(
                        TAG,
                        "Intercepted mid-stream deferred retry for ${getMediaItem().mediaId}; " +
                            "reloading at ${Util.usToMs(lastDeliveredPositionUs)}ms " +
                            "(attempt $deferredRetryReloadCount/$MAX_DEFERRED_RETRY_RELOADS)"
                    )
                    reloadSource(lastDeliveredPositionUs, dropUpToUs = lastDeliveredPositionUs)
                    return C.TIME_UNSET
                } else {
                    Log.w(
                        TAG,
                        "Mid-stream deferred retry cap reached for ${getMediaItem().mediaId}; " +
                            "surfacing error instead of restarting from 0:00"
                    )
                    pendingDeferredRetryError = IOException(
                        "Transcoded stream interrupted repeatedly; retry limit reached"
                    )
                    return C.TIME_UNSET
                }
            }
            return discontinuity + currentOffsetUs
        }

        override fun seekToUs(positionUs: Long): Long {
            lastDeliveredPositionUs = positionUs
            minAllowedSampleTimeUs = C.TIME_UNSET
            activeWrappers.forEach { it?.dropUpToUs = C.TIME_UNSET }
            deferredRetryReloadCount = 0
            pendingDeferredRetryError = null

            if (isReloading) {
                reloadSource(positionUs)
                return positionUs
            }

            if (positionUs == 0L && currentOffsetUs == 0L) {
                return currentPeriod.seekToUs(positionUs)
            }

            // Don't reload the source if we can already seek to the desired position. This can
            // occur if the music server decided to direct play instead of transcoding.
            if (currentPeriod.getAdjustedSeekPositionUs(positionUs, SeekParameters.DEFAULT) != 0L) {
                return currentPeriod.seekToUs(positionUs)
            }

            reloadSource(positionUs)
            return positionUs
        }

        override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters) =
                positionUs

        override fun getBufferedPositionUs(): Long {
            if (isReloading) return currentOffsetUs
            val buffered = currentPeriod.bufferedPositionUs
            if (buffered == C.TIME_END_OF_SOURCE) return C.TIME_END_OF_SOURCE
            return if (buffered == C.TIME_UNSET) C.TIME_UNSET else buffered + currentOffsetUs
        }

        override fun getNextLoadPositionUs(): Long {
            if (isReloading) return C.TIME_UNSET
            val next = currentPeriod.nextLoadPositionUs
            if (next == C.TIME_END_OF_SOURCE) return C.TIME_END_OF_SOURCE
            return if (next == C.TIME_UNSET) C.TIME_UNSET else next + currentOffsetUs
        }

        override fun reevaluateBuffer(positionUs: Long) {
            if (!isReloading) currentPeriod.reevaluateBuffer(positionUs - currentOffsetUs)
        }

        override fun continueLoading(isLoading: LoadingInfo): Boolean {
            if (isReloading && hasNotifiedPrepared) return false
            val builder = isLoading.buildUpon()
            builder.setPlaybackPositionUs(isLoading.playbackPositionUs - currentOffsetUs)
            return currentPeriod.continueLoading(builder.build())
        }

        override fun isLoading() = isReloading || currentPeriod.isLoading

        override fun onPrepared(mediaPeriod: MediaPeriod) {
            if (mediaPeriod != currentPeriod) return
            if (isReloading) {
                isReloading = false
                if (hasNotifiedPrepared) {
                    restoreTracks()
                    localCallback?.onContinueLoadingRequested(this)
                } else {
                    hasNotifiedPrepared = true
                    localCallback?.onPrepared(this)
                }
            } else {
                val initialSeekUs = pendingInitialSeekUs
                pendingInitialSeekUs = C.TIME_UNSET
                if (initialSeekUs != C.TIME_UNSET &&
                    currentPeriod.getAdjustedSeekPositionUs(initialSeekUs, SeekParameters.DEFAULT) == 0L
                ) {
                    reloadSource(initialSeekUs)
                    return
                }
                hasNotifiedPrepared = true
                localCallback?.onPrepared(this)
            }
        }

        override fun onContinueLoadingRequested(source: MediaPeriod) {
            if (source != currentPeriod) return
            if (!isReloading || !hasNotifiedPrepared) localCallback?.onContinueLoadingRequested(this)
        }

        private fun reloadSource(positionUs: Long, dropUpToUs: Long = C.TIME_UNSET) {
            isReloading = true
            val seconds = Util.usToMs(positionUs) / 1000
            // Server timeOffset is whole seconds, so child sample timestamps always start at
            // seconds * 1_000_000 regardless of whether the reload came from seek/resume or retry.
            currentOffsetUs = seconds * C.MICROS_PER_SECOND
            minAllowedSampleTimeUs = dropUpToUs

            activeWrappers.forEach { it?.childStream = null }

            source.releasePeriod(currentPeriod)
            seekChildId?.let { releaseChildSource(it) }

            val item = getMediaItem()
            val newUri = MusicUtil.getStreamUri(item.mediaId, seconds.toInt())
            val newMediaItem = item.buildUpon().setUri(newUri).build()

            val newSource = progressiveMediaSourceFactory.createMediaSource(newMediaItem)

            val childId = nextSeekChildId++
            seekChildId = childId
            source = newSource
            prepareChildSource(childId, newSource)

            val newPeriod = newSource.createPeriod(id, allocator, 0)
            currentPeriod = newPeriod
            newPeriod.prepare(this, 0)
        }

        private fun restoreTracks() {
            val selections = lastSelections ?: return
            val flags = lastMayRetainStreamFlags ?: return

            // Ensure the selections array size matches activeWrappers size
            // to prevent ArrayIndexOutOfBoundsException during selectTracks
            val validSize = minOf(selections.size, activeWrappers.size)
            if (validSize == 0) return

            val childStreams = arrayOfNulls<SampleStream>(validSize)
            val streamResetFlags = BooleanArray(validSize)
            val validSelections = selections.sliceArray(0 until validSize)
            val validFlags = flags.sliceArray(0 until validSize)

            currentPeriod.selectTracks(validSelections, validFlags, childStreams, streamResetFlags, 0)

            val cutoffUs = minAllowedSampleTimeUs
            minAllowedSampleTimeUs = C.TIME_UNSET
            for (i in 0 until validSize) {
                activeWrappers[i]?.let { wrapper ->
                    wrapper.childStream = childStreams[i]
                    wrapper.dropUpToUs = cutoffUs
                }
            }
        }

        private inner class OffsetSampleStream(
                var childStream: SampleStream?,
                var dropUpToUs: Long = C.TIME_UNSET
        ) : SampleStream {
            override fun isReady() =
                pendingDeferredRetryError == null && (childStream?.isReady ?: false)

            override fun maybeThrowError() {
                pendingDeferredRetryError?.let { throw it }
                if (isReloading) {
                    currentPeriod.maybeThrowPrepareError()
                    return
                }
                childStream?.maybeThrowError()
            }

            override fun readData(
                    formatHolder: FormatHolder,
                    buffer: DecoderInputBuffer,
                    readFlags: Int
            ): Int {
                if (pendingDeferredRetryError != null) return C.RESULT_NOTHING_READ
                val stream = childStream ?: return C.RESULT_NOTHING_READ
                val isPeek = (readFlags and SampleStream.FLAG_PEEK) != 0

                while (true) {
                    val result = stream.readData(formatHolder, buffer, readFlags)
                    if (result != C.RESULT_BUFFER_READ || buffer.isEndOfStream) {
                        return result
                    }
                    val adjustedTimeUs = buffer.timeUs + currentOffsetUs
                    if (dropUpToUs != C.TIME_UNSET && adjustedTimeUs <= dropUpToUs) {
                        if (isPeek) {
                            // Advance past the overlapping sample without consuming any valid sample.
                            buffer.clear()
                            val consumeFlags = readFlags and SampleStream.FLAG_PEEK.inv()
                            stream.readData(formatHolder, buffer, consumeFlags)
                        }
                        buffer.clear()
                        continue
                    }
                    buffer.timeUs = adjustedTimeUs
                    if (!isPeek) {
                        dropUpToUs = C.TIME_UNSET
                        if (adjustedTimeUs > lastDeliveredPositionUs) {
                            lastDeliveredPositionUs = adjustedTimeUs
                        }
                    }
                    return result
                }
            }

            override fun skipData(positionUs: Long) =
                    childStream?.skipData(positionUs - currentOffsetUs) ?: 0
        }
    }

    private class DurationOverridingTimeline(timeline: Timeline, private val durationUs: Long) :
            ForwardingTimeline(timeline) {

        override fun getWindow(
                windowIndex: Int,
                window: Window,
                defaultPositionProjectionUs: Long
        ): Window {
            super.getWindow(windowIndex, window, defaultPositionProjectionUs)
            window.durationUs = durationUs
            window.isSeekable = true
            window.isDynamic = false
            window.liveConfiguration = null
            return window
        }

        override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period {
            super.getPeriod(periodIndex, period, setIds)
            period.durationUs = durationUs
            return period
        }
    }

    private companion object {
        const val TAG = "TranscodingMediaSource"
        const val BASE_CHILD_ID = 0
        const val DEFERRED_RETRY_RESUME_THRESHOLD_US = C.MICROS_PER_SECOND
        const val MAX_DEFERRED_RETRY_RELOADS = 2
    }
}
