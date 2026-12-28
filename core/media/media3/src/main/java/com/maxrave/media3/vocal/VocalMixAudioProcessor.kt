package com.maxrave.media3.vocal

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.exp

object VocalLevel {
    /** 1 = original vocals, 0 = as quiet as possible. */
    @Volatile var value = 1f
}

/**
 * 4 channels (AI file: music L/R, vocals L/R) are mixed to stereo with the vocal level.
 * Plain stereo gets the quick centre-channel reduction, which leaves the bass alone.
 */
@UnstableApi
class VocalMixAudioProcessor : BaseAudioProcessor() {
    private var low = 0f
    private var smoothing = 0f

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val channels = inputAudioFormat.channelCount
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || (channels != 2 && channels != 4)) {
            return AudioFormat.NOT_SET
        }
        smoothing = 1f - exp((-2.0 * PI * 150 / inputAudioFormat.sampleRate)).toFloat()
        return AudioFormat(inputAudioFormat.sampleRate, 2, C.ENCODING_PCM_16BIT)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val channels = inputAudioFormat.channelCount
        val frames = inputBuffer.remaining() / (channels * 2)
        val output = replaceOutputBuffer(frames * 4)
        val level = VocalLevel.value
        repeat(frames) {
            var left = inputBuffer.short.toFloat()
            var right = inputBuffer.short.toFloat()
            if (channels == 4) {
                left += inputBuffer.short * level
                right += inputBuffer.short * level
            } else {
                val mid = (left + right) / 2
                low += smoothing * (mid - low)
                val cut = (1 - level) * (mid - low)
                left -= cut
                right -= cut
            }
            output.putShort(left.toInt().coerceIn(-32768, 32767).toShort())
            output.putShort(right.toInt().coerceIn(-32768, 32767).toShort())
        }
        output.flip()
    }

    override fun onFlush() {
        low = 0f
    }
}
