package com.maxrave.media3.vocal

import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.exp

private const val VOCAL_RATE = 44_100

object VocalLevel {
    /** 1 = original vocals, 0 = as quiet as possible. */
    @Volatile var value = 1f

    /** The vocals of the song being processed, or last processed. */
    @Volatile var live: LiveVocals? = null

    @Volatile var playingId: String? = null

    /** Position of the listener in 44.1 kHz frames. */
    @Volatile var playingFrame = 0L
}

/** Interleaved stereo vocals, filled from [origin] onwards and wrapping round to the start. */
class LiveVocals(
    val videoId: String,
    val samples: ShortArray,
    private val origin: Int,
) {
    @Volatile var available = 0
        private set

    fun add(sample: Short) {
        samples[(origin + available) % samples.size] = sample
        available++
    }

    fun covers(
        from: Long,
        length: Int,
    ): Boolean = from >= 0 && from + length <= samples.size && (from - origin + samples.size) % samples.size + length <= available
}

/**
 * 4 channels (saved AI file: music L/R, vocals L/R) are mixed to stereo with the vocal level.
 * Plain stereo uses the AI vocals where they are ready, else the quick centre-channel reduction.
 */
@UnstableApi
class VocalMixAudioProcessor : BaseAudioProcessor() {
    private var low = 0f
    private var smoothing = 0f
    private var videoId: String? = null
    private var startUs = C.TIME_UNSET
    private var consumed = 0L

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val channels = inputAudioFormat.channelCount
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || (channels != 2 && channels != 4)) {
            return AudioFormat.NOT_SET
        }
        smoothing = 1f - exp((-2.0 * PI * 150 / inputAudioFormat.sampleRate)).toFloat()
        return AudioFormat(inputAudioFormat.sampleRate, 2, C.ENCODING_PCM_16BIT)
    }

    /** Media3 says which song this is and where in it the next samples start. */
    override fun onFlush(streamMetadata: StreamMetadata) {
        low = 0f
        consumed = 0
        startUs = streamMetadata.positionOffsetUs
        val uid = streamMetadata.periodUid
        val timeline = streamMetadata.timeline
        videoId =
            if (uid != null && timeline.getIndexOfPeriod(uid) != C.INDEX_UNSET) {
                val window = timeline.getPeriodByUid(uid, Timeline.Period()).windowIndex
                timeline.getWindow(window, Timeline.Window()).mediaItem.mediaId
            } else {
                null
            }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val channels = inputAudioFormat.channelCount
        val rate = inputAudioFormat.sampleRate
        val frames = inputBuffer.remaining() / (channels * 2)
        val output = replaceOutputBuffer(frames * 4)
        val level = VocalLevel.value
        val start = if (startUs == C.TIME_UNSET) -1L else startUs * rate / 1_000_000
        val live = VocalLevel.live?.takeIf { it.videoId == videoId && start >= 0 }
        if (start >= 0) {
            VocalLevel.playingId = videoId
            VocalLevel.playingFrame = (start + consumed) * VOCAL_RATE / rate
        }
        repeat(frames) {
            var left = inputBuffer.short.toFloat()
            var right = inputBuffer.short.toFloat()
            if (channels == 4) {
                left += inputBuffer.short * level
                right += inputBuffer.short * level
            } else {
                val mid = (left + right) / 2
                low += smoothing * (mid - low)
                val position = if (live != null) (start + consumed).toDouble() * VOCAL_RATE / rate else 0.0
                val index = position.toLong()
                if (live != null && live.covers(index * 2, 4)) {
                    val part = (position - index).toFloat()
                    val i = (index * 2).toInt()
                    left -= (live.samples[i] + (live.samples[i + 2] - live.samples[i]) * part) * (1 - level)
                    right -= (live.samples[i + 1] + (live.samples[i + 3] - live.samples[i + 1]) * part) * (1 - level)
                } else {
                    val cut = (1 - level) * (mid - low)
                    left -= cut
                    right -= cut
                }
            }
            consumed++
            output.putShort(left.toInt().coerceIn(-32768, 32767).toShort())
            output.putShort(right.toInt().coerceIn(-32768, 32767).toShort())
        }
        output.flip()
    }
}
