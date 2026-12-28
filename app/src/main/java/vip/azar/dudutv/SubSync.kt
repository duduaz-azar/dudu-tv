package vip.azar.dudutv

import kotlin.math.abs

/**
 * Fits one subtitle's timing to another's by comparing WHEN lines start (never what they say), so a Hebrew
 * file made for a different release can be aligned to English subtitles, or to a subtitle track inside the video.
 */
object SubSync {
    private val timing = Regex("""(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})(\s*-->\s*)(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})""")

    private fun ms(h: String, m: String, s: String, f: String) =
        ((h.toLong() * 60 + m.toLong()) * 60 + s.toLong()) * 1000 + f.padEnd(3, '0').toLong()

    private fun fmt(v: Long): String {
        val n = maxOf(0L, v)
        return String.format(java.util.Locale.US, "%02d:%02d:%02d,%03d", n / 3600000, n / 60000 % 60, n / 1000 % 60, n % 1000)
    }

    /** Start time (ms) of every line, in file order. */
    fun starts(srt: String): LongArray = timing.findAll(srt).map { val g = it.groupValues; ms(g[1], g[2], g[3], g[4]) }.toList().toLongArray()

    /** [score] = share of lines that start together with a line of the reference (0..1). */
    class Fit(val text: String, val score: Double)

    // Same speed first; then the usual frame-rate mix-ups (25 / 24 / 23.976 fps).
    private val SCALES = doubleArrayOf(1.0, 25 / 23.976, 23.976 / 25, 25.0 / 24, 24.0 / 25, 24 / 23.976, 23.976 / 24)
    private const val TOL = 350L
    private const val BIN = 100L
    private const val SWITCH = 6.0

    /**
     * Aligns the whole file to [ref] (sorted line starts). Handles a constant shift, a different frame rate and
     * jumps in the middle (cut scenes, ad breaks, a different "previously on"). Null when they don't match.
     */
    fun align(srt: String, ref: LongArray, minScore: Double = 0.45): Fit? {
        val src = starts(srt)
        if (src.size < 20 || ref.size < 20) return null
        var best: LongArray? = null; var bestTotal = 0.0; var bestScale = 1.0
        for (scale in SCALES) {
            val t = LongArray(src.size) { Math.round(src[it] * scale) }
            val cand = peaks(t, ref, 120_000, 14)
            if (cand.isEmpty()) continue
            val (path, total) = viterbi(t, ref, cand)
            if (total > bestTotal * (if (best == null) 1.0 else 1.03)) { bestTotal = total; best = path; bestScale = scale }
        }
        val path = best ?: return null
        val t = LongArray(src.size) { Math.round(src[it] * bestScale) }
        val shift = refine(t, ref, path)
        var hits = 0
        for (i in t.indices) if (abs(nearest(ref, t[i] + shift[i])) <= 250) hits++
        val score = hits.toDouble() / minOf(t.size, ref.size)
        if (score < minScore) return null
        var i = 0
        val out = timing.replace(srt) { m ->
            val g = m.groupValues
            val d = shift[i++]
            fmt(Math.round(ms(g[1], g[2], g[3], g[4]) * bestScale) + d) + g[5] + fmt(Math.round(ms(g[6], g[7], g[8], g[9]) * bestScale) + d)
        }
        return Fit(out, score.coerceAtMost(1.0))
    }

    /** Share of lines two files start at the same moment, as they are. */
    fun same(a: LongArray, b: LongArray): Double =
        if (a.isEmpty() || b.isEmpty()) 0.0 else a.count { abs(nearest(b, it)) <= 300 }.toDouble() / minOf(a.size, b.size)

