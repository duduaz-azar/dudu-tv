package vip.azar.dudutv

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

const val VLC_UA = "VLC/3.0.20 LibVLC/3.0.20"

object Net {
    private const val TAG = "Net"
    lateinit var cacheDir: File

    /** Normal client for public services (subtitles, metadata, M3U lists). */
    /**
     * The phone's own DNS first; if it can't resolve a name (some phones / private-DNS filters fail on
     * www.azar.vip while Chrome, with its own secure DNS, works), ask Cloudflare / Google over HTTPS instead.
     */
    private val fallbackDns: okhttp3.Dns by lazy {
        val boot = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()
        val cf = okhttp3.dnsoverhttps.DnsOverHttps.Builder().client(boot)
            .url("https://cloudflare-dns.com/dns-query".toHttpUrl())
            .bootstrapDnsHosts(java.net.InetAddress.getByName("1.1.1.1"), java.net.InetAddress.getByName("1.0.0.1")).build()
        val g = okhttp3.dnsoverhttps.DnsOverHttps.Builder().client(boot)
            .url("https://dns.google/dns-query".toHttpUrl())
            .bootstrapDnsHosts(java.net.InetAddress.getByName("8.8.8.8"), java.net.InetAddress.getByName("8.8.4.4")).build()
        object : okhttp3.Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> =
                runCatching { okhttp3.Dns.SYSTEM.lookup(hostname) }.getOrElse { e ->
                    android.util.Log.w("DuduDns", "system DNS failed for $hostname: $e, trying DNS over HTTPS")
                    runCatching { cf.lookup(hostname) }.getOrElse { runCatching { g.lookup(hostname) }.getOrElse { throw e } }
                }
        }
    }

    val strict: OkHttpClient = OkHttpClient.Builder()
        .dns(fallbackDns)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .addInterceptor { c ->
            val r = c.request()
            c.proceed(if (r.header("User-Agent") == null) r.newBuilder().header("User-Agent", "DuduTV/1.0 (Android TV app)").build() else r)
        }
        .build()

    /**
     * IPTV panels often run old TLS with self-signed certificates and only answer VLC.
     * This client is used only for the user's own Xtream servers and their streams/posters.
     */
    val iptv: OkHttpClient by lazy {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trustAll), SecureRandom()) }
        OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .connectionSpecs(listOf(ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT))
            .followRedirects(true).followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .addInterceptor { c ->
                val r = c.request()
                val h = r.url.host
                val ua = if (h.endsWith("wikimedia.org") || h.endsWith("wikipedia.org") || h.endsWith("tvmaze.com")) "DuduTV/1.0 (Android TV app)" else VLC_UA
                c.proceed(if (r.header("User-Agent") == null) r.newBuilder().header("User-Agent", ua).build() else r)
            }
            .build()
    }

    fun init(ctx: Context) { cacheDir = File(ctx.cacheDir, "catalog").apply { mkdirs() } }

    suspend fun bytes(url: String, client: OkHttpClient = strict, headers: Map<String, String> = emptyMap()): ByteArray =
        withContext(Dispatchers.IO) {
            val b = Request.Builder().url(url)
            headers.forEach { (k, v) -> b.header(k, v) }
            client.newCall(b.build()).execute().use {
                if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                it.body?.bytes() ?: ByteArray(0)
            }
        }

    suspend fun text(url: String, client: OkHttpClient = strict): String = String(bytes(url, client), Charsets.UTF_8)

    suspend fun json(url: String): JSONObject = JSONObject(text(url))

    /** Cached GET (disk), refreshed after [ttlMs] or when [force]. */
    suspend fun cached(name: String, url: String, client: OkHttpClient, force: Boolean, ttlMs: Long = 12 * 3600_000L): String =
        withContext(Dispatchers.IO) {
            val f = File(cacheDir, name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
            if (!force && f.exists() && System.currentTimeMillis() - f.lastModified() < ttlMs) return@withContext f.readText()
            try {
                val t = text(url, client); f.writeText(t); t
            } catch (e: Exception) {
                if (f.exists()) f.readText().also { Log.w(TAG, "using stale cache for $name: $e") } else throw e
            }
        }

    /** Like [cached] but streams the body to disk and returns the file (catalogs can be 100MB+). */
    suspend fun cachedFile(name: String, url: String, client: OkHttpClient, force: Boolean, ttlMs: Long = 12 * 3600_000L): File =
        withContext(Dispatchers.IO) {
            val f = File(cacheDir, name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
            if (!force && f.exists() && f.length() > 0 && System.currentTimeMillis() - f.lastModified() < ttlMs) return@withContext f
            val tmp = File(cacheDir, f.name + ".tmp")
            try {
                client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                    tmp.outputStream().use { out -> r.body!!.byteStream().copyTo(out, 64 * 1024) }
                }
                tmp.renameTo(f)
                f
            } catch (e: Exception) {
                tmp.delete()
                if (f.exists() && f.length() > 0) f.also { Log.w(TAG, "using stale cache for $name: $e") } else throw e
            }
        }

    fun clearCache() { cacheDir.listFiles()?.forEach { it.delete() } }
}

