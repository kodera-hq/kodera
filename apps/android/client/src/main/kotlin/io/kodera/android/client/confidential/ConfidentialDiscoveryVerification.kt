package io.kodera.android.client.confidential

import io.kodera.android.domain.Ed25519Primitive
import io.kodera.android.domain.PlatformOrBundledEd25519
import io.kodera.android.domain.TrustPolicy
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Verifies every discovered verification bundle locally using Ed25519 without trusting server claims.
 *
 * For every device in [discovery.deviceIds]:
 * 1. Absent bundle -> [ConfidentialDeviceVerificationState.MISSING].
 * 2. Duplicate bundle, malformed/non-canonical base64, non-32-byte keys, non-64-byte signatures,
 *    `masterKey == selfSigningKey`, key reuse against `signingKey`, or `bundle.signingKey != roster.signingKey`
 *    (when [roster] is non-empty) -> [ConfidentialDeviceVerificationState.INVALID].
 * 3. Verifies both Ed25519 signatures locally over compact sorted canonical JSON statements:
 *    - `purpose: "self-signing-key"` signed by `masterKey`
 *    - `purpose: "device-verification"` signed by `selfSigningKey`
 * 4. Valid bundle -> [ConfidentialDeviceVerificationState.SIGNED] with computed 8x4 `securityCode`.
 */
fun verifyDiscoveredDevices(
    organisationId: String,
    discovery: ConfidentialRoomDiscovery,
    roster: List<ConfidentialRosterEntry> = emptyList(),
    verifier: Ed25519Primitive = PlatformOrBundledEd25519(),
): List<ConfidentialDiscoveredDevice> {
    if (!TrustPolicy.canonicalNonNilUUID(organisationId)) {
        throw ConfidentialSigningException(ConfidentialSigningError.INVALID_INPUT)
    }
    val bundlesByDevice = LinkedHashMap<String, ConfidentialVerificationBundleEntry>(discovery.verificationBundles.size)
    val duplicateBundleDevices = HashSet<String>()
    for (bundle in discovery.verificationBundles) {
        if (bundlesByDevice.put(bundle.deviceId, bundle) != null) {
            duplicateBundleDevices.add(bundle.deviceId)
        }
    }

    val enforceRoster = roster.isNotEmpty()
    val rosterByDevice = LinkedHashMap<String, ConfidentialRosterEntry>(roster.size)
    val duplicateRosterDevices = HashSet<String>()
    for (entry in roster) {
        if (rosterByDevice.put(entry.deviceId, entry) != null) {
            duplicateRosterDevices.add(entry.deviceId)
        }
    }

    return discovery.deviceIds.map { deviceId ->
        val bundle = bundlesByDevice[deviceId]
        if (bundle == null) {
            return@map ConfidentialDiscoveredDevice(
                deviceId = deviceId,
                state = ConfidentialDeviceVerificationState.MISSING,
                signingKey = null,
                masterKey = null,
                revision = null,
                securityCode = null,
            )
        }
        if (deviceId in duplicateBundleDevices || deviceId in duplicateRosterDevices) {
            return@map invalidDiscoveredDevice(deviceId, bundle.revision)
        }
        verifySingleBundle(
            organisationId = organisationId,
            deviceId = deviceId,
            bundle = bundle,
            rosterEntry = if (enforceRoster) rosterByDevice[deviceId] else null,
            enforceRoster = enforceRoster,
            verifier = verifier,
        )
    }
}

private fun invalidDiscoveredDevice(deviceId: String, revision: Long?): ConfidentialDiscoveredDevice =
    ConfidentialDiscoveredDevice(
        deviceId = deviceId,
        state = ConfidentialDeviceVerificationState.INVALID,
        signingKey = null,
        masterKey = null,
        revision = revision,
        securityCode = null,
    )

