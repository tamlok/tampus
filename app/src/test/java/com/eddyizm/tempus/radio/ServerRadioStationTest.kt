package com.eddyizm.tempus.radio
import android.app.Application

import com.eddyizm.tempus.R
import com.eddyizm.tempus.subsonic.Subsonic
import com.eddyizm.tempus.subsonic.api.albumsonglist.AlbumSongListClient
import com.eddyizm.tempus.subsonic.api.browsing.BrowsingClient
import com.eddyizm.tempus.subsonic.api.open.OpenClient
import com.eddyizm.tempus.subsonic.base.ApiResponse
import com.eddyizm.tempus.subsonic.models.AlbumID3
import com.eddyizm.tempus.subsonic.models.AlbumList2
import com.eddyizm.tempus.subsonic.models.AlbumWithSongsID3
import com.eddyizm.tempus.subsonic.models.Child
import com.eddyizm.tempus.subsonic.models.Genre
import com.eddyizm.tempus.subsonic.models.Genres
import com.eddyizm.tempus.subsonic.models.ResponseStatus
import com.eddyizm.tempus.subsonic.models.SimilarSongs
import com.eddyizm.tempus.subsonic.models.Songs
import com.eddyizm.tempus.subsonic.models.SubsonicResponse
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import okhttp3.Request
import okio.Timeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import java.io.IOException
import java.util.Random

class ServerRadioStationTest {

    // ---- Pure rule tests ----

    @Test
    fun buildStations_ranksGenresByAlbumCountCapsAt12AndRotatesByDay() {
        // 14 unsorted genres with varying album counts (tie-broken by lowercase name)
        val genres = listOf(
            GenreCandidate("LowB", albumCount = 1),
            GenreCandidate("Rock", albumCount = 20),
            GenreCandidate("Ambient", albumCount = 15),
            GenreCandidate("Jazz", albumCount = 15),
            GenreCandidate("Electronic", albumCount = 12),
            GenreCandidate("Classical", albumCount = 10),
            GenreCandidate("Folk", albumCount = 9),
            GenreCandidate("Metal", albumCount = 8),
            GenreCandidate("Pop", albumCount = 7),
            GenreCandidate("Soul", albumCount = 6),
            GenreCandidate("Blues", albumCount = 5),
            GenreCandidate("Funk", albumCount = 4),
            GenreCandidate("Reggae", albumCount = 3),
            GenreCandidate("LowA", albumCount = 2),
        )
        val decade = DecadeCandidate(1990, 1999)

        // Sorted top 12: Rock(20), Ambient(15), Jazz(15), Electronic(12), Classical(10), Folk(9),
        // Metal(8), Pop(7), Soul(6), Blues(5), Funk(4), Reggae(3). LowA/LowB excluded.
        // Rotated by dayOfYear=1 -> starts at Ambient, Jazz, Electronic.
        val stations = ServerRadioStationRules.buildStations(genres, decade, dayOfYear = 1)

        assertEquals(7, stations.size)
        assertEquals(ServerRadioStationRules.ID_SOMETHING_NEW, stations[0].id)
        assertEquals(ServerRadioStation.Kind.SomethingNew, stations[0].kind)
        assertEquals(ServerRadioStationRules.ID_LIBRARY, stations[1].id)
        assertEquals(ServerRadioStation.Kind.Library, stations[1].kind)
        assertEquals(ServerRadioStationRules.ID_RANDOM_ALBUM, stations[2].id)
        assertEquals(ServerRadioStation.Kind.RandomAlbum, stations[2].kind)

        assertEquals(ServerRadioStation.Kind.Genre("Ambient"), stations[3].kind)
        assertEquals(ServerRadioStation.Kind.Genre("Jazz"), stations[4].kind)
        assertEquals(ServerRadioStation.Kind.Genre("Electronic"), stations[5].kind)

        assertEquals("decade:1990:1999", stations[6].id)
        assertEquals(ServerRadioStation.Kind.Decade(1990, 1999, "The 1990s"), stations[6].kind)

        // Verify LowA and LowB never appear even on rotation day 11
        val day11 = ServerRadioStationRules.buildStations(genres, decade, dayOfYear = 11)
        val day11GenreNames = day11.mapNotNull { (it.kind as? ServerRadioStation.Kind.Genre)?.name }
        assertEquals(listOf("Reggae", "Rock", "Ambient"), day11GenreNames)
    }

