package dev.buyolitsez.b2player

import com.anthropic.core.jsonMapper
import kotlin.math.sqrt

/**
 * How tracks sound: a vector for each, close to each other for tracks that sound alike.
 * [bytes] is sound.bin of the bucket, made by tools/make_sound.py: a line of JSON, then the vectors as signed bytes.
 */
class Sound(private val bytes: ByteArray) {
    private val start = bytes.indexOf('\n'.code.toByte()) + 1
    private val dim: Int
    private val index: Map<String, Int>
    init {
        val head = jsonMapper().readTree(bytes, 0, start)
        dim = head.path("dim").asInt()
        index = head.path("ids").withIndex().associate { (i, id) -> id.asText() to i }
    }

    /**
     * [from], the ones that sound most like the [seeds] together first. A song comes once, and not at all if it is one
     * of the seeds in another version. Tracks that weren't analyzed are left out; empty when none of the seeds was.
     */
    fun closest(seeds: List<Track>, from: List<Track>): List<Track> {
        val mean = direction(seeds) ?: return emptyList()
        val known = seeds.mapTo(HashSet()) { it.searchKey }
        return from.mapNotNull { t -> index[t.id]?.takeIf { t.searchKey !in known }?.let { t to closeness(mean, it) } }
            .sortedByDescending { it.second }.map { it.first }.distinctBy { it.searchKey }
    }

    /** The same for groups of tracks, albums or artists: [from], the ones that sound most like the [seeds] first. */
    fun <T> closestGroups(seeds: List<Track>, from: List<T>, tracks: (T) -> List<Track>): List<T> {
        val mean = direction(seeds) ?: return emptyList()
        return from.mapNotNull { g -> direction(tracks(g))?.let { v -> g to v.indices.sumOf { (v[it] * mean[it]).toDouble() } } }
            .sortedByDescending { it.second }.map { it.first }
    }

    /** Where the [tracks] point together, a vector of length 1, each track counting the same; null when none was analyzed. */
    private fun direction(tracks: List<Track>): FloatArray? {
        val sum = FloatArray(dim)
        for (at in tracks.mapNotNull { index[it.id] }) {
            val norm = norm(at)
            for (i in sum.indices) sum[i] += bytes[start + at * dim + i] / norm
        }
        val length = sqrt(sum.fold(0f) { s, x -> s + x * x })
        return if (length == 0f) null else FloatArray(dim) { sum[it] / length }
    }

    private fun closeness(v: FloatArray, at: Int): Float {
        var sum = 0f
        for (i in v.indices) sum += v[i] * bytes[start + at * dim + i]
        return sum / norm(at)
    }

    private fun norm(at: Int): Float {
        var sum = 0
        for (i in 0 until dim) { val x = bytes[start + at * dim + i].toInt(); sum += x * x }
        return sqrt(sum.toFloat())
    }
}

/** The first [n] tracks of each artist, in the same order. */
fun List<Track>.perArtist(n: Int): List<Track> = perArtist(n) { it.album.artist }

fun <T> List<T>.perArtist(n: Int, artist: (T) -> String): List<T> {
    val taken = HashMap<String, Int>()
    return filter { taken.merge(artist(it).lowercase(), 1, Int::plus)!! <= n }
}
