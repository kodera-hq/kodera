package io.kodera.android.domain

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Holds Android `:domain` mobile FFI models and `KDV1` AES-256-GCM vault codecs byte-for-byte
 * to `packages/kodera-rs/vectors/mobile-ffi-v1.txt` and iOS `KoderaDomainTests`.
 */
class MobileFfiVectorTests {
    private fun loadSharedVectors(name: String = "mobile-ffi-v1"): Map<String, String> {
        val relativePath = "packages/kodera-rs/vectors/$name.txt"
        val repoRoot = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .first { File(it, relativePath).isFile }
        val entries = LinkedHashMap<String, String>()
        File(repoRoot, relativePath).readLines(Charsets.UTF_8)
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .forEach { line ->
                val idx = line.indexOf('=')
                assertTrue("Invalid vector line: $line", idx > 0)
                val key = line.substring(0, idx)
                val value = line.substring(idx + 1)
                assertTrue("Duplicate vector key: $key", entries.put(key, value) == null)
            }
        return entries
    }

    @Test
    fun voiceNoteMimeTypesRemainTypedAttachmentReferences() {
        for (wire in listOf("audio/ogg", "audio/webm", "audio/mp4")) {
            val mime = AttachmentMimeType.fromWire(wire)!!
            assertTrue(mime.isAudio)
            val reference = AttachmentMetadataRef.create("01935800-0000-7000-8000-000000000077", "voice", mime, 32)
            assertEquals(wire, reference.contentType.wireValue)
        }
        assertFalse(AttachmentMimeType.PLAIN_TEXT.isAudio)
        assertEquals(null, AttachmentMimeType.fromWire("audio/unknown"))
    }

    @Test
    fun uuidV7MatchesRustGoldenVectorAndRejectsInvalidForms() {
        val vectors = loadSharedVectors()
        val unixTsMs = vectors.getValue("unix_ts_ms").toLong()
        val randBytes = KoderaMobileFfiBridge.decodeHex(vectors.getValue("uuid_rand_hex"))
        val expected = vectors.getValue("expected_uuid_v7")

        val deterministic = UuidV7Identifier.fromParts(unixTsMs, randBytes)
        assertEquals(expected, deterministic.toString())
        assertEquals(unixTsMs, deterministic.timestampMs)
        assertEquals(deterministic, UuidV7Identifier.parse(expected))

        val minted = UuidV7Identifier.mint(unixTsMs)
        assertEquals(unixTsMs, minted.timestampMs)

        val v4Failure = assertThrows(KoderaMobileFfiFailure::class.java) {
            UuidV7Identifier.parse("00000000-0000-4000-8000-000000000001")
        }
        assertEquals(KoderaMobileFfiError.INVALID_INPUT, v4Failure.reason)
    }

    @Test
    fun kdv1SessionVaultMatchesRustGoldenVectorAndRefusesTamperingAndCrossOrg() {
        val vectors = loadSharedVectors()
        val orgId = vectors.getValue("organisation")
        val deviceId = vectors.getValue("device_id")
        val keyBytes = KoderaMobileFfiBridge.decodeHex(vectors.getValue("public_fixture_vault_material"))
        val nonceBytes = KoderaMobileFfiBridge.decodeHex(vectors.getValue("public_fixture_vault_nonce"))
        val plaintext = KoderaMobileFfiBridge.decodeHex(vectors.getValue("vault_plaintext_hex"))
        val expectedAad = KoderaMobileFfiBridge.decodeHex(vectors.getValue("vault_aad_hex"))
        val expectedSealed = KoderaMobileFfiBridge.decodeHex(vectors.getValue("vault_sealed_kdv1_hex"))

        assertArrayEquals(expectedAad, Kdv1SessionVaultCodec.aad(orgId, deviceId))

        val sealed = Kdv1SessionVaultCodec.seal(
            organisationId = orgId,
            deviceId = deviceId,
            keyBytes = keyBytes,
            nonceBytes = nonceBytes,
            plaintext = plaintext,
        )
        assertArrayEquals(expectedSealed, sealed)
        assertArrayEquals(plaintext, Kdv1SessionVaultCodec.open(orgId, deviceId, keyBytes, sealed))

        // Cross-org and cross-device AAD mismatches fail closed.
        val crossOrg = assertThrows(KoderaMobileFfiFailure::class.java) {
            Kdv1SessionVaultCodec.open("00000000-0000-4000-8000-000000000002", deviceId, keyBytes, sealed)
        }
        assertEquals(KoderaMobileFfiError.AUTHENTICATION_FAILED, crossOrg.reason)

        val crossDevice = assertThrows(KoderaMobileFfiFailure::class.java) {
            Kdv1SessionVaultCodec.open(orgId, "01935800-0000-7000-8000-000000000099", keyBytes, sealed)
        }
        assertEquals(KoderaMobileFfiError.AUTHENTICATION_FAILED, crossDevice.reason)

        // Flip every byte across the entire KDV1 frame.
        for (byteIndex in sealed.indices) {
            val mutated = sealed.copyOf()
            mutated[byteIndex] = (mutated[byteIndex].toInt() xor 0x01).toByte()
            val expectedError = if (byteIndex < 4) {
                KoderaMobileFfiError.INVALID_INPUT
            } else {
                KoderaMobileFfiError.AUTHENTICATION_FAILED
            }
            val failure = assertThrows(KoderaMobileFfiFailure::class.java) {
                Kdv1SessionVaultCodec.open(orgId, deviceId, keyBytes, mutated)
            }
            assertEquals("byteIndex=$byteIndex", expectedError, failure.reason)
        }
    }

