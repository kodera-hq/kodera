package io.kodera.android.push

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import io.kodera.android.client.Dec3PushWakeupParser
import io.kodera.android.client.Dec3WakeupPayload
import io.kodera.android.client.NativePushSubscriptionPayload
import io.kodera.android.client.NativePushTransport
import io.kodera.android.client.NativePushValidation
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Validated push registration emitted by an [AndroidPushTransport]. */
sealed interface PushEndpointRegistration {
    val transport: NativePushTransport
    val appId: String
    val pushkey: String

    fun toCorePayload(): NativePushSubscriptionPayload

    data class UnifiedPush(
        val canonicalEndpoint: String,
        override val appId: String = NativePushValidation.DEFAULT_APP_ID,
    ) : PushEndpointRegistration {
        override val transport: NativePushTransport = NativePushTransport.UNIFIED_PUSH
        override val pushkey: String get() = canonicalEndpoint

        override fun toCorePayload(): NativePushSubscriptionPayload =
            NativePushSubscriptionPayload.UnifiedPush(canonicalEndpoint, appId)
    }

    data class Fcm(
        val token: String,
        override val appId: String = NativePushValidation.DEFAULT_APP_ID,
    ) : PushEndpointRegistration {
        override val transport: NativePushTransport = NativePushTransport.FCM
        override val pushkey: String get() = token

        override fun toCorePayload(): NativePushSubscriptionPayload =
            NativePushSubscriptionPayload.Fcm(token, appId)
    }
}

interface AndroidPushTransportListener {
    fun onEndpointRegistered(registration: PushEndpointRegistration)
    fun onEndpointUnregistered(reason: String? = null)
    fun onWakeupReceived(wakeup: Dec3WakeupPayload)
}

/** Zero-GMS pluggable push transport abstraction (native UnifiedPush + optional FCM bridge seam). */
interface AndroidPushTransport {
    val kind: NativePushTransport
    fun start(listener: AndroidPushTransportListener)
    fun register(): Boolean
    fun unregister()
    fun stop()
}

/**
 * Optional zero-dependency bridge seam for future Play-flavor FCM integration.
 * The default [NoOp] implementation keeps the codebase strictly free of GMS and Firebase libraries.
 */
interface FcmTokenBridge {
    val isAvailable: Boolean get() = false

    fun attachReceiver(
        onToken: (String) -> Unit,
        onDataMessage: (data: Map<String, String>, hasNotificationBlock: Boolean) -> Boolean,
    ) {}

    fun detachReceiver() {}
    fun requestToken(onResult: (String?) -> Unit) { onResult(null) }
    fun deleteToken() {}

    object NoOp : FcmTokenBridge
}

/**
 * [AndroidPushTransport] adapter over [FcmTokenBridge].
 * Enforces strict FCM token validation and strict DEC-3 data-only wakeup parsing (rejecting any
 * FCM `notification` block or cleartext key).
 */
class FcmBridgePushTransport(
    private val bridge: FcmTokenBridge = FcmTokenBridge.NoOp,
    private val appId: String = NativePushValidation.DEFAULT_APP_ID,
) : AndroidPushTransport {
    override val kind: NativePushTransport = NativePushTransport.FCM
    @Volatile private var listener: AndroidPushTransportListener? = null

    override fun start(listener: AndroidPushTransportListener) {
        this.listener = listener
        bridge.attachReceiver(
            onToken = ::handleToken,
            onDataMessage = ::handleDataMessage,
        )
    }

    override fun register(): Boolean {
        if (!bridge.isAvailable) return false
        bridge.requestToken { raw ->
            if (raw != null) handleToken(raw)
        }
        return true
    }

    override fun unregister() {
        if (bridge.isAvailable) {
            bridge.deleteToken()
        }
        listener?.onEndpointUnregistered("fcm-unregistered")
    }

    override fun stop() {
        bridge.detachReceiver()
        listener = null
    }

    internal fun handleToken(rawToken: String): Boolean {
        val validated = NativePushValidation.validateFcmToken(rawToken) ?: return false
        val validAppId = NativePushValidation.validateAppId(appId) ?: return false
        listener?.onEndpointRegistered(PushEndpointRegistration.Fcm(validated, validAppId))
        return true
    }

    internal fun handleDataMessage(
        data: Map<String, String>,
        hasNotificationBlock: Boolean = false,
    ): Boolean {
        val wakeup = Dec3PushWakeupParser.parseFcmData(data, hasNotificationBlock) ?: return false
        listener?.onWakeupReceived(wakeup)
        return true
    }
}

