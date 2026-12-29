package com.maxrave.media3.vocal

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import com.maxrave.domain.mediaservice.handler.VocalRemover
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val SEGMENT = 343_980 // 7.8 s at 44.1 kHz, fixed by the model
private const val FADE = SEGMENT / 4
private const val STRIDE = SEGMENT - FADE
private const val RATE = 44_100
private const val CHUNK = 10 * 512 * 1024L // same chunk size as the player's resolver
private const val MODEL = "htdemucs_ft_vocals_fp16weights.onnx"
private const val MODEL_URL = "https://huggingface.co/StemSplitio/htdemucs-ft-vocals-onnx/resolve/main/$MODEL"

@UnstableApi
class HtDemucsVocalRemover(
    private val context: Context,
    private val songs: DataSource.Factory,
    private val scope: CoroutineScope,
) : VocalRemover {
    override val status = MutableStateFlow<Map<String, String>>(emptyMap())
    private val lock = Mutex()

    init {
        InstrumentalFiles.dir = File(context.filesDir, "instrumental").apply { mkdirs() }
    }

    override val vocalLevel = MutableStateFlow(1f)

    override fun setVocalLevel(level: Float) {
        VocalLevel.value = level.coerceIn(0f, 1f)
        vocalLevel.value = VocalLevel.value
    }

    override fun hasInstrumental(videoId: String) = InstrumentalFiles.file(videoId)?.exists() == true

    override fun restore(videoId: String) {
        InstrumentalFiles.file(videoId)?.delete()
        if (VocalLevel.live?.videoId == videoId) VocalLevel.live = null
        status.update { it - videoId }
    }

    override fun remove(videoId: String) {
        val current = status.value[videoId]
        if (current != null && !current.startsWith("Failed")) return
        report(videoId, "Waiting...")
        scope.launch(Dispatchers.IO) {
            lock.withLock {
                val source = File(context.cacheDir, "vocal_source")
                val pcm = File(context.cacheDir, "vocal_pcm")
                val part = File(InstrumentalFiles.dir, "$videoId.part")
                try {
                    val model = model(videoId)
                    report(videoId, "Reading song...")
                    fetch(videoId, source)
                    decode(source, pcm)
                    separate(videoId, model, pcm, part)
                    check(part.renameTo(InstrumentalFiles.file(videoId)!!)) { "could not save file" }
                    status.update { it - videoId }
                } catch (e: Throwable) {
                    report(videoId, "Failed: ${e.message ?: e.javaClass.simpleName}. Tap to retry")
                } finally {
                    source.delete()
                    pcm.delete()
                    part.delete()
                }
            }
        }
    }

    private fun report(videoId: String, text: String) = status.update { it + (videoId to text) }

    private fun model(videoId: String): File {
        val target = File(context.filesDir, MODEL)
        if (target.exists()) return target
        val temp = File(context.filesDir, "$MODEL.part")
        val connection = URL(MODEL_URL).openConnection()
        val total = connection.contentLengthLong
        var done = 0L
        var shown = -1L
        connection.getInputStream().use { input ->
            temp.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    output.write(buffer, 0, n)
                    done += n
                    val percent = if (total > 0) done * 100 / total else 0
                    if (percent != shown) report(videoId, "Downloading model $percent%").also { shown = percent }
                }
            }
        }
        check(total <= 0 || done == total) { "model download was cut off" }
        check(temp.renameTo(target)) { "could not save model" }
        return target
    }

    /** Reads the whole song from downloads, the cache or the stream. Streams arrive in chunks. */
    private fun fetch(videoId: String, target: File) {
        var position = 0L
        target.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val dataSource = songs.createDataSource()
                var read = 0L
                try {
                    dataSource.open(DataSpec.Builder().setUri(Uri.parse(videoId)).setKey(videoId).setPosition(position).build())
                    while (true) {
                        val n = dataSource.read(buffer, 0, buffer.size)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        read += n
                    }
                } catch (e: IOException) {
                    if (position > 0 && DataSourceException.isCausedByPositionOutOfRange(e)) break
                    throw e
                } finally {
                    dataSource.close()
                }
                position += read
                if (read < CHUNK) break
            }
        }
    }

    /** Decodes to raw 44.1 kHz stereo 16-bit PCM, resampling linearly if needed. */
    private fun decode(source: File, target: File) {
        val extractor = MediaExtractor()
        extractor.setDataSource(source.path)
        val track =
            (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/")
            }
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var position = 0.0 // read position between the previous frame (0) and the current one (1)
        var lastL = 0
        var lastR = 0
        var drop = -1L // frames to discard before song position 0; set from the first timestamp
        try {
            target.outputStream().buffered().use { output ->
                while (true) {
                    if (!inputDone) {
                        val index = codec.dequeueInputBuffer(10_000)
                        if (index >= 0) {
                            val size = extractor.readSampleData(codec.getInputBuffer(index)!!, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val index = codec.dequeueOutputBuffer(info, 10_000)
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        rate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    } else if (index >= 0) {
                        val data = codec.getOutputBuffer(index)!!
                        data.position(info.offset)
                        data.limit(info.offset + info.size)
                        val samples = data.order(ByteOrder.nativeOrder()).asShortBuffer()
                        val step = rate.toDouble() / RATE
                        if (drop < 0 && info.size > 0) {
                            val lead = info.presentationTimeUs * RATE / 1_000_000
                            drop = maxOf(0L, -lead)
                            repeat(maxOf(0L, lead).toInt() * 4) { output.write(0) }
                        }
                        repeat(samples.remaining() / channels) { frame ->
                            val l = samples.get(frame * channels).toInt()
                            val r = if (channels > 1) samples.get(frame * channels + 1).toInt() else l
                            while (position < 1.0) {
                                if (drop > 0) {
                                    drop--
                                } else for (value in intArrayOf(
                                    (lastL + (l - lastL) * position).toInt(),
                                    (lastR + (r - lastR) * position).toInt(),
                                )) {
                                    output.write(value and 0xff)
                                    output.write(value shr 8 and 0xff)
                                }
                                position += step
                            }
                            position -= 1.0
                            lastL = l
                            lastR = r
                        }
                        codec.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
        } finally {
            codec.stop()
            codec.release()
            extractor.release()
        }
    }

    /** Runs the model in overlapping segments and writes (mix - vocals) as a WAV file. */
    private fun separate(videoId: String, model: File, pcm: File, wav: File) {
        val frames = (pcm.length() / 4).toInt()
        val chunks = (frames + STRIDE - 1) / STRIDE
        val env = OrtEnvironment.getEnvironment()
        val options =
            OrtSession.SessionOptions().apply {
                setCPUArenaAllocator(false)
                setMemoryPatternOptimization(false)
                setIntraOpNumThreads(4)
            }
        val input = ByteBuffer.allocateDirect(SEGMENT * 2 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val bytes = ByteArray(SEGMENT * 4)
        val sum = Array(2) { FloatArray(SEGMENT) }
        val weight = FloatArray(SEGMENT)
        val entries = frames * 2
        // Begin a few seconds ahead of the listener, then wrap round to do the beginning.
        val ahead = if (VocalLevel.playingId == videoId) VocalLevel.playingFrame + 5 * RATE else 0L
        val startChunk = (ahead / STRIDE).toInt().coerceIn(0, maxOf(0, chunks - 1))
        val live = LiveVocals(videoId, ShortArray(entries), startChunk * STRIDE * 2)
        VocalLevel.live = live
        env.createSession(model.path, options).use { session ->
            RandomAccessFile(pcm, "r").use { reader ->
                for (step in 0 until chunks) {
                    report(videoId, "Removing vocals ${step + 1}/$chunks")
                    val chunk = (startChunk + step) % chunks
                    if (chunk == 0 && step > 0) {
                        sum[0].fill(0f)
                        sum[1].fill(0f)
                        weight.fill(0f)
                    }
                    val start = chunk * STRIDE
                    val length = minOf(SEGMENT, frames - start)
                    bytes.fill(0)
                    reader.seek(start * 4L)
                    reader.readFully(bytes, 0, length * 4)
                    val mix = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    for (c in 0..1) {
                        for (i in 0 until SEGMENT) input.put(c * SEGMENT + i, mix.get(i * 2 + c) / 32768f)
                    }
                    input.rewind()
                    OnnxTensor.createTensor(env, input, longArrayOf(1, 2, SEGMENT.toLong())).use { tensor ->
                        session.run(mapOf("mix" to tensor)).use { result ->
                            val stems = (result.get("stems").get() as OnnxTensor).floatBuffer
                            for (i in 0 until length) {
                                var w = 1f
                                if (i < FADE) w = i / (FADE - 1f)
                                if (i >= SEGMENT - FADE) w = (SEGMENT - 1 - i) / (FADE - 1f)
                                // Stem 3 of (drums, bass, other, vocals)
                                for (c in 0..1) sum[c][i] += stems.get((6 + c) * SEGMENT + i) * w
                                weight[i] += w
                            }
                        }
                    }
                    val ready = if (chunk == chunks - 1) length else STRIDE
                    for (i in 0 until ready) {
                        val w = maxOf(weight[i], 1e-8f)
                        for (c in 0..1) live.add((sum[c][i] / w * 32768f).toInt().coerceIn(-32768, 32767).toShort())
                    }
                    for (array in arrayOf(sum[0], sum[1], weight)) {
                        array.copyInto(array, 0, STRIDE, SEGMENT)
                        array.fill(0f, FADE, SEGMENT)
                    }
                }
            }
        }
        // Saved in song order: music left/right, then vocals left/right.
        pcm.inputStream().buffered().use { original ->
            wav.outputStream().buffered().use { output ->
                output.write(wavHeader(frames * 8))
                fun put(value: Int) {
                    output.write(value and 0xff)
                    output.write(value shr 8 and 0xff)
                }
                for (i in 0 until frames) {
                    val left = (original.read() or (original.read() shl 8)).toShort()
                    val right = (original.read() or (original.read() shl 8)).toShort()
                    val vocalLeft = live.samples[i * 2].toInt()
                    val vocalRight = live.samples[i * 2 + 1].toInt()
                    put((left - vocalLeft).coerceIn(-32768, 32767))
                    put((right - vocalRight).coerceIn(-32768, 32767))
                    put(vocalLeft)
                    put(vocalRight)
                }
            }
        }
    }

    private fun wavHeader(size: Int): ByteArray =
        ByteBuffer
            .allocate(44)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                put("RIFF".toByteArray())
                putInt(size + 36)
                put("WAVEfmt ".toByteArray())
                putInt(16)
                putShort(1)
                putShort(4)
                putInt(RATE)
                putInt(RATE * 8)
                putShort(8)
                putShort(16)
                put("data".toByteArray())
                putInt(size)
            }.array()
}