    @Test
    fun buildStations_omitsDecadeWhenNullAndFiltersBlankDuplicateGenres() {
        val stations = ServerRadioStationRules.buildStations(
            genres = listOf(
                GenreCandidate(" ", 5),
                GenreCandidate("Indie", 3),
                GenreCandidate("Indie", 8),
                GenreCandidate("", 1),
            ),
            decade = null,
            dayOfYear = 0,
        )

        assertEquals(4, stations.size)
        assertEquals(ServerRadioStation.Kind.Genre("Indie"), stations[3].kind)
    }
    @Test
    fun fallbackDecadeCandidates_clampsCurrentDecadeAndRotatesByDay() {
        val candidates = ServerRadioStationRules.fallbackDecadeCandidates(
            ServerRadioDate(year = 2026, dayOfYear = 0)
        )

        assertEquals(8, candidates.size)
        assertEquals(DecadeCandidate(2020, 2026), candidates[0])
        assertEquals("The 2020s", candidates[0].label)
        assertEquals(DecadeCandidate(1950, 1959), candidates.last())

        val rotated = ServerRadioStationRules.fallbackDecadeCandidates(
            ServerRadioDate(year = 2026, dayOfYear = 2)
        )
        assertEquals(DecadeCandidate(2000, 2009), rotated[0])
    }

    @Test
    fun selectFirstNeverPlayed_skipsPlayedAndExcludedTracks() {
        val played = child("t1", playCount = 3L)
        val excluded = child("t2", playCount = 0L)
        val neverPlayedNull = child("t3", playCount = null)
        val neverPlayedZero = child("t4", playCount = 0L)

        val picked = ServerRadioStationRules.selectFirstNeverPlayed(
            songs = listOf(played, excluded, neverPlayedNull, neverPlayedZero),
            excludedIds = setOf("t2"),
        )
        assertEquals("t3", picked?.id)
        assertNull(ServerRadioStationRules.selectFirstNeverPlayed(listOf(played), emptySet()))
    }

    @Test
    fun buildSeededQueue_putsSeedFirstDeduplicatesAndFallsBackWhenMixEmpty() {
        val seed = child("s1")
        val m1 = child("s1") // duplicate of seed
        val m2 = child("m2")
        val fb1 = child("fb1")

        val withMix = ServerRadioStationRules.buildSeededQueue(seed, listOf(m1, m2), listOf(fb1))
        assertEquals(listOf("s1", "m2"), withMix.map { it.id })

        val withFallback = ServerRadioStationRules.buildSeededQueue(seed, emptyList(), listOf(seed, fb1))
        assertEquals(listOf("s1", "fb1"), withFallback.map { it.id })
    }

    // ---- Repository behavior tests ----

    @Test
    fun somethingNew_stopsAfterFourUnplayedEmptyBatches() {
        val subsonic = mock(Subsonic::class.java)
        val albumSongListClient = mock(AlbumSongListClient::class.java)
        `when`(subsonic.albumSongListClient).thenReturn(albumSongListClient)

        var batchCalls = 0
        `when`(albumSongListClient.getRandomSongs(50, null, null)).thenAnswer {
            batchCalls++
            ImmediateCall(Response.success(randomSongsResponse(listOf(child("played_$batchCalls", playCount = 2L)))))
        }

        val repo = ServerRadioRepository(
            subsonicSupplier = { subsonic },
            sonicSimilarityAvailable = { false },
            ratingFilter = { it },
        )

        var result: ServerRadioRepository.PlayResult? = null
        repo.resolveStationQueue(
            ServerRadioStation(ServerRadioStationRules.ID_SOMETHING_NEW, ServerRadioStation.Kind.SomethingNew)
        ) { result = it }

        assertEquals(ServerRadioStationRules.SOMETHING_NEW_MAX_BATCHES, batchCalls)
        assertEquals(ServerRadioRepository.PlayResult.NothingUnplayed, result)
    }

