package vip.azar.dudutv

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection

/** True while a details screen is being opened with the scan animation (its parts animate in too). */
val LocalOpenAnim = compositionLocalOf { false }

val ScanEasing = CubicBezierEasing(0.5f, 0f, 0.2f, 1f)
val PopEasing = CubicBezierEasing(0.2f, 0.9f, 0.2f, 1f)

/**
 * "Gold scan" (mockup B): a gold line sweeps across from the start side (right in Hebrew) in ~380 ms,
 * revealing the new screen behind it over a dimmed snapshot of the screen we came from.
 */
@Composable
fun ScanReveal(from: ImageBitmap?, onDone: () -> Unit, content: @Composable () -> Unit) {
    val p = remember { Animatable(if (from == null) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (from != null) {
            p.animateTo(1f, tween(380, easing = ScanEasing))
            onDone()
        }
    }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val line = Yellow
    Box(
        Modifier.fillMaxSize().drawWithContent {
            val v = p.value
            if (v >= 1f || from == null) { drawContent(); return@drawWithContent }
            drawImage(from, dstSize = IntSize(size.width.toInt(), size.height.toInt()))
            drawRect(Color.Black.copy(alpha = 0.5f * v))
            val x = if (rtl) size.width * (1f - v) else size.width * v
            if (rtl) clipRect(left = x) { this@drawWithContent.drawContent() }
            else clipRect(right = x) { this@drawWithContent.drawContent() }
            val fade = if (v > 0.9f) (1f - v) / 0.1f else 1f
            for ((w, a) in listOf(140f to 0.10f, 60f to 0.22f, 20f to 0.5f)) {
                drawRect(line.copy(alpha = a * fade), Offset(x - w / 2, 0f), Size(w, size.height))
            }
            drawRect(Color(0xFFFFF3C4).copy(alpha = fade), Offset(x - 2f, 0f), Size(4f, size.height))
        },
    ) {
        CompositionLocalProvider(LocalOpenAnim provides (from != null)) { content() }
    }
}
