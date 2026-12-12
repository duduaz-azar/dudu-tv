package vip.azar.dudutv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Where the opening titles and the end credits are in an episode, from TheIntroDB (community timestamps,
 * free API, looked up by TMDB / IMDb id + season + episode). Missing data just means no skip button.
 */
object Segments {
    data class Range(val start: Long, val end: Long?) // ms; end null = to the end of the video

    data class Info(val intro: Range?, val credits: Range?)

    suspend fun lookup(q: Subs.Query, durationMs: Long): Info? = withContext(Dispatchers.IO) {
        val id = when {
            !q.tmdb.isNullOrBlank() && q.tmdb.all { it.isDigit() } -> "tmdb_id=${q.tmdb}"
            !q.imdb.isNullOrBlank() -> "imdb_id=${q.imdb}"
            else -> return@withContext null
        }
        val ep = if (q.season > 0 && q.episode > 0) "&season=${q.season}&episode=${q.episode}" else ""
        val dur = if (durationMs > 0) "&duration_ms=$durationMs" else ""
        val url = "https://api.theintrodb.org/v4/media?$id$ep$dur"
        val body = runCatching {
            Net.strict.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { r ->
                if (!r.isSuccessful) null else r.body?.string()
            }
        }.getOrNull() ?: return@withContext null
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return@withContext null
        fun first(key: String): Range? {
            val a = o.optJSONArray(key) ?: return null
            if (a.length() == 0) return null
            val s = a.getJSONObject(0)
            val start = if (s.isNull("start_ms")) 0L else s.optLong("start_ms", 0)
            val end = if (s.isNull("end_ms")) null else s.optLong("end_ms")
            return Range(start, end)
        }
        Info(first("intro"), first("credits")).also { android.util.Log.i("DuduSegments", "$url -> $it") }
    }

    /** No credits data: the end of the last subtitle line is a good guess for where the credits begin. */
    fun lastCueEnd(srt: String): Long? {
        val re = Regex("""-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})""")
        val m = re.findAll(srt).lastOrNull() ?: return null
        val (h, mi, s, ms) = m.destructured
        return ((h.toLong() * 60 + mi.toLong()) * 60 + s.toLong()) * 1000 + ms.padEnd(3, '0').toLong()
    }
}
