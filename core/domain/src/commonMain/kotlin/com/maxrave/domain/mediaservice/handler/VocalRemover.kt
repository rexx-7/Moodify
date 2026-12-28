package com.maxrave.domain.mediaservice.handler

import kotlinx.coroutines.flow.StateFlow

interface VocalRemover {
    /** Progress text per video id while a song is being processed, or an error. */
    val status: StateFlow<Map<String, String>>

    val supportsAi: Boolean get() = true

    val aiLabel: String get() = "Prepare AI vocals (first use downloads about 160 MB)"

    val vocalLevel: StateFlow<Float>

    fun setVocalLevel(level: Float)

    fun hasInstrumental(videoId: String): Boolean

    fun remove(videoId: String)

    fun restore(videoId: String)
}
