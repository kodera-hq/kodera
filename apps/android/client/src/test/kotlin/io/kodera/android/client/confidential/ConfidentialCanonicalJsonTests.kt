package io.kodera.android.client.confidential

import io.kodera.android.client.StrictJson
import io.kodera.android.client.objectValue
import io.kodera.android.client.stringValue
import io.kodera.android.domain.Kvkb1
import io.kodera.android.domain.Kvkb1Context
import io.kodera.android.domain.PlatformOrBundledEd25519
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64

class ConfidentialCanonicalJsonTests {

    private val orgId = "01950000-0000-7000-8000-0000000000a1"
    private val memberId = "01950000-0000-7000-8000-0000000000a2"
    private val roomId = "01950000-0000-7000-8000-0000000000a3"
    private val deviceId = "01950000-0000-7000-8000-0000000000a4"
    private val targetId = "01950000-0000-7000-8000-0000000000a5"
    private val channelId = "01950000-0000-7000-8000-0000000000a6"
    private val accountId = "01950000-0000-7000-8000-0000000000b1"
    private val scope = ConfidentialRelayScope(orgId, memberId)
    private val signer = Ed25519ConfidentialRelaySigner(ByteArray(32) { (it + 1).toByte() })

    private fun expectSigningError(expected: ConfidentialSigningError, block: () -> Unit) {
        try {
            block()
            fail("Expected $expected")
        } catch (error: ConfidentialSigningException) {
            assertEquals(expected, error.error)
        }
    }

    @Test fun canonicalJsonMatchesPythonAndRustEscapingAndUnicodeScalarOrder() {
        // Non-BMP emoji 🔐 (U+1F510 -> \ud83d\udd10), unescaped `/`, control chars, and scalar key order:
        // U+E000 (\ue000) MUST sort before U+1F510 (\ud83d\udd10), matching Python/Rust Unicode scalar order
        // rather than UTF-16 code unit order (0xE000 > 0xD83D).
        val value = ConfidentialJsonValue.Obj(
            mapOf(
                "🔐" to ConfidentialJsonValue.Str("path/with/slashes"),
                "\uE000" to ConfidentialJsonValue.Str("a\b\u000c\n\r\t\u0000\u001f\"\\"),
                "arr" to ConfidentialJsonValue.Arr(
                    listOf(
                        ConfidentialJsonValue.Str("z"),
                        ConfidentialJsonValue.Str("a"),
                        ConfidentialJsonValue.UInt64(0L),
                        ConfidentialJsonValue.UInt64(CONFIDENTIAL_MAX_SAFE_INTEGER),
                        ConfidentialJsonValue.Bool(true),
                        ConfidentialJsonValue.Bool(false),
                        ConfidentialJsonValue.Null,
                    )
                ),
                "café" to ConfidentialJsonValue.Str("🔐"),
            )
        )
        val encoded = ConfidentialCanonicalJson.encodeToString(value)
        val expected = """{"arr":["z","a",0,9007199254740991,true,false,null],"caf\u00e9":"\ud83d\udd10","\ue000":"a\b\f\n\r\t\u0000\u001f\"\\","\ud83d\udd10":"path/with/slashes"}"""
        assertEquals(expected, encoded)
        assertTrue(encoded.all { it.code in 0x20..0x7E })
    }

