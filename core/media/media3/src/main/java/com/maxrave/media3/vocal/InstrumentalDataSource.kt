package com.maxrave.media3.vocal

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.TransferListener
import java.io.File

object InstrumentalFiles {
    @Volatile var dir: File? = null

    fun file(videoId: String): File? = dir?.let { File(it, "$videoId.4ch.wav") }
}

/** Plays the vocal-free file when one exists for the song, otherwise the normal stream. */
@UnstableApi
class InstrumentalDataSourceFactory(
    private val normal: DataSource.Factory,
) : DataSource.Factory {
    override fun createDataSource(): DataSource {
        val stream = normal.createDataSource()
        val local = FileDataSource()
        return object : DataSource {
            private var active: DataSource = stream

            override fun open(dataSpec: DataSpec): Long {
                val file = dataSpec.key?.let { InstrumentalFiles.file(it) }?.takeIf { it.exists() }
                active = if (file != null) local else stream
                return active.open(
                    if (file != null) dataSpec.buildUpon().setUri(Uri.fromFile(file)).build() else dataSpec,
                )
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int) = active.read(buffer, offset, length)

            override fun getUri(): Uri? = active.uri

            override fun getResponseHeaders() = active.responseHeaders

            override fun close() = active.close()

            override fun addTransferListener(transferListener: TransferListener) {
                stream.addTransferListener(transferListener)
                local.addTransferListener(transferListener)
            }
        }
    }
}