    @Test
    fun somethingNew_keepsTheTrackSeedWhenSonicFailsAndArtistIsKnown() {
        val subsonic = mock(Subsonic::class.java)
        val albumSongListClient = mock(AlbumSongListClient::class.java)
        val browsingClient = mock(BrowsingClient::class.java)
        val openClient = mock(OpenClient::class.java)
        `when`(subsonic.albumSongListClient).thenReturn(albumSongListClient)
        `when`(subsonic.browsingClient).thenReturn(browsingClient)
        `when`(subsonic.openClient).thenReturn(openClient)
        val seed = child("seed", playCount = 0L, artistId = "artist")
        `when`(albumSongListClient.getRandomSongs(ServerRadioStationRules.SOMETHING_NEW_BATCH_SIZE, null, null))
            .thenReturn(ImmediateCall(Response.success(randomSongsResponse(listOf(seed)))))
        `when`(openClient.getSonicSimilarTracks(seed.id, ServerRadioStationRules.SEED_MIX_COUNT))
            .thenReturn(ImmediateCall(failure = IOException("timeout")))
        `when`(browsingClient.getSimilarSongs(seed.id, ServerRadioStationRules.SEED_MIX_COUNT))
            .thenReturn(ImmediateCall(Response.success(okResponse {
                similarSongs = SimilarSongs().apply { songs = listOf(child("other", artistId = "other-artist")) }
            })))

        val repo = ServerRadioRepository(
            subsonicSupplier = { subsonic },
            sonicSimilarityAvailable = { true },
            ratingFilter = { it },
        )
        var result: ServerRadioRepository.PlayResult? = null
        repo.resolveStationQueue(
            ServerRadioStation(ServerRadioStationRules.ID_SOMETHING_NEW, ServerRadioStation.Kind.SomethingNew)
        ) { result = it }

        val songs = (result as ServerRadioRepository.PlayResult.Ready).songs
        assertEquals(listOf("seed", "other"), songs.map { it.id })
    }

    @Test
    fun randomAlbum_fallsBackToShuffledAlbumTracksWhenSimilarMixFails() {
        val subsonic = mock(Subsonic::class.java)
        val albumSongListClient = mock(AlbumSongListClient::class.java)
        val browsingClient = mock(BrowsingClient::class.java)
        `when`(subsonic.albumSongListClient).thenReturn(albumSongListClient)
        `when`(subsonic.browsingClient).thenReturn(browsingClient)

        val album = AlbumID3(id = "alb1", name = "Test Album")
        val t1 = child("t1", artistId = "art1")
        val t2 = child("t2", artistId = "art1")

        `when`(albumSongListClient.getAlbumList2("random", 1, 0, null, null))
            .thenReturn(ImmediateCall(Response.success(albumList2Response(listOf(album)))))
        `when`(browsingClient.getAlbum("alb1"))
            .thenReturn(ImmediateCall(Response.success(albumTracksResponse(listOf(t1, t2)))))
        `when`(browsingClient.getSimilarSongs("t1", ServerRadioStationRules.SEED_MIX_COUNT))
            .thenReturn(ImmediateCall(failure = IOException("boom")))
        `when`(browsingClient.getSimilarSongs("t2", ServerRadioStationRules.SEED_MIX_COUNT))
            .thenReturn(ImmediateCall(failure = IOException("boom")))

        val repo = ServerRadioRepository(
            subsonicSupplier = { subsonic },
            sonicSimilarityAvailable = { false },
            ratingFilter = { it },
            random = Random(42L),
        )

        var result: ServerRadioRepository.PlayResult? = null
        repo.resolveStationQueue(
            ServerRadioStation(ServerRadioStationRules.ID_RANDOM_ALBUM, ServerRadioStation.Kind.RandomAlbum)
        ) { result = it }

        assertTrue(result is ServerRadioRepository.PlayResult.Ready)
        val songs = (result as ServerRadioRepository.PlayResult.Ready).songs
        assertEquals(2, songs.size)
        assertEquals(setOf("t1", "t2"), songs.map { it.id }.toSet())
    }

