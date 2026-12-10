package com.eddyizm.tempus.radio

import com.eddyizm.tempus.subsonic.models.Child
import java.util.Calendar

/**
 * Pure domain model and selection logic for the "Server radio stations" section in the Home Radio
 * tab, mirroring Navo's Server Radio -> Stations contents:
 *  1. Play something new (unplayed track + track radio)
 *  2. Library Radio (random tracks from full library)
 *  3. Random Album Radio (random album seed + track radio)
 *  4. Top 3 Genre stations (rotated daily by dayOfYear)
 *  5. Decade station (when a decade with albums is found, rotated daily by dayOfYear)
 */
data class ServerRadioStation(
    val id: String,
    val kind: Kind,
) {
    sealed class Kind {
        data object SomethingNew : Kind()
        data object Library : Kind()
        data object RandomAlbum : Kind()
        data class Genre(val name: String) : Kind()
        data class Decade(val fromYear: Int, val toYear: Int, val label: String) : Kind()
    }
}
data class GenreCandidate(
    val name: String,
    val albumCount: Int = 0,
)


data class DecadeCandidate(
    val fromYear: Int,
    val toYear: Int,
) {
    val label: String get() = "The ${fromYear}s"
}

data class ServerRadioDate(
    val year: Int,
    val dayOfYear: Int,
) {
    companion object {
        fun today(): ServerRadioDate {
            val cal = Calendar.getInstance()
            return ServerRadioDate(
                year = cal.get(Calendar.YEAR),
                dayOfYear = cal.get(Calendar.DAY_OF_YEAR),
            )
        }
    }
}

object ServerRadioStationRules {
    const val ID_SOMETHING_NEW = "something-new"
    const val ID_LIBRARY = "library"
    const val ID_RANDOM_ALBUM = "random-album"
    const val PREFIX_GENRE = "genre:"
    const val PREFIX_DECADE = "decade:"

    const val GENRE_POOL_LIMIT = 12
    const val GENRE_STATION_LIMIT = 3
    const val DECADE_CANDIDATE_LIMIT = 8
    const val EARLIEST_FALLBACK_DECADE = 1950
    const val SOMETHING_NEW_BATCH_SIZE = 50
    const val SOMETHING_NEW_MAX_BATCHES = 4
    const val DEFAULT_RADIO_COUNT = 50
    const val SEED_MIX_COUNT = 25

    fun genreStationId(genre: String): String = "$PREFIX_GENRE$genre"

    fun decadeStationId(fromYear: Int, toYear: Int): String = "$PREFIX_DECADE$fromYear:$toYear"

    fun buildStations(
        genres: List<GenreCandidate>,
        decade: DecadeCandidate?,
        dayOfYear: Int,
    ): List<ServerRadioStation> = buildList {
        add(ServerRadioStation(ID_SOMETHING_NEW, ServerRadioStation.Kind.SomethingNew))
        add(ServerRadioStation(ID_LIBRARY, ServerRadioStation.Kind.Library))
        add(ServerRadioStation(ID_RANDOM_ALBUM, ServerRadioStation.Kind.RandomAlbum))

        val rankedGenres = genres
            .map { it.copy(name = it.name.trim()) }
            .filter { it.name.isNotEmpty() }
            .groupBy { it.name }
            .map { (name, entries) -> GenreCandidate(name, entries.maxOf { it.albumCount }) }
            .sortedWith(compareByDescending<GenreCandidate> { it.albumCount }.thenBy { it.name.lowercase() })
            .take(GENRE_POOL_LIMIT)
            .rotatedBy(dayOfYear)
            .take(GENRE_STATION_LIMIT)

        rankedGenres.forEach { genre ->
            add(ServerRadioStation(genreStationId(genre.name), ServerRadioStation.Kind.Genre(genre.name)))
        }
        if (decade != null) {
            add(
                ServerRadioStation(
                    id = decadeStationId(decade.fromYear, decade.toYear),
                    kind = ServerRadioStation.Kind.Decade(
                        fromYear = decade.fromYear,
                        toYear = decade.toYear,
                        label = decade.label,
                    ),
                )
            )
        }
    }

    fun fallbackDecadeCandidates(date: ServerRadioDate): List<DecadeCandidate> {
        val currentDecade = (date.year / 10) * 10
        return generateSequence(currentDecade) { prev ->
            (prev - 10).takeIf { it >= EARLIEST_FALLBACK_DECADE }
        }
            .take(DECADE_CANDIDATE_LIMIT)
            .toList()
            .rotatedBy(date.dayOfYear)
            .map { decade -> DecadeCandidate(decade, minOf(decade + 9, date.year)) }
    }

    fun <T> List<T>.rotatedBy(offset: Int): List<T> {
        if (isEmpty()) return this
        val mod = ((offset % size) + size) % size
        return drop(mod) + take(mod)
    }

    fun isNeverPlayed(song: Child?): Boolean {
        if (song == null) return false
        val plays = song.playCount ?: 0L
        return plays == 0L
    }

    fun selectFirstNeverPlayed(songs: List<Child>?, excludedIds: Set<String> = emptySet()): Child? {
        if (songs.isNullOrEmpty()) return null
        return songs.firstOrNull { song ->
            isNeverPlayed(song) && song.id !in excludedIds
        }
    }

    /**
     * Builds a deduplicated queue starting with [seed] followed by [mixTracks], falling back to
     * [fallbackTracks] when [mixTracks] is empty.
     */
    fun buildSeededQueue(
        seed: Child,
        mixTracks: List<Child>?,
        fallbackTracks: List<Child>? = null,
    ): List<Child> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<Child>()
        result.add(seed)
        seen.add(seed.id)

        val primary = mixTracks.orEmpty().filter { it.id !in seen }
        val rest = if (primary.isNotEmpty()) primary else fallbackTracks.orEmpty()
        for (track in rest) {
            if (seen.add(track.id)) {
                result.add(track)
            }
        }
        return result
    }
}
