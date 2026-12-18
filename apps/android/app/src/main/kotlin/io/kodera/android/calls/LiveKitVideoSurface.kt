package io.kodera.android.calls

import android.content.Context
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import io.kodera.android.client.VoiceVideoFeed
import io.kodera.android.client.VoiceVideoSource
import io.livekit.android.renderer.TextureViewRenderer
import livekit.org.webrtc.RendererCommon

/**
 * Abstraction over renderer creation/attach/update/release so Compose lifecycle transitions
 * (same-SID track replacement, PiP mirroring toggles, teardown) are directly unit-testable.
 */
internal interface VideoRendererLifecycleAdapter<V : View, B> {
    fun createAndAttach(context: Context, binding: B, mirrored: Boolean, fitInside: Boolean): V
    fun update(view: V, mirrored: Boolean, fitInside: Boolean)
    fun detachAndRelease(view: V, binding: B)
}

internal object LiveKitTextureRendererAdapter : VideoRendererLifecycleAdapter<TextureViewRenderer, LiveKitVideoBinding> {
    override fun createAndAttach(
        context: Context,
        binding: LiveKitVideoBinding,
        mirrored: Boolean,
        fitInside: Boolean,
    ): TextureViewRenderer = TextureViewRenderer(context).apply {
        runCatching { binding.room.initVideoRenderer(this) }
        setEnableHardwareScaler(true)
        setScalingType(
            if (fitInside) RendererCommon.ScalingType.SCALE_ASPECT_FIT
            else RendererCommon.ScalingType.SCALE_ASPECT_FILL
        )
        setMirror(mirrored)
        runCatching { binding.track.addRenderer(this) }
    }

    override fun update(view: TextureViewRenderer, mirrored: Boolean, fitInside: Boolean) {
        view.setMirror(mirrored)
        view.setScalingType(
            if (fitInside) RendererCommon.ScalingType.SCALE_ASPECT_FIT
            else RendererCommon.ScalingType.SCALE_ASPECT_FILL
        )
    }

    override fun detachAndRelease(view: TextureViewRenderer, binding: LiveKitVideoBinding) {
        runCatching { binding.track.removeRenderer(view) }
        runCatching { view.release() }
    }
}

@Composable
internal fun <V : View, B> KeyedVideoSurfaceHost(
    connectionId: Long,
    identityToken: Int,
    binding: B,
    mirrored: Boolean,
    fitInside: Boolean,
    adapter: VideoRendererLifecycleAdapter<V, B>,
    modifier: Modifier = Modifier,
) {
    key(connectionId, identityToken) {
        AndroidView(
            modifier = modifier,
            factory = { ctx -> adapter.createAndAttach(ctx, binding, mirrored, fitInside) },
            update = { view -> adapter.update(view, mirrored, fitInside) },
            onRelease = { view -> adapter.detachAndRelease(view, binding) },
        )
    }
}

/**
 * Renders a LiveKit [VoiceVideoFeed] into a lifecycle-managed [TextureViewRenderer] backed by
 * [LiveKitMediaEngine.videoBindings]'s atomic immutable snapshot flow.
 *
 * Keying on `(binding.connectionId, binding.identityToken)` ensures same-SID track replacements
 * cleanly detach & release the prior renderer before initializing and attaching the new one, while
 * mirror/scaling transitions (e.g. grid <-> spotlight or PiP) update in place without EGL teardown.
 */
@Composable
internal fun LiveKitVideoSurface(
    engine: LiveKitMediaEngine,
    feed: VoiceVideoFeed,
    mirrored: Boolean,
    modifier: Modifier = Modifier,
) {
    val snapshot by engine.videoBindings.collectAsState()
    val binding = snapshot.tracksByKey[feed.key] ?: return
    val fitInside = feed.source == VoiceVideoSource.SCREEN_SHARE
    KeyedVideoSurfaceHost(
        connectionId = binding.connectionId,
        identityToken = binding.identityToken,
        binding = binding,
        mirrored = mirrored && feed.source == VoiceVideoSource.CAMERA,
        fitInside = fitInside,
        adapter = LiveKitTextureRendererAdapter,
        modifier = modifier,
    )
}
