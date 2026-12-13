package vip.azar.dudutv

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.foundation.clickable
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.launch
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Surface
import coil.compose.AsyncImage

/** App colours. Two themes: navy/blue/gold (default) and green/white. Switched in Settings. */
data class Palette(
    val deep: Color, val bg: Color, val card: Color, val light: Color, val blue: Color, val gold: Color,
    val yellow: Color, val onGold: Color, val text: Color, val dim: Color, val line: Color,
    val header: Color, val onHeader: Color, val muted: Color, val isLight: Boolean,
)

val NavyGold = Palette(
    deep = Color(0xFF050E1F), bg = Color(0xFF07142A), card = Color(0xFF0C1F3E), light = Color(0xFF132B52),
    blue = Color(0xFF2F6FD6), gold = Color(0xFFD4A537), yellow = Color(0xFFF2C94C), onGold = Color(0xFF1B1405),
    text = Color(0xFFEEF2F8), dim = Color(0xFF93A3BD), line = Color(0x14FFFFFF),
    header = Color(0xFF050E1F), onHeader = Color(0xFFEEF2F8), muted = Color(0xFF4B5F82), isLight = false,
)

val GreenWhite = Palette(
    deep = Color(0xFF1B5E20), bg = Color(0xFF2E7D32), card = Color(0xFF388E3C), light = Color(0xFF4CAF50),
    blue = Color(0xFFFFFFFF), gold = Color(0xFFFFFFFF), yellow = Color(0xFFFFFFFF), onGold = Color(0xFF1B5E20),
    text = Color(0xFFFFFFFF), dim = Color(0xFFC8E6C9), line = Color(0x33FFFFFF),
    header = Color(0xFF1B5E20), onHeader = Color(0xFFFFFFFF), muted = Color(0xFF81C784), isLight = true,
)

/** User display size (Settings › גודל תצוגה), on top of the TV's own density. */
object UiScale {
    var value by mutableFloatStateOf(1f)
    fun set(v: Float) { value = (Math.round(v * 20) / 20f).coerceIn(0.7f, 1.4f); Store.uiScale = value }
}

object Themes {
    val all = listOf("navy" to NavyGold, "green" to GreenWhite)
    var current by mutableStateOf(NavyGold)
    fun apply(id: String) { current = all.firstOrNull { it.first == id }?.second ?: NavyGold }
}

val NavyDeep: Color get() = Themes.current.deep
val Navy: Color get() = Themes.current.bg
val NavyCard: Color get() = Themes.current.card
val NavyLight: Color get() = Themes.current.light
val Blue: Color get() = Themes.current.blue
val Gold: Color get() = Themes.current.gold
val Yellow: Color get() = Themes.current.yellow
val OnGold: Color get() = Themes.current.onGold
val TextMain: Color get() = Themes.current.text
val TextDim: Color get() = Themes.current.dim
val Line: Color get() = Themes.current.line
val HeaderBg: Color get() = Themes.current.header
val OnHeader: Color get() = Themes.current.onHeader
val Muted: Color get() = Themes.current.muted

val LogoScript = androidx.compose.ui.text.font.FontFamily(androidx.compose.ui.text.font.Font(R.font.yellowtail))
val LogoTech = androidx.compose.ui.text.font.FontFamily(androidx.compose.ui.text.font.Font(R.font.michroma))

/** The theme switch is a surprise: hidden until the logo gets 3 presses in a row (again to hide it). */
object ThemeLock {
    var unlocked by mutableStateOf(false)
    private val taps = ArrayDeque<Long>()
    fun init() { unlocked = Store.themesUnlocked }
    /** Returns the new state when this press completes the 3-press code, else null. */
    fun tap(): Boolean? {
        val now = android.os.SystemClock.uptimeMillis()
        taps.addLast(now)
        while (taps.size > 3) taps.removeFirst()
        if (taps.size < 3 || now - taps.first() > 1500) return null
        taps.clear()
        unlocked = !unlocked
        Store.themesUnlocked = unlocked
        return unlocked
    }
}

/** The header logo: focusable, and the key to the hidden theme switch. Nothing tells you so. */
@Composable
fun SecretLogo(size: Float) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var focused by remember { mutableStateOf(false) }
    val flick = remember { androidx.compose.animation.core.Animatable(1f) }
    Box(
        Modifier
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                val on = ThemeLock.tap() ?: return@clickable
                scope.launch {
                    // neon flicker
                    repeat(3) { flick.snapTo(0.25f); kotlinx.coroutines.delay(70); flick.snapTo(1f); kotlinx.coroutines.delay(60) }
                }
                android.widget.Toast.makeText(
                    ctx, if (on) "🎨 הפתעה! בהגדרות נפתחה \"ערכת צבעים\"" else "ערכת הצבעים הוסתרה שוב", android.widget.Toast.LENGTH_LONG,
                ).show()
            }
            .graphicsLayer { alpha = flick.value; val s = if (focused) 1.06f else 1f; scaleX = s; scaleY = s },
    ) { DuduLogo(size, bright = focused) }
}