private fun verifySingleBundle(
    organisationId: String,
    deviceId: String,
    bundle: ConfidentialVerificationBundleEntry,
    rosterEntry: ConfidentialRosterEntry?,
    enforceRoster: Boolean,
    verifier: Ed25519Primitive,
): ConfidentialDiscoveredDevice {
    if (bundle.deviceId != deviceId ||
        !TrustPolicy.canonicalNonNilUUID(deviceId) ||
        !TrustPolicy.canonicalNonNilUUID(bundle.membershipId) ||
        bundle.revision !in 1L..CONFIDENTIAL_MAX_SAFE_INTEGER
    ) {
        return invalidDiscoveredDevice(deviceId, bundle.revision)
    }

    val masterKey = decodeCanonicalExact(bundle.masterKey, 32) ?: return invalidDiscoveredDevice(deviceId, bundle.revision)
    val selfSigningKey = decodeCanonicalExact(bundle.selfSigningKey, 32) ?: return invalidDiscoveredDevice(deviceId, bundle.revision)
    val signingKey = decodeCanonicalExact(bundle.signingKey, 32) ?: return invalidDiscoveredDevice(deviceId, bundle.revision)
    val crossSig = decodeCanonicalExact(bundle.crossSigningSignature, 64) ?: return invalidDiscoveredDevice(deviceId, bundle.revision)
    val deviceSig = decodeCanonicalExact(bundle.deviceSignature, 64) ?: return invalidDiscoveredDevice(deviceId, bundle.revision)

    // Reject key reuse matching Web parity (`confidential-discovery-http.ts`): masterKey MUST differ from selfSigningKey.
    if (MessageDigest.isEqual(masterKey, selfSigningKey)) {
        return invalidDiscoveredDevice(deviceId, bundle.revision)
    }

    if (enforceRoster) {
        val expectedRoster = rosterEntry ?: return invalidDiscoveredDevice(deviceId, bundle.revision)
        if (!MessageDigest.isEqual(signingKey, expectedRoster.publicKey) ||
            bundle.signingKey != expectedRoster.signingKey
        ) {
            return invalidDiscoveredDevice(deviceId, bundle.revision)
        }
    }

    val scope = ConfidentialRelayScope(organisationId, bundle.membershipId)
    val crossStatement = try {
        ConfidentialRelayRequestSigner.buildVerificationStatement(
            scope = scope,
            deviceId = deviceId,
            revision = bundle.revision,
            masterKey = masterKey,
            selfSigningKey = selfSigningKey,
            signingKey = signingKey,
            purpose = "self-signing-key",
        )
    } catch (_: ConfidentialSigningException) {
        return invalidDiscoveredDevice(deviceId, bundle.revision)
    }

    val deviceStatement = try {
        ConfidentialRelayRequestSigner.buildVerificationStatement(
            scope = scope,
            deviceId = deviceId,
            revision = bundle.revision,
            masterKey = masterKey,
            selfSigningKey = selfSigningKey,
            signingKey = signingKey,
            purpose = "device-verification",
        )
    } catch (_: ConfidentialSigningException) {
        return invalidDiscoveredDevice(deviceId, bundle.revision)
    }

    val crossOk = try {
        verifier.verify(masterKey, crossStatement, crossSig)
    } catch (_: Throwable) {
        false
    }
    if (!crossOk) {
        return invalidDiscoveredDevice(deviceId, bundle.revision)
    }

    val deviceOk = try {
        verifier.verify(selfSigningKey, deviceStatement, deviceSig)
    } catch (_: Throwable) {
        false
    }
    if (!deviceOk) {
        return invalidDiscoveredDevice(deviceId, bundle.revision)
    }

    val code = try {
        ConfidentialRelayRequestSigner.crossSigningSecurityCode(organisationId, deviceId, masterKey)
    } catch (_: ConfidentialSigningException) {
        return invalidDiscoveredDevice(deviceId, bundle.revision)
    }

    return ConfidentialDiscoveredDevice(
        deviceId = deviceId,
        state = ConfidentialDeviceVerificationState.SIGNED,
        signingKey = bundle.signingKey,
        masterKey = bundle.masterKey,
        revision = bundle.revision,
        securityCode = code,
    )
}

