package io.nocturne.phone.data.catalog

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * `recommendations.json` — artists NOT in the library, ranked from
 * ListenBrainz similarity weighted by local plays/pins/likes.
 */
@Serializable
data class RecommendationsJson(
    val v: Int = 1,
    @SerialName("generated_at") val generatedAt: Long = 0L,
    val recommendations: List<Recommendation> = emptyList(),
)

@Serializable
data class Recommendation(
    @SerialName("artist_mbid") val artistMbid: String = "",
    val name: String = "",
    val comment: String = "",
    val score: Double = 0.0,
    /** Owned artists that led here — "because you listen to X". */
    val because: List<String> = emptyList(),
    @SerialName("top_track") val topTrack: String? = null,
    val sharers: Int = 0,
    /** Resolved on the desktop; absent until `nocturne-recommend toptracks` runs. */
    val query: String? = null,
)
