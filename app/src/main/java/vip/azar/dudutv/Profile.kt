package vip.azar.dudutv

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Backup profile on www.azar.vip. Everything the user set up (accounts, folders, favourites,
 * progress, theme, size, Telegram keys) is encrypted on the TV with the user's PIN and stored
 * under a random 10-character code. On another TV: code + PIN restores it all, and later changes
 * sync automatically.
 */
object Profile {
    private const val API = "https://www.azar.vip/api/dudutv/profile/"
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private const val TAG = "DuduProfile"

    private lateinit var app: Context
    private lateinit var own: SharedPreferences   // the profile's own code / pin / key (never uploaded as data to sync)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pending: Job? = null

    /** "ABCDE-FGH23" when a profile exists. */
    val code = MutableStateFlow<String?>(null)
    val status = MutableStateFlow("")

    fun init(ctx: Context) {
        app = ctx.applicationContext
        own = app.getSharedPreferences("profile", Context.MODE_PRIVATE)
        code.value = own.getString("id", null)
        status.value = own.getString("last", "").orEmpty()
        // Any settings change → upload a fresh encrypted copy a little later (progress alone waits longer).
        app.getSharedPreferences("dudutv", Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(listener)
    }

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (code.value == null) return@OnSharedPreferenceChangeListener
        schedule(if (key == "progress") 120_000 else 15_000)
    }

    fun pretty(id: String) = id.take(5) + "-" + id.drop(5)
    private fun clean(c: String) = c.uppercase().filter { it in ALPHABET }

    private fun schedule(ms: Long) {
        if (pending?.isActive == true) return
        pending = scope.launch { delay(ms); runCatching { upload() }.onFailure { setStatus("הגיבוי נכשל: ${it.message}") } }
    }

    private fun setStatus(s: String) {
        val t = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.US).format(java.util.Date())
        status.value = "$s ($t)"
        own.edit().putString("last", status.value).apply()
        Log.i(TAG, s)
    }

    // ---- crypto: PBKDF2-SHA256 (150k) → AES-256-GCM; salt = profile code
    private fun key(pin: String, id: String): SecretKeySpec {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val k = f.generateSecret(PBEKeySpec(pin.toCharArray(), ("dudutv:$id").toByteArray(), 150_000, 256)).encoded
        return SecretKeySpec(k, "AES")
    }

    private fun encrypt(plain: String, pin: String, id: String): String {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key(pin, id), GCMParameterSpec(128, iv)) }
        return Base64.encodeToString(iv + c.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun decrypt(blob: String, pin: String, id: String): String {
        val b = Base64.decode(blob, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(pin, id), GCMParameterSpec(128, b, 0, 12)) }
        return String(c.doFinal(b, 12, b.size - 12), Charsets.UTF_8)
    }

    // ---- what is backed up: every setting in the app's main preferences
    private fun snapshot(): JSONObject {
        val out = JSONObject()
        for ((k, v) in app.getSharedPreferences("dudutv", Context.MODE_PRIVATE).all) {
            val e = JSONObject()
            when (v) {
                is String -> e.put("s", v)
                is Int -> e.put("i", v)
                is Long -> e.put("l", v)
                is Float -> e.put("f", v.toDouble())
                is Boolean -> e.put("b", v)
                else -> continue
            }
            out.put(k, e)
        }
        return out
    }

    private fun applySnapshot(o: JSONObject) {
        val ed = app.getSharedPreferences("dudutv", Context.MODE_PRIVATE).edit().clear()
        for (k in o.keys()) {
            val e = o.getJSONObject(k)
            when {
                e.has("s") -> ed.putString(k, e.getString("s"))
                e.has("i") -> ed.putInt(k, e.getInt("i"))
                e.has("l") -> ed.putLong(k, e.getLong("l"))
                e.has("f") -> ed.putFloat(k, e.getDouble("f").toFloat())
                e.has("b") -> ed.putBoolean(k, e.getBoolean("b"))
            }
        }
        ed.commit()
    }

    private var lastBody = ""

    private suspend fun http(method: String, id: String, body: JSONObject? = null): Pair<Int, JSONObject?> = withContext(Dispatchers.IO) {
        // The site's Cloudflare rules only accept API POSTs that carry the site's own Origin.
        val b = Request.Builder().url(API + id).header("Cache-Control", "no-cache").header("Origin", "https://www.azar.vip")
        if (body != null) b.method(method, body.toString().toRequestBody("application/json".toMediaType()))
        Net.strict.newCall(b.build()).execute().use { r ->
            val text = r.body?.string().orEmpty()
            lastBody = text.replace(Regex("<[^>]*>"), " ").replace(Regex("\\s+"), " ").trim().take(120)
            if (r.code >= 400) Log.w(TAG, "$method $id → ${r.code}: $lastBody")
            r.code to runCatching { JSONObject(text) }.getOrNull()
        }
    }

    // ---- actions (called from the phone setup page)
    suspend fun create(pin: String): String {
        require(pin.length in 4..12 && pin.all { it.isDigit() }) { "PIN של 4 עד 12 ספרות" }
        val rnd = SecureRandom()
        val id = (1..10).map { ALPHABET[rnd.nextInt(ALPHABET.length)] }.joinToString("")
        val k = ByteArray(32).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        own.edit().putString("id", id).putString("pin", pin).putString("key", k).apply()
        code.value = id
        upload()
        return pretty(id)
    }

    suspend fun upload() {
        val id = own.getString("id", null) ?: return
        val pin = own.getString("pin", null) ?: return
        val k = own.getString("key", null) ?: return
        val payload = JSONObject().put("v", 1).put("key", k).put("prefs", snapshot()).toString()
        val (st, _) = http("POST", id, JSONObject().put("key", k).put("blob", encrypt(payload, pin, id)))
        if (st !in 200..201) throw java.io.IOException("שרת החזיר $st · $lastBody")
        setStatus("גובה בהצלחה")
    }

    /** Restores a profile onto this TV. Returns null on success, or an error message. */
    suspend fun restore(rawCode: String, pin: String): String? {
        val id = clean(rawCode)
        if (id.length != 10) return "קוד לא תקין (10 תווים)"
        val (st, j) = runCatching { http("GET", id) }.getOrElse { return "אין חיבור לשרת: ${it.message}" }
        if (st == 404) return "לא נמצא פרופיל עם הקוד הזה"
        if (st != 200 || j == null) return "שגיאת שרת ($st)"
        val plain = runCatching { decrypt(j.getString("blob"), pin, id) }.getOrElse { return "PIN שגוי" }
        val o = JSONObject(plain)
        applySnapshot(o.getJSONObject("prefs"))
        own.edit().putString("id", id).putString("pin", pin).putString("key", o.getString("key")).apply()
        code.value = id
        // reload everything from the restored settings
        Store.init(app)
        Themes.apply(Store.theme)
        ThemeLock.init()
        UiScale.value = Store.uiScale
        Xtream.clearMem(); M3u.clearMem(); Net.clearCache()
        Tg.keysChanged()
        setStatus("שוחזר מהשרת")
        return null
    }

    fun forget() {
        own.edit().clear().apply()
        code.value = null
        status.value = ""
    }
}