    @Test fun canonicalJsonEnforcesSafeIntegerBoundsDepthAndSurrogates() {
        expectSigningError(ConfidentialSigningError.INVALID_INPUT) { ConfidentialJsonValue.UInt64(-1L) }
        expectSigningError(ConfidentialSigningError.INVALID_INPUT) {
            ConfidentialJsonValue.UInt64(CONFIDENTIAL_MAX_SAFE_INTEGER + 1L)
        }
        expectSigningError(ConfidentialSigningError.INVALID_INPUT) { ConfidentialJsonValue.Str("\uD83D") }
        expectSigningError(ConfidentialSigningError.INVALID_INPUT) { ConfidentialJsonValue.Str("\uDD10") }

        var okNested: ConfidentialJsonValue = ConfidentialJsonValue.UInt64(1L)
        repeat(ConfidentialCanonicalJson.MAX_DEPTH) {
            okNested = ConfidentialJsonValue.Arr(listOf(okNested))
        }
        assertEquals("[".repeat(16) + "1" + "]".repeat(16), ConfidentialCanonicalJson.encodeToString(okNested))

        val tooDeep = ConfidentialJsonValue.Arr(listOf(okNested))
        expectSigningError(ConfidentialSigningError.DEPTH_EXCEEDED) {
            ConfidentialCanonicalJson.encode(tooDeep)
        }
    }

    @Test fun signedApplicationMatchesRustAndServerGoldenVectorByteForByte() {
        val request = ConfidentialRelayRequestSigner.sign(
            scope = scope,
            statement = ConfidentialRelayStatement.SendApplication(
                deviceId = deviceId,
                roomId = roomId,
                epoch = 7L,
                ciphertext = ByteArray(16) { 0xFF.toByte() },
            ),
            signer = signer,
        )
        assertEquals(ConfidentialRelayOperation.SEND_APPLICATION, request.operation)
        assertEquals(roomId, request.roomId)
        assertEquals("ConfidentialSignedRelayRequest([redacted])", request.toString())

        val bodyJson = StrictJson.parse(request.body).objectValue()
        assertEquals("/////////////////////w==", bodyJson["ciphertext"]!!.stringValue())
        val sigBytes = Base64.getDecoder().decode(bodyJson["signature"]!!.stringValue())
        assertEquals(64, sigBytes.size)

        val expectedPreimage = (
            "kodera-e2ee-relay-v1\u0000[\"send-application\"," +
                "\"01950000-0000-7000-8000-0000000000a1\"," +
                "\"01950000-0000-7000-8000-0000000000a2\"," +
                "\"01950000-0000-7000-8000-0000000000a3\"," +
                "{\"ciphertext\":\"/////////////////////w==\"," +
                "\"deviceId\":\"01950000-0000-7000-8000-0000000000a4\",\"epoch\":7}]"
            ).toByteArray(Charsets.US_ASCII)

        assertTrue(PlatformOrBundledEd25519().verify(signer.signingPublicKey, expectedPreimage, sigBytes))
    }