    @Test
    fun sessionEnvelopeTrackerReactionValidationAndFfiBridgePacketRoundTrips() {
        val vectors = loadSharedVectors()
        val orgId = vectors.getValue("organisation")
        val roomId = UuidV7Identifier.parse(vectors.getValue("envelope_room_id"))
        val msg1 = UuidV7Identifier.parse(vectors.getValue("envelope_msg_1"))
        val msg2 = UuidV7Identifier.parse(vectors.getValue("envelope_msg_2"))

        val tracker = SessionEnvelopeTrackerModel(orgId, roomCapacity = 4, replayCapacity = 8)
        val header1 = SessionEnvelopeHeaderModel(orgId, roomId, msg1, epoch = 2L, SessionEnvelopeCryptoAlgorithm.OPENMLS_DRAFT)
        tracker.verifyAndObserve(header1)

        val replay = assertThrows(KoderaMobileFfiFailure::class.java) { tracker.verifyAndObserve(header1) }
        assertEquals(KoderaMobileFfiError.REPLAY_DETECTED, replay.reason)

        val rollback = assertThrows(KoderaMobileFfiFailure::class.java) {
            tracker.verifyAndObserve(
                SessionEnvelopeHeaderModel(orgId, roomId, msg2, epoch = 1L, SessionEnvelopeCryptoAlgorithm.OPENMLS_DRAFT)
            )
        }
        assertEquals(KoderaMobileFfiError.STALE_EPOCH, rollback.reason)

        val downgrade = assertThrows(KoderaMobileFfiFailure::class.java) {
            tracker.verifyAndObserve(
                SessionEnvelopeHeaderModel(orgId, roomId, msg2, epoch = 3L, SessionEnvelopeCryptoAlgorithm.MATRIX_OLM_V1)
            )
        }
        assertEquals(KoderaMobileFfiError.ALGORITHM_MISMATCH, downgrade.reason)

        tracker.verifyAndObserve(
            SessionEnvelopeHeaderModel(orgId, roomId, msg2, epoch = 3L, SessionEnvelopeCryptoAlgorithm.OPENMLS_DRAFT)
        )
        assertEquals(1, tracker.roomCount)
        assertEquals(2, tracker.replayCount)

        for (emoji in vectors.getValue("valid_reactions").split(',')) {
            assertTrue("Expected valid emoji: $emoji", ReactionKeyValidator.isValid(emoji))
        }
        for (invalid in listOf("", "hello", "👍👎", " 👍", "👍\u200D", "123")) {
            assertFalse("Expected invalid emoji: $invalid", ReactionKeyValidator.isValid(invalid))
        }

        val bridge = KoderaMobileFfiBridge()
        val unifiedPairs = listOf(
            "req_uuid_v7_mint_json" to "resp_uuid_v7_mint_json",
            "req_session_vault_seal_json" to "resp_session_vault_seal_json",
            "req_session_vault_open_json" to "resp_session_vault_open_json",
            "req_session_envelope_observe_json" to "resp_session_envelope_observe_json",
            "req_reaction_validate_json" to "resp_reaction_validate_json",
            "req_attachment_ogg_json" to "resp_attachment_ogg_json",
            "req_attachment_webm_json" to "resp_attachment_webm_json",
            "req_attachment_mp4_json" to "resp_attachment_mp4_json",
            "req_attachment_html_json" to "resp_attachment_html_json",
            "req_wakeup_admit_json" to "resp_wakeup_admit_json",
        )
        for ((reqKey, respKey) in unifiedPairs) {
            val reqBytes = vectors.getValue(reqKey).toByteArray(Charsets.UTF_8)
            val resp = bridge.invoke(KoderaFfiPacket(reqBytes))
            assertEquals(reqKey, 0, resp.status)
            assertEquals(reqKey, vectors.getValue(respKey), String(resp.payloadBytes(), Charsets.UTF_8))
        }

        val replayPacketErr = assertThrows(KoderaMobileFfiFailure::class.java) {
            bridge.invoke(KoderaFfiPacket(vectors.getValue("req_session_envelope_replay_json").toByteArray(Charsets.UTF_8)))
        }
        assertEquals(KoderaMobileFfiError.REPLAY_DETECTED, replayPacketErr.reason)

        val admittedWithTransport = ZeroPayloadWakeupEnvelope.admit(
            vectors.getValue("valid_wakeup_transport_epoch_json").toByteArray(Charsets.UTF_8)
        )
        assertEquals("unifiedpush", admittedWithTransport.transport)
        assertEquals(1_732_320_000_123L, admittedWithTransport.epochMs)

        val nestedLeakHex = KoderaMobileFfiBridge.encodeHex(
            vectors.getValue("invalid_wakeup_nested_transport_json").toByteArray(Charsets.UTF_8)
        )
        val nestedLeakErr = assertThrows(KoderaMobileFfiFailure::class.java) {
            bridge.invoke(KoderaFfiPacket("""{"op":"wakeup_envelope_admit","payload_hex":"$nestedLeakHex"}""".toByteArray(Charsets.UTF_8)))
        }
        assertEquals(KoderaMobileFfiError.CLEARTEXT_FORBIDDEN, nestedLeakErr.reason)
        assertEquals("transport.body", nestedLeakErr.detail)

        for (dupJson in listOf(
            vectors.getValue("invalid_wakeup_duplicate_key_json"),
            """{"wakeup_id":"01935800-0000-7000-8000-000000000301","organisation_id":"00000000-0000-4000-8000-000000000001","sync_hint":"sync_1","transport":"apns","trans\u0070ort":{"body":"secret"}}""",
            """{"wakeup_id":"01935800-0000-7000-8000-000000000301","organisation_id":"00000000-0000-4000-8000-000000000001","sync_hint":"sync_1","aps":{"content-available":1,"content-available":1}}""",
        )) {
            val directErr = assertThrows(KoderaMobileFfiFailure::class.java) {
                ZeroPayloadWakeupEnvelope.admit(dupJson.toByteArray(Charsets.UTF_8))
            }
            assertEquals(KoderaMobileFfiError.INVALID_JSON, directErr.reason)
            val dupHex = KoderaMobileFfiBridge.encodeHex(dupJson.toByteArray(Charsets.UTF_8))
            val bridgeErr = assertThrows(KoderaMobileFfiFailure::class.java) {
                bridge.invoke(KoderaFfiPacket("""{"op":"wakeup_envelope_admit","payload_hex":"$dupHex"}""".toByteArray(Charsets.UTF_8)))
            }
            assertEquals(KoderaMobileFfiError.INVALID_JSON, bridgeErr.reason)
        }

        for (invalidKey in listOf(
            "invalid_wakeup_nonstring_transport_json",
            "invalid_wakeup_unknown_transport_json",
            "invalid_wakeup_bad_epoch_json",
        )) {
            val hex = KoderaMobileFfiBridge.encodeHex(vectors.getValue(invalidKey).toByteArray(Charsets.UTF_8))
            val err = assertThrows(invalidKey, KoderaMobileFfiFailure::class.java) {
                bridge.invoke(KoderaFfiPacket("""{"op":"wakeup_envelope_admit","payload_hex":"$hex"}""".toByteArray(Charsets.UTF_8)))
            }
            assertEquals(invalidKey, KoderaMobileFfiError.INVALID_INPUT, err.reason)
        }

        val customBridge = KoderaMobileFfiBridge(PacketDispatcher { req ->
            val text = String(req.payloadBytes(), Charsets.UTF_8)
            if (text.contains("replay")) {
                throw KoderaMobileFfiFailure(KoderaMobileFfiError.REPLAY_DETECTED)
            }
            KoderaFfiPacket("""{"ok":true,"valid":true}""".toByteArray(Charsets.UTF_8), status = 0)
        })
        val okCustom = customBridge.invoke(KoderaFfiPacket("""{"op":"reaction_validate","key":"👍"}""".toByteArray(Charsets.UTF_8)))
        assertEquals("""{"ok":true,"valid":true}""", String(okCustom.payloadBytes(), Charsets.UTF_8))
        val errCustom = assertThrows(KoderaMobileFfiFailure::class.java) {
            customBridge.invoke(KoderaFfiPacket("""{"op":"replay"}""".toByteArray(Charsets.UTF_8)))
        }
        assertEquals(KoderaMobileFfiError.REPLAY_DETECTED, errCustom.reason)

        for (extraInvalid in listOf(
            """{"wakeup_id":"01935800-0000-7000-8000-000000000301","organisation_id":"00000000-0000-4000-8000-000000000001","sync_hint":"sync_1","epoch_ms":-5}""",
            """{"wakeup_id":"01935800-0000-7000-8000-000000000301","organisation_id":"00000000-0000-4000-8000-000000000001","sync_hint":"sync_1","epoch_ms":1.5}""",
            """{"wakeup_id":"01935800-0000-7000-8000-000000000301","organisation_id":"00000000-0000-4000-8000-000000000001","sync_hint":"sync_1","transport":null}""",
        )) {
            val err = assertThrows(KoderaMobileFfiFailure::class.java) {
                ZeroPayloadWakeupEnvelope.admit(extraInvalid.toByteArray(Charsets.UTF_8))
            }
            assertEquals(KoderaMobileFfiError.INVALID_INPUT, err.reason)
        }
    }

