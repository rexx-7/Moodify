package com.maxrave.simpmusic.ui.component

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import com.maxrave.domain.manager.DataStoreManager
import com.maxrave.domain.mediaservice.handler.MediaPlayerHandler
import com.maxrave.simpmusic.ui.screen.player.content.applemusic.rememberSweepPlayhead
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

private const val KEY = "moodify_beat_vibration"

/** The saved switch: off until turned on in the song menu, then stays on until turned off. */
@Composable
fun rememberBeatVibration(): Pair<Boolean, (Boolean) -> Unit> {
    val store = koinInject<DataStoreManager>()
    val saved by remember(store) { store.getString(KEY) }.collectAsState(null)
    val scope = rememberCoroutineScope()
    return (saved == DataStoreManager.TRUE) to { on ->
        scope.launch { store.putString(KEY, if (on) DataStoreManager.TRUE else DataStoreManager.FALSE) }
    }
}

private const val HIT = 0.35f // how strong the bass pulse must be to count as a beat
private const val MIN_GAP_NS = 180_000_000L

/** Taps the phone on each bass hit, using the same measurement as "pulse to the beat". */
@Composable
fun BeatVibrationEffect(
    mediaId: String?,
    positionMs: Long,
    playing: Boolean,
) {
    val (enabled, _) = rememberBeatVibration()
    if (!enabled || mediaId == null || !playing) return
    val player = koinInject<MediaPlayerHandler>().player
    val playhead = rememberSweepPlayhead(positionMs, running = true)
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(mediaId) {
        var last = 0f
        var lastHit = 0L
        while (true) {
            withFrameNanos { now ->
                val strength = player.bassPulse(mediaId, playhead.value)
                if (strength > HIT && last <= HIT && now - lastHit > MIN_GAP_NS) {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    lastHit = now
                }
                last = strength
            }
        }
    }
}
