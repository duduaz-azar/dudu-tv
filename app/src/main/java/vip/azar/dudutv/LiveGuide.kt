package vip.azar.dudutv

import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ---------------------------------------------------------------- Channel names
/**
 * Provider names look like "UK: SKY SPORT F1 ᴿᴬᵂ" or "IL| HEBREW ᵛᴵᴾ ᴴᴰ/ᴿᴬᵂ" or "UNITED KINGDOM #####".
 * Split them into a country chip, a clean name and quality tags.
 */
object ChName {
    data class Parsed(val prefix: String, val name: String, val tags: List<String>)

    private const val SUP_FROM = "ᴬᴮᴰᴱᴳᴴᴵᴶᴷᴸᴹᴺᴼᴾᴿᵀᵁⱽᵂᵃᵇᶜᵈᵉᶠᵍʰⁱʲᵏˡᵐⁿᵒᵖʳˢᵗᵘᵛʷˣʸᶻ⁰¹²³⁴⁵⁶⁷⁸⁹"
    private const val SUP_TO = "ABDEGHIJKLMNOPRTUVWabcdefghijklmnoprstuvwxyz0123456789"
    private val TAGS = setOf("RAW", "HEVC", "H265", "FHD", "UHD", "HD", "SD", "4K", "8K", "VIP", "50FPS", "60FPS", "HDR", "MULTI")
    private val PREFIX = Regex("^\\s*([A-Za-z0-9]{2,3})\\s*[:|]\\s*")
    private val cache = HashMap<String, Parsed>()

    fun parse(raw: String): Parsed = cache.getOrPut(raw) {
        var s = buildString { raw.forEach { c -> val i = SUP_FROM.indexOf(c); append(if (i >= 0) SUP_TO[i] else c) } }
        s = s.replace(Regex("#{2,}"), " ")
        val prefix = PREFIX.find(s)?.let { m -> s = s.substring(m.range.last + 1); m.groupValues[1].uppercase() }.orEmpty()
        val tags = ArrayList<String>()
        val words = s.split(Regex("\\s+")).filter { it.isNotBlank() }.filter { w ->
            val parts = w.split('/').map { it.uppercase().trim('(', ')', '[', ']') }
            if (parts.all { it in TAGS }) { parts.forEach { if (it !in tags) tags.add(it) }; false } else true
        }
        val name = words.joinToString(" ").trim().trim('-', '|', ':').trim()
        Parsed(prefix, name.ifBlank { raw.trim() }, tags)
    }
}

// ---------------------------------------------------------------- Programme guide cache
object LiveEpg {
    private val cache = HashMap<String, Pair<Long, List<Xtream.Prog>>>()
    private val gate = Semaphore(4)

    fun cached(url: String): List<Xtream.Prog>? = cache[url]?.takeIf { System.currentTimeMillis() - it.first < 10 * 60_000 }?.second

    suspend fun get(url: String): List<Xtream.Prog> {
        cached(url)?.let { return it }
        val list = gate.withPermit { runCatching { Xtream.epg(url) }.getOrDefault(emptyList()) }
        cache[url] = System.currentTimeMillis() to list
        return list
    }

    fun now(list: List<Xtream.Prog>): Xtream.Prog? {
        val t = System.currentTimeMillis() / 1000
        return list.firstOrNull { it.start <= t && t < it.end }
    }
    fun next(list: List<Xtream.Prog>): Xtream.Prog? {
        val t = System.currentTimeMillis() / 1000
        return list.firstOrNull { it.start > t }
    }
    fun progress(p: Xtream.Prog): Float {
        val t = System.currentTimeMillis() / 1000
        return if (p.end > p.start) ((t - p.start).toFloat() / (p.end - p.start)).coerceIn(0f, 1f) else 0f
    }
    private val hm = SimpleDateFormat("HH:mm", Locale.US)
    fun hhmm(sec: Long): String = hm.format(Date(sec * 1000))
}

// ---------------------------------------------------------------- Guide: list + live preview
/**
 * Live TV as a guide: channel rows (logo, clean name, tags, what's on now + progress) and,
 * on TV, a live preview of the focused channel on the left. The preview is released before
 * the full-screen player opens (many accounts allow one connection).
 */
