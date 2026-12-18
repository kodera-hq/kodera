package io.kodera.android.calls

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import io.kodera.android.client.VoiceVideoFeed
import io.kodera.android.client.VoiceVideoSource
import io.livekit.android.renderer.TextureViewRenderer
import livekit.org.webrtc.RendererCommon

/**
 * Renders a LiveKit [VoiceVideoFeed] into a lifecycle-managed [TextureViewRenderer].
 *
 * Uses `key(binding.room, binding.track)` + `AndroidView.onRelease` so EGL initialization happens
 * once per `(room, track)` pair and `removeRenderer` + `release()` always run on teardown with
 * zero surface/EGL leaks.
 */
@Composable
internal fun LiveKitVideoSurface(
    engine: LiveKitMediaEngine,
    feed: VoiceVideoFeed,
    isPiP: Boolean,
    modifier: Modifier = Modifier,
) {
    val binding = engine.resolveVideoBinding(feed.key) ?: return
    val mirrored = !isPiP && feed.isMirrored && feed.source == VoiceVideoSource.CAMERA
    val scalingType = if (feed.source == VoiceVideoSource.SCREEN_SHARE) {
        RendererCommon.ScalingType.SCALE_ASPECT_FIT
    } else {
        RendererCommon.ScalingType.SCALE_ASPECT_FILL
    }
    key(binding.room, binding.track) {
        AndroidView(
            modifier = modifier,
            factory = { ctx ->
                TextureViewRenderer(ctx).apply {
                    runCatching { binding.room.initVideoRenderer(this) }
                    setEnableHardwareScaler(true)
                    setScalingType(scalingType)
                    setMirror(mirrored)
                    runCatching { binding.track.addRenderer(this) }
                }
            },
            update = { renderer ->
                renderer.setMirror(mirrored)
                renderer.setScalingType(scalingType)
            },
            onRelease = { renderer ->
                runCatching { binding.track.removeRenderer(renderer) }
                runCatching { renderer.release() }
            },
        )
    }
}
