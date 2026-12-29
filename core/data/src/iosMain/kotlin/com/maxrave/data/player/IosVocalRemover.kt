package com.maxrave.data.player

import com.maxrave.data.io.fileDir
import com.maxrave.data.io.fileSystem
import com.maxrave.data.player.engine.AacDecoder
import com.maxrave.data.player.engine.AudioByteSource
import com.maxrave.data.player.engine.ENGINE_SAMPLE_RATE
import com.maxrave.data.player.engine.FileByteSource
import com.maxrave.data.player.engine.readFmp4Index
import com.maxrave.data.player.engine.readFragment
import com.maxrave.domain.mediaservice.handler.VocalRemover
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okio.ByteString.Companion.encodeUtf8
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import kotlin.concurrent.Volatile

private const val STRIDE = 257_985 // frames between segment starts, as in the Swift code

internal object IosVocalLevel {
    @Volatile var value = 1f
}

interface VocalTestReport {
    fun report(text: String)
}

/** Implemented in Swift, where ONNX Runtime lives. Raw 16-bit stereo 44.1 kHz in, vocals out. */
interface VocalModelTest {
    fun start(
        inputPath: String,
        outputPath: String,
        startChunk: Int,
        report: VocalTestReport,
    )
}

private fun vocalsDir(): Path = (fileDir() + "/vocals").toPath()

private fun vocalsPath(videoId: String): Path = vocalsDir() / (videoId.encodeUtf8().base64Url().trimEnd('=') + ".vocals")

/** The whole vocals track in memory (about 10 MB a minute), so the audio thread never reads a file. */
internal fun loadVocals(videoId: String): ShortArray? {
    val path = vocalsPath(videoId)
    if (!fileSystem().exists(path)) return null
    val bytes = fileSystem().source(path).buffer().use { it.readByteArray() }
    return ShortArray(bytes.size / 2) {
        ((bytes[it * 2].toInt() and 0xff) or (bytes[it * 2 + 1].toInt() shl 8)).toShort()
    }
}

/** Vocals of the song being processed, filled as segments finish so it can be used while it plays. */
internal class LiveVocals(
    val videoId: String,
    val samples: ShortArray,
    /** Where processing began; the output file starts here and wraps round to the beginning. */
    private val origin: Int,
) {
    /** How many entries of [samples] are ready. */
    @Volatile var available = 0

    /** Whether the [length] entries from [from] are all processed. */
    fun covers(
        from: Long,
        length: Int,
    ): Boolean = from + length <= samples.size && (from - origin + samples.size) % samples.size + length <= available

    fun readFrom(path: Path) {
        if (!fileSystem().exists(path)) return
        fileSystem().openReadOnly(path).use { handle ->
            val count = minOf((handle.size() / 2).toInt(), samples.size) - available
            if (count <= 0) return
            val bytes = ByteArray(count * 2)
            var done = 0
            while (done < bytes.size) {
                val n = handle.read(available * 2L + done, bytes, done, bytes.size - done)
                if (n < 0) return
                done += n
            }
            for (i in 0 until count) {
                samples[(origin + available + i) % samples.size] = ((bytes[i * 2].toInt() and 0xff) or (bytes[i * 2 + 1].toInt() shl 8)).toShort()
            }
            available += count
        }
    }
}

