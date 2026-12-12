package vip.azar.dudutv

import android.graphics.Color
import android.graphics.Typeface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView

/** How subtitles look: font, size and background. Chosen in Settings, applied in the player (and backed up with the profile). */
object SubStyle {
    /** Font name → bundled Hebrew font (Google Fonts, OFL; see assets/OFL-fonts.txt), or 0 for the system font. */
    private val FONT_LIST = listOf(
        "רגיל" to 0, "מודגש" to -1,
        "Heebo" to R.font.sub_heebo, "Assistant" to R.font.sub_assistant, "Rubik" to R.font.sub_rubik,
        "Noto Sans" to R.font.sub_noto, "Alef" to R.font.sub_alef, "Varela Round" to R.font.sub_varela,
        "Secular One" to R.font.sub_secular, "Suez One" to R.font.sub_suez,
        "Frank Ruhl" to R.font.sub_frankruhl, "David" to R.font.sub_david,
    )
    val FONTS = FONT_LIST.map { it.first }
    private lateinit var ctx: android.content.Context
    private val cache = HashMap<Int, Typeface>()
    fun init(c: android.content.Context) { ctx = c.applicationContext }

    val BACKS = listOf("קו מתאר, בלי רקע", "רקע חצי שקוף", "רקע שחור מלא", "צל")
    const val MIN_SIZE = 60
    const val MAX_SIZE = 220

    var font by mutableIntStateOf(Store.subFont.coerceIn(0, 11))
        private set
    var size by mutableIntStateOf(Store.subSize)
        private set
    var back by mutableIntStateOf(Store.subBack)
        private set

    fun nextFont(step: Int = 1) { font = Math.floorMod(font + step, FONTS.size); Store.subFont = font }
    fun nextBack(step: Int = 1) { back = Math.floorMod(back + step, BACKS.size); Store.subBack = back }
    fun changeSize(v: Int) { size = v.coerceIn(MIN_SIZE, MAX_SIZE); Store.subSize = size }
    fun reset() { font = 0; back = 1; size = 100; Store.subFont = 0; Store.subBack = 1; Store.subSize = 100 }

    fun typeface(i: Int = font): Typeface = cache.getOrPut(i) {
        when (val r = FONT_LIST.getOrNull(i)?.second ?: 0) {
            0 -> Typeface.create("sans-serif", Typeface.NORMAL)
            -1 -> Typeface.create("sans-serif", Typeface.BOLD)
            else -> runCatching { androidx.core.content.res.ResourcesCompat.getFont(ctx, r) }.getOrNull() ?: Typeface.DEFAULT_BOLD
        }
    }

    fun apply(v: SubtitleView) {
        // Our choice wins over styles / sizes written inside the subtitle file.
        v.setApplyEmbeddedStyles(false)
        v.setApplyEmbeddedFontSizes(false)
        val bg = when (back) { 1 -> 0x99000000.toInt(); 2 -> Color.BLACK; else -> Color.TRANSPARENT }
        val edge = when (back) {
            0 -> CaptionStyleCompat.EDGE_TYPE_OUTLINE
            3 -> CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW
            else -> CaptionStyleCompat.EDGE_TYPE_NONE
        }
        v.setStyle(CaptionStyleCompat(Color.WHITE, bg, Color.TRANSPARENT, edge, Color.BLACK, typeface()))
        v.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * size / 100f)
    }
}
