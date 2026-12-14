package vip.azar.dudutv

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class Account(
    val id: String,
    val type: String, // "xtream" | "m3u"
    val name: String,
    val server: String = "",
    val user: String = "",
    val pass: String = "",
    val url: String = "",
) {
    val isXtream get() = type == "xtream"
    fun toJson() = JSONObject().put("id", id).put("type", type).put("name", name)
        .put("server", server).put("user", user).put("pass", pass).put("url", url)

    companion object {
        fun from(o: JSONObject) = Account(
            o.getString("id"), o.optString("type", "xtream"), o.optString("name"),
            o.optString("server"), o.optString("user"), o.optString("pass"), o.optString("url"),
        )

        /** Free, legal Israeli channels from iptv-org. Always available, no account details. */
        val FREE_IL = Account("free-il", "m3u", "ערוצים חופשיים", url = "https://iptv-org.github.io/iptv/countries/il.m3u")
    }
}

data class Category(val id: String, val name: String)

data class LiveCh(
    val acc: String, val id: String, val name: String, val cat: String, val logo: String,
    val url: String, val altUrl: String? = null, val headers: Map<String, String> = emptyMap(),
) {
    val key get() = "l:$acc:$id"
}

data class VodItem(
    val acc: String, val kind: String, val id: Int, val name: String, val cat: String,
    val poster: String, val rating: Double, val year: String, val ext: String, val added: Long,
) {
    val key get() = (if (kind == "series") "s:" else "m:") + "$acc:$id"
    fun toJson() = JSONObject().put("acc", acc).put("kind", kind).put("id", id).put("name", name)
        .put("cat", cat).put("poster", poster).put("rating", rating).put("year", year)
        .put("ext", ext).put("added", added)

    companion object {
        fun from(o: JSONObject) = VodItem(
            o.getString("acc"), o.getString("kind"), o.getInt("id"), o.optString("name"), o.optString("cat"),
            o.optString("poster"), o.optDouble("rating", 0.0), o.optString("year"), o.optString("ext", "mp4"), o.optLong("added"),
        )
    }
}

data class Progress(val pos: Long, val dur: Long, val ts: Long, val item: VodItem?, val epId: Int?, val label: String, val tg: JSONObject? = null)

object Store {
    private lateinit var p: SharedPreferences

    val accounts = MutableStateFlow<List<Account>>(emptyList())
    val favorites = MutableStateFlow<Map<String, JSONObject>>(emptyMap())
    val progressVersion = MutableStateFlow(0)
    val tgKeys = MutableStateFlow<Pair<Int, String>?>(null)
    val recentLive = MutableStateFlow<List<String>>(emptyList())
    val sites = MutableStateFlow<List<Site>>(emptyList())

    private val progress = HashMap<String, JSONObject>()

    fun init(ctx: Context) {
        p = ctx.getSharedPreferences("dudutv", Context.MODE_PRIVATE)
        accounts.value = listOf(Account.FREE_IL) + parseArr(p.getString("accounts", "[]")).map { Account.from(it) }
        favorites.value = parseObj(p.getString("favs", "{}"))
        recentLive.value = p.getString("recentLive", "").orEmpty().split('\n').filter { it.isNotBlank() }
        progress.putAll(parseObj(p.getString("progress", "{}")))
        sites.value = parseArr(p.getString("sites", "[]")).map { Site.from(it) }.filter { it.url.isNotBlank() }
        val id = p.getInt("tgApiId", 0)
        val hash = p.getString("tgApiHash", "").orEmpty()
        tgKeys.value = if (id != 0 && hash.isNotBlank()) id to hash else null
    }

    private fun parseArr(s: String?): List<JSONObject> = runCatching {
        val a = JSONArray(s ?: "[]"); (0 until a.length()).map { a.getJSONObject(it) }
    }.getOrDefault(emptyList())

    private fun parseObj(s: String?): Map<String, JSONObject> = runCatching {
        val o = JSONObject(s ?: "{}"); o.keys().asSequence().associateWith { o.getJSONObject(it) }
    }.getOrDefault(emptyMap())

    // ---- accounts
    fun userAccounts() = accounts.value.filter { it.id != Account.FREE_IL.id }

    fun addAccount(a: Account) {
        val list = userAccounts().filter { it.id != a.id } + a.copy(id = a.id.ifBlank { UUID.randomUUID().toString().take(8) })
        p.edit().putString("accounts", JSONArray(list.map { it.toJson() }).toString()).apply()
        accounts.value = listOf(Account.FREE_IL) + list
    }

    fun removeAccount(id: String) {
        val list = userAccounts().filter { it.id != id }
        p.edit().putString("accounts", JSONArray(list.map { it.toJson() }).toString()).apply()
        accounts.value = listOf(Account.FREE_IL) + list
    }

    fun account(id: String?) = accounts.value.firstOrNull { it.id == id }

    var selectedLive: String
        get() = p.getString("selLive", "") .orEmpty()
        set(v) { p.edit().putString("selLive", v).apply() }
    var subFont: Int
        get() = p.getInt("subFont", 0)
        set(v) { p.edit().putInt("subFont", v).apply() }
    var subSize: Int
        get() = p.getInt("subSize", 100)
        set(v) { p.edit().putInt("subSize", v).apply() }
    var subBack: Int
        get() = p.getInt("subBack", 1)
        set(v) { p.edit().putInt("subBack", v).apply() }

