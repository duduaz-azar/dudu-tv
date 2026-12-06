package vip.azar.dudutv

import android.util.Log
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

data class Person(val name: String, val qid: String?, val image: String?)
data class Work(val title: String, val year: String, val series: Boolean)

/** Actor photos and filmographies from Wikidata / Wikimedia Commons (free, no key). */
object People {
    private const val WD = "https://www.wikidata.org/w/api.php"
    private const val SPARQL = "https://query.wikidata.org/sparql"
    private val cache = HashMap<String, Person>()
    private val worksCache = HashMap<String, List<Work>>()
    private val gate = Semaphore(4)

    fun names(cast: String): List<String> =
        cast.split(',', '،', ';').map { it.trim() }.filter { it.length in 2..60 }.distinct().take(14)

    /**
     * Cast in billing order with photos: Cinemeta (IMDb order, TMDB photos) first,
     * then the panel's cast list; missing photos are filled from Wikidata.
     */
    suspend fun castFor(q: Subs.Query, panelCast: String): List<Person> {
        val panel = names(panelCast)
        val fromMeta = ArrayList<Person>()
        val imdb = runCatching { Subs.resolveImdb(q) }.getOrNull()
        // Series: TVmaze has the main cast in billing order, with photos.
        if (q.kind == "series") runCatching {
            val show = imdb?.let { runCatching { Net.json("https://api.tvmaze.com/lookup/shows?imdb=$it") }.getOrNull() }
                ?: Net.json("https://api.tvmaze.com/singlesearch/shows?q=${enc(Subs.cleanTitle(q.oname.ifBlank { q.name }))}")
            val arr = org.json.JSONArray(Net.text("https://api.tvmaze.com/shows/${show.getInt("id")}/cast"))
            for (i in 0 until minOf(arr.length(), 16)) {
                val person = arr.getJSONObject(i).optJSONObject("person") ?: continue
                val name = person.optString("name").trim()
                if (name.isEmpty() || fromMeta.any { it.name.equals(name, true) }) continue
                val img = person.optJSONObject("image")?.let { it.optString("medium").ifBlank { it.optString("original") } }?.ifBlank { null }
                fromMeta += Person(name, null, img?.replace("http://", "https://"))
            }
        }.onFailure { Log.w("People", "tvmaze cast: $it") }
        if (fromMeta.isEmpty()) runCatching {
            if (imdb == null) return@runCatching
            val meta = Net.json("${Subs.CINEMETA}/meta/${if (q.kind == "series") "series" else "movie"}/$imdb.json").optJSONObject("meta") ?: return@runCatching
            val cc = meta.optJSONArray("credits_cast")
            if (cc != null && cc.length() > 0) {
                for (i in 0 until minOf(cc.length(), 16)) {
                    val o = cc.getJSONObject(i)
                    val name = o.optString("name").trim()
                    if (name.isEmpty()) continue
                    val pp = o.optString("profile_path").takeIf { it.startsWith("/") }
                    fromMeta += Person(name, null, pp?.let { "https://image.tmdb.org/t/p/w300$it" })
                }
            } else meta.optJSONArray("cast")?.let { a -> for (i in 0 until a.length()) fromMeta += Person(a.getString(i), null, null) }
        }.onFailure { Log.w("People", "cinemeta cast: $it") }
        val known = fromMeta.map { it.name.lowercase() }.toHashSet()
        val all = (fromMeta + panel.filter { it.lowercase() !in known }.map { Person(it, null, null) }).take(16)
        val missing = all.filter { it.image == null }.map { it.name }
        val filled = resolve(missing).associateBy { it.name }
        return all.map { p -> if (p.image == null) filled[p.name] ?: p else p }
    }

    suspend fun resolve(names: List<String>): List<Person> = coroutineScope {
        names.map { n -> async { cache[n] ?: gate.withPermit { lookup(n) }.also { synchronized(cache) { cache[n] = it } } } }.awaitAll()
    }

