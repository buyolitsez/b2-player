package dev.buyolitsez.b2player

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
 * Albums never played or rated, by artists without an album rated 8 and up: each [day] another 50 of the 150 with the
 * best guess at their rating, if it is above the average. The guess is learned anew each time from the rated albums and
 * how they sound, without [NOT_LEARNED]. Checked on the ratings themselves, see docs/PERF.md.
 */
fun mightLike(cat: Catalog, plays: List<Play>, rating: (Album) -> Double?, sound: Sound, day: Long): List<Album> {
    val rated = cat.albums.mapNotNull { a -> rating(a)?.let { a to it } }
    val (sounds, ratings) = rated.filter { (a) -> !a.dir.startsWith(NOT_LEARNED) }
        .mapNotNull { (a, r) -> sound.direction(a.tracks)?.let { it to r } }.unzip()
    if (ratings.isEmpty()) return emptyList()
    val guess = learn(sounds, ratings)
    val average = ratings.average()
    val goodArtists = rated.filter { it.second >= 8 }.mapTo(HashSet()) { it.first.artist.lowercase() }
    val played = plays.mapNotNullTo(HashSet()) { cat.byId[it.trackId]?.album }
    return cat.albums.filter { it !in played && rating(it) == null && it.artist.lowercase() !in goodArtists && it.duration >= 20 * 60 }
        .mapNotNull { a -> sound.direction(a.tracks)?.let { a to guess(it) } }
        .filter { it.second > average }.sortedByDescending { it.second }.map { it.first }
        .take(150).shuffled(Random(day))
        // Three from a folder like "jazz/<artist>", where the artist comes under many names, and ten from "jazz":
        // otherwise classical, most of what is unheard, fills the list.
        .perArtist(1) { it.artist }.perArtist(3) { it.dir.split('/').take(2).joinToString("/") }
        .perArtist(10) { it.dir.substringBefore('/') }.take(50)
}

/** Russian rock got its 10s for what it meant long ago, not for how it sounds. */
private const val NOT_LEARNED = "russian_rock/"

/** Ridge regression: a weight for each number of [x] that brings their weighted sum closest to [y]. */
private fun learn(x: List<FloatArray>, y: List<Double>): (FloatArray) -> Double {
    val n = x[0].size
    val meanX = DoubleArray(n) { i -> x.sumOf { it[i].toDouble() } / x.size }
    val meanY = y.average()
    // Each row is an equation for the weights, its right side last. The 3 holds the weights back, so chance counts less.
    val rows = Array(n) { i -> DoubleArray(n + 1) { j -> if (i == j) 3.0 else 0.0 } }
    x.forEachIndexed { k, v ->
        val d = DoubleArray(n + 1) { if (it < n) v[it] - meanX[it] else y[k] - meanY }
        for (i in 0 until n) for (j in 0..n) rows[i][j] += d[i] * d[j]
    }
    for (i in 0 until n) for (r in 0 until n) if (r != i) {
        val f = rows[r][i] / rows[i][i]
        for (j in i..n) rows[r][j] -= f * rows[i][j]
    }
    return { v -> meanY + (0 until n).sumOf { (v[it] - meanX[it]) * rows[it][n] / rows[it][it] } }
}

private const val DAY_MS = 86_400_000L
