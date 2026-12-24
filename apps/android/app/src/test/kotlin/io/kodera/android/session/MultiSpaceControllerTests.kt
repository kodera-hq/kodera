package io.kodera.android.session

import io.kodera.android.auth.ConnectionPolicy
import io.kodera.android.auth.SessionStorage
import io.kodera.android.auth.url
import io.kodera.android.client.AccountDeletionReceipt
import io.kodera.android.client.AccountDeletionStatus
import io.kodera.android.client.AuthPrompt
import io.kodera.android.client.AuthorizationBackend
import io.kodera.android.client.EncryptedMultiIssuerOidcStore
import io.kodera.android.client.FreshToken
import io.kodera.android.client.InMemoryOidcSessionStore
import io.kodera.android.client.KnownSpace
import io.kodera.android.client.KoderaSignInService
import io.kodera.android.client.MatrixHttpReply
import io.kodera.android.client.MatrixHttpStub
import io.kodera.android.client.MatrixSessionExchangeClient
import io.kodera.android.client.MeOutcome
import io.kodera.android.client.MemberOrganisation
import io.kodera.android.client.MemberProfile
import io.kodera.android.client.OidcSessionStore
import io.kodera.android.client.PersistedMatrixSession
import io.kodera.android.client.ResolvedTenant
import io.kodera.android.client.RoomAccessOutcome
import io.kodera.android.client.RoomGrant
import io.kodera.android.client.RustSessionVault
import io.kodera.android.client.SafetyOutcome
import io.kodera.android.client.SessionKeys
import io.kodera.android.client.SessionVaultBinding
import io.kodera.android.client.SignOutIntent
import io.kodera.android.client.SignOutIntentStore
import io.kodera.android.client.SignInAttempt
import io.kodera.android.client.SignInConfiguration
import io.kodera.android.client.StoredGrant
import io.kodera.android.client.TenantResolution
import io.kodera.android.client.VoiceCallGrantProvider
import io.kodera.android.client.VoiceCallSession
import io.kodera.android.client.VoiceCallTarget
import io.kodera.android.client.VoiceCameraFacing
import io.kodera.android.client.VoiceMediaCallbacks
import io.kodera.android.client.VoiceMediaConnectResult
import io.kodera.android.client.VoiceMediaEngine
import io.kodera.android.client.VoiceSessionPhase
import io.kodera.android.client.VoiceSystemCallBridge
import io.kodera.android.client.WorkspaceChannel
import io.kodera.android.client.WorkspaceChannelLifecycle
import io.kodera.android.client.WorkspaceOutcome
import io.kodera.android.client.WorkspaceSetup
import io.kodera.android.client.WorkspaceSetupState
import io.kodera.android.client.WorkspaceSnapshot
import io.kodera.android.client.WorkspaceState
import io.kodera.android.domain.AdmittedIssuer
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.domain.Kdv1SessionVaultCodec
import io.kodera.android.domain.LoopbackPolicy
import io.kodera.android.domain.VaultAccount
import io.kodera.android.entry.Deployment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class MultiSpaceControllerTests {
    private val issuerOrigin = url(ConnectionPolicy.HTTPS, "auth.kodera.test")
    private val issuerCommunity = "$issuerOrigin/realms/community"
    private val issuerBeta = "$issuerOrigin/realms/beta-sa"
    private val coreOrigin = url(ConnectionPolicy.HTTPS, "core.kodera.test")

    private val orgCommunity = MemberOrganisation(
        id = "11111111-1111-4111-8111-111111111111",
        slug = "community",
        name = "Community",
        realm = "community",
        role = "member",
        state = "active",
    )
    private val orgSharedAcme = MemberOrganisation(
        id = "22222222-2222-4222-8222-222222222222",
        slug = "acme-shared",
        name = "Acme Shared",
        realm = "community",
        role = "member",
        state = "active",
    )
    private val orgBeta = MemberOrganisation(
        id = "33333333-3333-4333-8333-333333333333",
        slug = "beta-corp",
        name = "Beta Corp",
        realm = "beta-sa",
        role = "member",
        state = "active",
    )

    private val textChan = WorkspaceChannel(
        id = "44444444-4444-4444-8444-444444444444",
        kind = ChannelKind.TEXT,
        name = "General",
        templateKey = null,
        topic = "",
        lifecycle = WorkspaceChannelLifecycle.ACTIVE,
        roomState = ChannelRoomState.READY,
        isConfidential = false,
    )
    private val voiceChan = WorkspaceChannel(
        id = "55555555-5555-4555-8555-555555555555",
        kind = ChannelKind.AUDIO,
        name = "Standup",
        templateKey = null,
        topic = "",
        lifecycle = WorkspaceChannelLifecycle.ACTIVE,
        roomState = ChannelRoomState.READY,
        isConfidential = false,
    )

    private fun workspaceOf(orgId: String) = WorkspaceSnapshot(
        organisationId = orgId,
        state = WorkspaceState.INITIALISED,
        setup = WorkspaceSetup(WorkspaceSetupState.READY, null),
        canInitialise = false,
        id = "77777777-7777-4777-8777-777777777777",
        categories = emptyList(),
        uncategorisedChannels = listOf(textChan, voiceChan),
    )

    private class TestBackend : AuthorizationBackend {
        val authorizedIssuers = CopyOnWriteArrayList<String>()
        val revokedIssuers = CopyOnWriteArrayList<String>()
        override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration): StoredGrant {
            authorizedIssuers += issuer.issuer
            return StoredGrant(issuer.issuer, "grant-${issuer.realm}", subject = "sub-${issuer.realm}")
        }
        override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) = FreshToken("tok-${grant.state}", grant)
        override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) {
            revokedIssuers += grant.issuer
        }
        override fun authenticatedSubject(grant: StoredGrant): String = "sub-${grant.state}"
    }

    private class RecordingVoiceMedia : VoiceMediaEngine {
        val connectCalls = AtomicInteger(0)
        val disconnectCalls = AtomicInteger(0)
        @Volatile var cameraEnabled = false
        override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks): VoiceMediaConnectResult {
            connectCalls.incrementAndGet()
            return VoiceMediaConnectResult(handle = Any(), microphonePublished = publishMicrophone)
        }
        override fun setMicrophoneEnabled(handle: Any, enabled: Boolean) = true
        override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
        override fun setCameraEnabled(handle: Any, enabled: Boolean, facing: VoiceCameraFacing): Boolean {
            cameraEnabled = enabled
            return true
        }
        override fun disconnect(handle: Any) {
            cameraEnabled = false
            disconnectCalls.incrementAndGet()
        }
    }

    private class SoftwareKeys : SessionKeys {
        var key: SecretKey? = null
        override fun existing(): SecretKey? = key
        override fun getOrCreate(): SecretKey =
            key ?: KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }
        override fun destroy() { key = null }
    }

    private fun newFixture(
        voiceMedia: VoiceMediaEngine? = null,
        voiceGrantProvider: VoiceCallGrantProvider? = null,
    ): MultiSpaceFixture {
        val root = Files.createTempDirectory("kodera-multispace-ctrl").toFile()
        val store = InMemoryOidcSessionStore()
        val backend = TestBackend()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, backend)
        val keysByName = HashMap<String, SoftwareKeys>()
        val vault = RustSessionVault(
            directory = SessionStorage.vaultV2Directory(root),
            issuerKeys = { name -> keysByName.getOrPut(name) { SoftwareKeys() } },
            legacyFile = SessionStorage.rustVaultFile(root),
            legacyKeys = SoftwareKeys(),
        )
        val fetchedWorkspaces = CopyOnWriteArrayList<String>()
        val immediate = Executor { it.run() }
        val controller = SessionController(
            deployment = Deployment(
                discovery = null,
                signIn = config,
                coreApiOrigin = coreOrigin,
                developmentIssuer = null,
                consoleOrigin = null,
            ),
            backend = null,
            service = service,
            main = immediate,
            onMainThread = { true },
            workers = immediate,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                val orgs = if (activeIssuer == issuerBeta) {
                    listOf(orgBeta)
                } else {
                    listOf(orgCommunity, orgSharedAcme)
                }
                MeOutcome.Member(
                    MemberProfile(
                        id = "66666666-6666-4666-8666-666666666666",
                        email = "member@kodera.test",
                        displayName = "Member",
                        organisations = orgs,
                    )
                )
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId ->
                fetchedWorkspaces += orgId
                WorkspaceOutcome.Loaded(workspaceOf(orgId))
            },
            rustSessionVault = vault,
            sessionStateDir = SessionStorage.sessionDirectory(root),
            voiceMediaEngine = voiceMedia,
            voiceGrantProvider = voiceGrantProvider,
        )
        controller.onForeground()
        return MultiSpaceFixture(root, store, backend, service, vault, fetchedWorkspaces, controller)
    }

    private class MultiSpaceFixture(
        val root: File,
        val store: InMemoryOidcSessionStore,
        val backend: TestBackend,
        val service: KoderaSignInService,
        val vault: RustSessionVault,
        val fetchedWorkspaces: CopyOnWriteArrayList<String>,
        val controller: SessionController,
    ) : AutoCloseable {
        override fun close() {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test fun sharedAndDedicatedRealmSwitchingPreservesSiblingIssuersAndPreventsCrossSpaceLeakage() {
        newFixture().use { f ->
            // 1. Sign into community issuer (shared realm with community + acme-shared).
            f.controller.start()
            f.controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            assertEquals(listOf("community", "acme-shared"), f.controller.knownSpaces.map { it.slug })
            assertEquals(orgCommunity.id, (f.controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
            val initialFailedSendStore = f.controller.failedSendStore
            val initialDmController = f.controller.directMessagesController
            assertNotNull(initialDmController)

            // 2. Shared-realm switch: community -> acme-shared reuses OIDC grant (0 extra browser auths),
            //    rotates SessionFence / FailedSendStore / DirectMessagesController.
            val sharedTarget = f.controller.knownSpaces.first { it.organisationId == orgSharedAcme.id }
            f.controller.requestSwitchSpace(sharedTarget)
            assertEquals(1, f.backend.authorizedIssuers.size)
            assertEquals(orgSharedAcme.id, (f.controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
            assertNotSame("FailedSendStore must rotate across spaces", initialFailedSendStore, f.controller.failedSendStore)
            assertNotSame("DirectMessagesController must reset across spaces", initialDmController, f.controller.directMessagesController)
            assertTrue("Search cache cleared on switch", f.controller.cachedSearchMessages.isEmpty())

            // 3. Add dedicated-realm Beta Corp without wiping Community OIDC grant!
            f.controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            assertEquals(listOf("community", "acme-shared", "beta-corp"), f.controller.knownSpaces.map { it.slug })
            assertEquals(orgBeta.id, (f.controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
            assertTrue("Community OIDC grant must survive dedicated-realm sign-in", f.store.hasStoredGrant(issuerCommunity))
            assertTrue("Beta OIDC grant stored", f.store.hasStoredGrant(issuerBeta))

            // 4. Hot-switch back from Beta Corp -> Community: zero extra browser auth, sibling Beta grant kept!
            val authCountBeforeSwitch = f.backend.authorizedIssuers.size
            val betaFailedSendStore = f.controller.failedSendStore
            val betaDmController = f.controller.directMessagesController
            val communitySpace = f.controller.knownSpaces.first { it.organisationId == orgCommunity.id }
            f.controller.requestSwitchSpace(communitySpace)
            assertEquals(authCountBeforeSwitch, f.backend.authorizedIssuers.size)
            assertEquals(orgCommunity.id, (f.controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
            assertNotSame(betaFailedSendStore, f.controller.failedSendStore)
            assertNotSame(betaDmController, f.controller.directMessagesController)
            assertTrue("Beta OIDC grant preserved after hot-switch", f.store.hasStoredGrant(issuerBeta))

            // 5. Active-space-only sync check: workspace fetches ONLY targeted the active org at each step.
            assertEquals(listOf(orgCommunity.id, orgSharedAcme.id, orgBeta.id, orgCommunity.id), f.fetchedWorkspaces.toList())
        }
    }

    @Test fun dedicatedRealmMissingGrantShowsInlineReauthWithoutWipingActiveSpace() {
        newFixture().use { f ->
            f.controller.start()
            f.controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            f.controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            // Switch back to community, then simulate beta grant expiring/being wiped.
            f.controller.requestSwitchSpace(f.controller.knownSpaces.first { it.organisationId == orgCommunity.id })
            f.store.wipe(issuerBeta)

            val betaSpace = f.controller.knownSpaces.first { it.organisationId == orgBeta.id }
            f.controller.requestSwitchSpace(betaSpace)
            // Active space remains community; inline re-auth sheet targets Beta Corp!
            assertEquals(orgCommunity.id, (f.controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
            assertEquals(orgBeta.id, f.controller.pendingSpaceReauth?.organisationId)
            assertTrue(f.controller.knownSpaces.first { it.organisationId == orgBeta.id }.needsReauth)
            assertTrue("Community OIDC grant remains intact", f.store.hasStoredGrant(issuerCommunity))
        }
    }

    private fun waitUntil(timeoutMs: Long = 2_000L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!predicate() && System.nanoTime() < deadline) {
            Thread.yield()
        }
        assertTrue("Condition did not settle within ${timeoutMs}ms", predicate())
    }

    @Test fun leaveCallGuardPromptsAndDisconnectsCallBeforeSwitchingSpace() {
        val voiceMedia = RecordingVoiceMedia()
        val grantProvider = VoiceCallGrantProvider { target ->
            RoomAccessOutcome.Granted(
                RoomGrant(
                    url = "wss://livekit.kodera.test",
                    token = "lk-tok-${target.channelId}",
                    listenOnly = false,
                )
            )
        }
        newFixture(voiceMedia = voiceMedia, voiceGrantProvider = grantProvider).use { f ->
            f.controller.start()
            f.controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            f.controller.enterVoiceChannel(voiceChan, orgCommunity.id, microphoneDenied = false)
            waitUntil { f.controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED }
            assertTrue(f.controller.voiceCallSnapshot.isActive)
            f.controller.setVoiceCameraEnabled(true)
            waitUntil { voiceMedia.cameraEnabled }

            val targetSpace = f.controller.knownSpaces.first { it.organisationId == orgSharedAcme.id }
            // Request switch during active call -> LeaveCallGuard intercepts!
            f.controller.requestSwitchSpace(targetSpace)
            assertNotNull(f.controller.pendingSpaceSwitchConfirmation)
            assertEquals(orgSharedAcme.id, f.controller.pendingSpaceSwitchConfirmation?.target?.organisationId)
            assertTrue("Call must remain active while guard is displayed", f.controller.voiceCallSnapshot.isActive)
            assertEquals(0, voiceMedia.disconnectCalls.get())
            assertEquals(orgCommunity.id, (f.controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)

            // Cancelling preserves call and space.
            f.controller.cancelPendingSpaceSwitch()
            assertNull(f.controller.pendingSpaceSwitchConfirmation)
            assertTrue(f.controller.voiceCallSnapshot.isActive)

            // Re-request and confirm -> call disconnects cleanly BEFORE switching to Acme Shared!
            f.controller.requestSwitchSpace(targetSpace)
            f.controller.confirmLeaveCallAndSwitchSpace()
            waitUntil { voiceMedia.disconnectCalls.get() == 1 }
            waitUntil { (f.controller.workspace as? WorkspaceViewState.Loaded)?.snapshot?.organisationId == orgSharedAcme.id }
            assertNull(f.controller.pendingSpaceSwitchConfirmation)
            assertFalse("Call disconnected before switch", f.controller.voiceCallSnapshot.isActive)
            assertFalse("Camera turned off on disconnect", voiceMedia.cameraEnabled)
        }
    }

    @Test fun signOutWorkspaceRetiresOnlyTargetDedicatedIssuerWhileFullSignOutWipesAll() {
        newFixture().use { f ->
            f.controller.start()
            f.controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            f.controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)

            // Seed KDV2 vault slots for both issuers.
            val bindingCommunity = SessionVaultBinding(
                issuerCommunity,
                VaultAccount("community.kodera.test", "@alice:community.kodera.test"),
                orgCommunity.id,
                "dev-1",
            )
            val bindingBeta = SessionVaultBinding(
                issuerBeta,
                VaultAccount("beta-corp.kodera.test", "@alice:beta-corp.kodera.test"),
                orgBeta.id,
                "dev-1",
            )
            val sessionCommunity = PersistedMatrixSession(
                url(ConnectionPolicy.HTTPS, "community.kodera.test"),
                "community.kodera.test",
                "@alice:community.kodera.test",
                "KDR1",
                "tok-community",
                null,
            )
            val sessionBeta = PersistedMatrixSession(
                url(ConnectionPolicy.HTTPS, "beta-corp.kodera.test"),
                "beta-corp.kodera.test",
                "@alice:beta-corp.kodera.test",
                "KDR2",
                "tok-beta",
                null,
            )
            assertTrue(f.vault.sealIfActive(sessionCommunity.encodeVaultBytes(), bindingCommunity) { true })
            assertTrue(f.vault.sealIfActive(sessionBeta.encodeVaultBytes(), bindingBeta) { true })

            // signOutWorkspace on Beta Corp retires ONLY Beta issuer + KDV2 slot and switches cleanly to Community!
            f.controller.signOutWorkspace(orgBeta.id)
            assertFalse("Beta OIDC grant wiped", f.store.hasStoredGrant(issuerBeta))
            assertTrue("Community OIDC grant preserved", f.store.hasStoredGrant(issuerCommunity))
            assertNull("Beta KDV2 slot wiped", f.vault.open(bindingBeta)?.session)
            assertEquals("tok-community", f.vault.open(bindingCommunity)?.session?.accessToken)
            assertTrue("Switched cleanly to remaining Community space", f.controller.phase is SessionPhase.SignedIn)
            assertEquals(orgCommunity.id, (f.controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
            assertTrue(f.controller.knownSpaces.none { it.organisationId == orgBeta.id })

            // Full signOut wipes ALL remaining issuers and space directory!
            f.controller.signOut()
            assertEquals(SessionPhase.SignedOut, f.controller.phase)
            assertFalse(f.store.hasStoredGrant(issuerCommunity))
            assertTrue(f.controller.knownSpaces.isEmpty())
            assertNull(f.vault.open(bindingCommunity)?.session)
        }
    }

    /** Deterministic FIFO manual queue executor so async ordering & races are tested explicitly. */
    private class ManualExecutor : Executor {
        private val queue = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) {
            synchronized(queue) { queue.addLast(command) }
        }
        fun pendingCount(): Int = synchronized(queue) { queue.size }
        fun runNext(): Boolean {
            val next = synchronized(queue) { queue.removeFirstOrNull() } ?: return false
            next.run()
            return true
        }
        fun drainAll() {
            while (runNext()) { /* drain */ }
        }
    }

    @Test fun overlappingRapidSpaceSwitchesStaySynchronizedBetweenServiceAndController() {
        val mainQueue = ManualExecutor()
        val workerQueue = ManualExecutor()
        val root = Files.createTempDirectory("kodera-multispace-overlap").toFile()
        val store = InMemoryOidcSessionStore()
        val backend = TestBackend()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, backend)
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = mainQueue,
            onMainThread = { true },
            workers = workerQueue,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                MeOutcome.Member(
                    MemberProfile(
                        "66666666-6666-4666-8666-666666666666",
                        "member@kodera.test",
                        "Member",
                        if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity, orgSharedAcme),
                    )
                )
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            sessionStateDir = SessionStorage.sessionDirectory(root),
        )
        try {
            fun drainBoth() {
                var progressed = true
                while (progressed) {
                    progressed = false
                    while (workerQueue.runNext()) progressed = true
                    while (mainQueue.runNext()) progressed = true
                }
            }
            controller.onForeground()
            controller.start(); drainBoth()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug); drainBoth()
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug); drainBoth()

            val spaceCommunity = controller.knownSpaces.first { it.organisationId == orgCommunity.id }
            val spaceAcme = controller.knownSpaces.first { it.organisationId == orgSharedAcme.id }
            val spaceBeta = controller.knownSpaces.first { it.organisationId == orgBeta.id }

            // Issue rapid overlapping switches without draining between them: Beta -> Community -> Beta -> Acme!
            controller.requestSwitchSpace(spaceCommunity)
            controller.requestSwitchSpace(spaceBeta)
            controller.requestSwitchSpace(spaceAcme)
            drainBoth()

            // Final settled state MUST match the last user intent (Acme on Community issuer)
            // AND service's accepted owner MUST match controller's phase!
            val signedIn = controller.phase as SessionPhase.SignedIn
            assertEquals(issuerCommunity, signedIn.session.issuer)
            assertEquals(issuerCommunity, service.captureAcceptedOwner()?.session?.issuer)
            assertEquals(orgSharedAcme.id, (controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test fun delayedDirectoryWriteRacingFullSignOutCannotResurrectKnownSpacesBin() {
        val mainQueue = ManualExecutor()
        val workerQueue = ManualExecutor()
        val root = Files.createTempDirectory("kodera-dir-barrier").toFile()
        val knownFile = SessionStorage.knownSpacesFile(root)
        val keysByHash = HashMap<String, SoftwareKeys>()
        val store = EncryptedMultiIssuerOidcStore(
            oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
            issuerKeys = { h -> keysByHash.getOrPut(h) { SoftwareKeys() } },
            knownSpacesFile = knownFile,
            knownSpacesKeys = SoftwareKeys(),
        )
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, TestBackend())
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = mainQueue,
            onMainThread = { true },
            workers = workerQueue,
            fetchMember = {
                MeOutcome.Member(
                    MemberProfile(
                        "66666666-6666-4666-8666-666666666666",
                        "member@kodera.test",
                        "Member",
                        listOf(orgCommunity, orgSharedAcme),
                    )
                )
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            sessionStateDir = SessionStorage.sessionDirectory(root),
        )
        try {
            fun drainAll() {
                var progressed = true
                while (progressed) {
                    progressed = false
                    while (workerQueue.runNext()) progressed = true
                    while (mainQueue.runNext()) progressed = true
                }
            }
            controller.onForeground()
            controller.start(); drainAll()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug); drainAll()
            assertTrue("known-spaces.bin created while signed in", knownFile.isFile)

            // Queue a shared-realm space switch that schedules a delayed directory write on workerQueue,
            // then invoke full signOut BEFORE draining that queued directory write!
            controller.requestSwitchSpace(controller.knownSpaces.first { it.organisationId == orgSharedAcme.id })
            assertTrue("Directory write is queued behind manual executor", workerQueue.pendingCount() > 0)
            controller.signOut()
            // Now drain ALL queued tasks (including the delayed directory write from before signOut).
            drainAll()

            assertEquals(SessionPhase.SignedOut, controller.phase)
            assertFalse("Deletion barrier MUST prevent resurrecting known-spaces.bin", knownFile.exists())
            assertTrue(store.loadKnownSpaces().spaces.isEmpty())
            assertTrue(store.storedIssuers().isEmpty())
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test fun inactiveSpacesTriggerZeroCoreTenantAndZeroMatrixSyncRequestsBeforeTwentyHours() {
        val root = Files.createTempDirectory("kodera-f7-no-poll").toFile()
        val store = InMemoryOidcSessionStore()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, TestBackend())
        val keysByName = HashMap<String, SoftwareKeys>()
        val nowSeconds = AtomicLong(1_700_000_000L)
        val vault = RustSessionVault(
            directory = SessionStorage.vaultV2Directory(root),
            issuerKeys = { n -> keysByName.getOrPut(n) { SoftwareKeys() } },
            legacyFile = SessionStorage.rustVaultFile(root),
            legacyKeys = SoftwareKeys(),
            clockMs = { nowSeconds.get() * 1000L },
        )
        val tenantCalls = CopyOnWriteArrayList<String>()
        val matrixUrls = CopyOnWriteArrayList<String>()
        val exchangeStub = MatrixHttpStub { req ->
            matrixUrls += req.url
            MatrixHttpReply(200, """{"user_id":"@sub-grant-community:acme-shared.kodera.test","device_id":"KDR99","access_token":"syt_new","refresh_token":"syr_new"}""".toByteArray())
        }
        val exchangeClient = MatrixSessionExchangeClient(
            httpStub = exchangeStub,
            clockMillis = { nowSeconds.get() * 1000L },
            sleep = { _, _ -> },
            jitter = { 0.0 },
        )
        val immediate = Executor { it.run() }
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediate,
            onMainThread = { true },
            workers = immediate,
            fetchMember = {
                MeOutcome.Member(
                    MemberProfile(
                        "66666666-6666-4666-8666-666666666666",
                        "member@kodera.test",
                        "Member",
                        listOf(orgCommunity, orgSharedAcme),
                    )
                )
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            clockUnixSeconds = nowSeconds::get,
            rustSessionVault = vault,
            sessionStateDir = SessionStorage.sessionDirectory(root),
            matrixSessionExchange = MatrixSessionExchangeWiring(true, exchangeClient) { false },
            fetchTenant = { _, orgId ->
                tenantCalls += orgId
                val slug = if (orgId == orgCommunity.id) "community" else "acme-shared"
                TenantResolution.Tenant(
                    ResolvedTenant(slug, url(ConnectionPolicy.HTTPS, "$slug.kodera.test/_kodera/matrix/session/exchange"))
                )
            },
        )
        try {
            controller.onForeground()
            controller.start()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            // Seed a fresh KDV2 session for inactive orgSharedAcme (issued NOW, age = 0h < 20h).
            val deviceFile = SessionStorage.vaultDeviceIdFile(SessionStorage.sessionDirectory(root))
            deviceFile.parentFile?.mkdirs()
            val devId = if (deviceFile.isFile) deviceFile.readText().trim() else "dev-f7".also { deviceFile.writeText(it) }
            val sub = checkNotNull(service.captureAcceptedOwner()?.authenticatedSubject())
            val inactiveBinding = SessionVaultBinding(
                issuerCommunity,
                VaultAccount("acme-shared.kodera.test", "@$sub:acme-shared.kodera.test"),
                orgSharedAcme.id,
                devId,
            )
            val freshSession = PersistedMatrixSession(
                url(ConnectionPolicy.HTTPS, "acme-shared.kodera.test"),
                "acme-shared.kodera.test",
                "@$sub:acme-shared.kodera.test",
                "KDR_FRESH",
                "syt_fresh",
                "syr_fresh",
            )
            assertTrue(vault.sealExchangedIfActive(freshSession.encodeVaultBytes(), inactiveBinding) { true })
            tenantCalls.clear()
            matrixUrls.clear()

            // Advance only 1 hour (< 20h renewal threshold) and run maintenance:
            // MUST make ZERO Core tenant-resolution calls and ZERO Matrix /sync calls for inactive orgSharedAcme!
            nowSeconds.addAndGet(3_600L)
            var done = false
            controller.maintainStoredMatrixSessions { done = true }
            assertTrue(done)
            assertEquals("Zero Core tenant calls before 20h renewal window", emptyList<String>(), tenantCalls.toList())
            assertTrue("Zero Matrix /sync calls for inactive space", matrixUrls.none { "/sync" in it })
            assertTrue("Zero Matrix requests before 20h renewal window", matrixUrls.isEmpty())

            // Advance past 20h threshold -> renewal runs ONLY for token exchange, still ZERO /sync!
            nowSeconds.addAndGet(MatrixReexchangeJobService.INTERVAL_MS / 1000L)
            controller.maintainStoredMatrixSessions()
            assertEquals(listOf(orgSharedAcme.id), tenantCalls.toList())
            assertTrue("Maintenance NEVER runs /sync even at 20h", matrixUrls.none { "/sync" in it })
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test fun leaveCallGuardWaitsForMediaTeardownBarrierAndCoversAdditionalSpaceSignIn() {
        val disconnectEntered = CountDownLatch(1)
        val releaseDisconnect = CountDownLatch(1)
        val blockingVoiceMedia = object : VoiceMediaEngine {
            @Volatile var cameraOffCalled = false
            val disconnectCount = AtomicInteger(0)
            override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks): VoiceMediaConnectResult =
                VoiceMediaConnectResult(handle = Any(), microphonePublished = publishMicrophone)
            override fun setMicrophoneEnabled(handle: Any, enabled: Boolean) = true
            override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
            override fun setCameraEnabled(handle: Any, enabled: Boolean, facing: VoiceCameraFacing): Boolean {
                if (!enabled) cameraOffCalled = true
                return true
            }
            override fun disconnect(handle: Any) {
                disconnectEntered.countDown()
                releaseDisconnect.await(5, TimeUnit.SECONDS)
                disconnectCount.incrementAndGet()
            }
        }
        val grantProvider = VoiceCallGrantProvider { target ->
            RoomAccessOutcome.Granted(RoomGrant("wss://livekit.kodera.test", "lk-${target.channelId}", listenOnly = false))
        }
        newFixture(voiceMedia = blockingVoiceMedia, voiceGrantProvider = grantProvider).use { f ->
            f.controller.start()
            f.controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            f.controller.enterVoiceChannel(voiceChan, orgCommunity.id, microphoneDenied = false)
            waitUntil { f.controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED }

            // 1. Trigger LeaveCallGuard on space switch and confirm while disconnect() is blocked!
            val targetSpace = f.controller.knownSpaces.first { it.organisationId == orgSharedAcme.id }
            f.controller.requestSwitchSpace(targetSpace)
            assertNotNull(f.controller.pendingSpaceSwitchConfirmation)
            f.controller.confirmLeaveCallAndSwitchSpace()
            assertTrue("Media disconnect started", disconnectEntered.await(5, TimeUnit.SECONDS))
            // While media teardown is blocked, target workspace MUST NOT have activated yet!
            assertEquals(
                "Target space must not activate before media teardown finishes",
                orgCommunity.id,
                (f.controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId,
            )
            // Release teardown barrier -> camera off + disconnect finish -> workspace switches!
            releaseDisconnect.countDown()
            waitUntil { (f.controller.workspace as? WorkspaceViewState.Loaded)?.snapshot?.organisationId == orgSharedAcme.id }
            assertTrue("Camera shutdown ran during teardown barrier", blockingVoiceMedia.cameraOffCalled)
            assertEquals(1, blockingVoiceMedia.disconnectCount.get())

            // 2. Active call also guards signInAdditionalSpace()!
            f.controller.enterVoiceChannel(voiceChan, orgSharedAcme.id, microphoneDenied = false)
            waitUntil { f.controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED }
            val authsBefore = f.backend.authorizedIssuers.size
            f.controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            assertNotNull("LeaveCallGuard intercepts additional-space sign-in", f.controller.pendingSpaceSwitchConfirmation)
            assertEquals("Browser auth must not open before guard confirmation", authsBefore, f.backend.authorizedIssuers.size)
            f.controller.confirmLeaveCallAndSwitchSpace()
            waitUntil { (f.controller.workspace as? WorkspaceViewState.Loaded)?.snapshot?.organisationId == orgBeta.id }
            assertEquals(authsBefore + 1, f.backend.authorizedIssuers.size)
        }
    }

    @Test fun coldStartGlobalSignOutRecoveryAndAccountDeletionWipeAllPopulatedIssuers() {
        val root = Files.createTempDirectory("kodera-global-signout-recovery").toFile()
        val sessionDir = SessionStorage.sessionDirectory(root)
        val oidcKeys = HashMap<String, SoftwareKeys>()
        val knownKeys = SoftwareKeys()
        val vaultKeys = HashMap<String, SoftwareKeys>()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val immediate = Executor { it.run() }

        fun makeStore(): EncryptedMultiIssuerOidcStore = EncryptedMultiIssuerOidcStore(
            oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
            issuerKeys = { h -> oidcKeys.getOrPut(h) { SoftwareKeys() } },
            knownSpacesFile = SessionStorage.knownSpacesFile(root),
            knownSpacesKeys = knownKeys,
        )
        fun makeVault(): RustSessionVault = RustSessionVault(
            directory = SessionStorage.vaultV2Directory(root),
            issuerKeys = { n -> vaultKeys.getOrPut(n) { SoftwareKeys() } },
            legacyFile = SessionStorage.rustVaultFile(root),
            legacyKeys = SoftwareKeys(),
        )

        try {
            // Seed BOTH issuers (OIDC grants + KDV2 vault slots) in Process 1.
            val store1 = makeStore()
            val vault1 = makeVault()
            val service1 = KoderaSignInService(config, store1, TestBackend())
            service1.signInAccepted(issuerCommunity)
            service1.signInAccepted(issuerBeta)
            val bA = SessionVaultBinding(issuerCommunity, VaultAccount("community.kodera.test", "@a:community.kodera.test"), orgCommunity.id, "dev-1")
            val bB = SessionVaultBinding(issuerBeta, VaultAccount("beta-corp.kodera.test", "@a:beta-corp.kodera.test"), orgBeta.id, "dev-1")
            val sA = PersistedMatrixSession(url(ConnectionPolicy.HTTPS, "community.kodera.test"), "community.kodera.test", "@a:community.kodera.test", "KDR1", "tok-a", null)
            val sB = PersistedMatrixSession(url(ConnectionPolicy.HTTPS, "beta-corp.kodera.test"), "beta-corp.kodera.test", "@a:beta-corp.kodera.test", "KDR2", "tok-b", null)
            assertTrue(vault1.sealIfActive(sA.encodeVaultBytes(), bA) { true })
            assertTrue(vault1.sealIfActive(sB.encodeVaultBytes(), bB) { true })

            // Simulate crash mid-global-sign-out: global marker "1" is persisted while BOTH issuers still exist on disk.
            SessionStorage.unwipedMarkerFile(sessionDir).apply { parentFile?.mkdirs(); writeText("1\n") }

            // Cold start in Process 2: MUST finish wiping ALL issuers & KDV2 vaults and NEVER auto-enter a sibling!
            val store2 = makeStore()
            val vault2 = makeVault()
            val service2 = KoderaSignInService(config, store2, TestBackend())
            val controller2 = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = service2,
                main = immediate,
                onMainThread = { true },
                workers = immediate,
                rustSessionVault = vault2,
                sessionStateDir = sessionDir,
            )
            controller2.start()
            assertEquals(SessionPhase.SignedOut, controller2.phase)
            assertFalse("Community grant wiped on global recovery", store2.hasStoredGrant(issuerCommunity))
            assertFalse("Beta grant wiped on global recovery", store2.hasStoredGrant(issuerBeta))
            assertFalse("No orphaned .bin files remain", store2.hasAnyStoredGrantFile())
            assertNull("Community KDV2 vault wiped", vault2.open(bA)?.session)
            assertNull("Beta KDV2 vault wiped", vault2.open(bB)?.session)
            assertFalse("Global marker cleared once all wipes succeeded", SessionStorage.unwipedMarkerFile(sessionDir).exists())
            controller2.close()

            // Verify account deletion also wipes ALL stored issuers and KDV2 slots!
            val store3 = makeStore()
            val vault3 = makeVault()
            val service3 = KoderaSignInService(config, store3, TestBackend())
            val controller3 = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = service3,
                main = immediate,
                onMainThread = { true },
                workers = immediate,
                fetchMember = {
                    val activeIssuer = service3.captureAcceptedOwner()?.session?.issuer
                    MeOutcome.Member(
                        MemberProfile(
                            "66666666-6666-4666-8666-666666666666",
                            "member@kodera.test",
                            "Member",
                            if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity),
                        )
                    )
                },
                requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
                rustSessionVault = vault3,
                sessionStateDir = sessionDir,
                requestDeletion = { _, _, _ ->
                    SafetyOutcome.Accepted(
                        AccountDeletionReceipt(
                            id = "88888888-8888-4888-8888-888888888888",
                            status = AccountDeletionStatus.Queued,
                        )
                    )
                },
            )
            controller3.onForeground()
            controller3.start()
            controller3.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            controller3.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            assertTrue(vault3.sealIfActive(sA.encodeVaultBytes(), bA) { true })
            assertTrue(vault3.sealIfActive(sB.encodeVaultBytes(), bB) { true })

            var deletionResult: SafetyOutcome<AccountDeletionReceipt>? = null
            controller3.requestAccountDeletion("leaving", "del-key-1") { deletionResult = it }
            assertTrue(deletionResult is SafetyOutcome.Accepted)
            assertEquals(SessionPhase.SignedOut, controller3.phase)
            assertFalse(store3.hasStoredGrant(issuerCommunity))
            assertFalse(store3.hasStoredGrant(issuerBeta))
            assertNull(vault3.open(bA)?.session)
            assertNull(vault3.open(bB)?.session)
            controller3.close()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun scopedSharedRealmSignOutDoesNotResurrectAfterMeRefreshOrRestartAndNeverWipesActiveIssuer() {
        val root = Files.createTempDirectory("kodera-shared-signout-tombstone").toFile()
        val sessionDir = SessionStorage.sessionDirectory(root)
        val store = InMemoryOidcSessionStore()
        val vaultKeys = HashMap<String, SoftwareKeys>()
        val vault = RustSessionVault(
            directory = SessionStorage.vaultV2Directory(root),
            issuerKeys = { n -> vaultKeys.getOrPut(n) { SoftwareKeys() } },
            legacyFile = SessionStorage.rustVaultFile(root),
            legacyKeys = SoftwareKeys(),
        )
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val immediate = Executor { it.run() }
        val deviceFile = SessionStorage.vaultDeviceIdFile(sessionDir).apply { parentFile?.mkdirs(); writeText("dev-shared") }

        fun newController(service: KoderaSignInService) = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediate,
            onMainThread = { true },
            workers = immediate,
            fetchMember = {
                MeOutcome.Member(
                    MemberProfile(
                        "66666666-6666-4666-8666-666666666666",
                        "member@kodera.test",
                        "Member",
                        listOf(orgCommunity, orgSharedAcme),
                    )
                )
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            rustSessionVault = vault,
            sessionStateDir = sessionDir,
        )

        try {
            val service1 = KoderaSignInService(config, store, TestBackend())
            val c1 = newController(service1)
            c1.onForeground()
            c1.start()
            c1.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            assertEquals(listOf("community", "acme-shared"), c1.knownSpaces.map { it.slug })

            val sub = checkNotNull(service1.captureAcceptedOwner()?.authenticatedSubject())
            val bCommunity = SessionVaultBinding(issuerCommunity, VaultAccount("community.kodera.test", "@$sub:community.kodera.test"), orgCommunity.id, deviceFile.readText())
            val bAcme = SessionVaultBinding(issuerCommunity, VaultAccount("acme-shared.kodera.test", "@$sub:acme-shared.kodera.test"), orgSharedAcme.id, deviceFile.readText())
            val sCommunity = PersistedMatrixSession(url(ConnectionPolicy.HTTPS, "community.kodera.test"), "community.kodera.test", "@$sub:community.kodera.test", "KDR1", "tok-comm", null)
            val sAcme = PersistedMatrixSession(url(ConnectionPolicy.HTTPS, "acme-shared.kodera.test"), "acme-shared.kodera.test", "@$sub:acme-shared.kodera.test", "KDR2", "tok-acme", null)
            assertTrue(vault.sealIfActive(sCommunity.encodeVaultBytes(), bCommunity) { true })
            assertTrue(vault.sealIfActive(sAcme.encodeVaultBytes(), bAcme) { true })

            // Sign out of shared-realm inactive orgSharedAcme while community is active:
            c1.signOutWorkspace(orgSharedAcme.id, issuerCommunity)
            assertTrue("Active issuer OIDC grant MUST survive shared-realm workspace sign-out", store.hasStoredGrant(issuerCommunity))
            assertTrue("Active session stays signed in", c1.phase is SessionPhase.SignedIn)
            assertNull("Signed-out shared-realm Matrix slot retired", vault.open(bAcme)?.session)
            assertEquals("tok-comm", vault.open(bCommunity)?.session?.accessToken)
            assertEquals(listOf("community"), c1.knownSpaces.map { it.slug })

            // Trigger fresh /me returning BOTH orgs -> tombstone MUST prevent resurrecting acme-shared!
            c1.reloadMember()
            assertEquals(listOf("community"), c1.knownSpaces.map { it.slug })
            c1.close()

            // Restart app in Process 2 -> tombstone survives restart and acme-shared stays hidden!
            val service2 = KoderaSignInService(config, store, TestBackend())
            val c2 = newController(service2)
            c2.onForeground()
            c2.start()
            assertEquals(listOf("community"), c2.knownSpaces.map { it.slug })
            assertTrue(store.hasStoredGrant(issuerCommunity))
            c2.close()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun cancellingAdditionalSpaceSignInPreservesActiveOwnerAndWorkspace() {
        val authStarted = CountDownLatch(1)
        val authCancelled = CountDownLatch(1)
        val root = Files.createTempDirectory("kodera-cancel-add-signin").toFile()
        val store = InMemoryOidcSessionStore()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val backend = object : AuthorizationBackend {
            override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration): StoredGrant =
                StoredGrant(issuer.issuer, "grant-${issuer.realm}", subject = "sub-${issuer.realm}")
            override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration, prompt: AuthPrompt?, attempt: SignInAttempt): StoredGrant {
                if (issuer.issuer == issuerBeta) {
                    authStarted.countDown()
                    authCancelled.await(5, TimeUnit.SECONDS)
                    throw io.kodera.android.client.BackendException(io.kodera.android.client.BackendFailure.CANCELLED)
                }
                return authorize(issuer, configuration)
            }
            override fun cancelAuthorization(attempt: SignInAttempt): Boolean {
                authCancelled.countDown()
                return true
            }
            override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) = FreshToken("tok", grant)
            override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
        }
        val service = KoderaSignInService(config, store, backend)
        val workers = java.util.concurrent.Executors.newCachedThreadPool()
        val mainQueue = ManualExecutor()
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = mainQueue,
            onMainThread = { true },
            workers = workers,
            fetchMember = {
                MeOutcome.Member(
                    MemberProfile(
                        "66666666-6666-4666-8666-666666666666",
                        "member@kodera.test",
                        "Member",
                        listOf(orgCommunity),
                    )
                )
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            sessionStateDir = SessionStorage.sessionDirectory(root),
        )
        try {
            controller.onForeground()
            controller.start()
            waitUntil { mainQueue.drainAll(); controller.phase == SessionPhase.SignedOut }
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            waitUntil { mainQueue.drainAll(); (controller.workspace as? WorkspaceViewState.Loaded)?.snapshot?.organisationId == orgCommunity.id }
            val originalOwner = checkNotNull(service.captureAcceptedOwner())

            // Start additional sign-in for Beta and explicitly cancel it while in flight.
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            assertTrue(controller.spaceReauthInProgress)
            assertTrue("Additional sign-in reached backend", authStarted.await(5, TimeUnit.SECONDS))
            controller.cancelAdditionalSignIn()
            waitUntil { mainQueue.drainAll(); !controller.spaceReauthInProgress }

            // Active owner, signed-in phase, and Community workspace MUST remain completely untouched!
            assertFalse(originalOwner.isRetired)
            assertEquals(originalOwner, service.captureAcceptedOwner())
            assertEquals(issuerCommunity, (controller.phase as SessionPhase.SignedIn).session.issuer)
            assertEquals(orgCommunity.id, (controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
            assertTrue(store.hasStoredGrant(issuerCommunity))
        } finally {
            controller.close()
            workers.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test fun crossIssuerFollowedBySameIssuerOverlapKeepsServiceAndControllerSynchronized() {
        val root = Files.createTempDirectory("kodera-ab-a2-overlap").toFile()
        val store = InMemoryOidcSessionStore()
        val backend = TestBackend()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, backend)
        val workerQueue = ManualExecutor()
        val mainQueue = ManualExecutor()
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = mainQueue,
            onMainThread = { true },
            workers = workerQueue,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity, orgSharedAcme)
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "member@kodera.test", "Member", orgs))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            sessionStateDir = SessionStorage.sessionDirectory(root),
        )
        fun drainAll() {
            var guard = 0
            while ((workerQueue.pendingCount() > 0 || mainQueue.pendingCount() > 0) && guard++ < 50) {
                workerQueue.drainAll()
                mainQueue.drainAll()
            }
        }
        try {
            controller.onForeground()
            controller.start()
            drainAll()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            drainAll()
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            drainAll()
            val communitySpace = controller.knownSpaces.first { it.organisationId == orgCommunity.id }
            val acmeSpace = controller.knownSpaces.first { it.organisationId == orgSharedAcme.id }
            val betaSpace = controller.knownSpaces.first { it.organisationId == orgBeta.id }
            controller.requestSwitchSpace(communitySpace)
            drainAll()
            assertEquals(issuerCommunity, service.captureAcceptedOwner()?.session?.issuer)
            assertEquals(orgCommunity.id, (controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)

            // Timing 1: Tap B (queued on workerQueue), then tap A2 BEFORE B's worker executes -> B never mutates service!
            controller.requestSwitchSpace(betaSpace)
            controller.requestSwitchSpace(acmeSpace)
            drainAll()
            assertEquals(issuerCommunity, service.captureAcceptedOwner()?.session?.issuer)
            assertEquals(issuerCommunity, (controller.phase as SessionPhase.SignedIn).session.issuer)
            assertEquals(orgSharedAcme.id, (controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)

            // Reset to Community.
            controller.requestSwitchSpace(communitySpace)
            drainAll()

            // Timing 2: Tap B, let B's worker execute & commit ownerB in service while holding mainQueue,
            // THEN tap A2 -> A2 reconciles service back to Community and adopts fresh owner!
            controller.requestSwitchSpace(betaSpace)
            workerQueue.runNext() // B commits ownerB inside service and posts stale callback to mainQueue
            assertEquals(issuerBeta, service.captureAcceptedOwner()?.session?.issuer)
            controller.requestSwitchSpace(acmeSpace)
            drainAll()
            val finalOwner = checkNotNull(service.captureAcceptedOwner())
            assertFalse("Final service owner must be live (not retired)", finalOwner.isRetired)
            assertEquals("Service synchronized back to Community issuer", issuerCommunity, finalOwner.session.issuer)
            assertEquals("Controller synchronized to Community issuer", issuerCommunity, (controller.phase as SessionPhase.SignedIn).session.issuer)
            assertEquals("Controller loaded A2 workspace", orgSharedAcme.id, (controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test fun globalSignOutSealsAllPopulatedKdv2IssuersIntoSignOutIntentStoreBeforeWipe() {
        val root = Files.createTempDirectory("kodera-global-seal-intents").toFile()
        val sessionDir = SessionStorage.sessionDirectory(root)
        val oidcKeys = HashMap<String, SoftwareKeys>()
        val vaultKeys = HashMap<String, SoftwareKeys>()
        val store = EncryptedMultiIssuerOidcStore(
            oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
            issuerKeys = { h -> oidcKeys.getOrPut(h) { SoftwareKeys() } },
            knownSpacesFile = SessionStorage.knownSpacesFile(root),
            knownSpacesKeys = SoftwareKeys(),
        )
        // Stub fails logout HTTP calls so all sealed SignOutIntents stay durably recorded for verification.
        val offlineClient = MatrixSessionExchangeClient(
            httpStub = MatrixHttpStub { _ -> throw java.io.IOException("offline") },
            clockMillis = { 0L },
            sleep = { _, _ -> },
            jitter = { 0.0 },
        )
        val intents = SignOutIntentStore(
            directory = SessionStorage.signOutDirectory(root),
            keys = SoftwareKeys(),
            client = offlineClient,
        )
        val vault = RustSessionVault(
            directory = SessionStorage.vaultV2Directory(root),
            issuerKeys = { n -> vaultKeys.getOrPut(n) { SoftwareKeys() } },
            legacyFile = SessionStorage.rustVaultFile(root),
            legacyKeys = SoftwareKeys(),
        )
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, TestBackend())
        val immediate = Executor { it.run() }
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediate,
            onMainThread = { true },
            workers = immediate,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                MeOutcome.Member(
                    MemberProfile(
                        "66666666-6666-4666-8666-666666666666",
                        "member@kodera.test",
                        "Member",
                        if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity),
                    )
                )
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            rustSessionVault = vault,
            sessionStateDir = sessionDir,
            signOutIntents = intents,
        )
        try {
            controller.onForeground()
            controller.start()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)

            val bA = SessionVaultBinding(issuerCommunity, VaultAccount("community.kodera.test", "@sub-comm:community.kodera.test"), orgCommunity.id, "dev-1")
            val bB = SessionVaultBinding(issuerBeta, VaultAccount("beta-corp.kodera.test", "@sub-beta:beta-corp.kodera.test"), orgBeta.id, "dev-1")
            val sA = PersistedMatrixSession(url(ConnectionPolicy.HTTPS, "community.kodera.test"), "community.kodera.test", "@sub-comm:community.kodera.test", "KDR1", "tok-comm", null)
            val sB = PersistedMatrixSession(url(ConnectionPolicy.HTTPS, "beta-corp.kodera.test"), "beta-corp.kodera.test", "@sub-beta:beta-corp.kodera.test", "KDR2", "tok-beta", null)
            assertTrue(vault.sealIfActive(sA.encodeVaultBytes(), bA) { true })
            assertTrue(vault.sealIfActive(sB.encodeVaultBytes(), bB) { true })
            // Also seed an outstanding admission on issuerCommunity.
            intents.admit(
                SignOutIntent(
                    issuer = issuerCommunity,
                    subject = "sub-admitted",
                    homeserverOrigin = url(ConnectionPolicy.HTTPS, "admitted.kodera.test"),
                    serverName = "admitted.kodera.test",
                    accessToken = "tok-admitted",
                    matrixLogout = true,
                )
            )

            controller.signOut()
            assertEquals(SessionPhase.SignedOut, controller.phase)
            val pending = intents.pending(null)
            val sealedTokens = pending.mapNotNull { it.accessToken }.toSet()
            assertTrue("Community KDV2 session sealed before wipe", "tok-comm" in sealedTokens)
            assertTrue("Beta KDV2 session sealed before wipe", "tok-beta" in sealedTokens)
            assertTrue("Outstanding admission sealed before wipe", "tok-admitted" in sealedTokens)
            assertTrue("All admissions moved to sealed intents", intents.admissions(null).isEmpty())
            assertFalse("All OIDC grants wiped", store.hasAnyStoredGrantFile())
            assertNull("Community KDV2 wiped", vault.open(bA)?.session)
            assertNull("Beta KDV2 wiped", vault.open(bB)?.session)
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test fun globalSignOutEscalatesOverScopedMarkerAndRecoversKeylessBinWithoutLockout() {
        val root = Files.createTempDirectory("kodera-global-marker-keyless").toFile()
        val sessionDir = SessionStorage.sessionDirectory(root)
        val oidcKeys = HashMap<String, SoftwareKeys>()
        val knownKeys = SoftwareKeys()
        val vaultKeys = HashMap<String, SoftwareKeys>()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val immediate = Executor { it.run() }

        fun makeStore() = EncryptedMultiIssuerOidcStore(
            oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
            issuerKeys = { h -> oidcKeys.getOrPut(h) { SoftwareKeys() } },
            knownSpacesFile = SessionStorage.knownSpacesFile(root),
            knownSpacesKeys = knownKeys,
        )
        fun makeVault() = RustSessionVault(
            directory = SessionStorage.vaultV2Directory(root),
            issuerKeys = { n -> vaultKeys.getOrPut(n) { SoftwareKeys() } },
            legacyFile = SessionStorage.rustVaultFile(root),
            legacyKeys = SoftwareKeys(),
        )
        try {
            // Part A: Pre-existing scoped v2 marker MUST escalate to global ("1") when global signOut() starts.
            val markerFile = SessionStorage.unwipedMarkerFile(sessionDir)
            markerFile.parentFile?.mkdirs()
            markerFile.writeText("v2\n$issuerCommunity\n${orgCommunity.id}\n")

            val storeA = makeStore()
            var failFirstWipe = true
            val failingVault = RustSessionVault(
                directory = SessionStorage.vaultV2Directory(root),
                issuerKeys = { n ->
                    val backing = vaultKeys.getOrPut(n) { SoftwareKeys() }
                    object : SessionKeys {
                        override fun existing() = backing.existing()
                        override fun getOrCreate() = backing.getOrCreate()
                        override fun destroy() {
                            if (failFirstWipe) throw java.security.GeneralSecurityException("transient key destroy fail")
                            backing.destroy()
                        }
                    }
                },
                legacyFile = SessionStorage.rustVaultFile(root),
                legacyKeys = SoftwareKeys(),
            )
            val serviceA = KoderaSignInService(config, storeA, TestBackend())
            val controllerA = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = serviceA,
                main = immediate,
                onMainThread = { true },
                workers = immediate,
                fetchMember = {
                    MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", listOf(orgBeta)))
                },
                requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
                rustSessionVault = failingVault,
                sessionStateDir = sessionDir,
            )
            controllerA.onForeground()
            // Enter directly so pre-seeded scoped marker stays on disk before global signOut().
            val ownerBeta = serviceA.signInAccepted(issuerBeta)
            controllerA.enter(ownerBeta, refreshFirst = false)
            val bBeta = SessionVaultBinding(issuerBeta, VaultAccount("beta-corp.kodera.test", "@a:beta-corp.kodera.test"), orgBeta.id, "dev-1")
            val sBeta = PersistedMatrixSession(url(ConnectionPolicy.HTTPS, "beta-corp.kodera.test"), "beta-corp.kodera.test", "@a:beta-corp.kodera.test", "KDR2", "tok-b", null)
            assertTrue(failingVault.sealIfActive(sBeta.encodeVaultBytes(), bBeta) { true })

            controllerA.signOut()
            assertTrue("Global marker persists when wipe fails", markerFile.isFile)
            val markerLines = markerFile.readLines()
            assertEquals("Scoped v2 marker MUST escalate to global '1'", "1", markerLines.first())
            assertTrue(
                "Existing legacy org ID + issuer owner preserved during escalation",
                markerLines.any { it == orgCommunity.id || it == "${orgCommunity.id}\t$issuerCommunity" },
            )
            controllerA.close()

            // Part B: Simulate crash mid-global-sign-out where Community's key was destroyed leaving a keyless .bin,
            // while Beta still has a valid grant + KDV2 entry. Recovery MUST complete cleanly without permanent lockout!
            failFirstWipe = false
            val storeSeed = makeStore()
            val seedService = KoderaSignInService(config, storeSeed, TestBackend())
            seedService.signInAccepted(issuerBeta)
            seedService.signInAccepted(issuerCommunity)
            // Destroy Community's key while leaving its .bin file on disk (active_issuer points to Community!).
            val commHash = io.kodera.android.client.OidcIssuerKey.sha256Hex(issuerCommunity)
            oidcKeys.getValue(commHash).destroy()
            markerFile.writeText("1\n")

            val storeRecover = makeStore()
            val vaultRecover = makeVault()
            val serviceRecover = KoderaSignInService(config, storeRecover, TestBackend())
            val controllerRecover = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = serviceRecover,
                main = immediate,
                onMainThread = { true },
                workers = immediate,
                rustSessionVault = vaultRecover,
                sessionStateDir = sessionDir,
            )
            controllerRecover.start()
            assertEquals(SessionPhase.SignedOut, controllerRecover.phase)
            assertNull("No permanent lockout notice after keyless .bin recovery", controllerRecover.notice)
            assertFalse("Keyless .bin AND sibling .bin wiped", storeRecover.hasAnyStoredGrantFile())
            assertFalse("Global marker cleared", markerFile.exists())
            assertNull("Beta KDV2 wiped", vaultRecover.open(bBeta)?.session)
            controllerRecover.close()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun leaveCallGuardSecondSwitchAwaitsInFlightTeardownAndRejectedExecutorFailsClosed() {
        val disconnectEntered = CountDownLatch(1)
        val releaseDisconnect = CountDownLatch(1)
        val blockingVoiceMedia = object : VoiceMediaEngine {
            val disconnectCount = AtomicInteger(0)
            override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks): VoiceMediaConnectResult =
                VoiceMediaConnectResult(handle = Any(), microphonePublished = publishMicrophone)
            override fun setMicrophoneEnabled(handle: Any, enabled: Boolean) = true
            override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
            override fun setCameraEnabled(handle: Any, enabled: Boolean, facing: VoiceCameraFacing) = true
            override fun disconnect(handle: Any) {
                disconnectEntered.countDown()
                releaseDisconnect.await(5, TimeUnit.SECONDS)
                disconnectCount.incrementAndGet()
            }
        }
        val grantProvider = VoiceCallGrantProvider { target ->
            RoomAccessOutcome.Granted(RoomGrant("wss://livekit.kodera.test", "lk-${target.channelId}", listenOnly = false))
        }
        newFixture(voiceMedia = blockingVoiceMedia, voiceGrantProvider = grantProvider).use { f ->
            f.controller.start()
            f.controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            f.controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            val commSpace = f.controller.knownSpaces.first { it.organisationId == orgCommunity.id }
            val acmeSpace = f.controller.knownSpaces.first { it.organisationId == orgSharedAcme.id }
            val betaSpace = f.controller.knownSpaces.first { it.organisationId == orgBeta.id }
            f.controller.requestSwitchSpace(commSpace)
            assertEquals(orgCommunity.id, (f.controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)

            f.controller.enterVoiceChannel(voiceChan, orgCommunity.id, microphoneDenied = false)
            waitUntil { f.controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED }

            // 1. Request switch to Acme -> confirm -> voiceCallSnapshot clears to IDLE while media teardown is STILL running!
            f.controller.requestSwitchSpace(acmeSpace)
            f.controller.confirmLeaveCallAndSwitchSpace()
            assertTrue("Media disconnect started", disconnectEntered.await(5, TimeUnit.SECONDS))
            assertFalse("Snapshot already IDLE while media teardown is still blocked", f.controller.voiceCallSnapshot.isActive)

            // 2. Second switch to Beta while teardown is in flight MUST NOT bypass the barrier!
            f.controller.requestSwitchSpace(betaSpace)
            assertEquals(
                "Second switch must wait for in-flight media teardown before activating Beta",
                orgCommunity.id,
                (f.controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId,
            )

            // 3. Release media teardown -> ONLY latest target (Beta) activates AFTER disconnect finishes!
            releaseDisconnect.countDown()
            waitUntil { (f.controller.workspace as? WorkspaceViewState.Loaded)?.snapshot?.organisationId == orgBeta.id }
            assertEquals(1, blockingVoiceMedia.disconnectCount.get())
        }

        // 4. Direct fail-closed proof: VoiceCallSession with rejecting mediaExecutor reports false on disconnectForSessionEndAsync!
        var acceptMedia = true
        val flakyMediaExecutor = Executor { task ->
            if (!acceptMedia) throw java.util.concurrent.RejectedExecutionException("media executor saturated")
            task.run()
        }
        val session = VoiceCallSession(
            grantProvider = grantProvider,
            mediaEngine = RecordingVoiceMedia(),
            systemBridge = VoiceSystemCallBridge.NoOp,
            workerExecutor = Executor { it.run() },
            mediaExecutor = flakyMediaExecutor,
        )
        session.join(VoiceCallTarget(orgCommunity.id, voiceChan.id, voiceChan.name, "!r:kodera.test"))
        assertEquals(VoiceSessionPhase.CONNECTED, session.snapshot().phase)
        acceptMedia = false
        var teardownOk: Boolean? = null
        session.disconnectForSessionEndAsync { teardownOk = it }
        assertEquals("Rejected media teardown with live handle MUST fail closed (false)", false, teardownOk)
        session.close()
    }

    @Test fun scopedCompositeKeyIsolationInactiveSubjectBindingTombstoneSelectionAndRefusedRefreshSiblingSwitch() {
        val root = Files.createTempDirectory("kodera-scoped-isolation-r3").toFile()
        val sessionDir = SessionStorage.sessionDirectory(root)
        val store = InMemoryOidcSessionStore()
        val vaultKeys = HashMap<String, SoftwareKeys>()
        val vault = RustSessionVault(
            directory = SessionStorage.vaultV2Directory(root),
            issuerKeys = { n -> vaultKeys.getOrPut(n) { SoftwareKeys() } },
            legacyFile = SessionStorage.rustVaultFile(root),
            legacyKeys = SoftwareKeys(),
        )
        val deviceFile = SessionStorage.vaultDeviceIdFile(sessionDir).apply { parentFile?.mkdirs(); writeText("01935800-0000-7000-8000-0000000000aa") }
        val pushFile = SessionStorage.pushDeviceIdFile(sessionDir).apply { writeText("push-dev-shared-1") }
        val sharedOrgId = "99999999-9999-4999-8999-999999999999"
        val orgBetaSameId = MemberOrganisation(sharedOrgId, "beta-corp", "Beta SameId", "beta-sa", "member", "active")
        val orgCommSameId = MemberOrganisation(sharedOrgId, "comm-same", "Comm SameId", "community", "member", "active")

        var refuseBetaRefresh = false
        val backend = object : AuthorizationBackend {
            override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) =
                StoredGrant(issuer.issuer, "grant-${issuer.realm}", subject = "sub-${issuer.realm}")
            override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean): FreshToken {
                if (refuseBetaRefresh && grant.issuer == issuerBeta) {
                    throw io.kodera.android.client.BackendException(io.kodera.android.client.BackendFailure.REFUSED)
                }
                return FreshToken("tok-${grant.state}", grant)
            }
            override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
            override fun authenticatedSubject(grant: StoredGrant): String = "sub-${grant.state}"
        }
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, backend)
        val immediate = Executor { it.run() }

        fun makeController(svc: KoderaSignInService) = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = svc,
            main = immediate,
            onMainThread = { true },
            workers = immediate,
            fetchMember = {
                val activeIssuer = svc.captureAcceptedOwner()?.session?.issuer
                val orgs = if (activeIssuer == issuerBeta) listOf(orgBetaSameId)
                else listOf(orgCommunity, orgSharedAcme, orgCommSameId)
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            rustSessionVault = vault,
            sessionStateDir = sessionDir,
        )
        try {
            val c1 = makeController(service)
            c1.onForeground()
            c1.start()
            c1.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            val commSubject = checkNotNull(service.storedSubjectForIssuer(issuerCommunity))
            // Seed Matrix KDV2 slots for Community's two shared-realm orgs under Community's subject.
            val bComm = SessionVaultBinding(issuerCommunity, VaultAccount("community.kodera.test", "@$commSubject:community.kodera.test"), orgCommunity.id, deviceFile.readText())
            val bAcme = SessionVaultBinding(issuerCommunity, VaultAccount("acme-shared.kodera.test", "@$commSubject:acme-shared.kodera.test"), orgSharedAcme.id, deviceFile.readText())
            assertTrue(vault.sealIfActive(PersistedMatrixSession(url(ConnectionPolicy.HTTPS, "community.kodera.test"), "community.kodera.test", "@$commSubject:community.kodera.test", "KDR1", "tok-comm", null).encodeVaultBytes(), bComm) { true })
            assertTrue(vault.sealIfActive(PersistedMatrixSession(url(ConnectionPolicy.HTTPS, "acme-shared.kodera.test"), "acme-shared.kodera.test", "@$commSubject:acme-shared.kodera.test", "KDR2", "tok-acme", null).encodeVaultBytes(), bAcme) { true })

            // Switch to Beta (different issuer with SAME orgId = sharedOrgId AND different subject!).
            c1.signInAdditionalSpace(issuerBeta, orgBetaSameId.id, orgBetaSameId.slug)
            assertEquals(issuerBeta, (c1.phase as SessionPhase.SignedIn).session.issuer)

            // Part B: While Beta is active (subject = sub-grant-beta-sa), sign out inactive shared-realm orgSharedAcme
            // on issuerCommunity -> MUST wipe orgSharedAcme's KDV2 slot using issuerCommunity's own subject!
            c1.signOutWorkspace(orgSharedAcme.id, issuerCommunity)
            assertNull("Inactive shared-realm Matrix slot retired using target issuer subject", vault.open(bAcme)?.session)
            assertEquals("Sibling Community slot preserved", "tok-comm", vault.open(bComm)?.session?.accessToken)
            assertTrue("Community OIDC grant preserved", store.hasStoredGrant(issuerCommunity))

            // Part A: Retiring dedicated Beta (sharedOrgId on issuerBeta) MUST NOT remove orgCommSameId (sharedOrgId on issuerCommunity)!
            c1.signOutWorkspace(orgBetaSameId.id, issuerBeta)
            assertFalse("Beta OIDC grant retired", store.hasStoredGrant(issuerBeta))
            assertTrue(
                "Composite-key isolation: orgCommSameId on issuerCommunity survives Beta retirement with same orgId",
                c1.knownSpaces.any { it.organisationId == sharedOrgId && it.issuer == issuerCommunity },
            )
            assertEquals("Switched cleanly to remaining Community issuer", issuerCommunity, (c1.phase as SessionPhase.SignedIn).session.issuer)

            // Part C: Tombstone orgCommunity (which is FIRST in /me), then restart with preferredOrganisationId == null ->
            // /me MUST exclude tombstoned orgCommunity BEFORE automatic selection and pick orgCommSameId instead!
            c1.signOutWorkspace(orgCommunity.id, issuerCommunity)
            assertFalse(c1.knownSpaces.any { it.organisationId == orgCommunity.id })
            c1.close()

            // Clear activeOrganisationId in store so cold start exercises automatic /me org selection!
            store.saveKnownSpaces(store.loadKnownSpaces().copy(activeOrganisationId = null))
            val service2 = KoderaSignInService(config, store, backend)
            val c2 = makeController(service2)
            c2.onForeground()
            c2.start()
            assertEquals(
                "Tombstoned default orgCommunity must NOT be auto-selected on /me",
                sharedOrgId,
                (c2.workspace as WorkspaceViewState.Loaded).snapshot.organisationId,
            )
            assertFalse("Tombstoned orgCommunity must not reappear in knownSpaces", c2.knownSpaces.any { it.organisationId == orgCommunity.id })

            // Part D: Refused refresh on active Beta while valid Community sibling exists -> marks Beta needsReauth,
            // preserves push-device-id.txt, and switches cleanly to Community instead of stranding user in SignedOut!
            c2.signInAdditionalSpace(issuerBeta, orgBetaSameId.id, orgBetaSameId.slug)
            assertEquals(issuerBeta, (c2.phase as SessionPhase.SignedIn).session.issuer)
            refuseBetaRefresh = true
            try {
                checkNotNull(service2.captureAcceptedOwner()).refresh()
            } catch (_: io.kodera.android.client.AccessTokenException) { }
            assertEquals(
                "Refused refresh on Beta with healthy Community sibling switches to Community",
                issuerCommunity,
                (c2.phase as SessionPhase.SignedIn).session.issuer,
            )
            assertTrue("Shared push device ID preserved when valid sibling remains", pushFile.isFile)
            assertTrue(
                "Refused Beta space marked needsReauth",
                c2.knownSpaces.first { it.issuer == issuerBeta }.needsReauth,
            )
            c2.close()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun queuedAdditionalSignInSuspendedAcrossGlobalSignOutIsRejectedWithoutResurrection() {
        val root = Files.createTempDirectory("kodera-add-signin-signout-gap").toFile()
        val store = InMemoryOidcSessionStore()
        val backend = TestBackend()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, backend)
        val workerQueue = ManualExecutor()
        val mainQueue = ManualExecutor()
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = mainQueue,
            onMainThread = { true },
            workers = workerQueue,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                MeOutcome.Member(
                    MemberProfile(
                        "66666666-6666-4666-8666-666666666666",
                        "m@kodera.test",
                        "M",
                        if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity),
                    )
                )
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            sessionStateDir = SessionStorage.sessionDirectory(root),
        )
        fun drainAll() {
            var guard = 0
            while ((workerQueue.pendingCount() > 0 || mainQueue.pendingCount() > 0) && guard++ < 50) {
                workerQueue.drainAll()
                mainQueue.drainAll()
            }
        }
        try {
            controller.onForeground()
            controller.start()
            drainAll()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            drainAll()
            assertEquals(1, backend.authorizedIssuers.size)

            // Queue additional sign-in for Beta (suspended on workerQueue BEFORE signInAccepted executes).
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            // Global sign-out runs synchronously on main thread -> lock-free beginGlobalSignOut bumps fence!
            controller.signOut()
            drainAll()

            assertEquals(SessionPhase.SignedOut, controller.phase)
            assertEquals("Suspended additional sign-in must NEVER open backend after global sign-out", 1, backend.authorizedIssuers.size)
            assertFalse("Beta grant must not be persisted", store.hasStoredGrant(issuerBeta))
            assertFalse("Service must remain signed out", service.isSignedIn)
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test fun additionalSignInPlusSharedRealmAndSwitchPlusFailedSwitchKeepServiceAndControllerSynchronized() {
        val issuerGamma = "$issuerOrigin/realms/gamma-sa"
        val orgGamma = MemberOrganisation("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", "gamma-org", "Gamma Org", "gamma-sa", "member", "active")
        val root = Files.createTempDirectory("kodera-p1-02-reconcile").toFile()
        val store = InMemoryOidcSessionStore()
        val backend = TestBackend()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, backend)
        val workerQueue = ManualExecutor()
        val mainQueue = ManualExecutor()
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = mainQueue,
            onMainThread = { true },
            workers = workerQueue,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                val orgs = when (activeIssuer) {
                    issuerBeta -> listOf(orgBeta)
                    issuerGamma -> listOf(orgGamma)
                    else -> listOf(orgCommunity, orgSharedAcme)
                }
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            sessionStateDir = SessionStorage.sessionDirectory(root),
        )
        fun drainAll() {
            var guard = 0
            while ((workerQueue.pendingCount() > 0 || mainQueue.pendingCount() > 0) && guard++ < 50) {
                workerQueue.drainAll()
                mainQueue.drainAll()
            }
        }
        try {
            controller.onForeground()
            controller.start()
            drainAll()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            drainAll()

            // Scenario 1: additionalSignIn(B) runs on worker and commits ownerB in service while mainQueue
            // is held, then shared-realm selectOrganisation(A2) runs on main -> MUST serialize & reconcile!
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            workerQueue.runNext() // additionalSignIn(B) commits ownerB in service, posts to mainQueue
            assertEquals(issuerBeta, service.captureAcceptedOwner()?.session?.issuer)
            controller.selectOrganisation(orgSharedAcme.id, orgSharedAcme.slug)
            drainAll()
            assertEquals(issuerCommunity, service.captureAcceptedOwner()?.session?.issuer)
            assertEquals(issuerCommunity, (controller.phase as SessionPhase.SignedIn).session.issuer)
            assertEquals(orgSharedAcme.id, (controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)

            // Scenario 2: switch(B) commits ownerB in service while mainQueue is held, then switch(Gamma)
            // fails because Gamma has NO stored grant -> controller MUST reconcile to service's live ownerB!
            val betaSpace = KnownSpace(orgBeta.id, orgBeta.slug, orgBeta.name, issuerBeta, "beta-sa")
            val gammaSpace = KnownSpace(orgGamma.id, orgGamma.slug, orgGamma.name, issuerGamma, "gamma-sa")
            controller.requestSwitchSpace(betaSpace)
            workerQueue.runNext() // switch(B) commits ownerB in service, posts to mainQueue
            assertEquals(issuerBeta, service.captureAcceptedOwner()?.session?.issuer)
            controller.requestSwitchSpace(gammaSpace) // Gamma has no stored grant -> fails!
            drainAll()
            val liveOwner = checkNotNull(service.captureAcceptedOwner())
            assertFalse("Service owner must not be retired", liveOwner.isRetired)
            assertEquals(issuerBeta, liveOwner.session.issuer)
            assertEquals("Controller reconciled to live ownerB after failed switch(C)", issuerBeta, (controller.phase as SessionPhase.SignedIn).session.issuer)
            assertNotNull("Inline re-auth still offered for Gamma", controller.pendingSpaceReauth)
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test fun globalRetirementSealsSurvivingKdv1LegacyItemAcrossIssuersEvenWhenActiveMeIsUnloaded() {
        val root = Files.createTempDirectory("kodera-kdv1-global-seal").toFile()
        val sessionDir = SessionStorage.sessionDirectory(root)
        val oidcKeys = HashMap<String, SoftwareKeys>()
        val vaultKeys = HashMap<String, SoftwareKeys>()
        val legacyKeys = SoftwareKeys()
        val store = EncryptedMultiIssuerOidcStore(
            oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
            issuerKeys = { h -> oidcKeys.getOrPut(h) { SoftwareKeys() } },
            knownSpacesFile = SessionStorage.knownSpacesFile(root),
            knownSpacesKeys = SoftwareKeys(),
        )
        val offlineClient = MatrixSessionExchangeClient(
            httpStub = MatrixHttpStub { _ -> throw java.io.IOException("offline") },
            clockMillis = { 0L },
            sleep = { _, _ -> },
            jitter = { 0.0 },
        )
        val intents = SignOutIntentStore(
            directory = SessionStorage.signOutDirectory(root),
            keys = SoftwareKeys(),
            client = offlineClient,
        )
        val legacyFile = SessionStorage.rustVaultFile(root)
        val vault = RustSessionVault(
            directory = SessionStorage.vaultV2Directory(root),
            issuerKeys = { n -> vaultKeys.getOrPut(n) { SoftwareKeys() } },
            legacyFile = legacyFile,
            legacyKeys = legacyKeys,
        )
        val deviceId = "01935800-0000-7000-8000-0000000000dd"
        SessionStorage.vaultDeviceIdFile(sessionDir).apply { parentFile?.mkdirs(); writeText(deviceId) }
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, TestBackend())
        val immediate = Executor { it.run() }
        var failMeOnBeta = false
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediate,
            onMainThread = { true },
            workers = immediate,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                if (activeIssuer == issuerBeta && failMeOnBeta) {
                    MeOutcome.Unavailable(io.kodera.android.client.MeFailure.ServiceUnavailable)
                } else {
                    MeOutcome.Member(
                        MemberProfile(
                            "66666666-6666-4666-8666-666666666666",
                            "m@kodera.test",
                            "M",
                            if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity),
                        )
                    )
                }
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            rustSessionVault = vault,
            sessionStateDir = sessionDir,
            signOutIntents = intents,
        )
        try {
            controller.onForeground()
            controller.start()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            // Switch to Beta with /me failing so activeMemberProfile is null AND active issuer != orgCommunity's issuer!
            failMeOnBeta = true
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            assertEquals(MemberState.CoreUnavailable, controller.member)

            // Seed a surviving KDV1 legacy rust-vault.bin belonging to orgCommunity on issuerCommunity!
            val legacyMarker = "tok-old"
            val legacySession = PersistedMatrixSession(
                url(ConnectionPolicy.HTTPS, "community.kodera.test"),
                "community.kodera.test",
                "@legacy-user:community.kodera.test",
                "KDR_OLD",
                legacyMarker,
                null,
            )
            legacyFile.parentFile?.mkdirs()
            legacyFile.writeBytes(
                Kdv1SessionVaultCodec.sealWithSecretKey(
                    orgCommunity.id,
                    deviceId,
                    legacyKeys.getOrCreate(),
                    plaintext = legacySession.encodeVaultBytes(),
                )
            )

            controller.signOut()
            assertEquals(SessionPhase.SignedOut, controller.phase)
            val sealedTokens = intents.pending(null).mapNotNull { it.accessToken }.toSet()
            assertTrue("Surviving KDV1 legacy session MUST be sealed before global wipe", legacyMarker in sealedTokens)
            assertEquals(
                "Sealed KDV1 intent carries Community's owning issuer",
                issuerCommunity,
                intents.pending(null).first { it.accessToken == legacyMarker }.issuer,
            )
            assertFalse("KDV1 file removed once sealed", legacyFile.exists())
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test fun leaveCallGuardTimeoutAndDisconnectExceptionNeverFailOpenOnSecondSwitch() {
        // Part A: Timeout while disconnect() is still hung MUST keep guard CLOSED on a 2nd switch until disconnect finishes!
        val disconnectEntered = CountDownLatch(1)
        val releaseDisconnect = CountDownLatch(1)
        val timeoutTriggered = CountDownLatch(1)
        val hungVoiceMedia = object : VoiceMediaEngine {
            val disconnectCount = AtomicInteger(0)
            override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks) =
                VoiceMediaConnectResult(handle = Any(), microphonePublished = publishMicrophone)
            override fun setMicrophoneEnabled(handle: Any, enabled: Boolean) = true
            override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
            override fun setCameraEnabled(handle: Any, enabled: Boolean, facing: VoiceCameraFacing) = true
            override fun disconnect(handle: Any) {
                disconnectEntered.countDown()
                releaseDisconnect.await(5, TimeUnit.SECONDS)
                disconnectCount.incrementAndGet()
            }
        }
        val grantProvider = VoiceCallGrantProvider { target ->
            RoomAccessOutcome.Granted(RoomGrant("wss://livekit.kodera.test", "lk-${target.channelId}", listenOnly = false))
        }
        newFixture(voiceMedia = hungVoiceMedia, voiceGrantProvider = grantProvider).use { f ->
            f.controller.voiceCallTeardownTimeoutMillis = 25L
            f.controller.start()
            f.controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            f.controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            val commSpace = f.controller.knownSpaces.first { it.organisationId == orgCommunity.id }
            val acmeSpace = f.controller.knownSpaces.first { it.organisationId == orgSharedAcme.id }
            val betaSpace = f.controller.knownSpaces.first { it.organisationId == orgBeta.id }
            f.controller.requestSwitchSpace(commSpace)
            f.controller.enterVoiceChannel(voiceChan, orgCommunity.id, microphoneDenied = false)
            waitUntil { f.controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED }

            f.controller.requestSwitchSpace(acmeSpace)
            f.controller.confirmLeaveCallAndSwitchSpace()
            assertTrue(disconnectEntered.await(5, TimeUnit.SECONDS))
            // Wait deterministically for the 25ms defensive timeout to set spaceReauthNotice.
            waitUntil { f.controller.spaceReauthNotice != null }
            timeoutTriggered.countDown()
            assertEquals("Timed-out switch must not activate Acme", orgCommunity.id, (f.controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)

            // 2nd switch AFTER timeout while disconnect() is STILL blocked MUST NOT fail open!
            f.controller.requestSwitchSpace(betaSpace)
            assertEquals("2nd switch after timeout must stay blocked until disconnect completes", orgCommunity.id, (f.controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)

            // Once real disconnect finishes, the awaited 2nd switch activates cleanly!
            releaseDisconnect.countDown()
            waitUntil { (f.controller.workspace as? WorkspaceViewState.Loaded)?.snapshot?.organisationId == orgBeta.id }
            assertEquals(1, hungVoiceMedia.disconnectCount.get())
        }

        // Part B: Exception thrown in mediaEngine.disconnect() MUST report false and keep guard CLOSED on 2nd switch!
        val throwingMedia = object : VoiceMediaEngine {
            override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks) =
                VoiceMediaConnectResult(handle = Any(), microphonePublished = publishMicrophone)
            override fun setMicrophoneEnabled(handle: Any, enabled: Boolean) = true
            override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
            override fun setCameraEnabled(handle: Any, enabled: Boolean, facing: VoiceCameraFacing) = true
            override fun disconnect(handle: Any) {
                throw IllegalStateException("hardware audio teardown failed")
            }
        }
        newFixture(voiceMedia = throwingMedia, voiceGrantProvider = grantProvider).use { f ->
            f.controller.start()
            f.controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            val acmeSpace = f.controller.knownSpaces.first { it.organisationId == orgSharedAcme.id }
            f.controller.enterVoiceChannel(voiceChan, orgCommunity.id, microphoneDenied = false)
            waitUntil { f.controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED }

            f.controller.requestSwitchSpace(acmeSpace)
            f.controller.confirmLeaveCallAndSwitchSpace()
            waitUntil { f.controller.spaceReauthNotice != null }
            assertEquals("Failed disconnect must not activate target", orgCommunity.id, (f.controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)

            // 2nd switch MUST stay blocked (never fail open after exception)!
            f.controller.requestSwitchSpace(acmeSpace)
            assertEquals("2nd switch after disconnect exception must fail closed", orgCommunity.id, (f.controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
        }
    }

    @Test fun transientKnownSpacesReadFailureOnStartupPreservesTombstonesAndDefersAutoSelection() {
        val root = Files.createTempDirectory("kodera-transient-dir-tombstone").toFile()
        val sessionDir = SessionStorage.sessionDirectory(root)
        val oidcKeys = HashMap<String, SoftwareKeys>()
        val knownBacking = SoftwareKeys()
        var failKnownKeystore = false
        val flakyKnownKeys = object : SessionKeys {
            override fun existing() = if (failKnownKeystore) throw java.security.GeneralSecurityException("keystore locked") else knownBacking.existing()
            override fun getOrCreate() = knownBacking.getOrCreate()
            override fun destroy() = knownBacking.destroy()
        }
        val store = EncryptedMultiIssuerOidcStore(
            oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
            issuerKeys = { h -> oidcKeys.getOrPut(h) { SoftwareKeys() } },
            knownSpacesFile = SessionStorage.knownSpacesFile(root),
            knownSpacesKeys = flakyKnownKeys,
        )
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val immediate = Executor { it.run() }

        fun makeController(svc: KoderaSignInService) = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = svc,
            main = immediate,
            onMainThread = { true },
            workers = immediate,
            fetchMember = {
                MeOutcome.Member(
                    MemberProfile(
                        "66666666-6666-4666-8666-666666666666",
                        "m@kodera.test",
                        "M",
                        listOf(orgCommunity, orgSharedAcme),
                    )
                )
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            sessionStateDir = sessionDir,
        )
        try {
            // Process 1: Sign in, then explicitly sign out of default orgCommunity so it is tombstoned on disk!
            val svc1 = KoderaSignInService(config, store, TestBackend())
            val c1 = makeController(svc1)
            c1.onForeground()
            c1.start()
            c1.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            c1.signOutWorkspace(orgCommunity.id, issuerCommunity)
            assertEquals(orgSharedAcme.id, (c1.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
            assertTrue("$issuerCommunity|${orgCommunity.id}" in store.loadKnownSpaces().signedOutSpaceKeys)
            c1.close()

            // Process 2A: Cold start while known-spaces.bin Keystore key is transiently unavailable!
            // Fail closed: MUST NOT silently resurrect tombstoned orgCommunity or overwrite known-spaces.bin!
            failKnownKeystore = true
            val svc2 = KoderaSignInService(config, store, TestBackend())
            val c2 = makeController(svc2)
            c2.onForeground()
            c2.start()
            assertEquals("Cold start fails closed on transient directory outage", SessionPhase.SignedOut, c2.phase)
            assertEquals(io.kodera.android.R.string.session_not_wiped, c2.notice)
            assertFalse("Tombstoned orgCommunity not loaded", (c2.workspace as? WorkspaceViewState.Loaded)?.snapshot?.organisationId == orgCommunity.id)

            // Keystore recovers -> retrying start() restores session, hydrates tombstones, and selects orgSharedAcme!
            failKnownKeystore = false
            c2.start()
            assertTrue(c2.phase is SessionPhase.SignedIn)
            assertEquals(orgSharedAcme.id, (c2.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
            assertFalse("Tombstoned orgCommunity never resurrected", c2.knownSpaces.any { it.organisationId == orgCommunity.id })
            assertTrue("Tombstone preserved on disk", "$issuerCommunity|${orgCommunity.id}" in store.loadKnownSpaces().signedOutSpaceKeys)
            c2.close()

            // Process 2B: Transient failure right after restoreAccepted() succeeds (during directory hydration) ->
            // defers automatic /me org selection & directory writes until retryWorkspace() hydrates tombstones!
            val failOnSecondReadStore = object : OidcSessionStore by store {
                var checkedReads = 0
                override fun loadKnownSpacesChecked(): io.kodera.android.client.KnownSpaceDirectoryLoad {
                    checkedReads++
                    // 1st call inside restoreLocked() succeeds so session enters; 2nd call inside restoreSession()
                    // and 3rd call inside initial loadMember() fail transiently; 4th call (retryWorkspace) succeeds!
                    if (checkedReads in 2..3) {
                        return io.kodera.android.client.KnownSpaceDirectoryLoad.TransientFailure(
                            io.kodera.android.client.TokenStoreException("keystore transiently locked", isTransient = true)
                        )
                    }
                    return store.loadKnownSpacesChecked()
                }
            }
            val svc3 = KoderaSignInService(config, failOnSecondReadStore, TestBackend())
            val c3 = makeController(svc3)
            c3.onForeground()
            c3.start()
            assertTrue("Directory persistence error surfaced", c3.directoryPersistenceError)
            assertTrue("Workspace deferred instead of resurrecting tombstoned org", c3.workspace is WorkspaceViewState.Unavailable)

            // Retry once transient failure clears -> tombstones hydrated and orgSharedAcme selected (NEVER orgCommunity)!
            c3.retryWorkspace()
            assertFalse(c3.directoryPersistenceError)
            assertEquals(orgSharedAcme.id, (c3.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
            assertFalse("Tombstoned orgCommunity never resurrected", c3.knownSpaces.any { it.organisationId == orgCommunity.id })
            assertTrue("Tombstone preserved on disk", "$issuerCommunity|${orgCommunity.id}" in store.loadKnownSpaces().signedOutSpaceKeys)
            c3.close()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun refusedRefreshFallbackSkipsCorruptSiblingToHealthyThirdAndMalformedExplicitIssuerIsRejected() {
        val issuerGamma = "$issuerOrigin/realms/gamma-sa"
        val orgGamma = MemberOrganisation("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", "gamma-org", "Gamma Org", "gamma-sa", "member", "active")
        val root = Files.createTempDirectory("kodera-three-issuer-fallback").toFile()
        val sessionDir = SessionStorage.sessionDirectory(root)
        val oidcKeys = HashMap<String, SoftwareKeys>()
        val store = EncryptedMultiIssuerOidcStore(
            oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
            issuerKeys = { h -> oidcKeys.getOrPut(h) { SoftwareKeys() } },
            knownSpacesFile = SessionStorage.knownSpacesFile(root),
            knownSpacesKeys = SoftwareKeys(),
        )
        var refuseCommunityRefresh = false
        val backend = object : AuthorizationBackend {
            override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) =
                StoredGrant(issuer.issuer, "grant-${issuer.realm}", subject = "sub-${issuer.realm}")
            override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean): FreshToken {
                if (refuseCommunityRefresh && grant.issuer == issuerCommunity) {
                    throw io.kodera.android.client.BackendException(io.kodera.android.client.BackendFailure.REFUSED)
                }
                return FreshToken("tok-${grant.state}", grant)
            }
            override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
            override fun authenticatedSubject(grant: StoredGrant): String = "sub-${grant.state}"
        }
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, backend)
        val immediate = Executor { it.run() }
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediate,
            onMainThread = { true },
            workers = immediate,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                val orgs = when (activeIssuer) {
                    issuerBeta -> listOf(orgBeta)
                    issuerGamma -> listOf(orgGamma)
                    else -> listOf(orgCommunity)
                }
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            sessionStateDir = sessionDir,
        )
        try {
            controller.onForeground()
            controller.start()
            // Sign into all 3 issuers: Community, Beta (sorted 1st after Community), Gamma (sorted 2nd).
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            controller.signInAdditionalSpace(issuerGamma, orgGamma.id, orgGamma.slug)
            val commSpace = controller.knownSpaces.first { it.organisationId == orgCommunity.id }
            controller.requestSwitchSpace(commSpace)
            assertEquals(issuerCommunity, (controller.phase as SessionPhase.SignedIn).session.issuer)

            // P2-03: Malformed explicit issuer in signOutWorkspace MUST be rejected — NEVER fall back to active Community!
            controller.signOutWorkspace(orgCommunity.id, "not-a-valid-issuer")
            assertEquals(issuerCommunity, (controller.phase as SessionPhase.SignedIn).session.issuer)
            assertTrue("Active Community grant untouched on malformed explicit issuer", store.hasStoredGrant(issuerCommunity))

            // P2-02: Corrupt Beta's .bin file so Beta fails to open, then refuse Community's refresh ->
            // fallback MUST skip corrupt Beta and activate healthy 3rd issuer Gamma!
            val betaHash = io.kodera.android.client.OidcIssuerKey.sha256Hex(issuerBeta)
            File(SessionStorage.oidcIssuersDirectory(root), "$betaHash.bin").writeBytes(ByteArray(40) { 0x42 })
            refuseCommunityRefresh = true
            try {
                checkNotNull(service.captureAcceptedOwner()).refresh()
            } catch (_: io.kodera.android.client.AccessTokenException) { }

            assertEquals(
                "Refused refresh skips corrupt Beta and activates healthy 3rd issuer Gamma",
                issuerGamma,
                (controller.phase as SessionPhase.SignedIn).session.issuer,
            )
            assertEquals(orgGamma.id, (controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
            assertTrue("Corrupt Beta marked needsReauth", controller.knownSpaces.first { it.issuer == issuerBeta }.needsReauth)
            assertTrue("Refused Community marked needsReauth", controller.knownSpaces.first { it.issuer == issuerCommunity }.needsReauth)
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test fun failedDedicatedSignOutReconcilesAwayFromRetiredOwnerAndTracksInactiveSignOut() {
        val delegate = InMemoryOidcSessionStore()
        var failBetaWipe = false
        val store = object : OidcSessionStore by delegate {
            override fun wipe(issuer: String) {
                if (failBetaWipe && issuer == issuerBeta) {
                    throw io.kodera.android.client.TokenStoreException("transient beta wipe error", isTransient = true)
                }
                delegate.wipe(issuer)
            }
        }
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, TestBackend())
        val root = Files.createTempDirectory("kodera-failed-ded-signout").toFile()
        val sessionDir = SessionStorage.sessionDirectory(root)
        val vaultKeys = HashMap<String, SoftwareKeys>()
        val vault = RustSessionVault(
            directory = SessionStorage.vaultV2Directory(root),
            issuerKeys = { h -> vaultKeys.getOrPut(h) { SoftwareKeys() } },
            legacyFile = SessionStorage.rustVaultFile(root),
            legacyKeys = SoftwareKeys(),
            sync = {},
        )
        val offlineClient = MatrixSessionExchangeClient(
            httpStub = MatrixHttpStub { _ -> throw java.io.IOException("offline") },
            clockMillis = { 0L },
            sleep = { _, _ -> },
            jitter = { 0.0 },
        )
        val intents = SignOutIntentStore(
            directory = SessionStorage.signOutDirectory(root),
            keys = SoftwareKeys(),
            client = offlineClient,
        )
        val immediate = Executor { it.run() }
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediate,
            onMainThread = { true },
            workers = immediate,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity)
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            rustSessionVault = vault,
            sessionStateDir = sessionDir,
            signOutIntents = intents,
        )
        try {
            controller.onForeground()
            controller.start()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            assertEquals(issuerBeta, (controller.phase as SessionPhase.SignedIn).session.issuer)

            // Inject transient wipe failure on Beta during dedicated signOutWorkspace:
            // service.signOutIssuer(issuerBeta) retires Beta's owner even though disk delete returns false.
            // Controller MUST reconcile away from retired Beta to healthy Community while keeping BOTH
            // signOutFinishing banner AND workspaceSignOutNotice visible in the signed-in sibling shell!
            failBetaWipe = true
            controller.signOutWorkspace(orgBeta.id, issuerBeta)
            assertEquals(
                "Controller reconciled away from retired Beta to healthy sibling Community",
                issuerCommunity,
                (controller.phase as SessionPhase.SignedIn).session.issuer,
            )
            assertTrue("Signed-in sibling shell shows signOutFinishing Retry banner", controller.signOutFinishing)
            assertEquals(
                "Signed-in sibling shell keeps workspaceSignOutNotice visible after entering sibling",
                io.kodera.android.R.string.session_not_wiped,
                controller.workspaceSignOutNotice,
            )
            assertEquals(
                "Failed deletion notice remains visible after sibling fallback",
                io.kodera.android.R.string.session_not_wiped,
                controller.notice,
            )

            // R5-05: Once storage recovers, tapping Retry (retrySignOuts) from the signed-in sibling shell
            // MUST re-invoke signOutIssuer(issuerBeta), wipe Beta's grant, and clear the warning!
            failBetaWipe = false
            controller.retrySignOuts()
            assertFalse("Beta grant wiped after Retry", delegate.hasStoredGrant(issuerBeta))
            assertTrue("Active sibling Community grant intact after Retry", delegate.hasStoredGrant(issuerCommunity))
            assertFalse("signOutFinishing cleared after Retry succeeds", controller.signOutFinishing)
            assertNull("workspaceSignOutNotice cleared after Retry succeeds", controller.workspaceSignOutNotice)
            assertNull("notice cleared after Retry succeeds", controller.notice)

            // Also verify inactive space sign-out tracks pendingSpaceTransitionCallbacks cleanly without desyncing active Community.
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            controller.requestSwitchSpace(controller.knownSpaces.first { it.organisationId == orgCommunity.id })
            assertEquals(issuerCommunity, (controller.phase as SessionPhase.SignedIn).session.issuer)
            controller.signOutWorkspace(orgBeta.id, issuerBeta)
            assertEquals(issuerCommunity, (controller.phase as SessionPhase.SignedIn).session.issuer)
            assertFalse("Inactive Beta grant wiped", delegate.hasStoredGrant(issuerBeta))
            assertTrue("Active Community grant intact", delegate.hasStoredGrant(issuerCommunity))
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test fun coldRecoveryGlobalMarkerPreservesDuplicateOrgOwnersAndRefusesUnmatchedKdv1() {
        val root = Files.createTempDirectory("kodera-kdv1-cold-recovery").toFile()
        val sessionDir = SessionStorage.sessionDirectory(root)
        val markerFile = SessionStorage.unwipedMarkerFile(sessionDir)
        val deviceId = "77777777-7777-4777-8777-777777777777"
        val sharedOrgId = "99999999-9999-4999-8999-999999999999"
        val sharedOrgComm = MemberOrganisation(sharedOrgId, "shared-comm", "Shared Comm", "community", "member", "active")
        val sharedOrgBeta = MemberOrganisation(sharedOrgId, "shared-beta", "Shared Beta", "beta-sa", "member", "active")
        val legacyKey = SoftwareKeys()
        val issuerKeys = HashMap<String, SoftwareKeys>()
        val intentKey = SoftwareKeys()
        val oidcKeys = HashMap<String, SoftwareKeys>()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val immediate = Executor { it.run() }

        try {
            sessionDir.mkdirs()
            SessionStorage.vaultDeviceIdFile(sessionDir).writeText(deviceId)
            val sealedIssuers = mutableListOf<String>()
            val offlineClient = MatrixSessionExchangeClient(
                httpStub = MatrixHttpStub { _ -> throw java.io.IOException("offline") },
                clockMillis = { 0L },
                sleep = { _, _ -> },
                jitter = { 0.0 },
            )
            val intents = SignOutIntentStore(
                directory = SessionStorage.signOutDirectory(root),
                keys = intentKey,
                client = offlineClient,
            )
            val legacyFile = SessionStorage.rustVaultFile(root)
            fun makeVault(recordSealed: Boolean): RustSessionVault = RustSessionVault(
                directory = SessionStorage.vaultV2Directory(root),
                issuerKeys = { name -> issuerKeys.getOrPut(name) { SoftwareKeys() } },
                legacyFile = legacyFile,
                legacyKeys = legacyKey,
                sync = {},
                sealBeforeWipe = { entryIssuer, _, records ->
                    if (recordSealed && records.isNotEmpty()) {
                        sealedIssuers += entryIssuer
                    }
                    for ((account, record) in records) {
                        val sub = account.userId.removePrefix("@").removeSuffix(":${account.serverName}")
                        intents.seal(
                            SignOutIntent(
                                entryIssuer,
                                sub,
                                record.homeserverOrigin,
                                account.serverName,
                                null,
                                null,
                                record.accessToken,
                            )
                        )
                    }
                },
            )
            fun makeStore() = EncryptedMultiIssuerOidcStore(
                oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
                issuerKeys = { h -> oidcKeys.getOrPut(h) { SoftwareKeys() } },
                knownSpacesFile = SessionStorage.knownSpacesFile(root),
                knownSpacesKeys = SoftwareKeys(),
            )

            // Part A: Duplicate orgId owned by BOTH issuerCommunity and issuerBeta.
            // Simulate a crash immediately after signOut() persists the durable global "1" marker
            // (before the background wipe worker executes) so legacy KDV1 + marker survive to cold boot!
            var dropWorkerTasks = false
            val crashableWorkers = Executor { task -> if (!dropWorkerTasks) task.run() }
            val store1 = makeStore()
            val service1 = KoderaSignInService(config, store1, TestBackend())
            val vault1 = makeVault(recordSealed = false)
            val c1 = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = service1,
                main = immediate,
                onMainThread = { true },
                workers = crashableWorkers,
                fetchMember = {
                    val activeIssuer = service1.captureAcceptedOwner()?.session?.issuer
                    val orgs = if (activeIssuer == issuerBeta) listOf(sharedOrgBeta) else listOf(sharedOrgComm)
                    MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
                },
                requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
                rustSessionVault = vault1,
                sessionStateDir = sessionDir,
                signOutIntents = intents,
            )
            c1.onForeground()
            c1.start()
            c1.signIn(issuerCommunity, sharedOrgId, sharedOrgComm.slug)
            c1.signInAdditionalSpace(issuerBeta, sharedOrgId, sharedOrgBeta.slug)

            // Seed a legacy KDV1 item bound to sharedOrgId.
            val kdv1Session = PersistedMatrixSession(
                homeserverOrigin = url(ConnectionPolicy.HTTPS, "shared-comm.kodera.test"),
                serverName = "shared-comm.kodera.test",
                userId = "@a:shared-comm.kodera.test",
                deviceId = "OLD1",
                accessToken = "tok-dup",
                refreshToken = null,
            )
            legacyFile.parentFile?.mkdirs()
            legacyFile.writeBytes(
                Kdv1SessionVaultCodec.sealWithSecretKey(
                    sharedOrgId,
                    deviceId,
                    legacyKey.getOrCreate(),
                    plaintext = kdv1Session.encodeVaultBytes(),
                )
            )

            dropWorkerTasks = true
            c1.signOut()
            assertTrue("Global marker persists on crash mid-wipe", markerFile.isFile)
            val lines = markerFile.readLines()
            assertEquals("1", lines.first())
            assertTrue("Community owner persisted for duplicate orgId", "$sharedOrgId\t$issuerCommunity" in lines)
            assertTrue("Beta owner persisted for duplicate orgId", "$sharedOrgId\t$issuerBeta" in lines)
            c1.close()

            // Cold recovery MUST seal KDV1 under BOTH persisted owning issuers before wiping!
            val service2 = KoderaSignInService(config, makeStore(), TestBackend())
            val c2 = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = service2,
                main = immediate,
                onMainThread = { true },
                workers = immediate,
                fetchMember = { MeOutcome.SignedOut },
                requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
                rustSessionVault = makeVault(recordSealed = true),
                sessionStateDir = sessionDir,
                signOutIntents = intents,
            )
            c2.start()
            assertEquals(SessionPhase.SignedOut, c2.phase)
            assertFalse("Global marker cleared after cold recovery", markerFile.exists())
            assertFalse("KDV1 file wiped after sealing both owners", legacyFile.exists())
            assertTrue("Cold recovery sealed KDV1 under issuerCommunity", issuerCommunity in sealedIssuers)
            assertTrue("Cold recovery sealed KDV1 under issuerBeta", issuerBeta in sealedIssuers)
            c2.close()

            // Part B: Unmatched readable KDV1 item on cold recovery MUST fail closed without destroying rust-vault.bin!
            SessionStorage.vaultDeviceIdFile(sessionDir).writeText(deviceId)
            val unmatchedOrgId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
            val unmatchedKey = SoftwareKeys()
            legacyFile.writeBytes(
                Kdv1SessionVaultCodec.sealWithSecretKey(
                    unmatchedOrgId,
                    deviceId,
                    unmatchedKey.getOrCreate(),
                    plaintext = kdv1Session.encodeVaultBytes(),
                )
            )
            // Global marker does NOT list unmatchedOrgId!
            markerFile.writeText("1\n$sharedOrgId\t$issuerCommunity\n")
            val unmatchedVault = RustSessionVault(
                directory = SessionStorage.vaultV2Directory(root),
                issuerKeys = { SoftwareKeys() },
                legacyFile = legacyFile,
                legacyKeys = unmatchedKey,
                sync = {},
                sealBeforeWipe = { _, _, _ -> },
            )
            val service3 = KoderaSignInService(config, makeStore(), TestBackend())
            val c3 = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = service3,
                main = immediate,
                onMainThread = { true },
                workers = immediate,
                fetchMember = { MeOutcome.SignedOut },
                requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
                rustSessionVault = unmatchedVault,
                sessionStateDir = sessionDir,
                signOutIntents = intents,
            )
            c3.start()
            assertTrue("Unmatched readable KDV1 MUST survive cold recovery fail-closed", legacyFile.isFile)
            assertTrue("Global marker stays present when unmatched KDV1 refused destruction", markerFile.isFile)
            assertEquals(io.kodera.android.R.string.session_not_wiped, c3.notice)
            c3.close()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun explicitLeaveAndPipLeaveShareTeardownBarrierBeforeImmediateSpaceSwitch() {
        val store = InMemoryOidcSessionStore()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, TestBackend())
        val immediate = Executor { it.run() }

        val disconnectEntered = java.util.concurrent.CountDownLatch(1)
        val allowDisconnectFinish = java.util.concurrent.CountDownLatch(1)
        val disconnectCount = java.util.concurrent.atomic.AtomicInteger(0)
        val mediaEngine = object : VoiceMediaEngine {
            override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks): VoiceMediaConnectResult =
                VoiceMediaConnectResult(handle = Any(), microphonePublished = true)
            override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
            override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
            override fun disconnect(handle: Any) {
                disconnectEntered.countDown()
                allowDisconnectFinish.await(5, java.util.concurrent.TimeUnit.SECONDS)
                disconnectCount.incrementAndGet()
            }
        }
        val grant = RoomGrant("wss://livekit.kodera.test", "lk-tok", listenOnly = false)
        val mainTasks = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        val mainArrived = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>(null)
        val mainExec = Executor {
            mainTasks.add(it)
            mainArrived.get()?.countDown()
        }
        fun drainMain() {
            while (true) {
                val next = mainTasks.poll() ?: break
                next.run()
            }
        }
        fun awaitMainCondition(description: String, condition: () -> Boolean) {
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                val latch = java.util.concurrent.CountDownLatch(1)
                mainArrived.set(latch)
                drainMain()
                if (condition()) {
                    mainArrived.set(null)
                    return
                }
                val remaining = (deadline - System.nanoTime()).coerceAtLeast(1L)
                latch.await(remaining, java.util.concurrent.TimeUnit.NANOSECONDS)
            }
            mainArrived.set(null)
            org.junit.Assert.fail("Timed out waiting for $description")
        }
        val testMainThread = Thread.currentThread()
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = mainExec,
            onMainThread = { Thread.currentThread() === testMainThread },
            workers = immediate,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity)
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            voiceMediaEngine = mediaEngine,
            voiceGrantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
        )
        try {
            controller.onForeground()
            controller.start()
            drainMain()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            drainMain()
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            drainMain()
            val commSpace = controller.knownSpaces.first { it.organisationId == orgCommunity.id }
            val betaSpace = controller.knownSpaces.first { it.organisationId == orgBeta.id }
            controller.requestSwitchSpace(commSpace)
            drainMain()

            // Join voice call on Community and let it connect.
            controller.enterVoiceChannel(
                channel = voiceChan,
                organisationId = orgCommunity.id,
                microphoneDenied = false,
            )
            awaitMainCondition("voice call connected") {
                controller.voiceCallSnapshot.isActive && controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED
            }

            // Tap EXPLICIT leaveVoiceChannel() -> immediately requestSwitchSpace(betaSpace)!
            controller.leaveVoiceChannel()
            assertTrue("Async disconnect started", disconnectEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            controller.requestSwitchSpace(betaSpace)
            drainMain()

            // Beta MUST NOT activate while explicit leave's async media teardown is still running!
            assertEquals(
                "Target space waits for explicit leave media teardown barrier",
                issuerCommunity,
                (controller.phase as SessionPhase.SignedIn).session.issuer,
            )
            assertEquals(0, disconnectCount.get())

            // Release media teardown -> barrier completes and Beta activates!
            allowDisconnectFinish.countDown()
            awaitMainCondition("Beta activation after explicit leave teardown") {
                (controller.phase as? SessionPhase.SignedIn)?.session?.issuer == issuerBeta
            }
            assertEquals(1, disconnectCount.get())

            // Part B: Real PiP leave (`leaveVoiceChannelForCall(callId)`) MUST also share the teardown barrier!
            val pipDisconnectEntered = java.util.concurrent.CountDownLatch(1)
            val allowPipDisconnect = java.util.concurrent.CountDownLatch(1)
            val pipBridge = object : io.kodera.android.client.VoiceSystemCallBridge {
                @Volatile var activeCallId: String? = null
                override fun startOutgoingVoiceRoomCall(
                    callId: String,
                    channelName: String,
                    onHeld: () -> Unit,
                    onUnhold: () -> Unit,
                    onMuteFromSystem: (Boolean) -> Unit,
                    onRouteChanged: (io.kodera.android.client.VoiceAudioRoute, Set<io.kodera.android.client.VoiceAudioRoute>) -> Unit,
                    onEndedFromSystem: () -> Unit,
                    onFailedFromSystem: () -> Unit,
                ) { activeCallId = callId }
                override fun markVoiceRoomCallActive(callId: String) = Unit
                override fun setVoiceRoomAudioRoute(callId: String, route: io.kodera.android.client.VoiceAudioRoute) = Unit
                override fun endVoiceRoomCall(callId: String) = Unit
            }
            val pipMediaEngine = object : VoiceMediaEngine {
                val disconnects = java.util.concurrent.atomic.AtomicInteger(0)
                override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks) =
                    VoiceMediaConnectResult(handle = Any(), microphonePublished = true)
                override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
                override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
                override fun disconnect(handle: Any) {
                    pipDisconnectEntered.countDown()
                    allowPipDisconnect.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    disconnects.incrementAndGet()
                }
            }
            val pipStore = InMemoryOidcSessionStore()
            val pipService = KoderaSignInService(config, pipStore, TestBackend())
            val pipController = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = pipService,
                main = mainExec,
                onMainThread = { Thread.currentThread() === testMainThread },
                workers = immediate,
                fetchMember = {
                    val activeIssuer = pipService.captureAcceptedOwner()?.session?.issuer
                    val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity)
                    MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
                },
                requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
                voiceMediaEngine = pipMediaEngine,
                voiceSystemCallBridge = pipBridge,
                voiceGrantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
            )
            try {
                pipController.onForeground()
                pipController.start()
                drainMain()
                pipController.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
                drainMain()
                pipController.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
                drainMain()
                val pComm = pipController.knownSpaces.first { it.organisationId == orgCommunity.id }
                val pBeta = pipController.knownSpaces.first { it.organisationId == orgBeta.id }
                pipController.requestSwitchSpace(pComm)
                drainMain()
                pipController.enterVoiceChannel(voiceChan, orgCommunity.id, microphoneDenied = false)
                awaitMainCondition("PiP voice call connected") {
                    pipController.voiceCallSnapshot.isActive && pipController.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED
                }
                val liveCallId = checkNotNull(pipBridge.activeCallId)
                pipController.leaveVoiceChannelForCall(liveCallId)
                assertTrue("PiP async disconnect started", pipDisconnectEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                pipController.requestSwitchSpace(pBeta)
                drainMain()
                assertEquals(
                    "Target space waits for PiP leave media teardown barrier",
                    issuerCommunity,
                    (pipController.phase as SessionPhase.SignedIn).session.issuer,
                )
                assertEquals(0, pipMediaEngine.disconnects.get())
                allowPipDisconnect.countDown()
                awaitMainCondition("Beta activation after PiP leave teardown") {
                    (pipController.phase as? SessionPhase.SignedIn)?.session?.issuer == issuerBeta
                }
                assertEquals(1, pipMediaEngine.disconnects.get())
            } finally {
                allowPipDisconnect.countDown()
                pipController.close()
            }
        } finally {
            allowDisconnectFinish.countDown()
            controller.close()
        }
    }

    @Test fun duplicateOrgIdAcrossIssuersColdRecoveryNeverResurrectsTombstonedOrg() {
        val sharedOrgId = "99999999-9999-4999-8999-999999999999"
        val commDupOrg = MemberOrganisation(sharedOrgId, "comm-dup", "Comm Dup", "community", "member", "active")
        val betaDupOrg = MemberOrganisation(sharedOrgId, "beta-dup", "Beta Dup", "beta-sa", "member", "active")
        val root = Files.createTempDirectory("kodera-dup-org-tombstone").toFile()
        val sessionDir = SessionStorage.sessionDirectory(root)
        val oidcKeys = HashMap<String, SoftwareKeys>()
        val store = EncryptedMultiIssuerOidcStore(
            oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
            issuerKeys = { h -> oidcKeys.getOrPut(h) { SoftwareKeys() } },
            knownSpacesFile = SessionStorage.knownSpacesFile(root),
            knownSpacesKeys = SoftwareKeys(),
        )
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val immediate = Executor { it.run() }

        try {
            // Session 1: Sign into Community (commDupOrg + orgSharedAcme), sign out of commDupOrg -> tombstoned on Community.
            // Then sign into Beta (betaDupOrg with the SAME orgId!) so Beta sets activeOrganisationId = sharedOrgId.
            val s1 = KoderaSignInService(config, store, TestBackend())
            val c1 = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = s1,
                main = immediate,
                onMainThread = { true },
                workers = immediate,
                fetchMember = {
                    val activeIssuer = s1.captureAcceptedOwner()?.session?.issuer
                    val orgs = if (activeIssuer == issuerBeta) listOf(betaDupOrg) else listOf(commDupOrg, orgSharedAcme)
                    MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
                },
                requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
                sessionStateDir = sessionDir,
            )
            c1.onForeground()
            c1.start()
            c1.signIn(issuerCommunity, sharedOrgId, commDupOrg.slug)
            c1.signOutWorkspace(sharedOrgId, issuerCommunity)
            assertTrue("$issuerCommunity|$sharedOrgId" in store.loadKnownSpaces().signedOutSpaceKeys)
            c1.signInAdditionalSpace(issuerBeta, sharedOrgId, betaDupOrg.slug)
            assertEquals(sharedOrgId, store.loadKnownSpaces().activeOrganisationId)
            c1.close()

            // Simulate switching activeIssuer back to Community at store layer (or cold restore picking Community
            // even with a stale activeOrganisationId pointing to sharedOrgId!):
            store.setActiveIssuer(issuerCommunity)
            assertNull("setActiveIssuer across issuers clears stale activeOrganisationId", store.loadKnownSpaces().activeOrganisationId)
            // Even if disk somehow carried a stale activeOrganisationId == sharedOrgId for Community,
            // cold restore MUST reject tombstoned automatic preference and land on orgSharedAcme!
            store.saveKnownSpaces(
                store.loadKnownSpaces().copy(
                    activeIssuer = issuerCommunity,
                    activeOrganisationId = sharedOrgId,
                )
            )
            val s2 = KoderaSignInService(config, store, TestBackend())
            val c2 = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = s2,
                main = immediate,
                onMainThread = { true },
                workers = immediate,
                fetchMember = {
                    MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", listOf(commDupOrg, orgSharedAcme)))
                },
                requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
                sessionStateDir = sessionDir,
            )
            c2.onForeground()
            c2.start()
            assertEquals(
                "Cold recovery MUST NOT resurrect tombstoned duplicate orgId on Community",
                orgSharedAcme.id,
                (c2.workspace as WorkspaceViewState.Loaded).snapshot.organisationId,
            )
            assertFalse("Tombstoned commDupOrg stays excluded from knownSpaces", c2.knownSpaces.any { it.issuer == issuerCommunity && it.organisationId == sharedOrgId })
            c2.close()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun interactiveSignInAfterTransientColdRestoreFailureHydratesTombstonesBeforeMeSelection() {
        val root = Files.createTempDirectory("kodera-interactive-hydrate").toFile()
        val sessionDir = SessionStorage.sessionDirectory(root)
        val oidcKeys = HashMap<String, SoftwareKeys>()
        val knownBacking = SoftwareKeys()
        var failKnownRead = false
        val flakyKnownKeys = object : SessionKeys {
            override fun existing() = if (failKnownRead) throw java.security.GeneralSecurityException("keystore locked") else knownBacking.existing()
            override fun getOrCreate() = knownBacking.getOrCreate()
            override fun destroy() = knownBacking.destroy()
        }
        val store = EncryptedMultiIssuerOidcStore(
            oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
            issuerKeys = { h -> oidcKeys.getOrPut(h) { SoftwareKeys() } },
            knownSpacesFile = SessionStorage.knownSpacesFile(root),
            knownSpacesKeys = flakyKnownKeys,
        )
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val immediate = Executor { it.run() }

        try {
            // Session 1: Sign into shared realm with orgCommunity + orgSharedAcme, then sign out of orgCommunity (tombstone!).
            val s1 = KoderaSignInService(config, store, TestBackend())
            val c1 = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = s1,
                main = immediate,
                onMainThread = { true },
                workers = immediate,
                fetchMember = {
                    MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", listOf(orgCommunity, orgSharedAcme)))
                },
                requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
                sessionStateDir = sessionDir,
            )
            c1.onForeground()
            c1.start()
            c1.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            c1.signOutWorkspace(orgCommunity.id, issuerCommunity)
            assertTrue("$issuerCommunity|${orgCommunity.id}" in store.loadKnownSpaces().signedOutSpaceKeys)
            c1.close()

            // Session 2: Cold restore hits transient known-spaces.bin read failure -> lands in SignedOut.
            failKnownRead = true
            val s2 = KoderaSignInService(config, store, TestBackend())
            val c2 = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = s2,
                main = immediate,
                onMainThread = { true },
                workers = immediate,
                fetchMember = {
                    MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", listOf(orgCommunity, orgSharedAcme)))
                },
                requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
                sessionStateDir = sessionDir,
            )
            c2.onForeground()
            c2.start()
            assertEquals(SessionPhase.SignedOut, c2.phase)

            // Storage recovers, user taps interactive signIn(issuerCommunity) without specifying an org:
            // controller MUST hydrate persisted tombstones BEFORE automatic /me org selection!
            failKnownRead = false
            c2.signIn(issuerCommunity)
            assertEquals(
                "Interactive sign-in hydrated persisted tombstones and selected orgSharedAcme (never orgCommunity)",
                orgSharedAcme.id,
                (c2.workspace as WorkspaceViewState.Loaded).snapshot.organisationId,
            )
            assertFalse("Tombstoned orgCommunity was NOT resurrected", c2.knownSpaces.any { it.organisationId == orgCommunity.id })
            assertTrue("Tombstone preserved on disk", "$issuerCommunity|${orgCommunity.id}" in store.loadKnownSpaces().signedOutSpaceKeys)
            c2.close()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun dedicatedWorkspaceSignOutSkipsCorruptSiblingToHealthyThirdIssuer() {
        val issuerGamma = "$issuerOrigin/realms/gamma-sa"
        val orgGamma = MemberOrganisation("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", "gamma-org", "Gamma Org", "gamma-sa", "member", "active")
        val root = Files.createTempDirectory("kodera-ded-signout-3issuer").toFile()
        val sessionDir = SessionStorage.sessionDirectory(root)
        val oidcKeys = HashMap<String, SoftwareKeys>()
        val store = EncryptedMultiIssuerOidcStore(
            oidcIssuersDirectory = SessionStorage.oidcIssuersDirectory(root),
            issuerKeys = { h -> oidcKeys.getOrPut(h) { SoftwareKeys() } },
            knownSpacesFile = SessionStorage.knownSpacesFile(root),
            knownSpacesKeys = SoftwareKeys(),
        )
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, TestBackend())
        val immediate = Executor { it.run() }
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediate,
            onMainThread = { true },
            workers = immediate,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                val orgs = when (activeIssuer) {
                    issuerBeta -> listOf(orgBeta)
                    issuerGamma -> listOf(orgGamma)
                    else -> listOf(orgCommunity)
                }
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            sessionStateDir = sessionDir,
        )
        try {
            controller.onForeground()
            controller.start()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            controller.signInAdditionalSpace(issuerGamma, orgGamma.id, orgGamma.slug)
            controller.requestSwitchSpace(controller.knownSpaces.first { it.organisationId == orgCommunity.id })
            assertEquals(issuerCommunity, (controller.phase as SessionPhase.SignedIn).session.issuer)

            // Corrupt Beta's .bin file so Beta fails to open, then sign out of Community ->
            // dedicated signOutWorkspace fallback MUST skip corrupt Beta and activate healthy Gamma!
            val betaHash = io.kodera.android.client.OidcIssuerKey.sha256Hex(issuerBeta)
            File(SessionStorage.oidcIssuersDirectory(root), "$betaHash.bin").writeBytes(ByteArray(40) { 0x42 })
            controller.signOutWorkspace(orgCommunity.id, issuerCommunity)

            assertEquals(
                "Dedicated signOutWorkspace skips corrupt Beta and activates healthy 3rd issuer Gamma",
                issuerGamma,
                (controller.phase as SessionPhase.SignedIn).session.issuer,
            )
            assertEquals(orgGamma.id, (controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
            assertTrue("Corrupt Beta marked needsReauth", controller.knownSpaces.first { it.issuer == issuerBeta }.needsReauth)
            assertFalse("Signed-out Community grant wiped", store.hasStoredGrant(issuerCommunity))
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test fun reauthenticateBeforeCleanupRetryNeverDeletesFreshSessionAndVaultCleanupIsTrackedIndependently() {
        val delegate = InMemoryOidcSessionStore()
        var failBetaOidcWipe = false
        val store = object : OidcSessionStore by delegate {
            override fun wipe(issuer: String) {
                if (failBetaOidcWipe && issuer == issuerBeta) {
                    throw io.kodera.android.client.TokenStoreException("transient oidc wipe failure", isTransient = true)
                }
                delegate.wipe(issuer)
            }
        }
        val root = Files.createTempDirectory("kodera-reauth-vault-retry").toFile()
        val sessionDir = SessionStorage.sessionDirectory(root)
        val betaVaultName = RustSessionVault.accountName(issuerBeta)
        val vaultKeys = HashMap<String, SoftwareKeys>()
        var failBetaVaultDestroy = false
        val flakyBetaVaultKey = object : SessionKeys {
            private val backing = SoftwareKeys()
            override fun existing() = backing.existing()
            override fun getOrCreate() = backing.getOrCreate()
            override fun destroy() {
                if (failBetaVaultDestroy) throw java.security.GeneralSecurityException("vault keystore locked")
                backing.destroy()
            }
        }
        val vault = RustSessionVault(
            directory = SessionStorage.vaultV2Directory(root),
            issuerKeys = { name -> if (name == betaVaultName) flakyBetaVaultKey else vaultKeys.getOrPut(name) { SoftwareKeys() } },
            legacyFile = SessionStorage.rustVaultFile(root),
            legacyKeys = SoftwareKeys(),
            sync = {},
        )
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, TestBackend())
        val immediate = Executor { it.run() }
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediate,
            onMainThread = { true },
            workers = immediate,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity)
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            rustSessionVault = vault,
            sessionStateDir = sessionDir,
        )
        try {
            controller.onForeground()
            controller.start()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)

            // Seed a Beta vault entry so Beta vault retirement actually exercises key destruction!
            val bBeta = SessionVaultBinding(issuerBeta, VaultAccount("beta-corp.kodera.test", "@a:beta-corp.kodera.test"), orgBeta.id, "dev-1")
            val sBeta = PersistedMatrixSession(url(ConnectionPolicy.HTTPS, "beta-corp.kodera.test"), "beta-corp.kodera.test", "@a:beta-corp.kodera.test", "KDR2", "tok-b", null)
            assertTrue(vault.sealIfActive(sBeta.encodeVaultBytes(), bBeta) { true })

            // Part A (R6-03): Fail BOTH Beta OIDC wipe AND Beta vault destroy during dedicated sign-out.
            failBetaOidcWipe = true
            failBetaVaultDestroy = true
            controller.signOutWorkspace(orgBeta.id, issuerBeta)
            assertEquals(issuerCommunity, (controller.phase as SessionPhase.SignedIn).session.issuer)
            assertTrue(controller.signOutFinishing)
            assertEquals(io.kodera.android.R.string.session_not_wiped, controller.workspaceSignOutNotice)

            // OIDC storage recovers while vault destroy STILL fails -> retrySignOuts() wipes OIDC
            // but MUST keep warning + signOutFinishing visible because vault cleanup is still pending!
            failBetaOidcWipe = false
            controller.retrySignOuts()
            assertFalse("Beta OIDC grant wiped on first retry", delegate.hasStoredGrant(issuerBeta))
            assertTrue("signOutFinishing stays true while vault cleanup still pending", controller.signOutFinishing)
            assertEquals(io.kodera.android.R.string.session_not_wiped, controller.workspaceSignOutNotice)

            // Vault keystore recovers -> 2nd retrySignOuts() wipes Beta vault and clears warning!
            failBetaVaultDestroy = false
            controller.retrySignOuts()
            assertFalse("signOutFinishing cleared once BOTH OIDC and vault retries succeed", controller.signOutFinishing)
            assertNull("workspaceSignOutNotice cleared once BOTH succeed", controller.workspaceSignOutNotice)
            assertNull("notice cleared once BOTH succeed", controller.notice)

            // Part B (R6-02): Reauthenticate Beta BEFORE tapping Retry -> retrySignOuts() MUST NEVER
            // delete or sign out the freshly reauthenticated Beta session!
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            failBetaOidcWipe = true
            controller.signOutWorkspace(orgBeta.id, issuerBeta)
            assertEquals(issuerCommunity, (controller.phase as SessionPhase.SignedIn).session.issuer)
            assertTrue(controller.signOutFinishing)

            failBetaOidcWipe = false
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            val freshBetaOwner = checkNotNull(service.captureAcceptedOwner())
            assertEquals(issuerBeta, freshBetaOwner.session.issuer)
            controller.retrySignOuts()
            assertEquals("Freshly reauthenticated Beta remains active after stale retry", issuerBeta, (controller.phase as SessionPhase.SignedIn).session.issuer)
            assertEquals(freshBetaOwner, service.captureAcceptedOwner())
            assertFalse(freshBetaOwner.isRetired)
            assertTrue("Fresh Beta grant remains stored", delegate.hasStoredGrant(issuerBeta))
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test fun failedVoiceTeardownBlocksNewCallAndKeepsWorkspaceSwitchGuarded() {
        val store = InMemoryOidcSessionStore()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, TestBackend())
        val immediate = Executor { it.run() }

        var connectCalls = 0
        val throwingMediaEngine = object : VoiceMediaEngine {
            override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks): VoiceMediaConnectResult {
                connectCalls++
                return VoiceMediaConnectResult(handle = Any(), microphonePublished = true)
            }
            override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
            override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
            override fun disconnect(handle: Any) {
                throw IllegalStateException("room disconnect stuck")
            }
        }
        val grant = RoomGrant("wss://livekit.kodera.test", "lk-tok", listenOnly = false)
        val mainTasks = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        val mainArrived = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>(null)
        val mainExec = Executor {
            mainTasks.add(it)
            mainArrived.get()?.countDown()
        }
        fun drainMain() {
            while (true) {
                val next = mainTasks.poll() ?: break
                next.run()
            }
        }
        fun awaitMainCondition(description: String, condition: () -> Boolean) {
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                val latch = java.util.concurrent.CountDownLatch(1)
                mainArrived.set(latch)
                drainMain()
                if (condition()) {
                    mainArrived.set(null)
                    return
                }
                val remaining = (deadline - System.nanoTime()).coerceAtLeast(1L)
                latch.await(remaining, java.util.concurrent.TimeUnit.NANOSECONDS)
            }
            mainArrived.set(null)
            org.junit.Assert.fail("Timed out waiting for $description")
        }
        val testMainThread = Thread.currentThread()
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = mainExec,
            onMainThread = { Thread.currentThread() === testMainThread },
            workers = immediate,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity)
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            voiceMediaEngine = throwingMediaEngine,
            voiceGrantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
        )
        try {
            controller.onForeground()
            controller.start()
            drainMain()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            drainMain()
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            drainMain()
            val commSpace = controller.knownSpaces.first { it.organisationId == orgCommunity.id }
            val betaSpace = controller.knownSpaces.first { it.organisationId == orgBeta.id }
            controller.requestSwitchSpace(commSpace)
            drainMain()

            controller.enterVoiceChannel(voiceChan, orgCommunity.id, microphoneDenied = false)
            awaitMainCondition("initial voice call connected") {
                controller.voiceCallSnapshot.isActive && controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED
            }
            assertEquals(1, connectCalls)

            // Trigger LeaveCallGuard switch -> disconnect throws -> teardown is UNRESOLVED!
            controller.requestSwitchSpace(betaSpace)
            assertNotNull(controller.pendingSpaceSwitchConfirmation)
            controller.confirmLeaveCallAndSwitchSpace()
            awaitMainCondition("failed teardown surfaced") {
                controller.spaceReauthNotice == io.kodera.android.R.string.voice_call_error_unavailable
            }
            assertEquals("Stay on Community after failed disconnect", issuerCommunity, (controller.phase as SessionPhase.SignedIn).session.issuer)

            // R6-04: Attempt to enter a NEW voice call while teardown is unresolved -> MUST be blocked fail-closed!
            controller.enterVoiceChannel(voiceChan, orgCommunity.id, microphoneDenied = false)
            drainMain()
            assertEquals("New voice call MUST NOT connect while teardown is unresolved", 1, connectCalls)
            assertFalse(controller.voiceCallSnapshot.isActive)

            // Attempting explicit leaveVoiceChannel() and another requestSwitchSpace(betaSpace) MUST NOT clear unresolved guard!
            controller.leaveVoiceChannel()
            drainMain()
            controller.requestSwitchSpace(betaSpace)
            drainMain()
            assertEquals("Workspace switch stays blocked while prior teardown is unresolved", issuerCommunity, (controller.phase as SessionPhase.SignedIn).session.issuer)
        } finally {
            controller.close()
        }
    }

    @Test fun secondLeaveBeforeFailedBarrierMainCallbackRunsStillBlocksWorkspaceSwitch() {
        val store = InMemoryOidcSessionStore()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, TestBackend())
        val immediate = Executor { it.run() }

        val disconnectFailed = java.util.concurrent.CountDownLatch(1)
        val throwingMediaEngine = object : VoiceMediaEngine {
            override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks): VoiceMediaConnectResult =
                VoiceMediaConnectResult(handle = Any(), microphonePublished = true)
            override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
            override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
            override fun disconnect(handle: Any) {
                try {
                    throw IllegalStateException("disconnect threw before main callback")
                } finally {
                    disconnectFailed.countDown()
                }
            }
        }
        val grant = RoomGrant("wss://livekit.kodera.test", "lk-tok", listenOnly = false)
        val mainTasks = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        val mainArrived = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>(null)
        val mainExec = Executor {
            mainTasks.add(it)
            mainArrived.get()?.countDown()
        }
        fun drainMain() {
            while (true) {
                val next = mainTasks.poll() ?: break
                next.run()
            }
        }
        fun awaitMainCondition(description: String, condition: () -> Boolean) {
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                val latch = java.util.concurrent.CountDownLatch(1)
                mainArrived.set(latch)
                drainMain()
                if (condition()) {
                    mainArrived.set(null)
                    return
                }
                val remaining = (deadline - System.nanoTime()).coerceAtLeast(1L)
                latch.await(remaining, java.util.concurrent.TimeUnit.NANOSECONDS)
            }
            mainArrived.set(null)
            org.junit.Assert.fail("Timed out waiting for $description")
        }
        val testMainThread = Thread.currentThread()
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = mainExec,
            onMainThread = { Thread.currentThread() === testMainThread },
            workers = immediate,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity)
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            voiceMediaEngine = throwingMediaEngine,
            voiceGrantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
        )
        try {
            controller.onForeground()
            controller.start()
            drainMain()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            drainMain()
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            drainMain()
            val commSpace = controller.knownSpaces.first { it.organisationId == orgCommunity.id }
            val betaSpace = controller.knownSpaces.first { it.organisationId == orgBeta.id }
            controller.requestSwitchSpace(commSpace)
            drainMain()

            controller.enterVoiceChannel(voiceChan, orgCommunity.id, microphoneDenied = false)
            awaitMainCondition("voice call connected") {
                controller.voiceCallSnapshot.isActive && controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED
            }

            // 1. Trigger leaveVoiceChannel() -> disconnect throws -> wait until barrier completes FALSE
            //    and its main-thread callback is queued (DO NOT drainMain yet!).
            val callbackQueued = java.util.concurrent.CountDownLatch(1)
            mainArrived.set(callbackQueued)
            controller.leaveVoiceChannel()
            assertTrue("Disconnect attempted", disconnectFailed.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("Barrier main-thread callback queued", callbackQueued.await(5, java.util.concurrent.TimeUnit.SECONDS))
            mainArrived.set(null)

            // 2. BEFORE draining the queued failure callback, invoke a 2nd leaveVoiceChannel()!
            //    It MUST NOT overwrite the failed barrier or clear voiceCallTeardownInProgress!
            controller.leaveVoiceChannel()

            // 3. Now drain all queued main-thread callbacks and attempt workspace switch -> MUST STAY BLOCKED!
            drainMain()
            controller.requestSwitchSpace(betaSpace)
            drainMain()
            assertEquals(
                "Workspace switch stays blocked after 2nd leave raced failed barrier main callback",
                issuerCommunity,
                (controller.phase as SessionPhase.SignedIn).session.issuer,
            )
            assertEquals(io.kodera.android.R.string.voice_call_error_unavailable, controller.spaceReauthNotice)
        } finally {
            controller.close()
        }
    }

    @Test fun replacementSignInNeverHidesPendingSignOutIntentReplayUntilReplaySucceeds() {
        val delegate = InMemoryOidcSessionStore()
        var failBetaOidcWipe = false
        val store = object : OidcSessionStore by delegate {
            override fun wipe(issuer: String) {
                if (failBetaOidcWipe && issuer == issuerBeta) {
                    throw io.kodera.android.client.TokenStoreException("transient oidc wipe failure", isTransient = true)
                }
                delegate.wipe(issuer)
            }
        }
        val root = Files.createTempDirectory("kodera-replay-banner-preserved").toFile()
        val sessionDir = SessionStorage.sessionDirectory(root)
        val intentBackingKey = SoftwareKeys()
        var failIntentStoreRead = false
        val flakyIntentKeys = object : SessionKeys {
            override fun existing() = if (failIntentStoreRead) throw java.security.GeneralSecurityException("intent keystore locked") else intentBackingKey.existing()
            override fun getOrCreate() = intentBackingKey.getOrCreate()
            override fun destroy() = intentBackingKey.destroy()
        }
        var httpOnline = false
        val exchangeClient = MatrixSessionExchangeClient(
            httpStub = MatrixHttpStub {
                if (httpOnline) io.kodera.android.client.MatrixHttpReply(200, "{}".toByteArray())
                else throw java.io.IOException("offline")
            },
            clockMillis = { 0L },
            sleep = { _, _ -> },
            jitter = { 0.0 },
        )
        val intents = SignOutIntentStore(
            directory = SessionStorage.signOutDirectory(root),
            keys = flakyIntentKeys,
            client = exchangeClient,
        )
        val vaultKeys = HashMap<String, SoftwareKeys>()
        val vault = RustSessionVault(
            directory = SessionStorage.vaultV2Directory(root),
            issuerKeys = { h -> vaultKeys.getOrPut(h) { SoftwareKeys() } },
            legacyFile = SessionStorage.rustVaultFile(root),
            legacyKeys = SoftwareKeys(),
            sync = {},
        )
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, TestBackend())
        val immediate = Executor { it.run() }
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediate,
            onMainThread = { true },
            workers = immediate,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity)
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            rustSessionVault = vault,
            sessionStateDir = sessionDir,
            signOutIntents = intents,
        )
        try {
            controller.onForeground()
            controller.start()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)

            // Seed a pending sign-out intent and make the intent store transiently unreadable + fail Beta OIDC wipe.
            intents.seal(SignOutIntent(issuerBeta, "sub-beta", url(ConnectionPolicy.HTTPS, "beta-corp.kodera.test"), "beta-corp.kodera.test", null, null, "tok-b"))
            failBetaOidcWipe = true
            failIntentStoreRead = true
            controller.signOutWorkspace(orgBeta.id, issuerBeta)
            assertTrue("signOutFinishing visible when replay and OIDC cleanup failed", controller.signOutFinishing)

            // OIDC storage recovers while intent store STILL fails reads -> user reauthenticates Beta!
            // Replacement sign-in clears Beta's OIDC cleanup obligation ONLY, NEVER hiding the pending replay banner!
            failBetaOidcWipe = false
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            assertEquals(issuerBeta, (controller.phase as SessionPhase.SignedIn).session.issuer)
            assertTrue("signOutFinishing MUST remain true across replacement sign-in while replay is pending", controller.signOutFinishing)

            // Once intent store recovers and HTTP is online, controller.retrySignOuts() replays cleanly and clears banner!
            failIntentStoreRead = false
            httpOnline = true
            controller.retrySignOuts()
            assertFalse("signOutFinishing clears once replay succeeds cleanly", controller.signOutFinishing)
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test fun systemOriginatedHangUpSharesTeardownBarrierAndFailsClosedOnDisconnectError() {
        val grant = RoomGrant("wss://livekit.kodera.test", "lk-tok", listenOnly = false)
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val immediate = Executor { it.run() }

        // Part A: Blocked disconnect on system-originated hang-up (Telecom onDisconnect / FGS Hang Up)
        // holds immediate workspace switch until media teardown finishes cleanly!
        run {
            val disconnectEntered = java.util.concurrent.CountDownLatch(1)
            val allowDisconnect = java.util.concurrent.CountDownLatch(1)
            val disconnects = java.util.concurrent.atomic.AtomicInteger(0)
            var systemHangUp: (() -> Unit)? = null
            val bridge = object : io.kodera.android.client.VoiceSystemCallBridge {
                override fun startOutgoingVoiceRoomCall(
                    callId: String,
                    channelName: String,
                    onHeld: () -> Unit,
                    onUnhold: () -> Unit,
                    onMuteFromSystem: (Boolean) -> Unit,
                    onRouteChanged: (io.kodera.android.client.VoiceAudioRoute, Set<io.kodera.android.client.VoiceAudioRoute>) -> Unit,
                    onEndedFromSystem: () -> Unit,
                    onFailedFromSystem: () -> Unit,
                ) { systemHangUp = onEndedFromSystem }
                override fun markVoiceRoomCallActive(callId: String) = Unit
                override fun setVoiceRoomAudioRoute(callId: String, route: io.kodera.android.client.VoiceAudioRoute) = Unit
                override fun endVoiceRoomCall(callId: String) = Unit
            }
            val mediaEngine = object : VoiceMediaEngine {
                override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks) =
                    VoiceMediaConnectResult(handle = Any(), microphonePublished = true)
                override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
                override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
                override fun disconnect(handle: Any) {
                    disconnectEntered.countDown()
                    allowDisconnect.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    disconnects.incrementAndGet()
                }
            }
            val mainTasks = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
            val mainArrived = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>(null)
            val mainExec = Executor {
                mainTasks.add(it)
                mainArrived.get()?.countDown()
            }
            fun drainMain() { while (true) { (mainTasks.poll() ?: break).run() } }
            fun awaitMain(desc: String, cond: () -> Boolean) {
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < deadline) {
                    val latch = java.util.concurrent.CountDownLatch(1)
                    mainArrived.set(latch)
                    drainMain()
                    if (cond()) { mainArrived.set(null); return }
                    latch.await((deadline - System.nanoTime()).coerceAtLeast(1L), java.util.concurrent.TimeUnit.NANOSECONDS)
                }
                mainArrived.set(null)
                org.junit.Assert.fail("Timed out waiting for $desc")
            }
            val store = InMemoryOidcSessionStore()
            val service = KoderaSignInService(config, store, TestBackend())
            val testMainThread = Thread.currentThread()
            val controller = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = service,
                main = mainExec,
                onMainThread = { Thread.currentThread() === testMainThread },
                workers = immediate,
                fetchMember = {
                    val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                    val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity)
                    MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
                },
                requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
                voiceMediaEngine = mediaEngine,
                voiceSystemCallBridge = bridge,
                voiceGrantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
            )
            try {
                controller.onForeground()
                controller.start(); drainMain()
                controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug); drainMain()
                controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug); drainMain()
                val commSpace = controller.knownSpaces.first { it.organisationId == orgCommunity.id }
                val betaSpace = controller.knownSpaces.first { it.organisationId == orgBeta.id }
                controller.requestSwitchSpace(commSpace); drainMain()

                controller.enterVoiceChannel(voiceChan, orgCommunity.id, microphoneDenied = false)
                awaitMain("call connected") {
                    controller.voiceCallSnapshot.isActive && controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED
                }
                // Fire Telecom / FGS system hang-up directly!
                checkNotNull(systemHangUp).invoke()
                assertTrue("System hang-up started disconnect", disconnectEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                controller.requestSwitchSpace(betaSpace); drainMain()
                assertEquals("Beta waits for system hang-up teardown barrier", issuerCommunity, (controller.phase as SessionPhase.SignedIn).session.issuer)
                assertEquals(0, disconnects.get())

                allowDisconnect.countDown()
                awaitMain("Beta activates after system hang-up finishes") {
                    (controller.phase as? SessionPhase.SignedIn)?.session?.issuer == issuerBeta
                }
                assertEquals(1, disconnects.get())
            } finally {
                allowDisconnect.countDown()
                controller.close()
            }
        }

        // Part B: Throwing disconnect on system-originated hang-up latches unresolved failure fail-closed!
        run {
            var systemHangUp: (() -> Unit)? = null
            val bridge = object : io.kodera.android.client.VoiceSystemCallBridge {
                override fun startOutgoingVoiceRoomCall(
                    callId: String,
                    channelName: String,
                    onHeld: () -> Unit,
                    onUnhold: () -> Unit,
                    onMuteFromSystem: (Boolean) -> Unit,
                    onRouteChanged: (io.kodera.android.client.VoiceAudioRoute, Set<io.kodera.android.client.VoiceAudioRoute>) -> Unit,
                    onEndedFromSystem: () -> Unit,
                    onFailedFromSystem: () -> Unit,
                ) { systemHangUp = onEndedFromSystem }
                override fun markVoiceRoomCallActive(callId: String) = Unit
                override fun setVoiceRoomAudioRoute(callId: String, route: io.kodera.android.client.VoiceAudioRoute) = Unit
                override fun endVoiceRoomCall(callId: String) = Unit
            }
            val throwingMediaEngine = object : VoiceMediaEngine {
                override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks) =
                    VoiceMediaConnectResult(handle = Any(), microphonePublished = true)
                override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
                override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
                override fun disconnect(handle: Any) { throw IllegalStateException("system hang-up disconnect failed") }
            }
            val mainTasks = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
            val mainArrived = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>(null)
            val mainExec = Executor { mainTasks.add(it); mainArrived.get()?.countDown() }
            fun drainMain() { while (true) { (mainTasks.poll() ?: break).run() } }
            fun awaitMain(desc: String, cond: () -> Boolean) {
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < deadline) {
                    val latch = java.util.concurrent.CountDownLatch(1)
                    mainArrived.set(latch)
                    drainMain()
                    if (cond()) { mainArrived.set(null); return }
                    latch.await((deadline - System.nanoTime()).coerceAtLeast(1L), java.util.concurrent.TimeUnit.NANOSECONDS)
                }
                mainArrived.set(null)
                org.junit.Assert.fail("Timed out waiting for $desc")
            }
            val store = InMemoryOidcSessionStore()
            val service = KoderaSignInService(config, store, TestBackend())
            val testMainThread = Thread.currentThread()
            val controller = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = service,
                main = mainExec,
                onMainThread = { Thread.currentThread() === testMainThread },
                workers = immediate,
                fetchMember = {
                    val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                    val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity)
                    MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
                },
                requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
                voiceMediaEngine = throwingMediaEngine,
                voiceSystemCallBridge = bridge,
                voiceGrantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
            )
            try {
                controller.onForeground()
                controller.start(); drainMain()
                controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug); drainMain()
                controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug); drainMain()
                val commSpace = controller.knownSpaces.first { it.organisationId == orgCommunity.id }
                val betaSpace = controller.knownSpaces.first { it.organisationId == orgBeta.id }
                controller.requestSwitchSpace(commSpace); drainMain()

                controller.enterVoiceChannel(voiceChan, orgCommunity.id, microphoneDenied = false)
                awaitMain("call connected") {
                    controller.voiceCallSnapshot.isActive && controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED
                }
                checkNotNull(systemHangUp).invoke()
                awaitMain("system hang-up failure latched") {
                    controller.spaceReauthNotice == io.kodera.android.R.string.voice_call_error_unavailable
                }
                controller.requestSwitchSpace(betaSpace); drainMain()
                assertEquals(
                    "Workspace switch stays blocked fail-closed after throwing system hang-up",
                    issuerCommunity,
                    (controller.phase as SessionPhase.SignedIn).session.issuer,
                )
            } finally {
                controller.close()
            }
        }
    }

    @Test fun enterVoiceChannelIsBlockedWhileSpaceTransitionIsInFlight() {
        val store = InMemoryOidcSessionStore()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, TestBackend())
        val workerTasks = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        var holdWorkers = false
        val controllableWorkers = Executor { task ->
            if (holdWorkers) workerTasks.add(task) else task.run()
        }
        val immediate = Executor { it.run() }
        var connectCalls = 0
        val mediaEngine = object : VoiceMediaEngine {
            override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks): VoiceMediaConnectResult {
                connectCalls++
                return VoiceMediaConnectResult(handle = Any(), microphonePublished = true)
            }
            override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
            override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
            override fun disconnect(handle: Any) = Unit
        }
        val grant = RoomGrant("wss://livekit.kodera.test", "lk-tok", listenOnly = false)
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediate,
            onMainThread = { true },
            workers = controllableWorkers,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity)
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            voiceMediaEngine = mediaEngine,
            voiceGrantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
        )
        try {
            controller.onForeground()
            controller.start()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            val commSpace = controller.knownSpaces.first { it.organisationId == orgCommunity.id }
            val betaSpace = controller.knownSpaces.first { it.organisationId == orgBeta.id }
            controller.requestSwitchSpace(commSpace)
            assertEquals(issuerCommunity, (controller.phase as SessionPhase.SignedIn).session.issuer)

            // Hold transition worker, start switching Community -> Beta, then attempt enterVoiceChannel()!
            holdWorkers = true
            controller.requestSwitchSpace(betaSpace)
            controller.enterVoiceChannel(voiceChan, orgCommunity.id, microphoneDenied = false)
            assertEquals("enterVoiceChannel blocked while workspace transition is queued/in-flight", 0, connectCalls)
            assertFalse(controller.voiceCallSnapshot.isActive)
            assertEquals(io.kodera.android.R.string.voice_call_error_unavailable, controller.spaceReauthNotice)

            // Release worker -> Beta activates cleanly with zero leaked call!
            holdWorkers = false
            while (true) { (workerTasks.poll() ?: break).run() }
            assertEquals(issuerBeta, (controller.phase as SessionPhase.SignedIn).session.issuer)
            assertEquals(0, connectCalls)
        } finally {
            controller.close()
        }
    }

    @Test fun issuerFilteredMatrixExchangeNeverClearsSiblingSignOutIntentBanner() {
        val root = Files.createTempDirectory("kodera-filtered-exchange-banner").toFile()
        val sessionDir = SessionStorage.sessionDirectory(root)
        val store = InMemoryOidcSessionStore()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val refreshSeq = AtomicInteger(0)
        val idTokenBackend = object : AuthorizationBackend {
            override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration): StoredGrant =
                StoredGrant(issuer.issuer, "grant-${issuer.realm}", subject = "sub-${issuer.realm}")
            override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean): FreshToken {
                val seq = refreshSeq.incrementAndGet()
                val rotated = StoredGrant(grant.issuer, "${grant.state}-r$seq", subject = grant.subject)
                return FreshToken("tok-${rotated.state}", rotated, idToken = "id-tok-${rotated.state}")
            }
            override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
            override fun authenticatedSubject(grant: StoredGrant): String =
                grant.subject ?: "sub-${grant.state}"
        }
        val service = KoderaSignInService(config, store, idTokenBackend)
        val immediate = Executor { it.run() }

        val exchangeCalls = AtomicInteger(0)
        val exchangeClient = MatrixSessionExchangeClient(
            httpStub = MatrixHttpStub { req ->
                when {
                    req.url.endsWith("/_kodera/matrix/session") -> {
                        exchangeCalls.incrementAndGet()
                        io.kodera.android.client.MatrixHttpReply(
                            200,
                            """{"user_id":"@sub-community:community.kodera.test","device_id":"KDRAAAAAAAAAAAAAAAAAAAAAAAAAA","access_token":"syt_comm_exch","refresh_token":"syr_comm_exch","expires_in_ms":86400000}""".toByteArray(),
                        )
                    }
                    else -> throw java.io.IOException("beta homeserver offline")
                }
            },
            clockMillis = { 1_000_000L },
            sleep = { _, _ -> },
            jitter = { 0.0 },
        )
        val intents = SignOutIntentStore(
            directory = SessionStorage.signOutDirectory(root),
            keys = SoftwareKeys(),
            client = exchangeClient,
        )
        val vaultKeys = HashMap<String, SoftwareKeys>()
        val vault = RustSessionVault(
            directory = SessionStorage.vaultV2Directory(root),
            issuerKeys = { h -> vaultKeys.getOrPut(h) { SoftwareKeys() } },
            legacyFile = SessionStorage.rustVaultFile(root),
            legacyKeys = SoftwareKeys(),
            sync = {},
        )
        val exchangeWiring = MatrixSessionExchangeWiring(true, exchangeClient) { false }
        val commRoomStub = MatrixHttpStub { req ->
            when {
                req.url.contains("/_matrix/client/v3/directory/room/") -> io.kodera.android.client.MatrixHttpReply(200, """{"room_id":"!comm:community.kodera.test"}""".toByteArray())
                req.url.contains("/messages") -> io.kodera.android.client.MatrixHttpReply(200, """{"chunk":[]}""".toByteArray())
                else -> io.kodera.android.client.MatrixHttpReply(200, "{}".toByteArray())
            }
        }
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediate,
            onMainThread = { true },
            workers = immediate,
            fetchMember = {
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", listOf(orgCommunity)))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            fetchTenant = { _, _ ->
                io.kodera.android.client.TenantResolution.Tenant(
                    io.kodera.android.client.ResolvedTenant(
                        slug = "community",
                        exchangeUrl = url(ConnectionPolicy.HTTPS, "community.kodera.test/_kodera/matrix/session"),
                    )
                )
            },
            rustSessionVault = vault,
            sessionStateDir = sessionDir,
            matrixSessionExchange = exchangeWiring,
            signOutIntents = intents,
            matrixHttpStub = commRoomStub,
        )
        try {
            // Seed a pending sign-out intent for Beta BEFORE Community signs in and exchanges!
            intents.seal(
                SignOutIntent(
                    issuerBeta,
                    "sub-beta",
                    url(ConnectionPolicy.HTTPS, "beta-corp.kodera.test"),
                    "beta-corp.kodera.test",
                    null,
                    null,
                    "tok-b",
                )
            )
            controller.onForeground()
            controller.start()
            assertTrue("Unreplayed Beta intent shows signOutFinishing on boot", controller.signOutFinishing)
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            assertTrue("Community sign-in preserves signOutFinishing while Beta intent pending", controller.signOutFinishing)

            // Open a channel on Community -> triggers issuer-filtered Matrix exchange for issuerCommunity!
            val textChan = (controller.workspace as WorkspaceViewState.Loaded).snapshot.uncategorisedChannels.first {
                it.kind == io.kodera.android.domain.ChannelKind.TEXT
            }
            controller.openChannel(textChan, orgCommunity.id)

            // Explicitly verify Community's exchange HTTP request actually ran AND issued a vaulted session!
            assertTrue(
                "Community Matrix exchange request MUST execute (>= 1 call)",
                exchangeCalls.get() >= 1,
            )
            val deviceId = SessionStorage.vaultDeviceIdFile(sessionDir).readText().trim()
            val vaulted = vault.open(
                SessionVaultBinding(
                    issuerCommunity,
                    io.kodera.android.domain.VaultAccount("community.kodera.test", "@sub-community:community.kodera.test"),
                    orgCommunity.id,
                    deviceId,
                )
            ) { true }
            assertNotNull("Community Matrix session MUST be issued and sealed in vault", vaulted)

            // Beta's sign-out intent is STILL sealed on disk -> Community's issuer-filtered exchange
            // MUST NOT clear signOutFinishing!
            assertTrue("Beta intent remains pending", intents.pending(issuerBeta).isNotEmpty())
            assertTrue(
                "Issuer-filtered Community Matrix exchange MUST NOT clear signOutFinishing while Beta intent remains",
                controller.signOutFinishing,
            )
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test fun refusedRefreshSiblingFallbackGatesOnBlockedAndThrowingVoiceDisconnect() {
        val grant = RoomGrant("wss://livekit.kodera.test", "lk-tok", listenOnly = false)
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val immediate = Executor { it.run() }

        // Part A: Blocked disconnect on refused-refresh retires Community immediately and holds Beta
        // activation until media teardown completes cleanly!
        run {
            val disconnectEntered = java.util.concurrent.CountDownLatch(1)
            val allowDisconnect = java.util.concurrent.CountDownLatch(1)
            val disconnects = AtomicInteger(0)
            var refuseCommunityRefresh = false
            val backend = object : AuthorizationBackend {
                override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) =
                    StoredGrant(issuer.issuer, "grant-${issuer.realm}", subject = "sub-${issuer.realm}")
                override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean): FreshToken {
                    if (refuseCommunityRefresh && grant.issuer == issuerCommunity) {
                        throw io.kodera.android.client.BackendException(io.kodera.android.client.BackendFailure.REFUSED)
                    }
                    return FreshToken("tok-${grant.state}", grant)
                }
                override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
                override fun authenticatedSubject(grant: StoredGrant): String = "sub-${grant.state}"
            }
            val mediaEngine = object : VoiceMediaEngine {
                override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks) =
                    VoiceMediaConnectResult(handle = Any(), microphonePublished = true)
                override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
                override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
                override fun disconnect(handle: Any) {
                    disconnectEntered.countDown()
                    allowDisconnect.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    disconnects.incrementAndGet()
                }
            }
            val mainTasks = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
            val mainArrived = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>(null)
            val mainExec = Executor {
                mainTasks.add(it)
                mainArrived.get()?.countDown()
            }
            fun drainMain() { while (true) { (mainTasks.poll() ?: break).run() } }
            fun awaitMain(desc: String, cond: () -> Boolean) {
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < deadline) {
                    val latch = java.util.concurrent.CountDownLatch(1)
                    mainArrived.set(latch)
                    drainMain()
                    if (cond()) { mainArrived.set(null); return }
                    latch.await((deadline - System.nanoTime()).coerceAtLeast(1L), java.util.concurrent.TimeUnit.NANOSECONDS)
                }
                mainArrived.set(null)
                org.junit.Assert.fail("Timed out waiting for $desc")
            }
            val store = InMemoryOidcSessionStore()
            val service = KoderaSignInService(config, store, backend)
            val testMainThread = Thread.currentThread()
            val controller = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = service,
                main = mainExec,
                onMainThread = { Thread.currentThread() === testMainThread },
                workers = immediate,
                fetchMember = {
                    val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                    val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity)
                    MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
                },
                requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
                voiceMediaEngine = mediaEngine,
                voiceGrantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
            )
            try {
                controller.onForeground()
                controller.start(); drainMain()
                controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug); drainMain()
                controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug); drainMain()
                val commSpace = controller.knownSpaces.first { it.organisationId == orgCommunity.id }
                controller.requestSwitchSpace(commSpace); drainMain()

                controller.enterVoiceChannel(voiceChan, orgCommunity.id, microphoneDenied = false)
                awaitMain("call connected") {
                    controller.voiceCallSnapshot.isActive && controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED
                }

                // Refuse Community's refresh -> Community retires immediately, Beta MUST wait on disconnect!
                refuseCommunityRefresh = true
                try {
                    checkNotNull(service.captureAcceptedOwner()).refresh()
                } catch (_: io.kodera.android.client.AccessTokenException) { }
                drainMain()

                assertTrue("Voice disconnect started", disconnectEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue("Ended session retired immediately (not SignedIn)", controller.phase !is SessionPhase.SignedIn)
                assertEquals("Beta owner NOT switched while disconnect blocked", null, service.captureAcceptedOwner())
                assertEquals(0, disconnects.get())

                allowDisconnect.countDown()
                awaitMain("Beta activates after disconnect finishes cleanly") {
                    (controller.phase as? SessionPhase.SignedIn)?.session?.issuer == issuerBeta
                }
                assertEquals(1, disconnects.get())
                assertTrue("Refused Community marked needsReauth", controller.knownSpaces.first { it.issuer == issuerCommunity }.needsReauth)
            } finally {
                allowDisconnect.countDown()
                controller.close()
            }
        }

        // Part B: Throwing disconnect on refused-refresh retires Community immediately and NEVER activates Beta!
        run {
            val disconnectAttempted = java.util.concurrent.CountDownLatch(1)
            var refuseCommunityRefresh = false
            val backend = object : AuthorizationBackend {
                override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) =
                    StoredGrant(issuer.issuer, "grant-${issuer.realm}", subject = "sub-${issuer.realm}")
                override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean): FreshToken {
                    if (refuseCommunityRefresh && grant.issuer == issuerCommunity) {
                        throw io.kodera.android.client.BackendException(io.kodera.android.client.BackendFailure.REFUSED)
                    }
                    return FreshToken("tok-${grant.state}", grant)
                }
                override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
                override fun authenticatedSubject(grant: StoredGrant): String = "sub-${grant.state}"
            }
            val mediaEngine = object : VoiceMediaEngine {
                override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks) =
                    VoiceMediaConnectResult(handle = Any(), microphonePublished = true)
                override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
                override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
                override fun disconnect(handle: Any) {
                    disconnectAttempted.countDown()
                    throw IllegalStateException("refused-refresh disconnect boom")
                }
            }
            val mainTasks = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
            val mainArrived = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>(null)
            val mainExec = Executor {
                mainTasks.add(it)
                mainArrived.get()?.countDown()
            }
            fun drainMain() { while (true) { (mainTasks.poll() ?: break).run() } }
            fun awaitMain(desc: String, cond: () -> Boolean) {
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < deadline) {
                    val latch = java.util.concurrent.CountDownLatch(1)
                    mainArrived.set(latch)
                    drainMain()
                    if (cond()) { mainArrived.set(null); return }
                    latch.await((deadline - System.nanoTime()).coerceAtLeast(1L), java.util.concurrent.TimeUnit.NANOSECONDS)
                }
                mainArrived.set(null)
                org.junit.Assert.fail("Timed out waiting for $desc")
            }
            val store = InMemoryOidcSessionStore()
            val service = KoderaSignInService(config, store, backend)
            val testMainThread = Thread.currentThread()
            val controller = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = service,
                main = mainExec,
                onMainThread = { Thread.currentThread() === testMainThread },
                workers = immediate,
                fetchMember = {
                    val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                    val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity)
                    MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
                },
                requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
                voiceMediaEngine = mediaEngine,
                voiceGrantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
            )
            try {
                controller.onForeground()
                controller.start(); drainMain()
                controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug); drainMain()
                controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug); drainMain()
                val commSpace = controller.knownSpaces.first { it.organisationId == orgCommunity.id }
                controller.requestSwitchSpace(commSpace); drainMain()

                controller.enterVoiceChannel(voiceChan, orgCommunity.id, microphoneDenied = false)
                awaitMain("call connected") {
                    controller.voiceCallSnapshot.isActive && controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED
                }

                refuseCommunityRefresh = true
                try {
                    checkNotNull(service.captureAcceptedOwner()).refresh()
                } catch (_: io.kodera.android.client.AccessTokenException) { }
                drainMain()
                assertTrue(disconnectAttempted.await(5, java.util.concurrent.TimeUnit.SECONDS))
                awaitMain("SignedOut fail-closed after throwing disconnect") {
                    controller.phase == SessionPhase.SignedOut
                }
                assertNull("Beta MUST NEVER be activated when voice teardown throws", service.captureAcceptedOwner())
                assertEquals(io.kodera.android.R.string.voice_call_error_unavailable, controller.spaceReauthNotice)
            } finally {
                controller.close()
            }
        }
    }

    @Test fun dedicatedWorkspaceSignOutFallbackGatesOnBlockedAndThrowingVoiceDisconnect() {
        val grant = RoomGrant("wss://livekit.kodera.test", "lk-tok", listenOnly = false)
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val immediate = Executor { it.run() }

        // Test BOTH with-intents and without-intents dedicated workspace sign-out paths!
        for (withIntents in listOf(false, true)) {
            // Part A: Blocked disconnect retires Beta immediately and holds Community fallback until clean teardown!
            run {
                val root = Files.createTempDirectory("kodera-ded-signout-blocked-$withIntents").toFile()
                val disconnectEntered = java.util.concurrent.CountDownLatch(1)
                val allowDisconnect = java.util.concurrent.CountDownLatch(1)
                val disconnects = AtomicInteger(0)
                val mediaEngine = object : VoiceMediaEngine {
                    override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks) =
                        VoiceMediaConnectResult(handle = Any(), microphonePublished = true)
                    override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
                    override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
                    override fun disconnect(handle: Any) {
                        disconnectEntered.countDown()
                        allowDisconnect.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        disconnects.incrementAndGet()
                    }
                }
                val mainTasks = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
                val mainArrived = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>(null)
                val mainExec = Executor {
                    mainTasks.add(it)
                    mainArrived.get()?.countDown()
                }
                fun drainMain() { while (true) { (mainTasks.poll() ?: break).run() } }
                fun awaitMain(desc: String, cond: () -> Boolean) {
                    val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                    while (System.nanoTime() < deadline) {
                        val latch = java.util.concurrent.CountDownLatch(1)
                        mainArrived.set(latch)
                        drainMain()
                        if (cond()) { mainArrived.set(null); return }
                        latch.await((deadline - System.nanoTime()).coerceAtLeast(1L), java.util.concurrent.TimeUnit.NANOSECONDS)
                    }
                    mainArrived.set(null)
                    org.junit.Assert.fail("Timed out waiting for $desc (withIntents=$withIntents)")
                }
                val store = InMemoryOidcSessionStore()
                val service = KoderaSignInService(config, store, TestBackend())
                val vault = if (withIntents) {
                    RustSessionVault(
                        directory = SessionStorage.vaultV2Directory(root),
                        issuerKeys = { SoftwareKeys() },
                        legacyFile = SessionStorage.rustVaultFile(root),
                        legacyKeys = SoftwareKeys(),
                        sync = {},
                    )
                } else null
                val intents = if (withIntents) {
                    SignOutIntentStore(
                        directory = SessionStorage.signOutDirectory(root),
                        keys = SoftwareKeys(),
                        client = MatrixSessionExchangeClient(
                            httpStub = MatrixHttpStub { io.kodera.android.client.MatrixHttpReply(200, "{}".toByteArray()) },
                            clockMillis = { 1_000_000L },
                            sleep = { _, _ -> },
                            jitter = { 0.0 },
                        ),
                    )
                } else null
                val testMainThread = Thread.currentThread()
                val controller = SessionController(
                    deployment = Deployment(null, config, coreOrigin, null, null),
                    backend = null,
                    service = service,
                    main = mainExec,
                    onMainThread = { Thread.currentThread() === testMainThread },
                    workers = immediate,
                    fetchMember = {
                        val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                        val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity)
                        MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
                    },
                    requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                    fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
                    rustSessionVault = vault,
                    sessionStateDir = SessionStorage.sessionDirectory(root),
                    signOutIntents = intents,
                    voiceMediaEngine = mediaEngine,
                    voiceGrantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
                )
                try {
                    controller.onForeground()
                    controller.start(); drainMain()
                    controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug); drainMain()
                    controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug); drainMain()
                    assertEquals(issuerBeta, (controller.phase as SessionPhase.SignedIn).session.issuer)

                    controller.enterVoiceChannel(voiceChan, orgBeta.id, microphoneDenied = false)
                    awaitMain("call connected on Beta") {
                        controller.voiceCallSnapshot.isActive && controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED
                    }

                    // Sign out dedicated workspace Beta while voice disconnect is blocked!
                    controller.signOutWorkspace(orgBeta.id, issuerBeta)
                    drainMain()

                    assertTrue("Voice disconnect started", disconnectEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    assertFalse("Beta OIDC grant retired immediately", store.hasStoredGrant(issuerBeta))
                    assertTrue("Beta retired from UI immediately (not SignedIn)", controller.phase !is SessionPhase.SignedIn)
                    assertNull("Community NOT activated while disconnect blocked", service.captureAcceptedOwner())
                    assertEquals(0, disconnects.get())

                    allowDisconnect.countDown()
                    awaitMain("Community activates after disconnect finishes cleanly") {
                        (controller.phase as? SessionPhase.SignedIn)?.session?.issuer == issuerCommunity
                    }
                    assertEquals(1, disconnects.get())
                } finally {
                    allowDisconnect.countDown()
                    controller.close()
                    root.deleteRecursively()
                }
            }

            // Part B: Throwing disconnect on dedicated workspace sign-out retires Beta immediately and NEVER activates Community!
            run {
                val root = Files.createTempDirectory("kodera-ded-signout-throw-$withIntents").toFile()
                val disconnectAttempted = java.util.concurrent.CountDownLatch(1)
                val mediaEngine = object : VoiceMediaEngine {
                    override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks) =
                        VoiceMediaConnectResult(handle = Any(), microphonePublished = true)
                    override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
                    override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
                    override fun disconnect(handle: Any) {
                        disconnectAttempted.countDown()
                        throw IllegalStateException("dedicated sign-out disconnect boom")
                    }
                }
                val mainTasks = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
                val mainArrived = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>(null)
                val mainExec = Executor {
                    mainTasks.add(it)
                    mainArrived.get()?.countDown()
                }
                fun drainMain() { while (true) { (mainTasks.poll() ?: break).run() } }
                fun awaitMain(desc: String, cond: () -> Boolean) {
                    val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                    while (System.nanoTime() < deadline) {
                        val latch = java.util.concurrent.CountDownLatch(1)
                        mainArrived.set(latch)
                        drainMain()
                        if (cond()) { mainArrived.set(null); return }
                        latch.await((deadline - System.nanoTime()).coerceAtLeast(1L), java.util.concurrent.TimeUnit.NANOSECONDS)
                    }
                    mainArrived.set(null)
                    org.junit.Assert.fail("Timed out waiting for $desc (withIntents=$withIntents)")
                }
                val store = InMemoryOidcSessionStore()
                val service = KoderaSignInService(config, store, TestBackend())
                val vault = if (withIntents) {
                    RustSessionVault(
                        directory = SessionStorage.vaultV2Directory(root),
                        issuerKeys = { SoftwareKeys() },
                        legacyFile = SessionStorage.rustVaultFile(root),
                        legacyKeys = SoftwareKeys(),
                        sync = {},
                    )
                } else null
                val intents = if (withIntents) {
                    SignOutIntentStore(
                        directory = SessionStorage.signOutDirectory(root),
                        keys = SoftwareKeys(),
                        client = MatrixSessionExchangeClient(
                            httpStub = MatrixHttpStub { io.kodera.android.client.MatrixHttpReply(200, "{}".toByteArray()) },
                            clockMillis = { 1_000_000L },
                            sleep = { _, _ -> },
                            jitter = { 0.0 },
                        ),
                    )
                } else null
                val testMainThread = Thread.currentThread()
                val controller = SessionController(
                    deployment = Deployment(null, config, coreOrigin, null, null),
                    backend = null,
                    service = service,
                    main = mainExec,
                    onMainThread = { Thread.currentThread() === testMainThread },
                    workers = immediate,
                    fetchMember = {
                        val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                        val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity)
                        MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
                    },
                    requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                    fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
                    rustSessionVault = vault,
                    sessionStateDir = SessionStorage.sessionDirectory(root),
                    signOutIntents = intents,
                    voiceMediaEngine = mediaEngine,
                    voiceGrantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
                )
                try {
                    controller.onForeground()
                    controller.start(); drainMain()
                    controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug); drainMain()
                    controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug); drainMain()

                    controller.enterVoiceChannel(voiceChan, orgBeta.id, microphoneDenied = false)
                    awaitMain("call connected on Beta") {
                        controller.voiceCallSnapshot.isActive && controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED
                    }

                    controller.signOutWorkspace(orgBeta.id, issuerBeta)
                    drainMain()

                    assertTrue(disconnectAttempted.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    awaitMain("SignedOut fail-closed after throwing disconnect") {
                        controller.phase == SessionPhase.SignedOut
                    }
                    assertFalse("Beta OIDC grant retired immediately", store.hasStoredGrant(issuerBeta))
                    assertNull("Community MUST NEVER be activated when voice teardown throws", service.captureAcceptedOwner())
                    assertEquals(io.kodera.android.R.string.voice_call_error_unavailable, controller.spaceReauthNotice)
                } finally {
                    controller.close()
                    root.deleteRecursively()
                }
            }
        }
    }

    @Test fun transientStorageFailureDuringSpaceSwitchPerformsZeroMutationsAndKeepsIssuerHealthy() {
        val delegate = InMemoryOidcSessionStore()
        var failBetaLoadTransient = false
        var failDirectoryLoadTransient = false
        val saveCalls = AtomicInteger(0)
        val saveKnownSpacesCalls = AtomicInteger(0)
        val setActiveIssuerCalls = AtomicInteger(0)
        val wipeIssuerCalls = AtomicInteger(0)
        val wipeAllCalls = AtomicInteger(0)

        val spyStore = object : OidcSessionStore by delegate {
            override fun load(issuer: String): ByteArray? {
                if (failBetaLoadTransient && issuer == issuerBeta) {
                    throw io.kodera.android.client.TokenStoreException("transient keystore lock", isTransient = true)
                }
                return delegate.load(issuer)
            }

            override fun loadKnownSpacesChecked(): io.kodera.android.client.KnownSpaceDirectoryLoad {
                if (failDirectoryLoadTransient) {
                    return io.kodera.android.client.KnownSpaceDirectoryLoad.TransientFailure(
                        io.kodera.android.client.TokenStoreException("transient directory lock", isTransient = true)
                    )
                }
                return delegate.loadKnownSpacesChecked()
            }

            override fun save(issuer: String, data: ByteArray) {
                saveCalls.incrementAndGet()
                delegate.save(issuer, data)
            }

            override fun saveKnownSpaces(directory: io.kodera.android.client.KnownSpaceDirectory) {
                saveKnownSpacesCalls.incrementAndGet()
                delegate.saveKnownSpaces(directory)
            }

            override fun setActiveIssuer(issuer: String?) {
                setActiveIssuerCalls.incrementAndGet()
                delegate.setActiveIssuer(issuer)
            }

            override fun wipe(issuer: String) {
                wipeIssuerCalls.incrementAndGet()
                delegate.wipe(issuer)
            }

            override fun wipeAll() {
                wipeAllCalls.incrementAndGet()
                delegate.wipeAll()
            }
        }

        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, spyStore, TestBackend())
        val immediate = Executor { it.run() }
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediate,
            onMainThread = { true },
            workers = immediate,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity)
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
        )
        try {
            controller.onForeground()
            controller.start()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug)
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug)
            val commSpace = controller.knownSpaces.first { it.organisationId == orgCommunity.id }
            val betaSpace = controller.knownSpaces.first { it.organisationId == orgBeta.id }
            controller.requestSwitchSpace(commSpace)
            assertEquals(issuerCommunity, (controller.phase as SessionPhase.SignedIn).session.issuer)

            // Test BOTH transient load(target) AND transient loadKnownSpacesChecked() outages!
            for (mode in listOf("TRANSIENT_GRANT_LOAD", "TRANSIENT_DIRECTORY_SNAPSHOT")) {
                saveCalls.set(0)
                saveKnownSpacesCalls.set(0)
                setActiveIssuerCalls.set(0)
                wipeIssuerCalls.set(0)
                wipeAllCalls.set(0)

                failBetaLoadTransient = (mode == "TRANSIENT_GRANT_LOAD")
                failDirectoryLoadTransient = (mode == "TRANSIENT_DIRECTORY_SNAPSHOT")

                controller.requestSwitchSpace(betaSpace)

                assertEquals("$mode: ZERO save() mutations", 0, saveCalls.get())
                assertEquals("$mode: ZERO saveKnownSpaces() mutations", 0, saveKnownSpacesCalls.get())
                assertEquals("$mode: ZERO setActiveIssuer() mutations", 0, setActiveIssuerCalls.get())
                assertEquals("$mode: ZERO wipe(issuer) mutations", 0, wipeIssuerCalls.get())
                assertEquals("$mode: ZERO wipeAll() mutations", 0, wipeAllCalls.get())
                assertFalse(
                    "$mode: Beta MUST NOT be marked needsReauth on transient storage failure",
                    controller.knownSpaces.first { it.organisationId == orgBeta.id }.needsReauth,
                )
                assertNull("$mode: pendingSpaceReauth MUST remain null", controller.pendingSpaceReauth)
                assertEquals(
                    "$mode: transient storage notice surfaced",
                    io.kodera.android.R.string.signin_storage,
                    controller.spaceReauthNotice,
                )
                assertEquals(
                    "$mode: active space stays on Community",
                    issuerCommunity,
                    (controller.phase as SessionPhase.SignedIn).session.issuer,
                )
            }

            // Once transient storage outage clears, switching to Beta succeeds cleanly!
            failBetaLoadTransient = false
            failDirectoryLoadTransient = false
            controller.requestSwitchSpace(betaSpace)
            assertEquals(issuerBeta, (controller.phase as SessionPhase.SignedIn).session.issuer)
            assertNull(controller.spaceReauthNotice)
            assertNull(controller.pendingSpaceReauth)
        } finally {
            controller.close()
        }
    }

    @Test fun timeoutRacingCleanCompletionOnQueuedMainNeverStrandsFallbackInRestoring() {
        val grant = RoomGrant("wss://livekit.kodera.test", "lk-tok", listenOnly = false)
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val immediate = Executor { it.run() }

        val disconnectEntered = java.util.concurrent.CountDownLatch(1)
        val allowDisconnect = java.util.concurrent.CountDownLatch(1)
        val disconnectFinished = java.util.concurrent.CountDownLatch(1)
        var refuseCommunityRefresh = false
        val backend = object : AuthorizationBackend {
            override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) =
                StoredGrant(issuer.issuer, "grant-${issuer.realm}", subject = "sub-${issuer.realm}")
            override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean): FreshToken {
                if (refuseCommunityRefresh && grant.issuer == issuerCommunity) {
                    throw io.kodera.android.client.BackendException(io.kodera.android.client.BackendFailure.REFUSED)
                }
                return FreshToken("tok-${grant.state}", grant)
            }
            override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
            override fun authenticatedSubject(grant: StoredGrant): String = "sub-${grant.state}"
        }
        val mediaEngine = object : VoiceMediaEngine {
            override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks) =
                VoiceMediaConnectResult(handle = Any(), microphonePublished = true)
            override fun setMicrophoneEnabled(handle: Any, enabled: Boolean): Boolean = true
            override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
            override fun disconnect(handle: Any) {
                disconnectEntered.countDown()
                allowDisconnect.await(5, java.util.concurrent.TimeUnit.SECONDS)
                disconnectFinished.countDown()
            }
        }
        val mainTasks = java.util.concurrent.ConcurrentLinkedQueue<Runnable>()
        val mainArrived = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch?>(null)
        val timerPosted = java.util.concurrent.CountDownLatch(1)
        val completionPosted = java.util.concurrent.CountDownLatch(1)
        val watchingRace = java.util.concurrent.atomic.AtomicBoolean(false)
        val mainExec = Executor {
            mainTasks.add(it)
            if (watchingRace.get()) {
                if (Thread.currentThread().name == "voice-teardown-timeout") {
                    timerPosted.countDown()
                } else if (disconnectFinished.count == 0L) {
                    completionPosted.countDown()
                }
            }
            mainArrived.get()?.countDown()
        }
        fun drainMain() { while (true) { (mainTasks.poll() ?: break).run() } }
        fun awaitMain(desc: String, cond: () -> Boolean) {
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                val latch = java.util.concurrent.CountDownLatch(1)
                mainArrived.set(latch)
                drainMain()
                if (cond()) { mainArrived.set(null); return }
                latch.await((deadline - System.nanoTime()).coerceAtLeast(1L), java.util.concurrent.TimeUnit.NANOSECONDS)
            }
            mainArrived.set(null)
            org.junit.Assert.fail("Timed out waiting for $desc")
        }
        val store = InMemoryOidcSessionStore()
        val service = KoderaSignInService(config, store, backend)
        val testMainThread = Thread.currentThread()
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = mainExec,
            onMainThread = { Thread.currentThread() === testMainThread },
            workers = immediate,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity)
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "M", orgs))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            voiceMediaEngine = mediaEngine,
            voiceGrantProvider = VoiceCallGrantProvider { RoomAccessOutcome.Granted(grant) },
        )
        controller.voiceCallTeardownTimeoutMillis = 25L
        try {
            controller.onForeground()
            controller.start(); drainMain()
            controller.signIn(issuerCommunity, orgCommunity.id, orgCommunity.slug); drainMain()
            controller.signInAdditionalSpace(issuerBeta, orgBeta.id, orgBeta.slug); drainMain()
            val commSpace = controller.knownSpaces.first { it.organisationId == orgCommunity.id }
            controller.requestSwitchSpace(commSpace); drainMain()

            controller.enterVoiceChannel(voiceChan, orgCommunity.id, microphoneDenied = false)
            awaitMain("call connected") {
                controller.voiceCallSnapshot.isActive && controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED
            }

            // Trigger refused-refresh -> enters Restoring and starts 25ms timeout on Timer thread!
            watchingRace.set(true)
            refuseCommunityRefresh = true
            try {
                checkNotNull(service.captureAcceptedOwner()).refresh()
            } catch (_: io.kodera.android.client.AccessTokenException) { }
            drainMain()
            assertEquals(SessionPhase.Restoring, controller.phase)
            assertTrue(disconnectEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // Wait until the Timer thread has queued its timeout runnable onto mainTasks, WITHOUT draining main!
            assertTrue("Timer thread queued timeout task on main", timerPosted.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // Now let media disconnect finish cleanly BEFORE main drains the queued timeout task!
            allowDisconnect.countDown()
            assertTrue("Disconnect finished", disconnectFinished.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("Completion task queued on main", completionPosted.await(5, java.util.concurrent.TimeUnit.SECONDS))

            // Drain main: timeout task runs first (sees barrier.isDone == true -> no-op), then completion
            // task runs and MUST activate Beta rather than stranding SessionController in Restoring!
            awaitMain("Beta activates instead of stranding in Restoring") {
                (controller.phase as? SessionPhase.SignedIn)?.session?.issuer == issuerBeta
            }
            assertEquals(orgBeta.id, (controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
        } finally {
            allowDisconnect.countDown()
            controller.close()
        }
    }
}