/** Logo B: "Dudu" in neon script + "TV" in a tech frame. */
@Composable
fun DuduLogo(size: Float = 34f, bright: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 4.dp)) {
        CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Dudu", fontFamily = LogoScript, fontSize = size.sp,
                    color = if (Themes.current.isLight) OnHeader else Yellow,
                    style = androidx.compose.ui.text.TextStyle(
                        shadow = androidx.compose.ui.graphics.Shadow(if (Themes.current.isLight) Color(0x66000000) else Gold, blurRadius = if (bright) 34f else 18f),
                    ),
                )
                Spacer(Modifier.width((size / 4).dp))
                Text(
                    "TV", fontFamily = LogoTech, fontSize = (size * 0.36f).sp, color = OnHeader,
                    modifier = Modifier.border(1.5.dp, if (Themes.current.isLight) OnHeader else Blue, RoundedCornerShape(5.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
    }
}

/** True inside a [TvCard] that has focus. */
val LocalFocused = compositionLocalOf { false }

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    radius: Dp = 10.dp,
    focusedFill: Color = NavyLight,
    scale: Float = 1.04f,
    content: @Composable BoxScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Surface(
        onClick = onClick,
        onLongClick = onLongClick,
        interactionSource = interaction,
        // TV Surface only reacts to the remote; taps and long-presses make it work on phones too.
        modifier = modifier.pointerInput(onClick, onLongClick) {
            detectTapGestures(onTap = { onClick() }, onLongPress = onLongClick?.let { l -> { l() } })
        },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(radius)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) NavyLight else NavyCard,
            contentColor = TextMain,
            focusedContainerColor = focusedFill,
            focusedContentColor = TextMain,
            pressedContainerColor = Gold,
            pressedContentColor = OnGold,
        ),
        border = ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(2.5.dp, Gold))),
        scale = ClickableSurfaceDefaults.scale(focusedScale = scale),
    ) {
        CompositionLocalProvider(LocalFocused provides focused) { content() }
    }
}

/** Gold when focused, like the "gold" buttons in the Mac app. */
@Composable
fun TvButton(label: String, modifier: Modifier = Modifier, selected: Boolean = false, onClick: () -> Unit) {
    TvCard(onClick = onClick, modifier = modifier, selected = selected, focusedFill = Gold, radius = 8.dp, scale = 1.05f) {
        val f = LocalFocused.current
        Text(
            label, color = if (f) OnGold else if (selected) Yellow else TextMain, fontSize = 16.sp, maxLines = 1,
            fontWeight = if (f || selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
        )
    }
}

fun Modifier.onFocusChanged2(cb: (Boolean) -> Unit): Modifier = this.then(Modifier.onFocusChanged { cb(it.hasFocus) })

@Composable
fun Message(text: String, sub: String? = null, action: Pair<String, () -> Unit>? = null) {
    Column(Modifier.fillMaxSize().padding(48.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text, color = TextMain, fontSize = 26.sp)
        sub?.let { Text(it, color = TextDim, fontSize = 18.sp, modifier = Modifier.padding(top = 10.dp)) }
        action?.let { (l, f) -> Spacer(Modifier.height(20.dp)); TvButton(l, onClick = f) }
    }
}

@Composable
fun SearchField(value: String, onChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier, onDone: () -> Unit = {}) {
    OutlinedTextField(
        value = value, onValueChange = onChange, singleLine = true,
        placeholder = { Text(placeholder, color = TextDim, fontSize = 14.sp) },
        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 15.sp),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onDone() }, onDone = { onDone() }),
        shape = RoundedCornerShape(22.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = TextMain, unfocusedTextColor = TextMain,
            focusedBorderColor = Gold, unfocusedBorderColor = Line,
            focusedContainerColor = NavyCard, unfocusedContainerColor = NavyCard, cursorColor = Gold,
        ),
        modifier = modifier.heightIn(min = 46.dp),
    )
}

@Composable
fun SearchBox(value: String, onChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier) {
    var editing by remember { mutableStateOf(false) }
    var refocus by remember { mutableIntStateOf(0) }
    if (!editing) {
        TvCard(onClick = { editing = true }, modifier = modifier.focusRequester(UiState.searchFocus), radius = 22.dp, scale = 1.02f) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("⌕  ", color = Gold, fontSize = 16.sp)
                Text(value.ifBlank { placeholder }, color = if (value.isBlank()) TextDim else TextMain, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        LaunchedEffect(refocus) { if (refocus > 0) runCatching { UiState.searchFocus.requestFocus() } }
        DisposableEffect(Unit) { UiState.searchReady = true; onDispose { UiState.searchReady = false } }
    } else {
        val fr = remember { FocusRequester() }
        var hadFocus by remember { mutableStateOf(false) }
        SearchField(
            value, onChange, placeholder,
            modifier.focusRequester(fr).onFocusChanged { if (it.isFocused) hadFocus = true else if (hadFocus) { editing = false } },
            onDone = { editing = false; refocus++ },
        )
        LaunchedEffect(Unit) { runCatching { fr.requestFocus() } }
    }
}

@Composable
fun AccountChips(accounts: List<Account>, selected: String, onSelect: (Account) -> Unit) {
    if (accounts.size < 2) return
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(4.dp)) {
        items(accounts, key = { it.id }) { a -> TvButton(a.name, selected = a.id == selected) { onSelect(a) } }
    }
}