    @Test
    fun libraryRadio_returnsEmptyWhenRatingFilterRemovesAllSongs() {
        val subsonic = mock(Subsonic::class.java)
        val albumSongListClient = mock(AlbumSongListClient::class.java)
        `when`(subsonic.albumSongListClient).thenReturn(albumSongListClient)
        `when`(albumSongListClient.getRandomSongs(50, null, null))
            .thenReturn(ImmediateCall(Response.success(randomSongsResponse(listOf(child("low_rated"))))))

        val repo = ServerRadioRepository(
            subsonicSupplier = { subsonic },
            sonicSimilarityAvailable = { false },
            ratingFilter = { emptyList() },
        )

        var result: ServerRadioRepository.PlayResult? = null
        repo.resolveStationQueue(
            ServerRadioStation(ServerRadioStationRules.ID_LIBRARY, ServerRadioStation.Kind.Library)
        ) { result = it }

        assertEquals(ServerRadioRepository.PlayResult.Empty, result)
    }

    @Test
    fun playbackController_latestTapWinsAndCancelSuppressesStalePlayback() {
        val subsonic = mock(Subsonic::class.java)
        val albumSongListClient = mock(AlbumSongListClient::class.java)
        `when`(subsonic.albumSongListClient).thenReturn(albumSongListClient)

        val callA = ManualCall<ApiResponse>()
        val callB = ManualCall<ApiResponse>()
        `when`(albumSongListClient.getRandomSongs(50, null, null))
            .thenReturn(callA)
        `when`(albumSongListClient.getRandomSongs(50, null, null, "Jazz"))
            .thenReturn(callB)

        val repo = ServerRadioRepository(
            subsonicSupplier = { subsonic },
            sonicSimilarityAvailable = { false },
            ratingFilter = { it },
        )

        val startedQueues = mutableListOf<List<String>>()
        val messages = mutableListOf<Int>()
        val controller = ServerRadioPlaybackController(
            repository = repo,
            postToMain = { it.run() },
            queueStarter = { _, songs, isStillValid ->
                if (isStillValid()) startedQueues.add(songs.map { it.id })
            },
        )

        var active = true
        val host = object : ServerRadioPlaybackController.Host {
            override val isActive: Boolean get() = active
            override fun getMediaBrowserFuture(): ListenableFuture<androidx.media3.session.MediaBrowser> =
                Futures.immediateFuture(mock(androidx.media3.session.MediaBrowser::class.java))
            override fun getCurrentPlayingTrackId(): String? = null
            override fun onPlaybackStarted() {}
            override fun showMessage(messageRes: Int) { messages.add(messageRes) }
        }

        // Tap A then tap B before A resolves
        controller.playStation(ServerRadioStation("library", ServerRadioStation.Kind.Library), host)
        controller.playStation(ServerRadioStation("genre:Jazz", ServerRadioStation.Kind.Genre("Jazz")), host)

        assertTrue(callA.isCanceled)
        // Even if A somehow delivers late, it must be ignored
        callA.deliverResponse(Response.success(randomSongsResponse(listOf(child("from_A")))))
        assertTrue(startedQueues.isEmpty())

        // B delivers and wins
        callB.deliverResponse(Response.success(randomSongsResponse(listOf(child("from_B")))))
        assertEquals(listOf(listOf("from_B")), startedQueues)

        // Now tap A again, then cancel (e.g., user tapped Internet radio or left view)
        val callC = ManualCall<ApiResponse>()
        `when`(albumSongListClient.getRandomSongs(50, null, null)).thenReturn(callC)
        controller.playStation(ServerRadioStation("library", ServerRadioStation.Kind.Library), host)
        controller.cancelPending()
        assertTrue(callC.isCanceled)
        callC.deliverResponse(Response.success(randomSongsResponse(listOf(child("from_C")))))
        assertEquals(1, startedQueues.size)
        assertFalse(messages.contains(R.string.server_radio_failed))

        // Inactive host suppresses playback
        val callD = ManualCall<ApiResponse>()
        `when`(albumSongListClient.getRandomSongs(50, null, null)).thenReturn(callD)
        controller.playStation(ServerRadioStation("library", ServerRadioStation.Kind.Library), host)
        active = false
        callD.deliverResponse(Response.success(randomSongsResponse(listOf(child("from_D")))))
        assertEquals(1, startedQueues.size)
    }