    /** Every line of `mobile-vault-v2.txt`, read and checked; the key set must equal the file's exactly. */
    @Test
    fun everyKdv2VaultVectorMatchesTheRustReference() {
        val vectors = loadSharedVectors("mobile-vault-v2")
        val covered = LinkedHashSet<String>()
        fun value(key: String): String {
            covered += key
            return checkNotNull(vectors[key]) { "missing vector $key" }
        }
        fun hex(key: String): ByteArray = KoderaMobileFfiBridge.decodeHex(value(key))
        fun json(key: String): ByteArray = value(key).toByteArray(Charsets.UTF_8)
        fun refused(reason: VaultV2Error? = null, block: () -> Unit) {
            val failure = assertThrows(VaultV2Failure::class.java) { block() }
            if (reason != null) assertEquals(reason, failure.reason)
        }

        val issuer = value("issuer")
        val installationId = value("installation_id")
        val alice = VaultAccount(value("server_name"), value("user_id"))
        val bob = VaultAccount(value("server_name_2"), value("user_id_2"))
        val key = Kdv2SessionVaultCodec.key(hex("public_fixture_vault_v2_material"))
        val entry = IssuerVaultEntry(issuer, installationId)
        val withoutId = IssuerVaultEntry(issuer, null)
        for ((account, suffix, recordName, sealedName) in listOf(
            listOf(alice, "", "session_record_json", "vault_sealed_kdv2_hex"),
            listOf(bob, "_2", "session_record_notifications_json", "vault_sealed_notifications_kdv2_hex"),
        )) {
            account as VaultAccount; suffix as String; recordName as String; sealedName as String
            val record = MatrixSessionRecord.fromCanonicalJson(json(recordName))
            val plain = record.toCanonicalJson()
            assertArrayEquals(json(recordName), plain)
            assertArrayEquals(hex("vault_v2_aad${suffix}_hex"), Kdv2SessionVaultCodec.aad(issuer, account))
            val sealed = Kdv2SessionVaultCodec.seal(plain, issuer, account, key, hex("public_fixture_vault_v2_nonce$suffix"))
            assertArrayEquals(hex(sealedName), sealed)
            assertArrayEquals(plain, Kdv2SessionVaultCodec.open(sealed, issuer, account, key))
            entry.insertSealed(account, sealed)
            if (account == alice) {
                withoutId.insertSealed(account, sealed)
                assertArrayEquals(hex("vault_v2_plaintext_hex"), plain)
                assertEquals(listOf("fixture-pusher-a", "fixture-pusher-b"), record.pusherIds)
                assertEquals(MatrixSessionRole.APP, record.role)
            } else {
                assertEquals(MatrixSessionRole.NOTIFICATIONS, record.role)
                assertEquals(null, record.refreshToken)
            }
            // A fresh-nonce seal under the same binding opens to the same canonical record.
            val fresh = Kdv2SessionVaultCodec.seal(plain, issuer, account, key)
            assertFalse(fresh.contentEquals(sealed))
            assertArrayEquals(plain, entry.copy().apply { insertSealed(account, fresh) }.openSession(account, key)!!.toCanonicalJson())
        }
        // Bob's server name sorts first, so the entry lists him first whatever the insertion order.
        assertEquals(listOf(bob, alice), entry.accounts)
        for ((actual, name) in listOf(entry to "issuer_entry_json", withoutId to "issuer_entry_without_installation_id_json")) {
            val expected = json(name)
            assertArrayEquals(expected, actual.toCanonicalBytes())
            assertEquals(expected.size.toLong(), actual.canonicalJsonLength())
            val decoded = IssuerVaultEntry.fromCanonicalJson(expected)
            assertEquals(actual.installationId, decoded.installationId)
            assertEquals(actual.accounts, decoded.accounts)
            for (account in actual.accounts) assertArrayEquals(actual.sealedSession(account), decoded.sealedSession(account))
        }
        assertEquals(
            json("session_record_json").toString(Charsets.UTF_8),
            String(entry.openSession(alice, key)!!.toCanonicalJson(), Charsets.UTF_8),
        )

        // Raw migration: the KDV1 fixture of mobile-ffi-v1.txt re-sealed byte for byte under KDV2.
        val organisation = value("migration_kdv1_organisation")
        val device = value("migration_kdv1_device_id")
        val legacyKey = Kdv2SessionVaultCodec.key(hex("migration_kdv1_material"))
        val newKey = Kdv2SessionVaultCodec.key(hex("migration_kdv2_material"))
        val migrated = Kdv2SessionVaultCodec.migrateRaw(hex("migration_kdv1_sealed_hex"), organisation, device, legacyKey,
            issuer, alice, newKey, hex("migration_kdv2_nonce"))
        assertArrayEquals(hex("migration_expected_kdv2_hex"), migrated)
        assertArrayEquals(hex("migration_plaintext_hex"), Kdv2SessionVaultCodec.open(migrated, issuer, alice, newKey))
        // Typed migration, plain and with `"` and `\` in both tokens.
        for (prefix in listOf("migration_v1_session_", "migration_escaped_v1_session_")) {
            val plain = json("${prefix}json")
            val legacy = Kdv1SessionVaultCodec.seal(organisation, device, hex("migration_kdv1_material"),
                hex("${prefix}kdv1_nonce"), plain)
            assertArrayEquals(hex("${prefix}kdv1_sealed_hex"), legacy)
            val issuedAt = value("${prefix}issued_at_ms").toLong()
            val sealed = Kdv2SessionVaultCodec.migrateSession(legacy, organisation, device, legacyKey, issuer, alice, newKey,
                issuedAt, hex("${prefix}kdv2_nonce"))
            assertArrayEquals(hex("${prefix}expected_kdv2_hex"), sealed)
            val opened = Kdv2SessionVaultCodec.open(sealed, issuer, alice, newKey)
            assertArrayEquals(json("${prefix}expected_record_json"), opened)
            val record = MatrixSessionRecord.fromCanonicalJson(opened)
            assertEquals(issuedAt, record.issuedAtMs)
            assertTrue(record.pusherIds.isEmpty())
            if (prefix.contains("escaped")) {
                assertEquals(value("migration_escaped_v1_access_token"), record.accessToken)
                assertEquals(value("migration_escaped_v1_refresh_token"), record.refreshToken)
            }
            // The legacy blob is untouched by a migration, so a failed one leaves it readable.
            assertArrayEquals(plain, Kdv1SessionVaultCodec.open(organisation, device, hex("migration_kdv1_material"), legacy))
        }

        // Refused frames: unknown versions, a truncated header, and a KDV1 blob offered to the KDV2 opener.
        refused(VaultV2Error.UNKNOWN_VERSION) { Kdv2SessionVaultCodec.open(hex("refused_kdv0_hex"), issuer, alice, key) }
        refused(VaultV2Error.UNKNOWN_VERSION) { Kdv2SessionVaultCodec.open(hex("refused_kdv3_hex"), issuer, alice, key) }
        refused(VaultV2Error.TRUNCATED) { Kdv2SessionVaultCodec.open(hex("refused_truncated_hex"), issuer, alice, key) }
        refused(VaultV2Error.VERSION_MISMATCH) {
            Kdv2SessionVaultCodec.open(hex("migration_kdv1_sealed_hex"), issuer, alice, key)
        }
        refused(VaultV2Error.VERSION_MISMATCH) {
            Kdv2SessionVaultCodec.openV1Checked(hex("vault_sealed_kdv2_hex"), organisation, device, legacyKey)
        }
        // Refused identifiers, and the one admitted development loopback issuer.
        refused(VaultV2Error.INVALID_INPUT) { IssuerVaultEntry(issuer, value("refused_noncanonical_installation_id")) }
        for (name in listOf("no_host", "userinfo", "uppercase_host", "http_non_loopback")) {
            refused(VaultV2Error.INVALID_INPUT) { IssuerVaultEntry(value("refused_issuer_$name"), null) }
        }
        val badIpv6 = value("refused_server_name_bad_ipv6")
        refused(VaultV2Error.INVALID_INPUT) { VaultAccount(badIpv6, "@a:$badIpv6") }
        IssuerVaultEntry(value("admitted_dev_loopback_issuer"), null)

        // One mutation per bound field, and the frame's nonce, ciphertext and tag.
        val sealed = checkNotNull(entry.sealedSession(alice))
        val otherUser = VaultAccount(alice.serverName, "@other:${alice.serverName}")
        val otherServer = VaultAccount("other.example.test", alice.userId.substringBefore(':') + ":other.example.test")
        for ((boundIssuer, account) in listOf("$issuer/other" to alice, issuer to otherServer, issuer to otherUser, issuer to bob)) {
            refused(VaultV2Error.AUTHENTICATION_FAILED) { Kdv2SessionVaultCodec.open(sealed, boundIssuer, account, key) }
        }
        refused(VaultV2Error.AUTHENTICATION_FAILED) {
            Kdv2SessionVaultCodec.open(sealed, issuer, alice, Kdv2SessionVaultCodec.key(ByteArray(32)))
        }
        for (index in 4 until sealed.size) {
            val tampered = sealed.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            refused(VaultV2Error.AUTHENTICATION_FAILED) { Kdv2SessionVaultCodec.open(tampered, issuer, alice, key) }
        }

        assertEquals(52, covered.size)
        assertEquals(vectors.keys, covered)
    }

