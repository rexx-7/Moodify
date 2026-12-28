package com.maxrave.data.player

import com.maxrave.domain.mediaservice.handler.VocalRemover
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.concurrent.Volatile

internal object IosVocalLevel {
    @Volatile var value = 1f
}

/** iOS has the live vocals slider only; AI separation is Android only for now. */
class IosVocalRemover : VocalRemover {
    override val supportsAi = false
    override val status = MutableStateFlow<Map<String, String>>(emptyMap())
    override val vocalLevel = MutableStateFlow(1f)

    override fun setVocalLevel(level: Float) {
        IosVocalLevel.value = level.coerceIn(0f, 1f)
        vocalLevel.value = IosVocalLevel.value
    }

    override fun hasInstrumental(videoId: String) = false

    override fun remove(videoId: String) = Unit

    override fun restore(videoId: String) = Unit
}
