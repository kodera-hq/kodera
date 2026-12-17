package io.kodera.android.client.confidential

import io.kodera.android.client.DocsWorkspaceController
import io.kodera.android.domain.DocsPadSummary
import io.kodera.android.domain.DocsWorkspaceError
import io.kodera.android.domain.DocsWorkspaceFailure
import io.kodera.android.domain.DocsWorkspaceScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ConfidentialBoundaryAndComposerTests {
    private val orgId = "11111111-1111-4111-8111-111111111111"
    private val channelId = "22222222-2222-4222-8222-222222222222"
    private val roomId = "33333333-3333-4333-8333-333333333333"
    private val deviceOwn = "44444444-4444-4444-8444-444444444444"
    private val devicePeer = "55555555-5555-4555-8555-555555555555"
    private val deviceOther = "66666666-6666-4666-8666-666666666666"
    private val attachmentId = "77777777-7777-4777-8777-777777777777"
    private val attachmentRef = "88888888-8888-4888-8888-888888888888"
    private val keyA = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
    private val keyB = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB="
    private val keyC = "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC="
    private val masterB = "MMMMMMMMMMMMMMMMMMMMMMMMMMMMMMMMMMMMMMMMMMM="
    private val validSha256 = "a".repeat(64)

    @Test
    fun stickyBoundaryNeverFallsBackToPlaintextAfterConfidentialOrEncryptedObservation() {
        val tracker = ConfidentialBoundaryTracker()
        val channelKey = "$orgId:$channelId"

        val unknown = tracker.observeChannelFlag(channelKey, null)
        assertEquals(ConfidentialBoundaryState.Unknown, unknown)
        assertFalse(unknown.permitsPlaintext)

        val marked = tracker.observeChannelFlag(channelKey, true)
        assertEquals(ConfidentialBoundaryState.ConfidentialUnavailable, marked)
        assertFalse(marked.permitsPlaintext)
        assertTrue(tracker.isProtected(channelKey))

        // Removing or flipping marker yields sticky Quarantined — NEVER Ordinary/plaintext.
        val downgradedFalse = tracker.observeChannelFlag(channelKey, false)
        assertEquals(ConfidentialBoundaryState.Quarantined(ConfidentialQuarantineReason.MARKER_REMOVED), downgradedFalse)
        assertFalse(downgradedFalse.permitsPlaintext)

        val downgradedNull = tracker.observeChannelFlag(channelKey, null)
        assertEquals(ConfidentialBoundaryState.Quarantined(ConfidentialQuarantineReason.MARKER_REMOVED), downgradedNull)
        assertFalse(downgradedNull.permitsPlaintext)

        // Even re-marking true stays Quarantined for the session.
        val reMarked = tracker.observeChannelFlag(channelKey, true)
        assertEquals(ConfidentialBoundaryState.Quarantined(ConfidentialQuarantineReason.MARKER_REMOVED), reMarked)
        assertFalse(reMarked.permitsPlaintext)

        tracker.clear()
        assertFalse(tracker.isProtected(channelKey))
        val ordinaryAfterClear = tracker.observeChannelFlag(channelKey, false)
        assertEquals(ConfidentialBoundaryState.Ordinary, ordinaryAfterClear)
        assertTrue(ordinaryAfterClear.permitsPlaintext)
    }

    @Test
    fun roomStateObservationQuarantinesEncryptionWithoutMarkerAndInvalidBoundaries() {
        val tracker = ConfidentialBoundaryTracker()
        val encryptedWithoutMarker = tracker.observeRoomState(
            "org:chan-enc",
            ConfidentialChannelObservation(isConfidential = false, hasEncryptionState = true),
        )
        assertEquals(
            ConfidentialBoundaryState.Quarantined(ConfidentialQuarantineReason.MARKER_REMOVED),
            encryptedWithoutMarker,
        )
        assertFalse(encryptedWithoutMarker.permitsPlaintext)

        val publicCommunityConfidential = tracker.observeRoomState(
            "org:chan-community",
            ConfidentialChannelObservation(isConfidential = true, isPublicCommunity = true),
        )
        assertEquals(
            ConfidentialBoundaryState.Quarantined(ConfidentialQuarantineReason.INVALID_BOUNDARY),
            publicCommunityConfidential,
        )
        assertFalse(publicCommunityConfidential.permitsPlaintext)

        val untrustedCreator = tracker.observeRoomState(
            "org:chan-creator",
            ConfidentialChannelObservation(isConfidential = true, markerCreatorTrusted = false),
        )
        assertEquals(
            ConfidentialBoundaryState.Quarantined(ConfidentialQuarantineReason.INVALID_BOUNDARY),
            untrustedCreator,
        )

        val unknownAlgorithm = tracker.observeRoomState(
            "org:chan-alg",
            ConfidentialChannelObservation(isConfidential = true, algorithm = "io.kodera.unknown.v99"),
        )
        assertEquals(
            ConfidentialBoundaryState.Quarantined(ConfidentialQuarantineReason.INVALID_BOUNDARY),
            unknownAlgorithm,
        )
    }

    @Test
    fun classifySessionRequiresExactRosterMatchAndPinnedMasterKeys() {
        val ownEntry = ConfidentialRosterEntry(deviceOwn, keyA, ByteArray(32) { 1 })
        val peerEntry = ConfidentialRosterEntry(devicePeer, keyB, ByteArray(32) { 2 })
        val ownIdentity = ConfidentialOwnDeviceIdentity(deviceOwn, keyA)

        val verified = ConfidentialBoundaryTracker.classifySession(
            ConfidentialSessionEvidence(
                sessionReady = true,
                rekeyRequired = false,
                roster = listOf(ownEntry, peerEntry),
                devices = listOf(
                    ConfidentialDiscoveredDevice(deviceOwn, ConfidentialDeviceVerificationState.SIGNED, keyA, null),
                    ConfidentialDiscoveredDevice(devicePeer, ConfidentialDeviceVerificationState.SIGNED, keyB, masterB),
                ),
                trustedMasterKeys = mapOf(devicePeer to masterB),
                own = ownIdentity,
            )
        )
        assertEquals(ConfidentialBoundaryState.ConfidentialVerified, verified)
        assertFalse(verified.permitsPlaintext)

        // Missing user pin -> Unverified.
        val unpinned = ConfidentialBoundaryTracker.classifySession(
            ConfidentialSessionEvidence(
                sessionReady = true,
                rekeyRequired = false,
                roster = listOf(ownEntry, peerEntry),
                devices = listOf(
                    ConfidentialDiscoveredDevice(deviceOwn, ConfidentialDeviceVerificationState.SIGNED, keyA, null),
                    ConfidentialDiscoveredDevice(devicePeer, ConfidentialDeviceVerificationState.SIGNED, keyB, masterB),
                ),
                trustedMasterKeys = emptyMap(),
                own = ownIdentity,
            )
        )
        assertEquals(ConfidentialBoundaryState.ConfidentialUnverified, unpinned)

        // Rekey required -> Unverified.
        val rekey = ConfidentialBoundaryTracker.classifySession(
            ConfidentialSessionEvidence(
                sessionReady = true,
                rekeyRequired = true,
                roster = listOf(ownEntry, peerEntry),
                devices = listOf(
                    ConfidentialDiscoveredDevice(deviceOwn, ConfidentialDeviceVerificationState.SIGNED, keyA, null),
                    ConfidentialDiscoveredDevice(devicePeer, ConfidentialDeviceVerificationState.SIGNED, keyB, masterB),
                ),
                trustedMasterKeys = mapOf(devicePeer to masterB),
                own = ownIdentity,
            )
        )
        assertEquals(ConfidentialBoundaryState.ConfidentialUnverified, rekey)

        // Equal sizes with disjoint device sets ([own, B] vs [B, C]) -> Unverified.
        val disjoint = ConfidentialBoundaryTracker.classifySession(
            ConfidentialSessionEvidence(
                sessionReady = true,
                rekeyRequired = false,
                roster = listOf(ownEntry, peerEntry),
                devices = listOf(
                    ConfidentialDiscoveredDevice(devicePeer, ConfidentialDeviceVerificationState.SIGNED, keyB, masterB),
                    ConfidentialDiscoveredDevice(deviceOther, ConfidentialDeviceVerificationState.SIGNED, keyC, masterB),
                ),
                trustedMasterKeys = mapOf(devicePeer to masterB, deviceOther to masterB),
                own = ownIdentity,
            )
        )
        assertEquals(ConfidentialBoundaryState.ConfidentialUnverified, disjoint)

        // Not ready -> Unavailable.
        val notReady = ConfidentialBoundaryTracker.classifySession(
            ConfidentialSessionEvidence(
                sessionReady = false,
                rekeyRequired = false,
                roster = listOf(ownEntry),
                devices = listOf(ConfidentialDiscoveredDevice(deviceOwn, ConfidentialDeviceVerificationState.SIGNED, keyA, null)),
                trustedMasterKeys = emptyMap(),
                own = ownIdentity,
            )
        )
        assertEquals(ConfidentialBoundaryState.ConfidentialUnavailable, notReady)
    }

    @Test
    fun unsupportedFeatureRefusalsCoverMegolmCallsAndPages() {
        assertEquals(
            ConfidentialUnsupportedReason.LEGACY_ENCRYPTION,
            ConfidentialBoundaryTracker.checkFeatureSupport(
                isConfidentialOrQuarantined = true,
                algorithm = ConfidentialProtocolConstants.ALGORITHM_LEGACY_MEGOLM,
                requestedFeature = ConfidentialRequestedFeature.MESSAGING,
            ),
        )
        assertNull(
            ConfidentialBoundaryTracker.checkFeatureSupport(
                isConfidentialOrQuarantined = true,
                algorithm = ConfidentialProtocolConstants.ALGORITHM_OPEN_MLS,
                requestedFeature = ConfidentialRequestedFeature.MESSAGING,
            ),
        )
        assertEquals(
            ConfidentialUnsupportedReason.CONFIDENTIAL_CALLS,
            ConfidentialBoundaryTracker.checkFeatureSupport(
                isConfidentialOrQuarantined = true,
                requestedFeature = ConfidentialRequestedFeature.VOICE_OR_VIDEO_CALL,
            ),
        )
        assertEquals(
            ConfidentialUnsupportedReason.CONFIDENTIAL_PAGES,
            ConfidentialBoundaryTracker.checkFeatureSupport(
                isConfidentialOrQuarantined = true,
                requestedFeature = ConfidentialRequestedFeature.PAGES_DOCUMENT,
            ),
        )
        assertNull(
            ConfidentialBoundaryTracker.checkFeatureSupport(
                isConfidentialOrQuarantined = false,
                requestedFeature = ConfidentialRequestedFeature.VOICE_OR_VIDEO_CALL,
            ),
        )

        // Production DocsWorkspaceController refuses confidential channels cleanly AND blocks switchScope into confidential.
        val docsScope = DocsWorkspaceScope(organisationId = orgId, channelId = channelId)
        val otherChannelId = "99999999-9999-4999-8999-999999999999"
        val ordinaryDocsScope = DocsWorkspaceScope(organisationId = orgId, channelId = otherChannelId)
        val docs = DocsWorkspaceController(
            scope = docsScope,
            isConfidentialChannel = true,
        )
        assertEquals(ConfidentialUnsupportedReason.CONFIDENTIAL_PAGES, docs.confidentialRefusal())
        try {
            docs.beginLocalPreview(
                listOf(DocsPadSummary(docsScope, "pad-1", "Notes", "https://docs.kodera.test/p/1", 1_700_000_000L))
            )
            fail("Expected confidential Pages refusal")
        } catch (error: DocsWorkspaceFailure) {
            assertEquals(DocsWorkspaceError.UNAUTHORISED_UPDATE, error.reason)
        }

        // Ordinary Docs controller with live scope guard cannot switch into a confidential/quarantined channel,
        // and revokes existing previews immediately when confidentiality activates on its current scope.
        var flippedConfidential = false
        val guardedDocs = DocsWorkspaceController(
            scope = ordinaryDocsScope,
            isConfidentialChannel = false,
            isScopeConfidential = { target -> target.channelId == channelId || flippedConfidential },
        )
        val preview = guardedDocs.beginLocalPreview(
            listOf(DocsPadSummary(ordinaryDocsScope, "pad-2", "Public", "https://docs.kodera.test/p/2", 1_700_000_000L))
        )
        assertNotNull(guardedDocs.previewSnapshot(preview))
        try {
            guardedDocs.switchScope(docsScope)
            fail("Expected switchScope to confidential channel to be refused")
        } catch (error: DocsWorkspaceFailure) {
            assertEquals(DocsWorkspaceError.UNAUTHORISED_UPDATE, error.reason)
        }
        assertNull(guardedDocs.previewSnapshot(preview))

        // Open preview while ordinary -> activate confidentiality -> replacePads throws & previewSnapshot returns null.
        val livePreview = guardedDocs.beginLocalPreview(
            listOf(DocsPadSummary(ordinaryDocsScope, "pad-3", "Public 2", "https://docs.kodera.test/p/3", 1_700_000_000L))
        )
        assertNotNull(guardedDocs.previewSnapshot(livePreview))
        flippedConfidential = true
        try {
            guardedDocs.replacePads(
                livePreview,
                listOf(DocsPadSummary(ordinaryDocsScope, "pad-4", "Updated", "https://docs.kodera.test/p/4", 1_700_000_001L)),
            )
            fail("Expected replacePads to refuse once confidentiality activates")
        } catch (error: DocsWorkspaceFailure) {
            assertEquals(DocsWorkspaceError.UNAUTHORISED_UPDATE, error.reason)
        }
        assertNull(guardedDocs.previewSnapshot(livePreview))

        // Direct previewSnapshot revocation when confidentiality activates without replacePads.
        flippedConfidential = false
        val snapshotPreview = guardedDocs.beginLocalPreview(
            listOf(DocsPadSummary(ordinaryDocsScope, "pad-5", "Public 3", "https://docs.kodera.test/p/5", 1_700_000_002L))
        )
        assertNotNull(guardedDocs.previewSnapshot(snapshotPreview))
        flippedConfidential = true
        assertNull(guardedDocs.previewSnapshot(snapshotPreview))

        // Direct snapshot() guard clears retained pads & preview immediately without waiting for previewSnapshot().
        flippedConfidential = false
        guardedDocs.beginLocalPreview(
            listOf(DocsPadSummary(ordinaryDocsScope, "pad-6", "Public 4", "https://docs.kodera.test/p/6", 1_700_000_003L))
        )
        assertEquals(1, guardedDocs.snapshot().pads.size)
        flippedConfidential = true
        assertTrue(guardedDocs.snapshot().pads.isEmpty())

        // Explicit revalidateConfidentiality() clears retained pads and notifies active observe() listeners immediately.
        flippedConfidential = false
        val observedPreview = guardedDocs.beginLocalPreview(
            listOf(DocsPadSummary(ordinaryDocsScope, "pad-7", "Observed", "https://docs.kodera.test/p/7", 1_700_000_004L))
        )
        val updates = mutableListOf<io.kodera.android.domain.DocsWorkspaceState?>()
        val sub = guardedDocs.observe(observedPreview) { updates.add(it) }
        try {
            assertEquals(1, updates.size)
            assertNotNull(updates.last())
            flippedConfidential = true
            assertFalse(guardedDocs.revalidateConfidentiality())
            assertTrue(guardedDocs.snapshot().pads.isEmpty())
            assertNull(updates.last())
        } finally {
            sub.close()
        }
    }

    @Test
    fun composerValidatorEnforcesUtf16Utf8SurrogatesAndAttachmentCaps() {
        assertEquals(
            ConfidentialComposerValidationError.EMPTY_MESSAGE,
            ConfidentialComposerValidator.validateMessage("   "),
        )
        assertNull(ConfidentialComposerValidator.validateMessage("", attachmentSizes = listOf(1024L)))

        val exactMax = "a".repeat(ConfidentialProtocolConstants.MAX_TEXT_UTF16_CODE_UNITS)
        assertNull(ConfidentialComposerValidator.validateText(exactMax))
        val overUtf16 = "a".repeat(ConfidentialProtocolConstants.MAX_TEXT_UTF16_CODE_UNITS + 1)
        assertEquals(
            ConfidentialComposerValidationError.TEXT_TOO_LONG_UTF16,
            ConfidentialComposerValidator.validateText(overUtf16),
        )

        // Surrogate pairs vs lone surrogates.
        assertNull(ConfidentialComposerValidator.validateText("Safe \uD83D\uDD12 lock"))
        assertEquals(
            ConfidentialComposerValidationError.LONE_SURROGATE,
            ConfidentialComposerValidator.validateText("Bad \uD800 high"),
        )
        assertEquals(
            ConfidentialComposerValidationError.LONE_SURROGATE,
            ConfidentialComposerValidator.validateText("Bad \uDC00 low"),
        )
        assertEquals(
            ConfidentialComposerValidationError.LONE_SURROGATE,
            ConfidentialComposerValidator.validateText("Reversed \uDC00\uD800"),
        )

        // Attachment count & size caps.
        assertNull(
            ConfidentialComposerValidator.validateMessage(
                "ok",
                attachmentSizes = listOf(1L, 100L, 200L, ConfidentialProtocolConstants.MAX_ATTACHMENT_PLAINTEXT_BYTES),
            )
        )
        assertEquals(
            ConfidentialComposerValidationError.TOO_MANY_ATTACHMENTS,
            ConfidentialComposerValidator.validateMessage("ok", attachmentSizes = listOf(1L, 2L, 3L, 4L, 5L)),
        )
        assertEquals(
            ConfidentialComposerValidationError.ATTACHMENT_TOO_LARGE,
            ConfidentialComposerValidator.validateAttachmentSize(
                ConfidentialProtocolConstants.MAX_ATTACHMENT_PLAINTEXT_BYTES + 1L
            ),
        )
        assertEquals(
            ConfidentialComposerValidationError.ATTACHMENT_EMPTY,
            ConfidentialComposerValidator.validateAttachmentSize(0L),
        )
    }

    @Test
    fun sealedAttachmentPipelineEnforcesExactBoundsAndZeroPlaintextFallback() {
        val staged = listOf(
            ConfidentialStagedAttachment(attachmentId, "report.pdf", "application/pdf", ByteArray(64) { 7 }),
        )
        // Missing sealer fails closed — NEVER falls back to plaintext upload.
        val noSealer = ConfidentialAttachmentPipeline.sealAndUploadAll(orgId, channelId, roomId, staged, sealer = null)
        assertTrue(noSealer is ConfidentialAttachmentPipeline.PrepareOutcome.Failed && noSealer.unavailable)

        // Exact ciphertext size check (`plaintext + 16 B` AES-256-GCM tag): wrong tag length rejected.
        val badTagSealer = object : ConfidentialAttachmentSealer {
            override fun seal(roomId: String, fileName: String, mimeType: String, plaintext: ByteArray): ConfidentialAttachmentSealResult {
                val wrongCiphertext = ByteArray(plaintext.size + 10) { 9 }
                return ConfidentialAttachmentSealResult.Sealed(
                    upload = ConfidentialSealedUploadDescriptor(
                        ciphertextSha256 = validSha256,
                        ciphertextBytes = wrongCiphertext.size.toLong(),
                        ciphertext = wrongCiphertext,
                    ),
                    secret = ConfidentialAttachmentSecretDescriptor(
                        attachmentId = attachmentId,
                        attachmentRef = attachmentRef,
                        keyBase64 = keyA,
                        ivBase64 = "MTIzNDU2Nzg5MDEy",
                        originalName = fileName,
                        originalMime = mimeType,
                        plaintextBytes = plaintext.size.toLong(),
                        ciphertextSha256 = validSha256,
                    ),
                )
            }
            override fun uploadSealed(organisationId: String, channelId: String, descriptor: ConfidentialSealedUploadDescriptor) = attachmentRef
        }
        val badTagOutcome = ConfidentialAttachmentPipeline.sealAndUploadAll(orgId, channelId, roomId, staged, badTagSealer)
        assertEquals(
            ConfidentialAttachmentPipeline.PrepareOutcome.Failed(ConfidentialComposerValidationError.INVALID_ATTACHMENT_METADATA),
            badTagOutcome,
        )

        // Valid AES-256-GCM sealing + opaque application/octet-stream upload succeeds and redacts secrets in toString().
        var uploadedContentType: String? = null
        val validSealer = object : ConfidentialAttachmentSealer {
            override fun seal(roomId: String, fileName: String, mimeType: String, plaintext: ByteArray): ConfidentialAttachmentSealResult {
                val ciphertext = ByteArray(plaintext.size + 16) { 0x5A }
                return ConfidentialAttachmentSealResult.Sealed(
                    upload = ConfidentialSealedUploadDescriptor(
                        ciphertextSha256 = validSha256,
                        ciphertextBytes = ciphertext.size.toLong(),
                        ciphertext = ciphertext,
                    ),
                    secret = ConfidentialAttachmentSecretDescriptor(
                        attachmentId = attachmentId,
                        attachmentRef = attachmentRef,
                        keyBase64 = keyA,
                        ivBase64 = "MTIzNDU2Nzg5MDEy",
                        originalName = fileName,
                        originalMime = mimeType,
                        plaintextBytes = plaintext.size.toLong(),
                        ciphertextSha256 = validSha256,
                    ),
                )
            }
            override fun uploadSealed(organisationId: String, channelId: String, descriptor: ConfidentialSealedUploadDescriptor): String {
                uploadedContentType = descriptor.contentType
                return attachmentRef
            }
        }
        val ok = ConfidentialAttachmentPipeline.sealAndUploadAll(orgId, channelId, roomId, staged, validSealer)
        assertTrue(ok is ConfidentialAttachmentPipeline.PrepareOutcome.Ready)
        assertEquals("application/octet-stream", uploadedContentType)
        val uploadDesc = ConfidentialSealedUploadDescriptor(
            ciphertextSha256 = validSha256,
            ciphertextBytes = 80L,
            ciphertext = ByteArray(80) { 1 },
        )
        assertFalse(uploadDesc.toString().contains(validSha256.take(8)))
        assertTrue(uploadDesc.toString().contains("[redacted]"))
        val secret = (ok as ConfidentialAttachmentPipeline.PrepareOutcome.Ready).descriptors.single()
        assertFalse(secret.toString().contains(keyA))

        // Message codec round-trips cleanly and refuses malformed bytes (returning null, never raw bytes).
        val encoded = ConfidentialMessageCodec.encode("Hello encrypted", listOf(secret))
        val decoded = ConfidentialMessageCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals("Hello encrypted", decoded!!.text)
        assertEquals("report.pdf", decoded.attachments.single().name)
        assertEquals(64L, decoded.attachments.single().sizeBytes)
        assertNull(ConfidentialMessageCodec.decode(byteArrayOf(0x00, 0xFF.toByte(), 0x42)))
    }

    @Test
    fun surfaceStateContractEnforcesTerminalStopAndFailClosedCapabilities() {
        for (stop in ConfidentialRoomStop.entries) {
            val state = ConfidentialSurfaceState.TerminalStop(stop)
            assertFalse(state.showsRetryAction)
            assertFalse(state.showsComposer)
            assertFalse(state.canSendMessages)
            assertTrue(state.preservesReadOnlyHistory)
            assertFalse(state.boundaryState.permitsPlaintext)
        }
        val rekeyReady = ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.VERIFIED, rekeyRequired = true)
        assertTrue(rekeyReady.showsComposer)
        assertFalse(rekeyReady.canSendMessages)
        assertEquals(ConfidentialBoundaryState.ConfidentialUnverified, rekeyReady.boundaryState)

        val verifiedReady = ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.VERIFIED, rekeyRequired = false)
        assertTrue(verifiedReady.showsComposer)
        assertTrue(verifiedReady.canSendMessages)
        assertEquals(ConfidentialBoundaryState.ConfidentialVerified, verifiedReady.boundaryState)

        assertFalse(ConfidentialSurfaceState.ReleaseDisabled.showsComposer)
        assertFalse(ConfidentialSurfaceState.ReleaseDisabled.showsRetryAction)
        assertFalse(ConfidentialSurfaceState.Quarantined(ConfidentialQuarantineReason.MARKER_REMOVED).showsRetryAction)
        assertTrue(ConfidentialSurfaceState.RelayUnavailable(30).showsRetryAction)
        assertTrue(ConfidentialSurfaceState.TransientFailure(ConfidentialRoomFailure.NETWORK).showsRetryAction)
        assertTrue(ConfidentialSurfaceState.TransientFailure(ConfidentialRoomFailure.NETWORK).preservesReadOnlyHistory)
    }
}
