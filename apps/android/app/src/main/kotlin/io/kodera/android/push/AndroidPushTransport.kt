package io.kodera.android.push

import android.app.BroadcastOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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

/** Discovered UnifiedPush distributor pinned by both package name and signing-certificate SHA-256 digest. */
data class UnifiedPushDistributorInfo(
    val packageName: String,
    val signingCertSha256: String,
)

interface AndroidPushTransportListener {
    fun onEndpointRegistered(registration: PushEndpointRegistration)
    fun onEndpointUnregistered(reason: String? = null)
    fun onRegistrationFailed(reason: String? = null) {}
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
        val validAppId = NativePushValidation.validateMatrixAppId(appId) ?: return false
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
 * - Distributor hijack prevention: NEVER auto-picks when multiple distributors are installed!
 *   Auto-selects ONLY when `distributors.size == 1`, or reuses an explicitly saved distributor
 *   ONLY when BOTH package name AND signing-certificate SHA-256 digest match in constant time.
 * - Binds every registration to a fresh 256-bit cryptographically random `instanceToken` persisted
 *   in [PushStateStore] (AES-256-GCM sealed, excluded from backup).
 * - Verifies `token` AND pinned distributor signing-cert digest on EVERY incoming broadcast.
 * - Treats `REGISTRATION_FAILED` as a soft failure that keeps any existing working subscription intact.
 * - Sends `org.unifiedpush.android.distributor.MESSAGE_ACK` when an incoming `MESSAGE` carries
 *   a `messageIdentifier` (`id`) extra, and attaches an immutable `PendingIntent` `pi` identity
 *   extra on `REGISTER` broadcasts.
 * - Validates and canonicalizes every `NEW_ENDPOINT` URL with [NativePushValidation.validateAndCanonicalizeUnifiedPushEndpoint]
 *   and Matrix spec `<= 512`-byte pushkey cap.
 */
class UnifiedPushTransport(
    private val context: Context,
    private val stateStore: PushStateStore,
    private val appId: String = NativePushValidation.DEFAULT_APP_ID,
    private val broadcastSender: ((Intent) -> Unit)? = null,
    private val distributorResolver: () -> List<UnifiedPushDistributorInfo> = { discoverDistributors(context) },
    private val random: SecureRandom = SecureRandom(),
    private val registerBroadcastSender: ((Intent, Bundle?) -> Unit)? = null,
) : AndroidPushTransport {
    override val kind: NativePushTransport = NativePushTransport.UNIFIED_PUSH
    @Volatile private var listener: AndroidPushTransportListener? = null

    override fun start(listener: AndroidPushTransportListener) {
        this.listener = listener
    }

    override fun register(): Boolean = registerWithDistributor(preferredPackage = null)

    fun registerWithDistributor(preferredPackage: String?): Boolean {
        val distributors = distributorResolver()
        val currentState = try {
            stateStore.loadStrict()
        } catch (_: Exception) {
            return false
        }
        val selected: UnifiedPushDistributorInfo = when {
            preferredPackage != null -> {
                val match = distributors.firstOrNull { it.packageName == preferredPackage } ?: return false
                // If this package was already pinned, its signing certificate digest MUST still match!
                if (currentState.unifiedPushDistributorPackage == match.packageName &&
                    currentState.unifiedPushDistributorCertSha256 != null &&
                    !constantTimeEquals(currentState.unifiedPushDistributorCertSha256, match.signingCertSha256)
                ) {
                    return false
                }
                match
            }
            currentState.unifiedPushDistributorPackage != null -> {
                val pinnedPkg = currentState.unifiedPushDistributorPackage
                val pinnedCert = currentState.unifiedPushDistributorCertSha256 ?: return false
                distributors.firstOrNull {
                    it.packageName == pinnedPkg && constantTimeEquals(pinnedCert, it.signingCertSha256)
                } ?: return false
            }
            // Never silently auto-pick among multiple installed distributors (prevents hijacker app win).
            distributors.size == 1 -> distributors[0]
            else -> return false
        }

        val switchingDistributor = currentState.unifiedPushDistributorPackage != null &&
            currentState.unifiedPushDistributorPackage != selected.packageName
        val instanceToken = if (switchingDistributor || currentState.unifiedPushInstanceToken == null) {
            generateInstanceToken(random)
        } else {
            currentState.unifiedPushInstanceToken
        }

        try {
            stateStore.update { prev ->
                prev.copy(
                    unifiedPushInstanceToken = instanceToken,
                    unifiedPushDistributorPackage = selected.packageName,
                    unifiedPushDistributorCertSha256 = selected.signingCertSha256,
                )
            }
        } catch (_: Exception) {
            return false
        }

        val appIdentity = PendingIntent.getBroadcast(
            context,
            0,
            Intent(ACTION_DISTRIBUTOR_REGISTER).setPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val registerIntent = Intent(ACTION_DISTRIBUTOR_REGISTER).apply {
            setPackage(selected.packageName)
            putExtra(EXTRA_APPLICATION, context.packageName)
            putExtra(EXTRA_TOKEN, instanceToken)
            putExtra(EXTRA_PENDING_INTENT, appIdentity)
            putStringArrayListExtra(EXTRA_FEATURES, arrayListOf(FEATURE_BYTES_MESSAGE))
        }
        val shareIdentityOptions: Bundle? = if (Build.VERSION.SDK_INT >= 34) {
            BroadcastOptions.makeBasic()
                .setShareIdentityEnabled(true)
                .toBundle()
        } else null
        return runCatching {
            sendRegisterBroadcast(registerIntent, shareIdentityOptions)
            true
        }.getOrDefault(false)
    }

    private fun sendRegisterBroadcast(intent: Intent, options: Bundle?) {
        val explicitRegisterSender = registerBroadcastSender
        if (explicitRegisterSender != null) {
            explicitRegisterSender(intent, options)
            return
        }
        val customSender = broadcastSender
        if (customSender != null) {
            customSender(intent)
            return
        }
        if (Build.VERSION.SDK_INT >= 34 && options != null) {
            context.sendBroadcast(intent, null, options)
        } else {
            context.sendBroadcast(intent)
        }
    }

    private fun sendBroadcastInternal(intent: Intent) {
        val customSender = broadcastSender
        if (customSender != null) {
            customSender(intent)
        } else {
            context.sendBroadcast(intent)
        }
    }

    private fun sendMessageAck(distributorPackage: String, instanceToken: String, messageId: String) {
        val ackIntent = Intent(ACTION_DISTRIBUTOR_MESSAGE_ACK).apply {
            setPackage(distributorPackage)
            putExtra(EXTRA_TOKEN, instanceToken)
            putExtra(EXTRA_MESSAGE_ID, messageId)
        }
        runCatching { sendBroadcastInternal(ackIntent) }
    }

    override fun unregister() {
        val current = stateStore.load()
        val token = current.unifiedPushInstanceToken
        val distributor = current.unifiedPushDistributorPackage
        val pinnedCert = current.unifiedPushDistributorCertSha256
        val hasUnifiedPushState = token != null ||
            distributor != null ||
            pinnedCert != null ||
            current.parsedTransport == NativePushTransport.UNIFIED_PUSH ||
            current.parsedPendingTransport == NativePushTransport.UNIFIED_PUSH
        // Never call stateStore.update when no UnifiedPush state exists (prevents recreating
        // push-state.bin or minting a fresh Keystore key if unregister() is called after wipe()).
        if (!hasUnifiedPushState) return
        // Clear instance token & distributor pin immediately so late broadcasts are rejected.
        runCatching {
            stateStore.update { prev ->
                prev.copy(
                    unifiedPushInstanceToken = null,
                    unifiedPushDistributorPackage = null,
                    unifiedPushDistributorCertSha256 = null,
                    activeTransport = if (prev.parsedTransport == NativePushTransport.UNIFIED_PUSH) null else prev.activeTransport,
                    activePushkey = if (prev.parsedTransport == NativePushTransport.UNIFIED_PUSH) null else prev.activePushkey,
                    pendingTransport = if (prev.parsedPendingTransport == NativePushTransport.UNIFIED_PUSH) null else prev.pendingTransport,
                    pendingEndpoint = if (prev.parsedPendingTransport == NativePushTransport.UNIFIED_PUSH) null else prev.pendingEndpoint,
                )
            }
        }
        if (token != null && distributor != null && pinnedCert != null) {
            val stillTrusted = distributorResolver().any {
                it.packageName == distributor && constantTimeEquals(pinnedCert, it.signingCertSha256)
            }
            if (stillTrusted) {
                val unregisterIntent = Intent(ACTION_DISTRIBUTOR_UNREGISTER).apply {
                    setPackage(distributor)
                    putExtra(EXTRA_TOKEN, token)
                }
                runCatching { sendBroadcastInternal(unregisterIntent) }
            }
        }
    }

    override fun stop() {
        listener = null
    }

    /**
     * Validates and dispatches an incoming UnifiedPush v2 connector broadcast.
     * Verifies:
     * 1. Allowlisted UnifiedPush v2 connector action.
     * 2. Constant-time match of secret `instanceToken`.
     * 3. Pinned distributor package + signing-certificate SHA-256 digest still match.
     * 4. Strict endpoint canonicalization & Matrix 512-byte cap (`NEW_ENDPOINT`) or strict DEC-3 (`MESSAGE`).
     */
    fun handleBroadcast(intent: Intent?): Boolean {
        val action = intent?.action ?: return false
        if (action !in CONNECTOR_ACTIONS) return false
        val incomingToken = intent.getStringExtra(EXTRA_TOKEN) ?: return false
        val currentState = try {
            stateStore.loadStrict()
        } catch (_: Exception) {
            return false
        }
        val expectedToken = currentState.unifiedPushInstanceToken ?: return false
        if (!constantTimeEquals(expectedToken, incomingToken)) return false
        val pinnedPkg = currentState.unifiedPushDistributorPackage ?: return false
        val pinnedCert = currentState.unifiedPushDistributorCertSha256 ?: return false
        val verifiedDistributor = distributorResolver().firstOrNull {
            it.packageName == pinnedPkg && constantTimeEquals(pinnedCert, it.signingCertSha256)
        } ?: return false

        return when (action) {
            ACTION_NEW_ENDPOINT -> {
                val rawEndpoint = intent.getStringExtra(EXTRA_ENDPOINT) ?: return false
                val canonical = NativePushValidation.validateAndCanonicalizeUnifiedPushEndpoint(rawEndpoint)
                    ?.let(NativePushValidation::validateMatrixPushkey)
                    ?: return false
                val validAppId = NativePushValidation.validateMatrixAppId(appId) ?: return false
                // Persist pendingTransport/pendingEndpoint FIRST; if durable persistence fails, do NOT send
                // MESSAGE_ACK and do NOT invoke the listener so the distributor can redeliver cleanly.
                val persisted = runCatching {
                    stateStore.update { prev ->
                        prev.copy(
                            pendingTransport = NativePushTransport.UNIFIED_PUSH.wireValue,
                            pendingEndpoint = canonical,
                            pendingUnregister = false,
                            activeAppId = validAppId,
                        )
                    }
                }.isSuccess
                if (!persisted) return false
                // Acknowledge NEW_ENDPOINT only after durable persistence succeeded so endpoints are not pruned.
                extractMessageId(intent)?.let { msgId ->
                    sendMessageAck(verifiedDistributor.packageName, expectedToken, msgId)
                }
                listener?.onEndpointRegistered(PushEndpointRegistration.UnifiedPush(canonical, validAppId))
                true
            }
            ACTION_MESSAGE -> {
                val bytes = extractMessageBytes(intent) ?: return false
                val wakeup = Dec3PushWakeupParser.parseUnifiedPushBytes(bytes) ?: return false
                extractMessageId(intent)?.let { msgId ->
                    sendMessageAck(verifiedDistributor.packageName, expectedToken, msgId)
                }
                listener?.onWakeupReceived(wakeup)
                true
            }
            ACTION_UNREGISTERED -> {
                runCatching {
                    stateStore.update { prev ->
                        prev.copy(
                            unifiedPushInstanceToken = null,
                            pendingTransport = null,
                            pendingEndpoint = null,
                            pendingUnregister = true,
                        )
                    }
                }
                listener?.onEndpointUnregistered("distributor-unregistered")
                true
            }
            ACTION_REGISTRATION_FAILED -> {
                // Soft failure: preserve any existing working subscription and instanceToken!
                val reason = intent.getStringExtra(EXTRA_MESSAGE)?.take(128) ?: "registration-failed"
                listener?.onRegistrationFailed(reason)
                true
            }
            else -> false
        }
    }

    companion object {
        const val ACTION_DISTRIBUTOR_REGISTER: String = "org.unifiedpush.android.distributor.REGISTER"
        const val ACTION_DISTRIBUTOR_UNREGISTER: String = "org.unifiedpush.android.distributor.UNREGISTER"
        const val ACTION_DISTRIBUTOR_MESSAGE_ACK: String = "org.unifiedpush.android.distributor.MESSAGE_ACK"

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
        const val EXTRA_PENDING_INTENT: String = "pi"
        const val EXTRA_ENDPOINT: String = "endpoint"
        const val EXTRA_MESSAGE: String = "message"
        const val EXTRA_BYTES_MESSAGE: String = "bytesMessage"
        const val EXTRA_MESSAGE_ID: String = "id"
        const val EXTRA_MESSAGE_IDENTIFIER: String = "messageIdentifier"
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

        fun extractMessageId(intent: Intent): String? {
            val raw = intent.getStringExtra(EXTRA_MESSAGE_ID)
                ?: intent.getStringExtra(EXTRA_MESSAGE_IDENTIFIER)
                ?: return null
            return raw.takeIf { it.length in 1..128 && it.all { c -> c.code in 0x21..0x7E } }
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

        fun signingCertificateSha256(context: Context, packageName: String): String? {
            return runCatching {
                val pm = context.packageManager
                val rawSignatures: Array<android.content.pm.Signature>? = if (Build.VERSION.SDK_INT >= 28) {
                    val info = if (Build.VERSION.SDK_INT >= 33) {
                        pm.getPackageInfo(
                            packageName,
                            PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                    }
                    val signingInfo = info.signingInfo ?: return null
                    if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners
                    else signingInfo.signingCertificateHistory
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures
                }
                val digests = rawSignatures.orEmpty()
                    .map { sig ->
                        MessageDigest.getInstance("SHA-256")
                            .digest(sig.toByteArray())
                            .joinToString("") { "%02x".format(it) }
                    }
                    .distinct()
                    .sorted()
                if (digests.isEmpty()) return null
                if (digests.size == 1) digests[0]
                else MessageDigest.getInstance("SHA-256")
                    .digest(digests.joinToString("|").toByteArray(Charsets.US_ASCII))
                    .joinToString("") { "%02x".format(it) }
            }.getOrNull()
        }

        fun discoverDistributors(context: Context): List<UnifiedPushDistributorInfo> {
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
                .mapNotNull { pkg ->
                    val cert = signingCertificateSha256(context, pkg) ?: return@mapNotNull null
                    UnifiedPushDistributorInfo(packageName = pkg, signingCertSha256 = cert)
                }
        }
    }
}
