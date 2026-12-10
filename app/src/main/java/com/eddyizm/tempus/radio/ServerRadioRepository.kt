package com.eddyizm.tempus.radio

import android.util.Log
import com.eddyizm.tempus.App
import com.eddyizm.tempus.subsonic.Subsonic
import com.eddyizm.tempus.subsonic.base.ApiResponse
import com.eddyizm.tempus.subsonic.models.Child
import com.eddyizm.tempus.subsonic.models.ResponseStatus
import com.eddyizm.tempus.subsonic.models.SubsonicResponse
import com.eddyizm.tempus.util.MusicUtil
import com.eddyizm.tempus.util.OpenSubsonicExtensionsUtil
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import java.util.Collections
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Standalone repository for loading Server radio stations (genres + decade probe) and resolving
 * playable track queues for each [ServerRadioStation.Kind].
 *
 * Every operation returns a [CancellableRequest] handle that cancels in-flight Retrofit calls and
 * suppresses any late callbacks once cancelled.
 */
class ServerRadioRepository @JvmOverloads constructor(
    private val subsonicSupplier: () -> Subsonic = { App.getSubsonicClientInstance(false) },
    private val sonicSimilarityAvailable: () -> Boolean = { OpenSubsonicExtensionsUtil.isSonicSimilarityExtensionAvailable() },
    private val ratingFilter: (List<Child>) -> List<Child> = { songs ->
        val mutable = ArrayList(songs)
        MusicUtil.ratingFilter(mutable)
        mutable
    },
    private val random: Random = Random(),
) {
    interface CancellableRequest {
        fun cancel()
        val isCancelled: Boolean
    }

    sealed class PlayResult {
        data class Ready(val songs: List<Child>) : PlayResult()
        data object NothingUnplayed : PlayResult()
        data object Empty : PlayResult()
        data object Failed : PlayResult()
    }

    private class RequestHandle : CancellableRequest {
        private val cancelled = AtomicBoolean(false)
        private val calls = CopyOnWriteArrayList<Call<*>>()

        override val isCancelled: Boolean get() = cancelled.get()

        fun <T> track(call: Call<T>): Call<T> {
            calls.add(call)
            if (cancelled.get()) {
                call.cancel()
            }
            return call
        }

        override fun cancel() {
            if (cancelled.compareAndSet(false, true)) {
                for (call in calls) {
                    call.cancel()
                }
                calls.clear()
            }
        }
    }

    fun loadStations(
        date: ServerRadioDate = ServerRadioDate.today(),
        onResult: (List<ServerRadioStation>) -> Unit,
    ): CancellableRequest {
        val handle = RequestHandle()
        val genresDone = AtomicBoolean(false)
        val decadeDone = AtomicBoolean(false)
        var loadedGenres: List<GenreCandidate> = emptyList()
        var loadedDecade: DecadeCandidate? = null
        val lock = Any()

        fun emitSnapshot() {
            if (handle.isCancelled) return
            val snapshot = synchronized(lock) {
                ServerRadioStationRules.buildStations(loadedGenres, loadedDecade, date.dayOfYear)
            }
            if (!handle.isCancelled) {
                onResult(snapshot)
            }
        }

        // Emit base stations immediately so the UI is never empty while genres/decade load.
        emitSnapshot()

        val subsonic = subsonicSupplier()

        // 1. Fetch genres
        handle.track(subsonic.browsingClient.getGenres()).enqueue(object : Callback<ApiResponse> {
            override fun onResponse(call: Call<ApiResponse>, response: Response<ApiResponse>) {
                if (handle.isCancelled) return
                val genres = response.body()
                    ?.subsonicResponse
                    ?.genres
                    ?.genres
                    ?.mapNotNull { g ->
                        val name = g.genre?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        GenreCandidate(name = name, albumCount = g.albumCount)
                    }
                    .orEmpty()
                synchronized(lock) {
                    loadedGenres = genres
                    genresDone.set(true)
                }
                emitSnapshot()
            }

            override fun onFailure(call: Call<ApiResponse>, t: Throwable) {
                if (handle.isCancelled) return
                Log.w(TAG, "Failed to load genres for server radio", t)
                synchronized(lock) { genresDone.set(true) }
                if (decadeDone.get()) emitSnapshot()
            }
        })

        // 2. Probe decade candidates sequentially until one has albums
        val candidates = ServerRadioStationRules.fallbackDecadeCandidates(date)
        probeDecade(subsonic, candidates, 0, handle) { found ->
            if (handle.isCancelled) return@probeDecade
            synchronized(lock) {
                loadedDecade = found
                decadeDone.set(true)
            }
            if (found != null || genresDone.get()) {
                emitSnapshot()
            }
        }

        return handle
    }

    private fun probeDecade(
        subsonic: Subsonic,
        candidates: List<DecadeCandidate>,
        index: Int,
        handle: RequestHandle,
        onDone: (DecadeCandidate?) -> Unit,
    ) {
        if (handle.isCancelled) return
        if (index >= candidates.size) {
            onDone(null)
            return
        }
        val candidate = candidates[index]
        handle.track(
            subsonic.albumSongListClient.getAlbumList2("byYear", 1, 0, candidate.fromYear, candidate.toYear)
        ).enqueue(object : Callback<ApiResponse> {
            override fun onResponse(call: Call<ApiResponse>, response: Response<ApiResponse>) {
                if (handle.isCancelled) return
                val albums = response.body()
                    ?.subsonicResponse
                    ?.albumList2
                    ?.albums
                    .orEmpty()
                if (albums.isNotEmpty()) {
                    onDone(candidate)
                } else {
                    probeDecade(subsonic, candidates, index + 1, handle, onDone)
                }
            }

            override fun onFailure(call: Call<ApiResponse>, t: Throwable) {
                if (handle.isCancelled) return
                probeDecade(subsonic, candidates, index + 1, handle, onDone)
            }
        })
    }

    fun resolveStationQueue(
        station: ServerRadioStation,
        excludedTrackIds: Set<String> = emptySet(),
        onResult: (PlayResult) -> Unit,
    ): CancellableRequest {
        val handle = RequestHandle()
        val delivered = AtomicBoolean(false)

        fun finish(result: PlayResult) {
            if (!handle.isCancelled && delivered.compareAndSet(false, true)) {
                onResult(result)
            }
        }

        val subsonic = subsonicSupplier()
        when (val kind = station.kind) {
            is ServerRadioStation.Kind.SomethingNew ->
                resolveSomethingNew(subsonic, excludedTrackIds, handle, ::finish)
            is ServerRadioStation.Kind.Library ->
                resolveRandomSongs(subsonic, null, null, null, handle, ::finish)
            is ServerRadioStation.Kind.RandomAlbum ->
                resolveRandomAlbum(subsonic, handle, ::finish)
            is ServerRadioStation.Kind.Genre ->
                resolveRandomSongs(subsonic, null, null, kind.name, handle, ::finish)
            is ServerRadioStation.Kind.Decade ->
                resolveRandomSongs(subsonic, kind.fromYear, kind.toYear, null, handle, ::finish)
        }
        return handle
    }

    private fun resolveRandomSongs(
        subsonic: Subsonic,
        fromYear: Int?,
        toYear: Int?,
        genre: String?,
        handle: RequestHandle,
        finish: (PlayResult) -> Unit,
    ) {
        val call = if (genre != null) {
            subsonic.albumSongListClient.getRandomSongs(
                ServerRadioStationRules.DEFAULT_RADIO_COUNT,
                fromYear,
                toYear,
                genre,
            )
        } else {
            subsonic.albumSongListClient.getRandomSongs(
                ServerRadioStationRules.DEFAULT_RADIO_COUNT,
                fromYear,
                toYear,
            )
        }

        handle.track(call).enqueue(object : Callback<ApiResponse> {
            override fun onResponse(call: Call<ApiResponse>, response: Response<ApiResponse>) {
                if (handle.isCancelled) return
                if (!isOkSubsonicResponse(response)) {
                    finish(PlayResult.Failed)
                    return
                }
                val raw = response.body()?.subsonicResponse?.randomSongs?.songs.orEmpty()
                val filtered = ratingFilter(raw)
                if (filtered.isEmpty()) {
                    finish(PlayResult.Empty)
                } else {
                    finish(PlayResult.Ready(filtered))
                }
            }

            override fun onFailure(call: Call<ApiResponse>, t: Throwable) {
                if (handle.isCancelled) return
                Log.w(TAG, "Failed to load random songs", t)
                finish(PlayResult.Failed)
            }
        })
    }

    private fun resolveSomethingNew(
        subsonic: Subsonic,
        excludedTrackIds: Set<String>,
        handle: RequestHandle,
        finish: (PlayResult) -> Unit,
    ) {
        val attempts = AtomicInteger(0)

        fun fetchNextBatch() {
            if (handle.isCancelled) return
            val attempt = attempts.incrementAndGet()
            if (attempt > ServerRadioStationRules.SOMETHING_NEW_MAX_BATCHES) {
                finish(PlayResult.NothingUnplayed)
                return
            }

            handle.track(
                subsonic.albumSongListClient.getRandomSongs(
                    ServerRadioStationRules.SOMETHING_NEW_BATCH_SIZE,
                    null,
                    null,
                )
            ).enqueue(object : Callback<ApiResponse> {
                override fun onResponse(call: Call<ApiResponse>, response: Response<ApiResponse>) {
                    if (handle.isCancelled) return
                    if (!isOkSubsonicResponse(response)) {
                        finish(PlayResult.Failed)
                        return
                    }
                    val batch = response.body()?.subsonicResponse?.randomSongs?.songs.orEmpty()
                    if (batch.isEmpty()) {
                        finish(PlayResult.NothingUnplayed)
                        return
                    }
                    val filtered = ratingFilter(batch)
                    val pick = ServerRadioStationRules.selectFirstNeverPlayed(filtered, excludedTrackIds)
                    if (pick != null) {
                        fetchSeedMix(subsonic, pick, fallbackTracks = null, handle = handle, finish = finish)
                    } else {
                        fetchNextBatch()
                    }
                }

                override fun onFailure(call: Call<ApiResponse>, t: Throwable) {
                    if (handle.isCancelled) return
                    Log.w(TAG, "Failed to load batch for Something New", t)
                    finish(PlayResult.Failed)
                }
            })
        }

        fetchNextBatch()
    }

    private fun resolveRandomAlbum(
        subsonic: Subsonic,
        handle: RequestHandle,
        finish: (PlayResult) -> Unit,
    ) {
        handle.track(
            subsonic.albumSongListClient.getAlbumList2("random", 1, 0, null, null)
        ).enqueue(object : Callback<ApiResponse> {
            override fun onResponse(call: Call<ApiResponse>, response: Response<ApiResponse>) {
                if (handle.isCancelled) return
                if (!isOkSubsonicResponse(response)) {
                    finish(PlayResult.Failed)
                    return
                }
                val album = response.body()?.subsonicResponse?.albumList2?.albums?.firstOrNull()
                if (album == null) {
                    finish(PlayResult.Empty)
                    return
                }
                handle.track(subsonic.browsingClient.getAlbum(album.id))
                    .enqueue(object : Callback<ApiResponse> {
                        override fun onResponse(call: Call<ApiResponse>, resp: Response<ApiResponse>) {
                            if (handle.isCancelled) return
                            if (!isOkSubsonicResponse(resp)) {
                                finish(PlayResult.Failed)
                                return
                            }
                            val tracks = ratingFilter(resp.body()?.subsonicResponse?.album?.songs.orEmpty())
                            if (tracks.isEmpty()) {
                                finish(PlayResult.Empty)
                                return
                            }
                            val seed = tracks[random.nextInt(tracks.size)]
                            val shuffledFallback = ArrayList(tracks).apply { Collections.shuffle(this, random) }
                            fetchSeedMix(subsonic, seed, fallbackTracks = shuffledFallback, handle = handle, finish = finish)
                        }

                        override fun onFailure(call: Call<ApiResponse>, t: Throwable) {
                            if (handle.isCancelled) return
                            Log.w(TAG, "Failed to load album tracks for Random Album Radio", t)
                            finish(PlayResult.Failed)
                        }
                    })
            }

            override fun onFailure(call: Call<ApiResponse>, t: Throwable) {
                if (handle.isCancelled) return
                Log.w(TAG, "Failed to load random album", t)
                finish(PlayResult.Failed)
            }
        })
    }

    /**
     * Cancellable, single-terminal-emission track-radio loader:
     * 1. Tries OpenSubsonic sonic similarity when available.
     * 2. Falls back to `getSimilarSongs2(artistId)` when artistId is present, else `getSimilarSongs(trackId)`.
     * 3. Always finishes with [PlayResult.Ready] starting with [seed], using [fallbackTracks] if
     *    similar-track lookups return empty or fail (so playback still starts from the valid seed).
     */
    private fun fetchSeedMix(
        subsonic: Subsonic,
        seed: Child,
        fallbackTracks: List<Child>?,
        handle: RequestHandle,
        finish: (PlayResult) -> Unit,
    ) {
        val count = ServerRadioStationRules.SEED_MIX_COUNT

        fun completeWithMix(mixTracks: List<Child>) {
            val filteredMix = ratingFilter(mixTracks)
            val queue = ServerRadioStationRules.buildSeededQueue(seed, filteredMix, fallbackTracks)
            finish(PlayResult.Ready(queue))
        }

        fun fetchSimilarSongsFallback() {
            if (handle.isCancelled) return
            handle.track(subsonic.browsingClient.getSimilarSongs(seed.id, count))
                .enqueue(object : Callback<ApiResponse> {
                    override fun onResponse(call: Call<ApiResponse>, response: Response<ApiResponse>) {
                        if (handle.isCancelled) return
                        completeWithMix(extractSimilarSongs(response, useV2 = false))
                    }

                    override fun onFailure(call: Call<ApiResponse>, t: Throwable) {
                        if (handle.isCancelled) return
                        completeWithMix(emptyList())
                    }
                })
        }

        fun fetchStandardMix() {
            if (handle.isCancelled) return
            val artistId = seed.artistId
            if (!artistId.isNullOrEmpty()) {
                handle.track(subsonic.browsingClient.getSimilarSongs2(artistId, count))
                    .enqueue(object : Callback<ApiResponse> {
                        override fun onResponse(call: Call<ApiResponse>, response: Response<ApiResponse>) {
                            if (handle.isCancelled) return
                            val songs = extractSimilarSongs(response, useV2 = true)
                            if (songs.isNotEmpty()) {
                                completeWithMix(songs)
                            } else {
                                fetchSimilarSongsFallback()
                            }
                        }

                        override fun onFailure(call: Call<ApiResponse>, t: Throwable) {
                            if (handle.isCancelled) return
                            fetchSimilarSongsFallback()
                        }
                    })
            } else {
                fetchSimilarSongsFallback()
            }
        }

        if (sonicSimilarityAvailable()) {
            handle.track(subsonic.openClient.getSonicSimilarTracks(seed.id, count))
                .enqueue(object : Callback<ApiResponse> {
                    override fun onResponse(call: Call<ApiResponse>, response: Response<ApiResponse>) {
                        if (handle.isCancelled) return
                        val songs = extractSonicSongs(response, seed.id)
                        if (songs.isNotEmpty()) {
                            completeWithMix(songs)
                        } else {
                            fetchStandardMix()
                        }
                    }

                    override fun onFailure(call: Call<ApiResponse>, t: Throwable) {
                        if (handle.isCancelled) return
                        fetchStandardMix()
                    }
                })
        } else {
            fetchStandardMix()
        }
    }

    private fun isOkSubsonicResponse(response: Response<ApiResponse>?): Boolean {
        if (response == null || !response.isSuccessful) return false
        val sub = response.body()?.subsonicResponse ?: return false
        return sub.status != ResponseStatus.FAILED && sub.error == null
    }

    private fun extractSimilarSongs(response: Response<ApiResponse>, useV2: Boolean): List<Child> {
        if (!isOkSubsonicResponse(response)) return emptyList()
        val res: SubsonicResponse = response.body()?.subsonicResponse ?: return emptyList()
        val songs = if (useV2) res.similarSongs2?.songs else res.similarSongs?.songs
        return songs.orEmpty()
    }

    private fun extractSonicSongs(response: Response<ApiResponse>, seedId: String): List<Child> {
        if (!isOkSubsonicResponse(response)) return emptyList()
        val matches = response.body()?.subsonicResponse?.sonicMatch.orEmpty()
        return matches.mapNotNull { it?.entry }.filter { it.id != seedId }
    }

    companion object {
        private const val TAG = "ServerRadioRepository"
    }
}