class IosVocalRemover : VocalRemover {
    companion object {
        var modelTest: VocalModelTest? = null

        @Volatile internal var live: LiveVocals? = null

        /** What the deck is playing right now, written by the audio thread. */
        @Volatile internal var playingId: String? = null

        @Volatile internal var playingFrame = 0L

        /** Set by the player: a streamed song's audio, read through the same cache that playback uses. */
        internal var streamSource: (suspend (String) -> AudioByteSource?)? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override val status = MutableStateFlow<Map<String, String>>(emptyMap())
    override val vocalLevel = MutableStateFlow(1f)
    override val aiLabel = "Prepare AI vocals"

    override fun setVocalLevel(level: Float) {
        IosVocalLevel.value = level.coerceIn(0f, 1f)
        vocalLevel.value = IosVocalLevel.value
    }

    override fun hasInstrumental(videoId: String) = fileSystem().exists(vocalsPath(videoId))

    override fun restore(videoId: String) {
        fileSystem().delete(vocalsPath(videoId), mustExist = false)
        if (live?.videoId == videoId) live = null
        status.update { it - videoId }
    }

    private fun report(
        videoId: String,
        text: String,
    ) = status.update { it + (videoId to text) }

    override fun remove(videoId: String) {
        if (status.value.values.any { !it.startsWith("Failed") }) {
            if (videoId !in status.value) report(videoId, "Failed: another song is processing")
            return
        }
        val song = audioDownloadPath(videoId)
        val model = modelTest ?: return report(videoId, "Failed: AI is not available")
        report(videoId, "Reading song...")
        scope.launch {
            fileSystem().createDirectories(vocalsDir())
            val input = vocalsDir() / "input.pcm"
            val part = vocalsDir() / "output.part"
            try {
                val source =
                    if (fileSystem().exists(song)) {
                        FileByteSource(song)
                    } else {
                        report(videoId, "Fetching song...")
                        streamSource?.invoke(videoId) ?: error("this song's stream can't be processed, try downloading it")
                    }
                decode(source, input)
                fileSystem().delete(part, mustExist = false)
                val entries = ((fileSystem().metadata(input).size ?: 0L) / 2).toInt()
                // Begin a few seconds ahead of the listener, covering model loading and the first segment.
                val ahead = if (playingId == videoId) playingFrame + 5 * ENGINE_SAMPLE_RATE else 0L
                val startChunk = (ahead / STRIDE).toInt().coerceIn(0, maxOf(0, (entries / 2 - 1) / STRIDE))
                val track = LiveVocals(videoId, ShortArray(entries), startChunk * STRIDE * 2)
                live = track
                model.start(
                    input.toString(),
                    part.toString(),
                    startChunk,
                    object : VocalTestReport {
                        override fun report(text: String) {
                            track.readFrom(part)
                            if (text == "DONE") {
                                // Saved from the start of the song, not in processing order.
                                fileSystem().sink(vocalsPath(videoId)).buffer().use { sink ->
                                    for (sample in track.samples) sink.writeShortLe(sample.toInt())
                                }
                                fileSystem().delete(part, mustExist = false)
                                fileSystem().delete(input, mustExist = false)
                                status.update { it - videoId }
                            } else {
                                report(videoId, text)
                            }
                        }
                    },
                )
            } catch (e: Throwable) {
                report(videoId, "Failed: ${e.message}. Tap to retry")
            }
        }
    }

    /** Decodes exactly as the playing deck does, so frame N here is frame N there. */
    private suspend fun decode(
        source: AudioByteSource,
        target: Path,
    ) {
        try {
            val index = readFmp4Index(source)
            val track = index.track
            val decoder = AacDecoder(track.cookie)
            var skip = -1L
            fileSystem().sink(target).buffer().use { sink ->
                fun write(frames: Int) {
                    val from = skip.coerceIn(0, frames.toLong()).toInt()
                    for (i in from until frames) {
                        sink.writeShortLe((decoder.left[i] * 32767f).toInt().coerceIn(-32768, 32767))
                        sink.writeShortLe((decoder.right[i] * 32767f).toInt().coerceIn(-32768, 32767))
                    }
                    skip = (skip - frames).coerceAtLeast(0)
                }
                for (fragment in index.fragments) {
                    val samples = readFragment(source, fragment.offset, track)
                    if (samples.isEmpty()) continue
                    if (skip < 0) skip = ((track.mediaTime - samples.first().time) * ENGINE_SAMPLE_RATE / track.timescale).coerceAtLeast(0)
                    val base = samples.first().offset
                    val last = samples.last()
                    val bytes = source.read(base, (last.offset + last.size - base).toInt())
                    for (batch in samples.chunked(32)) write(decoder.decode(bytes, base, batch))
                }
                write(decoder.decode(ByteArray(0), 0, emptyList(), endOfStream = true))
            }
        } finally {
            source.close()
        }
    }
}
