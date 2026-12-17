package io.kodera.android.session

import io.kodera.android.auth.ConnectionPolicy
import io.kodera.android.auth.url
import io.kodera.android.client.AttachmentUploadPayload
import io.kodera.android.client.AuthorizationBackend
import io.kodera.android.client.BootstrappedMatrixRoom
import io.kodera.android.client.ChannelConversationTransport
import io.kodera.android.client.FreshToken
import io.kodera.android.client.InMemoryTokenStore
import io.kodera.android.client.KoderaSignInService
import io.kodera.android.client.MatrixClientError
import io.kodera.android.client.MatrixClientException
import io.kodera.android.client.MatrixRawTimelineEvent
import io.kodera.android.client.MatrixRoomSyncDelta
import io.kodera.android.client.MatrixSyncBatch
import io.kodera.android.client.MeOutcome
import io.kodera.android.client.MemberOrganisation
import io.kodera.android.client.MemberProfile
import io.kodera.android.client.SessionFence
import io.kodera.android.client.SignInConfiguration
import io.kodera.android.client.StoredGrant
import io.kodera.android.client.WorkspaceChannel
import io.kodera.android.client.WorkspaceChannelLifecycle
import io.kodera.android.client.WorkspaceOutcome
import io.kodera.android.client.WorkspaceSetup
import io.kodera.android.client.WorkspaceSetupState
import io.kodera.android.client.WorkspaceSnapshot
import io.kodera.android.client.WorkspaceState
import io.kodera.android.client.confidential.ConfidentialDeliveredMessage
import io.kodera.android.client.confidential.ConfidentialMessageCodec
import io.kodera.android.client.confidential.ConfidentialProtocolConstants
import io.kodera.android.client.confidential.ConfidentialQuarantineReason
import io.kodera.android.client.confidential.ConfidentialRelayFeatureGate
import io.kodera.android.client.confidential.ConfidentialSurfaceState
import io.kodera.android.client.confidential.ConfidentialUnsupportedReason
import io.kodera.android.client.confidential.ConfidentialVerificationLevel
import io.kodera.android.confidential.ConfidentialConversationController
import io.kodera.android.confidential.ConfidentialConversationDriver
import io.kodera.android.confidential.ConfidentialDeviceStatus
import io.kodera.android.confidential.ConfidentialRoomDiscoveryOutcome
import io.kodera.android.confidential.ConfidentialSendOutcome
import io.kodera.android.confidential.ConfidentialSyncOutcome
import io.kodera.android.domain.AdmittedIssuer
import io.kodera.android.domain.AttachmentMetadataRef
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.domain.DocsPadSummary
import io.kodera.android.domain.DocsWorkspaceError
import io.kodera.android.domain.DocsWorkspaceFailure
import io.kodera.android.domain.DocsWorkspaceScope
import io.kodera.android.domain.DocsWorkspaceState
import io.kodera.android.domain.LoopbackPolicy
import io.kodera.android.entry.Deployment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ConfidentialSessionIntegrationTests {
    private val orgA = "11111111-1111-4111-8111-111111111111"
    private val workspaceId = "99999999-9999-4999-8999-999999999999"
    private val ordinaryChannelId = "22222222-2222-4222-8222-222222222222"
    private val confidentialChannelId = "33333333-3333-4333-8333-333333333333"
    private val roomId = "44444444-4444-4444-8444-444444444444"
    private val deviceOwn = "55555555-5555-4555-8555-555555555555"

    private fun workspaceChannel(id: String, name: String, confidential: Boolean?) = WorkspaceChannel(
        id = id,
        kind = ChannelKind.TEXT,
        name = name,
        templateKey = null,
        topic = "",
        lifecycle = WorkspaceChannelLifecycle.ACTIVE,
        roomState = ChannelRoomState.READY,
        isConfidential = confidential,
    )

    private fun snapshot(
        channels: List<WorkspaceChannel>,
        setupState: WorkspaceSetupState = WorkspaceSetupState.READY,
    ) = WorkspaceSnapshot(
        organisationId = orgA,
        state = WorkspaceState.INITIALISED,
        setup = WorkspaceSetup(setupState, null),
        canInitialise = false,
        id = workspaceId,
        categories = emptyList(),
        uncategorisedChannels = channels,
    )

    private class SyncStubTransport(
        private val bootstrapBatch: MatrixSyncBatch,
        private val syncBatchRef: AtomicReference<MatrixSyncBatch>,
    ) : ChannelConversationTransport {
        var backfillCalls = 0
        override val ownUserId: String = "@me:atelier.kodera.test"
        override fun bootstrapRoom(organisationId: String, channelId: String) =
            BootstrappedMatrixRoom("!room:atelier.kodera.test", bootstrapBatch)
        override fun syncRoom(roomId: String, since: String?) = syncBatchRef.get()
        override fun syncRoom(roomId: String, since: String?, syncFence: SessionFence?) = syncBatchRef.get()
        override fun backfillRoomMessages(roomId: String, fromToken: String, limit: Int, syncFence: SessionFence?): List<MatrixRawTimelineEvent> {
            backfillCalls++
            return emptyList()
        }
        override fun sendMessage(roomId: String, transactionId: String, body: String, replyToEventId: String?, attachments: List<AttachmentMetadataRef>) = "\$e"
        override fun editMessage(roomId: String, transactionId: String, targetEventId: String, newBody: String) = "\$ed"
        override fun sendReaction(roomId: String, transactionId: String, targetEventId: String, emojiKey: String) = "\$r"
        override fun redactEvent(roomId: String, transactionId: String, targetEventId: String) = "\$d"
        override fun uploadAttachment(organisationId: String, channelId: String, payload: AttachmentUploadPayload): AttachmentMetadataRef =
            error("unused")
    }

    @Test
    fun confidentialChannelSkipsPlaintextTransportRefusesPagesAndWipesOnSignOut() {
        val workers = Executors.newSingleThreadExecutor()
        val mainQueue = LinkedBlockingQueue<Runnable>()
        val testThread = Thread.currentThread()
        fun drainUntil(label: String, condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!condition()) {
                check(System.nanoTime() < deadline) { "Timed out waiting for $label" }
                mainQueue.poll(20, TimeUnit.MILLISECONDS)?.run()
            }
        }
        val client = "test-client"
        val configuration = SignInConfiguration(
            client,
            setOf(url(ConnectionPolicy.HTTPS, "auth.kodera.test")),
            LoopbackPolicy.REFUSE,
        )
        val backend = object : AuthorizationBackend {
            override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) =
                StoredGrant(issuer.issuer, "grant", "member-subject")
            override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) =
                FreshToken("token", grant)
            override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) {}
        }
        val confidentialChannel = workspaceChannel(confidentialChannelId, "Legal", true)
        val ordinaryChannel = workspaceChannel(ordinaryChannelId, "General", false)
        val answer = AtomicReference<WorkspaceOutcome>(WorkspaceOutcome.Loaded(snapshot(listOf(ordinaryChannel, confidentialChannel))))
        val profile = MemberProfile(
            orgA,
            "member@kodera.test",
            "Member",
            listOf(MemberOrganisation(orgA, "atelier", "Atelier", "atelier", "org_owner", "active")),
        )
        val plaintextFactoryCalls = AtomicInteger()
        val controller = SessionController(
            deployment = Deployment(null, configuration, url(ConnectionPolicy.HTTPS, "api.kodera.test"), null),
            backend = null,
            service = KoderaSignInService(configuration, InMemoryTokenStore(), backend),
            main = Executor { mainQueue.add(it) },
            onMainThread = { Thread.currentThread() === testThread },
            workers = workers,
            fetchMember = { MeOutcome.Member(profile) },
            fetchWorkspace = { _, _ -> answer.get() },
            conversationTransportFactory = { _, _, _, _, _, _ ->
                plaintextFactoryCalls.incrementAndGet()
                null
            },
            confidentialConversationFactory = { scope, fence, tracker ->
                ConfidentialConversationController(
                    scope = scope,
                    boundaryTracker = tracker,
                    featureGate = ConfidentialRelayFeatureGate(isDebugBuild = true, flagValue = "true"),
                    driver = object : ConfidentialConversationDriver {
                        override fun checkDeviceStatus() = ConfidentialDeviceStatus.Ready(deviceOwn, "k")
                        override fun resolveRoom(organisationId: String, channelId: String) =
                            ConfidentialRoomDiscoveryOutcome.Ready(roomId, ConfidentialVerificationLevel.VERIFIED, false)
                        override fun syncRoom(organisationId: String, channelId: String, roomId: String) =
                            ConfidentialSyncOutcome.Ready(ConfidentialVerificationLevel.VERIFIED, false)
                        override fun sendEncrypted(organisationId: String, channelId: String, roomId: String, plaintextPayload: ByteArray) =
                            ConfidentialSendOutcome.Delivered(1L, true)
                    },
                    fence = fence,
                    mainExecutor = Executor { it.run() },
                    workerExecutor = Executor { it.run() },
                ).also { it.start() }
            },
        )
        try {
            controller.onForeground()
            controller.start()
            drainUntil("signed out") { controller.phase == SessionPhase.SignedOut }
            controller.signIn(url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/atelier"))
            drainUntil("workspace loaded") { controller.workspace is WorkspaceViewState.Loaded }

            // Pages/Docs cleanly refused for confidential channel, allowed for ordinary channel,
            // AND strictly bound to docsScope with live revalidation on switchScope!
            val confDocsScope = DocsWorkspaceScope(orgA, confidentialChannelId)
            val ordinaryDocsScope = DocsWorkspaceScope(orgA, ordinaryChannelId)
            assertEquals(
                ConfidentialUnsupportedReason.CONFIDENTIAL_PAGES,
                controller.refusePagesIfConfidential(confDocsScope),
            )
            assertNull(controller.createDocsControllerForChannel(confDocsScope))
            val ordinaryDocs = checkNotNull(controller.createDocsControllerForChannel(ordinaryDocsScope))
            try {
                ordinaryDocs.switchScope(confDocsScope)
                fail("Expected ordinary DocsWorkspaceController to refuse switching to confidential channel")
            } catch (error: DocsWorkspaceFailure) {
                assertEquals(DocsWorkspaceError.UNAUTHORISED_UPDATE, error.reason)
            }

            // Opening confidential channel NEVER invokes plaintext transport factory.
            controller.openChannel(confidentialChannel, orgA)
            assertEquals(0, plaintextFactoryCalls.get())
            val conf = checkNotNull(controller.activeConfidentialConversation)
            conf.ingestDeliveredMessage(
                ConfidentialDeliveredMessage(roomId, 1L, deviceOwn, ConfidentialMessageCodec.encode("Secret"))
            )
            assertEquals(1, conf.timelineItems.size)

            // Sign-out immediately wipes decrypted messages and clears activeConfidentialConversation.
            controller.signOut()
            drainUntil("signed out after wipe") { controller.phase == SessionPhase.SignedOut }
            assertNull(controller.activeConfidentialConversation)
            assertTrue(conf.isClosed)
            assertTrue(conf.timelineItems.isEmpty())
        } finally {
            controller.close()
            workers.shutdownNow()
        }
    }

    @Test
    fun ordinaryChannelTransitionToConfidentialAndMegolmSyncTearDownPlaintextFirst() {
        val workers = Executors.newSingleThreadExecutor()
        val mainQueue = LinkedBlockingQueue<Runnable>()
        val testThread = Thread.currentThread()
        fun drainUntil(label: String, condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!condition()) {
                check(System.nanoTime() < deadline) { "Timed out waiting for $label" }
                mainQueue.poll(20, TimeUnit.MILLISECONDS)?.run()
            }
        }
        val client = "test-client"
        val configuration = SignInConfiguration(
            client,
            setOf(url(ConnectionPolicy.HTTPS, "auth.kodera.test")),
            LoopbackPolicy.REFUSE,
        )
        val backend = object : AuthorizationBackend {
            override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) =
                StoredGrant(issuer.issuer, "grant", "member-subject")
            override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) =
                FreshToken("token", grant)
            override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) {}
        }
        val ordinary = workspaceChannel(ordinaryChannelId, "General", false)
        val answer = AtomicReference<WorkspaceOutcome>(WorkspaceOutcome.Loaded(snapshot(listOf(ordinary))))
        val profile = MemberProfile(
            orgA,
            "member@kodera.test",
            "Member",
            listOf(MemberOrganisation(orgA, "atelier", "Atelier", "atelier", "org_owner", "active")),
        )
        val initialBatch = MatrixSyncBatch(
            nextBatch = "b1",
            roomEvents = emptyMap(),
            plaintextAllowedRooms = setOf("!room:atelier.kodera.test"),
        )
        val syncBatchRef = AtomicReference(initialBatch)
        val controller = SessionController(
            deployment = Deployment(null, configuration, url(ConnectionPolicy.HTTPS, "api.kodera.test"), null),
            backend = null,
            service = KoderaSignInService(configuration, InMemoryTokenStore(), backend),
            main = Executor { mainQueue.add(it) },
            onMainThread = { Thread.currentThread() === testThread },
            workers = workers,
            fetchMember = { MeOutcome.Member(profile) },
            fetchWorkspace = { _, _ -> answer.get() },
            conversationTransportFactory = { _, _, _, _, _, _ -> SyncStubTransport(initialBatch, syncBatchRef) },
        )
        try {
            controller.onForeground()
            controller.start()
            drainUntil("signed out") { controller.phase == SessionPhase.SignedOut }
            controller.signIn(url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/atelier"))
            drainUntil("workspace loaded") { controller.workspace is WorkspaceViewState.Loaded }

            // Open ordinary channel and an active Docs preview on that channel;
            // verify Matrix `/sync` reporting Megolm tears down plaintext synchronously AND
            // immediately revokes the active Docs preview and notifies its observer!
            val ordinaryDocs = checkNotNull(controller.createDocsControllerForChannel(DocsWorkspaceScope(orgA, ordinaryChannelId)))
            val docsCtx = ordinaryDocs.beginLocalPreview(
                listOf(
                    DocsPadSummary(
                        DocsWorkspaceScope(orgA, ordinaryChannelId),
                        "pad-live",
                        "Live Pad",
                        url(ConnectionPolicy.HTTPS, "docs.kodera.test/p/live"),
                        1_700_000_010L,
                    )
                )
            )
            val docsUpdates = mutableListOf<DocsWorkspaceState?>()
            var ordinaryConvRef: ChannelConversationController? = null
            var canSendInsideRevocationObserver: Boolean? = null
            var plaintextAllowedInsideRevocationObserver: Boolean? = null
            val docsSub = ordinaryDocs.observe(docsCtx) { state ->
                docsUpdates.add(state)
                if (state == null) {
                    ordinaryConvRef?.let { conv ->
                        canSendInsideRevocationObserver = conv.canSend
                        plaintextAllowedInsideRevocationObserver = conv.plaintextAllowed
                    }
                }
            }
            assertNotNull(docsUpdates.last())

            controller.openChannel(ordinary, orgA)
            val ordinaryConv = checkNotNull(controller.activeConversation)
            ordinaryConvRef = ordinaryConv
            ordinaryConv.bootstrap()
            drainUntil("bootstrapped") { ordinaryConv.isBootstrapped }
            ordinaryConv.updateComposerText("Draft before encryption")
            assertTrue(ordinaryConv.canSend)
            assertNull(controller.activeConfidentialConversation)

            syncBatchRef.set(
                MatrixSyncBatch(
                    nextBatch = "b2",
                    roomEvents = emptyMap(),
                    plaintextAllowedRooms = emptySet(),
                    encryptedRooms = setOf("!room:atelier.kodera.test"),
                    roomEncryptionAlgorithms = mapOf(
                        "!room:atelier.kodera.test" to ConfidentialProtocolConstants.ALGORITHM_LEGACY_MEGOLM
                    ),
                )
            )
            ordinaryConv.refreshSync()
            drainUntil("torn down on encryption detection") { controller.activeConfidentialConversation != null }

            // Active Docs preview was revoked AFTER ordinary plaintext permissions were already revoked!
            assertNull(docsUpdates.last())
            assertEquals(false, canSendInsideRevocationObserver)
            assertEquals(false, plaintextAllowedInsideRevocationObserver)
            assertTrue(ordinaryDocs.snapshot().pads.isEmpty())
            docsSub.close()

            // Ordinary conversation was synchronously cleared & fenced before confidential replacement!
            assertTrue(ordinaryConv.isCleared)
            assertTrue(ordinaryConv.fence.isInvalidated)
            assertEquals(
                ConfidentialSurfaceState.Quarantined(ConfidentialQuarantineReason.MARKER_REMOVED),
                controller.activeConfidentialConversation?.surfaceState,
            )

            // Surviving close/reopen: reopening the channel stays Quarantined and NEVER returns to plaintext!
            controller.closeChannel()
            assertTrue(controller.isChannelConfidentialOrQuarantined(orgA, ordinaryChannelId, false))
            controller.openChannel(ordinary, orgA)
            assertNotNull(controller.activeConfidentialConversation)
            assertEquals(
                ConfidentialSurfaceState.Quarantined(ConfidentialQuarantineReason.MARKER_REMOVED),
                controller.activeConfidentialConversation?.surfaceState,
            )

            // Invariant 1: when workspace reloads with setup NOT ready and flips a channel to confidential,
            // ordinary conversation is still closed cleanly with zero active plaintext!
            val secondId = "66666666-6666-4666-8666-666666666666"
            val secondOrdinary = workspaceChannel(secondId, "Project", false)
            answer.set(WorkspaceOutcome.Loaded(snapshot(listOf(ordinary, secondOrdinary))))
            controller.retryWorkspace()
            drainUntil("reloaded with second channel") {
                (controller.workspace as? WorkspaceViewState.Loaded)?.snapshot?.uncategorisedChannels?.size == 2
            }
            controller.openChannel(secondOrdinary, orgA)
            val secondConv = checkNotNull(controller.activeConversation)
            assertNull(controller.activeConfidentialConversation)

            val secondNowConfidential = workspaceChannel(secondId, "Project", true)
            answer.set(WorkspaceOutcome.Loaded(snapshot(listOf(ordinary, secondNowConfidential), WorkspaceSetupState.PENDING)))
            controller.retryWorkspace()
            drainUntil("ordinary closed when flipped confidential during pending setup") { secondConv.isCleared }
            assertNull(controller.activeConversation)
            assertNull(controller.activeConfidentialConversation)
        } finally {
            controller.close()
            workers.shutdownNow()
        }
    }

    @Test
    fun unknownChannelNeverOpensPlaintextTransportAndWorkspaceAccessEndedWipesConfidentialConversation() {
        val workers = Executors.newSingleThreadExecutor()
        val mainQueue = LinkedBlockingQueue<Runnable>()
        val testThread = Thread.currentThread()
        fun drainUntil(label: String, condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!condition()) {
                check(System.nanoTime() < deadline) { "Timed out waiting for $label" }
                mainQueue.poll(20, TimeUnit.MILLISECONDS)?.run()
            }
        }
        val client = "test-client"
        val configuration = SignInConfiguration(
            client,
            setOf(url(ConnectionPolicy.HTTPS, "auth.kodera.test")),
            LoopbackPolicy.REFUSE,
        )
        val backend = object : AuthorizationBackend {
            override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) =
                StoredGrant(issuer.issuer, "grant", "member-subject")
            override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) =
                FreshToken("token", grant)
            override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) {}
        }
        val unknownChannelId = "77777777-7777-4777-8777-777777777777"
        val unknownChannel = workspaceChannel(unknownChannelId, "Unknown Flag", null)
        val confidentialChannel = workspaceChannel(confidentialChannelId, "Legal", true)
        val answer = AtomicReference<WorkspaceOutcome>(
            WorkspaceOutcome.Loaded(snapshot(listOf(unknownChannel, confidentialChannel)))
        )
        val profile = MemberProfile(
            orgA,
            "member@kodera.test",
            "Member",
            listOf(MemberOrganisation(orgA, "atelier", "Atelier", "atelier", "org_owner", "active")),
        )
        val plaintextFactoryCalls = AtomicInteger()
        val controller = SessionController(
            deployment = Deployment(null, configuration, url(ConnectionPolicy.HTTPS, "api.kodera.test"), null),
            backend = null,
            service = KoderaSignInService(configuration, InMemoryTokenStore(), backend),
            main = Executor { mainQueue.add(it) },
            onMainThread = { Thread.currentThread() === testThread },
            workers = workers,
            fetchMember = { MeOutcome.Member(profile) },
            fetchWorkspace = { _, _ -> answer.get() },
            conversationTransportFactory = { _, _, _, _, _, _ ->
                plaintextFactoryCalls.incrementAndGet()
                null
            },
            confidentialConversationFactory = { scope, fence, tracker ->
                ConfidentialConversationController(
                    scope = scope,
                    boundaryTracker = tracker,
                    featureGate = ConfidentialRelayFeatureGate(isDebugBuild = true, flagValue = "true"),
                    driver = object : ConfidentialConversationDriver {
                        override fun checkDeviceStatus() = ConfidentialDeviceStatus.Ready(deviceOwn, "k")
                        override fun resolveRoom(organisationId: String, channelId: String) =
                            ConfidentialRoomDiscoveryOutcome.Ready(roomId, ConfidentialVerificationLevel.VERIFIED, false)
                        override fun syncRoom(organisationId: String, channelId: String, roomId: String) =
                            ConfidentialSyncOutcome.Ready(ConfidentialVerificationLevel.VERIFIED, false)
                        override fun sendEncrypted(organisationId: String, channelId: String, roomId: String, plaintextPayload: ByteArray) =
                            ConfidentialSendOutcome.Delivered(1L, true)
                    },
                    fence = fence,
                    mainExecutor = Executor { it.run() },
                    workerExecutor = Executor { it.run() },
                ).also { it.start() }
            },
        )
        try {
            controller.onForeground()
            controller.start()
            drainUntil("signed out") { controller.phase == SessionPhase.SignedOut }
            controller.signIn(url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/atelier"))
            drainUntil("workspace loaded") { controller.workspace is WorkspaceViewState.Loaded }

            // Item 1: Unknown (isConfidential == null) NEVER creates an ordinary plaintext transport!
            controller.openChannel(unknownChannel, orgA)
            assertEquals(0, plaintextFactoryCalls.get())
            assertNotNull(controller.activeConfidentialConversation)
            assertEquals(ConfidentialSurfaceState.FeatureDisabled, controller.activeConfidentialConversation?.surfaceState)
            // Pages also refused fail-closed for Unknown channel.
            assertNull(controller.createDocsControllerForChannel(DocsWorkspaceScope(orgA, unknownChannelId)))

            // Item 4: Workspace `/sync` ACCESS_ENDED immediately wipes & closes active confidential conversation!
            controller.openChannel(confidentialChannel, orgA)
            val conf = checkNotNull(controller.activeConfidentialConversation)
            conf.ingestDeliveredMessage(
                ConfidentialDeliveredMessage(roomId, 1L, deviceOwn, ConfidentialMessageCodec.encode("Workspace secret"))
            )
            assertEquals(1, conf.timelineItems.size)

            controller.handleWorkspaceMessagesResult(Result.failure<String>(MatrixClientException(MatrixClientError.ACCESS_ENDED)))
            assertTrue(conf.accessEnded)
            assertTrue(conf.isClosed)
            assertTrue(conf.timelineItems.isEmpty())
            assertNull(controller.activeConfidentialConversation)
            assertNull(controller.activeConversation)
        } finally {
            controller.close()
            workers.shutdownNow()
        }
    }

    @Test
    fun bootstrapAbortsTimelinePopulationIfOnAuthenticatedSyncInvalidatesFence() {
        val batch = MatrixSyncBatch(
            nextBatch = "b1",
            roomEvents = mapOf(
                "!room:atelier.kodera.test" to listOf(
                    MatrixRawTimelineEvent("m.room.message", "\$m1", "@alice:atelier.kodera.test", 10L, "m.text", "Never leak")
                )
            ),
            plaintextAllowedRooms = setOf("!room:atelier.kodera.test"),
            encryptedRooms = setOf("!room:atelier.kodera.test"),
        )
        val fence = SessionFence()
        val transport = SyncStubTransport(batch, AtomicReference(batch))
        val conv = ChannelConversationController(
            scope = ChannelConversationScope(orgA, ordinaryChannelId, "General", "", ChannelKind.TEXT, ChannelRoomState.READY, false),
            transport = transport,
            fence = fence,
            onAuthenticatedSync = { _, _ -> fence.invalidate() },
        )
        conv.bootstrap()
        assertTrue(conv.isCleared)
        assertTrue(conv.messages.isEmpty())
        assertFalse(conv.isBootstrapped)
    }

    @Test
    fun encryptedRefreshSyncInvokesOnAuthenticatedSyncWithoutOrdinaryBackfillOrTimelineMutation() {
        val roomId = "!room:atelier.kodera.test"
        val initialBatch = MatrixSyncBatch(
            nextBatch = "b1",
            roomEvents = emptyMap(),
            plaintextAllowedRooms = setOf(roomId),
        )
        val encryptedLimitedBatch = MatrixSyncBatch(
            nextBatch = "b2",
            roomEvents = mapOf(
                roomId to listOf(
                    MatrixRawTimelineEvent("m.room.message", "\$enc1", "@alice:atelier.kodera.test", 20L, "m.text", "Must not render")
                )
            ),
            roomDeltas = mapOf(
                roomId to MatrixRoomSyncDelta(
                    events = listOf(
                        MatrixRawTimelineEvent("m.room.message", "\$enc1", "@alice:atelier.kodera.test", 20L, "m.text", "Must not render")
                    ),
                    limited = true,
                    prevBatch = "prev-token-1",
                )
            ),
            plaintextAllowedRooms = emptySet(),
            encryptedRooms = setOf(roomId),
            roomEncryptionAlgorithms = mapOf(roomId to ConfidentialProtocolConstants.ALGORITHM_LEGACY_MEGOLM),
        )
        val syncBatchRef = AtomicReference(initialBatch)
        val transport = SyncStubTransport(initialBatch, syncBatchRef)
        var authSyncCalls = 0
        val conv = ChannelConversationController(
            scope = ChannelConversationScope(orgA, ordinaryChannelId, "General", "", ChannelKind.TEXT, ChannelRoomState.READY, false),
            transport = transport,
            onAuthenticatedSync = { _, _ -> authSyncCalls++ },
        )
        conv.bootstrap()
        assertTrue(conv.isBootstrapped)
        assertTrue(conv.plaintextAllowed)
        conv.updateComposerText("Draft before encryption")
        assertTrue(conv.canSend)
        assertEquals(1, authSyncCalls)

        syncBatchRef.set(encryptedLimitedBatch)
        conv.refreshSync()
        assertEquals(2, authSyncCalls)
        assertEquals(0, transport.backfillCalls)
        assertTrue(conv.messages.isEmpty())
        // Synchronously revokes plaintextAllowed and blocks canSend even without upstream teardown!
        assertFalse(conv.plaintextAllowed)
        assertFalse(conv.canSend)
        assertEquals(io.kodera.android.R.string.conversation_status_secure_transport_required, conv.syncStatusRes)
    }
}
