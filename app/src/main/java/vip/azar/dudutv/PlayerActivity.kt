package vip.azar.dudutv

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ListView
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.launch
import java.io.File

/** What to play. VOD items carry a progress key so playback resumes and shows in "continue watching". */
data class PlayItem(
    val url: String,
    val title: String,
    val headers: Map<String, String> = emptyMap(),
    val altUrl: String? = null,
    val live: Boolean = false,
    val progressKey: String? = null,
    val vod: VodItem? = null,
    val epId: Int? = null,
    val subs: Subs.Query? = null,
    val liveKey: String? = null,
    val tg: org.json.JSONObject? = null,
    /** Xtream short-EPG address for live channels ("what's on now / next"). */
    val epg: String? = null,
)

object PlayQueue {
    var items: List<PlayItem> = emptyList()
    var index = 0

    fun play(ctx: Context, items: List<PlayItem>, index: Int, fromStart: Boolean = false) {
        if (items.isEmpty()) return
        this.items = items; this.index = index.coerceIn(0, items.size - 1)
        ctx.startActivity(Intent(ctx, PlayerActivity::class.java).putExtra("fromStart", fromStart))
    }
}

/** Folder or title names that mean the translation is burned into the video. */
private val HARDSUB = Regex("מתורגמ|תרגום מובנה|תרגום צרוב|כתוביות מובנות|hard ?sub|heb[ ._-]?subs?\\b|hebsub", RegexOption.IGNORE_CASE)

/** Plain View-based player so the remote's D-pad always reaches the controller. */
class PlayerActivity : ComponentActivity() {
    private lateinit var player: ExoPlayer
    private lateinit var view: PlayerView
    private lateinit var osd: TextView
    private lateinit var info: TextView
    private lateinit var tools: android.widget.LinearLayout
    private var chanBtn: TextView? = null
    private var liveUi = false
    private var epgText: String? = null
    private var floating = false
    private lateinit var panel: ListView
    private lateinit var tgStatus: TextView
    private var tgJob: kotlinx.coroutines.Job? = null
    private lateinit var http: OkHttpDataSource.Factory
    private val handler = Handler(Looper.getMainLooper())
    private var triedAlt = false
    private var subsChecked = false
    private var audioChecked = false
    private val item get() = PlayQueue.items[PlayQueue.index]

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (PlayQueue.items.isEmpty()) return finish()
        FloatService.stop(this) // a new video replaces the floating one
        requestedOrientation = if (Device.isTv) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        http = OkHttpDataSource.Factory(Net.iptv)
        player = ExoPlayer.Builder(this)
            // If the phone's hardware decoder can't open a stream, try the next one (e.g. a software decoder) instead of a black picture.
            .setRenderersFactory(androidx.media3.exoplayer.DefaultRenderersFactory(this).setEnableDecoderFallback(true))
            .setMediaSourceFactory(DefaultMediaSourceFactory(TgAwareFactory(DefaultDataSource.Factory(this, http)), embedded))
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setPreferredTextLanguages("he", "iw", "heb", "en")
            .setPreferredAudioLanguages("en")
            .build()
        view = PlayerView(this).apply {
            this.player = QueuePlayer(this@PlayerActivity.player)
            useController = true
            controllerShowTimeoutMs = 4000
            setShowSubtitleButton(true)
            setShowFastForwardButton(true)
            setShowRewindButton(true)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        osd = TextView(this).apply {
            setTextColor(Color.parseColor("#F2C94C"))
            setBackgroundColor(Color.parseColor("#CC07142A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setPadding(40, 20, 40, 20)
            textDirection = TextView.TEXT_DIRECTION_ANY_RTL
        }
        info = TextView(this).apply {
            setTextColor(Color.parseColor("#EEF2F8"))
            setBackgroundColor(Color.parseColor("#D907142A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setLineSpacing(0f, 1.15f)
            setPadding(44, 22, 44, 22)
            textDirection = TextView.TEXT_DIRECTION_ANY_RTL
            visibility = View.GONE
        }
        val root = FrameLayout(this)
        // Black everywhere around the picture (the theme's default background is grey).
        root.setBackgroundColor(Color.BLACK)
        view.setBackgroundColor(Color.BLACK)
        view.setShutterBackgroundColor(Color.BLACK)
        view.resizeMode = RESIZE_MODES[resizeIdx()]
        view.subtitleView?.let { SubStyle.apply(it) }
        root.addView(view)
        // Downloaded subtitles are drawn here, at the same place as the player's own, so loading or shifting them never stops the video.
        dlView = androidx.media3.ui.SubtitleView(this).also { SubStyle.apply(it) }
        (view.findViewById<FrameLayout>(androidx.media3.ui.R.id.exo_content_frame) ?: root)
            .addView(dlView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        // Phone buttons over the video (shown with the controls): channel list, picture fit, floating window.
        fun toolBtn(label: String, onClick: () -> Unit) = TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#F2C94C"))
            setBackgroundColor(Color.parseColor("#D907142A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setPadding(32, 18, 32, 18)
            setOnClickListener { onClick(); bumpLiveUi() }
        }
        tools = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            visibility = View.GONE
            chanBtn = toolBtn("☰ ערוצים") { showPanel() }
            addView(chanBtn)
            addView(toolBtn("Aa כתוביות") { showSubPanel() }, android.widget.LinearLayout.LayoutParams(-2, -2).apply { marginStart = 12 })
            addView(toolBtn("⛶ התאמת תמונה") { cycleResize() }, android.widget.LinearLayout.LayoutParams(-2, -2).apply { marginStart = 12 })
            addView(toolBtn("⧉ חלון צף") { goFloat() }, android.widget.LinearLayout.LayoutParams(-2, -2).apply { marginStart = 12 })
        }
        root.addView(tools, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply { setMargins(48, 40, 48, 0) })
        root.addView(info, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply { setMargins(48, 40, 48, 0) })
        root.addView(osd, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply { setMargins(48, 40, 48, 0) })
        panel = ListView(this).apply {
            setBackgroundColor(Color.parseColor("#E0050E1F"))
            divider = null
            selector = ColorDrawable(Color.parseColor("#80D4A537"))
            isFocusable = true
            visibility = View.GONE
            adapter = object : BaseAdapter() {
                override fun getCount() = PlayQueue.items.size
                override fun getItem(position: Int) = PlayQueue.items[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                    val tv = (convertView as? TextView) ?: TextView(this@PlayerActivity).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
                        setPadding(36, 22, 36, 22)
                        maxLines = 2
                        textDirection = TextView.TEXT_DIRECTION_ANY_RTL
                        gravity = Gravity.START
                    }
                    val np = nowPlaying[PlayQueue.items[position].url]
                    tv.text = "${position + 1}   ${PlayQueue.items[position].title}" + (if (!np.isNullOrBlank()) "\n      " + np else "")
                    tv.setTextColor(Color.parseColor(if (position == PlayQueue.index) "#F2C94C" else "#EEF2F8"))
                    return tv
                }
            }
            setOnItemClickListener { _, _, pos, _ -> PlayQueue.index = pos; load(); hidePanel() }
        }
        tgStatus = TextView(this).apply {
            setTextColor(Color.parseColor("#EEF2F8"))
            setBackgroundColor(Color.parseColor("#D9050E1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setPadding(48, 28, 48, 28)
            gravity = Gravity.CENTER
            textDirection = TextView.TEXT_DIRECTION_ANY_RTL
            visibility = View.GONE
        }
        root.addView(tgStatus, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(panel, FrameLayout.LayoutParams((460 * resources.displayMetrics.density).toInt(), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END))
        setContentView(root)
        if (item.live) view.useController = false
        skipBtn = TextView(this).apply {
            setTextColor(Color.parseColor("#07142A"))
            background = android.graphics.drawable.GradientDrawable().apply { setColor(Color.parseColor("#F2F4F8")); cornerRadius = 10f }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(44, 22, 44, 22)
            textDirection = TextView.TEXT_DIRECTION_ANY_RTL
            visibility = View.GONE
            setOnClickListener { skipAction() }
        }
        root.addView(skipBtn, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply { setMargins(60, 0, 60, 150) })
        handler.post(segTicker)
        // The controller's CC button opens our subtitle panel (language, font, size, background, sync).
        view.setShowSubtitleButton(true)
        view.findViewById<View>(androidx.media3.ui.R.id.exo_subtitle)?.let { cc ->
            cc.setOnClickListener { showSubPanel() }
            // Media3 greys it out whenever the video has no subtitle track inside, but downloaded subtitles need it too.
            view.viewTreeObserver.addOnPreDrawListener {
                if (!cc.isEnabled) { cc.isEnabled = true; cc.alpha = 1f }
                true
            }
        }
        // ◀ / ▶ on the progress bar: 2 minutes a press (the default is 1/20 of the film).
        view.findViewById<androidx.media3.ui.DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)?.setKeyTimeIncrement(120_000)
        // ⏪ / ⏩ on screen: x2 → x4 → x8 → x16 → x32 (each press faster; the other one slows down / reverses).
        view.findViewById<View>(androidx.media3.ui.R.id.exo_ffwd)?.setOnClickListener { if (!item.live) stepScrub(1) }
        view.findViewById<View>(androidx.media3.ui.R.id.exo_rew)?.setOnClickListener { if (!item.live) stepScrub(-1) }
        osd.setOnClickListener { if (scrub != 0) endScrub(play = true) }
        subPanel = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F007142A"))
            setPadding(24, 24, 24, 24)
            visibility = View.GONE
        }
        root.addView(subPanel, FrameLayout.LayoutParams((440 * resources.displayMetrics.density).toInt(), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.END).apply { marginEnd = 40 })
        // Phones: right half up/down = volume, left half = brightness. Live: a tap shows the buttons + programme info.
        view.setOnTouchListener { _, ev -> if (Device.isTv) false else onTouch(ev) }
        view.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v -> updateInfo(v == View.VISIBLE); if (v == View.VISIBLE) focusPlay() })

        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                // ▶ pressed on screen (phone) while fast-forwarding: play from where the scan got to.
                if (isPlaying && scrub != 0) endScrub(play = false)
                if (scrub != 0) return
                if (isPlaying) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); saveProgress() }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state != Player.STATE_ENDED || item.live) return
                saveProgress(done = true)
                if (hasNextEp()) nextEp() else finish()
            }

