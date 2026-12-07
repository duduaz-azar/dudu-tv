package vip.azar.dudutv

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Checks www.azar.vip for a newer build on every start, downloads it, verifies its SHA-256
 * and hands it to the system installer. Every check is written to a local log (files/update.log).
 */
object Updater {
    private const val BASE = "https://www.azar.vip"
    private const val LATEST = "$BASE/api/app/dudutv/latest"
    private const val MAX_LINES = 400

    /** Shown on screen while an update is in progress (null = nothing to show). */
    val status = MutableStateFlow<String?>(null)
    private lateinit var logFile: File
    @Volatile private var running = false

    fun init(ctx: Context) { logFile = File(ctx.filesDir, "update.log") }

    fun log(msg: String) {
        android.util.Log.i("DuduUpdate", msg)
        runCatching {
            val line = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()) + "  " + msg
            val lines = (if (logFile.exists()) logFile.readLines() else emptyList()) + line
            logFile.writeText(lines.takeLast(MAX_LINES).joinToString("\n", postfix = "\n"))
        }
    }

    fun readLog(): List<String> = runCatching { logFile.readLines().reversed() }.getOrDefault(emptyList())

    private fun currentCode(ctx: Context): Long {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        @Suppress("DEPRECATION")
        return if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
    }

    /** [manual] = started from settings (then "up to date" is shown on screen too). */
    suspend fun check(ctx: Context, manual: Boolean = false) {
        if (running) return
        running = true
        val app = ctx.applicationContext
        try {
            val cur = currentCode(app)
            val j = withContext(Dispatchers.IO) {
                Net.strict.newCall(Request.Builder().url(LATEST).header("Cache-Control", "no-cache").build()).execute().use { r ->
                    if (r.code == 404) null
                    else if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code}")
                    else JSONObject(r.body!!.string())
                }
            }
            if (j == null) { log("check: installed=$cur, server has no build yet"); if (manual) status.value = "אין עדיין גרסה בשרת"; return }
            val remote = j.optLong("versionCode")
            val name = j.optString("versionName")
            if (remote <= cur) {
                log("check: installed=$cur, server=$remote ($name) → up to date")
                if (manual) status.value = "הגרסה מעודכנת ($name)"
                return
            }
            // Loop guard: a launch-time check doesn't retry the same version again and again.
            val prefs = app.getSharedPreferences("updater", Context.MODE_PRIVATE)
            val lastCode = prefs.getLong("attemptCode", 0); val lastAt = prefs.getLong("attemptAt", 0)
            if (lastCode == remote) log("note: an earlier install of $name did not complete (installed is still $cur)")
            if (!manual && lastCode == remote && System.currentTimeMillis() - lastAt < 30 * 60_000) {
                log("check: installed=$cur, server=$remote ($name) → tried less than 30 min ago, waiting (Settings › בדוק עדכון to retry now)")
                status.value = "עדכון $name מוכן: הגדרות ← בדוק עדכון"
                return
            }
            prefs.edit().putLong("attemptCode", remote).putLong("attemptAt", System.currentTimeMillis()).apply()
            log("check: installed=$cur, server=$remote ($name) → update available, downloading")
            status.value = "מוריד עדכון $name…"
            val apk = File(app.cacheDir, "update.apk")
            val sha = withContext(Dispatchers.IO) {
                Net.strict.newCall(Request.Builder().url(j.optString("url", "$BASE/app/dudutv.apk")).build()).execute().use { r ->
                    if (!r.isSuccessful) throw java.io.IOException("download HTTP ${r.code}")
                    val md = MessageDigest.getInstance("SHA-256")
                    apk.outputStream().use { out ->
                        val input = r.body!!.byteStream()
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf); if (n < 0) break
                            md.update(buf, 0, n); out.write(buf, 0, n)
                        }
                    }
                    md.digest().joinToString("") { "%02x".format(it) }
                }
            }
            if (!sha.equals(j.optString("sha256"), ignoreCase = true)) {
                log("download: ${apk.length()} bytes, SHA-256 mismatch (got $sha) → discarded")
                apk.delete(); status.value = null; return
            }
            log("download: ${apk.length()} bytes, SHA-256 ok")
            if (Build.VERSION.SDK_INT >= 26 && !app.packageManager.canRequestPackageInstalls()) {
                log("install: permission to install apps not granted yet → opening settings")
                status.value = "כדי להתעדכן: אשר ל-Dudu TV להתקין אפליקציות, ואז פתח אותה שוב"
                runCatching {
                    app.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                return
            }
            install(app, apk, name)
        } catch (e: Exception) {
            log("check failed: ${e.javaClass.simpleName}: ${e.message}")
            status.value = if (manual) "בדיקת העדכון נכשלה: ${e.message}" else null
        } finally {
            running = false
        }
    }

    /** Hands the APK to the system installer (works on TVs whose vendors restrict session installs). */
    private fun install(ctx: Context, apk: File, name: String) {
        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".updates", apk)
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
        log("install: $name handed to the system installer (waiting for the user to press Install)")
        status.value = "לחץ \"התקן\" בחלון שנפתח כדי לעדכן ל-$name"
    }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val st = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                Updater.log("install: waiting for user confirmation")
                @Suppress("DEPRECATION")
                (intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS -> Updater.log("install: success")
            else -> {
                Updater.log("install: failed status=$st ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()}")
                Updater.status.value = "העדכון נכשל: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()}"
            }
        }
    }
}