internal fun decodeCanonicalExact(base64Text: String, expectedBytes: Int): ByteArray? {
    val expectedLen = 4 * ((expectedBytes + 2) / 3)
    if (base64Text.length != expectedLen || base64Text.any { it.isWhitespace() }) return null
    val decoded = try {
        Base64.getDecoder().decode(base64Text)
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (decoded.size != expectedBytes) return null
    if (Base64.getEncoder().encodeToString(decoded) != base64Text) return null
    return decoded
}

/**
 * Derives the UI trust classification for a single discovered device by combining local Ed25519
 * verification, roster signing-key binding, and the user's pinned master key.
 */
fun deriveDeviceTrustState(
    discovered: ConfidentialDiscoveredDevice,
    rosterDevice: ConfidentialRosterEntry?,
    pinnedMasterKey: String?,
): ConfidentialDeviceTrustState {
    if (discovered.state == ConfidentialDeviceVerificationState.MISSING) {
        return ConfidentialDeviceTrustState.MISSING
    }
    if (discovered.state != ConfidentialDeviceVerificationState.SIGNED) {
        return ConfidentialDeviceTrustState.INVALID
    }
    val currentMasterKey = discovered.masterKey ?: return ConfidentialDeviceTrustState.INVALID
    val currentSigningKey = discovered.signingKey ?: return ConfidentialDeviceTrustState.INVALID
    val currentMasterBytes = decodeCanonicalExact(currentMasterKey, 32) ?: return ConfidentialDeviceTrustState.INVALID
    val currentSigningBytes = decodeCanonicalExact(currentSigningKey, 32) ?: return ConfidentialDeviceTrustState.INVALID

    if (rosterDevice != null) {
        if (rosterDevice.deviceId != discovered.deviceId ||
            !MessageDigest.isEqual(currentSigningBytes, rosterDevice.publicKey) ||
            currentSigningKey != rosterDevice.signingKey
        ) {
            return ConfidentialDeviceTrustState.INVALID
        }
    }

    if (pinnedMasterKey == null) {
        return ConfidentialDeviceTrustState.UNVERIFIED_SIGNED
    }
    val pinnedBytes = decodeCanonicalExact(pinnedMasterKey, 32)
        ?: return ConfidentialDeviceTrustState.KEY_CHANGED
    return if (MessageDigest.isEqual(currentMasterBytes, pinnedBytes) && currentMasterKey == pinnedMasterKey) {
        ConfidentialDeviceTrustState.VERIFIED
    } else {
        ConfidentialDeviceTrustState.KEY_CHANGED
    }
}

/**
 * Builds the UI-ready [ConfidentialRoomDeviceInfo] list from roster, locally verified discovery,
 * pinned peer master keys, and THIS device's locally held master key ([ownMasterKeyBase64]).
 *
 * Security invariant: own device's security code and `VERIFIED` badge NEVER trust the server's
 * discovered bundle alone. `isOwn` is marked `VERIFIED` ONLY when `SIGNED` AND constant-time
 * equal to [ownMasterKeyBase64]; mismatch yields `KEY_CHANGED`; absent local key yields
 * `UNVERIFIED_SIGNED` with `securityCode = null`.
 */
fun buildRoomDeviceInfoList(
    organisationId: String? = null,
    ownDeviceId: String,
    roster: List<ConfidentialRosterEntry>,
    discoveredDevices: List<ConfidentialDiscoveredDevice>,
    trustedMasterKeys: Map<String, String>,
    ownMasterKeyBase64: String? = null,
): List<ConfidentialRoomDeviceInfo> {
    val discoveredById = discoveredDevices.associateBy { it.deviceId }
    val rosterById = roster.associateBy { it.deviceId }
    val orderedIds = LinkedHashSet<String>(roster.size + discoveredDevices.size)
    if (ownDeviceId in rosterById || ownDeviceId in discoveredById) {
        orderedIds.add(ownDeviceId)
    }
    for (entry in roster) {
        orderedIds.add(entry.deviceId)
    }
    for (entry in discoveredDevices) {
        orderedIds.add(entry.deviceId)
    }

    val localOwnMasterBytes = ownMasterKeyBase64?.let { decodeCanonicalExact(it, 32) }
    val localOwnCode = if (localOwnMasterBytes != null && organisationId != null &&
        TrustPolicy.canonicalNonNilUUID(organisationId) && TrustPolicy.canonicalNonNilUUID(ownDeviceId)
    ) {
        try {
            ConfidentialRelayRequestSigner.crossSigningSecurityCode(organisationId, ownDeviceId, localOwnMasterBytes)
        } catch (_: ConfidentialSigningException) {
            null
        }
    } else {
        null
    }

    return orderedIds.map { id ->
        val rosterEntry = rosterById[id]
        val discovered = discoveredById[id] ?: ConfidentialDiscoveredDevice(
            deviceId = id,
            state = ConfidentialDeviceVerificationState.MISSING,
            signingKey = null,
            masterKey = null,
            revision = null,
            securityCode = null,
        )
        val isOwn = id == ownDeviceId
        val trustState = if (isOwn) {
            when (discovered.state) {
                ConfidentialDeviceVerificationState.SIGNED -> {
                    val signingOk = rosterEntry == null ||
                        (discovered.signingKey == rosterEntry.signingKey &&
                            decodeCanonicalExact(discovered.signingKey.orEmpty(), 32)
                                ?.let { MessageDigest.isEqual(it, rosterEntry.publicKey) } == true)
                    if (!signingOk) {
                        ConfidentialDeviceTrustState.INVALID
                    } else if (localOwnMasterBytes == null) {
                        ConfidentialDeviceTrustState.UNVERIFIED_SIGNED
                    } else {
                        val serverMasterBytes = discovered.masterKey?.let { decodeCanonicalExact(it, 32) }
                        if (serverMasterBytes != null &&
                            MessageDigest.isEqual(serverMasterBytes, localOwnMasterBytes) &&
                            discovered.masterKey == ownMasterKeyBase64
                        ) {
                            ConfidentialDeviceTrustState.VERIFIED
                        } else {
                            ConfidentialDeviceTrustState.KEY_CHANGED
                        }
                    }
                }
                ConfidentialDeviceVerificationState.INVALID -> ConfidentialDeviceTrustState.INVALID
                ConfidentialDeviceVerificationState.MISSING -> ConfidentialDeviceTrustState.MISSING
            }
        } else {
            deriveDeviceTrustState(discovered, rosterEntry, trustedMasterKeys[id])
        }

        ConfidentialRoomDeviceInfo(
            deviceId = id,
            isOwn = isOwn,
            signingKey = rosterEntry?.signingKey ?: discovered.signingKey,
            masterKey = if (isOwn) {
                ownMasterKeyBase64.takeIf { localOwnMasterBytes != null }
            } else if (discovered.state == ConfidentialDeviceVerificationState.SIGNED) {
                discovered.masterKey
            } else {
                null
            },
            revision = discovered.revision,
            securityCode = if (isOwn) {
                localOwnCode
            } else if (discovered.state == ConfidentialDeviceVerificationState.SIGNED) {
                discovered.securityCode
            } else {
                null
            },
            verificationState = discovered.state,
            trustState = trustState,
        )
    }
}

/** Strict tenant + member + own-device scope isolating pinned master keys. */
data class ConfidentialTrustScope(
    val organisationId: String,
    val membershipId: String,
    val ownDeviceId: String,
) {
    init {
        require(TrustPolicy.canonicalNonNilUUID(organisationId)) { "Invalid organisationId" }
        require(TrustPolicy.canonicalNonNilUUID(membershipId)) { "Invalid membershipId" }
        require(TrustPolicy.canonicalNonNilUUID(ownDeviceId)) { "Invalid ownDeviceId" }
    }
}

/** Raised when durable trust-store storage cannot be read or written safely. */
class ConfidentialTrustStorageException : RuntimeException("TrustStorageUnavailable")

/**
 * Durable store of user-pinned peer master keys (`deviceId -> masterKeyBase64`) scoped strictly
 * to `(organisationId, membershipId, ownDeviceId)`.
 */
interface ConfidentialTrustStore {
    fun read(scope: ConfidentialTrustScope): Map<String, String>
    fun pin(scope: ConfidentialTrustScope, deviceId: String, masterKeyBase64: String)
    fun unpin(scope: ConfidentialTrustScope, deviceId: String): Boolean
    fun wipeScope(scope: ConfidentialTrustScope)
    fun wipeAll()

    /**
     * Pins [discovered] ONLY when its live local verification is [ConfidentialDeviceVerificationState.SIGNED],
     * it is not `scope.ownDeviceId`, and its signing key matches [rosterDevice] byte-for-byte.
     */
    fun pinVerifiedDevice(
        scope: ConfidentialTrustScope,
        discovered: ConfidentialDiscoveredDevice,
        rosterDevice: ConfidentialRosterEntry?,
    ): Boolean {
        if (discovered.deviceId == scope.ownDeviceId) return false
        if (!TrustPolicy.canonicalNonNilUUID(discovered.deviceId)) return false
        if (discovered.state != ConfidentialDeviceVerificationState.SIGNED) return false
        val masterKey = discovered.masterKey ?: return false
        val signingKey = discovered.signingKey ?: return false
        val expectedRoster = rosterDevice ?: return false
        if (expectedRoster.deviceId != discovered.deviceId) return false
        val signingBytes = decodeCanonicalExact(signingKey, 32) ?: return false
        val masterBytes = decodeCanonicalExact(masterKey, 32) ?: return false
        if (masterBytes.size != 32) return false
        if (!MessageDigest.isEqual(signingBytes, expectedRoster.publicKey) || signingKey != expectedRoster.signingKey) {
            return false
        }
        pin(scope, discovered.deviceId, masterKey)
        return true
    }
}

/** Thread-safe in-memory reference implementation of [ConfidentialTrustStore] for unit tests. */
class InMemoryConfidentialTrustStore(
    private val maxScopes: Int = DEFAULT_MAX_SCOPES,
    private val maxPinsPerScope: Int = DEFAULT_MAX_PINS_PER_SCOPE,
) : ConfidentialTrustStore {
    private val lock = ReentrantLock()
    private val store = LinkedHashMap<ConfidentialTrustScope, LinkedHashMap<String, String>>()

    override fun read(scope: ConfidentialTrustScope): Map<String, String> = lock.withLock {
        store[scope]?.toMap() ?: emptyMap()
    }

    override fun pin(scope: ConfidentialTrustScope, deviceId: String, masterKeyBase64: String) {
        require(TrustPolicy.canonicalNonNilUUID(deviceId)) { "Invalid deviceId" }
        require(deviceId != scope.ownDeviceId) { "Cannot pin own device" }
        require(decodeCanonicalExact(masterKeyBase64, 32) != null) { "Invalid masterKeyBase64" }
        lock.withLock {
            val pins = store[scope] ?: run {
                if (store.size >= maxScopes) throw ConfidentialTrustStorageException()
                LinkedHashMap<String, String>().also { store[scope] = it }
            }
            if (!pins.containsKey(deviceId) && pins.size >= maxPinsPerScope) {
                throw ConfidentialTrustStorageException()
            }
            pins[deviceId] = masterKeyBase64
        }
    }

    override fun unpin(scope: ConfidentialTrustScope, deviceId: String): Boolean {
        require(TrustPolicy.canonicalNonNilUUID(deviceId)) { "Invalid deviceId" }
        return lock.withLock {
            val pins = store[scope] ?: return@withLock false
            val removed = pins.remove(deviceId) != null
            if (pins.isEmpty()) store.remove(scope)
            removed
        }
    }

    override fun wipeScope(scope: ConfidentialTrustScope) {
        lock.withLock {
            store.remove(scope)
        }
    }

    override fun wipeAll() {
        lock.withLock {
            store.clear()
        }
    }

    companion object {
        const val DEFAULT_MAX_SCOPES = 64
        const val DEFAULT_MAX_PINS_PER_SCOPE = 512
    }
}
