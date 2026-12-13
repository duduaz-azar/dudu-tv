package vip.azar.dudutv

import android.util.Log
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import kotlin.concurrent.thread

/**
 * Tiny LAN web page so accounts and keys can be typed on the phone instead of the TV remote.
 * Runs only while the settings screen is open, and every request needs a random token.
 */
object SetupServer {
    private const val PORT = 8765
    private var server: ServerSocket? = null
    private var token = ""

    @Synchronized
    fun start(): String? {
        if (server == null) {
            token = (1..8).map { "abcdefghjkmnpqrstuvwxyz23456789".random() }.joinToString("")
            server = runCatching { ServerSocket(PORT) }.getOrElse { Log.w("Setup", "bind: $it"); return null }
            val s = server!!
            thread(isDaemon = true, name = "setup-http") {
                while (!s.isClosed) {
                    val c = runCatching { s.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { runCatching { handle(c) }.onFailure { Log.w("Setup", "req: $it") }; runCatching { c.close() } }
                }
            }
        }
        return (ip() ?: if (!Device.isTv) "127.0.0.1" else null)?.let { "http://$it:$PORT/?t=$token" }
    }

    @Synchronized
    fun stop() { runCatching { server?.close() }; server = null }

    private fun ip(): String? = NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress

    private fun readLine(i: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = i.read()
            if (b < 0 || b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }

    private fun parseForm(s: String): Map<String, String> = s.split('&').filter { it.contains('=') }.associate {
        URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
    }

    private fun handle(c: Socket) {
        c.soTimeout = 15000
        val inp = c.getInputStream().buffered()
        val req = readLine(inp).split(' ')
        if (req.size < 2) return
        var len = 0
        while (true) {
            val h = readLine(inp)
            if (h.isEmpty()) break
            if (h.lowercase().startsWith("content-length:")) len = h.substringAfter(':').trim().toIntOrNull() ?: 0
        }
        val body = if (len > 0) String(ByteArray(len).also { b -> var r = 0; while (r < len) { val n = inp.read(b, r, len - r); if (n < 0) break; r += n } }, Charsets.UTF_8) else ""
        val path = req[1].substringBefore('?')
        val q = parseForm(req[1].substringAfter('?', ""))
        val form = parseForm(body)
        if (q["t"] != token && form["t"] != token) return respond(c, 403, "<h3>קישור לא תקף. סרוק שוב את הקוד מהטלוויזיה.</h3>")

        var msg = ""
        when (path) {
            "/add" -> {
                val type = form["type"] ?: "xtream"
                val a = Account(
                    "", type, form["name"].orEmpty().ifBlank { if (type == "m3u") "רשימת M3U" else form["server"].orEmpty() },
                    form["server"].orEmpty().trim(), form["user"].orEmpty().trim(), form["pass"].orEmpty().trim(), form["url"].orEmpty().trim(),
                )
                msg = if ((type == "xtream" && (a.server.isBlank() || a.user.isBlank())) || (type == "m3u" && a.url.isBlank()))
                    "חסרים פרטים" else { Store.addAccount(a); "החשבון נוסף. הוא מופיע עכשיו בטלוויזיה." }
            }
            "/profile/create" -> msg = runCatching {
                val c = kotlinx.coroutines.runBlocking { Profile.create(form["pin"].orEmpty().trim()) }
                "נוצר פרופיל גיבוי. הקוד שלך: $c (שמור אותו יחד עם ה-PIN)"
            }.getOrElse { "יצירת הפרופיל נכשלה: ${it.message}" }
            "/profile/restore" -> msg = kotlinx.coroutines.runBlocking {
                Profile.restore(form["code"].orEmpty(), form["pin"].orEmpty().trim())
            } ?: "הפרופיל שוחזר: כל החשבונות וההגדרות נטענו לטלוויזיה"
            "/profile/sync" -> msg = runCatching { kotlinx.coroutines.runBlocking { Profile.upload() }; "גובה עכשיו" }.getOrElse { "הגיבוי נכשל: ${it.message}" }
            "/site/add" -> msg = if (Store.addSite(form["name"].orEmpty(), form["url"].orEmpty()) != null)
                "האתר נוסף. הוא מופיע עכשיו בלשונית אתרים." else "כתובת לא תקינה"
            "/site/del" -> { q["id"]?.let { Store.removeSite(it) }; msg = "האתר נמחק" }
            "/del" -> { q["id"]?.let { Store.removeAccount(it) }; msg = "החשבון נמחק" }
            "/tg" -> {
                val id = form["apiId"]?.trim()?.toIntOrNull()
                val hash = form["apiHash"]?.trim().orEmpty()
                msg = if (id == null || id <= 0 || !hash.matches(Regex("[0-9a-fA-F]{32}"))) "api_id או api_hash לא תקינים"
                else { Store.setTgKeys(id, hash); Tg.keysChanged(); "מפתחות טלגרם נשמרו" }
            }
        }
        respond(c, 200, page(msg))
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun page(msg: String): String {
        val accs = Store.userAccounts().joinToString("") { a ->
            "<li><b>${esc(a.name)}</b> <span class=m>${if (a.isXtream) "Xtream · " + esc(a.user) else "M3U"}</span>" +
                " <a href='/del?t=$token&id=${esc(a.id)}' onclick=\"return confirm('למחוק?')\">מחק</a></li>"
        }.ifBlank { "<li class=m>אין עדיין חשבונות</li>" }
        val sites = Store.sites.value.joinToString("") { s ->
            "<li><b>${esc(s.name)}</b> <span class=m dir=ltr>${esc(s.host)}</span>" +
                " <a href='/site/del?t=$token&id=${esc(s.id)}' onclick=\"return confirm('למחוק?')\">מחק</a></li>"
        }.ifBlank { "<li class=m>אין עדיין אתרים</li>" }
        val tg = if (Store.tgKeys.value != null) "מוגדר ✓" else "לא מוגדר"
        return """
<h1><span>▶</span> Dudu <b>TV</b> · הגדרות</h1>
${if (msg.isNotEmpty()) "<p class=msg>${esc(msg)}</p>" else ""}
${profileSection()}
<h2>החשבונות שלי</h2><ul>$accs</ul>
<h2>הוספת חשבון Xtream</h2>
<form method=post action='/add'><input type=hidden name=t value='$token'><input type=hidden name=type value=xtream>
<input name=name placeholder='שם (לא חובה)'>
<input name=server placeholder='כתובת שרת, למשל http://example.com:8080' dir=ltr required>
<input name=user placeholder='שם משתמש' dir=ltr autocapitalize=off required>
<input name=pass placeholder='סיסמה' dir=ltr autocapitalize=off>
<button>הוסף</button></form>
<h2>הוספת רשימת M3U</h2>
<form method=post action='/add'><input type=hidden name=t value='$token'><input type=hidden name=type value=m3u>
<input name=name placeholder='שם'><input name=url placeholder='https://.../list.m3u' dir=ltr required>
<button>הוסף</button></form>
<h2>אתרים</h2><ul>$sites</ul>
<form method=post action='/site/add'><input type=hidden name=t value='$token'>
<input name=name placeholder='שם (לא חובה)'><input name=url placeholder='example.com' dir=ltr autocapitalize=off required>
<button>הוסף אתר</button></form>
<h2>טלגרם <span class=m>($tg)</span></h2>
<p class=m>1. היכנס עם מספר הטלפון שלך, ובחר API development tools.<br>2. צור אפליקציה (השם לא משנה) והעתק לכאן את api_id ואת api_hash.</p>
<a class=btn href='https://my.telegram.org/apps' target=_blank rel=noopener>פתח את my.telegram.org</a>
<form method=post action='/tg'><input type=hidden name=t value='$token'>
<input name=apiId placeholder='api_id' dir=ltr inputmode=numeric><input name=apiHash placeholder='api_hash' dir=ltr autocapitalize=off>
<button>שמור</button></form>
"""
    }

    private fun profileSection(): String {
        val c = Profile.code.value
        return if (c != null) """
<h2>פרופיל גיבוי</h2>
<p class=msg>הקוד שלך: <b dir=ltr style='font-size:22px;letter-spacing:2px'>${Profile.pretty(c)}</b><br><span class=m>${esc(Profile.status.value)}</span></p>
<p class=m>כל שינוי נשמר אוטומטית, מוצפן ב-PIN שלך. בטלוויזיה אחרת: הגדרות ← סרוק ← "שחזור פרופיל" עם הקוד וה-PIN.</p>
<form method=post action='/profile/sync'><input type=hidden name=t value='$token'><button>גבה עכשיו</button></form>
<details><summary class=m style='margin-top:14px;cursor:pointer'>שחזור פרופיל (מחליף את ההגדרות בטלוויזיה הזו)</summary>
${restoreForm()}</details>
""" else """
<h2>פרופיל גיבוי</h2>
<p class=m>שומר את כל ההגדרות (חשבונות, תיקיות, מועדפים, המשך צפייה, צבעים) מוצפנות בשרת, כדי לשחזר אותן בטלוויזיה אחרת בלי להקליד שוב.</p>
<form method=post action='/profile/create'><input type=hidden name=t value='$token'>
<input name=pin placeholder='בחר PIN (4 עד 12 ספרות)' inputmode=numeric dir=ltr required><button>צור פרופיל</button></form>
<h2>שחזור פרופיל קיים</h2>
${restoreForm()}
"""
    }

    private fun restoreForm() = """<form method=post action='/profile/restore'><input type=hidden name=t value='$token'>
<input name=code placeholder='קוד, למשל ABCDE-FGH23' dir=ltr autocapitalize=characters required>
<input name=pin placeholder='PIN' inputmode=numeric dir=ltr required><button>שחזר</button></form>"""

    private fun respond(c: Socket, code: Int, inner: String) {
        val html = """<!doctype html><html lang=he dir=rtl><head><meta charset=utf-8>
<meta name=viewport content='width=device-width,initial-scale=1'><title>Dudu TV</title><style>
body{background:#07142A;color:#EEF2F8;font-family:system-ui,sans-serif;margin:0;padding:18px;font-size:17px}
h1{font-size:24px;margin:4px 0 16px}h1 span,h1 b{color:#D4A537}h2{font-size:19px;margin:26px 0 10px;color:#F2C94C}
.m{color:#93A3BD;font-size:14px}.msg{background:#132B52;border:1px solid #D4A537;padding:10px 14px;border-radius:10px}
ul{padding:0;list-style:none}li{background:#0C1F3E;padding:12px;border-radius:10px;margin:6px 0}
li a{color:#F2C94C;float:left}input{display:block;width:100%;box-sizing:border-box;margin:7px 0;padding:13px;
border-radius:10px;border:1px solid #1d3a66;background:#0C1F3E;color:#EEF2F8;font-size:17px}
.btn{display:inline-block;background:#132B52;color:#F2C94C;border:1px solid #D4A537;border-radius:10px;padding:11px 20px;text-decoration:none;margin:4px 0 8px}
button{background:#D4A537;color:#1B1405;border:0;border-radius:10px;padding:13px 26px;font-size:17px;font-weight:600;margin-top:4px}
</style></head><body>$inner</body></html>"""
        val bytes = html.toByteArray(Charsets.UTF_8)
        val out = c.getOutputStream()
        out.write(("HTTP/1.1 $code OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(bytes); out.flush()
    }
}