    private fun commons(file: String) =
        "https://commons.wikimedia.org/wiki/Special:FilePath/" + enc(file.replace(' ', '_')).replace("+", "%20") + "?width=360"

    private suspend fun lookup(name: String): Person = runCatching {
        val r = Net.json("$WD?action=wbsearchentities&format=json&language=en&type=item&limit=6&search=${enc(name)}")
        val arr = r.getJSONArray("search")
        val ids = (0 until arr.length()).map { arr.getJSONObject(it).getString("id") }
        if (ids.isEmpty()) return Person(name, null, null)
        val ents = Net.json("$WD?action=wbgetentities&format=json&props=claims&ids=${ids.joinToString("|")}").getJSONObject("entities")
        for (id in ids) {
            val claims = ents.optJSONObject(id)?.optJSONObject("claims") ?: continue
            val p31 = claims.optJSONArray("P31") ?: continue
            val human = (0 until p31.length()).any {
                p31.getJSONObject(it).optJSONObject("mainsnak")?.optJSONObject("datavalue")?.optJSONObject("value")?.optString("id") == "Q5"
            }
            if (!human) continue
            val img = claims.optJSONArray("P18")?.optJSONObject(0)?.optJSONObject("mainsnak")?.optJSONObject("datavalue")?.optString("value")
            return Person(name, id, img?.let(::commons))
        }
        Person(name, null, null)
    }.getOrElse { Log.w("People", "lookup $name: $it"); Person(name, null, null) }

    /** Films and series this person acted in. */
    suspend fun works(qid: String): List<Work> {
        worksCache[qid]?.let { return it }
        val q = """
            SELECT ?w ?l (MIN(?y) AS ?year) (MAX(?s) AS ?series) WHERE {
              ?w wdt:P161 wd:$qid .
              ?w rdfs:label ?l . FILTER(LANG(?l) = "en")
              OPTIONAL { ?w wdt:P577 ?d . BIND(STR(YEAR(?d)) AS ?y) }
              OPTIONAL { ?w wdt:P31 ?t . FILTER(?t IN (wd:Q5398426, wd:Q1259759, wd:Q581714, wd:Q21191270, wd:Q526877)) BIND(1 AS ?s) }
            } GROUP BY ?w ?l LIMIT 400
        """.trimIndent()
        val j = Net.json("$SPARQL?format=json&query=${enc(q)}")
        val b = j.getJSONObject("results").getJSONArray("bindings")
        val list = (0 until b.length()).map { i ->
            val o = b.getJSONObject(i)
            Work(
                o.getJSONObject("l").getString("value"),
                o.optJSONObject("year")?.optString("value").orEmpty(),
                o.optJSONObject("series")?.optString("value") == "1",
            )
        }.distinctBy { it.title.lowercase() + it.year }.sortedByDescending { it.year }
        worksCache[qid] = list
        return list
    }

    fun norm(t: String) = Subs.cleanTitle(t).lowercase().replace(Regex("\\b(19|20)\\d\\d\\b"), "").replace(Regex("[^\\p{L}\\p{N}]"), "")

    /** Catalog items (movies and series of the chosen folders) matching this person's works. */
    fun match(works: List<Work>, catalog: List<VodItem>): Pair<List<VodItem>, List<Work>> {
        val byNorm = HashMap<String, MutableList<VodItem>>()
        for (it in catalog) byNorm.getOrPut(norm(it.name)) { ArrayList() } += it
        val found = LinkedHashMap<String, VodItem>()
        val missing = ArrayList<Work>()
        for (w in works) {
            val cands = byNorm[norm(w.title)].orEmpty()
                .filter { it.kind == (if (w.series) "series" else "movie") || !w.series }
            val pick = cands.firstOrNull { w.year.isNotEmpty() && it.year == w.year } ?: cands.firstOrNull()
            if (pick != null) found.putIfAbsent(pick.key, pick) else missing += w
        }
        return found.values.toList() to missing
    }
}
