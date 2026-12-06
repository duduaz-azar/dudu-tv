package vip.azar.dudutv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Surface
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import dev.g000sha256.tdl.dto.*
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun TelegramTab() {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) { Tg.start(ctx) }
    val auth by Tg.auth.collectAsState()
    val needsKeys by Tg.needsKeys.collectAsState()
    val err by Tg.lastError.collectAsState()
    if (needsKeys) { KeysSetup(); return }
    if (err?.contains("API_ID") == true) {
        Center("מפתחות ה-API שגויים. סגור ופתח את האפליקציה כדי להזין אותם מחדש."); return
    }
    when (val s = auth) {
        is AuthorizationStateReady -> Browser()
        is AuthorizationStateWaitOtherDeviceConfirmation -> QrLogin(s.link)
        is AuthorizationStateWaitPassword -> PasswordLogin(s.passwordHint)
        is AuthorizationStateClosed, is AuthorizationStateLoggingOut -> Center("החיבור נסגר. הפעל מחדש את האפליקציה.")
        else -> Center("מתחבר לטלגרם…")
    }
}

@Composable
fun Center(text: String) {
    val err by Tg.lastError.collectAsState()
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text, color = TextMain, fontSize = 28.sp)
        err?.let { Text(it, color = TextDim, fontSize = 16.sp, modifier = Modifier.padding(top = 16.dp)) }
    }
}

// ---------- Login ----------

fun qrBitmap(text: String, size: Int = 480): ImageBitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
    val px = IntArray(size * size) { i -> if (m.get(i % size, i / size)) 0xFF0B1F3A.toInt() else 0xFFFFFFFF.toInt() }
    return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888).asImageBitmap()
}

@Composable
fun QrLogin(link: String) {
    val img = remember(link) { qrBitmap(link) }
    Row(Modifier.fillMaxSize().padding(64.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("התחברות לטלגרם", color = Yellow, fontSize = 40.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(24.dp))
            Text("בטלפון: טלגרם ← הגדרות ← מכשירים ← קישור מכשיר שולחני, וסרוק את הקוד.", color = TextMain, fontSize = 24.sp)
        }
        Image(img, null, Modifier.size(360.dp).background(Color.White, RoundedCornerShape(16.dp)).padding(12.dp))
    }
}

@Composable
fun PasswordLogin(hint: String) {
    var pwd by remember { mutableStateOf("") }
    val err by Tg.lastError.collectAsState()
    Column(Modifier.fillMaxSize().padding(64.dp), verticalArrangement = Arrangement.Center) {
        Text("אימות דו-שלבי", color = Yellow, fontSize = 36.sp, fontWeight = FontWeight.Bold)
        if (hint.isNotBlank()) Text("רמז: $hint", color = TextDim, fontSize = 20.sp)
        Spacer(Modifier.height(24.dp))
        OutlinedTextField(
            value = pwd, onValueChange = { pwd = it }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = TextMain, unfocusedTextColor = TextMain,
                focusedBorderColor = Yellow, unfocusedBorderColor = TextDim,
            ),
            modifier = Modifier.width(480.dp),
        )
        Spacer(Modifier.height(16.dp))
        TvButton("התחבר") { Tg.lastError.value = null; Tg.sendPassword(pwd) }
        err?.let { Text(it, color = Yellow, fontSize = 18.sp, modifier = Modifier.padding(top = 12.dp)) }
    }
}

@Composable
fun KeysSetup() {
    var id by remember { mutableStateOf("") }
    var hash by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = TextMain, unfocusedTextColor = TextMain,
        focusedBorderColor = Yellow, unfocusedBorderColor = TextDim,
        focusedLabelColor = Yellow, unfocusedLabelColor = TextDim,
    )
    Column(Modifier.fillMaxSize().padding(64.dp), verticalArrangement = Arrangement.Center) {
        Text("הגדרה ראשונית", color = Yellow, fontSize = 36.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text("בטלפון או במחשב: היכנס ל-my.telegram.org, בחר API development tools, צור אפליקציה, והעתק לכאן את api_id ו-api_hash.",
            color = TextMain, fontSize = 22.sp)
        Text("הכי נוח: סרוק את הקוד עם הטלפון ומלא את המפתחות בדף שנפתח.", color = TextDim, fontSize = 18.sp)
        PhoneSetupQr(Modifier.padding(top = 12.dp), size = 200)
        Spacer(Modifier.height(24.dp))
        OutlinedTextField(
            value = id, onValueChange = { v -> id = v.filter { it.isDigit() } }, singleLine = true,
            label = { Text("api_id") }, colors = fieldColors,
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                keyboardType = androidx.compose.ui.text.input.KeyboardType.Number),
            modifier = Modifier.width(520.dp),
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = hash, onValueChange = { hash = it.trim() }, singleLine = true,
            label = { Text("api_hash") }, colors = fieldColors,
            modifier = Modifier.width(520.dp),
        )
        Spacer(Modifier.height(16.dp))
        TvButton("שמור והמשך") {
            val n = id.toIntOrNull()
            if (n == null || n <= 0) error = "api_id חייב להיות מספר"
            else if (!Regex("^[0-9a-fA-F]{32}$").matches(hash)) error = "api_hash צריך להיות 32 תווים (0-9, a-f)"
            else { error = null; Store.setTgKeys(n, hash); Tg.keysChanged() }
        }
        error?.let { Text(it, color = Yellow, fontSize = 18.sp, modifier = Modifier.padding(top = 12.dp)) }
    }
}

