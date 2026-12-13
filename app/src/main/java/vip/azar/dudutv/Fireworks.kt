package vip.azar.dudutv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/** Full-screen fireworks over everything (the theme surprise). Fire with [Fireworks.launch]. */
object Fireworks {
    var shot by mutableIntStateOf(0)
    fun launch() { shot++ }
}

private class Spark(
    var x: Float, var y: Float, var vx: Float, var vy: Float,
    val color: Color, var life: Float, val max: Float, val r: Float,
)

private class Flash(val x: Float, val y: Float, val color: Color, var t: Float)

private val COLORS = listOf(
    Color(0xFFF2C94C), Color(0xFFFFE08A), Color(0xFFFFFFFF), Color(0xFF4CAF50),
    Color(0xFF81C784), Color(0xFF2F6FD6), Color(0xFF8FB4EE), Color(0xFFF29AB4),
)

@Composable
fun FireworksOverlay() {
    val shot = Fireworks.shot
    if (shot == 0) return
    var finished by remember(shot) { mutableStateOf(false) }
    if (!finished) key(shot) { FireworksShow { finished = true } }
}

@Composable
private fun FireworksShow(onEnd: () -> Unit) {
    val sparks = remember { ArrayList<Spark>() }
    val flashes = remember { ArrayList<Flash>() }
    var size by remember { mutableStateOf(IntSize.Zero) }
    var tick by remember { mutableLongStateOf(0L) }

    LaunchedEffect(size) {
        if (size == IntSize.Zero) return@LaunchedEffect
        val rnd = Random(System.nanoTime())
        val k = size.width / 1920f            // physics scale with the screen
        val w = size.width.toFloat()
        val h = size.height.toFloat()
        val start = withFrameNanos { it }
        var last = start
        var bursts = 0
        var nextAt = 0f
        val total = 10

        fun burst() {
            val cx = w * (0.1f + rnd.nextFloat() * 0.8f)
            val cy = h * (0.12f + rnd.nextFloat() * 0.45f)
            val c1 = COLORS[rnd.nextInt(COLORS.size)]
            val c2 = COLORS[rnd.nextInt(COLORS.size)]
            val n = 60 + rnd.nextInt(30)
            val speed = (330 + rnd.nextInt(220)) * k
            for (i in 0 until n) {
                val a = (i.toFloat() / n) * 2f * Math.PI.toFloat() + rnd.nextFloat() * 0.12f
                val s = speed * (0.55f + rnd.nextFloat() * 0.45f)
                val life = 1.0f + rnd.nextFloat() * 0.7f
                sparks.add(Spark(cx, cy, cos(a) * s, sin(a) * s, if (rnd.nextBoolean()) c1 else c2, life, life, (2.2f + rnd.nextFloat() * 2.2f) * k.coerceAtLeast(0.6f)))
            }
            flashes.add(Flash(cx, cy, c1, 0f))
        }

        while (true) {
            val now = withFrameNanos { it }
            val dt = ((now - last) / 1e9f).coerceAtMost(0.05f)
            last = now
            val t = (now - start) / 1e9f
            if (bursts < total && t >= nextAt) {
                burst(); bursts++
                nextAt += 0.16f + rnd.nextFloat() * 0.16f
            }
            val g = 300f * k
            val drag = 1f - 1.3f * dt
            val iter = sparks.iterator()
            while (iter.hasNext()) {
                val p = iter.next()
                p.vx *= drag; p.vy = p.vy * drag + g * dt
                p.x += p.vx * dt; p.y += p.vy * dt
                p.life -= dt
                if (p.life <= 0f) iter.remove()
            }
            flashes.forEach { f -> f.t += dt }
            flashes.removeAll { f -> f.t > 0.35f }
            tick = now
            if (bursts >= total && sparks.isEmpty() && flashes.isEmpty()) break
        }
        onEnd()
    }

    Canvas(Modifier.fillMaxSize().onSizeChanged { size = it }) {
        tick // redraw every frame
        for (f in flashes) {
            val a = (1f - f.t / 0.35f).coerceIn(0f, 1f)
            drawCircle(f.color.copy(alpha = 0.35f * a), radius = (30f + 220f * f.t / 0.35f) * (this.size.width / 1920f), center = Offset(f.x, f.y))
        }
        for (p in sparks) {
            val a = (p.life / p.max).coerceIn(0f, 1f)
            val tail = 0.05f
            drawLine(
                p.color.copy(alpha = 0.55f * a), Offset(p.x - p.vx * tail, p.y - p.vy * tail), Offset(p.x, p.y),
                strokeWidth = p.r * 1.1f, cap = StrokeCap.Round,
            )
            drawCircle(p.color.copy(alpha = a), radius = p.r, center = Offset(p.x, p.y))
        }
    }
}