/**
 * Streams a JSON array of objects (or an object of objects) from a file, giving each object's
 * scalar fields as strings. Nested values are skipped, so memory stays small.
 */
fun streamJsonObjects(f: File, each: (Map<String, String>) -> Unit) {
    JsonReader(f.bufferedReader(Charsets.UTF_8, 64 * 1024)).use { r ->
        r.isLenient = true
        fun readObj() {
            val m = HashMap<String, String>(16)
            r.beginObject()
            while (r.hasNext()) {
                val k = r.nextName()
                when (r.peek()) {
                    JsonToken.STRING, JsonToken.NUMBER -> m[k] = r.nextString()
                    JsonToken.BOOLEAN -> m[k] = r.nextBoolean().toString()
                    JsonToken.NULL -> r.nextNull()
                    else -> r.skipValue()
                }
            }
            r.endObject()
            each(m)
        }
        when (r.peek()) {
            JsonToken.BEGIN_ARRAY -> {
                r.beginArray()
                while (r.hasNext()) if (r.peek() == JsonToken.BEGIN_OBJECT) readObj() else r.skipValue()
                r.endArray()
            }
            JsonToken.BEGIN_OBJECT -> {
                r.beginObject()
                while (r.hasNext()) { r.nextName(); if (r.peek() == JsonToken.BEGIN_OBJECT) readObj() else r.skipValue() }
                r.endObject()
            }
            else -> Unit
        }
    }
}

fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

/** JSON arrays from panels are sometimes objects keyed by index. */
fun jsonList(text: String): List<JSONObject> = runCatching {
    val t = text.trim()
    if (t.startsWith("[")) JSONArray(t).let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }
    else JSONObject(t).let { o -> o.keys().asSequence().mapNotNull { o.optJSONObject(it) }.toList() }
}.getOrDefault(emptyList())

private fun num(x: Any?): Double = x?.toString()?.toDoubleOrNull() ?: 0.0

data class Episode(
    val id: Int, val season: Int, val num: Int, val title: String, val ext: String,
    val plot: String, val duration: Int, val image: String,
)

data class Details(
    val plot: String, val cast: String, val director: String, val genre: String, val year: String,
    val duration: Int, val backdrop: String, val poster: String, val rating: Double, val ext: String?,
    val imdb: String?, val tmdb: String?, val oname: String,
    val seasons: Map<Int, List<Episode>> = emptyMap(),
)

// ------------------------------------------------------------------------------------------
object Xtream {
    private fun base(a: Account) = a.server.trim().trimEnd('/').let { if (it.startsWith("http")) it else "http://$it" }
    fun api(a: Account, action: String? = null, extra: String = "") =
        "${base(a)}/player_api.php?username=${enc(a.user)}&password=${enc(a.pass)}" +
            (if (action != null) "&action=$action" else "") + extra

    /** "Now / next" programme guide for one live channel (Xtream short EPG; titles come base64-encoded). */
    fun epgUrl(a: Account, streamId: String) = api(a, "get_short_epg", "&stream_id=$streamId&limit=4")

    data class Prog(val title: String, val start: Long, val end: Long)

    suspend fun epg(url: String): List<Prog> = withContext(Dispatchers.IO) {
        val body = Net.iptv.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { it.body?.string().orEmpty() }
        val arr = org.json.JSONObject(body).optJSONArray("epg_listings") ?: return@withContext emptyList()
        fun b64(s: String) = runCatching { String(android.util.Base64.decode(s, android.util.Base64.DEFAULT), Charsets.UTF_8) }.getOrDefault(s)
        val now = System.currentTimeMillis() / 1000
        (0 until arr.length()).map { arr.getJSONObject(it) }.map { o ->
            Prog(b64(o.optString("title")).trim(), o.optString("start_timestamp").toLongOrNull() ?: 0, o.optString("stop_timestamp").toLongOrNull() ?: 0)
        }.filter { it.title.isNotBlank() && it.end > now }.sortedBy { it.start }
    }

    fun liveUrl(a: Account, id: String, ext: String) = "${base(a)}/live/${a.user}/${a.pass}/$id.$ext"
    fun movieUrl(a: Account, id: Int, ext: String) = "${base(a)}/movie/${a.user}/${a.pass}/$id.$ext"
    fun episodeUrl(a: Account, id: Int, ext: String) = "${base(a)}/series/${a.user}/${a.pass}/$id.$ext"

