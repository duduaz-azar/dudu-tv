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
        runBlocking { Tg.downloadFrom(fileId, pos) }
        remaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            size > 0 -> size - pos
            else -> C.LENGTH_UNSET.toLong()
        }
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val want = if (remaining > 0) minOf(length.toLong(), remaining) else length.toLong()
        val data = runBlocking {
            var waited = 0
            var avail = Tg.prefix(fileId, pos)
            while (avail <= 0) {
                if (waited > 120_000) throw IOException("Telegram download stalled")
                kotlinx.coroutines.delay(150); waited += 150
                avail = Tg.prefix(fileId, pos)
            }
            Tg.readPart(fileId, pos, minOf(want, avail, 512 * 1024L))
        } ?: throw IOException("readFilePart failed")
        if (data.isEmpty()) return C.RESULT_END_OF_INPUT
        System.arraycopy(data, 0, buffer, offset, data.size)
        pos += data.size
        if (remaining > 0) remaining -= data.size
        bytesTransferred(data.size)
        return data.size
    }

    override fun getUri(): Uri? = uri

    override fun close() {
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