    @Test
    fun playbackController_cancelAfterResolutionSuppressesDeferredQueueHandoff() {
        val subsonic = mock(Subsonic::class.java)
        val albumSongListClient = mock(AlbumSongListClient::class.java)
        `when`(subsonic.albumSongListClient).thenReturn(albumSongListClient)
        `when`(albumSongListClient.getRandomSongs(50, null, null))
            .thenReturn(ImmediateCall(Response.success(randomSongsResponse(listOf(child("t1"))))))

        val repo = ServerRadioRepository(
            subsonicSupplier = { subsonic },
            sonicSimilarityAvailable = { false },
            ratingFilter = { it },
        )

        val deferredHandoffs = mutableListOf<() -> Unit>()
        val executedQueues = mutableListOf<List<String>>()
        val controller = ServerRadioPlaybackController(
            repository = repo,
            postToMain = { it.run() },
            queueStarter = { _, songs, isStillValid ->
                // Simulate MediaManager.startQueue's background mapping + main-thread post
                deferredHandoffs.add {
                    if (isStillValid()) {
                        executedQueues.add(songs.map { it.id })
                    }
                }
            },
        )

        val host = object : ServerRadioPlaybackController.Host {
            override val isActive: Boolean = true
            override fun getMediaBrowserFuture(): ListenableFuture<androidx.media3.session.MediaBrowser> =
                Futures.immediateFuture(mock(androidx.media3.session.MediaBrowser::class.java))
            override fun getCurrentPlayingTrackId(): String? = null
            override fun onPlaybackStarted() {}
            override fun showMessage(messageRes: Int) {}
        }

        controller.playStation(ServerRadioStation("library", ServerRadioStation.Kind.Library), host)
        assertEquals(1, deferredHandoffs.size)

        // Cancel before the deferred player/DB handoff executes (e.g., Internet radio clicked or tab paused)
        controller.cancelPending()
        deferredHandoffs.forEach { it() }

        assertTrue(executedQueues.isEmpty())
    }

    @Test
    fun viewModel_reusesCacheOnSameScopeAndReloadsWhenDateOrFolderChanges() {
        val subsonic = mock(Subsonic::class.java)
        val browsingClient = mock(BrowsingClient::class.java)
        val albumSongListClient = mock(AlbumSongListClient::class.java)
        `when`(subsonic.browsingClient).thenReturn(browsingClient)
        `when`(subsonic.albumSongListClient).thenReturn(albumSongListClient)

        var genreLoads = 0
        `when`(browsingClient.getGenres()).thenAnswer {
            genreLoads++
            ImmediateCall(Response.success(okResponse {
                genres = Genres().apply { genres = listOf(Genre("Rock", 10, 5)) }
            }))
        }
        `when`(albumSongListClient.getAlbumList2("byYear", 1, 0, 2020, 2026))
            .thenReturn(ImmediateCall(Response.success(albumList2Response(listOf(AlbumID3(id = "a1", name = "A"))))))
        `when`(albumSongListClient.getAlbumList2("byYear", 1, 0, 2010, 2019))
            .thenReturn(ImmediateCall(Response.success(albumList2Response(listOf(AlbumID3(id = "a2", name = "B"))))))

        val repo = ServerRadioRepository(
            subsonicSupplier = { subsonic },
            sonicSimilarityAvailable = { false },
            ratingFilter = { it },
        )

        var currentScope = ServerRadioViewModel.ScopeKey("srv1", "folder1", ServerRadioDate(2026, 0))
        val vm = ServerRadioViewModel(
            application = mock(Application::class.java),
            repository = repo,
            scopeProvider = { currentScope },
        )

        // Initial load
        vm.getStations()
        assertEquals(1, genreLoads)

        // Same-day / same-scope check does NOT refetch
        vm.reloadIfScopeChanged()
        assertEquals(1, genreLoads)

        // Next day triggers reload
        currentScope = currentScope.copy(date = ServerRadioDate(2026, 1))
        vm.reloadIfScopeChanged()
        assertEquals(2, genreLoads)

        // Music folder change triggers reload
        currentScope = currentScope.copy(musicFolderId = "folder2")
        vm.reloadIfScopeChanged()
        assertEquals(3, genreLoads)
    }