    private val mem = HashMap<String, Any>()
    fun clearMem() { mem.clear() }

    private fun catAction(kind: String) = when (kind) { "live" -> "get_live_categories"; "movie" -> "get_vod_categories"; else -> "get_series_categories" }
    private fun itemsAction(kind: String) = when (kind) { "live" -> "get_live_streams"; "movie" -> "get_vod_streams"; else -> "get_series" }

    /** "account:category id" → folder name, filled whenever the folders are read. */
    val catNames = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** All folders of this account for live / movie / series (small request). */
    suspend fun categories(a: Account, kind: String, force: Boolean = false): List<Category> {
        val f = Net.cachedFile("${a.id}.$kind.cats.json", api(a, catAction(kind)), Net.iptv, force)
        return withContext(Dispatchers.Default) {
            val cl = ArrayList<Category>()
            streamJsonObjects(f) { cl += Category(it["category_id"].orEmpty(), it["category_name"].orEmpty()) }
            for (c in cl) catNames["${a.id}:${c.id}"] = c.name
            cl.distinctBy { it.id }
        }
    }

    private fun parseLive(a: Account, f: File, only: Set<String>?, seen: HashSet<String>, out: MutableList<LiveCh>): Int {
        var foreign = 0
        val hdr = mapOf("User-Agent" to VLC_UA)
        streamJsonObjects(f) {
            val id = it["stream_id"].orEmpty()
            val cat = it["category_id"].orEmpty()
            if (only != null && cat !in only) { foreign++; return@streamJsonObjects }
            if (id.isNotEmpty() && seen.add(id)) out += LiveCh(
                a.id, id, it["name"].orEmpty(), cat, it["stream_icon"].orEmpty(),
                liveUrl(a, id, "ts"), liveUrl(a, id, "m3u8"), hdr,
            )
        }
        return foreign
    }

    private val yearRe = Regex("\\((19|20)\\d\\d\\)")

    private fun parseVod(a: Account, kind: String, f: File, only: Set<String>?, seen: HashSet<Int>, out: MutableList<VodItem>): Int {
        var foreign = 0
        val movies = kind == "movie"
        streamJsonObjects(f) { m ->
            val cat = m["category_id"].orEmpty()
            if (only != null && cat !in only) { foreign++; return@streamJsonObjects }
            val id = (if (movies) m["stream_id"] else m["series_id"])?.toDoubleOrNull()?.toInt() ?: return@streamJsonObjects
            if (!seen.add(id)) return@streamJsonObjects
            val name = m["name"].orEmpty()
            val r5 = num(m["rating_5based"])
            val rating = if (r5 > 0) r5 * 2 else num(m["rating"])
            out += if (movies) VodItem(
                a.id, "movie", id, name, cat, m["stream_icon"].orEmpty(), rating,
                m["year"].orEmpty().take(4).ifBlank { yearRe.find(name)?.value?.trim('(', ')') ?: "" },
                m["container_extension"].orEmpty().ifBlank { "mp4" }, m["added"]?.toLongOrNull() ?: 0L,
            ) else VodItem(
                a.id, "series", id, name, cat, m["cover"].orEmpty(), rating,
                (m["releaseDate"] ?: m["release_date"]).orEmpty().take(4), "mkv", m["last_modified"]?.toLongOrNull() ?: 0L,
            )
        }
        return foreign
    }

