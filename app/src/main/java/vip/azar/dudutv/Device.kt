package vip.azar.dudutv

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration

/** TV (remote, leanback) or a touch device (phone / tablet). Same app, a few behaviours differ. */
object Device {
    var isTv = true
        private set

    fun init(ctx: Context) {
        val ui = ctx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        isTv = ui?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }
}