@OptIn(UnstableApi::class)
@Composable
fun LiveGuide(
    shown: List<LiveCh>,
    favs: Map<String, *>,
    epgUrl: (LiveCh) -> String?,
    onPlay: (LiveCh) -> Unit,
    onFav: (LiveCh) -> Unit,
) {
    val ctx = LocalContext.current
    val withPreview = !isPortrait()
    var focused by remember { mutableStateOf<LiveCh?>(null) }
    var previewOn by remember { mutableStateOf<LiveCh?>(null) }
    var paused by remember { mutableStateOf(false) }

    val player = remember {
        if (!withPreview) null else ExoPlayer.Builder(ctx)
            .setRenderersFactory(androidx.media3.exoplayer.DefaultRenderersFactory(ctx).setEnableDecoderFallback(true))
            .build().apply { volume = 0f }
    }
    fun stopPreview() { player?.run { stop(); clearMediaItems() }; previewOn = null }
    DisposableEffect(player) { onDispose { player?.release() } }

    // Leaving the screen (full-screen player, Home button): free the connection.
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_PAUSE) { paused = true; stopPreview() }
            if (e == Lifecycle.Event.ON_RESUME) paused = false
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }

    // Start the preview once focus rests on a channel.
    LaunchedEffect(focused, paused) {
        val ch = focused ?: return@LaunchedEffect
        val p = player ?: return@LaunchedEffect
        if (paused) return@LaunchedEffect
        delay(700)
        if (previewOn?.key == ch.key) return@LaunchedEffect
        val http = OkHttpDataSource.Factory(Net.iptv).apply { setDefaultRequestProperties(ch.headers) }
        p.setMediaSource(
            DefaultMediaSourceFactory(DefaultDataSource.Factory(ctx, http)).createMediaSource(
                MediaItem.Builder().setUri(Uri.parse(ch.url)).apply { if (ch.url.contains(".m3u8")) setMimeType(MimeTypes.APPLICATION_M3U8) }.build(),
            ),
        )
        p.prepare(); p.playWhenReady = true
        previewOn = ch
    }

    val play: (LiveCh) -> Unit = { ch ->
        stopPreview()
        onPlay(ch)
    }

    Row(Modifier.fillMaxSize()) {
        val listState = rememberLazyListState()
        LazyColumn(
            Modifier.weight(1f).fillMaxHeight(), state = listState,
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            itemsIndexed(shown, key = { _, c -> c.key }) { i, ch ->
                ChannelRow(
                    i + 1, ch, favs.containsKey(ch.key), epgUrl(ch),
                    Modifier.onFocusChanged2 { if (it) focused = ch },
                    onClick = { play(ch) }, onLongClick = { onFav(ch) },
                )
            }
        }
        if (withPreview) PreviewPane(focused, previewOn, player, epgUrl, Modifier.width(400.dp).fillMaxHeight().padding(start = 4.dp, end = 20.dp, top = 12.dp))
    }
}

@Composable
private fun TagChip(t: String) {
    Text(
        t, color = Yellow, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1,
        modifier = Modifier.border(1.dp, Gold.copy(alpha = 0.55f), RoundedCornerShape(5.dp)).padding(horizontal = 5.dp),
    )
}

@Composable
private fun LogoPlate(ch: LiveCh, w: Int, h: Int, label: String) {
    Box(Modifier.size(w.dp, h.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFF0B1530)), contentAlignment = Alignment.Center) {
        Text(label.take(10), color = Color(0xFF8297BF), fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        if (ch.logo.isNotBlank()) AsyncImage(ch.logo, null, Modifier.fillMaxSize().padding(5.dp), contentScale = ContentScale.Fit)
    }
}

