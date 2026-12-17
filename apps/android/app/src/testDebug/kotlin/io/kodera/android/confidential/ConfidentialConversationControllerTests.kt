package io.kodera.android.confidential

import io.kodera.android.client.MatrixRawTimelineEvent
import io.kodera.android.client.MatrixSyncBatch
import io.kodera.android.client.SessionFence
import io.kodera.android.client.confidential.ConfidentialAttachmentSealResult
import io.kodera.android.client.confidential.ConfidentialAttachmentSealer
import io.kodera.android.client.confidential.ConfidentialAttachmentSecretDescriptor
import io.kodera.android.client.confidential.ConfidentialBoundaryState
import io.kodera.android.client.confidential.ConfidentialBoundaryTracker
import io.kodera.android.client.confidential.ConfidentialComposerValidationError
import io.kodera.android.client.confidential.ConfidentialDeliveredMessage
import io.kodera.android.client.confidential.ConfidentialMessageCodec
import io.kodera.android.client.confidential.ConfidentialMessageDeliveryState
import io.kodera.android.client.confidential.ConfidentialProtocolConstants
import io.kodera.android.client.confidential.ConfidentialQuarantineReason
import io.kodera.android.client.confidential.ConfidentialRelayFeatureGate
import io.kodera.android.client.confidential.ConfidentialRoomFailure
import io.kodera.android.client.confidential.ConfidentialRoomStop
import io.kodera.android.client.confidential.ConfidentialSealedUploadDescriptor
import io.kodera.android.client.confidential.ConfidentialSurfaceState
import io.kodera.android.client.confidential.ConfidentialTimelineItem
import io.kodera.android.client.confidential.ConfidentialUnsupportedReason
import io.kodera.android.client.confidential.ConfidentialVerificationLevel
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.session.ChannelConversationController
import io.kodera.android.session.ChannelConversationScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.Executor

class ConfidentialConversationControllerTests {
    private val orgId = "11111111-1111-4111-8111-111111111111"
    private val channelId = "22222222-2222-4222-8222-222222222222"
    private val roomId = "33333333-3333-4333-8333-333333333333"
    private val deviceOwn = "44444444-4444-4444-8444-444444444444"
    private val devicePeer = "55555555-5555-4555-8555-555555555555"
    private val attachmentId = "77777777-7777-4777-8777-777777777777"
    private val attachmentRef = "88888888-8888-4888-8888-888888888888"
    private val keyA = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
    private val validSha256 = "b".repeat(64)

    private val scope = ChannelConversationScope(
        organisationId = orgId,
        channelId = channelId,
        channelName = "Secret Ops",
        channelTopic = "Encrypted only",
        kind = ChannelKind.TEXT,
        roomState = ChannelRoomState.READY,
        isConfidential = true,
    )

    private val debugEnabledGate = ConfidentialRelayFeatureGate(isDebugBuild = true, flagValue = "true")
    private val debugDisabledGate = ConfidentialRelayFeatureGate(isDebugBuild = true, flagValue = null)