    @Test
    fun kdv2IdentifierAdmissionMatchesRustsGrammar() {
        fun admitsServer(server: String): Boolean =
            runCatching { VaultAccount(server, "@a:$server") }.isSuccess
        for (server in listOf("[::1]:65535", "[::ffff:192.168.0.1]", "[::]", "[1::]", "[1:2:3:4:5:6:7:8]", "[1:2:3:4:5:6:1.2.3.4]",
            "[::1.2.3.4]", "[0000:0:0:0:0:0:0:1]", "example.test:8448", "127.0.0.1", "a-b.c")) {
            assertTrue(server, admitsServer(server))
        }
        for (server in listOf("[1:00000::2]", "[::ffff:192.168.01.1]", "[::1]:00080", "[1:2:3]", "[::1", "[1:2:3:4:5:6:7:8:9]",
            "[1::2::3]", "[1:2:3:4:5:6:7::]x", "[1:2:3:4:5:6:7:1.2.3.4]", "[1.2.3.4::]", "[::256.1.1.1]", "[::1]:65536", "[::1]:0",
            "[::A]", "Example.test", "-a.test", "a-.test", "a..test", "", "a.test:", "a.test:1:2", "a_b.test", "a.test/x",
            "a".repeat(64) + ".test")) {
            assertFalse(server, admitsServer(server))
        }
        for (user in listOf("@A:a.test", "@:a.test", "a:a.test", "@a:b.test", "@a b:a.test", "@a:a.test:1")) {
            assertFalse(user, runCatching { VaultAccount("a.test", user) }.isSuccess)
        }
        VaultAccount("a.test", "@a.b_c=d-e/f+g:a.test")
        for (issuer in listOf("https://id.test", "https://id.test:8443/realms/x", "https://[::1]:8443/r", "http://127.0.0.1:8080")) {
            IssuerVaultEntry(issuer, null)
        }
        for (issuer in listOf("https://id.test/", "https://id.test?x", "https://id.test#x", "ftp://id.test", "http://localhost",
            "http://10.0.2.2:8080", "https://id.test:0", "https://id.\"test", "https://id.test/" + "a".repeat(497))) {
            assertFalse(issuer, runCatching { IssuerVaultEntry(issuer, null) }.isSuccess)
        }
        for (id in listOf("AAECAwQFBgcICQoLDA0ODw", "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")) IssuerVaultEntry("https://id.test", id)
        for (id in listOf("AAECAwQFBgcICQoLDA0OD", "AAECAwQFBgcICQoLDA0ODw=", "AAECAwQFBgcICQoLDA0OD+", "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8g")) {
            assertFalse(id, runCatching { IssuerVaultEntry("https://id.test", id) }.isSuccess)
        }
        val minted = IssuerVaultEntry.mintInstallationId(java.security.SecureRandom())
        assertEquals(22, minted.length)
        IssuerVaultEntry("https://id.test", minted)
    }

