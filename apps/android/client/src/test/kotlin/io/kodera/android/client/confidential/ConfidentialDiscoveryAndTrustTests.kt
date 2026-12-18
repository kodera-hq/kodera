package io.kodera.android.client.confidential

import io.kodera.android.client.StrictJson
import io.kodera.android.client.objectValue
import io.kodera.android.client.stringValue
import io.kodera.android.domain.BundledEd25519
import io.kodera.android.domain.PlatformOrBundledEd25519
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ConfidentialDiscoveryAndTrustTests {
    private val orgId = "01950000-0000-7000-8000-0000000000a1"
    private val otherOrgId = "01950000-0000-7000-8000-0000000000f1"
    private val memberId = "01950000-0000-7000-8000-0000000000a2"
    private val otherMemberId = "01950000-0000-7000-8000-0000000000f2"
    private val roomId = "01950000-0000-7000-8000-0000000000a3"
    private val channelId = "01950000-0000-7000-8000-0000000000a6"
    private val ownDeviceId = "01950000-0000-7000-8000-0000000000a4"
    private val peerDeviceId = "01950000-0000-7000-8000-0000000000a5"
    private val missingDeviceId = "01950000-0000-7000-8000-0000000000a7"
    private val hex64 = "b".repeat(64)

    private val b64 = Base64.getEncoder()

    private fun signedBundleEntry(
        deviceId: String,
        deviceSeedByte: Byte,
        masterSeedByte: Byte,
        selfSeedByte: Byte,
        revision: Long = 1L,
        scopeOrg: String = orgId,
        scopeMember: String = memberId,
    ): Pair<ConfidentialVerificationBundleEntry, ConfidentialRosterEntry> {
        val signer = Ed25519ConfidentialRelaySigner(ByteArray(32) { deviceSeedByte })
        val prepared = ConfidentialRelayRequestSigner.prepareVerificationBundle(
            scope = ConfidentialRelayScope(scopeOrg, scopeMember),
            deviceId = deviceId,
            revision = revision,
            masterSeed = ByteArray(32) { masterSeedByte },
            selfSigningSeed = ByteArray(32) { selfSeedByte },
            signer = signer,
        )
        val obj = StrictJson.parse(prepared.request.body).objectValue()
        val signingKeyB64 = b64.encodeToString(signer.signingPublicKey)
        val entry = ConfidentialVerificationBundleEntry(
            deviceId = deviceId,
            membershipId = scopeMember,
            revision = revision,
            masterKey = obj["masterKey"]!!.stringValue(),
            selfSigningKey = obj["selfSigningKey"]!!.stringValue(),
            signingKey = signingKeyB64,
            crossSigningSignature = obj["crossSigningSignature"]!!.stringValue(),
            deviceSignature = obj["deviceSignature"]!!.stringValue(),
            signature = obj["signature"]!!.stringValue(),
        )
        val roster = ConfidentialRosterEntry(deviceId, signingKeyB64, signer.signingPublicKey)
        return entry to roster
    }

    @Test fun verifyDiscoveredDevicesClassifiesSignedMissingAndRejectsForgeryAndKeyMismatch() {
        val (ownBundle, ownRoster) = signedBundleEntry(ownDeviceId, 0x01, 0x11, 0x21, revision = 2L)
        val (peerBundle, peerRoster) = signedBundleEntry(peerDeviceId, 0x02, 0x12, 0x22, revision = 3L)

        val discovery = ConfidentialRoomDiscovery(
            roomId = roomId,
            channelId = channelId,
            epoch = 1L,
            algorithm = "io.kodera.mls.v1",
            rekeyRequired = false,
            deviceIds = listOf(ownDeviceId, peerDeviceId, missingDeviceId),
            commitSequence = 1L,
            commitDigest = hex64,
            acceptedAt = "2026-12-17T00:00:00Z",
            verificationBundles = listOf(ownBundle, peerBundle),
        )
        val missingRoster = ConfidentialRosterEntry(missingDeviceId, b64.encodeToString(ByteArray(32) { 0x03 }), ByteArray(32) { 0x03 })

        val verified = verifyDiscoveredDevices(orgId, discovery, listOf(ownRoster, peerRoster, missingRoster))
        assertEquals(3, verified.size)
        assertEquals(ConfidentialDeviceVerificationState.SIGNED, verified[0].state)
        assertEquals(2L, verified[0].revision)
        assertEquals(crossSigningSecurityCode(orgId, ownDeviceId, ownBundle.masterKey), verified[0].securityCode)

        assertEquals(ConfidentialDeviceVerificationState.SIGNED, verified[1].state)
        assertEquals(3L, verified[1].revision)
        assertEquals(crossSigningSecurityCode(orgId, peerDeviceId, peerBundle.masterKey), verified[1].securityCode)

        assertEquals(ConfidentialDeviceVerificationState.MISSING, verified[2].state)
        assertNull(verified[2].securityCode)
        assertNull(verified[2].masterKey)

        // Cross-org replay fails locally.
        val wrongOrg = verifyDiscoveredDevices(otherOrgId, discovery, listOf(ownRoster, peerRoster, missingRoster))
        assertEquals(ConfidentialDeviceVerificationState.INVALID, wrongOrg[0].state)
        assertEquals(ConfidentialDeviceVerificationState.INVALID, wrongOrg[1].state)
        assertNull(wrongOrg[0].securityCode)

        // Roster signingKey mismatch fails locally even though bundle's internal signatures are valid.
        val spoofedRoster = ConfidentialRosterEntry(peerDeviceId, ownRoster.signingKey, ownRoster.publicKey)
        val mismatched = verifyDiscoveredDevices(orgId, discovery, listOf(ownRoster, spoofedRoster, missingRoster))
        assertEquals(ConfidentialDeviceVerificationState.INVALID, mismatched[1].state)
        assertNull(mismatched[1].masterKey)
        assertNull(mismatched[1].securityCode)
    }

    @Test fun verifyDiscoveredDevicesRejectsEqualMasterAndSelfKeyAndTamperedSignatures() {
        val (peerBundle, peerRoster) = signedBundleEntry(peerDeviceId, 0x02, 0x12, 0x22, revision = 1L)

        // 1) masterKey == selfSigningKey (even if signatures were forged to match the same key).
        val sameSeed = ByteArray(32) { 0x44 }
        val samePk = BundledEd25519.publicKey(sameSeed)
        val sameB64 = b64.encodeToString(samePk)
        val ed = PlatformOrBundledEd25519()
        val crossStmt = ConfidentialRelayRequestSigner.buildVerificationStatement(
            ConfidentialRelayScope(orgId, memberId), peerDeviceId, 1L, samePk, samePk, peerRoster.publicKey, "self-signing-key",
        )
        val devStmt = ConfidentialRelayRequestSigner.buildVerificationStatement(
            ConfidentialRelayScope(orgId, memberId), peerDeviceId, 1L, samePk, samePk, peerRoster.publicKey, "device-verification",
        )
        val sameKeyBundle = peerBundle.copy(
            masterKey = sameB64,
            selfSigningKey = sameB64,
            crossSigningSignature = b64.encodeToString(ed.sign(sameSeed, crossStmt)),
            deviceSignature = b64.encodeToString(ed.sign(sameSeed, devStmt)),
        )

        // 2) Tampered crossSigningSignature.
        val rawCross = Base64.getDecoder().decode(peerBundle.crossSigningSignature).also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        val badCross = peerBundle.copy(crossSigningSignature = b64.encodeToString(rawCross))

        // 3) Tampered deviceSignature.
        val rawDev = Base64.getDecoder().decode(peerBundle.deviceSignature).also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        val badDev = peerBundle.copy(deviceSignature = b64.encodeToString(rawDev))

        for (bad in listOf(sameKeyBundle, badCross, badDev)) {
            val disc = ConfidentialRoomDiscovery(
                roomId, channelId, 1L, "io.kodera.mls.v1", false, listOf(peerDeviceId),
                1L, hex64, "2026-12-17T00:00:00Z", listOf(bad),
            )
            val result = verifyDiscoveredDevices(orgId, disc, listOf(peerRoster))
            assertEquals(ConfidentialDeviceVerificationState.INVALID, result.single().state)
            assertNull(result.single().securityCode)
            assertNull(result.single().masterKey)
        }
    }

    @Test fun trustStoreEnforcesScopeIsolationPinningRulesAndKeyChangedDetection() {
        val store = InMemoryConfidentialTrustStore()
        val scopeA = ConfidentialTrustScope(orgId, memberId, ownDeviceId)
        val scopeOtherOrg = ConfidentialTrustScope(otherOrgId, memberId, ownDeviceId)
        val scopeOtherMember = ConfidentialTrustScope(orgId, otherMemberId, ownDeviceId)

        val (peerBundleV1, peerRoster) = signedBundleEntry(peerDeviceId, 0x02, 0x12, 0x22, revision = 1L)
        val (peerBundleV2, _) = signedBundleEntry(peerDeviceId, 0x02, 0x55, 0x66, revision = 2L)
        val (ownBundle, ownRoster) = signedBundleEntry(ownDeviceId, 0x01, 0x11, 0x21, revision = 1L)

        val verifiedV1 = verifyDiscoveredDevices(
            orgId,
            ConfidentialRoomDiscovery(roomId, channelId, 1L, "io.kodera.mls.v1", false, listOf(ownDeviceId, peerDeviceId), 1L, hex64, "2026-12-17T00:00:00Z", listOf(ownBundle, peerBundleV1)),
            listOf(ownRoster, peerRoster),
        )
        val ownDiscovered = verifiedV1[0]
        val peerV1 = verifiedV1[1]

        // Cannot pin own device, invalid device, missing device, or mismatched roster signingKey.
        assertFalse(store.pinVerifiedDevice(scopeA, ownDiscovered, ownRoster))
        assertFalse(store.pinVerifiedDevice(scopeA, peerV1.copy(state = ConfidentialDeviceVerificationState.INVALID), peerRoster))
        assertFalse(store.pinVerifiedDevice(scopeA, peerV1.copy(state = ConfidentialDeviceVerificationState.MISSING), peerRoster))
        assertFalse(store.pinVerifiedDevice(scopeA, peerV1, ConfidentialRosterEntry(peerDeviceId, ownRoster.signingKey, ownRoster.publicKey)))

        // Before pinning -> UNVERIFIED_SIGNED.
        assertEquals(ConfidentialDeviceTrustState.UNVERIFIED_SIGNED, deriveDeviceTrustState(peerV1, peerRoster, store.read(scopeA)[peerDeviceId]))

        // Valid pin succeeds and isolates strictly to scopeA.
        assertTrue(store.pinVerifiedDevice(scopeA, peerV1, peerRoster))
        assertEquals(peerBundleV1.masterKey, store.read(scopeA)[peerDeviceId])
        assertTrue(store.read(scopeOtherOrg).isEmpty())
        assertTrue(store.read(scopeOtherMember).isEmpty())
        assertEquals(ConfidentialDeviceTrustState.VERIFIED, deriveDeviceTrustState(peerV1, peerRoster, store.read(scopeA)[peerDeviceId]))

        // Peer rotates master key -> explicit KEY_CHANGED warning!
        val peerV2 = verifyDiscoveredDevices(
            orgId,
            ConfidentialRoomDiscovery(roomId, channelId, 1L, "io.kodera.mls.v1", false, listOf(peerDeviceId), 1L, hex64, "2026-12-17T00:00:00Z", listOf(peerBundleV2)),
            listOf(peerRoster),
        ).single()
        assertNotNull(peerV2.securityCode)
        assertEquals(ConfidentialDeviceTrustState.KEY_CHANGED, deriveDeviceTrustState(peerV2, peerRoster, store.read(scopeA)[peerDeviceId]))

        // Unpin reverts to UNVERIFIED_SIGNED, and wipeAll clears everything.
        assertTrue(store.unpin(scopeA, peerDeviceId))
        assertEquals(ConfidentialDeviceTrustState.UNVERIFIED_SIGNED, deriveDeviceTrustState(peerV2, peerRoster, store.read(scopeA)[peerDeviceId]))

        assertTrue(store.pinVerifiedDevice(scopeA, peerV2, peerRoster))
        store.wipeAll()
        assertTrue(store.read(scopeA).isEmpty())
    }

    @Test fun ownDeviceNeverTrustsServerSwappedBundleForCodeOrVerifiedBadge() {
        val (legitOwnBundle, ownRoster) = signedBundleEntry(ownDeviceId, 0x01, 0x11, 0x21, revision = 1L)
        val (attackerSwappedBundle, _) = signedBundleEntry(ownDeviceId, 0x01, 0x99.toByte(), 0x88.toByte(), revision = 2L)

        val discoveredSwapped = verifyDiscoveredDevices(
            orgId,
            ConfidentialRoomDiscovery(
                roomId, channelId, 1L, "io.kodera.mls.v1", false, listOf(ownDeviceId),
                1L, hex64, "2026-12-17T00:00:00Z", listOf(attackerSwappedBundle),
            ),
            listOf(ownRoster),
        )
        assertEquals(ConfidentialDeviceVerificationState.SIGNED, discoveredSwapped.single().state)

        // 1) Local master key is legitOwnBundle.masterKey while server returned attackerSwappedBundle:
        //    own device MUST surface KEY_CHANGED and keep strictly the local security code (never attacker's!).
        val withLocalKey = buildRoomDeviceInfoList(
            organisationId = orgId,
            ownDeviceId = ownDeviceId,
            roster = listOf(ownRoster),
            discoveredDevices = discoveredSwapped,
            trustedMasterKeys = emptyMap(),
            ownMasterKeyBase64 = legitOwnBundle.masterKey,
        ).single()
        assertEquals(ConfidentialDeviceTrustState.KEY_CHANGED, withLocalKey.trustState)
        assertEquals(crossSigningSecurityCode(orgId, ownDeviceId, legitOwnBundle.masterKey), withLocalKey.securityCode)
        assertFalse(withLocalKey.securityCode == discoveredSwapped.single().securityCode)

        // 2) Local master key unavailable: own device MUST be UNVERIFIED_SIGNED with null securityCode (never VERIFIED!).
        val withoutLocalKey = buildRoomDeviceInfoList(
            organisationId = orgId,
            ownDeviceId = ownDeviceId,
            roster = listOf(ownRoster),
            discoveredDevices = discoveredSwapped,
            trustedMasterKeys = emptyMap(),
            ownMasterKeyBase64 = null,
        ).single()
        assertEquals(ConfidentialDeviceTrustState.UNVERIFIED_SIGNED, withoutLocalKey.trustState)
        assertNull(withoutLocalKey.securityCode)
        assertNull(withoutLocalKey.masterKey)

        // 3) Matching local master key yields VERIFIED + local security code.
        val discoveredLegit = verifyDiscoveredDevices(
            orgId,
            ConfidentialRoomDiscovery(
                roomId, channelId, 1L, "io.kodera.mls.v1", false, listOf(ownDeviceId),
                1L, hex64, "2026-12-17T00:00:00Z", listOf(legitOwnBundle),
            ),
            listOf(ownRoster),
        )
        val matchedOwn = buildRoomDeviceInfoList(
            organisationId = orgId,
            ownDeviceId = ownDeviceId,
            roster = listOf(ownRoster),
            discoveredDevices = discoveredLegit,
            trustedMasterKeys = emptyMap(),
            ownMasterKeyBase64 = legitOwnBundle.masterKey,
        ).single()
        assertEquals(ConfidentialDeviceTrustState.VERIFIED, matchedOwn.trustState)
        assertEquals(crossSigningSecurityCode(orgId, ownDeviceId, legitOwnBundle.masterKey), matchedOwn.securityCode)
    }
}
