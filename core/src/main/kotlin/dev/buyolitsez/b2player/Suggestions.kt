package dev.buyolitsez.b2player

import kotlin.math.exp
import kotlin.random.Random

/** What the Discover section offers from the library: whole lists, each in the order to show it. */
class Suggestions(
    /** Albums added lately that haven't been played or rated, newest first. */
    val fresh: List<Album>,
    /** Albums without a rating, played in part, the last played first. */
    val started: List<Album>,
    /** Albums rated 8 and up, not listened through lately. */
    val loved: List<Album>,
    /** Albums never played or rated, by artists with an album rated 8 and up. */
    val unheard: List<Album>,
    /** The other albums never played or rated. */
    val others: List<Album>,
    /** Liked tracks not played lately. */
    val likes: List<Track>,
)

/** Suggestions for [day] (any number that changes daily): the order stays the same all day and changes the next one. */
fun suggest(cat: Catalog, plays: List<Play>, isLiked: (Track) -> Boolean, rating: (Album) -> Double?, now: Long, day: Long): Suggestions {
    val lately = plays.filter { it.time > now - 60 * DAY_MS }.mapNotNullTo(HashSet()) { cat.byId[it.trackId] }
    val listened = lately.groupingBy { it.album }.eachCount().filter { (a, n) -> n * 2 >= a.tracks.size }.keys
    val lastPlay = HashMap<Track, Long>()
    for (p in plays) cat.byId[p.trackId]?.let { lastPlay.merge(it, p.time, ::maxOf) }
    val played = lastPlay.keys.groupBy { it.album }
    val (rated, unrated) = cat.albums.partition { rating(it) != null }
    val good = rated.filter { rating(it)!! >= 8 }
    val goodArtists = good.mapTo(HashSet()) { it.artist.lowercase() }
    val (fresh, old) = unrated.filter { it !in played }.partition { it.added * 1000 > now - 30 * DAY_MS }
    val (unheard, others) = old.partition { it.artist.lowercase() in goodArtists }
    // One track may have come up in a shuffle, so an album counts as started from the second.
    val started = unrated.filter { a -> played[a].orEmpty().size.let { it >= 2 && it < a.tracks.size * 0.8 } }
    // Each item draws its own number, so one that leaves (played, unliked) doesn't reshuffle the rest.
    // One per artist comes first: otherwise an artist with a hundred likes fills the top.
    fun <T> List<T>.shuffled(id: (T) -> String, artist: (T) -> String): List<T> {
        val all = sortedBy { Random(id(it).hashCode() * 31L + day).nextInt() }
        val first = all.distinctBy { artist(it).lowercase() }
        return first + (all - first.toSet())
    }
    fun List<Album>.shuffled() = shuffled({ it.id }, { it.artist })
    return Suggestions(
        fresh = fresh.sortedByDescending { it.added },
        started = started.sortedByDescending { a -> played.getValue(a).maxOf { lastPlay.getValue(it) } },
        loved = good.filter { it !in listened }.shuffled(),
        unheard = unheard.shuffled(),
        others = others.shuffled(),
        likes = cat.tracks.filter { isLiked(it) && it !in lately && it.duration >= 30 }.shuffled({ it.id }, { it.album.artist }),
    )
}

/**
 * Tracks never played that sound like an album played a lot in the last 30 days, another of them each [day].
 * Null when nothing was played or analyzed.
 */
fun soundsLike(cat: Catalog, plays: List<Play>, sound: Sound, now: Long, day: Long): Pair<Album, List<Track>>? {
    val played = plays.mapTo(HashSet()) { it.trackId }
    val from = cat.tracks.filter { it.id !in played && it.duration >= 30 }
    val top = plays.filter { it.time > now - 30 * DAY_MS }.mapNotNull { cat.byId[it.trackId]?.album }
        .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(10).map { it.key }
    return top.shuffled(Random(day)).firstNotNullOfOrNull { a ->
        sound.closest(a.tracks, from.filter { it.album != a }).perArtist(2).take(50).takeIf { it.isNotEmpty() }?.let { a to it }
    }
}

/**
 * Albums never played or rated, by artists without an album rated 8 and up, that sound like what was rated high: the 50
 * with the best guess at their rating, in another order each [day]. The guess is the rating of the 20 rated albums that
 * sound closest, closer ones counting more. Checked on the ratings themselves, see docs/PERF.md.
 */
fun mightLike(cat: Catalog, plays: List<Play>, rating: (Album) -> Double?, sound: Sound, day: Long): List<Album> {
    class Rated(val album: Album, val rating: Double, val sound: FloatArray)
    val rated = cat.albums.mapNotNull { a -> rating(a)?.let { r -> sound.direction(a.tracks)?.let { Rated(a, r, it) } } }
    val good = rated.filter { it.rating >= 8 }
    if (good.isEmpty()) return emptyList()
    val goodArtists = good.mapTo(HashSet()) { it.album.artist.lowercase() }
    val average = rated.sumOf { it.rating } / rated.size
    val played = plays.mapNotNullTo(HashSet()) { cat.byId[it.trackId]?.album }

    class Guess(val album: Album, val rating: Double, val like: Rated)
    val guesses = cat.albums.filter {
        it !in played && rating(it) == null && it.artist.lowercase() !in goodArtists && it.duration >= 20 * 60
    }.mapNotNull { a ->
        val v = sound.direction(a.tracks) ?: return@mapNotNull null
        val closest = rated.map { r -> r to v.indices.sumOf { (v[it] * r.sound[it]).toDouble() } }.sortedByDescending { it.second }
        val near = closest.take(20).map { (r, c) -> r.rating to exp(c / 0.1) }
        Guess(a, near.sumOf { it.first * it.second } / near.sumOf { it.second }, closest.first { it.first.rating >= 8 }.first)
    }
    // Two for each artist they sound like: otherwise one scene rated 10 fills the list.
    return guesses.filter { it.rating > average }.sortedByDescending { it.rating }
        .perArtist(1) { it.album.artist }.perArtist(2) { it.like.album.artist }.take(50).map { it.album }.shuffled(Random(day))
}

private const val DAY_MS = 86_400_000L