// ---------- Browser ----------

data class VideoRef(val fileId: Int, val duration: Int, val sizeBytes: Long, val mini: ByteArray?, val title: String)
data class MsgUi(val id: Long, val date: Int, val text: String, val video: VideoRef?)

fun Message.toUi(): MsgUi = when (val c = content) {
    is MessageText -> MsgUi(id, date, c.text.text, null)
    is MessageVideo -> MsgUi(id, date, c.caption.text, VideoRef(c.video.video.id, c.video.duration, c.video.video.size, c.video.minithumbnail?.data, c.caption.text.ifBlank { c.video.fileName }))
    is MessageAnimation -> MsgUi(id, date, c.caption.text, VideoRef(c.animation.animation.id, c.animation.duration, c.animation.animation.size, c.animation.minithumbnail?.data, c.caption.text.ifBlank { "GIF" }))
    is MessageVideoNote -> MsgUi(id, date, "", VideoRef(c.videoNote.video.id, c.videoNote.duration, c.videoNote.video.size, c.videoNote.minithumbnail?.data, "הודעת וידאו"))
    is MessageDocument ->
        if (c.document.mimeType.startsWith("video/"))
            MsgUi(id, date, c.caption.text, VideoRef(c.document.document.id, 0, c.document.document.size, c.document.minithumbnail?.data, c.caption.text.ifBlank { c.document.fileName }))
        else MsgUi(id, date, "📄 " + c.document.fileName + "\n" + c.caption.text, null)
    is MessagePhoto -> MsgUi(id, date, "🖼 " + c.caption.text, null)
    else -> MsgUi(id, date, "[" + c::class.simpleName.orEmpty().removePrefix("Message") + "]", null)
}

private val dateFmt = SimpleDateFormat("dd/MM/yy HH:mm", Locale.getDefault())
fun fmtDate(sec: Int) = dateFmt.format(Date(sec * 1000L))
fun fmtDur(s: Int) = if (s <= 0) "" else "%d:%02d".format(s / 60, s % 60)
fun fmtSize(b: Long) = if (b <= 0) "" else "%.1f MB".format(b / 1048576.0)