    @Test fun allTenClosedOperationsProduceExactServerFieldsAndVerifiableSignatures() {
        val capsule = Kvkb1.sealKvkb1WithRecoveryKey(
            plaintext = "backup-secret".toByteArray(),
            context = Kvkb1Context(orgId, accountId, 1L),
            recoveryKey = ByteArray(32) { 0x55 },
        )
        val masterSeed = ByteArray(32) { 0x11 }
        val selfSeed = ByteArray(32) { 0x22 }
        val preparedBundle = ConfidentialRelayRequestSigner.prepareVerificationBundle(
            scope = scope,
            deviceId = deviceId,
            revision = 1L,
            masterSeed = masterSeed,
            selfSigningSeed = selfSeed,
            signer = signer,
        )

        val cases = listOf(
            Triple(
                ConfidentialRelayRequestSigner.sign(scope, ConfidentialRelayStatement.RegisterDevice, signer),
                "register-device",
                listOf("signature", "signingKey"),
            ),
            Triple(
                ConfidentialRelayRequestSigner.sign(scope, ConfidentialRelayStatement.PublishKeyPackage(deviceId, ByteArray(32) { 7 }), signer),
                "publish-key-package",
                listOf("deviceId", "keyPackage", "signature"),
            ),
            Triple(
                ConfidentialRelayRequestSigner.sign(scope, ConfidentialRelayStatement.PublishKeyBackup(deviceId, 1L, capsule), signer),
                "publish-key-backup",
                listOf("backupEpoch", "capsule", "deviceId", "signature"),
            ),
            Triple(
                preparedBundle.request,
                "publish-verification-bundle",
                listOf("crossSigningSignature", "deviceId", "deviceSignature", "masterKey", "revision", "selfSigningKey", "signature"),
            ),
            Triple(
                ConfidentialRelayRequestSigner.sign(scope, ConfidentialRelayStatement.CreateRoom(deviceId, channelId), signer),
                "create-room",
                listOf("algorithm", "channelId", "deviceId", "signature"),
            ),
            Triple(
                ConfidentialRelayRequestSigner.sign(scope, ConfidentialRelayStatement.ClaimKeyPackage(deviceId, roomId, targetId, 7L), signer),
                "claim-key-package",
                listOf("deviceId", "epoch", "signature", "targetDeviceId"),
            ),
            Triple(
                ConfidentialRelayRequestSigner.sign(scope, ConfidentialRelayStatement.SendApplication(deviceId, roomId, 7L, ByteArray(16) { 9 }), signer),
                "send-application",
                listOf("ciphertext", "deviceId", "epoch", "signature"),
            ),
            Triple(
                ConfidentialRelayRequestSigner.sign(
                    scope,
                    ConfidentialRelayStatement.CommitEpoch(deviceId, roomId, 7L, listOf(targetId, deviceId), ByteArray(16) { 8 }, ByteArray(16) { 6 }),
                    signer,
                ),
                "commit-epoch",
                listOf("ciphertext", "deviceId", "deviceIds", "epoch", "signature", "welcome"),
            ),
            Triple(
                ConfidentialRelayRequestSigner.sign(scope, ConfidentialRelayStatement.RetireRoomDevice(deviceId, roomId, targetId, 7L), signer),
                "retire-room-device",
                listOf("deviceId", "epoch", "signature", "targetDeviceId"),
            ),
            Triple(
                ConfidentialRelayRequestSigner.sign(scope, ConfidentialRelayStatement.RevokeDevice(deviceId, targetId), signer),
                "revoke-device",
                listOf("deviceId", "signature", "targetDeviceId"),
            ),
        )

        for ((request, expectedOp, expectedKeys) in cases) {
            assertEquals(expectedOp, request.operation.wireName)
            val parsed = StrictJson.parse(request.body).objectValue()
            assertEquals(expectedKeys, parsed.keys.sorted())
            // Verify signature independently.
            val sigBytes = Base64.getDecoder().decode(parsed["signature"]!!.stringValue())
            val unsignedMap = linkedMapOf<String, ConfidentialJsonValue>()
            for ((k, v) in parsed) {
                if (k == "signature") continue
                unsignedMap[k] = toConfidentialJson(v)
            }
            val preimage = ConfidentialRelayRequestSigner.buildRelayPreimage(
                request.operation,
                scope,
                request.roomId,
                ConfidentialJsonValue.Obj(unsignedMap),
            )
            assertTrue("Signature check failed for $expectedOp", PlatformOrBundledEd25519().verify(signer.signingPublicKey, preimage, sigBytes))
            assertTrue(request.body.all { it in 0x20..0x7E })
        }

        // Roster array order is preserved verbatim (targetId before deviceId).
        val commitBody = String(cases[7].first.body, Charsets.US_ASCII)
        assertTrue(commitBody.contains("\"deviceIds\":[\"$targetId\",\"$deviceId\"]"))
        assertNull(cases[0].first.roomId)
    }