    /**
     * Downloads only the chosen folders, one request per folder. Panels that ignore category_id
     * are detected (they return other folders too) and then the full list is downloaded once and filtered.
     */
    private suspend fun <T> loadSelected(
        a: Account, kind: String, force: Boolean,
        parse: (File, Set<String>?, MutableList<T>) -> Int,
    ): Pair<List<Category>, List<T>> {
        val all = categories(a, kind, force)
        val sel = Folders.selected(a, kind, all)
        val k = "$kind:${a.id}:${sel.sorted().hashCode()}"
        @Suppress("UNCHECKED_CAST")
        if (!force) (mem[k] as? Pair<List<Category>, List<T>>)?.let { return it }
        val cats = all.filter { it.id in sel }
        val out = ArrayList<T>()
        if (cats.isNotEmpty()) {
            val ttl = if (kind == "live") 6 * 3600_000L else 12 * 3600_000L
            val fullName = "${a.id}.$kind.json"
            val noFilter = Folders.panelIgnoresCategory(a.id)
            if (noFilter) {
                val f = Net.cachedFile(fullName, api(a, itemsAction(kind)), Net.iptv, force, ttl)
                withContext(Dispatchers.Default) { parse(f, sel, out) }
            } else {
                val first = cats.first()
                val f0 = Net.cachedFile("${a.id}.$kind.c${first.id}.json", api(a, itemsAction(kind), "&category_id=${enc(first.id)}"), Net.iptv, force, ttl)
                val foreign = withContext(Dispatchers.Default) { parse(f0, sel, out) }
                if (foreign > 0) {
                    // This panel ignores category_id: fall back to one full download.
                    Folders.setPanelIgnoresCategory(a.id)
                    f0.delete()
                    out.clear()
                    val f = Net.cachedFile(fullName, api(a, itemsAction(kind)), Net.iptv, force, ttl)
                    withContext(Dispatchers.Default) { parse(f, sel, out) }
                } else {
                    val gate = Semaphore(4)
                    val files = coroutineScope {
                        cats.drop(1).map { c ->
                            async {
                                gate.withPermit {
                                    runCatching {
                                        Net.cachedFile("${a.id}.$kind.c${c.id}.json", api(a, itemsAction(kind), "&category_id=${enc(c.id)}"), Net.iptv, force, ttl)
                                    }.getOrNull()
                                }
                            }
                        }.awaitAll()
                    }
                    withContext(Dispatchers.Default) { files.filterNotNull().forEach { parse(it, sel, out) } }
                }
            }
        }
        val r = cats to out as List<T>
        mem[k] = r
        return r
    }

    suspend fun live(a: Account, force: Boolean = false): Pair<List<Category>, List<LiveCh>> {
        val seen = HashSet<String>()
        return loadSelected<LiveCh>(a, "live", force) { f, only, out -> parseLive(a, f, only, seen, out) }
    }

    suspend fun vod(a: Account, kind: String, force: Boolean = false): Pair<List<Category>, List<VodItem>> {
        val seen = HashSet<Int>()
        return loadSelected<VodItem>(a, kind, force) { f, only, out -> parseVod(a, kind, f, only, seen, out) }
    }

    private fun hints(i: JSONObject): Triple<String?, String?, String> {
        val imdb = Regex("tt\\d{7,9}").find(i.toString())?.value
        val tmdb = (i.optString("tmdb_id").ifBlank { i.optString("tmdb") }).takeIf { it.matches(Regex("\\d+")) }
        return Triple(imdb, tmdb, i.optString("o_name").ifBlank { i.optString("original_name") }.ifBlank { i.optString("name") })
    }

    private fun firstOf(x: Any?): String = when (x) {
        is JSONArray -> if (x.length() > 0) x.optString(0) else ""
        null -> ""
        else -> x.toString()
    }

    suspend fun movieInfo(a: Account, id: Int): Details {
        val j = JSONObject(Net.text(api(a, "get_vod_info", "&vod_id=$id"), Net.iptv))
        val i = j.optJSONObject("info") ?: JSONObject()
        val (imdb, tmdb, oname) = hints(i)
        return Details(
            i.optString("plot").ifBlank { i.optString("description") }, i.optString("cast").ifBlank { i.optString("actors") },
            i.optString("director"), i.optString("genre"), (i.optString("releasedate").ifBlank { i.optString("release_date") }).take(4),
            i.optInt("duration_secs"), firstOf(i.opt("backdrop_path")), i.optString("movie_image").ifBlank { i.optString("cover_big") },
            num(i.opt("rating")), j.optJSONObject("movie_data")?.optString("container_extension")?.ifBlank { null },
            imdb, tmdb, oname,
        )
    }

    suspend fun seriesInfo(a: Account, id: Int): Details {
        val j = JSONObject(Net.text(api(a, "get_series_info", "&series_id=$id"), Net.iptv))
        val i = j.optJSONObject("info") ?: JSONObject()
        val (imdb, tmdb, oname) = hints(i)
        val seasons = sortedMapOf<Int, List<Episode>>()
        val eps = j.opt("episodes")
        val entries: List<Pair<String, Any?>> = when (eps) {
            is JSONObject -> eps.keys().asSequence().map { it to eps.opt(it) }.toList()
            is JSONArray -> (0 until eps.length()).map { (it + 1).toString() to eps.opt(it) }
            else -> emptyList()
        }
        for ((sk, v) in entries) {
            val list = when (v) {
                is JSONArray -> (0 until v.length()).mapNotNull { v.optJSONObject(it) }
                is JSONObject -> v.keys().asSequence().mapNotNull { v.optJSONObject(it) }.toList()
                else -> emptyList()
            }
            val sn = sk.toIntOrNull() ?: list.firstOrNull()?.optInt("season") ?: 0
            seasons[sn] = list.map { e ->
                val inf = e.optJSONObject("info") ?: JSONObject()
                Episode(
                    e.optInt("id"), sn, e.optInt("episode_num"), e.optString("title"),
                    e.optString("container_extension").ifBlank { "mkv" }, inf.optString("plot"),
                    inf.optInt("duration_secs"), inf.optString("movie_image").ifBlank { inf.optString("cover_big") },
                )
            }.filter { it.id != 0 }.distinctBy { it.id }.sortedBy { it.num }
        }
        return Details(
            i.optString("plot"), i.optString("cast"), i.optString("director"), i.optString("genre"),
            (i.optString("releaseDate").ifBlank { i.optString("release_date") }).take(4), 0,
            firstOf(i.opt("backdrop_path")), i.optString("cover"), num(i.opt("rating")), null, imdb, tmdb, oname, seasons,
        )
    }