@Composable
fun Browser() {
    val scope = rememberCoroutineScope()
    var chats by remember { mutableStateOf<List<ChatItem>>(emptyList()) }
    var chat by remember { mutableStateOf<ChatItem?>(null) }
    var msgs by remember { mutableStateOf<List<MsgUi>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var videosOnly by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf<VideoRef?>(null) }
    val firstChat = remember { FocusRequester() }

    var folderMissing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val (list, found) = Tg.chats()
        chats = list; folderMissing = !found
        if (chats.isNotEmpty()) runCatching { firstChat.requestFocus() }
    }

    fun openChat(c: ChatItem) {
        chat = c; msgs = emptyList(); loading = true
        scope.launch { msgs = Tg.history(c.id).map { it.toUi() }; loading = false }
    }

    fun loadMore() {
        val c = chat ?: return
        val oldest = msgs.lastOrNull()?.id ?: return
        loading = true
        scope.launch { msgs = msgs + Tg.history(c.id, oldest).map { it.toUi() }; loading = false }
    }

    playing?.let { v ->
        PlayerScreen(v) { playing = null }
        return
    }

    Row(Modifier.fillMaxSize().padding(24.dp)) {
        // Chats (right side in RTL)
        Column(Modifier.weight(0.32f).fillMaxHeight()) {
            Text(Tg.FOLDER_NAME, color = Yellow, fontSize = 30.sp, fontWeight = FontWeight.Bold)
            if (folderMissing) Text("התיקייה לא נמצאה, מוצגים כל הצ'אטים", color = TextDim, fontSize = 16.sp)
            Spacer(Modifier.height(12.dp))
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(6.dp)) {
                itemsIndexed(chats, key = { _, c -> c.id }) { i, c ->
                    var f by remember { mutableStateOf(false) }
                    TvCard(
                        onClick = { openChat(c) },
                        selected = chat?.id == c.id,
                        modifier = Modifier.fillMaxWidth()
                            .let { if (i == 0) it.focusRequester(firstChat) else it }
                            .onFocusChanged2 { f = it },
                    ) {
                        Text(c.title, color = TextMain, fontSize = 22.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(16.dp))
                    }
                }
            }
        }
        Spacer(Modifier.width(24.dp))
        // Messages
        Column(Modifier.weight(0.68f).fillMaxHeight()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(chat?.title ?: "בחר צ'אט", color = Yellow, fontSize = 30.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (chat != null) TvButton(if (videosOnly) "הצג הכל" else "רק סרטונים") { videosOnly = !videosOnly }
            }
            Spacer(Modifier.height(12.dp))
            val shown = if (videosOnly) msgs.filter { it.video != null } else msgs
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(6.dp)) {
                itemsIndexed(shown, key = { _, m -> m.id }) { _, m ->
                    MessageRow(m) { m.video?.let { playing = it } }
                }
                if (chat != null) item {
                    if (loading) Text("טוען…", color = TextDim, fontSize = 20.sp, modifier = Modifier.padding(16.dp))
                    else TvButton("טען הודעות ישנות יותר") { loadMore() }
                }
            }
        }
    }
}

@Composable
fun MessageRow(m: MsgUi, onClick: () -> Unit) {
    var f by remember { mutableStateOf(false) }
    val fg = TextMain
    val dim = TextDim
    TvCard(onClick = onClick, modifier = Modifier.fillMaxWidth().onFocusChanged2 { f = it }) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            m.video?.let { v ->
                val thumb = remember(v.fileId) {
                    v.mini?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
                }
                Box(Modifier.size(width = 160.dp, height = 90.dp).background(Navy, RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center) {
                    thumb?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                    Text("▶", color = Yellow, fontSize = 36.sp)
                }
                Spacer(Modifier.width(16.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    m.text.ifBlank { m.video?.title ?: "" },
                    color = fg, fontSize = 20.sp, maxLines = 3, overflow = TextOverflow.Ellipsis,
                )
                val meta = listOfNotNull(
                    fmtDate(m.date),
                    m.video?.let { fmtDur(it.duration) }?.takeIf { it.isNotEmpty() },
                    m.video?.let { fmtSize(it.sizeBytes) }?.takeIf { it.isNotEmpty() },
                ).joinToString("  ·  ")
                Text(meta, color = dim, fontSize = 15.sp)
            }
        }
    }
}

// ---------- Player ----------

@Composable
fun PlayerScreen(v: VideoRef, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var file by remember { mutableStateOf<File?>(null) }
    BackHandler(onBack = onBack)

    LaunchedEffect(v.fileId) {
        launch { Tg.files.collect { if (it.id == v.fileId) file = it } }
        Tg.download(v.fileId)?.let { file = it }
    }
    DisposableEffect(v.fileId) {
        onDispose { if (file?.local?.isDownloadingCompleted != true) Tg.cancelDownload(v.fileId) }
    }

    val f = file
    if (f != null && f.local.isDownloadingCompleted) {
        LaunchedEffect(f.local.path) {
            PlayQueue.play(ctx, listOf(PlayItem(android.net.Uri.fromFile(java.io.File(f.local.path)).toString(), v.title)), 0)
            onBack()
        }
    } else {
        val total = f?.let { if (it.size > 0) it.size else it.expectedSize } ?: 0L
        val done = f?.local?.downloadedSize ?: 0L
        val pct = if (total > 0) (done * 100 / total).toInt() else 0
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("מוריד את הסרטון… $pct%", color = Yellow, fontSize = 32.sp)
            Spacer(Modifier.height(16.dp))
            Box(Modifier.width(600.dp).height(14.dp).background(NavyCard, RoundedCornerShape(7.dp))) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(pct / 100f).background(Gold, RoundedCornerShape(7.dp)))
            }
            Spacer(Modifier.height(12.dp))
            Text("${fmtSize(done)} / ${fmtSize(total)}", color = TextDim, fontSize = 18.sp)
            Text("חזור כדי לבטל", color = TextDim, fontSize = 16.sp, modifier = Modifier.padding(top = 24.dp))
        }
    }
}
