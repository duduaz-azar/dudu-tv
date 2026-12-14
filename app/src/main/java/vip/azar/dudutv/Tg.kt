package vip.azar.dudutv

import android.content.Context
import android.os.Build
import android.util.Log
import dev.g000sha256.tdl.TdlClient
import dev.g000sha256.tdl.TdlResult
import dev.g000sha256.tdl.dto.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class ChatItem(val id: Long, val title: String)

/** Single TDLib client for the whole app. */
object Tg {
    private const val TAG = "Tg"
    val client: TdlClient = TdlClient.create()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _auth = MutableStateFlow<AuthorizationState?>(null)
    val auth: StateFlow<AuthorizationState?> = _auth

    private val _files = MutableSharedFlow<File>(extraBufferCapacity = 256)
    val files: SharedFlow<File> = _files

    val lastError = MutableStateFlow<String?>(null)

    /** Telegram chat folders: id -> name. Filled from UpdateChatFolders. */
    val folders = MutableStateFlow<Map<Int, String>>(emptyMap())

    /** Only chats inside this Telegram folder are shown. */
    const val FOLDER_NAME = "טלגרם לייב"

    private var started = false
    private lateinit var appCtx: Context
    val needsKeys = MutableStateFlow(false)

    /** Called after the user saved API keys (on the TV or from the phone page). */
    fun keysChanged() {
        if (!started) return
        needsKeys.value = Store.tgKeys.value == null
        lastError.value = null
        scope.launch { auth.value?.let { onAuth(appCtx, it) } }
    }

    fun <T> TdlResult<T>.ok(): T? = when (this) {
        is TdlResult.Success -> result
        is TdlResult.Failure -> {
            Log.w(TAG, "TDLib error $code: $message")
            lastError.value = "$code: $message"
            null
        }
    }

    fun start(ctx: Context) {
        if (started) return
        started = true
        val app = ctx.applicationContext
        appCtx = app
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            client.authorizationStateUpdates.collect { u ->
                _auth.value = u.authorizationState
                onAuth(app, u.authorizationState)
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            client.allUpdates.collect { u ->
                when (u) {
                    is UpdateFile -> _files.tryEmit(u.file)
                    is UpdateChatFolders -> folders.value =
                        u.chatFolders.filterNotNull().associate { it.id to it.name.text.text.trim() }
                    else -> Unit
                }
            }
        }
        scope.launch { client.getAuthorizationState().ok()?.let { _auth.value = it } }
    }

    private suspend fun onAuth(ctx: Context, state: AuthorizationState) {
        when (state) {
            is AuthorizationStateWaitTdlibParameters -> {
                val (apiId, apiHash) = Store.tgKeys.value ?: run { needsKeys.value = true; return }
                val dir = ctx.filesDir.absolutePath
                client.setTdlibParameters(
                    useTestDc = false,
                    databaseDirectory = "$dir/tdlib",
                    filesDirectory = "$dir/tdfiles",
                    databaseEncryptionKey = ByteArray(0),
                    useFileDatabase = true,
                    useChatInfoDatabase = true,
                    useMessageDatabase = true,
                    useSecretChats = false,
                    apiId = apiId,
                    apiHash = apiHash,
                    systemLanguageCode = "he",
                    deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
                    systemVersion = "Android ${Build.VERSION.RELEASE}",
                    applicationVersion = BuildConfig.VERSION_NAME,
                ).ok()
            }
            // On a TV, log in by scanning a QR code with the phone instead of typing a number.
            // On a phone the QR can't be scanned by the same phone: the UI asks for the number instead.
            is AuthorizationStateWaitPhoneNumber -> {
                if (Device.isTv && client.requestQrCodeAuthentication(otherUserIds = LongArray(0)).ok() == null &&
                    lastError.value?.contains("API_ID") == true
                ) {
                    Store.clearTgKeys() // wrong keys: ask again after restart
                }
            }
            is AuthorizationStateReady -> if (!trimmed) {
                trimmed = true
                // Once per start: keep downloaded Telegram files under 500 MB and drop any unused for 2 days.
                scope.launch { trimFiles(maxBytes = 500L shl 20, ttlSec = 2 * 24 * 3600, immunitySec = 3600) }
            }
            else -> Unit
        }
    }

    private var trimmed = false

    /** Size of TDLib's downloaded files in bytes, or null while TDLib isn't running. */
    suspend fun filesSize(): Long? = client.getStorageStatisticsFast().ok()?.filesSize