    /** The shifts that bring the most lines together, best first. */
    private fun peaks(t: LongArray, ref: LongArray, max: Long, count: Int): LongArray {
        val n = (2 * max / BIN).toInt() + 1
        val h = IntArray(n)
        var lo = 0
        for (a in t.sortedArray()) {
            while (lo < ref.size && ref[lo] < a - max) lo++
            var j = lo
            while (j < ref.size && ref[j] <= a + max) { h[((ref[j] - a + max) / BIN).toInt()]++; j++ }
        }
        val s = IntArray(n) { (if (it > 0) h[it - 1] else 0) + 2 * h[it] + (if (it < n - 1) h[it + 1] else 0) }
        val out = ArrayList<Long>()
        for (b in (0 until n).sortedByDescending { s[it] }) {
            if (s[b] == 0 || out.size >= count) break
            val v = b * BIN - max + BIN / 2
            if (out.none { abs(it - v) < 300 }) out += v
        }
        return out.toLongArray()
    }

    /** A shift per line: as many matches as possible with as few jumps as possible. */
    private fun viterbi(t: LongArray, ref: LongArray, cand: LongArray): Pair<LongArray, Double> {
        val k = cand.size
        var dp = DoubleArray(k)
        val from = Array(t.size) { IntArray(k) }
        for (i in t.indices) {
            var top = 0
            for (c in 1 until k) if (dp[c] > dp[top]) top = c
            val next = DoubleArray(k)
            for (c in 0 until k) {
                val r = abs(nearest(ref, t[i] + cand[c]))
                val gain = if (r < TOL) 1.0 - r.toDouble() / TOL * 0.5 else 0.0
                val stay = dp[c]; val jump = dp[top] - SWITCH
                from[i][c] = if (stay >= jump) c else top
                next[c] = maxOf(stay, jump) + gain
            }
            dp = next
        }
        var c = 0
        for (x in 1 until k) if (dp[x] > dp[c]) c = x
        val total = dp[c]
        val path = LongArray(t.size)
        for (i in t.indices.reversed()) { path[i] = cand[c]; c = from[i][c] }
        return path to total
    }

    /** Fine-tunes every stretch by the median distance of its matching lines. */
    private fun refine(t: LongArray, ref: LongArray, path: LongArray): LongArray {
        val out = path.copyOf()
        var a = 0
        while (a < path.size) {
            var b = a
            while (b < path.size && path[b] == path[a]) b++
            val d = (a until b).map { nearest(ref, t[it] + path[it]) }.filter { abs(it) <= TOL }.sorted()
            if (d.isNotEmpty()) for (i in a until b) out[i] += d[d.size / 2]
            a = b
        }
        return out
    }

    /**
     * While playing: the shift that brings [lines] (starts of the subtitle on screen) together with [seen]
     * (starts read from a track inside the video around now). [now] is the shift in use; it is kept
     * unless another one is clearly better. Null = not sure, change nothing.
     */
    fun live(lines: LongArray, seen: LongArray, now: Long, max: Long = 90_000): Long? {
        if (seen.size < 10 || lines.size < 10) return null
        fun hits(d: Long) = seen.count { abs(nearest(lines, it - d)) <= 250 }
        val cand = peaks(lines, seen, max, 12).map { it to hits(it) }.sortedByDescending { it.second }
        val (d, n) = cand.firstOrNull() ?: return null
        val second = cand.firstOrNull { abs(it.first - d) > 700 }?.second ?: 0
        if (n < 8 || n < seen.size * 0.5 || n < second * 1.4) return null
        val off = seen.map { nearest(lines, it - d) }.filter { abs(it) <= 250 }.sorted()
        val fine = d - off[off.size / 2]
        return if (abs(fine - now) < 200) now else fine
    }

    /** Signed distance from [v] to the closest value in the sorted array [a]. */
    private fun nearest(a: LongArray, v: Long): Long {
        if (a.isEmpty()) return Long.MAX_VALUE / 4
        var i = java.util.Arrays.binarySearch(a, v)
        if (i >= 0) return 0
        i = -i - 1
        val hi = if (i < a.size) a[i] - v else Long.MAX_VALUE / 4
        val lo = if (i > 0) a[i - 1] - v else -Long.MAX_VALUE / 4
        return if (abs(lo) < abs(hi)) lo else hi
    }
}
