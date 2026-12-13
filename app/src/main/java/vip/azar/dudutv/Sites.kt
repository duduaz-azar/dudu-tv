package vip.azar.dudutv

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.json.JSONObject

/** A web site the user added. The list lives in the app's settings, so the backup profile carries it. */
data class Site(val id: String, val name: String, val url: String) {
    val host get() = runCatching { java.net.URI(url).host }.getOrNull().orEmpty().removePrefix("www.")
    fun toJson() = JSONObject().put("id", id).put("name", name).put("url", url)

    companion object {
        fun from(o: JSONObject) = Site(o.optString("id"), o.optString("name"), o.optString("url"))

        /** "example.com" → "https://example.com". Null when it isn't a usable address. */
        fun normalize(raw: String): String? {
            var u = raw.trim()
            if (u.isBlank()) return null
            if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) u = "https://$u"
            val host = runCatching { java.net.URI(u).host }.getOrNull()
            return if (host.isNullOrBlank() || !host.contains('.')) null else u
        }
    }
}

// ---------------------------------------------------------------- Sites tab
@Composable
fun SitesTab() {
    val sites by Store.sites.collectAsState()
    var adding by remember { mutableStateOf(false) }
    var url by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }
    var toDelete by remember { mutableStateOf<Site?>(null) }
    val tv = Device.isTv
    fun save() {
        if (Store.addSite("", url) != null) { url = ""; adding = false; err = null } else { err = "כתובת לא תקינה" }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = if (tv) 24.dp else 10.dp, vertical = 10.dp)) {
        SettingsRow {
            TvButton("+ הוסף אתר", selected = adding) { adding = !adding; err = null }
            Text("אפשר גם מהטלפון: הגדרות ← סרוק את הקוד", color = TextDim, fontSize = 15.sp)
        }
        if (adding) {
            Spacer(Modifier.height(8.dp))
            SettingsRow {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    SearchField(url, { url = it; err = null }, "example.com", Modifier.width(if (tv) 420.dp else 240.dp), onDone = { save() })
                }
                TvButton("שמור", selected = true) { save() }
                err?.let { Text(it, color = Yellow, fontSize = 15.sp) }
            }
        }
        toDelete?.let { s ->
            Spacer(Modifier.height(8.dp))
            SettingsRow {
                Text("למחוק את ${s.name}?", color = Yellow, fontSize = 17.sp)
                TvButton("מחק") { Store.removeSite(s.id); toDelete = null }
                TvButton("ביטול") { toDelete = null }
            }
        }
        Spacer(Modifier.height(10.dp))
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (sites.isEmpty()) Message("אין עדיין אתרים", "הוסף כתובת. היא תופיע כאן ותישמר בפרופיל הגיבוי")
            else LazyVerticalGrid(
                GridCells.Adaptive(if (tv) 260.dp else 160.dp), Modifier.fillMaxSize(),
                contentPadding = PaddingValues(6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(sites, key = { it.id }) { s ->
                    TvCard(
                        onClick = { UiState.open(Nav.Site(s), "site:${s.id}") },
                        onLongClick = { toDelete = s },
                        modifier = Modifier.fillMaxWidth().restoreFocus("site:${s.id}"),
                    ) {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                            Text(s.name, color = TextMain, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(s.host, color = TextDim, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        if (sites.isNotEmpty()) Text("לחיצה ארוכה על אתר מוחקת אותו", color = Muted, fontSize = 13.sp)
    }
}

// ---------------------------------------------------------------- Site screen
@Composable
fun SiteScreen(site: Site) {
    val ctx = LocalContext.current
    val b = remember(site.url) { SiteBrowser(ctx, site.url) }
    BackHandler { if (!b.back()) UiState.back() }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_PAUSE) b.web.onPause()
            if (e == Lifecycle.Event.ON_RESUME) b.web.onResume()
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs); b.destroy() }
    }
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        AndroidView({ b.root }, Modifier.fillMaxSize())
    }
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(150); b.root.requestFocus() }
}

/**
 * A WebView driven by the TV remote: the arrows move a gold pointer, OK taps where it points (hold OK for a
 * long press), the pointer scrolls the page at the edges, CH+/CH− scroll a page. On a phone it's a plain WebView.
 * Pop-up windows are blocked, and links to other apps (intent://, market://) are ignored.
 */
@SuppressLint("SetJavaScriptEnabled")
class SiteBrowser(ctx: Context, startUrl: String) {
    private val density = ctx.resources.displayMetrics.density
    private val tv = Device.isTv
    val web = WebView(ctx)
    private val pointer = PointerView(ctx)
    private var custom: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null
    private var downTime = 0L