    /**
     * Deletes downloaded files (videos, photos, thumbnails) until at most [maxBytes] are left,
     * plus any not opened for [ttlSec]. Files used in the last [immunitySec] are kept. 0/0/0 deletes everything.
     */
    suspend fun trimFiles(maxBytes: Long, ttlSec: Int, immunitySec: Int) = client.optimizeStorage(
        size = maxBytes,
        ttl = ttlSec,
        count = if (maxBytes == 0L) 0 else 100_000,
        immunityDelay = immunitySec,
        fileTypes = emptyArray(),
        chatIds = LongArray(0),
        excludeChatIds = LongArray(0),
        returnDeletedFileStatistics = false,
        chatLimit = 0,
    ).ok()

    /** Starts TDLib (if keys are set) and waits until it is logged in. */
    suspend fun ready(ctx: Context): Boolean {
        if (Store.tgKeys.value == null) return false
        start(ctx)
        return withTimeoutOrNull(15_000) { auth.first { it is AuthorizationStateReady } } != null
    }

    fun sendPhone(number: String) = scope.launch {
        lastError.value = null
        client.setAuthenticationPhoneNumber(phoneNumber = number, settings = null).ok()
    }

    fun sendCode(code: String) = scope.launch {
        lastError.value = null
        client.checkAuthenticationCode(code = code).ok()
    }

    fun sendPassword(password: String) = scope.launch {
        client.checkAuthenticationPassword(password = password).ok()
    }

    fun logOut() { if (started) scope.launch { client.logOut().ok() } }

    /** Returns (chats, folderFound). Waits briefly for the folder list to arrive after login. */
    suspend fun chats(limit: Int = 300): Pair<List<ChatItem>, Boolean> {
        val all = withTimeoutOrNull(8000) { folders.first { it.isNotEmpty() } } ?: folders.value
        val folderId = all.entries.firstOrNull { it.value == FOLDER_NAME }?.key
        val list: ChatList = if (folderId != null) ChatListFolder(chatFolderId = folderId) else ChatListMain()
        client.loadChats(chatList = list, limit = limit) // 404 once everything is loaded; fine
        val ids = client.getChats(chatList = list, limit = limit).ok()?.chatIds ?: return emptyList<ChatItem>() to (folderId != null)
        val out = ArrayList<ChatItem>()
        for (id in ids) {
            val chat = client.getChat(chatId = id).ok() ?: continue
            out += ChatItem(chat.id, chat.title)
        }
        return out to (folderId != null)
    }

    /** Newest first. Pass fromMessageId = id of the oldest loaded message to page back. */
    suspend fun history(chatId: Long, fromMessageId: Long = 0, want: Int = 50): List<Message> {
        val out = ArrayList<Message>()
        var from = fromMessageId
        repeat(6) {
            val r = client.getChatHistory(
                chatId = chatId,
                fromMessageId = from,
                offset = 0,
                limit = want - out.size,
                onlyLocal = false,
            ).ok() ?: return out
            val msgs = r.messages.filterNotNull().filter { m -> m.id != from }
            if (msgs.isEmpty()) return out
            out += msgs
            from = msgs.last().id
            if (out.size >= want) return out
        }
        return out
    }

    suspend fun download(fileId: Int): File? =
        client.downloadFile(fileId = fileId, priority = 32, offset = 0, limit = 0, synchronous = false).ok()

    /** The video of a message, looked up again (for "continue watching"). Starts TDLib if needed. */
    suspend fun videoOf(ctx: Context, chatId: Long, msgId: Long): VideoRef? {
        start(ctx)
        kotlinx.coroutines.withTimeoutOrNull(15_000) { auth.first { it is AuthorizationStateReady } } ?: return null
        return client.getMessage(chatId = chatId, messageId = msgId).ok()?.toUi()?.video
    }

    // ---- streaming: read a file while TDLib is still downloading it
    suspend fun downloadFrom(fileId: Int, offset: Long) {
        client.downloadFile(fileId = fileId, priority = 32, offset = offset, limit = 0, synchronous = false).ok()
    }

    suspend fun prefix(fileId: Int, offset: Long): Long =
        client.getFileDownloadedPrefixSize(fileId = fileId, offset = offset).ok()?.size ?: 0L

    /** Path of the (partly) downloaded file on disk, once TDLib has created it. */
    suspend fun localPath(fileId: Int): String? = client.getFile(fileId = fileId).ok()?.local?.path?.ifBlank { null }

    suspend fun readPart(fileId: Int, offset: Long, count: Long): ByteArray? =
        client.readFilePart(fileId = fileId, offset = offset, count = count).ok()?.data

    /** Frees the space of a big video after watching (it streams again next time). */
    fun deleteFile(fileId: Int) = scope.launch {
        client.cancelDownloadFile(fileId = fileId, onlyIfPending = false)
        client.deleteFile(fileId = fileId)
    }

    fun cancelDownload(fileId: Int) = scope.launch {
        client.cancelDownloadFile(fileId = fileId, onlyIfPending = false)
    }
}
