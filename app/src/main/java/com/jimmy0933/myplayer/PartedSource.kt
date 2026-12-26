package com.jimmy0933.myplayer

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException

/**
 * Reads a file of [total] bytes in parts of [PART] bytes. A cached source
 * reserves everything it was asked for until it is closed: with one request
 * for the whole file, nothing else could store the rest of a playing video.
 */
@OptIn(UnstableApi::class)
internal class PartedSource(private val source: DataSource, private val total: Long) : DataSource {
    private var spec: DataSpec? = null
    private var position = 0L
    private var end = 0L
    private var partEnd = 0L

    override fun addTransferListener(transferListener: TransferListener) =
        source.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.position > total) throw androidx.media3.datasource.DataSourceException(
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        spec = dataSpec
        position = dataSpec.position
        end = if (dataSpec.length == C.LENGTH_UNSET.toLong()) total
            else minOf(total, position + dataSpec.length)
        partEnd = position
        if (position < end) openPart()
        return end - position
    }

    private fun openPart() {
        val whole = spec ?: throw IOException("not open")
        val next = endOfPart(position, end)
        source.open(whole.buildUpon().setPosition(position).setLength(next - position).build())
        partEnd = next
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (position >= end) return C.RESULT_END_OF_INPUT
        if (position >= partEnd) {
            source.close()
            openPart()
        }
        val read = source.read(buffer, offset, minOf(length.toLong(), partEnd - position).toInt())
        // Not the end of the video: the player tries again from here.
        if (read == C.RESULT_END_OF_INPUT) throw IOException("資料提早結束（$position/$end）")
        position += read
        return read
    }

    override fun getUri(): Uri? = source.uri ?: spec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = source.responseHeaders

    override fun close() {
        spec = null
        source.close()
    }

    companion object {
        const val PART = 8L * 1024 * 1024

        /** Parts begin at multiples of [PART], wherever reading started. */
        fun endOfPart(position: Long, end: Long): Long = minOf(end, (position / PART + 1) * PART)
    }
}