    @Test
    fun loadStations_probesDecadeAndEmitsGenresAndDecade() {
        val subsonic = mock(Subsonic::class.java)
        val browsingClient = mock(BrowsingClient::class.java)
        val albumSongListClient = mock(AlbumSongListClient::class.java)
        `when`(subsonic.browsingClient).thenReturn(browsingClient)
        `when`(subsonic.albumSongListClient).thenReturn(albumSongListClient)

        val genresResponse = okResponse {
            genres = Genres().apply {
                genres = listOf(Genre("Rock", 10, 1), Genre("Jazz", 5, 1))
            }
        }
        `when`(browsingClient.getGenres()).thenReturn(ImmediateCall(Response.success(genresResponse)))

        // First decade empty, second decade has an album
        val date = ServerRadioDate(year = 2026, dayOfYear = 0)
        val candidates = ServerRadioStationRules.fallbackDecadeCandidates(date)
        `when`(albumSongListClient.getAlbumList2("byYear", 1, 0, candidates[0].fromYear, candidates[0].toYear))
            .thenReturn(ImmediateCall(Response.success(albumList2Response(emptyList()))))
        `when`(albumSongListClient.getAlbumList2("byYear", 1, 0, candidates[1].fromYear, candidates[1].toYear))
            .thenReturn(ImmediateCall(Response.success(albumList2Response(listOf(AlbumID3(id = "a1", name = "Old Album"))))))

        val repo = ServerRadioRepository(
            subsonicSupplier = { subsonic },
            sonicSimilarityAvailable = { false },
            ratingFilter = { it },
        )

        var latest: List<ServerRadioStation> = emptyList()
        repo.loadStations(date) { latest = it }

        assertNotNull(latest.firstOrNull { it.kind is ServerRadioStation.Kind.Genre })
        val decadeStation = latest.lastOrNull()?.kind as? ServerRadioStation.Kind.Decade
        assertNotNull(decadeStation)
        assertEquals(candidates[1].fromYear, decadeStation?.fromYear)
        assertEquals(candidates[1].toYear, decadeStation?.toYear)
    }

    // ---- Test helpers ----

    private fun child(id: String, playCount: Long? = null, artistId: String? = null): Child =
        Child(id = id, title = "Track $id", playCount = playCount, artistId = artistId)

    private fun okResponse(block: SubsonicResponse.() -> Unit): ApiResponse =
        ApiResponse().apply {
            subsonicResponse = SubsonicResponse().apply {
                status = ResponseStatus.OK
                block()
            }
        }

    private fun randomSongsResponse(songs: List<Child>): ApiResponse =
        okResponse {
            randomSongs = Songs().apply { this.songs = songs }
        }

    private fun albumList2Response(albums: List<AlbumID3>): ApiResponse =
        okResponse {
            albumList2 = AlbumList2().apply { this.albums = albums }
        }

    private fun albumTracksResponse(tracks: List<Child>): ApiResponse =
        okResponse {
            album = AlbumWithSongsID3(songs = tracks)
        }
    private class ImmediateCall<T>(
        private val response: Response<T>? = null,
        private val failure: Throwable? = null,
    ) : Call<T> {
        private var canceled = false
        private var executed = false

        override fun enqueue(callback: Callback<T>) {
            executed = true
            if (canceled) return
            if (failure != null) {
                callback.onFailure(this, failure)
            } else if (response != null) {
                callback.onResponse(this, response)
            }
        }

        override fun isExecuted(): Boolean = executed
        override fun cancel() { canceled = true }
        override fun isCanceled(): Boolean = canceled
        override fun clone(): Call<T> = ImmediateCall(response, failure)
        override fun execute(): Response<T> = response ?: throw IOException(failure)
        override fun request(): Request = Request.Builder().url("https://example.invalid/").build()
        override fun timeout(): Timeout = Timeout.NONE
    }

    private class ManualCall<T> : Call<T> {
        private var callback: Callback<T>? = null
        private var canceled = false
        private var executed = false

        fun deliverResponse(response: Response<T>) {
            callback?.onResponse(this, response)
        }

        override fun enqueue(callback: Callback<T>) {
            executed = true
            this.callback = callback
        }

        override fun isExecuted(): Boolean = executed
        override fun cancel() { canceled = true }
        override fun isCanceled(): Boolean = canceled
        override fun clone(): Call<T> = ManualCall()
        override fun execute(): Response<T> = throw UnsupportedOperationException()
        override fun request(): Request = Request.Builder().url("https://example.invalid/").build()
        override fun timeout(): Timeout = Timeout.NONE
    }
}
