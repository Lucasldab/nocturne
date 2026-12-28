package io.nocturne.phone.player

import io.nocturne.phone.data.catalog.EnergyScores
import io.nocturne.phone.data.catalog.GenreFamilies
import kotlin.math.abs
import kotlin.random.Random

/**
 * Builds a vibe mix: one song, then others close to it in genre and energy.
 *
 * Distance is 0 for the same genre, 1 for the same family, 2 for a neighbouring
 * family and 4 for the rest, plus one for every [ENERGY_STEP] places of energy
 * between the songs. Only songs under [CLOSE] make a long mix; farther ones are
 * only used, nearest first, to reach [ENOUGH].
 */
object VibeShuffle {
    private const val SIZE = 30
    private const val ENOUGH = 15
    private const val CLOSE = 2.0
    private const val ENERGY_STEP = 25.0

    /** Of the songs after the first, so one big discography cannot fill a mix. */
    const val MAX_PER_ARTIST = 8

    /** In a mix of [ENOUGH] songs, more could not be spread three apart. */
    private const val MIN_PER_ARTIST = 4

    /** Wrong in any other mix, however alike they sound. */
    private val ONLY_AMONG_THEMSELVES = setOf("Christmas", "Comedy")

    private val GUEST = Regex("""\s+[(\[]?(feat\.?|ft\.?|featuring)\s.*$""", RegexOption.IGNORE_CASE)

    data class Song(val id: String, val genre: String?, val artist: String)

    /** Ids in play order, [seed] first. [delayOf] is [SkipShuffle.delay] per song id. */
    fun build(
        seed: Song,
        songs: List<Song>,
        energy: EnergyScores,
        random: Random,
        delayOf: (String) -> Int,
    ): List<String> {
        val ranked = songs
            .filter { it.id != seed.id && !energy.isShort(it.id) }
            .distinctBy { it.id }
            .shuffled(random) // equally close songs take turns between mixes
            .map { it to distance(seed, it, energy) }
            .sortedBy { it.second }

        // Fewer songs per artist until they can be kept three apart, seed included.
        val picked = (MAX_PER_ARTIST downTo MIN_PER_ARTIST).asSequence()
            .map { pick(seed, ranked, it) }
            .run { firstOrNull { fits(seed, it) } ?: last() }

        // The seed holds index 0; reorder() only moves what comes after it.
        val queue = listOf(seed) + picked.shuffled(random)
        val order = SkipShuffle.reorder(queue.indices.toList(), 0, random) { delayOf(queue[it].id) }
            ?: queue.indices.toList()
        val upcoming = order.drop(1).map { queue[it] }
        return listOf(seed.id) + spaceArtists(upcoming, before = seed.artist).map { it.id }
    }

    private fun pick(seed: Song, ranked: List<Pair<Song, Double>>, maxPerArtist: Int): List<Song> {
        val perArtist = HashMap<String, Int>()
        val allowed = ranked.filter { (song, _) ->
            perArtist.merge(mainArtist(song.artist), 1, Int::plus)!! <= maxPerArtist
        }
        val close = allowed.takeWhile { it.second < CLOSE }.take(SIZE)
        val fill = allowed.drop(close.size)
            .filter { (song, _) -> song.genre == seed.genre || song.genre !in ONLY_AMONG_THEMSELVES }
            .take((ENOUGH - close.size).coerceAtLeast(0))
        return (close + fill).map { it.first }
    }

    /** Whether every artist's songs can be three apart; the seed already takes the first place. */
    private fun fits(seed: Song, picked: List<Song>): Boolean =
        picked.groupingBy { mainArtist(it.artist) }.eachCount().all { (artist, n) ->
            if (artist == mainArtist(seed.artist)) 3 * n <= picked.size else 3 * n - 2 <= picked.size
        }

    private fun distance(seed: Song, song: Song, energy: EnergyScores): Double {
        val genre = when {
            seed.genre == null || song.genre == null -> 2.0 // unknown: no better, no worse than a neighbour
            song.genre.equals(seed.genre, ignoreCase = true) -> 0.0
            GenreFamilies.of(song.genre) == GenreFamilies.of(seed.genre) -> 1.0
            GenreFamilies.near(song.genre, seed.genre) -> 2.0
            else -> 4.0
        }
        val a = energy.of(seed.id)
        val b = energy.of(song.id)
        return genre + if (a == null || b == null) 0.0 else abs(a - b) / ENERGY_STEP
    }

    /**
     * [songs] with the same artist at least three songs apart where that can
     * be done, in nearly the same order if that works. [before] played just
     * before them.
     */
    internal fun spaceArtists(songs: List<Song>, before: String?): List<Song> {
        val first = before?.let(::mainArtist)
        val kept = space(songs, first, busiestFirst = false)
        val artists = listOfNotNull(first) + kept.map { mainArtist(it.artist) }
        val spaced = artists.windowed(3, partialWindows = true).all { it.toSet().size == it.size }
        // Taking them in order can leave one artist's songs for the end.
        return if (spaced) kept else space(songs, first, busiestFirst = true)
    }

    private fun space(songs: List<Song>, before: String?, busiestFirst: Boolean): List<Song> {
        val left = songs.toMutableList()
        val recent = ArrayDeque(listOfNotNull(before))
        val out = ArrayList<Song>(songs.size)
        while (left.isNotEmpty()) {
            val counts = left.groupingBy { mainArtist(it.artist) }.eachCount()
            val fits = left.filter { mainArtist(it.artist) !in recent }
            val next = (if (busiestFirst) fits.maxByOrNull { counts.getValue(mainArtist(it.artist)) } else fits.firstOrNull())
                ?: left.firstOrNull { mainArtist(it.artist) != recent.last() }
                ?: left.first()
            left.remove(next)
            out += next
            recent += mainArtist(next.artist)
            if (recent.size > 2) recent.removeFirst()
        }
        return out
    }

    /** The artist without guests: "Polyphia feat. X" is still Polyphia. */
    internal fun mainArtist(name: String): String = name.replace(GUEST, "").trim().lowercase()
}
