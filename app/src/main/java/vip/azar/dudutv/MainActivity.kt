package vip.azar.dudutv

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.border
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import coil.Coil
import coil.ImageLoader
import coil.compose.AsyncImage
import kotlinx.coroutines.launch
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import org.json.JSONObject

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Device.init(this)
        Store.init(this)
        SubStyle.init(this)
        Net.init(this)
        Updater.init(this)
        Profile.init(this)
        Themes.apply(Store.theme)
        UiScale.value = Store.uiScale
        val crashFile = java.io.File(filesDir, "crash.txt")
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { crashFile.writeText(android.util.Log.getStackTraceString(e)) }
            prev?.uncaughtException(t, e)
        }
        Coil.setImageLoader(ImageLoader.Builder(this).okHttpClient { Net.iptv }.crossfade(false).build())
    }
}

/** Phone held upright (TVs are always landscape). */
@Composable
fun isPortrait(): Boolean {
    val c = androidx.compose.ui.platform.LocalConfiguration.current
    return c.screenHeightDp > c.screenWidthDp
}

class MainActivity : ComponentActivity() {
    private var lastUpdateCheck = 0L

    override fun onResume() {
        super.onResume()
        // A phone app can stay open in the background for days: look for updates again when it comes back (at most hourly).
        val now = System.currentTimeMillis()
        if (now - lastUpdateCheck > 60 * 60_000L) {
            if (lastUpdateCheck != 0L) lifecycleScope.launch { Updater.check(this@MainActivity) }
            lastUpdateCheck = now
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // TV: always landscape. Phone: follows the sensor (and the user's rotation lock).
        requestedOrientation = if (Device.isTv) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        // Look for a newer build on every start (logged to files/update.log).
        lifecycleScope.launch { Updater.check(this@MainActivity) }
        // Start Telegram in the background when it's set up, so old downloaded videos are trimmed on every start.
        if (Store.tgKeys.value != null) Tg.start(this)
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
                Updater.pending.collect { p ->
                    if (p != null) {
                        kotlinx.coroutines.delay(1000) // let the app's opening animation finish first
                        Updater.pending.value = null
                        Updater.launchInstaller(this@MainActivity, p)
                    }
                }
            }
        }
        setContent {
            val d = androidx.compose.ui.platform.LocalDensity.current
            CompositionLocalProvider(
                LocalLayoutDirection provides LayoutDirection.Rtl,
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(d.density * (if (Device.isTv) 0.91f else 1f) * UiScale.value, d.fontScale),
            ) {
                Box(Modifier.fillMaxSize().background(Navy)) {
                    DuduApp()
                    val upd by Updater.status.collectAsState()
                    upd?.let { msg ->
                        LaunchedEffect(msg) { kotlinx.coroutines.delay(8000); if (Updater.status.value == msg) Updater.status.value = null }
                        Text(
                            msg, color = OnGold, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(20.dp)
                                .background(Gold, RoundedCornerShape(10.dp)).padding(horizontal = 20.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        }
    }
}

sealed interface Nav {
    data class Details(val item: VodItem) : Nav
    data object Settings : Nav
    data class Folders(val accId: String, val kind: String) : Nav
    data class Actor(val person: Person, val accId: String) : Nav
    data class Site(val site: vip.azar.dudutv.Site) : Nav
}

object UiState {
    val stack = mutableStateListOf<Nav>()
    var tab by mutableIntStateOf(0)
    var catReady by mutableStateOf(false)
    var searchReady by mutableStateOf(false)
    val tabFocus = FocusRequester()
    val catFocus = FocusRequester()
    val searchFocus = FocusRequester()
    /** Key of the card that opened each stacked screen, so Back lands on it again. */
    private val fromKeys = mutableListOf<String?>()
    var pendingFocus by mutableStateOf<String?>(null)
    val detailsCache = HashMap<String, Details>()
    /** Snapshot of the screen on show, taken when a title opens (the gold scan reveals the details over it). */
    var snapper: (suspend () -> androidx.compose.ui.graphics.ImageBitmap)? = null
    var appScope: kotlinx.coroutines.CoroutineScope? = null
    var revealFrom by mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
    private var opening = false
    fun open(n: Nav, from: String? = null) {
        val snap = snapper
        val sc = appScope
        if (n is Nav.Details && snap != null && sc != null) {
            if (opening) return
            opening = true
            sc.launch {
                revealFrom = runCatching { snap() }.getOrNull()
                push(n, from)
                opening = false
            }
            return
        }
        push(n, from)
    }
    private fun push(n: Nav, from: String?) { fromKeys.add(from); stack.add(n) }
    fun back() {
        if (stack.isEmpty()) return
        stack.removeAt(stack.lastIndex)
        pendingFocus = fromKeys.removeLastOrNull()
    }
}

/** Puts focus back on this element when Back returns to the screen that holds it. */
@Composable
fun Modifier.restoreFocus(key: String): Modifier {
    if (UiState.pendingFocus != key) return this
    val fr = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(80)
        runCatching { fr.requestFocus() }
        UiState.pendingFocus = null
    }
    return this.focusRequester(fr)
}

/** Default focus for a screen, unless Back is restoring focus to a specific card (with a fallback if that card never shows up). */
suspend fun defaultFocus(fr: FocusRequester) {
    kotlinx.coroutines.delay(150)
    if (UiState.pendingFocus == null) {
        // The button may not be laid out yet (opening animation): try again for a moment.
        repeat(8) { if (runCatching { fr.requestFocus() }.isSuccess) return; kotlinx.coroutines.delay(100) }
        return
    }
    kotlinx.coroutines.delay(1200)
    if (UiState.pendingFocus != null) { UiState.pendingFocus = null; runCatching { fr.requestFocus() } }
}

private val TABS = listOf("שידור חי", "סדרות", "סרטים", "המשך צפייה", "מועדפים", "טלגרם", "אתרים")

@Composable
fun DuduApp() {
    val ctx = LocalContext.current
    val crashFile = remember { java.io.File(ctx.filesDir, "crash.txt") }
    var crash by remember { mutableStateOf(crashFile.takeIf { it.exists() }?.readText()) }
    crash?.let { text ->
        Column(Modifier.fillMaxSize().padding(48.dp)) {
            Text("האפליקציה נסגרה בפעם הקודמת בגלל שגיאה", color = Yellow, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Text("צלם את המסך ושלח למפתח", color = TextDim, fontSize = 18.sp, modifier = Modifier.padding(vertical = 8.dp))
            TvButton("המשך") { crashFile.delete(); crash = null }
            Spacer(Modifier.height(12.dp))
            Text(text.lines().take(22).joinToString("\n"), color = TextMain, fontSize = 13.sp)
        }
        return
    }
    val top = UiState.stack.lastOrNull()
    var askExit by remember { mutableStateOf(false) }
    BackHandler(enabled = top != null) { UiState.back() }
    BackHandler(enabled = top == null && !askExit) { askExit = true }
    // Each screen keeps its saved state (category, scroll, season), so Back returns exactly where you were.
    val holder = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    // Everything is drawn through one layer, so opening a title can snapshot the screen it leaves.
    val appLayer = androidx.compose.ui.graphics.rememberGraphicsLayer()
    val appScope = rememberCoroutineScope()
    DisposableEffect(Unit) {
        UiState.snapper = { appLayer.toImageBitmap() }
        UiState.appScope = appScope
        onDispose { UiState.snapper = null; UiState.appScope = null }
    }
    Box(
        Modifier.fillMaxSize().drawWithContent {
            appLayer.record { this@drawWithContent.drawContent() }
            drawLayer(appLayer)
        },
    ) {
        holder.SaveableStateProvider(if (top == null) "home" else "${UiState.stack.size}:${top.hashCode()}") {
            when (top) {
                null -> Home()
                is Nav.Details -> ScanReveal(UiState.revealFrom, onDone = { UiState.revealFrom = null }) { DetailsScreen(top.item) }
                Nav.Settings -> SettingsScreen()
                is Nav.Folders -> FoldersScreen(top.accId, top.kind)
                is Nav.Actor -> ActorScreen(top.person, top.accId)
                is Nav.Site -> SiteScreen(top.site)
            }
        }
        FireworksOverlay()
    }
    if (askExit) ExitDialog(onExit = { (ctx as? android.app.Activity)?.finish() }, onCancel = { askExit = false })
    // "What's new" once after an update that changes how the app is used (not on a fresh install).
    var news by remember {
        mutableStateOf(Store.int("newsSeen") < NEWS_VERSION && Store.accounts.value.isNotEmpty())
    }
    LaunchedEffect(Unit) { if (Store.accounts.value.isEmpty()) Store.setInt("newsSeen", NEWS_VERSION) }
    if (news) WhatsNewDialog { Store.setInt("newsSeen", NEWS_VERSION); news = false }
}

/** Raise when [WhatsNewDialog] gets new text, so everyone sees it once more. */
private const val NEWS_VERSION = 1

@Composable
fun WhatsNewDialog(onDone: () -> Unit) {
    val ok = remember { FocusRequester() }
    val tv = Device.isTv
    androidx.compose.ui.window.Dialog(onDismissRequest = onDone) {
        Column(
            Modifier.widthIn(max = 620.dp).background(NavyDeep, RoundedCornerShape(18.dp))
                .border(2.dp, Gold, RoundedCornerShape(18.dp)).padding(horizontal = 36.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            DuduLogo(26f)
            Spacer(Modifier.height(10.dp))
            Text("מה חדש", color = Yellow, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(14.dp))
            Text("⏩ הרצה מהירה קדימה ואחורה", color = TextMain, fontSize = 21.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(6.dp))
            val lines = if (tv) listOf(
                "לחיצה קצרה על ◀ או ▶ – קפיצה של 10 שניות, כמו קודם.",
                "החזקה של ▶ – הרצה קדימה. כל לחיצה נוספת על ▶ מאיצה: x2 ← x4 ← x8 ← x16 ← x32.",
                "◀ בזמן ההרצה מאט, ובסוף מתחיל להריץ אחורה. החזקה של ◀ – הרצה אחורה.",
                "OK – ממשיכים לצפות מהנקודה שהגעתם. Back – חוזרים למקום שבו התחלתם.",
                "בשלט עם כפתורי ⏪ ⏩ – הם עושים את אותו הדבר.",
            ) else listOf(
                "הכפתורים ⏪ ⏩ במסך הנגן מריצים עכשיו: כל לחיצה מאיצה x2 ← x4 ← x8 ← x16 ← x32.",
                "הכפתור השני מאט, ובסוף הופך כיוון.",
                "לחיצה על ▶ או על ההודעה בפינה – ממשיכים לצפות מהנקודה שהגעתם.",
            )
            lines.forEach { Text("•  $it", color = TextMain, fontSize = 17.sp, lineHeight = 24.sp, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) }
            Spacer(Modifier.height(12.dp))
            Text("וגם", color = TextMain, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.fillMaxWidth())
            listOf(
                "✅ ליד פרקים שכבר ראיתם.",
                "סדרה עם תרגום מובנה לא מקבלת כתוביות כפולות, וכתוביות שכיביתם נשארות כבויות בכל הסדרה.",
            ).forEach { Text("•  $it", color = TextDim, fontSize = 16.sp, lineHeight = 22.sp, modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) }
            Spacer(Modifier.height(20.dp))
            TvButton("הבנתי", Modifier.focusRequester(ok), onClick = onDone)
        }
        LaunchedEffect(Unit) { kotlinx.coroutines.delay(100); runCatching { ok.requestFocus() } }
    }
}

@Composable
fun ExitDialog(onExit: () -> Unit, onCancel: () -> Unit) {
    val stay = remember { FocusRequester() }
    androidx.compose.ui.window.Dialog(onDismissRequest = onCancel) {
        Column(
            Modifier.background(NavyDeep, RoundedCornerShape(18.dp))
                .border(2.dp, Gold, RoundedCornerShape(18.dp)).padding(horizontal = 44.dp, vertical = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            DuduLogo(30f)
            Spacer(Modifier.height(14.dp))
            Text("לצאת מהאפליקציה?", color = TextMain, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(22.dp))
            Row {
                TvButton("להישאר", Modifier.focusRequester(stay), onClick = onCancel)
                Spacer(Modifier.width(14.dp))
                TvButton("יציאה", onClick = onExit)
            }
        }
        LaunchedEffect(Unit) { kotlinx.coroutines.delay(100); runCatching { stay.requestFocus() } }
    }
}

@Composable
fun Home() {
    LaunchedEffect(Unit) { defaultFocus(UiState.tabFocus) }
    val portrait = isPortrait()
    val tabs: @Composable (Modifier) -> Unit = { m ->
            LazyRow(m, horizontalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(4.dp)) {
                items(TABS.size) { i ->
                    TvButton(
                        TABS[i], selected = UiState.tab == i,
                        modifier = Modifier
                            .let { if (i == UiState.tab) it.focusRequester(UiState.tabFocus) else it }
                            .focusProperties { down = if (UiState.catReady && i <= 2) UiState.catFocus else FocusRequester.Default }
                            .onFocusChanged2 { if (it) UiState.tab = i },
                    ) { UiState.tab = i }
                }
            }
    }
    Column(Modifier.fillMaxSize()) {
        if (portrait) Column(Modifier.fillMaxWidth().background(HeaderBg).padding(horizontal = 10.dp, vertical = 4.dp)) {
            // Phone held upright: small logo + settings on top, the tabs get the whole width below.
            Row(verticalAlignment = Alignment.CenterVertically) {
                SecretLogo(24f)
                Spacer(Modifier.weight(1f))
                TvButton("⚙", Modifier.restoreFocus("settings")) { UiState.open(Nav.Settings, "settings") }
            }
            tabs(Modifier.fillMaxWidth())
        } else Row(
            Modifier.fillMaxWidth().background(HeaderBg).padding(horizontal = 24.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SecretLogo(34f)
            Spacer(Modifier.width(28.dp))
            tabs(Modifier.weight(1f))
            TvButton("⚙ הגדרות", Modifier.restoreFocus("settings")) { UiState.open(Nav.Settings, "settings") }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (UiState.tab) {
                0 -> LiveTab()
                1 -> VodTab("series")
                2 -> VodTab("movie")
                3 -> ContinueTab()
                4 -> FavoritesTab()
                5 -> TelegramTab()
                else -> SitesTab()
            }
        }
    }
}

private fun matches(name: String, q: String) = q.isBlank() || name.contains(q.trim(), ignoreCase = true)

// ---------------------------------------------------------------- Browse layout
/** Categories on the right; search + toolbar above the grid. D-pad: tabs ↓ categories ← search ↓ grid. */
@Composable
fun BrowseFrame(
    entries: List<CatEntry>?, cat: String, onCat: (String) -> Unit,
    query: String, onQuery: (String) -> Unit, placeholder: String,
    toolbar: @Composable RowScope.() -> Unit,
    content: @Composable () -> Unit,
) {
    if (isPortrait()) { PortraitBrowse(entries, cat, onCat, query, onQuery, placeholder, toolbar, content); return }
    Row(Modifier.fillMaxSize()) {
        if (entries != null) {
            CategoryColumn(entries, cat, onCat, firstFocus = UiState.catFocus, leftTo = UiState.searchFocus)
        }
        Column(Modifier.weight(1f).fillMaxHeight()) {
            // Wraps to a second line on a phone held upright instead of cutting the buttons off.
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SearchBox(query, onQuery, placeholder, Modifier.width(340.dp))
                Spacer(Modifier.width(10.dp))
                toolbar()
            }
            Box(Modifier.weight(1f).fillMaxWidth()) { content() }
        }
    }
}

/**
 * Phone held upright: the grid gets the whole width. One slim row with search, ☰ (folders panel) and ⋯ (folder
 * choice / refresh / accounts, rarely needed). The folders panel slides over the grid from the right; a sideways
 * swipe shows or hides it, and picking a folder hides it again.
 */
@Composable
private fun PortraitBrowse(
    entries: List<CatEntry>?, cat: String, onCat: (String) -> Unit,
    query: String, onQuery: (String) -> Unit, placeholder: String,
    toolbar: @Composable RowScope.() -> Unit,
    content: @Composable () -> Unit,
) {
    var showCats by rememberSaveable { mutableStateOf(false) }
    var showTools by rememberSaveable { mutableStateOf(false) }
    Box(
        Modifier.fillMaxSize().pointerInput(entries != null) {
            if (entries == null) return@pointerInput
            var dx = 0f
            detectHorizontalDragGestures(
                onDragStart = { dx = 0f },
                onDragEnd = { if (kotlin.math.abs(dx) > 80f) showCats = !showCats },
            ) { _, d -> dx += d }
        },
    ) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                SearchBox(query, onQuery, placeholder, Modifier.weight(1f))
                if (entries != null) { Spacer(Modifier.width(6.dp)); TvButton("☰", selected = showCats) { showCats = !showCats } }
                Spacer(Modifier.width(6.dp))
                TvButton("⋯", selected = showTools) { showTools = !showTools }
            }
            if (showTools) {
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp).padding(bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
                ) { toolbar() }
            }
            if (entries != null && cat != "*") {
                // Which folder is shown, since the panel is usually hidden.
                Text(
                    entries.firstOrNull { it.id == cat }?.name.orEmpty(), color = Yellow, fontSize = 14.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 14.dp),
                )
            }
            Box(Modifier.weight(1f).fillMaxWidth()) { content() }
        }
        if (entries != null) androidx.compose.animation.AnimatedVisibility(
            showCats, Modifier.align(Alignment.CenterStart).fillMaxHeight(),
            enter = androidx.compose.animation.slideInHorizontally { it },
            exit = androidx.compose.animation.slideOutHorizontally { it },
        ) {
            CategoryColumn(entries, cat, { onCat(it); showCats = false }, width = 230.dp)
        }
    }
}

// ---------------------------------------------------------------- Live
@Composable
fun LiveTab() {
    val ctx = LocalContext.current
    val liveScope = rememberCoroutineScope()
    val accounts by Store.accounts.collectAsState()
    val favs by Store.favorites.collectAsState()
    val recent by Store.recentLive.collectAsState()
    var accId by rememberSaveable { mutableStateOf(Store.selectedLive.ifBlank { (accounts.firstOrNull { it.isXtream } ?: Account.FREE_IL).id }) }
    val acc = accounts.firstOrNull { it.id == accId } ?: accounts.first()
    var reload by remember { mutableIntStateOf(0) }
    var data by remember(acc.id) { mutableStateOf<Pair<List<Category>, List<LiveCh>>?>(null) }
    var error by remember(acc.id) { mutableStateOf<String?>(null) }
    var cat by rememberSaveable(acc.id) { mutableStateOf("*") }
    var query by rememberSaveable { mutableStateOf("") }

    val fv by Store.foldersVersion.collectAsState()
    LaunchedEffect(acc.id, reload, fv) {
        error = null
        runCatching { liveOf(acc, force = reload > 0) }.onSuccess { data = it }.onFailure { error = it.message ?: "שגיאה" }
    }

    val d = data
    val entries = remember(d, favs, query, recent) {
        d?.let { (cats, chans) ->
            val counts = chans.groupingBy { it.cat }.eachCount()
            val ordered = cats.sortedBy { if (it.name.trim().startsWith("il", ignoreCase = true)) 0 else 1 }
            listOf(
                CatEntry("*", "כל הערוצים", chans.size),
                CatEntry("recent", "🕘 נצפו לאחרונה", chans.count { it.key in recent }),
                CatEntry("fav", "★ מועדפים", chans.count { favs.containsKey(it.key) }),
            ) + ordered.map { CatEntry(it.id, it.name, counts[it.id] ?: 0) }.filter { it.count > 0 && matches(it.name, query) }
        }
    }
    BrowseFrame(entries, cat, { cat = it }, query, { query = it }, "חיפוש ערוץ או תיקייה", toolbar = {
        TvButton("בחירת תיקיות", Modifier.restoreFocus("folders:live")) { UiState.open(Nav.Folders(acc.id, "live"), "folders:live") }
        Spacer(Modifier.width(8.dp))
        TvButton("רענן") { data = null; reload++ }
        Spacer(Modifier.width(8.dp))
        AccountChips(accounts, acc.id) { accId = it.id; Store.selectedLive = it.id }
    }) {
        when {
            error != null && d == null -> Message("לא הצלחתי לטעון ערוצים", error, "נסה שוב" to { reload++ })
            d == null -> Message("טוען ערוצים…")
            d.first.isEmpty() -> Message("לא נבחרו תיקיות", "בחר אילו תיקיות להוריד", "בחירת תיקיות" to { UiState.open(Nav.Folders(acc.id, "live")) })
            else -> {
                val (cats, chans) = d
                val catNames = remember(cats) { cats.associate { it.id to it.name } }
                val shown = remember(d, cat, query, favs, recent) {
                    if (cat == "recent") {
                        val byKey = chans.associateBy { it.key }
                        recent.mapNotNull { byKey[it] }.filter { matches(it.name, query) }
                    } else chans.filter { c ->
                        (cat == "*" || (cat == "fav" && favs.containsKey(c.key)) || c.cat == cat) &&
                            (matches(c.name, query) || matches(catNames[c.cat].orEmpty(), query))
                    }
                }
                if (shown.isEmpty()) Message(if (cat == "fav") "אין ערוצים במועדפים" else "לא נמצאו ערוצים", if (cat == "fav") "לחיצה ארוכה על ערוץ מוסיפה אותו למועדפים" else null)
                else LiveGuide(
                    shown, favs,
                    epgUrl = { ch -> if (acc.isXtream && ch.acc == acc.id) Xtream.epgUrl(acc, ch.id) else null },
                    onPlay = { ch ->
                        val list = shown.map {
                            val xa = if (acc.isXtream && it.acc == acc.id) acc else null
                            PlayItem(it.url, it.name, it.headers, it.altUrl, live = true, liveKey = it.key, epg = xa?.let { a -> Xtream.epgUrl(a, it.id) })
                        }
                        // The preview's connection was just closed; give the server a moment before the player connects.
                        liveScope.launch { kotlinx.coroutines.delay(300); PlayQueue.play(ctx, list, shown.indexOf(ch)) }
                    },
                    onFav = { ch -> Store.toggleFav(ch.key, JSONObject().put("name", ch.name)) },
                )
            }
        }
    }
}

// ---------------------------------------------------------------- Movies / series
@Composable
fun VodTab(kind: String) {
    val accounts by Store.accounts.collectAsState()
    val favs by Store.favorites.collectAsState()
    val pv by Store.progressVersion.collectAsState()
    val xt = accounts.filter { it.isXtream }
    if (xt.isEmpty()) {
        Message(
            "כדי לראות ${if (kind == "movie") "סרטים" else "סדרות"} צריך חשבון Xtream",
            "מוסיפים אותו מהטלפון במסך ההגדרות", "פתח הגדרות" to { UiState.open(Nav.Settings) },
        ); return
    }
    var accId by rememberSaveable { mutableStateOf(Store.selectedVod.ifBlank { xt.first().id }) }
    val acc = xt.firstOrNull { it.id == accId } ?: xt.first()
    var reload by remember { mutableIntStateOf(0) }
    var data by remember(acc.id, kind) { mutableStateOf<Pair<List<Category>, List<VodItem>>?>(null) }
    var error by remember(acc.id, kind) { mutableStateOf<String?>(null) }
    var cat by rememberSaveable(acc.id, kind) { mutableStateOf("*") }
    var query by rememberSaveable(kind) { mutableStateOf("") }

    val fv by Store.foldersVersion.collectAsState()
    LaunchedEffect(acc.id, kind, reload, fv) {
        error = null
        runCatching { Xtream.vod(acc, kind, force = reload > 0) }.onSuccess { data = it }.onFailure { error = it.message ?: "שגיאה" }
    }

    val d = data
    val recentKeys = remember(pv, kind) { Store.recentVod(kind) }
    val entries = remember(d, favs, query, recentKeys) {
        d?.let { (cats, items) ->
            val counts = items.groupingBy { it.cat }.eachCount()
            listOf(
                CatEntry("*", "נוספו לאחרונה", items.size),
                CatEntry("recent", "🕘 נצפו לאחרונה", recentKeys.size),
                CatEntry("fav", "★ מועדפים", items.count { favs.containsKey(it.key) }),
            ) + cats.map { CatEntry(it.id, it.name, counts[it.id] ?: 0) }.filter { it.count > 0 && matches(it.name, query) }
        }
    }
    BrowseFrame(
        entries, cat, { cat = it }, query, { query = it },
        if (kind == "movie") "חיפוש סרט או תיקייה" else "חיפוש סדרה או תיקייה",
        toolbar = {
            TvButton("בחירת תיקיות", Modifier.restoreFocus("folders:$kind")) { UiState.open(Nav.Folders(acc.id, kind), "folders:$kind") }
            Spacer(Modifier.width(8.dp))
            TvButton("רענן") { data = null; reload++ }
            Spacer(Modifier.width(8.dp))
            AccountChips(xt, acc.id) { accId = it.id; Store.selectedVod = it.id }
        },
    ) {
        when {
            error != null && d == null -> Message("לא הצלחתי לטעון את הקטלוג", error, "נסה שוב" to { reload++ })
            d == null -> Message("טוען קטלוג…")
            d.first.isEmpty() -> Message("לא נבחרו תיקיות", "בחר אילו תיקיות להוריד", "בחירת תיקיות" to { UiState.open(Nav.Folders(acc.id, kind)) })
            else -> {
                val (cats, items) = d
                val catNames = remember(cats) { cats.associate { it.id to it.name } }
                val shown = remember(d, cat, query, favs, recentKeys) {
                    if (cat == "recent") {
                        val byKey = items.associateBy { it.key }
                        return@remember recentKeys.mapNotNull { byKey[it] }.filter { matches(it.name, query) }
                    }
                    items.asSequence()
                        .filter { (cat == "*" || (cat == "fav" && favs.containsKey(it.key)) || it.cat == cat) && (matches(it.name, query) || matches(catNames[it.cat].orEmpty(), query)) }
                        .let { s -> if (cat == "*") s.sortedByDescending { it.added } else s }
                        .toList()
                }
                if (shown.isEmpty()) Message(
                    if (cat == "fav") "אין עדיין מועדפים" else "לא נמצאו תוצאות",
                    if (cat == "fav") "לחיצה ארוכה על פוסטר מוסיפה אותו למועדפים" else null,
                )
                else LazyVerticalGrid(
                    GridCells.Adaptive(96.dp), Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(shown, key = { it.key }) { item ->
                        val prog = remember(item.key, pv) { movieFraction(item) }
                        PosterCard(item, prog, favs.containsKey(item.key), onLongClick = { Store.toggleFav(item.key, item.toJson()) }, modifier = Modifier.restoreFocus(item.key)) {
                            UiState.open(Nav.Details(item), item.key)
                        }
                    }
                }
            }
        }
    }
}

private fun movieFraction(item: VodItem): Float? =
    if (item.kind != "movie") null
    else Store.progress(item.key)?.takeIf { it.dur > 0 && it.pos > 30_000 }?.let { it.pos.toFloat() / it.dur }

private fun fmtTime(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

// ---------------------------------------------------------------- Details
@Composable
fun DetailsScreen(item: VodItem) {
    val ctx = LocalContext.current
    val acc = Store.account(item.acc) ?: run { Message("החשבון של הפריט הזה נמחק"); return }
    val favs by Store.favorites.collectAsState()
    val pv by Store.progressVersion.collectAsState()
    var d by remember(item.key) { mutableStateOf(UiState.detailsCache[item.key]) }
    var error by remember(item.key) { mutableStateOf<String?>(null) }
    var season by rememberSaveable(item.key) { mutableStateOf<Int?>(null) }
    val playFocus = remember { FocusRequester() }
    val isSeries = item.kind == "series"
    // Gold scan (mockup B): poster slides in with a glint, the title tightens into place.
    val openAnim = LocalOpenAnim.current
    val appear = remember { androidx.compose.animation.core.Animatable(if (openAnim) 0f else 1f) }
    val glint = remember { androidx.compose.animation.core.Animatable(if (openAnim) 0f else 1f) }
    LaunchedEffect(Unit) {
        if (openAnim) {
            launch { kotlinx.coroutines.delay(60); appear.animateTo(1f, androidx.compose.animation.core.tween(360, easing = PopEasing)) }
            launch { kotlinx.coroutines.delay(300); glint.animateTo(1f, androidx.compose.animation.core.tween(380)) }
        }
    }

    LaunchedEffect(item.key) {
        runCatching { if (isSeries) Xtream.seriesInfo(acc, item.id) else Xtream.movieInfo(acc, item.id) }
            .onSuccess { d = it; UiState.detailsCache[item.key] = it }.onFailure { error = it.message ?: "שגיאה" }
    }

    val info = d
    val allEps = remember(info) { info?.seasons?.values?.flatten().orEmpty() }
    val lastEp = remember(info, pv) {
        allEps.mapNotNull { e -> Store.progress("e:${acc.id}:${e.id}")?.let { e to it } }.maxByOrNull { it.second.ts }
    }
    LaunchedEffect(info) {
        if (info != null && season == null) season = lastEp?.first?.season ?: info.seasons.keys.firstOrNull()
        if (info != null) defaultFocus(playFocus)
    }

    fun subsQuery(ep: Episode? = null) = Subs.Query(
        item.kind, item.name, info?.year?.ifBlank { item.year } ?: item.year, info?.imdb, info?.tmdb, info?.oname ?: item.name,
        ep?.season ?: 0, ep?.num ?: 0,
    )

    fun playMovie(fromStart: Boolean) {
        val ext = info?.ext ?: item.ext
        PlayQueue.play(
            ctx, listOf(PlayItem(Xtream.movieUrl(acc, item.id, ext), item.name, progressKey = item.key, vod = item, subs = subsQuery())),
            0, fromStart,
        )
    }

    fun playEpisode(ep: Episode, fromStart: Boolean = false) {
        val list = allEps.map { e ->
            PlayItem(
                Xtream.episodeUrl(acc, e.id, e.ext), "${item.name} · עונה ${e.season} פרק ${e.num}",
                progressKey = "e:${acc.id}:${e.id}", vod = item, epId = e.id, subs = subsQuery(e),
            )
        }
        PlayQueue.play(ctx, list, allEps.indexOf(ep), fromStart)
    }

    Box(Modifier.fillMaxSize().background(NavyDeep)) {
        val backdrop = info?.backdrop?.ifBlank { null } ?: info?.poster?.ifBlank { null } ?: item.poster
        if (backdrop.isNotBlank()) AsyncImage(
            backdrop, null, Modifier.fillMaxWidth().height(340.dp).alpha(0.3f), contentScale = ContentScale.Crop,
        )
        val portrait = isPortrait()
        val side = if (Device.isTv) 40.dp else 14.dp
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = side, end = side, top = 24.dp, bottom = 32.dp)) {
            item {
                Row {
                    Box(
                        Modifier.width(if (portrait) 110.dp else 170.dp).aspectRatio(2f / 3f)
                            .graphicsLayer {
                                val a = appear.value
                                translationX = 70.dp.toPx() * (1f - a)
                                scaleX = 0.9f + 0.1f * a; scaleY = scaleX
                                rotationZ = 2f * (1f - a)
                                alpha = a
                            }
                            .background(NavyLight, RoundedCornerShape(12.dp))
                            .clip(RoundedCornerShape(12.dp))
                            .drawWithContent {
                                drawContent()
                                val g = glint.value
                                if (g in 0.001f..0.999f) {
                                    // A soft light band passes over the poster once.
                                    val w = size.width * 0.35f
                                    val x = size.width * 1.4f - g * size.width * 1.8f
                                    rotate(-20f, androidx.compose.ui.geometry.Offset(x, size.height / 2)) {
                                        drawRect(Color.White.copy(alpha = 0.28f), androidx.compose.ui.geometry.Offset(x - w / 2, -size.height), androidx.compose.ui.geometry.Size(w, size.height * 3))
                                    }
                                }
                            },
                    ) {
                        val poster = info?.poster?.ifBlank { null } ?: item.poster
                        if (poster.isNotBlank()) AsyncImage(poster, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    }
                    Spacer(Modifier.width(if (portrait) 14.dp else 24.dp))
                    Column(Modifier.weight(1f).graphicsLayer { translationX = -36.dp.toPx() * (1f - appear.value); alpha = 0.2f + 0.8f * appear.value }) {
                        Text(
                            item.name, color = TextMain, fontSize = if (portrait) 21.sp else 26.sp, fontWeight = FontWeight.Bold,
                            letterSpacing = (0.45f * (1f - appear.value)).em,
                            modifier = Modifier.graphicsLayer { alpha = appear.value },
                        )
                        Spacer(Modifier.height(4.dp))
                        @OptIn(ExperimentalLayoutApi::class)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            val year = info?.year?.ifBlank { null } ?: item.year
                            if (year.isNotBlank()) Text(year, color = TextDim, fontSize = 17.sp)
                            info?.genre?.takeIf { it.isNotBlank() }?.let { Text(it, color = TextDim, fontSize = 17.sp, maxLines = 1) }
                            info?.duration?.takeIf { it > 0 }?.let { Text("${it / 60} דק׳", color = TextDim, fontSize = 17.sp) }
                            val r = info?.rating?.takeIf { it > 0 } ?: item.rating
                            if (r > 0) Text("★ %.1f".format(r), color = Gold, fontSize = 17.sp)
                        }
                        Spacer(Modifier.height(10.dp))
                        when {
                            error != null -> Text("לא הצלחתי לטעון פרטים: $error", color = Yellow, fontSize = 17.sp)
                            info == null -> Text("טוען…", color = TextDim, fontSize = 17.sp)
                            else -> SettingsRow {
                                if (!isSeries) {
                                    val p = Store.progress(item.key)?.takeIf { it.pos > 30_000 && (it.dur <= 0 || it.pos < it.dur - 60_000) }
                                    if (p != null) {
                                        TvButton("▶ המשך מ-${fmtTime(p.pos)}", Modifier.focusRequester(playFocus)) { playMovie(false) }
                                        TvButton("מההתחלה") { playMovie(true) }
                                    } else TvButton("▶ נגן", Modifier.focusRequester(playFocus)) { playMovie(true) }
                                } else {
                                    val le = lastEp
                                    if (le != null) TvButton("▶ המשך: עונה ${le.first.season} פרק ${le.first.num}", Modifier.focusRequester(playFocus)) { playEpisode(le.first) }
                                    else allEps.firstOrNull()?.let { TvButton("▶ נגן מהפרק הראשון", Modifier.focusRequester(playFocus)) { playEpisode(it, true) } }
                                }
                                val fav = favs.containsKey(item.key)
                                TvButton(if (fav) "★ במועדפים" else "☆ הוסף למועדפים") { Store.toggleFav(item.key, item.toJson()) }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        info?.plot?.takeIf { it.isNotBlank() }?.let { Text(it, color = TextMain, fontSize = 15.sp, lineHeight = 22.sp, maxLines = 5, overflow = TextOverflow.Ellipsis) }
                        Spacer(Modifier.height(6.dp))
                        info?.director?.takeIf { it.isNotBlank() }?.let { Text("במאי: $it", color = TextDim, fontSize = 13.sp, maxLines = 1) }
                    }
                }
            }
            if (info != null) {
                item { CastRow(info.cast, acc.id, subsQuery()) }
            }
            if (isSeries && info != null) {
                item {
                    Spacer(Modifier.height(24.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(4.dp)) {
                        items(info.seasons.keys.toList()) { s -> TvButton("עונה $s", selected = s == season) { season = s } }
                    }
                    Spacer(Modifier.height(10.dp))
                }
                val eps = season?.let { info.seasons[it] } ?: info.seasons.values.firstOrNull().orEmpty()
                items(eps, key = { it.id }) { ep -> EpisodeRow(acc, ep, pv) { playEpisode(ep) } }
            }
        }
    }
}

@Composable
fun EpisodeRow(acc: Account, ep: Episode, pv: Int, onClick: () -> Unit) {
    val p = remember(ep.id, pv) { Store.progress("e:${acc.id}:${ep.id}") }
    val tv = Device.isTv
    TvCard(onClick = onClick, modifier = Modifier.fillMaxWidth(if (tv) 0.8f else 1f).padding(vertical = 4.dp), scale = 1.02f) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(if (tv) 176.dp else 116.dp).aspectRatio(16f / 9f).background(NavyLight, RoundedCornerShape(8.dp))) {
                if (ep.image.isNotBlank()) AsyncImage(ep.image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                if (p != null && p.dur > 0) ProgressBar(p.pos.toFloat() / p.dur, Modifier.align(Alignment.BottomCenter))
            }
            Spacer(Modifier.width(if (tv) 16.dp else 10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    (if (p != null && p.dur > 0 && p.pos >= p.dur * 0.9) "✅ " else "") +
                        "פרק ${ep.num}" + (ep.title.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""),
                    color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (ep.plot.isNotBlank()) Text(ep.plot, color = TextDim, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (ep.duration > 0) Text("${ep.duration / 60} דק׳", color = TextDim, fontSize = 13.sp)
            }
        }
    }
}

// ---------------------------------------------------------------- Cast + actor pages
@Composable
fun CastRow(cast: String, accId: String, q: Subs.Query) {
    var people by remember(cast) { mutableStateOf<List<Person>?>(null) }
    LaunchedEffect(cast) { people = runCatching { People.castFor(q, cast) }.getOrElse { People.names(cast).map { Person(it, null, null) } } }
    val list = people ?: return
    if (list.isEmpty()) return
    val rowState = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(list) { rowState.scrollToItem(0) }
    Column(Modifier.padding(top = 14.dp)) {
        Text("שחקנים", color = Yellow, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        LazyRow(state = rowState, horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(4.dp)) {
            items(list, key = { it.name }) { p -> PersonCard(p, Modifier.restoreFocus("p:" + p.name)) { UiState.open(Nav.Actor(p, accId), "p:" + p.name) } }
        }
    }
}

@Composable
fun PersonCard(p: Person, modifier: Modifier = Modifier, onClick: () -> Unit) {
    TvCard(onClick = onClick, modifier = modifier.width(104.dp)) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(3f / 4f).background(NavyLight), contentAlignment = Alignment.Center) {
                Text(p.name.split(' ').mapNotNull { it.firstOrNull()?.toString() }.take(2).joinToString(""), color = Muted, fontSize = 22.sp)
                if (p.image != null) AsyncImage(p.image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            }
            Text(
                p.name, color = TextMain, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 15.sp,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 5.dp).height(31.dp),
            )
        }
    }
}

@Composable
fun ActorScreen(person: Person, accId: String) {
    val favs by Store.favorites.collectAsState()
    var p by remember { mutableStateOf(person) }
    var available by remember { mutableStateOf<List<VodItem>?>(null) }
    var others by remember { mutableStateOf<List<Work>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(person) {
        runCatching {
            if (p.qid == null) p = People.resolve(listOf(person.name)).first()
            val qid = p.qid ?: throw IllegalStateException("לא נמצא מידע על ${person.name}")
            val works = People.works(qid)
            val acc = Store.account(accId)?.takeIf { it.isXtream } ?: Store.accounts.value.firstOrNull { it.isXtream }
            val catalog = if (acc == null) emptyList() else
                runCatching { Xtream.vod(acc, "movie").second }.getOrDefault(emptyList()) + runCatching { Xtream.vod(acc, "series").second }.getOrDefault(emptyList())
            val (found, missing) = People.match(works, catalog)
            available = found; others = missing
        }.onFailure { error = it.message ?: "שגיאה"; available = emptyList() }
    }
    LazyVerticalGrid(
        GridCells.Adaptive(96.dp), Modifier.fillMaxSize().background(NavyDeep),
        contentPadding = PaddingValues(start = 40.dp, end = 40.dp, top = 32.dp, bottom = 32.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 12.dp)) {
                Box(Modifier.width(170.dp).aspectRatio(3f / 4f).background(NavyLight, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
                    p.image?.let { AsyncImage(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                }
                Spacer(Modifier.width(28.dp))
                Column {
                    Text(p.name, color = TextMain, fontSize = 32.sp, fontWeight = FontWeight.Bold)
                    val a = available
                    Text(
                        when { error != null -> error!!; a == null -> "מחפש סרטים וסדרות…"; else -> "${a.size} זמינים אצלך · ${others.size} נוספים" },
                        color = TextDim, fontSize = 17.sp, modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        }
        val a = available.orEmpty()
        if (a.isNotEmpty()) {
            item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                Text("זמין לצפייה", color = Yellow, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            }
            items(a, key = { it.key }) { item ->
                PosterCard(item, null, favs.containsKey(item.key), modifier = Modifier.restoreFocus(item.key)) { UiState.open(Nav.Details(item), item.key) }
            }
        }
        if (others.isNotEmpty()) {
            item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                Column(Modifier.padding(top = 18.dp)) {
                    Text("עוד הופעות (לא בתיקיות שבחרת)", color = TextDim, fontSize = 18.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        others.take(60).joinToString("  ·  ") { w -> w.title + (if (w.year.isNotEmpty()) " (${w.year})" else "") + (if (w.series) " · סדרה" else "") },
                        color = TextDim, fontSize = 14.sp, lineHeight = 22.sp,
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Continue / favorites
@Composable
private fun PosterGrid(items: List<VodItem>, progress: (VodItem) -> Float?) {
    val favs by Store.favorites.collectAsState()
    LazyVerticalGrid(
        GridCells.Adaptive(96.dp), Modifier.fillMaxSize(),
        contentPadding = PaddingValues(24.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(items, key = { it.key }) { item ->
            PosterCard(item, progress(item), favs.containsKey(item.key), onLongClick = { Store.toggleFav(item.key, item.toJson()) }, modifier = Modifier.restoreFocus(item.key)) {
                UiState.open(Nav.Details(item), item.key)
            }
        }
    }
}

@Composable
fun ContinueTab() {
    val pv by Store.progressVersion.collectAsState()
    val list = remember(pv) { Store.continueWatching() }
    val tg = remember(pv) { Store.continueTelegram() }
    if (list.isEmpty() && tg.isEmpty()) { Message("אין עדיין מה להמשיך", "סרטים, פרקים וסרטוני טלגרם שהתחלת לראות יופיעו כאן"); return }
    Column(Modifier.fillMaxSize()) {
        if (tg.isNotEmpty()) TelegramContinueRow(tg)
        if (list.isNotEmpty()) {
            val byKey = list.associate { it.first.key to it.second }
            Box(Modifier.weight(1f)) {
                PosterGrid(list.map { it.first }) { i -> byKey[i.key]?.takeIf { it.dur > 0 }?.let { it.pos.toFloat() / it.dur } }
            }
        }
    }
}

@Composable
fun TelegramContinueRow(items: List<Pair<String, Progress>>) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var msg by remember { mutableStateOf<String?>(null) }
    Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("מטלגרם", color = Yellow, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            msg?.let { Text("   $it", color = TextDim, fontSize = 14.sp) }
        }
        Spacer(Modifier.height(8.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(4.dp)) {
            items(items, key = { it.first }) { (_, p) ->
                val meta = p.tg!!
                val thumb = remember(meta) {
                    meta.optString("thumb").takeIf { it.isNotEmpty() }?.let {
                        runCatching { val b = android.util.Base64.decode(it, 0); android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap() }.getOrNull()
                    }
                }
                TvCard(onClick = {
                    scope.launch {
                        msg = "פותח…"
                        val v = Tg.videoOf(ctx, meta.optLong("chatId"), meta.optLong("msgId"))
                        msg = if (v == null) "לא הצלחתי לפתוח (צריך להיות מחובר לטלגרם)" else null
                        v?.let { PlayQueue.play(ctx, listOf(tgPlayItem(it)), 0) }
                    }
                }, modifier = Modifier.width(220.dp)) {
                    Column {
                        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(NavyLight), contentAlignment = Alignment.Center) {
                            Text("▶", color = Muted, fontSize = 24.sp)
                            thumb?.let { androidx.compose.foundation.Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                            if (p.dur > 0) ProgressBar(p.pos.toFloat() / p.dur, Modifier.align(Alignment.BottomCenter))
                        }
                        Text(
                            meta.optString("title").ifBlank { "סרטון" }, color = TextMain, fontSize = 13.sp, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(8.dp).height(34.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun FavoritesTab() {
    val favs by Store.favorites.collectAsState()
    val items = remember(favs) {
        favs.filterKeys { it.startsWith("m:") || it.startsWith("s:") }.values.mapNotNull { runCatching { VodItem.from(it) }.getOrNull() }
    }
    if (items.isEmpty()) { Message("אין עדיין מועדפים", "בעמוד של סרט או סדרה: הוסף למועדפים. ערוצים: לחיצה ארוכה בשידור חי"); return }
    PosterGrid(items) { movieFraction(it) }
}

// ---------------------------------------------------------------- Folder picker
@Composable
fun FoldersScreen(accId: String, kind: String) {
    val acc = Store.account(accId) ?: run { Message("החשבון נמחק"); return }
    var all by remember { mutableStateOf<List<Category>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var sel by remember { mutableStateOf(setOf<String>()) }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        runCatching { categoriesOf(acc, kind) }
            .onSuccess { cats -> all = cats.sortedBy { if (Folders.isIsraeli(it.name)) 0 else 1 }; sel = Folders.selected(acc, kind, cats) }
            .onFailure { error = it.message ?: "שגיאה" }
    }
    val title = when (kind) { "live" -> "שידור חי"; "movie" -> "סרטים"; else -> "סדרות" }
    val tv = Device.isTv
    Column(Modifier.fillMaxSize().background(Navy).padding(horizontal = if (tv) 36.dp else 12.dp, vertical = if (tv) 24.dp else 12.dp)) {
        SettingsRow {
            Text("בחירת תיקיות · $title", color = Yellow, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Text("${acc.name} · ${sel.size} נבחרו", color = TextDim, fontSize = 16.sp)
        }
        Text("רק התיקיות המסומנות יורדות לטלוויזיה. שאר התוכן לא נטען בכלל.", color = TextDim, fontSize = 15.sp, modifier = Modifier.padding(vertical = 6.dp))
        val cats = all
        when {
            error != null -> Message("לא הצלחתי לטעון את רשימת התיקיות", error)
            cats == null -> Message("טוען תיקיות…")
            else -> {
                val shown = remember(cats, query) { cats.filter { matches(it.name, query) } }
                Spacer(Modifier.height(8.dp))
                SettingsRow {
                    SearchBox(query, { query = it }, "חיפוש תיקייה", Modifier.width(if (isPortrait()) 200.dp else 300.dp))
                    TvButton("ישראליות בלבד") { sel = cats.filter { Folders.isIsraeli(it.name) }.map { it.id }.toSet() }
                    TvButton("סמן את המוצגות") { sel = sel + shown.map { it.id } }
                    TvButton("נקה את המוצגות") { sel = sel - shown.map { it.id }.toSet() }
                    TvButton("✓ שמור", selected = true) {
                        Store.setFolders(acc.id, kind, sel); Xtream.clearMem(); UiState.back()
                    }
                }
                Spacer(Modifier.height(8.dp))
                LazyVerticalGrid(
                    GridCells.Adaptive(if (tv) 220.dp else 160.dp), Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(shown, key = { it.id }) { c ->
                        val on = c.id in sel
                        TvCard(onClick = { sel = if (on) sel - c.id else sel + c.id }, selected = on, modifier = Modifier.fillMaxWidth(), radius = 8.dp, scale = 1.03f) {
                            Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(if (on) "☑" else "☐", color = if (on) Gold else TextDim, fontSize = 18.sp)
                                Spacer(Modifier.width(8.dp))
                                Text(c.name, color = if (on) TextMain else TextDim, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Settings
@Composable
fun SettingsScreen() {
    val accounts by Store.accounts.collectAsState()
    val tg by Store.tgKeys.collectAsState()
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    var status by remember { mutableStateOf<String?>(null) }
    var logLines by remember { mutableStateOf(Updater.readLog()) }
    var tgSize by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(tg) { tgSize = if (Tg.ready(ctx)) Tg.filesSize() else null }
    val tv = Device.isTv
    val main: @Composable ColumnScope.() -> Unit = {
            Text("הגדרות", color = Yellow, fontSize = 32.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(16.dp))
            Text("חשבונות", color = TextMain, fontSize = 22.sp)
            Spacer(Modifier.height(8.dp))
            val accountRow: @Composable (Account) -> Unit = { a ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TvCard(onClick = {
                            if (a.isXtream) scope.launch {
                                status = "בודק את ${a.name}…"
                                status = runCatching { "${a.name}: " + Xtream.check(a) }.getOrElse { "${a.name}: ${it.message}" }
                            }
                        }, modifier = Modifier.weight(1f), scale = 1.02f) {
                            Column(Modifier.padding(14.dp)) {
                                Text(a.name, color = TextMain, fontSize = 19.sp)
                                Text(
                                    when { a.id == Account.FREE_IL.id -> "מובנה · ערוצים ישראליים חופשיים"; a.isXtream -> "Xtream · ${a.user} · לחץ לבדיקה"; else -> "M3U" },
                                    color = TextDim, fontSize = 14.sp,
                                )
                            }
                        }
                        if (a.id != Account.FREE_IL.id) { Spacer(Modifier.width(8.dp)); TvButton("מחק") { Store.removeAccount(a.id) } }
                    }
            }
            // TV: the list scrolls inside the left column. Phone: the whole page scrolls, so the list is a plain column.
            if (tv) LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(4.dp)) {
                items(accounts, key = { it.id }) { a -> accountRow(a) }
            } else Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(4.dp)) {
                accounts.forEach { a -> key(a.id) { accountRow(a) } }
            }
            status?.let { Text(it, color = Yellow, fontSize = 16.sp, modifier = Modifier.padding(vertical = 8.dp)) }
            SettingsRow {
                TvButton("רענן קטלוגים") { Net.clearCache(); Xtream.clearMem(); M3u.clearMem(); status = "המטמון נוקה. הקטלוגים ייטענו מחדש" }
                if (tg != null && tgSize != null) TvButton("נקה וידאו שמור (${sizeText(tgSize!!)})") {
                    scope.launch {
                        status = "מנקה וידאו שמור של טלגרם…"
                        Tg.trimFiles(maxBytes = 0, ttlSec = 0, immunitySec = 0)
                        tgSize = Tg.filesSize()
                        status = "וידאו שמור נוקה. נשאר ${sizeText(tgSize ?: 0)}"
                    }
                }
                if (tg != null) TvButton("מחק מפתחות טלגרם") { Tg.logOut(); Store.clearTgKeys(); status = "טלגרם נותק" }
                TvButton("בדוק עדכון") { scope.launch { Updater.check(ctx, manual = true); logLines = Updater.readLog() } }
            }
            Spacer(Modifier.height(10.dp))
            SettingsRow {
                Text("גודל תצוגה", color = TextMain, fontSize = 17.sp)
                TvButton("−") { UiScale.set(UiScale.value - 0.05f) }
                Text("${Math.round(UiScale.value * 100)}%", color = Yellow, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                TvButton("+") { UiScale.set(UiScale.value + 0.05f) }
                TvButton("איפוס") { UiScale.set(1f) }
            }
            Spacer(Modifier.height(10.dp))
            Text("יומן עדכונים · גרסה ${BuildConfig.VERSION_NAME}", color = TextMain, fontSize = 17.sp)
            LazyColumn(Modifier.height(150.dp).fillMaxWidth().background(NavyDeep, RoundedCornerShape(8.dp)).padding(8.dp)) {
                items(logLines.take(100)) { l ->
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Text(l, color = TextDim, fontSize = 12.sp, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
    }
    val side: @Composable ColumnScope.() -> Unit = {
            Text("הוספת חשבונות מהטלפון", color = TextMain, fontSize = 22.sp)
            Text("סרוק עם טלפון שמחובר לאותה רשת", color = TextDim, fontSize = 16.sp, modifier = Modifier.padding(top = 6.dp, bottom = 14.dp))
            PhoneSetupQr(size = 300)
            Spacer(Modifier.height(12.dp))
            Text("בדף אפשר להוסיף חשבון Xtream, רשימת M3U ומפתחות טלגרם.", color = TextDim, fontSize = 15.sp)
            Text("טלגרם: ${if (tg != null) "מוגדר" else "לא מוגדר"}", color = TextDim, fontSize = 15.sp, modifier = Modifier.padding(top = 6.dp))
            val pc by Profile.code.collectAsState()
            val ps by Profile.status.collectAsState()
            Spacer(Modifier.height(10.dp))
            if (pc != null) {
                Text("פרופיל גיבוי: ${Profile.pretty(pc!!)}", color = Yellow, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                if (ps.isNotEmpty()) Text(ps, color = TextDim, fontSize = 14.sp)
            } else Text("אין פרופיל גיבוי. אפשר ליצור או לשחזר אחד בדף שבטלפון.", color = TextDim, fontSize = 15.sp)
            if (!tv) PhoneProfileForms()
    }
    if (tv) Row(Modifier.fillMaxSize().background(Navy).padding(48.dp)) {
        Column(Modifier.weight(1f), content = main)
        Spacer(Modifier.width(48.dp))
        Column(Modifier.width(420.dp), horizontalAlignment = Alignment.CenterHorizontally, content = side)
    } else Column(
        // Phone: one page that scrolls, settings first and the setup page below.
        Modifier.fillMaxSize().background(Navy).verticalScroll(androidx.compose.foundation.rememberScrollState()).padding(20.dp),
    ) {
        main()
        Spacer(Modifier.height(28.dp))
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, content = side)
    }
}

/**
 * Phone: create / restore the backup profile right here. Through the browser page the app is in the
 * background, and Android may cut a background app's network (data saver), so the server can't be reached.
 */
@Composable
private fun PhoneProfileForms() {
    val scope = rememberCoroutineScope()
    val pc by Profile.code.collectAsState()
    var code by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (pc == null) "פרופיל גיבוי" else "שחזור פרופיל אחר", color = Yellow, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
        SearchField(code, { code = it.uppercase() }, "קוד, למשל ABCDE-FGH23", Modifier.fillMaxWidth())
        SearchField(pin, { pin = it.filter(Char::isDigit) }, "PIN", Modifier.fillMaxWidth())
        SettingsRow {
            TvButton(if (busy) "רגע…" else "שחזר") {
                if (busy) return@TvButton
                busy = true
                scope.launch { msg = Profile.restore(code, pin.trim()) ?: "הפרופיל שוחזר: כל החשבונות וההגדרות נטענו"; busy = false }
            }
            if (pc == null) TvButton("צור פרופיל חדש עם ה-PIN") {
                if (busy) return@TvButton
                busy = true
                scope.launch {
                    msg = runCatching { "נוצר פרופיל. הקוד שלך: " + Profile.create(pin.trim()) }.getOrElse { "יצירת הפרופיל נכשלה: ${it.message}" }
                    busy = false
                }
            }
        }
        msg?.let { Text(it, color = TextMain, fontSize = 15.sp) }
    }
}

/** A sample line drawn the way the player will draw subtitles. */
@Composable
private fun SubPreview() {
    val font = SubStyle.font
    val back = SubStyle.back
    val size = SubStyle.size
    val family = androidx.compose.ui.text.font.FontFamily(SubStyle.typeface(font))
    Box(
        Modifier.padding(top = 8.dp).fillMaxWidth().height(80.dp)
            .background(androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(Color(0xFF3A5A40), Color(0xFF6B4F2A), Color(0xFF2A4A6B))), RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.BottomCenter,
    ) {
        val bg = when (back) { 1 -> Color.Black.copy(alpha = 0.6f); 2 -> Color.Black; else -> Color.Transparent }
        val shadow = when (back) {
            0 -> androidx.compose.ui.graphics.Shadow(Color.Black, blurRadius = 6f)
            3 -> androidx.compose.ui.graphics.Shadow(Color.Black, androidx.compose.ui.geometry.Offset(3f, 3f), 4f)
            else -> null
        }
        Text(
            "כך ייראו הכתוביות בסרט",
            color = Color.White, fontFamily = family, fontSize = (17 * size / 100f).sp,
            style = androidx.compose.ui.text.TextStyle(shadow = shadow),
            modifier = Modifier.padding(bottom = 8.dp).background(bg).padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

private fun sizeText(b: Long): String =
    if (b >= 1L shl 30) String.format(java.util.Locale.US, "%.1f GB", b / 1073741824.0) else "${b shr 20} MB"

/** A row of settings buttons that wraps onto the next line on a narrow screen. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsRow(content: @Composable FlowRowScope.() -> Unit) = FlowRow(
    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
    itemVerticalAlignment = Alignment.CenterVertically, content = content,
)