    suspend fun check(a: Account): String {
        val info = JSONObject(Net.text(api(a), Net.iptv)).optJSONObject("user_info") ?: throw IOException("תשובה לא צפויה מהשרת")
        if (info.optString("auth") == "0") throw IOException("שם משתמש או סיסמה שגויים")
        return "סטטוס: ${info.optString("status")} · חיבורים: ${info.optString("max_connections")}"
    }
}

// ------------------------------------------------------------------------------------------
object M3u {
    private val mem = HashMap<String, Pair<List<Category>, List<LiveCh>>>()
    fun clearMem() { mem.clear() }

    suspend fun categories(a: Account, force: Boolean = false): List<Category> = all(a, force).first

    suspend fun live(a: Account, force: Boolean = false): Pair<List<Category>, List<LiveCh>> {
        val (cats, chans) = all(a, force)
        val sel = Folders.selected(a, "live", cats)
        return cats.filter { it.id in sel } to chans.filter { it.cat in sel }
    }
    private val attr = Regex("([\\w-]+)=\"([^\"]*)\"")

    private suspend fun all(a: Account, force: Boolean): Pair<List<Category>, List<LiveCh>> {
        if (!force) mem[a.id]?.let { return it }
        val file = Net.cachedFile("${a.id}.m3u", a.url, Net.iptv, force, 24 * 3600_000L)
        val chans = ArrayList<LiveCh>()
        var name = ""; var logo = ""; var group = ""; val headers = HashMap<String, String>()
        withContext(Dispatchers.IO) { file.bufferedReader().useLines { lines -> for (raw in lines) {
            val line = raw.trim()
            when {
                line.startsWith("#EXTINF") -> {
                    val attrs = attr.findAll(line).associate { it.groupValues[1] to it.groupValues[2] }
                    name = line.substringAfterLast(",").trim()
                    logo = attrs["tvg-logo"].orEmpty()
                    group = attrs["group-title"].orEmpty().split(';').first().trim().ifBlank { "כללי" }
                    headers.clear()
                    attrs["http-user-agent"]?.let { headers["User-Agent"] = it }
                    attrs["http-referrer"]?.let { headers["Referer"] = it }
                }
                line.startsWith("#EXTVLCOPT:http-user-agent=") -> headers["User-Agent"] = line.substringAfter("=")
                line.startsWith("#EXTVLCOPT:http-referrer=") -> headers["Referer"] = line.substringAfter("=")
                line.isNotEmpty() && !line.startsWith("#") -> {
                    if (name.isNotEmpty()) chans += LiveCh(a.id, chans.size.toString(), name, group, logo, line, null, HashMap(headers))
                    name = ""
                }
            }
        } } }
        val cats = chans.map { it.cat }.distinct().map { Category(it, it) }
        return (cats to chans).also { mem[a.id] = it }
    }
}

suspend fun liveOf(a: Account, force: Boolean = false) = if (a.isXtream) Xtream.live(a, force) else M3u.live(a, force)

suspend fun categoriesOf(a: Account, kind: String): List<Category> =
    if (a.isXtream) Xtream.categories(a, kind) else M3u.categories(a)

/** Which folders to download, per account and tab. Default: Israeli / Hebrew folders. */
object Folders {
    private val israeli = Regex("^\\s*(IL|ISR)\\b|\\bHEB|HEBREW|ISRAEL|עברית|ישראל|\\bIL\\s*[|:\\-]", RegexOption.IGNORE_CASE)

    fun isIsraeli(name: String) = israeli.containsMatchIn(name)

    fun selected(a: Account, kind: String, all: List<Category>): Set<String> =
        Store.folders(a.id, kind) ?: if (!a.isXtream) all.map { it.id }.toSet() else all.filter { isIsraeli(it.name) }.map { it.id }.toSet()

    fun panelIgnoresCategory(acc: String) = Store.flag("nocat:$acc")
    fun setPanelIgnoresCategory(acc: String) = Store.setFlag("nocat:$acc")
}