    private class QueueExecutor : Executor {
        private val queue = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) {
            queue.addLast(command)
        }
        fun runNext(): Boolean {
            val next = queue.pollFirst() ?: return false
            next.run()
            return true
        }
        fun drainAll() {
            while (runNext()) Unit
        }
    }

    private inner class FakeDriver : ConfidentialConversationDriver {
        var deviceStatus: ConfidentialDeviceStatus = ConfidentialDeviceStatus.Ready(deviceOwn, keyA)
        var unlockResult: Boolean = true
        var discoveryOutcome: ConfidentialRoomDiscoveryOutcome = ConfidentialRoomDiscoveryOutcome.Ready(
            roomId = "33333333-3333-4333-8333-333333333333",
            verification = ConfidentialVerificationLevel.VERIFIED,
            rekeyRequired = false,
        )
        var createOutcome: ConfidentialRoomDiscoveryOutcome = discoveryOutcome
        var syncOutcome: ConfidentialSyncOutcome = ConfidentialSyncOutcome.Ready(
            verification = ConfidentialVerificationLevel.VERIFIED,
            rekeyRequired = false,
        )
        var sendOutcome: ConfidentialSendOutcome = ConfidentialSendOutcome.Delivered(sequence = 10L, savedLocally = true)
        var sentPayloads = mutableListOf<ByteArray>()
        var closeCount = 0
        var syncCount = 0

        override fun checkDeviceStatus(): ConfidentialDeviceStatus = deviceStatus
        override fun unlockDevice(): Boolean = unlockResult
        override fun resolveRoom(organisationId: String, channelId: String): ConfidentialRoomDiscoveryOutcome = discoveryOutcome
        override fun createRoom(organisationId: String, channelId: String): ConfidentialRoomDiscoveryOutcome = createOutcome
        override fun syncRoom(organisationId: String, channelId: String, roomId: String): ConfidentialSyncOutcome {
            syncCount++
            return syncOutcome
        }
        override fun sendEncrypted(
            organisationId: String,
            channelId: String,
            roomId: String,
            plaintextPayload: ByteArray,
        ): ConfidentialSendOutcome {
            sentPayloads.add(plaintextPayload.copyOf())
            return sendOutcome
        }
        override fun close() {
            closeCount++
        }
    }

    private fun validSealer(uploadRef: String? = attachmentRef): ConfidentialAttachmentSealer =
        object : ConfidentialAttachmentSealer {
            override fun seal(roomId: String, fileName: String, mimeType: String, plaintext: ByteArray): ConfidentialAttachmentSealResult {
                val ciphertext = ByteArray(plaintext.size + 16) { 0x33 }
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
            override fun uploadSealed(organisationId: String, channelId: String, descriptor: ConfidentialSealedUploadDescriptor): String? =
                uploadRef
        }

    @Test
    fun featureGateDisabledStaysFailClosedAndRefusesStartAndSend() {
        val driver = FakeDriver()
        val controller = ConfidentialConversationController(
            scope = scope,
            featureGate = debugDisabledGate,
            driver = driver,
        )
        assertEquals(ConfidentialSurfaceState.FeatureDisabled, controller.surfaceState)
        assertFalse(controller.canSend)
        controller.start()
        assertEquals(ConfidentialSurfaceState.FeatureDisabled, controller.surfaceState)
        controller.updateComposerText("secret")
        assertFalse(controller.sendMessage())
        assertTrue(driver.sentPayloads.isEmpty())
    }

    @Test
    fun deviceLockedUnlocksIntoResolvingAndReadyAndDeliveryStatesWork() {
        val driver = FakeDriver().apply {
            deviceStatus = ConfidentialDeviceStatus.Locked
        }
        val controller = ConfidentialConversationController(
            scope = scope,
            featureGate = debugEnabledGate,
            driver = driver,
        )
        controller.start()
        assertEquals(ConfidentialSurfaceState.DeviceLocked, controller.surfaceState)

        driver.deviceStatus = ConfidentialDeviceStatus.Ready(deviceOwn, keyA)
        controller.unlockDevice()
        assertEquals(
            ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.VERIFIED, rekeyRequired = false),
            controller.surfaceState,
        )

        // Delivered
        controller.updateComposerText("Top secret note")
        assertTrue(controller.sendMessage())
        assertEquals(1, controller.timelineItems.size)
        assertEquals(ConfidentialMessageDeliveryState.DELIVERED, controller.timelineItems.single().deliveryState)
        assertEquals("Top secret note", controller.timelineItems.single().text)

        // Unsaved (delivered to server, local save pending)
        driver.sendOutcome = ConfidentialSendOutcome.Delivered(sequence = 11L, savedLocally = false)
        controller.updateComposerText("Second note")
        assertTrue(controller.sendMessage())
        assertEquals(ConfidentialMessageDeliveryState.UNSAVED, controller.timelineItems.last().deliveryState)

        // Failed send
        driver.sendOutcome = ConfidentialSendOutcome.Failed(ConfidentialRoomFailure.NETWORK)
        controller.updateComposerText("Third note")
        assertTrue(controller.sendMessage())
        assertEquals(ConfidentialMessageDeliveryState.FAILED, controller.timelineItems.last().deliveryState)
    }

    @Test
    fun awaitingKeysHidesCreateWhenRoomExistsAndAllowsCreateWhenAbsent() {
        val driver = FakeDriver().apply {
            discoveryOutcome = ConfidentialRoomDiscoveryOutcome.AwaitingKeys(deviceOwn, roomExists = true)
        }
        val controller = ConfidentialConversationController(scope = scope, featureGate = debugEnabledGate, driver = driver)
        controller.start()
        assertEquals(ConfidentialSurfaceState.AwaitingKeys(deviceOwn, roomExists = true), controller.surfaceState)
        // roomExists == true -> createRoom is a no-op.
        controller.createRoom()
        assertEquals(ConfidentialSurfaceState.AwaitingKeys(deviceOwn, roomExists = true), controller.surfaceState)

        // roomExists == false -> createRoom transitions into Ready.
        driver.discoveryOutcome = ConfidentialRoomDiscoveryOutcome.AwaitingKeys(deviceOwn, roomExists = false)
        driver.createOutcome = ConfidentialRoomDiscoveryOutcome.Ready(roomId, ConfidentialVerificationLevel.UNVERIFIED, false)
        controller.start()
        assertEquals(ConfidentialSurfaceState.AwaitingKeys(deviceOwn, roomExists = false), controller.surfaceState)
        controller.createRoom()
        assertEquals(
            ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.UNVERIFIED, rekeyRequired = false),
            controller.surfaceState,
        )
    }

    @Test
    fun rekeyRequiredDisablesComposerAndBlocksSending() {
        val driver = FakeDriver().apply {
            discoveryOutcome = ConfidentialRoomDiscoveryOutcome.Ready(
                roomId = roomId,
                verification = ConfidentialVerificationLevel.VERIFIED,
                rekeyRequired = true,
            )
        }
        val controller = ConfidentialConversationController(scope = scope, featureGate = debugEnabledGate, driver = driver)
        controller.start()
        assertEquals(
            ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.VERIFIED, rekeyRequired = true),
            controller.surfaceState,
        )
        assertTrue(controller.surfaceState.showsComposer)
        assertFalse(controller.surfaceState.canSendMessages)
        controller.updateComposerText("blocked while rekey pending")
        assertFalse(controller.canSend)
        assertFalse(controller.sendMessage())
        assertTrue(driver.sentPayloads.isEmpty())
    }

    @Test
    fun composerBoundsAndSealedAttachmentSealerFailClosedBeforeSealing() {
        val driver = FakeDriver()
        val controller = ConfidentialConversationController(
            scope = scope,
            featureGate = debugEnabledGate,
            driver = driver,
            attachmentSealer = null,
        )
        controller.start()

        // Lone surrogate rejected before driver.
        controller.updateComposerText("bad \uD800 surrogate")
        assertEquals(ConfidentialComposerValidationError.LONE_SURROGATE, controller.composerValidationError)
        assertFalse(controller.sendMessage())
        assertTrue(driver.sentPayloads.isEmpty())

        // > 4,000 UTF-16 code units rejected before driver.
        controller.updateComposerText("x".repeat(ConfidentialProtocolConstants.MAX_TEXT_UTF16_CODE_UNITS + 1))
        assertEquals(ConfidentialComposerValidationError.TEXT_TOO_LONG_UTF16, controller.composerValidationError)
        assertFalse(controller.sendMessage())
        assertTrue(driver.sentPayloads.isEmpty())

        // Attachment > 4 refused.
        controller.updateComposerText("")
        repeat(4) { i ->
            assertTrue(controller.stageAttachment("file-$i.txt", "text/plain", ByteArray(8) { 1 }))
        }
        assertFalse(controller.stageAttachment("file-5.txt", "text/plain", ByteArray(8) { 1 }))
        assertEquals(ConfidentialComposerValidationError.TOO_MANY_ATTACHMENTS, controller.composerValidationError)

        // Missing sealer fails closed — NEVER sends plaintext!
        assertTrue(controller.sendMessage())
        assertTrue(controller.attachmentUploadUnavailable)
        assertEquals(ConfidentialMessageDeliveryState.FAILED, controller.timelineItems.last().deliveryState)
        assertTrue(driver.sentPayloads.isEmpty())

        // With valid sealer, attachment is sealed and secret descriptor is carried inside encrypted payload.
        val sealedController = ConfidentialConversationController(
            scope = scope,
            featureGate = debugEnabledGate,
            driver = driver,
            attachmentSealer = validSealer(),
        )
        sealedController.start()
        assertTrue(sealedController.stageAttachment("evidence.pdf", "application/pdf", ByteArray(32) { 5 }))
        sealedController.updateComposerText("Attached")
        assertTrue(sealedController.sendMessage())
        assertEquals(1, driver.sentPayloads.size)
        val decoded = ConfidentialMessageCodec.decode(driver.sentPayloads.single())
        assertNotNull(decoded)
        assertEquals("Attached", decoded!!.text)
        assertEquals("evidence.pdf", decoded.attachments.single().name)
    }

    @Test
    fun terminalStopIsStrictlyMonotoneDropsLateReadyAndPreservesReadOnlyHistory() {
        val workers = QueueExecutor()
        val driver = FakeDriver()
        val controller = ConfidentialConversationController(
            scope = scope,
            featureGate = debugEnabledGate,
            driver = driver,
            workerExecutor = workers,
        )
        controller.start()
        workers.drainAll()
        assertTrue(controller.surfaceState is ConfidentialSurfaceState.Ready)

        // Seed history before terminal stop.
        val msgPayload = ConfidentialMessageCodec.encode("Keep reading me")
        controller.ingestDeliveredMessage(ConfidentialDeliveredMessage(roomId, 1L, devicePeer, msgPayload))
        assertEquals(1, controller.timelineItems.size)

        // Enqueue a retry that will return Ready, then before it finishes, hit a TerminalStop on a second sync!
        driver.syncOutcome = ConfidentialSyncOutcome.Ready(ConfidentialVerificationLevel.VERIFIED, false)
        controller.retry() // queued job #1 (gen N)
        val job1SyncCountBefore = driver.syncCount
        driver.syncOutcome = ConfidentialSyncOutcome.TerminalStop(ConfidentialRoomStop.RE_ADMISSION_REQUIRED)
        controller.retry() // queued job #2 (gen N+1)

        // Execute job #1 (stale generation returning Ready) -> must NOT win when job #2 transitions to TerminalStop;
        // even better, run job #2 first by testing late Ready after TerminalStop is latched!
        workers.drainAll()
        assertEquals(ConfidentialSurfaceState.TerminalStop(ConfidentialRoomStop.RE_ADMISSION_REQUIRED), controller.surfaceState)
        assertTrue(driver.syncCount > job1SyncCountBefore)

        // Read-only history preserved, composer hidden, retry ignored, and late Ready test override blocked!
        assertEquals(1, controller.timelineItems.size)
        assertEquals("Keep reading me", controller.timelineItems.single().text)
        assertFalse(controller.surfaceState.showsComposer)
        assertFalse(controller.surfaceState.showsRetryAction)
        assertFalse(controller.canSend)

        val syncsBefore = driver.syncCount
        controller.retry()
        workers.drainAll()
        assertEquals(syncsBefore, driver.syncCount)

        controller.applySurfaceStateForTesting(
            ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.VERIFIED, false)
        )
        assertEquals(
            ConfidentialSurfaceState.TerminalStop(ConfidentialRoomStop.RE_ADMISSION_REQUIRED),
            controller.surfaceState,
        )
    }

    @Test
    fun quarantineInvalidatesFenceWipesDecryptedMessagesClosesDriverAndStaysSticky() {
        val tracker = ConfidentialBoundaryTracker()
        val driver = FakeDriver()
        val controller = ConfidentialConversationController(
            scope = scope,
            boundaryTracker = tracker,
            featureGate = debugEnabledGate,
            driver = driver,
        )
        controller.start()
        val payload = ConfidentialMessageCodec.encode("Sensitive message")
        controller.ingestDeliveredMessage(ConfidentialDeliveredMessage(roomId, 1L, devicePeer, payload))
        controller.updateComposerText("Draft secret")
        assertEquals(1, controller.timelineItems.size)

        controller.quarantine(ConfidentialQuarantineReason.MARKER_REMOVED)

        assertEquals(
            ConfidentialSurfaceState.Quarantined(ConfidentialQuarantineReason.MARKER_REMOVED),
            controller.surfaceState,
        )
        assertTrue(controller.isClosed)
        assertTrue(controller.timelineItems.isEmpty())
        assertEquals("", controller.composerText)
        assertEquals(1, driver.closeCount)
        assertEquals(ConfidentialQuarantineReason.MARKER_REMOVED, tracker.quarantineReason(scope.key))

        // Cannot transition back to Ready.
        controller.applySurfaceStateForTesting(
            ConfidentialSurfaceState.Ready(ConfidentialVerificationLevel.VERIFIED, false)
        )
        assertEquals(
            ConfidentialSurfaceState.Quarantined(ConfidentialQuarantineReason.MARKER_REMOVED),
            controller.surfaceState,
        )
    }

    @Test
    fun fenceInvalidationAccessEndedAndWipeImmediatelyClearDecryptedMessagesAndZeroAttachments() {
        val fence = SessionFence()
        val driver = FakeDriver()
        val controller = ConfidentialConversationController(
            scope = scope,
            featureGate = debugEnabledGate,
            driver = driver,
            fence = fence,
        )
        controller.start()
        val payload = ConfidentialMessageCodec.encode("Confidential text")
        controller.ingestDeliveredMessage(ConfidentialDeliveredMessage(roomId, 1L, devicePeer, payload))
        assertTrue(controller.stageAttachment("doc.txt", "text/plain", byteArrayOf(1, 2, 3, 4)))
        val stagedRef = controller.stagedAttachments.single()
        controller.updateComposerText("Draft")
        assertEquals(1, controller.timelineItems.size)

        // Invalidating the session fence wipes all in-memory decrypted messages and zero-fills attachments.
        fence.invalidate()
        assertTrue(controller.isClosed)
        assertTrue(controller.timelineItems.isEmpty())
        assertEquals("", controller.composerText)
        assertTrue(controller.stagedAttachments.isEmpty())
        assertTrue(stagedRef.copyPlaintext().all { it == 0.toByte() })

        // Separate controller: ACCESS_ENDED wipes decrypted state immediately too.
        val c2 = ConfidentialConversationController(scope = scope, featureGate = debugEnabledGate, driver = FakeDriver())
        c2.start()
        c2.ingestDeliveredMessage(ConfidentialDeliveredMessage(roomId, 2L, devicePeer, ConfidentialMessageCodec.encode("Before access end")))
        assertEquals(1, c2.timelineItems.size)
        c2.onAccessEnded()
        assertTrue(c2.accessEnded)
        assertTrue(c2.timelineItems.isEmpty())
    }

    @Test
    fun historyCapsAt200ItemsAndUndecryptableNeverExposesRawCiphertext() {
        val controller = ConfidentialConversationController(
            scope = scope,
            featureGate = debugEnabledGate,
            driver = FakeDriver(),
        )
        controller.start()

        for (seq in 1L..250L) {
            val payload = ConfidentialMessageCodec.encode("Message $seq")
            controller.ingestDeliveredMessage(ConfidentialDeliveredMessage(roomId, seq, devicePeer, payload))
        }
        assertEquals(ConfidentialProtocolConstants.MAX_HISTORY_ITEMS, controller.timelineItems.size)
        assertEquals(51L, controller.timelineItems.first().sequence)
        assertEquals(250L, controller.timelineItems.last().sequence)

        // Malformed payload -> UNDECRYPTABLE with text == null (never raw bytes!).
        controller.ingestDeliveredMessage(ConfidentialDeliveredMessage(roomId, 251L, devicePeer, byteArrayOf(0xDE.toByte(), 0xAD.toByte())))
        val undecryptable = controller.timelineItems.last()
        assertEquals(ConfidentialMessageDeliveryState.UNDECRYPTABLE, undecryptable.deliveryState)
        assertNull(undecryptable.text)
        assertTrue(undecryptable.attachments.isEmpty())
    }

    @Test
    fun unsupportedCallsPagesAndMegolmRefusalsAreCleanAndStickyInOrdinaryController() {
        val driver = FakeDriver().apply {
            discoveryOutcome = ConfidentialRoomDiscoveryOutcome.Unsupported(ConfidentialUnsupportedReason.LEGACY_ENCRYPTION)
        }
        val controller = ConfidentialConversationController(scope = scope, featureGate = debugEnabledGate, driver = driver)
        controller.start()
        assertEquals(
            ConfidentialSurfaceState.UnsupportedFeature(ConfidentialUnsupportedReason.LEGACY_ENCRYPTION),
            controller.surfaceState,
        )
        assertEquals(ConfidentialUnsupportedReason.CONFIDENTIAL_CALLS, controller.requestVoiceCall())
        assertEquals(ConfidentialUnsupportedReason.CONFIDENTIAL_CALLS, controller.unsupportedNotice)
        assertEquals(ConfidentialUnsupportedReason.CONFIDENTIAL_PAGES, controller.requestOpenPages())
        assertEquals(ConfidentialUnsupportedReason.CONFIDENTIAL_PAGES, controller.unsupportedNotice)

        // Standalone ChannelConversationController latches sticky quarantine if confidential flips to false!
        val ordinaryWrapper = ChannelConversationController(scope = scope.copy(isConfidential = true))
        assertFalse(ordinaryWrapper.isQuarantined)
        ordinaryWrapper.updateChannelSecurity(false)
        assertTrue(ordinaryWrapper.isQuarantined)
        assertFalse(ordinaryWrapper.canRetrySend)
        assertFalse(ordinaryWrapper.composerEnabled)
    }

    @Test
    fun matrixSyncBatchPropagatesEncryptedRoomAndMegolmAlgorithmIntoBoundaryTracker() {
        val tracker = ConfidentialBoundaryTracker()
        val batch = MatrixSyncBatch(
            nextBatch = "s1",
            roomEvents = mapOf("!room:example" to listOf(
                MatrixRawTimelineEvent("m.room.encryption", "\$e1", "@admin:example", 1L)
            )),
            encryptedRooms = setOf("!room:example"),
            roomEncryptionAlgorithms = mapOf("!room:example" to ConfidentialProtocolConstants.ALGORITHM_LEGACY_MEGOLM),
        )
        val observedAlg = batch.roomEncryptionAlgorithms["!room:example"]
        assertEquals(ConfidentialProtocolConstants.ALGORITHM_LEGACY_MEGOLM, observedAlg)
        val boundary = tracker.observeRoomState(
            scope.key,
            io.kodera.android.client.confidential.ConfidentialChannelObservation(
                isConfidential = true,
                hasEncryptionState = "!room:example" in batch.encryptedRooms,
                algorithm = observedAlg,
            ),
        )
        assertEquals(ConfidentialBoundaryState.ConfidentialUnavailable, boundary)
        assertEquals(
            ConfidentialUnsupportedReason.LEGACY_ENCRYPTION,
            ConfidentialBoundaryTracker.checkFeatureSupport(
                isConfidentialOrQuarantined = boundary.isConfidentialOrQuarantined,
                algorithm = observedAlg,
            ),
        )
        // Surviving close/reopen: flipping isConfidential to false later quarantines permanently!
        assertEquals(
            ConfidentialBoundaryState.Quarantined(ConfidentialQuarantineReason.MARKER_REMOVED),
            tracker.observeChannelFlag(scope.key, false),
        )
    }

    @Test
    fun supersededGenerationStillLatchesTerminalStopAndBlocksSubsequentReady() {
        val workers = QueueExecutor()
        val main = QueueExecutor()
        val driver = FakeDriver()
        val controller = ConfidentialConversationController(
            scope = scope,
            featureGate = debugEnabledGate,
            driver = driver,
            mainExecutor = main,
            workerExecutor = workers,
            onMainThread = { true },
        )
        controller.start()
        workers.drainAll()
        main.drainAll()
        assertTrue(controller.surfaceState is ConfidentialSurfaceState.Ready)

        // Start a send whose worker job will return TerminalStop.
        driver.sendOutcome = ConfidentialSendOutcome.TerminalStop(ConfidentialRoomStop.RE_ADMISSION_REQUIRED)
        controller.updateComposerText("In-flight send")
        assertTrue(controller.sendMessage())

        // While send is still queued/in-flight, a concurrent retry() bumps generation and returns Ready.
        driver.syncOutcome = ConfidentialSyncOutcome.Ready(ConfidentialVerificationLevel.VERIFIED, false)
        controller.retry()

        // Execute send worker first (returns TerminalStop under superseded generation), then retry worker (returns Ready).
        assertTrue(workers.runNext()) // send completes -> posts TerminalStop
        assertTrue(workers.runNext()) // retry completes -> posts Ready
        main.drainAll()

        // TerminalStop MUST NOT be dropped despite generation bump, subsequent Ready MUST be ignored, and driver closed!
        assertEquals(
            ConfidentialSurfaceState.TerminalStop(ConfidentialRoomStop.RE_ADMISSION_REQUIRED),
            controller.surfaceState,
        )
        assertFalse(controller.surfaceState.showsComposer)
        assertFalse(controller.surfaceState.showsRetryAction)
        assertEquals(1, driver.closeCount)
    }

    @Test
    fun synchronousWipeClearsImmediatelyAndClosureDuringSealingAbortsBeforeNetworkDispatch() {
        val workers = QueueExecutor()
        val deferredMain = QueueExecutor() // deliberately NOT drained during wipe check!
        val driver = FakeDriver()
        lateinit var controller: ConfidentialConversationController
        val closingSealer = object : ConfidentialAttachmentSealer {
            var sealCalls = 0
            var uploadCalls = 0
            var capturedPlaintext: ByteArray? = null
            override fun seal(roomId: String, fileName: String, mimeType: String, plaintext: ByteArray): ConfidentialAttachmentSealResult {
                sealCalls++
                capturedPlaintext = plaintext
                // Simulate channel switch / sign-out occurring mid-seal!
                controller.wipeAndClose()
                val ciphertext = ByteArray(plaintext.size + 16) { 0x44 }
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
                uploadCalls++
                return attachmentRef
            }
        }
        controller = ConfidentialConversationController(
            scope = scope,
            featureGate = debugEnabledGate,
            driver = driver,
            attachmentSealer = closingSealer,
            mainExecutor = deferredMain,
            workerExecutor = workers,
            onMainThread = { true },
        )
        controller.start()
        workers.drainAll()
        deferredMain.drainAll()

        controller.ingestDeliveredMessage(
            ConfidentialDeliveredMessage(roomId, 1L, devicePeer, ConfidentialMessageCodec.encode("Visible secret"))
        )
        assertTrue(controller.stageAttachment("secret.pdf", "application/pdf", byteArrayOf(11, 22, 33, 44)))
        val stagedRef = controller.stagedAttachments.single()
        controller.updateComposerText("With attachment")
        assertTrue(controller.sendMessage())

        // Run worker: sealer triggers wipeAndClose() mid-seal -> aborted BEFORE uploadSealed AND BEFORE sendEncrypted!
        workers.drainAll()
        assertEquals(1, closingSealer.sealCalls)
        assertEquals(0, closingSealer.uploadCalls)
        assertTrue(driver.sentPayloads.isEmpty())
        assertTrue(controller.isClosed)
        // Synchronous wipe cleared decrypted timeline & zero-filled BOTH staged attachment AND sealer input copy!
        assertTrue(controller.timelineItems.isEmpty())
        assertEquals("", controller.composerText)
        assertTrue(stagedRef.copyPlaintext().all { it == 0.toByte() })
        assertTrue(checkNotNull(closingSealer.capturedPlaintext).all { it == 0.toByte() })
    }

    @Test
    fun quarantinePreemptsPreviouslyLatchedTerminalStopAndWipesHistory() {
        val workers = QueueExecutor()
        val main = QueueExecutor()
        val tracker = ConfidentialBoundaryTracker()
        val driver = FakeDriver()
        val controller = ConfidentialConversationController(
            scope = scope,
            boundaryTracker = tracker,
            featureGate = debugEnabledGate,
            driver = driver,
            mainExecutor = main,
            workerExecutor = workers,
            onMainThread = { true },
        )
        controller.start()
        workers.drainAll()
        main.drainAll()

        controller.ingestDeliveredMessage(
            ConfidentialDeliveredMessage(roomId, 1L, devicePeer, ConfidentialMessageCodec.encode("Keep until quarantine"))
        )
        assertEquals(1, controller.timelineItems.size)

        // Start a send returning TerminalStop AND a concurrent retry returning CHANNEL_MISMATCH quarantine.
        driver.sendOutcome = ConfidentialSendOutcome.TerminalStop(ConfidentialRoomStop.RE_ADMISSION_REQUIRED)
        controller.updateComposerText("Send before mismatch")
        assertTrue(controller.sendMessage())

        driver.syncOutcome = ConfidentialSyncOutcome.Quarantined(ConfidentialQuarantineReason.CHANNEL_MISMATCH)
        controller.retry()

        // Both worker operations complete concurrently before main drains:
        // send posts TerminalStop first, retry posts Quarantined(CHANNEL_MISMATCH) second.
        assertTrue(workers.runNext()) // send worker completes -> enqueues TerminalStop on main
        assertTrue(workers.runNext()) // retry worker completes -> enqueues Quarantined on main

        // Main processes TerminalStop first -> latches TerminalStop with read-only history still present.
        assertTrue(main.runNext())
        assertEquals(
            ConfidentialSurfaceState.TerminalStop(ConfidentialRoomStop.RE_ADMISSION_REQUIRED),
            controller.surfaceState,
        )
        assertTrue(controller.timelineItems.isNotEmpty())
        assertNull(tracker.quarantineReason(scope.key))

        // Main processes Quarantined next -> Quarantined MUST preempt TerminalStop, update tracker, and wipe history!
        main.drainAll()
        assertEquals(
            ConfidentialSurfaceState.Quarantined(ConfidentialQuarantineReason.CHANNEL_MISMATCH),
            controller.surfaceState,
        )
        assertEquals(ConfidentialQuarantineReason.CHANNEL_MISMATCH, tracker.quarantineReason(scope.key))
        assertTrue(controller.timelineItems.isEmpty())
        assertTrue(controller.isClosed)
    }

    @Test
    fun coordinatorBackedDriverCloseRefusesFurtherCalls() {
        var closedCallback = 0
        val dummyCoordinator = io.kodera.android.client.confidential.ConfidentialRelayCoordinator(
            organisationId = orgId,
            roomId = roomId,
            channelId = channelId,
            deviceId = deviceOwn,
            signingKey = keyA,
            relay = object : io.kodera.android.client.confidential.ConfidentialRelayApi {
                private fun failApi(): Nothing = error("closed driver must not invoke relay")
                override fun registerDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = failApi()
                override fun revokeDevice(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = failApi()
                override fun publishKeyPackage(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = failApi()
                override fun createRoom(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = failApi()
                override fun claimKeyPackage(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = failApi()
                override fun commitEpoch(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = failApi()
                override fun retireRoomDevice(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = failApi()
                override fun sendEnvelope(organisationId: String, roomId: String, signedBody: ByteArray, idempotencyKey: String) = failApi()
                override fun listEnvelopes(organisationId: String, roomId: String, deviceId: String, after: Long) = failApi()
                override fun readOperation(organisationId: String, roomId: String, operationId: String, operation: io.kodera.android.client.confidential.ConfidentialRecordedOperation, signedBody: ByteArray) = failApi()
                override fun discoverRoom(organisationId: String, roomId: String, deviceId: String) = failApi()
                override fun publishVerificationBundle(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = failApi()
                override fun getKeyBackup(organisationId: String) = failApi()
                override fun publishKeyBackup(organisationId: String, signedBody: ByteArray, idempotencyKey: String) = failApi()
                override fun discardKeyBackup(organisationId: String) = failApi()
            },
            engine = object : io.kodera.android.client.confidential.ConfidentialRoomEngine {
                private fun failEngine(): Nothing = error("closed driver must not invoke engine")
                override fun restore(roomId: String, roster: List<io.kodera.android.client.confidential.ConfidentialRosterEntry>) = failEngine()
                override fun create(roomId: String) = failEngine()
                override fun join(roomId: String, welcome: io.kodera.android.client.confidential.ConfidentialRelayEnvelope, roster: List<io.kodera.android.client.confidential.ConfidentialRosterEntry>) = failEngine()
                override fun ingest(roomId: String, envelope: io.kodera.android.client.confidential.ConfidentialRelayEnvelope, roster: List<io.kodera.android.client.confidential.ConfidentialRosterEntry>) = failEngine()
                override fun stageAdd(roomId: String, target: io.kodera.android.client.confidential.ConfidentialKeyPackageClaim, roster: List<io.kodera.android.client.confidential.ConfidentialRosterEntry>) = failEngine()
                override fun stageRotate(roomId: String, roster: List<io.kodera.android.client.confidential.ConfidentialRosterEntry>) = failEngine()
                override fun confirmPendingCommit(roomId: String, pendingCommitId: String, sequence: Long) = failEngine()
                override fun abortPendingCommit(roomId: String, pendingCommitId: String, roster: List<io.kodera.android.client.confidential.ConfidentialRosterEntry>) = failEngine()
                override fun prepareApplicationMessage(roomId: String, plaintext: ByteArray) = failEngine()
                override fun signClaimKeyPackage(roomId: String, targetDeviceId: String, epoch: Long) = failEngine()
                override fun halt(roomId: String, stop: ConfidentialRoomStop) = failEngine()
                override fun readStop(roomId: String) = null
            },
            claimStore = io.kodera.android.client.confidential.InMemoryConfidentialClaimKeyStore(),
            persistence = io.kodera.android.client.confidential.InMemoryConfidentialRoomPersistence(),
            featureGate = debugEnabledGate,
        )
        val driver = CoordinatorBackedConfidentialDriver(
            ownDeviceId = deviceOwn,
            signingKey = keyA,
            roomId = roomId,
            coordinator = dummyCoordinator,
            onClose = { closedCallback++ },
        )
        assertFalse(driver.isClosed)
        driver.close()
        assertTrue(driver.isClosed)
        assertEquals(1, closedCallback)
        assertEquals(
            ConfidentialRoomDiscoveryOutcome.TransientError(ConfidentialRoomFailure.SIGNED_OUT),
            driver.resolveRoom(orgId, channelId),
        )
        assertEquals(
            ConfidentialSyncOutcome.TransientError(ConfidentialRoomFailure.SIGNED_OUT),
            driver.syncRoom(orgId, channelId, roomId),
        )
        assertEquals(
            ConfidentialSendOutcome.Failed(ConfidentialRoomFailure.SIGNED_OUT),
            driver.sendEncrypted(orgId, channelId, roomId, byteArrayOf(1)),
        )
    }
}
