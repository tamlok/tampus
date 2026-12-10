package com.eddyizm.tempus.radio

import android.os.Handler
import android.os.Looper
import androidx.annotation.StringRes
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaBrowser
import com.eddyizm.tempus.R
import com.eddyizm.tempus.service.MediaManager
import com.eddyizm.tempus.subsonic.models.Child
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates server-radio playback requests with strict generation tracking so newer station taps,
 * internet-radio selections, library/server changes, or fragment stop/destroy immediately cancel
 * and suppress any stale in-flight resolution.
 */
@UnstableApi
class ServerRadioPlaybackController @JvmOverloads constructor(
    private val repository: ServerRadioRepository = ServerRadioRepository(),
    private val postToMain: (Runnable) -> Unit = { runnable ->
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runnable.run()
        } else {
            Handler(Looper.getMainLooper()).post(runnable)
        }
    },
    private val queueStarter: (ListenableFuture<MediaBrowser>, List<Child>, () -> Boolean) -> Unit = { future, songs, isStillValid ->
        MediaManager.startQueue(future, songs, 0, 0L) { isStillValid() }
    },
) {
    interface Host {
        val isActive: Boolean
        fun getMediaBrowserFuture(): ListenableFuture<MediaBrowser>?
        fun getCurrentPlayingTrackId(): String?
        fun onPlaybackStarted()
        fun showMessage(@StringRes messageRes: Int)
    }

    private val generation = AtomicLong(0L)
    private var activeRequest: ServerRadioRepository.CancellableRequest? = null

    fun playStation(station: ServerRadioStation, host: Host) {
        val requestGen = generation.incrementAndGet()
        activeRequest?.cancel()

        val excludedIds = host.getCurrentPlayingTrackId()?.let { setOf(it) }.orEmpty()
        host.showMessage(R.string.artist_adapter_radio_station_starting)

        activeRequest = repository.resolveStationQueue(station, excludedIds) { result ->
            postToMain(Runnable {
                if (generation.get() != requestGen || !host.isActive) {
                    return@Runnable
                }
                when (result) {
                    is ServerRadioRepository.PlayResult.Ready -> {
                        val future = host.getMediaBrowserFuture()
                        if (future == null) {
                            host.showMessage(R.string.server_radio_failed)
                            return@Runnable
                        }
                        val isStillValid: () -> Boolean = { generation.get() == requestGen && host.isActive }
                        queueStarter(future, result.songs, isStillValid)
                        if (isStillValid()) {
                            host.onPlaybackStarted()
                        }
                    }
                    ServerRadioRepository.PlayResult.NothingUnplayed -> {
                        host.showMessage(R.string.server_radio_something_new_empty)
                    }
                    ServerRadioRepository.PlayResult.Empty -> {
                        host.showMessage(R.string.server_radio_no_tracks)
                    }
                    ServerRadioRepository.PlayResult.Failed -> {
                        host.showMessage(R.string.server_radio_failed)
                    }
                }
            })
        }
    }

    /**
     * Invalidates any pending server-radio request (e.g., user tapped an Internet radio station,
     * changed library/server, or the fragment stopped/destroyed).
     */
    fun cancelPending() {
        generation.incrementAndGet()
        activeRequest?.cancel()
        activeRequest = null
    }
}