// ------------------------------------------------------------------------------------------
/** Hebrew subtitles from Wizdom, matched by IMDb id. */
object Subs {
    private const val WIZDOM = "https://wizdom.xyz/api"
    const val CINEMETA = "https://v3-cinemeta.strem.io"
    private const val WIKIDATA = "https://www.wikidata.org/w/api.php"

    data class Query(
        val kind: String, val name: String, val year: String, val imdb: String?, val tmdb: String?,
        val oname: String, val season: Int = 0, val episode: Int = 0,
    )

    fun cleanTitle(n: String) = n
        .replace(Regex("^\\s*[A-Z]{2,4}\\s*[-|:]\\s*"), "")
        .replace(Regex("\\[[^]]*]|\\([^)]*\\)"), " ")
        .replace(Regex("\\b(4K|UHD|FHD|HD|SD|HEVC|x26[45]|1080p|720p|2160p|MULTI(-?SUB)?|SUB|DUB(BED)?)\\b", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("[._]"), " ").replace(Regex("\\s+"), " ").trim()

    suspend fun resolveImdb(q: Query): String? {
        q.imdb?.let { return it }
        if (q.tmdb != null) runCatching {
            val prop = if (q.kind == "series") "P4983" else "P4947"
            val s = Net.json("$WIKIDATA?action=query&list=search&format=json&srsearch=${enc("haswbstatement:$prop=${q.tmdb}")}")
            val qid = s.optJSONObject("query")?.optJSONArray("search")?.optJSONObject(0)?.optString("title")
            if (!qid.isNullOrBlank()) {
                val e = Net.json("$WIKIDATA?action=wbgetentities&format=json&props=claims&ids=$qid")
                val id = e.getJSONObject("entities").getJSONObject(qid).getJSONObject("claims").getJSONArray("P345")
                    .getJSONObject(0).getJSONObject("mainsnak").getJSONObject("datavalue").getString("value")
                if (id.startsWith("tt")) return id
            }
        }.onFailure { Log.w("Subs", "wikidata: $it") }
        val year = q.year.ifBlank { Regex("\\b(19|20)\\d\\d\\b").find(q.name)?.value ?: "" }
        val norm = { x: String -> x.lowercase().replace(Regex("[^a-z0-9]"), "") }
        for (n in listOf(q.oname, q.name).map(::cleanTitle).filter { it.contains(Regex("[A-Za-z]")) }.distinct()) {
            runCatching {
                val r = Net.json("$CINEMETA/catalog/${if (q.kind == "series") "series" else "movie"}/top/search=${enc(n)}.json")
                val metas = r.optJSONArray("metas") ?: return@runCatching
                val list = (0 until metas.length()).mapNotNull { metas.optJSONObject(it) }
                    .filter { (it.optString("imdb_id").ifBlank { it.optString("id") }).matches(Regex("tt\\d+")) }
                val y = { m: JSONObject -> m.optString("releaseInfo").ifBlank { m.optString("year") } }
                val pick = list.firstOrNull { year.isNotEmpty() && y(it).startsWith(year) && norm(it.optString("name")) == norm(n) }
                    ?: list.firstOrNull { year.isNotEmpty() && y(it).startsWith(year) }
                    ?: list.firstOrNull { norm(it.optString("name")) == norm(n) }
                if (pick != null) return pick.optString("imdb_id").ifBlank { pick.optString("id") }
            }.onFailure { Log.w("Subs", "cinemeta: $it") }
        }
        return null
    }

    private val langByQid = mapOf(
        "Q1860" to "en", "Q9288" to "he", "Q7737" to "ru", "Q1321" to "es", "Q150" to "fr", "Q188" to "de",
        "Q652" to "it", "Q5146" to "pt", "Q256" to "tr", "Q9176" to "ko", "Q5287" to "ja", "Q7850" to "zh",
        "Q727694" to "zh", "Q9192" to "zh", "Q1568" to "hi", "Q13955" to "ar", "Q9027" to "sv", "Q9035" to "da",
        "Q9043" to "no", "Q25411" to "no", "Q7411" to "nl", "Q809" to "pl", "Q1412" to "fi", "Q9056" to "cs",
        "Q9067" to "hu", "Q9168" to "fa", "Q9217" to "th", "Q8641" to "uk", "Q9083" to "el", "Q7913" to "ro",
    )
    private val origCache = HashMap<String, String?>()

    /** Original language of the title (ISO 639-1) from Wikidata, via its IMDb id. */
    suspend fun originalLanguage(q: Query): String? {
        val imdb = resolveImdb(q) ?: return null
        if (origCache.containsKey(imdb)) return origCache[imdb]
        val lang = runCatching {
            val s = Net.json("$WIKIDATA?action=query&list=search&format=json&srsearch=${enc("haswbstatement:P345=$imdb")}")
            val qid = s.getJSONObject("query").getJSONArray("search").getJSONObject(0).getString("title")
            val e = Net.json("$WIKIDATA?action=wbgetentities&format=json&props=claims&ids=$qid")
            val c = e.getJSONObject("entities").getJSONObject(qid).getJSONObject("claims").getJSONArray("P364")
            val lq = c.getJSONObject(0).getJSONObject("mainsnak").getJSONObject("datavalue").getJSONObject("value").getString("id")
            langByQid[lq]
        }.getOrNull()
        origCache[imdb] = lang
        return lang
    }

    // ---- choosing the subtitle that fits this file, and fixing frame-rate drift
    private val cueRe = Regex("(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{3})")

    private fun lastEndMs(t: String): Long {
        var last = 0L
        for (m in cueRe.findAll(t)) {
            val (h, mi, se, ms) = m.destructured
            val v = ((h.toLong() * 60 + mi.toLong()) * 60 + se.toLong()) * 1000 + ms.toLong()
            if (v > last) last = v
        }
        return last
    }

    /** Rewrites every timestamp: t' = t * scale + offsetMs. */
    fun retime(t: String, scale: Double, offsetMs: Long): String = cueRe.replace(t) { m ->
        val (h, mi, se, ms) = m.destructured
        val v = ((h.toLong() * 60 + mi.toLong()) * 60 + se.toLong()) * 1000 + ms.toLong()
        val n = maxOf(0L, Math.round(v * scale) + offsetMs)
        val sep = if (m.value.contains(',')) "," else "."
        "%02d:%02d:%02d%s%03d".format(n / 3600000, n / 60000 % 60, n / 1000 % 60, sep, n % 1000)
    }

    private suspend fun wizdomTexts(q: Query, max: Int): List<Pair<String, String>> {
        val imdb = resolveImdb(q) ?: return emptyList()
        val list = runCatching {
            JSONArray(Net.text("$WIZDOM/search?action=by_id&imdb=$imdb&season=${q.season}&episode=${q.episode}"))
        }.getOrNull() ?: return emptyList()
        return (0 until minOf(list.length(), max)).mapNotNull { i ->
            val id = list.getJSONObject(i).optString("id")
            runCatching {
                var buf = Net.bytes("$WIZDOM/files/sub/$id")
                if (buf.size > 2 && buf[0] == 0x50.toByte() && buf[1] == 0x4B.toByte()) buf = unzipFirst(buf) ?: return@runCatching null
                "wizdom_$id" to decode(buf)
            }.getOrNull()
        }
    }

    private suspend fun osTexts(q: Query, lang3: String, max: Int): List<Pair<String, String>> {
        val imdb = resolveImdb(q) ?: return emptyList()
        val (type, id) = if (q.kind == "series") "series" to "$imdb:${q.season}:${q.episode}" else "movie" to imdb
        val list = runCatching { Net.json("https://opensubtitles-v3.strem.io/subtitles/$type/$id.json").optJSONArray("subtitles") }.getOrNull() ?: return emptyList()
        val codes = setOf(lang3, lang3.take(2), if (lang3 == "heb") "iw" else lang3)
        return (0 until list.length()).map { list.getJSONObject(it) }.filter { it.optString("lang").lowercase() in codes }.take(max)
            .mapNotNull { o -> runCatching { "os_${o.optString("id")}" to decode(Net.bytes(o.optString("url"))) }.getOrNull() }
            .filter { !it.second.trimStart().startsWith("WEBVTT") }
    }

    /** How well the length fits the video (0 = last line at 95% of it), and the text rescaled for 25 / 23.976 fps when that fits better. */
    private fun fitLength(t: String, durationMs: Long): Pair<String, Double> {
        val end = lastEndMs(t).toDouble()
        if (durationMs <= 0 || end <= 0) return t to 1.0
        val fps = 23.976 / 25.0
        val (scale, score) = listOf(1.0, fps, 1 / fps).map { scale ->
            val r = end * scale / durationMs
            scale to kotlin.math.abs(r - 0.95) + (if (scale != 1.0) 0.03 else 0.0) + (if (r > 1.01) 1.0 else 0.0)
        }.minBy { it.second }
        return (if (scale == 1.0) t else retime(t, scale, 0)) to score
    }

    /** Downloaded subtitles, best match first; [heFit] = how well the first Hebrew one was timed to the English (null = it wasn't). */
    class Found(val he: List<String>, val en: List<String>, val heFit: Double?)

    /**
     * English: the version most others agree with, by length and line times, comes first. Hebrew: every version is
     * aligned to that English one line by line, and the best match comes first; then the versions as they were
     * published, in case the English one belongs to another release. The viewer can switch between them.
     */
    suspend fun synced(query: Query, needHe: Boolean, durationMs: Long): Found = withContext(Dispatchers.IO) {
        val q = query.copy(imdb = resolveImdb(query) ?: return@withContext Found(emptyList(), emptyList(), null))
        val enJob = async { runCatching { osTexts(q, "eng", 4) }.getOrDefault(emptyList()) }
        val wizJob = async { if (needHe) runCatching { wizdomTexts(q, 5) }.getOrDefault(emptyList()) else emptyList() }
        val osHeJob = async { if (needHe) runCatching { osTexts(q, "heb", 4) }.getOrDefault(emptyList()) else emptyList() }
        val ens = enJob.await().map { fitLength(it.second, durationMs) }
        val hes = wizJob.await() + osHeJob.await()
        withContext(Dispatchers.Default) {
            val times = ens.map { SubSync.starts(it.first).sortedArray() }
            val enOrder = ens.indices.sortedBy { i ->
                ens[i].second - 0.05 * ens.indices.count { j -> j != i && SubSync.same(times[i], times[j]) > 0.6 }
            }
            val ref = enOrder.firstOrNull()?.let { times[it] }
            val aligned = if (ref == null) emptyList() else hes.mapNotNull { (id, t) ->
                SubSync.align(t, ref).also { Log.i("Subs", "he $id fit=${it?.score}") }
            }.sortedByDescending { it.score }
            val raw = hes.map { fitLength(it.second, durationMs) }.sortedBy { it.second }.map { it.first }
            Found(distinctTimes(aligned.map { it.text } + raw), distinctTimes(enOrder.map { ens[it].first }), aligned.firstOrNull()?.score)
        }
    }

    /** Drops versions timed the same as an earlier one: switching to them would change nothing. */
    private fun distinctTimes(list: List<String>): List<String> {
        val kept = ArrayList<LongArray>()
        return list.filter { t ->
            val s = SubSync.starts(t).sortedArray()
            (s.isNotEmpty() && kept.none { SubSync.same(s, it) > 0.9 }).also { if (it) kept += s }
        }
    }

    /** Subtitles from the public Stremio OpenSubtitles add-on (no key). lang3: "eng" / "heb". */
    suspend fun openSubs(q: Query, lang3: String, outDir: File): File? {
        val imdb = resolveImdb(q) ?: return null
        val (type, id) = if (q.kind == "series") "series" to "$imdb:${q.season}:${q.episode}" else "movie" to imdb
        val list = Net.json("https://opensubtitles-v3.strem.io/subtitles/$type/$id.json").optJSONArray("subtitles") ?: return null
        val url = (0 until list.length()).map { list.getJSONObject(it) }.firstOrNull { it.optString("lang").lowercase() in setOf(lang3, lang3.take(2), if (lang3 == "heb") "iw" else lang3) }?.optString("url") ?: return null
        val text = decode(Net.bytes(url))
        val f = File(outDir, "os_${lang3}_${id.replace(':', '_')}" + if (text.trimStart().startsWith("WEBVTT")) ".vtt" else ".srt")
        withContext(Dispatchers.IO) { f.writeText(text, Charsets.UTF_8) }
        return f
    }

    /** Downloads the best Hebrew subtitle and returns a UTF-8 .srt file, or null. */
    suspend fun hebrew(q: Query, outDir: File): File? {
        val imdb = resolveImdb(q) ?: return null
        val list = runCatching {
            JSONArray(Net.text("$WIZDOM/search?action=by_id&imdb=$imdb&season=${q.season}&episode=${q.episode}"))
        }.getOrNull() ?: return null
        if (list.length() == 0) return null
        val id = list.getJSONObject(0).optString("id")
        var buf = Net.bytes("$WIZDOM/files/sub/$id")
        if (buf.size > 2 && buf[0] == 0x50.toByte() && buf[1] == 0x4B.toByte()) buf = unzipFirst(buf) ?: return null
        val text = decode(buf)
        val f = File(outDir, "wizdom_$id.srt")
        withContext(Dispatchers.IO) { f.writeText(text, Charsets.UTF_8) }
        return f
    }

    private fun unzipFirst(b: ByteArray): ByteArray? {
        ZipInputStream(ByteArrayInputStream(b)).use { z ->
            while (true) {
                val e = z.nextEntry ?: return null
                if (!e.isDirectory && e.name.lowercase().endsWith(".srt")) return z.readBytes()
            }
        }
    }

    private fun decode(b: ByteArray): String {
        val strip = if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) b.copyOfRange(3, b.size) else b
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(strip)).toString()
        } catch (e: Exception) {
            String(strip, Charset.forName("windows-1255"))
        }
    }
}
