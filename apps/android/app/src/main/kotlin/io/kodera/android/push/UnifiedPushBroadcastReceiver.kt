package io.kodera.android.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.kodera.android.auth.SessionStorage
import io.kodera.android.client.Dec3WakeupPayload
import java.util.concurrent.atomic.AtomicReference

/**
 * Process-wide hook bridging [UnifiedPushBroadcastReceiver] (which Android can instantiate in a
 * cold background process) to the active [SessionController] when alive, or to a zero-vault
 * fail-closed [PushNotificationDisplayer] when woken in the background.
 */
internal object PushRuntimeBridge {
    val foregroundTracker = ForegroundConversationTracker()
    private val activeReceiverHandler = AtomicReference<((Intent) -> Boolean)?>(null)

    fun attach(handler: (Intent) -> Boolean) {
        activeReceiverHandler.set(handler)
    }

    fun detach(handler: (Intent) -> Boolean) {
        activeReceiverHandler.compareAndSet(handler, null)
    }

    fun onUnifiedPushBroadcast(context: Context, intent: Intent?): Boolean {
        if (intent == null || intent.action !in UnifiedPushTransport.CONNECTOR_ACTIONS) return false
        activeReceiverHandler.get()?.let { liveHandler ->
            return liveHandler(intent)
        }
        // Cold-process background fallback: verify constant-time instanceToken against sealed
        // PushStateStore and display strict DEC-3 fail-closed notification with zero vault/FFI access.
        val appContext = context.applicationContext ?: context
        val stateStore = SessionStorage.pushStateStore(appContext)
        val displayer = PushNotificationDisplayer(appContext, foregroundTracker)
        val coldTransport = UnifiedPushTransport(appContext, stateStore)
        coldTransport.start(object : AndroidPushTransportListener {
            override fun onEndpointRegistered(registration: PushEndpointRegistration) {
                stateStore.update { prev ->
                    prev.copy(
                        activeTransport = registration.transport.wireValue,
                        activePushkey = registration.pushkey,
                        activeAppId = registration.appId,
                    )
                }
            }

            override fun onEndpointUnregistered(reason: String?) = Unit

            override fun onWakeupReceived(wakeup: Dec3WakeupPayload) {
                val hint = wakeup.roomId?.let { stateStore.load().roomDirectory[it] }
                displayer.displayWakeup(wakeup, hint)
            }
        })
        return coldTransport.handleBroadcast(intent)
    }
}

/**
 * Exported UnifiedPush v2 connector receiver.
 *
 * Security:
 * - Admits ONLY the 4 standard UnifiedPush v2 connector actions (`MESSAGE`, `NEW_ENDPOINT`,
 *   `REGISTRATION_FAILED`, `UNREGISTERED`).
 * - Every broadcast is authenticated by constant-time verification of the secret per-registration
 *   `token` inside [UnifiedPushTransport.handleBroadcast]; unauthenticated or malformed broadcasts
 *   are silently dropped.
 */
class UnifiedPushBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return
        PushRuntimeBridge.onUnifiedPushBroadcast(context, intent)
    }
}