data class CatEntry(val id: String, val name: String, val count: Int)

@Composable
fun CategoryColumn(
    cats: List<CatEntry>, selected: String, onSelect: (String) -> Unit, modifier: Modifier = Modifier,
    firstFocus: FocusRequester? = null, leftTo: FocusRequester? = null, width: Dp = 210.dp,
) {
    LazyColumn(
        modifier.width(width).fillMaxHeight().background(NavyDeep),
        contentPadding = PaddingValues(8.dp), verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        itemsIndexed(cats, key = { _, c -> c.id }) { i, c ->
            val on = c.id == selected
            var m = Modifier.fillMaxWidth()
            if (i == 0 && firstFocus != null) {
                m = m.focusRequester(firstFocus)
                DisposableEffect(Unit) { UiState.catReady = true; onDispose { UiState.catReady = false } }
            }
            if (leftTo != null) m = m.focusProperties { left = if (UiState.searchReady) leftTo else FocusRequester.Default }
            TvCard(onClick = { onSelect(c.id) }, selected = on, modifier = m, radius = 6.dp, scale = 1.02f) {
                val f = LocalFocused.current
                Row(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        c.name, color = if (on) Yellow else if (f) TextMain else TextDim, fontSize = 14.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    )
                    if (c.count >= 0) Text("${c.count}", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(start = 6.dp))
                }
            }
        }
    }
}

@Composable
fun ProgressBar(fraction: Float, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(4.dp).background(Color(0x80000000))) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(fraction.coerceIn(0f, 1f)).background(Gold))
    }
}

@Composable
fun PosterCard(item: VodItem, progress: Float?, fav: Boolean, onLongClick: (() -> Unit)? = null, modifier: Modifier = Modifier, onClick: () -> Unit) {
    TvCard(onClick = onClick, onLongClick = onLongClick, modifier = modifier.fillMaxWidth()) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).background(NavyLight), contentAlignment = Alignment.Center) {
                Text("▶", color = Muted, fontSize = 24.sp)
                if (item.poster.isNotBlank()) AsyncImage(item.poster, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                if (fav) Text("★", color = Yellow, fontSize = 20.sp, modifier = Modifier.align(Alignment.TopEnd).padding(6.dp))
                progress?.let { ProgressBar(it, Modifier.align(Alignment.BottomCenter)) }
            }
            Text(
                item.name, color = TextMain, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 15.sp,
                modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 5.dp).height(32.dp),
            )
            Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, bottom = 6.dp)) {
                Text(item.year, color = TextDim, fontSize = 11.sp, modifier = Modifier.weight(1f))
                if (item.rating > 0) Text("★ %.1f".format(item.rating), color = Gold, fontSize = 11.sp)
            }
        }
    }
}

@Composable
fun ChannelTile(ch: LiveCh, fav: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    TvCard(onClick = onClick, onLongClick = onLongClick, modifier = Modifier.fillMaxWidth()) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(NavyLight), contentAlignment = Alignment.Center) {
                Text(ch.name.take(2), color = Muted, fontSize = 20.sp)
                if (ch.logo.isNotBlank()) AsyncImage(ch.logo, null, Modifier.fillMaxSize().padding(8.dp), contentScale = ContentScale.Fit)
                if (fav) Text("★", color = Yellow, fontSize = 20.sp, modifier = Modifier.align(Alignment.TopEnd).padding(6.dp))
            }
            Text(
                ch.name, color = TextMain, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp),
            )
        }
    }
}

@Composable
fun PhoneSetupQr(modifier: Modifier = Modifier, size: Int = 260) {
    var url by remember { mutableStateOf<String?>(null) }
    DisposableEffect(Unit) {
        url = SetupServer.start()
        onDispose { SetupServer.stop() }
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        val u = url
        if (u == null) Text("אין חיבור לרשת מקומית", color = TextDim, fontSize = 16.sp)
        else {
            val img = remember(u) { qrBitmap(u) }
            Image(img, null, Modifier.size(size.dp).background(Color.White, RoundedCornerShape(12.dp)).padding(10.dp))
            Text(u, color = TextDim, fontSize = 15.sp, modifier = Modifier.padding(top = 8.dp))
            if (!Device.isTv) {
                // On a phone the page is opened right here instead of scanning the screen.
                val ctx = androidx.compose.ui.platform.LocalContext.current
                Spacer(Modifier.height(8.dp))
                TvButton("פתח את דף ההגדרות") {
                    runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(u))) }
                }
            }
        }
    }
}
