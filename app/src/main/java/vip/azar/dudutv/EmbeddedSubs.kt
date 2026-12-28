package vip.azar.dudutv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SniffFailure
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.CueDecoder
import androidx.media3.extractor.text.SubtitleParser
import java.util.concurrent.ConcurrentHashMap

/**
 * Listens to every subtitle track inside the video while it loads (also the ones not on screen):
 * when its lines start, and whether they are in Hebrew. The player loads ahead, so this is known before
 * the lines are due. Used to time downloaded subtitles and to recognise Hebrew tracks with no language tag.
 */
class EmbeddedSubs : ExtractorsFactory {
    class Track {
        val times = java.util.TreeSet<Long>() // ms; guarded by itself
        @Volatile var lines = 0
        @Volatile var hebrewLines = 0
    }

    private val base = DefaultExtractorsFactory()
    @Volatile private var tracks = ConcurrentHashMap<String, Track>()

    /** A new video: forget the previous one (its loader may still be writing to the old map). */
    fun reset() { tracks = ConcurrentHashMap() }

    fun isHebrew(id: String?) = id != null && tracks[id]?.let { it.hebrewLines >= 2 && it.hebrewLines * 2 > it.lines } == true
    /** Enough lines were read to tell the language. */
    fun isKnown(id: String?) = id != null && (tracks[id]?.lines ?: 0) >= 3

    /** Line starts (ms, sorted) between [from] and [to], from the track that has the most of them. */
    fun starts(from: Long, to: Long): LongArray = tracks.values
        .map { t -> synchronized(t.times) { t.times.subSet(from, true, to, true).toLongArray() } }
        .maxByOrNull { it.size } ?: LongArray(0)

    override fun setSubtitleParserFactory(f: SubtitleParser.Factory): ExtractorsFactory { base.setSubtitleParserFactory(f); return this }
    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun experimentalSetTextTrackTranscodingEnabled(enabled: Boolean): ExtractorsFactory {
        base.experimentalSetTextTrackTranscodingEnabled(enabled); return this
    }
    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecs: Int): ExtractorsFactory {
        base.experimentalSetCodecsToParseWithinGopSampleDependencies(codecs); return this
    }
    override fun createExtractors(): Array<Extractor> = wrap(base.createExtractors())
    override fun createExtractors(uri: Uri, headers: MutableMap<String, MutableList<String>>): Array<Extractor> =
        wrap(base.createExtractors(uri, headers))

    private fun wrap(list: Array<Extractor>): Array<Extractor> {
        val into = tracks
        return Array(list.size) { Tap(list[it], into) }
    }

    private class Tap(val e: Extractor, val into: ConcurrentHashMap<String, Track>) : Extractor {
        override fun sniff(input: ExtractorInput) = e.sniff(input)
        override fun getSniffFailureDetails(): MutableList<SniffFailure> = e.sniffFailureDetails
        override fun read(input: ExtractorInput, seekPosition: PositionHolder) = e.read(input, seekPosition)
        override fun seek(position: Long, timeUs: Long) = e.seek(position, timeUs)
        override fun release() = e.release()
        override fun getUnderlyingImplementation(): Extractor = e.underlyingImplementation
        override fun init(output: ExtractorOutput) = e.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput {
                val t = output.track(id, type)
                return if (type == C.TRACK_TYPE_TEXT) TextTap(t, into) else t
            }
            override fun endTracks() = output.endTracks()
            override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
        })
    }

    private class TextTap(val out: TrackOutput, val into: ConcurrentHashMap<String, Track>) : TrackOutput {
        private var track: Track? = null
        private var decode = false
        private var bitmap = false
        private var last = ByteArray(0)
        private val decoder = CueDecoder()

        override fun durationUs(durationUs: Long) = out.durationUs(durationUs)

        override fun format(format: Format) {
            format.id?.let { id -> track = into.getOrPut(id) { Track() } }
            bitmap = format.codecs in BITMAPS || format.sampleMimeType in BITMAPS
            decode = format.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES && !bitmap
            out.format(format)
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, part: Int) =
            out.sampleData(input, length, allowEndOfInput, part)

        override fun sampleData(data: ParsableByteArray, length: Int, part: Int) {
            if (decode) last = data.data.copyOfRange(data.position, data.position + length)
            out.sampleData(data, length, part)
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            // Only listening: whatever goes wrong here must never stop the video.
            runCatching { note(timeUs, size) }
            out.sampleMetadata(timeUs, flags, size, offset, cryptoData)
        }

        private fun note(timeUs: Long, size: Int) {
            val t = track ?: return
            if (decode) {
                if (last.size != size) return
                val text = decoder.decode(timeUs, last, 0, size).cues.joinToString(" ") { it.text ?: "" }
                if (text.isBlank()) return // "clear the screen"
                if (synchronized(t.times) { t.times.add(timeUs / 1000) }) {
                    t.lines++
                    if (text.any { it in 'א'..'ת' }) t.hebrewLines++
                }
            } else if (!bitmap || size > 400) synchronized(t.times) { t.times.add(timeUs / 1000) }
        }
    }

    private companion object {
        val BITMAPS = setOf(MimeTypes.APPLICATION_PGS, MimeTypes.APPLICATION_VOBSUB, MimeTypes.APPLICATION_DVBSUBS)
    }
}
