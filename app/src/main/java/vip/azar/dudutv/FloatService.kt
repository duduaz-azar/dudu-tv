package vip.azar.dudutv

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView

/**
 * Phones: the current video in a free window over other apps. Drag it by the top bar, resize it with the
 * corner handle or by pinching (any size, up to the whole screen), ⤢ goes back to full screen, ✕ closes.
 * Needs "display over other apps"; without it the player falls back to Android's picture-in-picture.
 */
class FloatService : Service() {
    companion object {
        private const val CHANNEL = "float"
        fun canFloat(ctx: Context) = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(ctx)

        fun askPermission(ctx: Context) {
            runCatching {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }

        fun start(ctx: Context) {
            val i = Intent(ctx, FloatService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, FloatService::class.java)) }
    }

    private var player: ExoPlayer? = null
    private var root: View? = null
    private lateinit var wm: WindowManager
    private lateinit var lp: WindowManager.LayoutParams
    private var triedAlt = false
    private val item get() = PlayQueue.items[PlayQueue.index]

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        if (PlayQueue.items.isEmpty() || !canFloat(this)) { stopSelf(); return START_NOT_STICKY }
        if (root == null) show() else load()
        return START_NOT_STICKY
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "חלון צף", NotificationManager.IMPORTANCE_LOW))
        val n = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this))
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("Dudu TV")
            .setContentText(PlayQueue.items.getOrNull(PlayQueue.index)?.title ?: "חלון צף")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(7, n)
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    @SuppressLint("ClickableViewAccessibility")
    private fun show() {
        wm = getSystemService(WindowManager::class.java)
        val dm = resources.displayMetrics
        val w = (minOf(dm.widthPixels, dm.heightPixels) * 0.85f).toInt()
        lp = WindowManager.LayoutParams(
            w, w * 9 / 16 + dp(30),
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START; x = dp(12); y = dp(80) }

        val p = ExoPlayer.Builder(this).build().also { player = it }
        val video = PlayerView(this).apply {
            this.player = p
            useController = true
            controllerShowTimeoutMs = 2500
            setShowNextButton(false); setShowPreviousButton(false)
        }

        fun btn(label: String, onClick: () -> Unit) = TextView(this).apply {
            text = label; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER; setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { onClick() }
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#E607142A"))
            gravity = Gravity.CENTER_VERTICAL
            addView(btn("✕") { close() }, LinearLayout.LayoutParams(dp(44), LinearLayout.LayoutParams.MATCH_PARENT))
            addView(btn("⤢") { expand() }, LinearLayout.LayoutParams(dp(44), LinearLayout.LayoutParams.MATCH_PARENT))
            addView(TextView(this@FloatService).apply {
                text = "⠿  גרור להזזה"; setTextColor(Color.parseColor("#93A3BD")); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        }
        val handle = TextView(this).apply {
            text = "◢"; setTextColor(Color.parseColor("#F2C94C")); setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            gravity = Gravity.BOTTOM or Gravity.END
            setPadding(0, 0, dp(2), 0)
        }

        val scaler = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean { resizeBy(d.scaleFactor); return true }
        })
        val frame = object : FrameLayout(this) {
            // Two fingers anywhere on the window: pinch to resize (one finger still reaches the player's controls).
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                scaler.onTouchEvent(ev)
                return ev.pointerCount > 1
            }
            override fun onTouchEvent(ev: MotionEvent): Boolean { scaler.onTouchEvent(ev); return true }
        }.apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            background = GradientDrawable().apply { setColor(Color.BLACK); setStroke(dp(2), Color.parseColor("#D4A537")); cornerRadius = dp(10).toFloat() }
            clipToOutline = true
            setPadding(dp(2), dp(2), dp(2), dp(2))
            addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(30), Gravity.TOP))
            addView(video, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT).apply { topMargin = dp(30) })
            addView(handle, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.BOTTOM or Gravity.END))
        }

        // Drag by the bar.
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0
        bar.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y; true }
                MotionEvent.ACTION_MOVE -> { lp.x = ox + (e.rawX - sx).toInt(); lp.y = oy + (e.rawY - sy).toInt(); wm.updateViewLayout(frame, lp); true }
                else -> false
            }
        }
        // Resize from the corner (free size: wide and short, or half the screen, or full).
        var sw = 0; var sh = 0
        handle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; sw = lp.width; sh = lp.height; true }
                MotionEvent.ACTION_MOVE -> { setSize(sw + (e.rawX - sx).toInt(), sh + (e.rawY - sy).toInt()); true }
                else -> false
            }
        }

        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED && !item.live) {
                    saveProgress(done = true)
                    if (PlayQueue.index < PlayQueue.items.size - 1) { PlayQueue.index++; load(fromStart = true) }
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                val alt = item.altUrl
                if (!triedAlt && alt != null) { triedAlt = true; load(urlOverride = alt) }
            }
        })
        root = frame
        wm.addView(frame, lp)
        load()
        handler.post(saver)
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val saver = object : Runnable {
        override fun run() { if (player?.isPlaying == true) saveProgress(); handler.postDelayed(this, 10_000) }
    }

    private fun setSize(w: Int, h: Int) {
        val dm = resources.displayMetrics
        lp.width = w.coerceIn(dp(160), dm.widthPixels)
        lp.height = h.coerceIn(dp(120), dm.heightPixels)
        root?.let { wm.updateViewLayout(it, lp) }
    }

    private fun resizeBy(f: Float) = setSize((lp.width * f).toInt(), (lp.height * f).toInt())

    private fun load(fromStart: Boolean = false, urlOverride: String? = null) {
        val p = player ?: return
        val it = item
        if (urlOverride == null) triedAlt = false
        val http = OkHttpDataSource.Factory(Net.iptv).apply { setDefaultRequestProperties(it.headers) }
        p.setMediaSource(
            DefaultMediaSourceFactory(TgAwareFactory(DefaultDataSource.Factory(this, http))).createMediaSource(
                MediaItem.Builder().setUri(Uri.parse(urlOverride ?: it.url)).apply {
                    if ((urlOverride ?: it.url).contains(".m3u8")) setMimeType(MimeTypes.APPLICATION_M3U8)
                }.build(),
            ),
        )
        val pr = it.progressKey?.let { k -> Store.progress(k) }
        if (!fromStart && pr != null && pr.pos > 30_000 && (pr.dur <= 0 || pr.pos < pr.dur - 60_000)) p.seekTo(pr.pos)
        p.prepare()
        p.playWhenReady = true
    }

    private fun saveProgress(done: Boolean = false) {
        val p = player ?: return
        val it = item
        val key = it.progressKey ?: return
        val dur = p.duration.takeIf { d -> d > 0 } ?: 0L
        val pos = if (done) dur else p.currentPosition
        if (pos <= 0 && !done) return
        Store.saveProgress(key, pos, dur, it.vod, it.epId, it.title, it.tg)
    }

    private fun expand() {
        saveProgress()
        startActivity(Intent(this, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        stopSelf()
    }

    private fun close() { saveProgress(); stopSelf() }

    override fun onDestroy() {
        handler.removeCallbacks(saver)
        player?.release(); player = null
        root?.let { runCatching { wm.removeView(it) } }; root = null
        super.onDestroy()
    }
}