    @Test fun verificationBundleRejectsKeyReuseAndTamperedCrossSignaturesBeforeSigning() {
        val deviceSeed = ByteArray(32) { (it + 1).toByte() }
        val masterSeed = ByteArray(32) { 0x11 }
        val selfSeed = ByteArray(32) { 0x22 }

        // master == selfSigning
        expectSigningError(ConfidentialSigningError.INVALID_INPUT) {
            ConfidentialRelayRequestSigner.prepareVerificationBundle(scope, deviceId, 1L, masterSeed, masterSeed, signer)
        }
        // master == signingKey
        expectSigningError(ConfidentialSigningError.INVALID_INPUT) {
            ConfidentialRelayRequestSigner.prepareVerificationBundle(scope, deviceId, 1L, deviceSeed, selfSeed, signer)
        }
        // selfSigning == signingKey
        expectSigningError(ConfidentialSigningError.INVALID_INPUT) {
            ConfidentialRelayRequestSigner.prepareVerificationBundle(scope, deviceId, 1L, masterSeed, deviceSeed, signer)
        }

        // Tampered cross-signature and device-signature rejected BEFORE calling relay signer.
        val valid = ConfidentialRelayRequestSigner.prepareVerificationBundle(scope, deviceId, 1L, masterSeed, selfSeed, signer)
        val parsed = StrictJson.parse(valid.request.body).objectValue()
        val crossSig = Base64.getDecoder().decode(parsed["crossSigningSignature"]!!.stringValue())
        val deviceSig = Base64.getDecoder().decode(parsed["deviceSignature"]!!.stringValue())

        var signCalls = 0
        val countingSigner = object : ConfidentialRelaySigner {
            override val signingPublicKey: ByteArray get() = signer.signingPublicKey
            override fun signRelayPreimage(preimage: ByteArray): ByteArray {
                signCalls++
                return signer.signRelayPreimage(preimage)
            }
        }

        val badCross = crossSig.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        expectSigningError(ConfidentialSigningError.AUTHENTICATION_FAILED) {
            ConfidentialRelayRequestSigner.sign(
                scope,
                ConfidentialRelayStatement.PublishVerificationBundle(
                    deviceId, 1L, valid.masterKey, valid.selfSigningKey, badCross, deviceSig,
                ),
                countingSigner,
            )
        }
        val badDevice = deviceSig.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        expectSigningError(ConfidentialSigningError.AUTHENTICATION_FAILED) {
            ConfidentialRelayRequestSigner.sign(
                scope,
                ConfidentialRelayStatement.PublishVerificationBundle(
                    deviceId, 1L, valid.masterKey, valid.selfSigningKey, crossSig, badDevice,
                ),
                countingSigner,
            )
        }
        assertEquals("Signer must not be invoked when cross-signature verification fails", 0, signCalls)
    }

    @Test fun keyBackupSigningRejectsWrongOrgOrEpoch() {
        val capsule = Kvkb1.sealKvkb1WithRecoveryKey(
            plaintext = "secret".toByteArray(),
            context = Kvkb1Context(orgId, accountId, 2L),
            recoveryKey = ByteArray(32) { 0x44 },
        )
        expectSigningError(ConfidentialSigningError.INVALID_INPUT) {
            ConfidentialRelayRequestSigner.sign(
                scope,
                ConfidentialRelayStatement.PublishKeyBackup(deviceId, 1L, capsule),
                signer,
            )
        }
        val otherOrg = "01950000-0000-7000-8000-0000000000ff"
        expectSigningError(ConfidentialSigningError.SCOPE_MISMATCH) {
            ConfidentialRelayRequestSigner.sign(
                ConfidentialRelayScope(otherOrg, memberId),
                ConfidentialRelayStatement.PublishKeyBackup(deviceId, 2L, capsule),
                signer,
            )
        }
        // Valid signing succeeds.
        val req = ConfidentialRelayRequestSigner.sign(
            scope,
            ConfidentialRelayStatement.PublishKeyBackup(deviceId, 2L, capsule),
            signer,
        )
        assertArrayEquals(req.body, req.body)
        assertFalse(req.body.isEmpty())
    }

    @Test fun androidAlgorithmSurfaceIsStrictlyMlsOnly() {
        assertEquals(listOf(ConfidentialRelayAlgorithm.OPEN_MLS), ConfidentialRelayAlgorithm.entries)
        assertEquals("io.kodera.mls.v1", ConfidentialRelayAlgorithm.OPEN_MLS.wireName)
    }