    @Test
    fun kdv2RecordJsonIsCanonicalOnlyAndNeverHtmlEscaped() {
        val vectors = loadSharedVectors("mobile-vault-v2")
        val record = vectors.getValue("session_record_json")
        for (bad in listOf(" $record", "$record ", record.replace("https://", "http://"),
            record.replace("fixture-pusher-a", "fixture-pusher-b"), record.replace("\"app\"", "\"admin\""),
            record.replace("\"app\"", "\"\\u0061pp\""), record.replace("matrix.example.test", "matrix.example.test\\/"),
            record.replace(",\"refresh_token\":\"syr_fixture_refresh_aaaa\"", ",\"refresh_token\":null"),
            record.replace("1732320000123", "1732320000123.0"), record.replace("{", "{\"extra\":1,"))) {
            assertThrows(bad, VaultV2Failure::class.java) { MatrixSessionRecord.fromCanonicalJson(bad.toByteArray()) }
        }
        // `=`, `<`, `>`, `&` and `'` are written as themselves; only `"` and `\` are escaped, and only in tokens.
        val html = MatrixSessionRecord(MatrixSessionRole.APP, "https://matrix.example.test", "DEV=<>&'",
            "a=b<c>d&e'f\"g\\h/i", "r=", listOf("p=1", "p<2"), 0L)
        val expected = "{\"access_token\":\"a=b<c>d&e'f\\\"g\\\\h/i\",\"device_id\":\"DEV=<>&'\"," +
            "\"homeserver_origin\":\"https://matrix.example.test\",\"issued_at_ms\":0,\"pusher_ids\":[\"p<2\",\"p=1\"]," +
            "\"refresh_token\":\"r=\",\"role\":\"app\"}"
        assertEquals(expected, String(html.toCanonicalJson(), Charsets.US_ASCII))
        assertArrayEquals(html.toCanonicalJson(), MatrixSessionRecord.fromCanonicalJson(expected.toByteArray()).toCanonicalJson())
        for (field in listOf("\"x", "x\\")) {
            assertThrows(VaultV2Failure::class.java) {
                MatrixSessionRecord(MatrixSessionRole.APP, "https://m.test", field, "a", null, emptyList(), 0L)
            }
        }
        assertThrows(VaultV2Failure::class.java) {
            MatrixSessionRecord(MatrixSessionRole.APP, "https://m.test", "D", "a", null, emptyList(), 0x1_0000_0000_0000L)
        }
        assertThrows(VaultV2Failure::class.java) {
            MatrixSessionRecord(MatrixSessionRole.APP, "https://m.test", "D", "a", null, (0..16).map { "p$it" }, 0L)
        }
        assertThrows(VaultV2Failure::class.java) {
            MatrixSessionRecord(MatrixSessionRole.APP, "https://m.test", "D", "a".repeat(4097), null, emptyList(), 0L)
        }

        // A KDV1 payload as this app wrote it (Gson escapes `=` and friends as \\u003d) converts to the plain record.
        val account = VaultAccount(vectors.getValue("server_name"), vectors.getValue("user_id"))
        val gson = "{\"version\":1,\"homeserver_origin\":\"https://matrix.example.test\",\"server_name\":\"matrix.example.test\"," +
            "\"user_id\":\"${account.userId}\",\"device_id\":\"DEV01\",\"access_token\":\"tok\\u003d\\u003c\\u0026\\u0027\"}"
        val converted = MatrixSessionRecord.fromKdv1PersistedSessionJson(gson.toByteArray(), account, 7L)
        assertEquals("tok=<&'", converted.accessToken)
        assertEquals(null, converted.refreshToken)
        assertEquals("{\"access_token\":\"tok=<&'\",\"device_id\":\"DEV01\",\"homeserver_origin\":\"https://matrix.example.test\"," +
            "\"issued_at_ms\":7,\"pusher_ids\":[],\"role\":\"app\"}", String(converted.toCanonicalJson(), Charsets.US_ASCII))
        val legacy = vectors.getValue("migration_v1_session_json")
        MatrixSessionRecord.fromKdv1PersistedSessionJson(" ${legacy.replace("https", "\\u0068ttps")}".toByteArray(), account, 1L)
        for (bad in listOf(legacy.replace("\"version\":1", "\"version\":2"), legacy.replace("\"version\":1", "\"version\":1,\"\\u0076ersion\":1"),
            legacy.replace("\"version\":1", "\"version\":1,\"x\":1"), legacy.replace("KDRFIXTUREV1", "KDR FIXTURE"),
            legacy.replace("matrix.example.test\",", "other.example.test\","))) {
            assertThrows(bad, VaultV2Failure::class.java) {
                MatrixSessionRecord.fromKdv1PersistedSessionJson(bad.toByteArray(), account, 1L)
            }
        }
    }