    var uiScale: Float
        get() = p.getFloat("uiScale", 1f)
        set(v) { p.edit().putFloat("uiScale", v).apply() }
    var theme: String
        get() = p.getString("theme", "navy").orEmpty()
        set(v) { p.edit().putString("theme", v).apply() }
    var selectedVod: String
        get() = p.getString("selVod", "").orEmpty()
        set(v) { p.edit().putString("selVod", v).apply() }

    // ---- favorites (VOD items and live channels)
    fun isFav(key: String) = favorites.value.containsKey(key)

    fun toggleFav(key: String, data: JSONObject) {
        val m = favorites.value.toMutableMap()
        if (m.remove(key) == null) m[key] = data
        favorites.value = m
        p.edit().putString("favs", JSONObject(m as Map<*, *>).toString()).apply()
    }

    // ---- watch progress
    fun progress(key: String): Progress? = progress[key]?.let { o ->
        Progress(
            o.optLong("pos"), o.optLong("dur"), o.optLong("ts"),
            o.optJSONObject("item")?.let { runCatching { VodItem.from(it) }.getOrNull() },
            if (o.has("ep")) o.optInt("ep") else null, o.optString("label"), o.optJSONObject("tg"),
        )
    }

    fun saveProgress(key: String, pos: Long, dur: Long, item: VodItem?, epId: Int?, label: String, tg: JSONObject? = null) {
        val o = JSONObject().put("pos", pos).put("dur", dur).put("ts", System.currentTimeMillis()).put("label", label)
        tg?.let { o.put("tg", it) }
        item?.let { o.put("item", it.toJson()) }
        epId?.let { o.put("ep", it) }
        progress[key] = o
        p.edit().putString("progress", JSONObject(progress as Map<*, *>).toString()).apply()
        progressVersion.value++
    }

    /** Items started but not finished, newest first (one entry per movie/series). */
    fun continueWatching(): List<Pair<VodItem, Progress>> {
        val seen = HashSet<String>()
        return progress.keys.mapNotNull { k -> progress(k) }
            .filter { it.item != null && it.pos > 30_000 && (it.dur <= 0 || it.pos < it.dur * 0.95) }
            .sortedByDescending { it.ts }
            .filter { seen.add(it.item!!.key) }
            .map { it.item!! to it }
    }

    fun addRecentLive(key: String) {
        val l = (listOf(key) + recentLive.value.filter { it != key }).take(40)
        recentLive.value = l
        p.edit().putString("recentLive", l.joinToString("\n")).apply()
    }

    /** Movies or series watched recently (finished or not), newest first, as item keys. */
    fun recentVod(kind: String): List<String> {
        val seen = LinkedHashSet<String>()
        progress.keys.mapNotNull { progress(it) }.filter { it.item?.kind == kind && it.pos > 0 }
            .sortedByDescending { it.ts }.forEach { seen += it.item!!.key }
        return seen.toList().take(60)
    }

    // ---- chosen folders per account + tab (null = never chosen, use default rule)
    val foldersVersion = MutableStateFlow(0)

    fun folders(acc: String, kind: String): Set<String>? =
        p.getString("folders:$acc:$kind", null)?.split('\n')?.filter { it.isNotEmpty() }?.toSet()

    fun setFolders(acc: String, kind: String, ids: Set<String>) {
        p.edit().putString("folders:$acc:$kind", ids.joinToString("\n")).apply()
        foldersVersion.value++
    }

    fun flag(k: String) = p.getBoolean(k, false)
    fun setFlag(k: String) { p.edit().putBoolean(k, true).apply() }
    fun clearFlag(k: String) { p.edit().remove(k).apply() }
    fun int(k: String) = p.getInt(k, 0)
    fun setInt(k: String, v: Int) { p.edit().putInt(k, v).apply() }

    /** Watched to the end (or within the last 10 %). */
    fun watched(key: String): Boolean = progress(key)?.let { it.dur > 0 && it.pos >= it.dur * 0.9 } ?: false

    /** Telegram videos started but not finished, newest first. */
    fun continueTelegram(): List<Pair<String, Progress>> =
        progress.keys.filter { it.startsWith("tg:") }.mapNotNull { k -> progress(k)?.let { k to it } }
            .filter { it.second.tg != null && it.second.pos > 30_000 && (it.second.dur <= 0 || it.second.pos < it.second.dur * 0.95) }
            .sortedByDescending { it.second.ts }.take(30)

    // ---- Telegram API keys (entered by the user, never built in)
    fun setTgKeys(id: Int, hash: String) {
        p.edit().putInt("tgApiId", id).putString("tgApiHash", hash.trim()).apply()
        tgKeys.value = id to hash.trim()
    }

    fun clearTgKeys() {
        p.edit().remove("tgApiId").remove("tgApiHash").apply()
        tgKeys.value = null
    }

    // ---- web sites (added by the user; none are built in)
    /** Adds a site, or renames it if the address is already there. Null when the address isn't valid. */
    fun addSite(name: String, raw: String): Site? {
        val url = Site.normalize(raw) ?: return null
        val old = sites.value.firstOrNull { it.url.equals(url, ignoreCase = true) }
        val s = Site(old?.id ?: UUID.randomUUID().toString().take(8), "", url).let { it.copy(name = name.trim().ifBlank { old?.name ?: it.host }) }
        saveSites(if (old != null) sites.value.map { if (it.id == old.id) s else it } else sites.value + s)
        return s
    }

    fun removeSite(id: String) = saveSites(sites.value.filter { it.id != id })

    private fun saveSites(list: List<Site>) {
        p.edit().putString("sites", JSONArray(list.map { it.toJson() }).toString()).apply()
        sites.value = list
    }
}