@Composable
fun ChannelRow(num: Int, ch: LiveCh, fav: Boolean, epgUrl: String?, modifier: Modifier, onClick: () -> Unit, onLongClick: () -> Unit) {
    val parsed = remember(ch.name) { ChName.parse(ch.name) }
    var epg by remember(ch.key) { mutableStateOf(epgUrl?.let { LiveEpg.cached(it) }) }
    LaunchedEffect(ch.key) { if (epgUrl != null && epg == null) epg = LiveEpg.get(epgUrl) }
    val now = epg?.let { LiveEpg.now(it) }
    TvCard(onClick = onClick, onLongClick = onLongClick, modifier = modifier.fillMaxWidth().height(64.dp), scale = 1.02f) {
        Row(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("$num", color = Muted, fontSize = 13.sp, modifier = Modifier.width(34.dp), maxLines = 1)
            LogoPlate(ch, 84, 46, parsed.name)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    if (parsed.prefix.isNotBlank()) Text(
                        parsed.prefix, color = TextDim, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.border(1.dp, Muted, RoundedCornerShape(5.dp)).padding(horizontal = 5.dp),
                    )
                    Text(parsed.name, color = TextMain, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    parsed.tags.take(3).forEach { TagChip(it) }
                    if (fav) Text("★", color = Yellow, fontSize = 15.sp)
                }
                if (now != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(now.title, color = TextDim, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text("${LiveEpg.hhmm(now.start)}–${LiveEpg.hhmm(now.end)}", color = TextDim, fontSize = 12.5.sp, maxLines = 1)
                    }
                    ProgressLine(LiveEpg.progress(now), 3)
                }
            }
        }
    }
}

@Composable
private fun ProgressLine(p: Float, h: Int) {
    Box(Modifier.fillMaxWidth().height(h.dp).clip(RoundedCornerShape(2.dp)).background(Line)) {
        // The bar fills from the start side (right in Hebrew).
        Box(Modifier.fillMaxHeight().fillMaxWidth(p).background(Yellow))
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun PreviewPane(ch: LiveCh?, playing: LiveCh?, player: ExoPlayer?, epgUrl: (LiveCh) -> String?, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(14.dp)).background(Color.Black).border(2.dp, Gold, RoundedCornerShape(14.dp))) {
            if (player != null) AndroidView(
                factory = { c ->
                    PlayerView(c).apply {
                        useController = false
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        isFocusable = false
                        this.player = player
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            if (ch != null && playing?.key != ch.key) {
                Box(Modifier.fillMaxSize().background(Color(0xFF0B1530)), contentAlignment = Alignment.Center) {
                    if (ch.logo.isNotBlank()) AsyncImage(ch.logo, null, Modifier.fillMaxSize(0.5f), contentScale = ContentScale.Fit)
                    else Text(ChName.parse(ch.name).name, color = Muted, fontSize = 18.sp)
                }
            }
            if (playing != null && playing.key == ch?.key) Text(
                "● LIVE", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopStart).padding(10.dp).background(Color(0xFFD93636), RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
        if (ch == null) { Text("בחר ערוץ כדי לראות תצוגה מקדימה", color = TextDim, fontSize = 16.sp); return@Column }
        val parsed = remember(ch.name) { ChName.parse(ch.name) }
        Text(parsed.name, color = TextMain, fontSize = 24.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        val url = epgUrl(ch)
        var epg by remember(ch.key) { mutableStateOf(url?.let { LiveEpg.cached(it) }) }
        LaunchedEffect(ch.key) { if (url != null && epg == null) epg = LiveEpg.get(url) }
        val list = epg
        val now = list?.let { LiveEpg.now(it) }
        val next = list?.let { LiveEpg.next(it) }
        if (now != null) {
            Text("עכשיו · ${LiveEpg.hhmm(now.start)}–${LiveEpg.hhmm(now.end)}", color = Yellow, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text(now.title, color = TextMain, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            ProgressLine(LiveEpg.progress(now), 6)
        } else if (url != null && list == null) Text("טוען לוח שידורים…", color = TextDim, fontSize = 15.sp)
        else if (url != null) Text("אין לוח שידורים לערוץ הזה", color = TextDim, fontSize = 15.sp)
        next?.let { Text("אחר כך · ${LiveEpg.hhmm(it.start)} · ${it.title}", color = TextDim, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        Spacer(Modifier.height(4.dp))
        Text("OK · מסך מלא     לחיצה ארוכה · מועדפים", color = Muted, fontSize = 13.sp)
    }
}