    @Test
    fun kdv2EntryBoundsRefuseAnyChangeThatWouldOutgrowTheParser() {
        val issuer = "https://id.test"
        fun account(n: Int) = VaultAccount("a.test", "@u$n:a.test")
        val smallest = Kdv2SessionVaultCodec.MAGIC + ByteArray(29)
        val largest = smallest + ByteArray(Kdv2SessionVaultCodec.MAX_PLAINTEXT_BYTES - 1)
        val entry = IssuerVaultEntry(issuer, null)
        for (i in 0 until 64) entry.insertSealed(account(i), smallest)
        assertThrows(VaultV2Failure::class.java) { entry.insertSealed(account(64), smallest) }
        assertThrows(VaultV2Failure::class.java) { entry.insertSealed(account(0), smallest + ByteArray(Kdv2SessionVaultCodec.MAX_PLAINTEXT_BYTES)) }
        assertThrows(VaultV2Failure::class.java) { entry.insertSealed(account(0), Kdv1SessionVaultCodec.MAGIC + ByteArray(29)) }
        for (i in 0 until 7) entry.insertSealed(account(i), largest)
        val extra = ((IssuerVaultEntry.MAX_JSON_BYTES - entry.canonicalJsonLength()) / 2).toInt()
        val last = smallest + ByteArray(extra)
        entry.insertSealed(account(7), last)
        val encoded = entry.toCanonicalBytes()
        assertTrue(encoded.size in IssuerVaultEntry.MAX_JSON_BYTES - 1..IssuerVaultEntry.MAX_JSON_BYTES)
        assertThrows(VaultV2Failure::class.java) { entry.insertSealed(account(7), last + ByteArray(1)) }
        assertThrows(VaultV2Failure::class.java) { entry.setInstallationId("AAECAwQFBgcICQoLDA0ODw") }
        assertArrayEquals(encoded, entry.toCanonicalBytes())
        assertEquals(64, IssuerVaultEntry.fromCanonicalJson(encoded).accounts.size)
        assertTrue(entry.removeSession(account(63)))
        assertFalse(entry.removeSession(account(63)))
        // Entry JSON in any other spelling, version or shape is refused.
        val small = IssuerVaultEntry(issuer, "AAECAwQFBgcICQoLDA0ODw").apply { insertSealed(account(1), smallest) }
        val text = small.toCanonicalJson()
        IssuerVaultEntry.fromCanonicalJson(text.toByteArray())
        for (bad in listOf(" $text", text.replace("\"v\":2", "\"v\":3"), text.replace("4b445632", "4B445632"),
            text.replace("\"sessions\":[", "\"sessions\":[{\"sealed_hex\":\"${KoderaMobileFfiBridge.encodeHex(smallest)}\",\"server_name\":\"a.test\",\"user_id\":\"@u1:a.test\"},"),
            text.replace("\"installation_id\":\"AAECAwQFBgcICQoLDA0ODw\",", "\"installation_id\":null,"),
            text.replace("4b445632", "4b445631"))) {
            assertThrows(bad, VaultV2Failure::class.java) { IssuerVaultEntry.fromCanonicalJson(bad.toByteArray()) }
        }
    }
}
