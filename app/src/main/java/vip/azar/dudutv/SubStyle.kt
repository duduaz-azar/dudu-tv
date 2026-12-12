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
    val FONTS = listOf("רגיל", "מודגש", "בינוני", "צר", "סריף")
    val BACKS = listOf("קו מתאר, בלי רקע", "רקע חצי שקוף", "רקע שחור מלא", "צל")
    const val MIN_SIZE = 60
    const val MAX_SIZE = 220

    var font by mutableIntStateOf(Store.subFont)
        private set
    var size by mutableIntStateOf(Store.subSize)
        private set
    var back by mutableIntStateOf(Store.subBack)
        private set

    fun nextFont() { font = (font + 1) % FONTS.size; Store.subFont = font }
    fun nextBack() { back = (back + 1) % BACKS.size; Store.subBack = back }
    fun changeSize(v: Int) { size = v.coerceIn(MIN_SIZE, MAX_SIZE); Store.subSize = size }
    fun reset() { font = 0; back = 1; size = 100; Store.subFont = 0; Store.subBack = 1; Store.subSize = 100 }

    fun typeface(i: Int = font): Typeface = when (i) {
        1 -> Typeface.create("sans-serif", Typeface.BOLD)
        2 -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
        3 -> Typeface.create("sans-serif-condensed", Typeface.BOLD)
        4 -> Typeface.create("serif", Typeface.BOLD)
        else -> Typeface.create("sans-serif", Typeface.NORMAL)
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