            override fun onPlayerError(error: PlaybackException) {
                val alt = item.altUrl
                if (!triedAlt && alt != null) { triedAlt = true; load(urlOverride = alt); return }
                showOsd("שגיאה בניגון: ${error.errorCodeName}")
            }

            override fun onTracksChanged(tracks: Tracks) {
                checkAudio(tracks)
                checkVideo(tracks)
                if (subsChecked || item.live || tracks.isEmpty) return
                subsChecked = true
                chooseSubs() // what's inside the video comes first
                if (item.subs == null) return
                // Subtitles turned off for this title, or translated into the picture ("מתורגם"): don't add
                // downloaded ones on top. They're fetched later if the viewer turns subtitles on.
                if (ccMode == 2 || hardSubbed()) { subsSkipped = true; return }
                fetchMissingSubs()
            }
        })
        session = runCatching { androidx.media3.session.MediaSession.Builder(this, player).build() }.getOrNull()
        player.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) { updatePip() }
        })
        updatePip()
        load(fromStart = intent.getBooleanExtra("fromStart", false))
        handler.post(saver)
        handler.post(syncTicker)
        view.requestFocus()
        focusPlay()
    }

    private val saver = object : Runnable {
        override fun run() { if (player.isPlaying) saveProgress(); handler.postDelayed(this, 10_000) }
    }

    private fun mediaItem(url: String): MediaItem {
        val b = MediaItem.Builder().setUri(Uri.parse(url))
        if (url.contains(".m3u8")) b.setMimeType(MimeTypes.APPLICATION_M3U8)
        return b.build()
    }

    private fun load(fromStart: Boolean = false, urlOverride: String? = null) {
        val it = item
        if (urlOverride == null) { epgText = null; videoWarned = false; resetSegments() }
        if (urlOverride == null) triedAlt = false
        subJob?.cancel()
        embedded.reset()
        subFiles = emptyList(); subVer.clear(); showDownloaded(null); subOffset = 0; autoShift = 0; autoLocked = false; pendShift = null
        subsChecked = false
        subsSkipped = false
        audioChecked = false
        applySubsOff()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, ccMode == 2).build()
        http.setDefaultRequestProperties(it.headers)
        it.liveKey?.let { k -> Store.addRecentLive(k) }
        watchTelegram(it)
        player.setMediaItem(mediaItem(urlOverride ?: it.url))
        val p = it.progressKey?.let { k -> Store.progress(k) }
        if (!fromStart && p != null && p.pos > 30_000 && (p.dur <= 0 || p.pos < p.dur - 60_000)) player.seekTo(p.pos)
        player.prepare()
        player.playWhenReady = true
        val n = if (it.live && PlayQueue.items.size > 1) "${PlayQueue.index + 1}  " else ""
        if (view.isControllerFullyVisible) updateInfo(true) else showOsd(n + it.title)
        if (it.live && it.epg != null) showEpg(it, n)
    }

    /** Live: after the channel name, show what's on now (with time left) and what's next. */
    private fun showEpg(it: PlayItem, n: String) {
        val url = it.epg ?: return
        lifecycleScope.launch {
            val res = runCatching { Xtream.epg(url) }
            res.exceptionOrNull()?.let { e -> android.util.Log.w("DuduEpg", "epg failed: $e") }
            val progs = res.getOrNull().orEmpty()
            if (item !== it) return@launch
            if (progs.isEmpty()) {
                epgText = it.title + "\n" + (if (res.isFailure) "לוח השידורים לא נטען" else "אין לוח שידורים לערוץ הזה")
                if (liveUi) info.text = epgText
                return@launch
            }
            val nowS = System.currentTimeMillis() / 1000
            val cur = progs.firstOrNull { p -> p.start <= nowS && p.end > nowS }
            val next = progs.firstOrNull { p -> p.start >= (cur?.end ?: nowS) }
            nowPlaying[it.url] = cur?.title ?: next?.title.orEmpty()
            val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
            fun t(s: Long) = fmt.format(java.util.Date(s * 1000))
            val lines = buildList {
                add(n + it.title)
                cur?.let { c -> add("עכשיו: " + c.title + "  (" + t(c.start) + "–" + t(c.end) + " · עוד " + ((c.end - nowS) / 60) + " דק׳)") }
                next?.let { x -> add("בהמשך: " + x.title + "  " + t(x.start)) }
            }
            epgText = lines.joinToString("\n")
            if (liveUi) info.text = epgText else showOsd(epgText!!, 7000)
            if (panel.visibility == View.VISIBLE) (panel.adapter as BaseAdapter).notifyDataSetChanged()
        }
    }

    /** Channel url → title of the programme on now (filled as channels are watched; shown in the channel list). */
    private val nowPlaying = HashMap<String, String>()

    private fun hasNextEp() = !item.live && PlayQueue.index < PlayQueue.items.size - 1
    private fun hasPrevEp() = !item.live && PlayQueue.index > 0
    private fun nextEp() { saveProgress(done = player.duration > 0 && player.currentPosition > player.duration - 120_000); PlayQueue.index++; load(fromStart = true) }
    private fun prevEp() { saveProgress(); PlayQueue.index--; load(fromStart = true) }

    /** Title + "episode N of M, K left" while the controls are on screen. */
    /** Sound but no picture: the file's video is in a format this device can't decode. Say which, instead of a silent black screen. */
    private var videoWarned = false
    private fun checkVideo(tracks: Tracks) {
        val groups = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        if (groups.isEmpty() || groups.any { it.isSelected } || videoWarned) return
        videoWarned = true
        val f = groups.first().getTrackFormat(0)
        val desc = listOfNotNull(f.sampleMimeType?.substringAfter('/'), f.codecs, if (f.height > 0) "${f.width}×${f.height}" else null).joinToString(" · ")
        android.util.Log.w("DuduVideo", "no playable video track: $desc")
        showOsd("המכשיר לא יכול לפענח את הווידאו של הקובץ הזה\n$desc", 12000)
    }

    // ---------------------------------------------------------------- Touch (phones)
    private var swipe = 0 // 0 none, 1 volume, 2 brightness
    private var downX = 0f
    private var downY = 0f
    private var startVal = 0f
    private val audio by lazy { getSystemService(android.media.AudioManager::class.java) }

    private fun onTouch(e: android.view.MotionEvent): Boolean {
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; swipe = 0; return item.live }
            android.view.MotionEvent.ACTION_MOVE -> {
                val dx = e.x - downX
                val dy = e.y - downY
                if (swipe == 0 && kotlin.math.abs(dy) > 40 && kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.5f) {
                    swipe = if (downX > view.width / 2f) 1 else 2
                    startVal = if (swipe == 1) currentVolume() else currentBrightness()
                    downY = e.y
                }
                if (swipe != 0) {
                    val v = (startVal - (e.y - downY) / (view.height * 0.7f)).coerceIn(0f, 1f)
                    if (swipe == 1) setVolume(v) else setBrightness(v)
                    return true
                }
                return item.live
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                if (swipe != 0) { swipe = 0; return true }
                if (item.live && e.actionMasked == android.view.MotionEvent.ACTION_UP) { setLiveUi(!liveUi); return true }
                return item.live
            }
        }
        return item.live
    }

    private fun currentVolume(): Float {
        val max = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC).toFloat() / max
    }

    private fun setVolume(f: Float) {
        val max = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, Math.round(f * max), 0)
        showOsd("🔊 עוצמה " + Math.round(f * 100) + "%", 1200)
    }

    private fun currentBrightness(): Float {
        val b = window.attributes.screenBrightness
        if (b >= 0) return b
        return runCatching { android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f }.getOrDefault(0.5f)
    }

    private fun setBrightness(f: Float) {
        window.attributes = window.attributes.apply { screenBrightness = f.coerceAtLeast(0.02f) }
        showOsd("☀ בהירות " + Math.round(f * 100) + "%", 1200)
    }

    // ---------------------------------------------------------------- Picture fit
    private val RESIZE_MODES = intArrayOf(
        androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT,
        androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
        androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL,
    )
    private val RESIZE_NAMES = arrayOf("תמונה מלאה (עם פסים שחורים)", "מילוי המסך (חותך קצוות)", "מתיחה לכל המסך")
    private fun resizeIdx() = getSharedPreferences("player", MODE_PRIVATE).getInt("resize", 0).coerceIn(0, 2)

    private fun cycleResize() {
        val i = (resizeIdx() + 1) % 3
        getSharedPreferences("player", MODE_PRIVATE).edit().putInt("resize", i).apply()
        view.resizeMode = RESIZE_MODES[i]
        showOsd(RESIZE_NAMES[i], 2000)
    }

    // ---------------------------------------------------------------- Live overlay (phones)
    private val hideLiveUi = Runnable { setLiveUi(false) }

    private fun bumpLiveUi() {
        if (!liveUi) return
        handler.removeCallbacks(hideLiveUi); handler.postDelayed(hideLiveUi, 6000)
    }

    private fun setLiveUi(on: Boolean) {
        liveUi = on && !isInPip()
        tools.visibility = if (liveUi) View.VISIBLE else View.GONE
        if (liveUi) {
            info.text = epgText ?: item.title
            info.visibility = View.VISIBLE
            osd.visibility = View.GONE
            bumpLiveUi()
        } else info.visibility = View.GONE
    }

    private fun updateInfo(visible: Boolean) {
        if (!item.live) {
            tools.visibility = if (visible && !Device.isTv && !isInPip()) View.VISIBLE else View.GONE
            chanBtn?.visibility = View.GONE
        }
        if (!visible || item.live) { if (!item.live) info.visibility = View.GONE; return }
        val total = PlayQueue.items.size
        val left = total - PlayQueue.index - 1
        info.text = if (total < 2) item.title else item.title + "\n" +
            "פרק " + (PlayQueue.index + 1) + " מתוך " + total + " · " +
            (if (left == 0) "זה הפרק האחרון" else if (left == 1) "נשאר עוד פרק אחד" else "נשארו עוד $left פרקים")
        info.visibility = View.VISIBLE
        osd.visibility = View.GONE
    }

    /** Lets the controller's ⏭ / ⏮ buttons move between episodes of the queue (ExoPlayer itself only holds one item). */
    private inner class QueuePlayer(p: Player) : ForwardingPlayer(p) {
        override fun isCommandAvailable(command: Int): Boolean = when (command) {
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> hasNextEp()
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> hasPrevEp()
            else -> super.isCommandAvailable(command)
        }
        override fun getAvailableCommands(): Player.Commands {
            val b = super.getAvailableCommands().buildUpon()
            if (hasNextEp()) b.addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            else b.removeAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            if (hasPrevEp()) b.add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            return b.build()
        }
        override fun hasNextMediaItem() = hasNextEp()
        override fun hasPreviousMediaItem() = hasPrevEp()
        override fun seekToNext() { if (hasNextEp()) nextEp() }
        override fun seekToNextMediaItem() { if (hasNextEp()) nextEp() }
        override fun seekToPreviousMediaItem() { if (hasPrevEp()) prevEp() }
        /** ⏮: back to the start of the episode, or to the previous episode if we're in its first few seconds. */
        override fun seekToPrevious() { if (hasPrevEp() && currentPosition < 5_000) prevEp() else seekTo(0) }
    }

    private fun norm(l: String?) = l?.lowercase()?.let {
        when { it.startsWith("iw") || it.startsWith("he") -> "he"; it == "eng" -> "en"; it == "rus" -> "ru"; else -> it.take(2) }
    }

    /**
     * Audio: English by default (ExoPlayer then picks the best-quality English track), unless the
     * title's original language is something else and that language is in the file.
     */
    private fun checkAudio(tracks: Tracks) {
        if (audioChecked || item.live || tracks.isEmpty) return
        val langs = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
            .flatMap { g -> (0 until g.length).mapNotNull { norm(g.getTrackFormat(it).language) } }.toSet()
        if (langs.isEmpty()) return
        audioChecked = true
        if (langs.size < 2) return
        val q = item.subs ?: return
        val key = item.progressKey
        lifecycleScope.launch {
            val orig = runCatching { Subs.originalLanguage(q) }.getOrNull() ?: return@launch
            if (item.progressKey != key || orig == "en" || orig !in langs) return@launch
            val codes = if (orig == "he") arrayOf("he", "iw") else arrayOf(orig)
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setPreferredAudioLanguages(*codes, "en").build()
            showOsd("שמע בשפת המקור")
        }
    }

    private var subsSkipped = false

    private val embedded = EmbeddedSubs()
    private var subJob: kotlinx.coroutines.Job? = null

    private class TextTrack(val group: Tracks.Group, val index: Int, val id: String?, val lang: String?)

    /** Full subtitle tracks inside the video (not "forced" ones, which only translate signs). */
    private fun textTracks(): List<TextTrack> = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { g ->
        (0 until g.length).filter { g.isTrackSupported(it) }.mapNotNull { i ->
            val f = g.getTrackFormat(i)
            val label = f.label.orEmpty().lowercase()
            if (f.selectionFlags and C.SELECTION_FLAG_FORCED != 0 || "forced" in label) return@mapNotNull null
            val lang = when {
                embedded.isHebrew(f.id) -> "he" // by its letters, whatever the tag says
                f.language != null && f.language != C.LANGUAGE_UNDETERMINED -> norm(f.language)
                "heb" in label || "עבר" in label -> "he"
                "eng" in label || "אנגל" in label -> "en"
                else -> null
            }
            TextTrack(g, i, f.id, lang)
        }
    }

    /** Shows the language in [ccMode]: the track inside the video if there is one, else the downloaded file, else the other language. */
    private fun chooseSubs() {
        val b = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
        var file: SubFile? = null
        var off = ccMode == 2
        if (!off) {
            val inside = textTracks()
            for (l in if (ccMode == 0) listOf("he", "en") else listOf("en", "he")) {
                val t = inside.firstOrNull { it.lang == l }
                if (t != null) { b.setOverrideForType(androidx.media3.common.TrackSelectionOverride(t.group.mediaTrackGroup, t.index)); break }
                file = versions(l).let { v -> v.getOrNull(subVer[l] ?: 0) }
                if (file != null) { off = true; break }
            }
        }
        player.trackSelectionParameters = b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, off).build()
        showDownloaded(file)
    }

    /**
     * Uses the subtitles inside the video when they have the chosen language; only otherwise looks on the
     * subtitle sites. Tracks with no language tag get a few seconds to be recognised by their letters.
     */
    private fun fetchMissingSubs() {
        val q = item.subs ?: return
        val it0 = item
        subJob?.cancel()
        subJob = lifecycleScope.launch {
            val want = if (ccMode == 1) "en" else "he"
            var waited = 0
            while (waited < 16 && textTracks().let { t -> t.none { it.lang == want } && t.any { it.lang == null && !embedded.isKnown(it.id) } }) {
                kotlinx.coroutines.delay(500); waited++
            }
            if (item !== it0) return@launch
            val inside = textTracks().mapNotNull { it.lang }.toSet()
            if (want in inside) { chooseSubs(); subsSkipped = true; return@launch }
            val dur = player.duration.takeIf { it > 0 } ?: 0L
            val found = runCatching { Subs.synced(q, "he" !in inside, dur) }.getOrNull() ?: return@launch
            val files = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                (found.he.map { SubFile("he", it) } + (if ("en" in inside) emptyList() else found.en.map { SubFile("en", it) }))
                    .also { l -> l.distinctBy { it.lang }.forEach { it.cues; it.starts } } // the ones shown first are parsed here, off the main thread
            }
            if (files.isEmpty() || item !== it0) return@launch
            subFiles = files
            chooseSubs()
            if (ccMode != 2) showOsd(files.distinctBy { it.lang }.joinToString(" · ") {
                if (it.lang == "he") "כתוביות עברית" + (if (found.heFit != null) " (סונכרנו)" else "") else "English subtitles"
            } + " נטענו")
        }
    }

    /** The provider marks titles whose translation is burned into the picture. */
    private fun hardSubbed(): Boolean {
        val v = item.vod
        val text = listOfNotNull(item.title, v?.name, v?.let { Xtream.catNames["${it.acc}:${it.cat}"] }).joinToString(" ")
        return HARDSUB.containsMatchIn(text)
    }

    /** Remembered per series / movie: subtitles off stays off for the next episodes too. */
    private val subOffKey get() = (item.vod?.key ?: item.progressKey)?.let { "suboff:$it" }

    /** A downloaded subtitle, parsed and ready to draw. */
    private class SubFile(val lang: String, val text: String) {
        val cues by lazy { ArrayList<androidx.media3.extractor.text.CuesWithTiming>().also { list ->
            val bytes = text.toByteArray(Charsets.UTF_8)
            runCatching {
                androidx.media3.extractor.text.subrip.SubripParser().parse(
                    bytes, 0, bytes.size, androidx.media3.extractor.text.SubtitleParser.OutputOptions.allCues(),
                ) { c -> list += c }
            }.onFailure { android.util.Log.w("Subs", "parse: $it") }
        } }
        val starts: LongArray by lazy { SubSync.starts(text).sortedArray() }
    }

    private var subFiles: List<SubFile> = emptyList()
    /** Language → which of its downloaded versions is on (0 = the best match). */
    private val subVer = HashMap<String, Int>()
    private fun versions(lang: String) = subFiles.filter { it.lang == lang }

    /** Another downloaded version of the same language, for when the chosen one doesn't fit this video. */
    private fun changeVersion(step: Int) {
        val lang = dlNow?.lang ?: return
        val n = versions(lang).size
        if (n < 2) return
        subVer[lang] = Math.floorMod((subVer[lang] ?: 0) + step, n)
        subOffset = 0; autoShift = 0; autoLocked = false; pendShift = null
        chooseSubs()
    }
    private lateinit var dlView: androidx.media3.ui.SubtitleView
    private var dlNow: SubFile? = null
    private var dlShown: List<Int> = emptyList()
    /** The viewer's own shift from the panel. */
    private var subOffset = 0L
    /** Found while playing, by comparing with a subtitle track inside the video. */
    private var autoShift = 0L
    private var autoLocked = false
    private var pendShift: Long? = null

    private fun showDownloaded(f: SubFile?) {
        if (f === dlNow) return
        dlNow = f; dlShown = emptyList()
        if (::dlView.isInitialized) dlView.setCues(emptyList())
        handler.removeCallbacks(dlTick)
        if (f != null) handler.post(dlTick)
    }

    private val dlTick = object : Runnable {
        override fun run() {
            val f = dlNow ?: return
            handler.postDelayed(this, 80)
            val t = (player.currentPosition - autoShift - subOffset) * 1000
            val now = ArrayList<Int>(2)
            for (i in f.cues.indices) { val c = f.cues[i]; if (c.startTimeUs <= t && t < c.startTimeUs + c.durationUs) now += i }
            if (now == dlShown) return
            dlShown = now
            dlView.setCues(now.flatMap { f.cues[it].cues })
        }
    }

    /** Every few seconds: recognise an untagged Hebrew track, and keep downloaded lines in step with the video's own subtitles. */
    private val syncTicker = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 3000)
            if (item.live || ccMode == 2) return
            if (ccMode == 0 && subOffset == 0L) {
                val he = textTracks().filter { it.lang == "he" }
                if (he.isNotEmpty() && (dlNow != null || he.none { it.group.isTrackSelected(it.index) })) { chooseSubs(); return }
            }
            val f = dlNow ?: return
            if (autoLocked && subOffset != 0L) return // the viewer corrected it by hand: leave it
            val pos = player.currentPosition
            val r = SubSync.live(f.starts, embedded.starts(maxOf(0, pos - 180_000), pos + 90_000), autoShift)
            val before = pendShift
            pendShift = r
            // Two checks in a row must agree.
            if (r == null || before == null || Math.abs(r - before) > 250) return
            autoLocked = true
            if (r == autoShift && subOffset == 0L) return
            android.util.Log.i("Subs", "live shift $autoShift -> $r")
            autoShift = r; subOffset = 0
        }
    }

    private fun fmtOffset() = (if (subOffset >= 0) "+" else "") + "%.1f".format(subOffset / 1000.0) + " שנ׳"

    private var ccMode = 0 // 0 = Hebrew, 1 = English, 2 = off

    /** A title whose subtitles were turned off starts with them off (only switches off, never back on by itself). */
    private fun applySubsOff() {
        if (ccMode == 2 || subOffKey?.let { Store.flag(it) } != true) return
        ccMode = 2
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
    }

    /** CC key: Hebrew → English → off. */
    private fun cycleSubs() {
        ccMode = (ccMode + 1) % 3
        chooseSubs()
        subOffKey?.let { k -> if (ccMode == 2) Store.setFlag(k) else Store.clearFlag(k) }
        if (ccMode != 2 && subsSkipped && subFiles.isEmpty() && item.subs != null) { subsSkipped = false; fetchMissingSubs() }
        showOsd(when (ccMode) { 0 -> "כתוביות: עברית"; 1 -> "Subtitles: English"; else -> "כתוביות כבויות" })
    }

    private fun saveProgress(done: Boolean = false) {
        val it = item
        val key = it.progressKey ?: return
        val dur = player.duration.takeIf { d -> d > 0 } ?: 0L
        val pos = if (done) dur else player.currentPosition
        if (pos <= 0 && !done) return
        Store.saveProgress(key, pos, dur, it.vod, it.epId, it.title, it.tg)
    }

    private fun showOsd(text: String, ms: Long = 3500) {
        osd.text = text
        osd.visibility = TextView.VISIBLE
        handler.removeCallbacks(hideOsd)
        handler.postDelayed(hideOsd, ms)
    }

    private val hideOsd = Runnable { osd.visibility = TextView.GONE }

    /** While a Telegram video loads: what's happening, how fast, and how much is already here. */
    private fun watchTelegram(p: PlayItem) {
        tgJob?.cancel()
        if (!p.url.startsWith("tg://")) { tgStatus.visibility = View.GONE; return }
        val uri = Uri.parse(p.url)
        val id = uri.pathSegments.lastOrNull()?.toIntOrNull() ?: return
        val size = uri.getQueryParameter("size")?.toLongOrNull() ?: 0L
        tgJob = lifecycleScope.launch {
            var lastBytes = -1L; var lastT = System.currentTimeMillis(); var speed = 0.0; var done = 0L
            val started = System.currentTimeMillis()
            launch { Tg.files.collect { f -> if (f.id == id) done = f.local.downloadedSize } }
            while (true) {
                val now = System.currentTimeMillis()
                if (lastBytes >= 0 && now > lastT) speed = speed * 0.6 + (done - lastBytes) * 1000.0 / (now - lastT) * 0.4
                lastBytes = done; lastT = now
                val st = player.playbackState
                val waiting = st == Player.STATE_BUFFERING || st == Player.STATE_IDLE
                if (waiting) {
                    val mb = done / 1048576.0
                    val sp = speed / 1048576.0
                    val pct = if (size > 0) " (${(done * 100 / size)}%)" else ""
                    val stage = when {
                        done <= 0 && now - started < 4000 -> "מתחבר לטלגרם…"
                        done <= 0 -> "ממתין לטלגרם שיתחיל לשלוח את הקובץ…"
                        player.duration <= 0 -> "קורא את פרטי הסרטון (לפעמים הם בסוף הקובץ)…"
                        else -> "טוען את המשך הסרטון…"
                    }
                    val slow = if (done > 0 && sp < 1.0 && now - started > 8000) "\nטלגרם שולח לאט, הניגון יתחיל כשייאסף מספיק" else ""
                    tgStatus.text = stage + "\nהורדו " + "%.1f".format(mb) + " MB" + pct + " · " + "%.1f".format(sp) + " MB/s" + slow
                    tgStatus.visibility = View.VISIBLE
                } else tgStatus.visibility = View.GONE
                kotlinx.coroutines.delay(700)
            }
        }
    }

    private fun showPanel() {
        (panel.adapter as BaseAdapter).notifyDataSetChanged()
        panel.visibility = View.VISIBLE
        panel.requestFocus()
        panel.setSelection(PlayQueue.index)
        panel.post { panel.setSelection(PlayQueue.index); panel.requestFocus() }
    }

    private fun hidePanel() {
        panel.visibility = View.GONE
        view.requestFocus()
    }

    private fun zap(delta: Int) {
        val n = PlayQueue.items.size
        if (n < 2) return
        PlayQueue.index = (PlayQueue.index + delta + n) % n
        load()
    }

    // ---------------------------------------------------------------- Remote: the focus always comes back to ⏯
    private var lastKeyAt = 0L
    private var quickSeekAt = 0L
    private val SEEK_BUTTONS = setOf(
        androidx.media3.ui.R.id.exo_ffwd_with_amount, androidx.media3.ui.R.id.exo_rew_with_amount,
        androidx.media3.ui.R.id.exo_ffwd, androidx.media3.ui.R.id.exo_rew,
    )

    /**
     * Media3 only focuses ⏯ when the controls were completely hidden; when they are fading, the focus stays on
     * (or falls to) the subtitles button. The buttons fade in, so it's tried again until it holds or a key is pressed.
     */
    private fun focusPlay(after: Long = 0) {
        if (!Device.isTv || item.live) return
        val b = view.findViewById<View>(androidx.media3.ui.R.id.exo_play_pause) ?: return
        val key = lastKeyAt
        for (ms in longArrayOf(0, 150, 350, 700)) handler.postDelayed({
            if (lastKeyAt == key && subPanel.visibility != View.VISIBLE && !b.isFocused) b.requestFocus()
        }, after + ms)
    }

    /** A menu of the controls (speed, audio) was closed. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::subPanel.isInitialized && PlayQueue.items.isNotEmpty()) focusPlay()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) lastKeyAt = event.eventTime
        val shown = view.isControllerFullyVisible
        val focus = currentFocus
        val handled = handleKey(event)
        if (item.live) return handled
        val ok = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER
        // A button of the controls was pressed, or the controls just came up.
        if (event.action == KeyEvent.ACTION_UP && ok && shown && (focus is android.widget.ImageButton || focus is android.widget.Button) &&
            focus.id != androidx.media3.ui.R.id.exo_overflow_show && focus.id != androidx.media3.ui.R.id.exo_overflow_hide
        ) focusPlay(if (focus.id in SEEK_BUTTONS) 5000 else 0) // jumping: stay on the button for the next presses
        else if (event.action == KeyEvent.ACTION_DOWN && !shown) focusPlay()
        return handled
    }

    private fun handleKey(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        if (item.live) return liveKey(event, down)
        if (subPanel.visibility == View.VISIBLE) { if (down) subPanelKey(event.keyCode); return true }
        // "Skip intro" / "Next episode" on screen: OK presses it, Back dismisses it.
        if (skipBtn.visibility == View.VISIBLE && !view.isControllerFullyVisible) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) { if (down) skipAction(); return true }
            if (event.keyCode == KeyEvent.KEYCODE_BACK && skipMode == 2) { if (down) dismissNext(); return true }
        }
        if (scrub != 0) { if (down) scrubKey(event); return true }
        if (down && event.keyCode != KeyEvent.KEYCODE_DPAD_LEFT && event.keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) quickSeekAt = 0
        if (down && event.keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) { stepScrub(1); return true }
        if (down && event.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) { stepScrub(-1); return true }
        // Holding ◀ / ▶ (started while the controls were hidden) starts fast rewind / forward.
        if (down && (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            if (event.repeatCount == 0) {
                // ◀ ◀ ◀ / ▶ ▶ ▶ in a row: 10 more seconds each time, with the focus staying on ⏯.
                val again = view.isControllerFullyVisible && event.eventTime - quickSeekAt < 1500
                holdFromHidden = !view.isControllerFullyVisible || again
                if (again) {
                    quickSeekAt = event.eventTime
                    if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) player.seekForward() else player.seekBack()
                    view.showController()
                    return true
                }
            }
            else {
                if (holdFromHidden && event.repeatCount == 2) stepScrub(if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1)
                if (holdFromHidden) return true
            }
        }
        // CC / Menu / Info: the subtitle panel.
        if (down && (event.keyCode == KeyEvent.KEYCODE_CAPTIONS || event.keyCode == KeyEvent.KEYCODE_MENU || event.keyCode == KeyEvent.KEYCODE_INFO)) {
            showSubPanel(); return true
        }
        if (down && (event.keyCode == KeyEvent.KEYCODE_CHANNEL_UP || event.keyCode == KeyEvent.KEYCODE_MEDIA_NEXT)) {
            if (item.live) zap(1) else if (hasNextEp()) nextEp()
            return true
        }
        if (down && (event.keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN || event.keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS)) {
            if (item.live) zap(-1) else if (hasPrevEp()) prevEp()
            return true
        }
        if (down && !view.isControllerFullyVisible) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> { if (item.live) zap(-1) else showControlsOnPause(); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { if (item.live) zap(1) else showControlsOnPause(); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { player.seekBack(); quickSeekAt = event.eventTime; view.showController(); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { player.seekForward(); quickSeekAt = event.eventTime; view.showController(); return true }
                // OK while watching: pause, and the controls open with the focus on ⏯ (not on the settings gear).
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { player.pause(); showControlsOnPause(); return true }
            }
        }
        if (down && event.keyCode == KeyEvent.KEYCODE_BACK && view.isControllerFullyVisible) {
            view.hideController(); return true
        }
        return view.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)
    }

    // ---------------------------------------------------------------- Skip intro / next episode (Netflix style)
    private lateinit var skipBtn: TextView
    private var seg: Segments.Info? = null
    private var segAsked = false
    private var skipMode = 0 // 0 none, 1 skip intro, 2 next episode countdown
    private var nextDismissed = false
    private var countdownFrom = 0L
    private val NEXT_SECONDS = 5

    private fun resetSegments() {
        seg = null; segAsked = false; skipMode = 0; nextDismissed = false
        if (::skipBtn.isInitialized) skipBtn.visibility = View.GONE
    }

    /** Where the credits start: TheIntroDB, else the end of the last subtitle line, else 40 s before the end. */
    private fun creditsStart(dur: Long): Long {
        seg?.credits?.let { return it.start }
        (dlNow ?: subFiles.firstOrNull())?.text?.let { Segments.lastCueEnd(it) }?.let { e ->
            val t = e + autoShift + subOffset + 3000
            if (t > dur - 8 * 60_000 && t < dur - 5000) return t
        }
        return dur - 40_000
    }

    private val segTicker = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 500)
            if (item.live || !::player.isInitialized) return
            val dur = player.duration
            val pos = player.currentPosition
            if (dur <= 0) return
            val q = item.subs
            if (!segAsked && q != null && q.season > 0) {
                segAsked = true
                val it = item
                lifecycleScope.launch { val r = Segments.lookup(q, dur); if (item === it) seg = r }
            }
            val intro = seg?.intro
            val inIntro = intro != null && pos >= intro.start && pos < (intro.end ?: 0L) - 1500
            val inCredits = hasNextEp() && !nextDismissed && pos >= creditsStart(dur)
            when {
                inCredits -> {
                    if (skipMode != 2) { skipMode = 2; countdownFrom = System.currentTimeMillis() }
                    val left = NEXT_SECONDS - ((System.currentTimeMillis() - countdownFrom) / 1000).toInt()
                    if (left <= 0) { skipMode = 0; skipBtn.visibility = View.GONE; nextEp(); return }
                    val n = PlayQueue.items[PlayQueue.index + 1].title.substringAfter(" · ", "")
                    skipBtn.text = "▶  הפרק הבא בעוד $left" + (if (n.isNotEmpty()) "\n$n" else "")
                    skipBtn.visibility = View.VISIBLE
                }
                inIntro -> {
                    skipMode = 1
                    skipBtn.text = "⏭  דלג על הפתיח"
                    skipBtn.visibility = View.VISIBLE
                }
                else -> { if (skipMode != 0) { skipMode = 0; skipBtn.visibility = View.GONE } }
            }
            if (skipBtn.visibility == View.VISIBLE && (isInPip() || subPanel.visibility == View.VISIBLE)) skipBtn.visibility = View.GONE
        }
    }

    private fun skipAction() {
        when (skipMode) {
            1 -> seg?.intro?.end?.let { player.seekTo(it); showOsd("דילגתי על הפתיח", 1500) }
            2 -> { skipMode = 0; nextEp() }
        }
        skipBtn.visibility = View.GONE
    }

    /** Back during the countdown: stay and watch the credits. */
    private fun dismissNext() { nextDismissed = true; skipMode = 0; skipBtn.visibility = View.GONE }

    // ---------------------------------------------------------------- Fast forward / rewind x2…x32
    private val SCRUB_SPEEDS = intArrayOf(2, 4, 8, 16, 32)
    /** Signed step: +1 = x2 forward … +5 = x32 forward, -1 = x2 back …; 0 = normal playback. */
    private var scrubLevel = 0
    private val scrub get() = if (scrubLevel == 0) 0 else Integer.signum(scrubLevel) * SCRUB_SPEEDS[Math.abs(scrubLevel) - 1]
    private var scrubPos = 0L
    private var scrubFrom = 0L
    private var scrubLast = 0L
    private var scrubWasPlaying = false
    private var holdFromHidden = false

    /**
     * Moves the position at [scrub] times real time with key-frame seeks while paused. IPTV servers can't
     * really play at x8, so the picture jumps from frame to frame, like a DVD player's fast forward.
     */
    private val scrubTick = object : Runnable {
        override fun run() {
            if (scrubLevel == 0) return
            val now = android.os.SystemClock.uptimeMillis()
            val dur = player.duration.takeIf { it > 0 }
            val max = if (dur != null) dur - 3_000 else Long.MAX_VALUE
            scrubPos = (scrubPos + (now - scrubLast) * scrub).coerceIn(0, max.coerceAtLeast(0))
            scrubLast = now
            player.seekTo(scrubPos)
            showScrubOsd()
            if (scrubPos == 0L && scrub < 0 || scrubPos == max && scrub > 0) { endScrub(play = true); return }
            handler.postDelayed(this, 450)
        }
    }

    private fun stepScrub(dir: Int) {
        if (item.live || !player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) return
        if (scrubLevel == 0) {
            scrubWasPlaying = player.playWhenReady
            scrubFrom = player.currentPosition
            scrubPos = scrubFrom
            scrubLast = android.os.SystemClock.uptimeMillis()
            scrubLevel = dir
            player.setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC)
            player.pause()
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            view.hideController()
            handler.removeCallbacks(scrubTick); handler.postDelayed(scrubTick, 300)
        } else {
            scrubLevel = (scrubLevel + dir).coerceIn(-SCRUB_SPEEDS.size, SCRUB_SPEEDS.size)
            if (scrubLevel == 0) scrubLevel = dir // x2 forward ◀ = x2 back, and the other way round
        }
        showScrubOsd()
    }

    /** OK / ▶ plays from the new place; Back ([cancel]) returns to where the scan started. */
    private fun endScrub(play: Boolean, cancel: Boolean = false) {
        if (scrubLevel == 0) return
        scrubLevel = 0
        handler.removeCallbacks(scrubTick)
        player.setSeekParameters(androidx.media3.exoplayer.SeekParameters.DEFAULT)
        player.seekTo(if (cancel) scrubFrom else scrubPos)
        if (play) player.play()
        if (!player.playWhenReady) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showOsd(if (cancel) "חזרה ל־${fmtTime(scrubFrom)}" else "▶ ${fmtTime(scrubPos)}", 1500)
    }

    private fun scrubKey(e: KeyEvent) {
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> if (e.repeatCount == 0) stepScrub(1)
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> if (e.repeatCount == 0) stepScrub(-1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PAUSE -> endScrub(play = true)
            KeyEvent.KEYCODE_BACK -> endScrub(play = scrubWasPlaying, cancel = true)
        }
    }

    private fun showScrubOsd() {
        val s = scrub
        val arrow = if (s > 0) "⏩" else "⏪"
        val dur = player.duration.takeIf { it > 0 }?.let { " / " + fmtTime(it) } ?: ""
        showOsd("$arrow x${Math.abs(s)}   ${fmtTime(scrubPos)}$dur\nOK = נגן · Back = ביטול", 60_000)
    }

    private fun fmtTime(ms: Long): String {
        val t = ms / 1000
        val h = t / 3600; val m = t % 3600 / 60; val sec = t % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    // ---------------------------------------------------------------- Subtitle panel (in the player)
    private lateinit var subPanel: android.widget.LinearLayout
    private var subRow = 0
    private val hideSubPanel = Runnable { closeSubPanel() }
    private val SUB_ROWS = 7

    private fun showSubPanel() {
        view.hideController()
        tools.visibility = View.GONE
        subRow = 0
        subPanel.visibility = View.VISIBLE
        renderSubPanel()
    }

    private fun closeSubPanel() {
        handler.removeCallbacks(hideSubPanel)
        subPanel.visibility = View.GONE
        focusPlay()
    }

    private fun subValue(row: Int): Pair<String, String> = when (row) {
        0 -> "שפה" to when (ccMode) { 0 -> "עברית"; 1 -> "English"; else -> "כבויות" }
        1 -> "גופן" to SubStyle.FONTS[SubStyle.font]
        2 -> "גודל" to "${SubStyle.size}%"
        3 -> "רקע" to SubStyle.BACKS[SubStyle.back]
        4 -> "סנכרון" to (if (dlNow == null) "לא זמין" else fmtOffset())
        5 -> "גרסת כתוביות" to (dlNow?.lang?.let { l -> "${(subVer[l] ?: 0) + 1} מתוך ${versions(l).size}" } ?: "לא זמין")
        else -> "איפוס עיצוב" to ""
    }

    /** One row per setting; the selected row is gold. Remote: ▲▼ choose, ◀▶ change, OK/Back close. Touch: tap = next, long-press = previous. */
    private fun renderSubPanel() {
        subPanel.removeAllViews()
        subPanel.addView(TextView(this).apply {
            text = "כתוביות"
            setTextColor(Color.parseColor("#F2C94C")); setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            textDirection = TextView.TEXT_DIRECTION_ANY_RTL; setPadding(16, 0, 16, 14)
        })
        for (r in 0 until SUB_ROWS) {
            val (label, value) = subValue(r)
            val sel = r == subRow
            subPanel.addView(TextView(this).apply {
                text = if (value.isEmpty()) label else "$label:  ◀ $value ▶"
                if (r == 1) typeface = SubStyle.typeface()
                setTextColor(if (sel) Color.parseColor("#07142A") else Color.parseColor("#EEF2F8"))
                setBackgroundColor(if (sel) Color.parseColor("#F2C94C") else Color.TRANSPARENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                textDirection = TextView.TEXT_DIRECTION_ANY_RTL
                setPadding(20, 14, 20, 14)
                setOnClickListener { subRow = r; changeSub(r, 1) }
                setOnLongClickListener { subRow = r; changeSub(r, -1); true }
            })
        }
        subPanel.addView(TextView(this).apply {
            text = "▲▼ בחירה · ◀▶ שינוי · OK סגירה"
            setTextColor(Color.parseColor("#93A3BD")); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            textDirection = TextView.TEXT_DIRECTION_ANY_RTL; setPadding(16, 14, 16, 0)
        })
        handler.removeCallbacks(hideSubPanel); handler.postDelayed(hideSubPanel, 15_000)
    }

    private fun changeSub(row: Int, step: Int) {
        when (row) {
            0 -> { ccMode = Math.floorMod(ccMode + step - 1, 3); cycleSubs() }
            1 -> SubStyle.nextFont(step)
            2 -> SubStyle.changeSize(SubStyle.size + 10 * step)
            3 -> SubStyle.nextBack(step)
            4 -> if (dlNow != null) subOffset += 500L * step
            5 -> changeVersion(step)
            6 -> SubStyle.reset()
        }
        view.subtitleView?.let { SubStyle.apply(it) }
        SubStyle.apply(dlView)
        renderSubPanel()
    }

    private fun subPanelKey(code: Int) {
        // The panel sits on the right; in Hebrew ◀ is "next", so left = +1 and right = -1 reads naturally.
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> { subRow = Math.floorMod(subRow - 1, SUB_ROWS); renderSubPanel() }
            KeyEvent.KEYCODE_DPAD_DOWN -> { subRow = Math.floorMod(subRow + 1, SUB_ROWS); renderSubPanel() }
            KeyEvent.KEYCODE_DPAD_LEFT -> changeSub(subRow, 1)
            KeyEvent.KEYCODE_DPAD_RIGHT -> changeSub(subRow, -1)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (subRow == 6) changeSub(6, 1) else closeSubPanel()
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_CAPTIONS, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> closeSubPanel()
        }
    }

    private fun showControlsOnPause() {
        view.showController()
        focusPlay()
    }

    /** Live: up/down and CH+/- change channel, OK/left/right open the channel list, back closes it. */
    private fun liveKey(event: KeyEvent, down: Boolean): Boolean {
        if (panel.visibility == View.VISIBLE) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) { if (down) hidePanel(); return true }
            return super.dispatchKeyEvent(event)
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_NEXT -> { if (down) zap(1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { if (down) zap(-1); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MENU -> { if (down) showPanel(); return true }
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------------------------------------------------------------- Floating window (phones)
    private var session: androidx.media3.session.MediaSession? = null
    private val pipAllowed get() = !Device.isTv && android.os.Build.VERSION.SDK_INT >= 26 &&
        packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private fun pipParams(): android.app.PictureInPictureParams {
        val vs = player.videoSize
        val b = android.app.PictureInPictureParams.Builder()
        if (vs.width > 0 && vs.height > 0) {
            val r = (vs.width * vs.pixelWidthHeightRatio / vs.height).coerceIn(0.42f, 2.38f)
            b.setAspectRatio(android.util.Rational((r * 1000).toInt(), 1000))
        } else b.setAspectRatio(android.util.Rational(16, 9))
        // Android 12+: Home / app switch while playing turns the video into a floating window by itself.
        // (When the free floating window is allowed, Home opens that instead; see onUserLeaveHint.)
        if (android.os.Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(!FloatService.canFloat(this)).setSeamlessResizeEnabled(true)
        return b.build()
    }

    private fun updatePip() {
        if (pipAllowed && ::player.isInitialized) runCatching { setPictureInPictureParams(pipParams()) }
    }

    private fun isInPip() = android.os.Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode

    /** Phones: continue in the free floating window (any size, over other apps). Asks for the permission once. */
    private fun goFloat() {
        if (!FloatService.canFloat(this)) {
            showOsd("אשר \"הצגה מעל אפליקציות אחרות\" ל-Dudu TV, חזור ולחץ שוב על חלון צף", 7000)
            FloatService.askPermission(this)
            return
        }
        saveProgress()
        floating = true
        player.pause()
        FloatService.start(this)
        finish()
    }

    override fun onResume() {
        super.onResume()
        updatePip() // the overlay permission may have just been granted
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!Device.isTv && ::player.isInitialized && FloatService.canFloat(this) && player.isPlaying) { goFloat(); return }
        // Android 8–11: enter the floating window when the user leaves while a video plays.
        if (pipAllowed && android.os.Build.VERSION.SDK_INT < 31 && player.isPlaying) runCatching { enterPictureInPictureMode(pipParams()) }
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(inPip, newConfig)
        if (inPip) {
            view.hideController(); view.useController = false
            osd.visibility = View.GONE; info.visibility = View.GONE; panel.visibility = View.GONE; tools.visibility = View.GONE; liveUi = false
        } else view.useController = !item.live
    }

    override fun onStop() {
        super.onStop()
        if (::player.isInitialized) { endScrub(play = false); saveProgress(); player.pause() }
    }

    override fun onDestroy() {
        super.onDestroy()
        session?.release(); session = null
        // Telegram videos are streamed again next time; delete every one after watching so they don't fill the TV's storage.
        if (!floating) PlayQueue.items.filter { it.url.startsWith("tg://") }.forEach { p ->
            Uri.parse(p.url).pathSegments.lastOrNull()?.toIntOrNull()?.let { Tg.deleteFile(it) }
        }
        handler.removeCallbacksAndMessages(null)
        if (::player.isInitialized) player.release()
    }
}