/**
 * Native zero-dependency UnifiedPush v2 connector transport.
 *
 * Security invariants:
 * - Binds every registration to a fresh 256-bit cryptographically random `instanceToken` persisted
 *   in [PushStateStore] (AES-256-GCM sealed, excluded from backup).
 * - Verifies `token` in constant time (`MessageDigest.isEqual`) on EVERY incoming broadcast so
 *   untrusted third-party apps cannot spoof endpoints, unregister Kodera, or inject wakeups.
 * - Validates and canonicalizes every `NEW_ENDPOINT` URL with [NativePushValidation.validateAndCanonicalizeUnifiedPushEndpoint].
 * - Parses every `MESSAGE` payload strictly with [Dec3PushWakeupParser.parseUnifiedPushBytes].
 */
class UnifiedPushTransport(
    private val context: Context,
    private val stateStore: PushStateStore,
    private val appId: String = NativePushValidation.DEFAULT_APP_ID,
    private val broadcastSender: (Intent) -> Unit = { context.sendBroadcast(it) },
    private val distributorResolver: () -> List<String> = { discoverDistributors(context) },
    private val random: SecureRandom = SecureRandom(),
) : AndroidPushTransport {
    override val kind: NativePushTransport = NativePushTransport.UNIFIED_PUSH
    @Volatile private var listener: AndroidPushTransportListener? = null

    override fun start(listener: AndroidPushTransportListener) {
        this.listener = listener
    }

    override fun register(): Boolean = registerWithDistributor(preferredPackage = null)

    fun registerWithDistributor(preferredPackage: String?): Boolean {
        val distributors = distributorResolver()
        val selected = preferredPackage?.takeIf { it in distributors }
            ?: stateStore.load().unifiedPushDistributorPackage?.takeIf { it in distributors }
            ?: distributors.firstOrNull()
            ?: return false
        val currentState = stateStore.load()
        val instanceToken = currentState.unifiedPushInstanceToken ?: generateInstanceToken(random)
        stateStore.update { prev ->
            prev.copy(
                unifiedPushInstanceToken = instanceToken,
                unifiedPushDistributorPackage = selected,
            )
        }
        val registerIntent = Intent(ACTION_DISTRIBUTOR_REGISTER).apply {
            setPackage(selected)
            putExtra(EXTRA_APPLICATION, context.packageName)
            putExtra(EXTRA_TOKEN, instanceToken)
            putStringArrayListExtra(EXTRA_FEATURES, arrayListOf(FEATURE_BYTES_MESSAGE))
        }
        return runCatching {
            broadcastSender(registerIntent)
            true
        }.getOrDefault(false)
    }

    override fun unregister() {
        val current = stateStore.load()
        val token = current.unifiedPushInstanceToken
        val distributor = current.unifiedPushDistributorPackage
        // Rotate/clear instance token immediately so any late distributor broadcast is ignored.
        stateStore.update { prev ->
            prev.copy(
                unifiedPushInstanceToken = null,
                unifiedPushDistributorPackage = null,
                activeTransport = if (prev.parsedTransport == NativePushTransport.UNIFIED_PUSH) null else prev.activeTransport,
                activePushkey = if (prev.parsedTransport == NativePushTransport.UNIFIED_PUSH) null else prev.activePushkey,
            )
        }
        if (token != null && distributor != null) {
            val unregisterIntent = Intent(ACTION_DISTRIBUTOR_UNREGISTER).apply {
                setPackage(distributor)
                putExtra(EXTRA_TOKEN, token)
            }
            runCatching { broadcastSender(unregisterIntent) }
        }
    }

    override fun stop() {
        listener = null
    }

    /**
     * Validates and dispatches an incoming UnifiedPush v2 connector broadcast.
     * Returns `true` only when the action is allowlisted, `token` matches the persisted
     * `instanceToken` in constant time, and the payload passes strict validation.
     */
    fun handleBroadcast(intent: Intent?): Boolean {
        val action = intent?.action ?: return false
        if (action !in CONNECTOR_ACTIONS) return false
        val incomingToken = intent.getStringExtra(EXTRA_TOKEN) ?: return false
        val expectedToken = stateStore.load().unifiedPushInstanceToken ?: return false
        if (!constantTimeEquals(expectedToken, incomingToken)) return false

        return when (action) {
            ACTION_NEW_ENDPOINT -> {
                val rawEndpoint = intent.getStringExtra(EXTRA_ENDPOINT) ?: return false
                val canonical = NativePushValidation.validateAndCanonicalizeUnifiedPushEndpoint(rawEndpoint)
                    ?: return false
                val validAppId = NativePushValidation.validateAppId(appId) ?: return false
                listener?.onEndpointRegistered(PushEndpointRegistration.UnifiedPush(canonical, validAppId))
                true
            }
            ACTION_MESSAGE -> {
                val bytes = extractMessageBytes(intent) ?: return false
                val wakeup = Dec3PushWakeupParser.parseUnifiedPushBytes(bytes) ?: return false
                listener?.onWakeupReceived(wakeup)
                true
            }
            ACTION_UNREGISTERED -> {
                // Rotate/clear instance token so a spoofed/stale endpoint is never reused.
                stateStore.update { prev ->
                    prev.copy(
                        unifiedPushInstanceToken = null,
                        activeTransport = if (prev.parsedTransport == NativePushTransport.UNIFIED_PUSH) null else prev.activeTransport,
                        activePushkey = if (prev.parsedTransport == NativePushTransport.UNIFIED_PUSH) null else prev.activePushkey,
                    )
                }
                listener?.onEndpointUnregistered("distributor-unregistered")
                true
            }
            ACTION_REGISTRATION_FAILED -> {
                val reason = intent.getStringExtra(EXTRA_MESSAGE)?.take(128) ?: "registration-failed"
                listener?.onEndpointUnregistered(reason)
                true
            }
            else -> false
        }
    }

    companion object {
        const val ACTION_DISTRIBUTOR_REGISTER: String = "org.unifiedpush.android.distributor.REGISTER"
        const val ACTION_DISTRIBUTOR_UNREGISTER: String = "org.unifiedpush.android.distributor.UNREGISTER"

        const val ACTION_MESSAGE: String = "org.unifiedpush.android.connector.MESSAGE"
        const val ACTION_NEW_ENDPOINT: String = "org.unifiedpush.android.connector.NEW_ENDPOINT"
        const val ACTION_REGISTRATION_FAILED: String = "org.unifiedpush.android.connector.REGISTRATION_FAILED"
        const val ACTION_UNREGISTERED: String = "org.unifiedpush.android.connector.UNREGISTERED"

        val CONNECTOR_ACTIONS: Set<String> = setOf(
            ACTION_MESSAGE,
            ACTION_NEW_ENDPOINT,
            ACTION_REGISTRATION_FAILED,
            ACTION_UNREGISTERED,
        )

        const val EXTRA_APPLICATION: String = "application"
        const val EXTRA_TOKEN: String = "token"
        const val EXTRA_ENDPOINT: String = "endpoint"
        const val EXTRA_MESSAGE: String = "message"
        const val EXTRA_BYTES_MESSAGE: String = "bytesMessage"
        const val EXTRA_FEATURES: String = "features"
        const val FEATURE_BYTES_MESSAGE: String = "org.unifiedpush.android.distributor.feature.BYTES_MESSAGE"

        fun generateInstanceToken(random: SecureRandom = SecureRandom()): String {
            val bytes = ByteArray(32)
            random.nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        fun constantTimeEquals(expected: String, actual: String): Boolean {
            if (expected.isEmpty() || actual.isEmpty()) return false
            return MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                actual.toByteArray(Charsets.UTF_8),
            )
        }

        fun extractMessageBytes(intent: Intent): ByteArray? {
            val rawBytes = intent.getByteArrayExtra(EXTRA_BYTES_MESSAGE)
            if (rawBytes != null) {
                return rawBytes.takeIf { it.isNotEmpty() && it.size <= Dec3PushWakeupParser.MAX_WAKEUP_BYTES }
            }
            val rawString = intent.getStringExtra(EXTRA_MESSAGE) ?: return null
            if (rawString.length > Dec3PushWakeupParser.MAX_WAKEUP_BYTES) return null
            val utf8 = rawString.toByteArray(Charsets.UTF_8)
            return utf8.takeIf { it.isNotEmpty() && it.size <= Dec3PushWakeupParser.MAX_WAKEUP_BYTES }
        }

        fun discoverDistributors(context: Context): List<String> {
            val queryIntent = Intent(ACTION_DISTRIBUTOR_REGISTER)
            val resolved = if (Build.VERSION.SDK_INT >= 33) {
                context.packageManager.queryBroadcastReceivers(
                    queryIntent,
                    PackageManager.ResolveInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.queryBroadcastReceivers(queryIntent, 0)
            }
            return resolved
                .mapNotNull { it.activityInfo?.packageName }
                .filter { it.isNotBlank() && it != context.packageName }
                .distinct()
                .sorted()
        }
    }
}
