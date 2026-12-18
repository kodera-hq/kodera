package io.kodera.android.session

import io.kodera.android.auth.ConnectionPolicy
import io.kodera.android.auth.SessionStorage
import io.kodera.android.auth.url
import io.kodera.android.client.AuthPrompt
import io.kodera.android.client.AuthorizationBackend
import io.kodera.android.client.FreshToken
import io.kodera.android.client.InMemoryOidcSessionStore
import io.kodera.android.client.KnownSpace
import io.kodera.android.client.KoderaSignInService
import io.kodera.android.client.MeOutcome
import io.kodera.android.client.MemberOrganisation
import io.kodera.android.client.MemberProfile
import io.kodera.android.client.PersistedMatrixSession
import io.kodera.android.client.RoomAccessOutcome
import io.kodera.android.client.RoomGrant
import io.kodera.android.client.RustSessionVault
import io.kodera.android.client.SessionKeys
import io.kodera.android.client.SessionVaultBinding
import io.kodera.android.client.SignInConfiguration
import io.kodera.android.client.StoredGrant
import io.kodera.android.client.VoiceCallGrantProvider
import io.kodera.android.client.VoiceCameraFacing
import io.kodera.android.client.VoiceMediaCallbacks
import io.kodera.android.client.VoiceMediaConnectResult
import io.kodera.android.client.VoiceMediaEngine
import io.kodera.android.client.VoiceSessionPhase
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
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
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
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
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
            assertNull(f.controller.pendingSpaceSwitchConfirmation)
            assertFalse("Call disconnected before switch", f.controller.voiceCallSnapshot.isActive)
            assertFalse("Camera turned off on disconnect", voiceMedia.cameraEnabled)
            assertEquals(orgSharedAcme.id, (f.controller.workspace as WorkspaceViewState.Loaded).snapshot.organisationId)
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
}
