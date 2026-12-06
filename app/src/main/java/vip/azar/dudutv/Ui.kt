package vip.azar.dudutv

import androidx.compose.foundation.BorderStroke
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

// Palette from MultiView VOD: navy / blue / gold
val NavyDeep = Color(0xFF050E1F)
val Navy = Color(0xFF07142A)
val NavyCard = Color(0xFF0C1F3E)
val NavyLight = Color(0xFF132B52)
val Blue = Color(0xFF2F6FD6)
val Gold = Color(0xFFD4A537)
val Yellow = Color(0xFFF2C94C)
val OnGold = Color(0xFF1B1405)
val TextMain = Color(0xFFEEF2F8)
val TextDim = Color(0xFF93A3BD)
val Line = Color(0x14FFFFFF)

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
        modifier = modifier,
        interactionSource = interaction,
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
    firstFocus: FocusRequester? = null, leftTo: FocusRequester? = null,
) {
    LazyColumn(
        modifier.width(210.dp).fillMaxHeight().background(NavyDeep),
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
                    if (c.count >= 0) Text("${c.count}", color = Color(0xFF5D6F8C), fontSize = 13.sp, modifier = Modifier.padding(start = 6.dp))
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
fun PosterCard(item: VodItem, progress: Float?, fav: Boolean, onLongClick: (() -> Unit)? = null, onClick: () -> Unit) {
    TvCard(onClick = onClick, onLongClick = onLongClick, modifier = Modifier.fillMaxWidth()) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).background(NavyLight), contentAlignment = Alignment.Center) {
                Text("▶", color = Color(0xFF4B5F82), fontSize = 24.sp)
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
                Text(ch.name.take(2), color = Color(0xFF4B5F82), fontSize = 20.sp)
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
        }
    }
}
