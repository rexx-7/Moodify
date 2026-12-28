package com.maxrave.data.player

import com.maxrave.domain.mediaservice.handler.VocalRemover
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.concurrent.Volatile

internal object IosVocalLevel {
    @Volatile var value = 1f
}

interface VocalTestReport {
    fun report(text: String)
}

/** Implemented in Swift, where ONNX Runtime lives. */
interface VocalModelTest {
    fun start(report: VocalTestReport)
}

/** iOS has the live slider, plus a model test before AI separation is built. */
class IosVocalRemover : VocalRemover {
    companion object {
        var modelTest: VocalModelTest? = null
    }

    override val aiLabel = "Test AI vocals on this iPhone (downloads about 160 MB)"
    override val status = MutableStateFlow<Map<String, String>>(emptyMap())
    override val vocalLevel = MutableStateFlow(1f)

    override fun setVocalLevel(level: Float) {
        IosVocalLevel.value = level.coerceIn(0f, 1f)
        vocalLevel.value = IosVocalLevel.value
    }

    override fun hasInstrumental(videoId: String) = false

    override fun remove(videoId: String) {
        val current = status.value[videoId]
        if (current != null && !current.startsWith("Failed") && !current.startsWith("Test passed")) return
        modelTest?.start(
            object : VocalTestReport {
                override fun report(text: String) {
                    status.value = status.value + (videoId to text)
                }
            },
        )
    }

    override fun restore(videoId: String) = Unit
}
