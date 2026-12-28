package io.nocturne.phone.data.catalog

/**
 * Which genres belong together, for vibe mixes. The genres are the ones the
 * desktop curates; one that is missing here is its own family.
 */
object GenreFamilies {
    private val families: Map<String, List<String>> = mapOf(
        "Metal" to listOf(
            "Metalcore", "Progressive Metal", "Alternative Metal", "Nu Metal", "Extreme Metal",
            "Heavy Metal", "Melodic Metalcore", "Metal", "Math Rock",
        ),
        "Rock" to listOf("Rock", "Alternative Rock", "Post-Grunge", "Hard Rock", "Grunge", "Pop Rock", "Indie Rock"),
        "Punk & Emo" to listOf("Punk Rock", "Pop Punk", "Midwest Emo", "Emo", "Post-Hardcore"),
        "Pop" to listOf(
            "Pop", "Dance-Pop", "Electropop", "Alternative Pop", "Indie Pop", "K-Pop", "Hyperpop", "Pop, Rock",
        ),
        "Hip Hop" to listOf("Hip Hop", "Hip-Hop/Rap", "Trap", "Cloud Rap", "Emo Rap", "Trap Metal"),
        "Phonk" to listOf("Phonk", "Brazilian Funk"),
        "R&B & Soul" to listOf("R&B", "Alternative R&B", "Soul"),
        "Dance" to listOf("House", "EDM", "Electronic", "Dubstep", "Techno & Trance", "Funk & Disco"),
        "Dark Synth" to listOf(
            "Darkwave", "Dark Wave", "Synth-Pop", "Synthpop", "Synthwave", "Electroclash", "Witch House",
            "New Wave", "Industrial",
        ),
        "Dreamy & Slow" to listOf("Dream Pop", "Shoegaze", "Slowcore", "Ambient", "Lo-Fi", "Trip Hop"),
        "Folk & Country" to listOf("Folk", "Country"),
        "Jazz & Classical" to listOf("Jazz", "Classical"),
        "World" to listOf("World", "Latin", "MPB", "Afrobeats", "Reggae & Dancehall"),
    )

    private val byGenre: Map<String, String> =
        families.flatMap { (family, genres) -> genres.map { it.lowercase() to family } }.toMap()

    /** Families that still go together when a mix runs out of its own. */
    private val neighbours: Set<Set<String>> = setOf(
        setOf("Metal", "Rock"), setOf("Metal", "Punk & Emo"), setOf("Rock", "Punk & Emo"), setOf("Rock", "Pop"),
        setOf("Pop", "R&B & Soul"), setOf("Pop", "Dance"), setOf("Hip Hop", "R&B & Soul"), setOf("Hip Hop", "Phonk"),
        setOf("Phonk", "Dance"), setOf("Dark Synth", "Dance"), setOf("Dark Synth", "Dreamy & Slow"),
        setOf("Dreamy & Slow", "Folk & Country"), setOf("Dreamy & Slow", "Jazz & Classical"),
        setOf("Dreamy & Slow", "Soundtrack"), setOf("Jazz & Classical", "Soundtrack"),
        setOf("Jazz & Classical", "Folk & Country"), setOf("World", "Pop"),
    )

    fun near(a: String, b: String): Boolean = setOf(of(a), of(b)) in neighbours

    fun of(genre: String): String = byGenre[genre.trim().lowercase()] ?: genre.trim()
}
