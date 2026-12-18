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
 * fail-closed [PushNotificationDisplayer] + durable pending-transition recorder when woken cold.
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

    fun onUnifiedPushBroadcast(
        context: Context,
        intent: Intent?,
        stateStoreOverride: PushStateStore? = null,
        displayerOverride: PushNotificationDisplayer? = null,
        distributorResolverOverride: (() -> List<UnifiedPushDistributorInfo>)? = null,
    ): Boolean {
        if (intent == null || intent.action !in UnifiedPushTransport.CONNECTOR_ACTIONS) return false
        if (stateStoreOverride == null && displayerOverride == null && distributorResolverOverride == null) {
            activeReceiverHandler.get()?.let { liveHandler ->
                return liveHandler(intent)
            }
        }
        // Cold-process background fallback:
        // - Verifies constant-time instanceToken + pinned distributor signing-cert digest.
        // - Persists pending NEW_ENDPOINT / UNREGISTERED transitions durably for next SignedIn reconciliation.
        // - Drops MESSAGE wakeups fail-closed when signedInActive is false.
        // - Displays strict DEC-3 fail-closed notification with zero vault/FFI access and HMAC tap signing.
        val appContext = context.applicationContext ?: context
        val stateStore = stateStoreOverride ?: SessionStorage.pushStateStore(appContext)
        val displayer = displayerOverride ?: PushNotificationDisplayer(
            context = appContext,
            foregroundTracker = foregroundTracker,
            tapHmacKeyProvider = { stateStore.getOrCreateTapHmacKey() },
        )
        val coldTransport = UnifiedPushTransport(
            context = appContext,
            stateStore = stateStore,
            distributorResolver = distributorResolverOverride ?: { UnifiedPushTransport.discoverDistributors(appContext) },
        )
        coldTransport.start(object : AndroidPushTransportListener {
            override fun onEndpointRegistered(registration: PushEndpointRegistration) {
                runCatching {
                    stateStore.update { prev ->
                        prev.copy(
                            pendingTransport = registration.transport.wireValue,
                            pendingEndpoint = registration.pushkey,
                            pendingUnregister = false,
                        )
                    }
                }
            }

            override fun onEndpointUnregistered(reason: String?) {
                runCatching {
                    stateStore.update { prev ->
                        prev.copy(
                            pendingTransport = null,
                            pendingEndpoint = null,
                            pendingUnregister = true,
                        )
                    }
                }
            }

            override fun onRegistrationFailed(reason: String?) = Unit

            override fun onWakeupReceived(wakeup: Dec3WakeupPayload) {
                val state = try {
                    stateStore.loadStrict()
                } catch (_: Exception) {
                    return
                }
                if (!state.signedInActive) return
                val hint = wakeup.roomId?.let { state.roomDirectory[it] }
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
 *   `token` AND pinned distributor signing-certificate digest inside [UnifiedPushTransport.handleBroadcast].
 */
class UnifiedPushBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return
        PushRuntimeBridge.onUnifiedPushBroadcast(context, intent)
    }
}
