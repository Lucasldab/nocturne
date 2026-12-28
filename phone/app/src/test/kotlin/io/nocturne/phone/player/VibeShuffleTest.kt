package io.nocturne.phone.player

import io.nocturne.phone.data.catalog.EnergyScores
import io.nocturne.phone.player.VibeShuffle.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class VibeShuffleTest {
    private fun song(id: String, genre: String?, artist: String = id) = Song(id, genre, artist)

    private fun mix(
        seed: Song,
        songs: List<Song>,
        scores: Map<String, Int?> = emptyMap(),
        random: Random = Random(1),
        delayOf: (String) -> Int = { 0 },
    ) = VibeShuffle.build(seed, songs + seed, EnergyScores(scores), random, delayOf)

    @Test
    fun the_chosen_song_is_first_and_nothing_repeats() {
        val songs = (1..100).map { song("s$it", "Shoegaze") }
        val out = mix(songs[4], songs)
        assertEquals("s5", out.first())
        assertEquals(31, out.size)
        assertEquals(out.size, out.toSet().size)
    }

    @Test
    fun same_genre_beats_family_and_family_beats_the_rest() {
        val same = (1..12).map { song("same$it", "Metalcore") }
        val family = (1..12).map { song("family$it", "Nu Metal") }
        val other = (1..50).map { song("other$it", "Pop") }
        val out = mix(song("seed", "Metalcore"), other + family + same)
        assertEquals((same + family).map { it.id }.toSet(), out.drop(1).toSet())
    }

    @Test
    fun energy_decides_within_a_genre() {
        val songs = (0..99).map { song("s$it", "Pop") }
        val out = mix(song("seed", "Pop"), songs, (0..99).associate { "s$it" to it } + ("seed" to 20))
        assertTrue("$out", out.drop(1).all { it.drop(1).toInt() in 0..36 })
    }

    @Test
    fun a_far_off_energy_is_left_out_even_in_the_same_genre() {
        val near = (1..20).map { song("near$it", "Pop") }
        val far = (1..20).map { song("far$it", "Pop") }
        val out = mix(
            song("seed", "Pop"), near + far,
            near.associate { it.id to 12 } + far.associate { it.id to 90 } + ("seed" to 10),
        )
        assertEquals(near.map { it.id }.toSet(), out.drop(1).toSet())
    }

    @Test
    fun few_close_songs_are_filled_up_to_fifteen_by_energy() {
        val close = (1..4).map { song("close$it", "Slowcore") }
        val calm = (1..20).map { song("calm$it", "Pop") }
        val loud = (1..20).map { song("loud$it", "Pop") }
        val out = mix(
            song("seed", "Slowcore"), loud + calm + close,
            close.associate { it.id to 10 } + calm.associate { it.id to 12 } +
                loud.associate { it.id to 90 } + ("seed" to 10),
        ).drop(1)
        assertEquals(15, out.size)
        assertEquals(4, out.count { it.startsWith("close") })
        assertEquals(11, out.count { it.startsWith("calm") })
    }

    @Test
    fun filling_up_takes_neighbouring_genres_before_strangers() {
        val metal = (1..20).map { song("metal$it", "Alternative Metal") }
        val pop = (1..20).map { song("pop$it", "Pop") }
        val out = mix(
            song("seed", "R&B"), metal + pop,
            metal.associate { it.id to 88 } + pop.associate { it.id to 70 } + ("seed" to 88),
        ).drop(1)
        assertEquals(15, out.size)
        assertTrue("$out", out.all { it.startsWith("pop") })
    }

    @Test
    fun a_short_mix_takes_fewer_songs_per_artist_so_they_can_be_spread() {
        val songs = (1..12).map { song("d$it", "Darkwave", artist = "Boy Harsher") } +
            (1..40).map { song("o$it", "House", artist = "house${it % 20}") }
        val artists = songs.associate { it.id to it.artist }
        repeat(50) { r ->
            val out = mix(song("seed", "Darkwave", artist = "Boy Harsher"), songs, random = Random(r))
                .map { artists[it] ?: "Boy Harsher" }
            for (w in out.windowed(3)) assertEquals("$out", 3, w.toSet().size)
        }
    }

    @Test
    fun christmas_and_comedy_never_fill_up_another_mix() {
        val songs = (1..9).map { song("x$it", "Christmas") } + (1..9).map { song("c$it", "Comedy") }
        assertEquals(listOf("seed"), mix(song("seed", "Pop"), songs))
        assertEquals(10, mix(song("seed", "Christmas"), songs).size)
    }

    @Test
    fun short_tracks_are_left_out_but_can_start_a_mix() {
        val songs = (1..20).map { song("s$it", "Ambient") }
        val scores = mapOf<String, Int?>("s1" to null, "s2" to 90, "seed" to null)
        val out = mix(song("seed", "Ambient"), songs, scores)
        assertEquals("seed", out.first())
        assertTrue("s1" !in out)
        assertTrue("only the genre counts for a short start", "s2" in out)
    }

    @Test
    fun works_by_genre_alone_without_scores() {
        val songs = (1..40).map { song("p$it", "Pop") } + (1..40).map { song("m$it", "Metalcore") }
        assertTrue(mix(song("seed", "Metalcore"), songs).drop(1).all { it.startsWith("m") })
    }

    @Test
    fun an_artist_never_comes_twice_within_three_songs_when_avoidable() {
        val songs = (0 until 30).map { song("s$it", "Rock", artist = "artist${it % 3}") }
        val byId = songs.associateBy { it.id }
        repeat(200) { r ->
            // Ten each of three artists fits only one repeating pattern.
            val out = VibeShuffle.spaceArtists(songs.shuffled(Random(r)), before = null)
            assertEquals(songs.toSet(), out.toSet())
            for (w in out.map { byId.getValue(it.id).artist }.windowed(3)) assertEquals("$w", 3, w.toSet().size)
        }
    }

    @Test
    fun one_artist_cannot_take_over_when_others_are_close() {
        val tool = (1..40).map { song("t$it", "Progressive Metal", artist = "Tool") }
        val rest = (1..40).map { song("r$it", "Progressive Metal") }
        val out = mix(song("seed", "Progressive Metal", artist = "Tool"), tool + rest)
        assertEquals(VibeShuffle.MAX_PER_ARTIST, out.drop(1).count { it.startsWith("t") })
        assertEquals(31, out.size)
    }

    @Test
    fun guests_do_not_make_a_different_artist() {
        for (name in listOf("Polyphia", "Polyphia feat. Aaron Marshall", "polyphia ft. X", "Polyphia featuring Y")) {
            assertEquals("polyphia", VibeShuffle.mainArtist(name))
        }
        assertEquals("tyler, the creator", VibeShuffle.mainArtist("Tyler, The Creator"))
    }

    @Test
    fun often_skipped_songs_come_later() {
        val songs = (1..30).map { song("s$it", "Pop") }
        val mean = (1..300).map { r ->
            mix(song("seed", "Pop"), songs, random = Random(r)) { if (it == "s7") 4 else 0 }.indexOf("s7")
        }.average()
        assertTrue("mean place $mean", mean > 21)
    }
}