    @Test fun crossSigningSecurityCodeMatchesGoldenVectorsAndRejectsInvalidInputs() {
        val k1B64 = Base64.getEncoder().encodeToString(ByteArray(32) { 0x11 })
        val k2B64 = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })

        // Byte-exact parity with Web (`confidential-discovery-http.ts`) and iOS (`ConfidentialRelayCanonicalJSON.swift`).
        assertEquals(
            "9046 0382 8680 4832 6632 1690 0548 4855",
            crossSigningSecurityCode(orgId, deviceId, k1B64),
        )
        assertEquals(
            "0938 2302 8466 0978 6955 0331 1004 4751",
            crossSigningSecurityCode(orgId, deviceId, k2B64),
        )
        assertFalse(crossSigningSecurityCode(orgId, targetId, k1B64) == crossSigningSecurityCode(orgId, deviceId, k1B64))
        assertFalse(crossSigningSecurityCode(roomId, deviceId, k1B64) == crossSigningSecurityCode(orgId, deviceId, k1B64))
        assertFalse(crossSigningSecurityCode(orgId, deviceId, k2B64) == crossSigningSecurityCode(orgId, deviceId, k1B64))

        val key31 = Base64.getEncoder().encodeToString(ByteArray(31) { 0x11 })
        val key33 = Base64.getEncoder().encodeToString(ByteArray(33) { 0x11 })
        val nilUuid = "00000000-0000-0000-0000-000000000000"
        val uppercaseUuid = orgId.uppercase()
        expectSigningError(ConfidentialSigningError.INVALID_INPUT) { crossSigningSecurityCode(orgId, deviceId, key31) }
        expectSigningError(ConfidentialSigningError.INVALID_INPUT) { crossSigningSecurityCode(orgId, deviceId, key33) }
        expectSigningError(ConfidentialSigningError.INVALID_INPUT) { crossSigningSecurityCode(orgId, deviceId, "not-base64!!!") }
        expectSigningError(ConfidentialSigningError.INVALID_INPUT) { crossSigningSecurityCode(orgId, deviceId, " $k1B64") }
        expectSigningError(ConfidentialSigningError.INVALID_INPUT) { crossSigningSecurityCode(orgId, deviceId, k1B64.dropLast(1)) }
        expectSigningError(ConfidentialSigningError.INVALID_INPUT) { crossSigningSecurityCode(nilUuid, deviceId, k1B64) }
        expectSigningError(ConfidentialSigningError.INVALID_INPUT) { crossSigningSecurityCode(orgId, nilUuid, k1B64) }
        expectSigningError(ConfidentialSigningError.INVALID_INPUT) { crossSigningSecurityCode(uppercaseUuid, deviceId, k1B64) }
        expectSigningError(ConfidentialSigningError.INVALID_INPUT) {
            ConfidentialRelayRequestSigner.crossSigningSecurityCode(orgId, deviceId, ByteArray(31))
        }
    }

    private fun toConfidentialJson(v: io.kodera.android.client.JsonValue): ConfidentialJsonValue = when (v) {
        is io.kodera.android.client.JsonValue.NullValue -> ConfidentialJsonValue.Null
        is io.kodera.android.client.JsonValue.BooleanValue -> ConfidentialJsonValue.Bool(v.value)
        is io.kodera.android.client.JsonValue.NumberValue -> ConfidentialJsonValue.UInt64(v.raw.toLong())
        is io.kodera.android.client.JsonValue.StringValue -> ConfidentialJsonValue.Str(v.value)
        is io.kodera.android.client.JsonValue.ArrayValue -> ConfidentialJsonValue.Arr(v.values.map(::toConfidentialJson))
        is io.kodera.android.client.JsonValue.ObjectValue -> ConfidentialJsonValue.Obj(v.fields.mapValues { toConfidentialJson(it.value) })
    }
}
