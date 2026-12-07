package vip.azar.dudutv

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import kotlinx.coroutines.runBlocking
import java.io.IOException

/**
 * Plays a Telegram file while TDLib downloads it: tg://file/<id>?size=<bytes>.
 * Each read waits only for the next bytes at the current position; a seek restarts the
 * download from the new offset.
 */
@OptIn(UnstableApi::class)
class TgDataSource : BaseDataSource(true) {
    private var uri: Uri? = null
    private var fileId = 0
    private var pos = 0L
    private var remaining = 0L

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        fileId = dataSpec.uri.pathSegments.lastOrNull()?.toIntOrNull() ?: throw IOException("bad tg uri")
        val size = dataSpec.uri.getQueryParameter("size")?.toLongOrNull() ?: 0L
        transferInitializing(dataSpec)
        pos = dataSpec.position
        availEnd = 0
        runBlocking { Tg.downloadFrom(fileId, pos) }
        remaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            size > 0 -> size - pos
            else -> C.LENGTH_UNSET.toLong()
        }
        transferStarted(dataSpec)
        return remaining
    }

    /** End of the bytes known to be on disk from [pos] (asks TDLib only when we reach it). */
    private var availEnd = 0L
    private var raf: java.io.RandomAccessFile? = null
    private var rafPath: String? = null

    private fun waitAvailable() {
        runBlocking {
            var waited = 0
            while (true) {
                val p = Tg.prefix(fileId, pos)
                if (p > 0) { availEnd = pos + p; return@runBlocking }
                if (waited > 120_000) throw IOException("Telegram download stalled")
                kotlinx.coroutines.delay(100); waited += 100
            }
        }
    }

    private fun file(): java.io.RandomAccessFile? {
        raf?.let { return it }
        val path = runBlocking { Tg.localPath(fileId) } ?: return null
        return runCatching { java.io.RandomAccessFile(path, "r") }.getOrNull()?.also { raf = it; rafPath = path }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        if (pos >= availEnd) waitAvailable()
        var n = minOf(length.toLong(), availEnd - pos)
        if (remaining > 0) n = minOf(n, remaining)
        // Fast path: read straight from the file TDLib is writing to.
        val f = file()
        val got = if (f != null) {
            try { f.seek(pos); f.read(buffer, offset, n.toInt()) } catch (e: IOException) { runCatching { f.close() }; raf = null; -1 }
        } else -1
        val count = if (got > 0) got else {
            val data = runBlocking { Tg.readPart(fileId, pos, minOf(n, 512 * 1024L)) } ?: throw IOException("readFilePart failed")
            if (data.isEmpty()) return C.RESULT_END_OF_INPUT
            System.arraycopy(data, 0, buffer, offset, data.size); data.size
        }
        pos += count
        if (remaining > 0) remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        runCatching { raf?.close() }; raf = null
        if (uri != null) { uri = null; transferEnded() }
    }
}

/** Routes tg:// to [TgDataSource] and everything else to the normal HTTP/file source. */
@OptIn(UnstableApi::class)
class TgAwareFactory(private val base: DataSource.Factory) : DataSource.Factory {
    override fun createDataSource(): DataSource = Routing(base.createDataSource())

    private class Routing(private val base: DataSource) : DataSource {
        private var cur: DataSource? = null
        private val listeners = ArrayList<TransferListener>()
        override fun addTransferListener(transferListener: TransferListener) { base.addTransferListener(transferListener); listeners += transferListener }
        override fun open(dataSpec: DataSpec): Long {
            cur = if (dataSpec.uri.scheme == "tg") TgDataSource().also { s -> listeners.forEach { s.addTransferListener(it) } } else base
            return cur!!.open(dataSpec)
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = cur!!.read(buffer, offset, length)
        override fun getUri(): Uri? = cur?.uri
        override fun getResponseHeaders(): Map<String, List<String>> = cur?.responseHeaders ?: emptyMap()
        override fun close() { cur?.close(); cur = null }
    }
}
