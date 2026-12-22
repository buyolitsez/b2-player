package dev.buyolitsez.b2player

import kotlin.random.Random

/** What the Discover section offers from the library; each list is in the order to show it. */
class Suggestions(
    /** Liked tracks not played lately, at most one per album. */
    val likes: List<Track>,
    /** Albums added lately that haven't been played or rated. */
    val fresh: List<Album>,
    /** Albums rated 8 and up, not listened through lately. */
    val loved: List<Album>,
    /** Albums never played or rated, by artists with an album rated 8 and up. */
    val unheard: List<Album>,
)

/** Suggestions for [day] (any number that changes daily): the picks stay the same all day and change the next one. */
fun suggest(cat: Catalog, plays: List<Play>, isLiked: (Track) -> Boolean, rating: (Album) -> Double?, now: Long, day: Long): Suggestions {
    val lately = plays.filter { it.time > now - 60 * DAY_MS }.mapNotNullTo(HashSet()) { cat.byId[it.trackId] }
    val listened = lately.groupingBy { it.album }.eachCount().filter { (a, n) -> n * 2 >= a.tracks.size }.keys
    val everPlayed = plays.mapNotNullTo(HashSet()) { cat.byId[it.trackId]?.album }
    val new = cat.albums.filter { it !in everPlayed && rating(it) == null }
    val good = cat.albums.filter { (rating(it) ?: 0.0) >= 8 }
    val goodArtists = good.mapTo(HashSet()) { it.artist.lowercase() }
    val fresh = new.filter { it.added * 1000 > now - 30 * DAY_MS }.sortedByDescending { it.added }.take(SHOWN)
    // Each item draws its own number, so one that leaves (played, unliked) doesn't reshuffle the rest.
    fun <T> List<T>.pick(id: (T) -> String) = sortedBy { Random(id(it).hashCode() * 31L + day).nextInt() }
    return Suggestions(
        likes = cat.tracks.filter { isLiked(it) && it !in lately }.pick { it.id }.distinctBy { it.album }.take(50),
        fresh = fresh,
        loved = good.filter { it !in listened }.pick { it.id }.take(SHOWN),
        unheard = (new - fresh.toSet()).filter { it.artist.lowercase() in goodArtists }.pick { it.id }.take(SHOWN),
    )
}

private const val DAY_MS = 86_400_000L
private const val SHOWN = 12