    val root: FrameLayout = object : FrameLayout(ctx) {
        override fun dispatchKeyEvent(e: KeyEvent): Boolean = (tv && key(e)) || super.dispatchKeyEvent(e)
        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            super.onSizeChanged(w, h, ow, oh)
            if (ow == 0) { pointer.x0 = w / 2f; pointer.y0 = h / 2f }
        }
    }

    init {
        root.isFocusable = true
        root.isFocusableInTouchMode = true
        root.keepScreenOn = true
        root.setBackgroundColor(android.graphics.Color.BLACK)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(true) // so onCreateWindow is asked, and can say no
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            builtInZoomControls = true
            displayZoomControls = false
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                val s = r.url.scheme?.lowercase()
                return s != "http" && s != "https"
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(v: WebView?, dialog: Boolean, user: Boolean, msg: android.os.Message?) = false
            override fun onShowCustomView(view: View, cb: CustomViewCallback) {
                hideCustom()
                custom = view; customCb = cb
                view.setBackgroundColor(android.graphics.Color.BLACK)
                root.addView(view, 1, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                web.visibility = View.INVISIBLE
            }
            override fun onHideCustomView() { removeCustom() }
        }
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (tv) root.addView(pointer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        web.loadUrl(startUrl)
    }

    private fun removeCustom() {
        custom?.let { root.removeView(it) }
        custom = null; customCb = null
        web.visibility = View.VISIBLE
    }

    private fun hideCustom() { customCb?.onCustomViewHidden(); removeCustom() }

    /** Back: leave full-screen video, then go back in the site's history. False when there's nowhere left to go. */
    fun back(): Boolean = when {
        custom != null -> { hideCustom(); true }
        web.canGoBack() -> { web.goBack(); true }
        else -> false
    }

    fun destroy() {
        hideCustom()
        web.stopLoading()
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
    }

    private fun key(e: KeyEvent): Boolean {
        val down = e.action == KeyEvent.ACTION_DOWN
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (down) move(e.keyCode, e.repeatCount)
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (down && e.repeatCount == 0) touch(MotionEvent.ACTION_DOWN)
                if (!down) touch(MotionEvent.ACTION_UP)
                return true
            }
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> { if (down) scroll(0f, -root.height * 0.8f); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> { if (down) scroll(0f, root.height * 0.8f); return true }
        }
        return false
    }

    private fun move(code: Int, repeat: Int) {
        val step = (10 + minOf(repeat, 15) * 4) * density
        val margin = 12 * density
        var dx = 0f; var dy = 0f
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> dy = -step
            KeyEvent.KEYCODE_DPAD_DOWN -> dy = step
            KeyEvent.KEYCODE_DPAD_LEFT -> dx = -step
            KeyEvent.KEYCODE_DPAD_RIGHT -> dx = step
        }
        val nx = pointer.x0 + dx
        val ny = pointer.y0 + dy
        // Pushing past an edge scrolls the page instead of the pointer.
        if (ny < margin || ny > root.height - margin || nx < margin || nx > root.width - margin) scroll(dx, dy)
        pointer.x0 = nx.coerceIn(margin, root.width - margin)
        pointer.y0 = ny.coerceIn(margin, root.height - margin)
        pointer.invalidate()
    }

    private fun scroll(dx: Float, dy: Float) {
        if (custom != null) return
        val x = (dx / density).toInt(); val y = (dy / density).toInt()
        web.evaluateJavascript("window.scrollBy($x,$y)", null)
    }

    private fun touch(action: Int) {
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) downTime = now
        val target = custom ?: web
        val ev = MotionEvent.obtain(downTime, now, action, pointer.x0, pointer.y0, 0)
        ev.source = InputDevice.SOURCE_TOUCHSCREEN
        target.dispatchTouchEvent(ev)
        ev.recycle()
        pointer.pressed = action == MotionEvent.ACTION_DOWN
        pointer.invalidate()
    }

    private class PointerView(ctx: Context) : View(ctx) {
        var x0 = 0f
        var y0 = 0f
        var pressed = false
        private val d = ctx.resources.displayMetrics.density
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFD4A537.toInt() }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF07142A.toInt(); style = Paint.Style.STROKE; strokeWidth = 3 * d }
        init { isFocusable = false; isClickable = false }
        override fun onTouchEvent(event: MotionEvent?) = false
        override fun onDraw(c: Canvas) {
            val r = (if (pressed) 9f else 12f) * d
            c.drawCircle(x0, y0, r, fill)
            c.drawCircle(x0, y0, r, ring)
        }
    }
}
