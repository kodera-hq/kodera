package io.kodera.android.session

import io.kodera.android.DevelopmentBuild
import io.kodera.android.auth.ConnectionPolicy
import io.kodera.android.auth.SessionStorage
import io.kodera.android.auth.url
import io.kodera.android.client.AuthorizationBackend
import io.kodera.android.client.BlockedMembersPage
import io.kodera.android.client.CoreSafetyClient
import io.kodera.android.client.FreshToken
import io.kodera.android.client.InMemoryTokenStore
import io.kodera.android.client.KoderaSignInService
import io.kodera.android.client.MatrixHttpReply
import io.kodera.android.client.MatrixHttpStub
import io.kodera.android.client.MatrixRoomClient
import io.kodera.android.client.MatrixSessionExchangeClient
import io.kodera.android.client.MeOutcome
import io.kodera.android.client.MemberOrganisation
import io.kodera.android.client.MemberProfile
import io.kodera.android.client.PersistedMatrixSession
import io.kodera.android.client.RoomAccessOutcome
import io.kodera.android.client.RoomGrant
import io.kodera.android.client.RustSessionVault
import io.kodera.android.client.SafetyOutcome
import io.kodera.android.client.SessionFence
import io.kodera.android.client.SessionKeys
import io.kodera.android.client.SessionVaultBinding
import io.kodera.android.client.SignInConfiguration
import io.kodera.android.client.SignOutIntentStore
import io.kodera.android.client.StoredGrant
import io.kodera.android.client.TokenStoreException
import io.kodera.android.client.VoiceCallGrantProvider
import io.kodera.android.client.VoiceCallProblem
import io.kodera.android.client.VoiceCameraFacing
import io.kodera.android.client.VoiceCameraState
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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class VoiceSessionLifecycleTests {

    private val orgA = "11111111-1111-4111-8111-111111111111"
    private val orgB = "22222222-2222-4222-8222-222222222222"
    private val textChan = WorkspaceChannel(
        id = "33333333-3333-4333-8333-333333333333",
        kind = ChannelKind.TEXT,
        name = "General",
        templateKey = null,
        topic = "",
        lifecycle = WorkspaceChannelLifecycle.ACTIVE,
        roomState = ChannelRoomState.READY,
        isConfidential = false,
    )
    private val voiceChan = WorkspaceChannel(
        id = "44444444-4444-4444-8444-444444444444",
        kind = ChannelKind.AUDIO,
        name = "Office Hours",
        templateKey = null,
        topic = "",
        lifecycle = WorkspaceChannelLifecycle.ACTIVE,
        roomState = ChannelRoomState.READY,
        isConfidential = false,
    )
    private val secretVoiceChan = WorkspaceChannel(
        id = "55555555-5555-4555-8555-555555555555",
        kind = ChannelKind.AUDIO,
        name = "Secret Voice",
        templateKey = null,
        topic = "",
        lifecycle = WorkspaceChannelLifecycle.ACTIVE,
        roomState = ChannelRoomState.READY,
        isConfidential = true,
    )

    private val noBlocks: (CoreSafetyClient, String, String?, Int) -> SafetyOutcome<BlockedMembersPage> =
        { _, _, _, _ -> SafetyOutcome.Accepted(BlockedMembersPage(emptyList(), false, null)) }

    private fun waitUntil(timeoutMs: Long = 2_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue("Condition did not settle within ${timeoutMs}ms", predicate())
    }

    private class RecordingVoiceMediaEngine : VoiceMediaEngine {
        val connectCalls = AtomicInteger(0)
        val disconnectCalls = AtomicInteger(0)
        val lastGrant = AtomicReference<RoomGrant?>(null)
        @Volatile var cameraEnabled = false
        @Volatile var videoSubscriptionsPaused = false

        override fun connect(
            grant: RoomGrant,
            publishMicrophone: Boolean,
            callbacks: VoiceMediaCallbacks,
        ): VoiceMediaConnectResult {
            connectCalls.incrementAndGet()
            lastGrant.set(grant)
            return VoiceMediaConnectResult(handle = Any(), microphonePublished = publishMicrophone)
        }

        override fun setMicrophoneEnabled(handle: Any, enabled: Boolean) = true
        override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
        override fun setCameraEnabled(handle: Any, enabled: Boolean, facing: VoiceCameraFacing): Boolean {
            cameraEnabled = enabled
            return true
        }
        override fun setVideoSubscriptionsPaused(handle: Any, paused: Boolean) {
            videoSubscriptionsPaused = paused
        }
        override fun disconnect(handle: Any) {
            disconnectCalls.incrementAndGet()
        }
    }

    private fun testBackend(subject: String = "member-sub") = object : AuthorizationBackend {
        override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration) =
            StoredGrant(issuer.issuer, "grant", subject = subject)

        override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) = FreshToken("token", grant)
        override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
    }

    private fun testProfile() = MemberProfile(
        "66666666-6666-4666-8666-666666666666",
        "member@kodera.test",
        "Member",
        listOf(
            MemberOrganisation(orgA, "acme-sa", "Acme", "acme-sa", "member", "active"),
            MemberOrganisation(orgB, "beta-sa", "Beta", "acme-sa", "member", "active"),
        ),
    )

    private fun testWorkspace(orgId: String, channels: List<WorkspaceChannel>) = WorkspaceSnapshot(
        organisationId = orgId,
        state = WorkspaceState.INITIALISED,
        setup = WorkspaceSetup(WorkspaceSetupState.READY, null),
        canInitialise = false,
        id = "77777777-7777-4777-8777-777777777777",
        categories = emptyList(),
        uncategorisedChannels = channels,
    )

    private fun aesSessionKeys(): SessionKeys {
        val secretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return object : SessionKeys {
            override fun existing(): SecretKey? = secretKey
            override fun getOrCreate(): SecretKey = secretKey
            override fun destroy() = Unit
        }
    }

    @Test
    fun appOwnedVoiceSessionSurvivesChannelSwitchesAndDisconnectsOnWorkspaceSwitchAndClose() {
        val issuer = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/acme-sa")
        val coreOrigin = url(ConnectionPolicy.HTTPS, "core.kodera.test")
        val client = "test-client"
        val config = SignInConfiguration(client, setOf(url(ConnectionPolicy.HTTPS, "auth.kodera.test")), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, InMemoryTokenStore(), testBackend())
        val direct = Executor { it.run() }
        val fakeEngine = RecordingVoiceMediaEngine()
        val workspaceA = testWorkspace(orgA, listOf(textChan, voiceChan, secretVoiceChan))
        val workspaceB = testWorkspace(orgB, emptyList())

        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null),
            backend = null,
            service = service,
            main = direct,
            onMainThread = { true },
            workers = direct,
            fetchMember = { MeOutcome.Member(testProfile()) },
            fetchWorkspace = { _, id -> WorkspaceOutcome.Loaded(if (id == orgA) workspaceA else workspaceB) },
            requestListBlocks = noBlocks,
            conversationTransportFactory = { _, _, _, _, _, _ -> ConversationCallTransport() },
            voiceMediaEngine = fakeEngine,
            voiceGrantProvider = VoiceCallGrantProvider {
                RoomAccessOutcome.Granted(RoomGrant("wss://acme-sa.kodera.test", "ephemeral-jwt", listenOnly = false))
            },
        )

        controller.onForeground()
        controller.selectOrganisation(organisationId = orgA)
        assertTrue(controller.enter(service.signInAccepted(issuer), refreshFirst = false))

        // Confidential voice channel is refused fail-closed without connecting media.
        controller.enterVoiceChannel(secretVoiceChan, orgA)
        assertEquals(0, fakeEngine.connectCalls.get())
        assertEquals(VoiceSessionPhase.ENDED, controller.voiceCallSnapshot.phase)
        assertEquals(VoiceCallProblem.CONFIDENTIAL_UNAVAILABLE, controller.voiceCallSnapshot.problem)

        // Ordinary voice channel joins cleanly.
        controller.enterVoiceChannel(voiceChan, orgA)
        waitUntil { controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED }
        assertEquals(1, fakeEngine.connectCalls.get())
        assertTrue(controller.voiceCallSnapshot.isActive)

        // Opening and closing text channels does NOT tear down the active voice call!
        controller.openChannel(textChan, orgA)
        assertEquals(VoiceSessionPhase.CONNECTED, controller.voiceCallSnapshot.phase)
        assertEquals(0, fakeEngine.disconnectCalls.get())
        controller.closeChannel()
        assertEquals(VoiceSessionPhase.CONNECTED, controller.voiceCallSnapshot.phase)
        assertEquals(0, fakeEngine.disconnectCalls.get())

        // Backgrounding the Activity does NOT tear down the active voice call!
        controller.pauseMainActivity(isChangingConfigurations = false)
        controller.stopMainActivity(isChangingConfigurations = false)
        assertEquals(VoiceSessionPhase.CONNECTED, controller.voiceCallSnapshot.phase)
        assertEquals(0, fakeEngine.disconnectCalls.get())

        // Switching organisation disconnects the active voice call cleanly.
        controller.resumeMainActivity()
        controller.selectOrganisation(orgB, "beta-sa")
        waitUntil { fakeEngine.disconnectCalls.get() >= 1 }
        assertFalse(controller.voiceCallSnapshot.isActive)
        assertEquals(VoiceSessionPhase.IDLE, controller.voiceCallSnapshot.phase)

        controller.close()
    }

    @Test
    fun productionVoiceGrantResolutionDoesNotInvalidateActiveSessionFence() {
        val tempDir = Files.createTempDirectory("voice-fence-test").toFile()
        try {
            val issuer = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/acme-sa")
            val coreOrigin = url(ConnectionPolicy.HTTPS, "core.kodera.test")
            val client = "test-client"
            val config = SignInConfiguration(client, setOf(url(ConnectionPolicy.HTTPS, "auth.kodera.test")), LoopbackPolicy.REFUSE)
            val service = KoderaSignInService(config, InMemoryTokenStore(), testBackend(subject = "member-sub"))
            val direct = Executor { it.run() }
            val fakeEngine = RecordingVoiceMediaEngine()
            val keys = aesSessionKeys()
            val vault = RustSessionVault(File(tempDir, "vault-v2"), { keys }, File(tempDir, "vault.bin"), keys)

            val serverName = "acme-sa.kodera.test"
            val homeserverOrigin = url(ConnectionPolicy.HTTPS, serverName)
            val userId = "@member-sub:$serverName"
            val persisted = PersistedMatrixSession(
                homeserverOrigin = homeserverOrigin,
                serverName = serverName,
                userId = userId,
                deviceId = "KDRDEV1",
                accessToken = "syt_valid_voice_matrix_token",
                refreshToken = "syr_valid_refresh",
            )

            val stub = MatrixHttpStub { req ->
                when {
                    req.url.contains("/directory/room/") -> MatrixHttpReply(
                        200,
                        """{"room_id":"!audio444:$serverName"}""".toByteArray(),
                    )
                    req.url.contains("/join/") -> MatrixHttpReply(
                        200,
                        """{"room_id":"!audio444:$serverName"}""".toByteArray(),
                    )
                    req.url.endsWith("/_kodera/rooms/token") -> MatrixHttpReply(
                        200,
                        """{"url":"wss://livekit.$serverName","token":"lk-prod-jwt","listen_only":false}""".toByteArray(),
                    )
                    else -> MatrixHttpReply(404, """{"errcode":"M_NOT_FOUND"}""".toByteArray())
                }
            }

            var observedConversationFence: SessionFence? = null
            val workspaceA = testWorkspace(orgA, listOf(textChan, voiceChan))
            val controller = SessionController(
                deployment = Deployment(null, config, coreOrigin, null),
                backend = null,
                service = service,
                main = direct,
                onMainThread = { true },
                workers = direct,
                fetchMember = { MeOutcome.Member(testProfile()) },
                fetchWorkspace = { _, _ -> WorkspaceOutcome.Loaded(workspaceA) },
                requestListBlocks = noBlocks,
                rustSessionVault = vault,
                sessionStateDir = tempDir,
                matrixHttpStub = stub,
                conversationTransportFactory = { _, _, _, _, _, fence ->
                    observedConversationFence = fence
                    ConversationCallTransport()
                },
                voiceMediaEngine = fakeEngine,
            )

            controller.onForeground()
            controller.selectOrganisation(organisationId = orgA)
            assertTrue(controller.enter(service.signInAccepted(issuer), refreshFirst = false))

            // Seed sealed Matrix session in the vault under the controller's device ID.
            val deviceIdFile = SessionStorage.vaultDeviceIdFile(tempDir)
            deviceIdFile.parentFile?.mkdirs()
            val deviceId = if (deviceIdFile.exists()) deviceIdFile.readText().trim() else {
                val created = "01935800-0000-7000-8000-000000000042"
                deviceIdFile.writeText(created)
                created
            }
            val binding = SessionVaultBinding(issuer, VaultAccount(serverName, userId), orgA, deviceId)
            vault.sealIfActive(persisted.encodeVaultBytes(), binding) { true }

            // Open a text channel first so its conversationFence is attached to activeSessionFence.
            controller.openChannel(textChan, orgA)
            val convFence = checkNotNull(observedConversationFence)
            assertFalse(convFence.isInvalidated)

            // Join voice using the REAL production resolveAndFetchVoiceGrant path (no voiceGrantProvider override).
            controller.enterVoiceChannel(voiceChan, orgA)
            waitUntil { controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED }
            assertEquals("wss://livekit.$serverName", fakeEngine.lastGrant.get()?.url)

            // P1 #3 regression check: MatrixRoomClient.close() inside voice grant resolution MUST NOT
            // invalidate the shared activeSessionFence or break open conversations!
            assertFalse(
                "Voice grant resolution must use a dedicated child fence and never invalidate activeSessionFence",
                convFence.isInvalidated,
            )

            controller.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun liveConfidentialityTransitionOnWorkspaceRefreshDisconnectsActiveVoiceCall() {
        val issuer = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/acme-sa")
        val coreOrigin = url(ConnectionPolicy.HTTPS, "core.kodera.test")
        val client = "test-client"
        val config = SignInConfiguration(client, setOf(url(ConnectionPolicy.HTTPS, "auth.kodera.test")), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, InMemoryTokenStore(), testBackend())
        val direct = Executor { it.run() }
        val fakeEngine = RecordingVoiceMediaEngine()
        var voiceNowConfidential = false

        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null),
            backend = null,
            service = service,
            main = direct,
            onMainThread = { true },
            workers = direct,
            fetchMember = { MeOutcome.Member(testProfile()) },
            fetchWorkspace = { _, _ ->
                WorkspaceOutcome.Loaded(
                    testWorkspace(orgA, listOf(textChan, voiceChan.copy(isConfidential = voiceNowConfidential)))
                )
            },
            requestListBlocks = noBlocks,
            conversationTransportFactory = { _, _, _, _, _, _ -> ConversationCallTransport() },
            voiceMediaEngine = fakeEngine,
            voiceGrantProvider = VoiceCallGrantProvider {
                RoomAccessOutcome.Granted(RoomGrant("wss://acme-sa.kodera.test", "ephemeral-jwt", listenOnly = false))
            },
        )

        controller.onForeground()
        controller.selectOrganisation(organisationId = orgA)
        assertTrue(controller.enter(service.signInAccepted(issuer), refreshFirst = false))

        controller.enterVoiceChannel(voiceChan, orgA)
        waitUntil { controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED }
        assertTrue(controller.voiceCallSnapshot.isActive)

        // Channel transitions to confidential on workspace refresh -> active voice call must disconnect immediately!
        voiceNowConfidential = true
        controller.retryWorkspace()
        waitUntil {
            controller.voiceCallSnapshot.phase == VoiceSessionPhase.ENDED &&
                fakeEngine.disconnectCalls.get() >= 1
        }
        assertEquals(VoiceCallProblem.CONFIDENTIAL_UNAVAILABLE, controller.voiceCallSnapshot.problem)
        assertFalse(controller.voiceCallSnapshot.isActive)

        controller.close()
    }

    @Test
    fun workspaceSignOutAndFullSignOutDisconnectActiveVoiceCall() {
        val tempDir = Files.createTempDirectory("voice-signout-test").toFile()
        try {
            val issuer = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/acme-sa")
            val coreOrigin = url(ConnectionPolicy.HTTPS, "core.kodera.test")
            val client = "test-client"
            val config = SignInConfiguration(client, setOf(url(ConnectionPolicy.HTTPS, "auth.kodera.test")), LoopbackPolicy.REFUSE)
            val service = KoderaSignInService(config, InMemoryTokenStore(), testBackend(subject = "member-sub"))
            val direct = Executor { it.run() }
            val fakeEngine = RecordingVoiceMediaEngine()
            val keys = aesSessionKeys()
            val vault = RustSessionVault(File(tempDir, "vault-v2"), { keys }, File(tempDir, "vault.bin"), keys)
            val exchangeClient = MatrixSessionExchangeClient()
            val intents = SignOutIntentStore(File(tempDir, "intents"), keys, exchangeClient)
            val workspaceA = testWorkspace(orgA, listOf(textChan, voiceChan))

            val controller = SessionController(
                deployment = Deployment(null, config, coreOrigin, null),
                backend = null,
                service = service,
                main = direct,
                onMainThread = { true },
                workers = direct,
                fetchMember = { MeOutcome.Member(testProfile()) },
                fetchWorkspace = { _, _ -> WorkspaceOutcome.Loaded(workspaceA) },
                requestListBlocks = noBlocks,
                rustSessionVault = vault,
                sessionStateDir = tempDir,
                signOutIntents = intents,
                conversationTransportFactory = { _, _, _, _, _, _ -> ConversationCallTransport() },
                voiceMediaEngine = fakeEngine,
                voiceGrantProvider = VoiceCallGrantProvider {
                    RoomAccessOutcome.Granted(RoomGrant("wss://acme-sa.kodera.test", "ephemeral-jwt", listenOnly = false))
                },
            )

            controller.onForeground()
            controller.selectOrganisation(organisationId = orgA)
            assertTrue(controller.enter(service.signInAccepted(issuer), refreshFirst = false))

            // 1. Workspace sign-out tears down active voice call cleanly.
            controller.enterVoiceChannel(voiceChan, orgA)
            waitUntil { controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED }
            controller.signOutWorkspace(orgA)
            waitUntil {
                controller.voiceCallSnapshot.phase == VoiceSessionPhase.IDLE &&
                    fakeEngine.disconnectCalls.get() >= 1
            }

            // 2. Full sign-out also tears down active voice call cleanly.
            controller.enterVoiceChannel(voiceChan, orgA)
            waitUntil { controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED }
            val disconnectsBeforeSignOut = fakeEngine.disconnectCalls.get()
            controller.signOut()
            waitUntil {
                controller.voiceCallSnapshot.phase == VoiceSessionPhase.IDLE &&
                    fakeEngine.disconnectCalls.get() > disconnectsBeforeSignOut
            }

            controller.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun coldStartBootstrapUsesSeparateFenceSoGrantFetchSucceeds() {
        val tempDir = Files.createTempDirectory("voice-cold-bootstrap").toFile()
        try {
            val issuer = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/acme-sa")
            val coreOrigin = url(ConnectionPolicy.HTTPS, "core.kodera.test")
            val client = "test-client"
            val config = SignInConfiguration(client, setOf(url(ConnectionPolicy.HTTPS, "auth.kodera.test")), LoopbackPolicy.REFUSE)
            val service = KoderaSignInService(config, InMemoryTokenStore(), testBackend(subject = "member-sub"))
            val direct = Executor { it.run() }
            val fakeEngine = RecordingVoiceMediaEngine()
            val keys = aesSessionKeys()
            val vault = RustSessionVault(File(tempDir, "vault-v2"), { keys }, File(tempDir, "vault.bin"), keys)

            val serverName = "acme-sa.kodera.test"
            val ssoCalls = AtomicInteger(0)
            val grantCalls = AtomicInteger(0)

            val stub = MatrixHttpStub { req ->
                val path = java.net.URI(req.url).path
                when {
                    path == "/.well-known/matrix/client" -> MatrixHttpReply(404)
                    path == "/_matrix/client/v3/login" -> MatrixHttpReply(
                        200,
                        """{"user_id":"@member-sub:$serverName","access_token":"syt_cold_boot","refresh_token":"syr_cold_boot","device_id":"KDRCOLD1"}""".toByteArray(),
                    )
                    path.startsWith("/_matrix/client/v3/directory/room/") -> MatrixHttpReply(
                        200,
                        """{"room_id":"!cold444:$serverName"}""".toByteArray(),
                    )
                    path.startsWith("/_matrix/client/v3/rooms/") && path.endsWith("/join") -> MatrixHttpReply(
                        200,
                        """{"room_id":"!cold444:$serverName"}""".toByteArray(),
                    )
                    path == "/_matrix/client/v3/sync" -> MatrixHttpReply(
                        200,
                        """{"next_batch":"s_cold_1","rooms":{"join":{"!cold444:$serverName":{"state":{"events":[]},"timeline":{"events":[]}}}}}""".toByteArray(),
                    )
                    path == "/_kodera/rooms/token" -> {
                        grantCalls.incrementAndGet()
                        MatrixHttpReply(
                            200,
                            """{"url":"wss://livekit.$serverName","token":"lk-cold-jwt","listen_only":false}""".toByteArray(),
                        )
                    }
                    else -> MatrixHttpReply(404, """{"errcode":"M_NOT_FOUND"}""".toByteArray())
                }
            }

            val workspaceA = testWorkspace(orgA, listOf(textChan, voiceChan))
            val controller = SessionController(
                deployment = Deployment(null, config, coreOrigin, null),
                backend = null,
                service = service,
                main = direct,
                onMainThread = { true },
                workers = direct,
                fetchMember = { MeOutcome.Member(testProfile()) },
                fetchWorkspace = { _, _ -> WorkspaceOutcome.Loaded(workspaceA) },
                requestListBlocks = noBlocks,
                rustSessionVault = vault,
                sessionStateDir = tempDir,
                matrixSsoAuthorizer = { ssoReq ->
                    ssoCalls.incrementAndGet()
                    MatrixRoomClient.consumeSsoCallbackUri(
                        "${ssoReq.callbackUri}&loginToken=sso_tok_voice_cold",
                        ssoReq.state,
                        DevelopmentBuild.loopback,
                    )
                },
                matrixHttpStub = stub,
                voiceMediaEngine = fakeEngine,
            )

            controller.onForeground()
            controller.selectOrganisation(organisationId = orgA)
            assertTrue(controller.enter(service.signInAccepted(issuer), refreshFirst = false))

            // Cold start with empty vault: bootstrapTransport runs and closes its own bootstrapFence,
            // leaving voiceFence valid for RoomAccessClient.fetchGrant!
            controller.enterVoiceChannel(voiceChan, orgA)
            waitUntil { controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED }
            assertEquals("Expected cold-start SSO bootstrap to run once", 1, ssoCalls.get())
            assertEquals("Expected room grant request to succeed after bootstrap close", 1, grantCalls.get())
            assertEquals("wss://livekit.$serverName", fakeEngine.lastGrant.get()?.url)

            controller.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun refresh401VaultSealFailureFailsClosedWithoutPublishingUnsealedCredentials() {
        val tempDir = Files.createTempDirectory("voice-seal-fail").toFile()
        try {
            val issuer = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/acme-sa")
            val coreOrigin = url(ConnectionPolicy.HTTPS, "core.kodera.test")
            val client = "test-client"
            val config = SignInConfiguration(client, setOf(url(ConnectionPolicy.HTTPS, "auth.kodera.test")), LoopbackPolicy.REFUSE)
            val service = KoderaSignInService(config, InMemoryTokenStore(), testBackend(subject = "member-sub"))
            val direct = Executor { it.run() }
            val fakeEngine = RecordingVoiceMediaEngine()

            val secretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            var failOnSeal = false
            val flakyKeys = object : SessionKeys {
                override fun existing(): SecretKey? {
                    if (failOnSeal) throw TokenStoreException("vault seal refused")
                    return secretKey
                }
                override fun getOrCreate(): SecretKey {
                    if (failOnSeal) throw TokenStoreException("vault seal refused")
                    return secretKey
                }
                override fun destroy() = Unit
            }
            val vault = RustSessionVault(File(tempDir, "vault-v2"), { flakyKeys }, File(tempDir, "vault.bin"), flakyKeys)

            val serverName = "acme-sa.kodera.test"
            val homeserverOrigin = url(ConnectionPolicy.HTTPS, serverName)
            val userId = "@member-sub:$serverName"
            val persisted = PersistedMatrixSession(
                homeserverOrigin = homeserverOrigin,
                serverName = serverName,
                userId = userId,
                deviceId = "KDRSEAL1",
                accessToken = "syt_expired_token",
                refreshToken = "syr_old_refresh",
            )

            val grantAuthHeaders = java.util.concurrent.CopyOnWriteArrayList<String>()
            val stub = MatrixHttpStub { req ->
                val path = java.net.URI(req.url).path
                when {
                    path.startsWith("/_matrix/client/v3/directory/room/") -> MatrixHttpReply(
                        200,
                        """{"room_id":"!audio444:$serverName"}""".toByteArray(),
                    )
                    path.startsWith("/_matrix/client/v3/rooms/") && path.endsWith("/join") -> MatrixHttpReply(
                        200,
                        """{"room_id":"!audio444:$serverName"}""".toByteArray(),
                    )
                    path == "/_matrix/client/v3/refresh" -> {
                        // Flip vault failure right before sealIntoVault persists rotated credentials!
                        failOnSeal = true
                        MatrixHttpReply(
                            200,
                            """{"access_token":"syt_rotated_unsealed","refresh_token":"syr_rotated_unsealed"}""".toByteArray(),
                        )
                    }
                    path == "/_kodera/rooms/token" -> {
                        grantAuthHeaders += (req.authorizationHeader ?: "")
                        if (req.authorizationHeader == "Bearer syt_expired_token") {
                            MatrixHttpReply(401, """{"errcode":"M_UNKNOWN_TOKEN"}""".toByteArray())
                        } else {
                            MatrixHttpReply(
                                200,
                                """{"url":"wss://livekit.$serverName","token":"lk-should-not-happen","listen_only":false}""".toByteArray(),
                            )
                        }
                    }
                    else -> MatrixHttpReply(404)
                }
            }

            val workspaceA = testWorkspace(orgA, listOf(textChan, voiceChan))
            val controller = SessionController(
                deployment = Deployment(null, config, coreOrigin, null),
                backend = null,
                service = service,
                main = direct,
                onMainThread = { true },
                workers = direct,
                fetchMember = { MeOutcome.Member(testProfile()) },
                fetchWorkspace = { _, _ -> WorkspaceOutcome.Loaded(workspaceA) },
                requestListBlocks = noBlocks,
                rustSessionVault = vault,
                sessionStateDir = tempDir,
                matrixHttpStub = stub,
                voiceMediaEngine = fakeEngine,
            )

            controller.onForeground()
            controller.selectOrganisation(organisationId = orgA)
            assertTrue(controller.enter(service.signInAccepted(issuer), refreshFirst = false))

            val deviceIdFile = SessionStorage.vaultDeviceIdFile(tempDir)
            deviceIdFile.parentFile?.mkdirs()
            val deviceId = "01935800-0000-7000-8000-000000000043"
            deviceIdFile.writeText(deviceId)
            val binding = SessionVaultBinding(issuer, VaultAccount(serverName, userId), orgA, deviceId)
            vault.sealIfActive(persisted.encodeVaultBytes(), binding) { true }

            // Vault open succeeds -> 401 -> refresh returns rotated tokens -> vault seal throws -> must fail closed!
            controller.enterVoiceChannel(voiceChan, orgA)
            waitUntil { controller.voiceCallSnapshot.phase == VoiceSessionPhase.ENDED }
            assertEquals(VoiceCallProblem.UNAVAILABLE, controller.voiceCallSnapshot.problem)
            assertEquals(0, fakeEngine.connectCalls.get())
            assertFalse(
                "Unsealed rotated access token must NEVER be sent to /_kodera/rooms/token",
                grantAuthHeaders.any { it.contains("syt_rotated_unsealed") },
            )

            controller.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun refresh401WithConfiguredVaultAndMissingBindingFailsClosed() {
        val tempDir = Files.createTempDirectory("voice-missing-binding").toFile()
        try {
            val issuer = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/acme-sa")
            val coreOrigin = url(ConnectionPolicy.HTTPS, "core.kodera.test")
            val client = "test-client"
            val config = SignInConfiguration(client, setOf(url(ConnectionPolicy.HTTPS, "auth.kodera.test")), LoopbackPolicy.REFUSE)
            val service = KoderaSignInService(config, InMemoryTokenStore(), testBackend(subject = "member-sub"))
            val direct = Executor { it.run() }
            val fakeEngine = RecordingVoiceMediaEngine()
            val keys = aesSessionKeys()
            val vault = RustSessionVault(File(tempDir, "vault-v2"), { keys }, File(tempDir, "vault.bin"), keys)

            val serverName = "acme-sa.kodera.test"
            val homeserverOrigin = url(ConnectionPolicy.HTTPS, serverName)
            val userId = "@member-sub:$serverName"
            val persisted = PersistedMatrixSession(
                homeserverOrigin = homeserverOrigin,
                serverName = serverName,
                userId = userId,
                deviceId = "KDRBIND1",
                accessToken = "syt_initial_valid",
                refreshToken = "syr_initial_refresh",
            )

            var return401OnGrant = false
            val grantAuthHeaders = java.util.concurrent.CopyOnWriteArrayList<String>()
            val stub = MatrixHttpStub { req ->
                val path = java.net.URI(req.url).path
                when {
                    path.startsWith("/_matrix/client/v3/directory/room/") -> MatrixHttpReply(
                        200,
                        """{"room_id":"!audio444:$serverName"}""".toByteArray(),
                    )
                    path.startsWith("/_matrix/client/v3/rooms/") && path.endsWith("/join") -> MatrixHttpReply(
                        200,
                        """{"room_id":"!audio444:$serverName"}""".toByteArray(),
                    )
                    path == "/_matrix/client/v3/refresh" -> MatrixHttpReply(
                        200,
                        """{"access_token":"syt_rotated_nobinding","refresh_token":"syr_rotated_nobinding"}""".toByteArray(),
                    )
                    path == "/_kodera/rooms/token" -> {
                        grantAuthHeaders += (req.authorizationHeader ?: "")
                        if (return401OnGrant && req.authorizationHeader == "Bearer syt_initial_valid") {
                            MatrixHttpReply(401, """{"errcode":"M_UNKNOWN_TOKEN"}""".toByteArray())
                        } else {
                            MatrixHttpReply(
                                200,
                                """{"url":"wss://livekit.$serverName","token":"lk-ok","listen_only":false}""".toByteArray(),
                            )
                        }
                    }
                    else -> MatrixHttpReply(404)
                }
            }

            val workspaceA = testWorkspace(orgA, listOf(textChan, voiceChan))
            val controller = SessionController(
                deployment = Deployment(null, config, coreOrigin, null),
                backend = null,
                service = service,
                main = direct,
                onMainThread = { true },
                workers = direct,
                fetchMember = { MeOutcome.Member(testProfile()) },
                fetchWorkspace = { _, _ -> WorkspaceOutcome.Loaded(workspaceA) },
                requestListBlocks = noBlocks,
                rustSessionVault = vault,
                sessionStateDir = tempDir,
                matrixHttpStub = stub,
                voiceMediaEngine = fakeEngine,
            )

            controller.onForeground()
            controller.selectOrganisation(organisationId = orgA)
            assertTrue(controller.enter(service.signInAccepted(issuer), refreshFirst = false))

            val deviceIdFile = SessionStorage.vaultDeviceIdFile(tempDir)
            deviceIdFile.parentFile?.mkdirs()
            val deviceId = "01935800-0000-7000-8000-000000000044"
            deviceIdFile.writeText(deviceId)
            val binding = SessionVaultBinding(issuer, VaultAccount(serverName, userId), orgA, deviceId)
            vault.sealIfActive(persisted.encodeVaultBytes(), binding) { true }

            // Warm join populates in-memory activeMatrixSession.
            controller.enterVoiceChannel(voiceChan, orgA)
            waitUntil { controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED }
            controller.leaveVoiceChannel()
            waitUntil { controller.voiceCallSnapshot.phase == VoiceSessionPhase.IDLE }

            // Corrupt device-ID file into a directory so loadOrCreateVaultDeviceId throws and vaultBinding() returns null!
            assertTrue(deviceIdFile.delete())
            assertTrue(deviceIdFile.mkdirs())
            return401OnGrant = true

            // Second join hits 401 -> refresh runs while vault != null && binding == null -> MUST fail closed!
            controller.enterVoiceChannel(voiceChan, orgA)
            waitUntil { controller.voiceCallSnapshot.phase == VoiceSessionPhase.ENDED }
            assertEquals(VoiceCallProblem.UNAVAILABLE, controller.voiceCallSnapshot.problem)
            assertEquals("Must not connect media after missing-binding refresh failure", 1, fakeEngine.connectCalls.get())
            assertFalse(
                "Unsealed rotated token must NEVER be sent when vaultBinding() is null",
                grantAuthHeaders.any { it.contains("syt_rotated_nobinding") },
            )

            controller.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun activityStopOutsidePipTurnsLocalCameraOffWhileConfigChangeAndPipPreserveIt() {
        val issuer = url(ConnectionPolicy.HTTPS, "auth.kodera.test/realms/acme-sa")
        val coreOrigin = url(ConnectionPolicy.HTTPS, "core.kodera.test")
        val client = "test-client"
        val config = SignInConfiguration(client, setOf(url(ConnectionPolicy.HTTPS, "auth.kodera.test")), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, InMemoryTokenStore(), testBackend())
        val direct = Executor { it.run() }
        val fakeEngine = RecordingVoiceMediaEngine()
        val workspaceA = testWorkspace(orgA, listOf(textChan, voiceChan))
        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null),
            backend = null,
            service = service,
            main = direct,
            onMainThread = { true },
            workers = direct,
            fetchMember = { MeOutcome.Member(testProfile()) },
            fetchWorkspace = { _, _ -> WorkspaceOutcome.Loaded(workspaceA) },
            requestListBlocks = noBlocks,
            voiceMediaEngine = fakeEngine,
            voiceGrantProvider = VoiceCallGrantProvider {
                RoomAccessOutcome.Granted(RoomGrant("wss://acme-sa.kodera.test", "ephemeral-jwt", listenOnly = false))
            },
        )

        controller.onForeground()
        controller.selectOrganisation(organisationId = orgA)
        assertTrue(controller.enter(service.signInAccepted(issuer), refreshFirst = false))

        controller.enterVoiceChannel(voiceChan, orgA)
        waitUntil { controller.voiceCallSnapshot.phase == VoiceSessionPhase.CONNECTED }
        controller.setVoiceCameraEnabled(true)
        waitUntil { controller.voiceCallSnapshot.cameraState == VoiceCameraState.ON }
        assertTrue(fakeEngine.cameraEnabled)

        // Configuration change (rotation) preserves camera & video subscriptions
        controller.handleActivityStopped(isChangingConfigurations = true, isInPictureInPictureMode = false)
        assertEquals(VoiceCameraState.ON, controller.voiceCallSnapshot.cameraState)
        assertTrue(fakeEngine.cameraEnabled)
        assertFalse(fakeEngine.videoSubscriptionsPaused)

        // Stopping inside Picture-in-Picture preserves active call & remote video subscriptions
        controller.handleActivityStopped(isChangingConfigurations = false, isInPictureInPictureMode = true)
        assertEquals(VoiceSessionPhase.CONNECTED, controller.voiceCallSnapshot.phase)
        assertFalse(fakeEngine.videoSubscriptionsPaused)

        // Expanding PiP back to foreground (STARTED) preserves camera & requests sheet expansion
        assertTrue(controller.handlePipModeExited(isAtLeastStarted = true))
        assertEquals(VoiceCameraState.ON, controller.voiceCallSnapshot.cameraState)
        assertTrue(fakeEngine.cameraEnabled)
        assertFalse(fakeEngine.videoSubscriptionsPaused)

        // Real Android PiP dismissal sequence: onStop fires while isInPictureInPictureMode == true,
        // THEN onPictureInPictureModeChanged(false) fires in CREATED (!isAtLeastStarted).
        // Must turn local camera OFF and pause remote video subscriptions!
        controller.handleActivityStopped(isChangingConfigurations = false, isInPictureInPictureMode = true)
        assertFalse(controller.handlePipModeExited(isAtLeastStarted = false))
        waitUntil {
            controller.voiceCallSnapshot.cameraState == VoiceCameraState.OFF &&
                !fakeEngine.cameraEnabled &&
                fakeEngine.videoSubscriptionsPaused
        }
        assertFalse("Camera must stop when PiP is dismissed", fakeEngine.cameraEnabled)
        assertTrue("Remote video subscriptions must pause when PiP is dismissed", fakeEngine.videoSubscriptionsPaused)
        assertEquals(VoiceSessionPhase.CONNECTED, controller.voiceCallSnapshot.phase)

        // Re-enable camera on foreground resume, then stop outside PiP (e.g. pressing Home)
        controller.setVoiceVideoSubscriptionsPaused(false)
        controller.setVoiceCameraEnabled(true)
        waitUntil { controller.voiceCallSnapshot.cameraState == VoiceCameraState.ON && fakeEngine.cameraEnabled }

        controller.handleActivityStopped(isChangingConfigurations = false, isInPictureInPictureMode = false)
        waitUntil {
            controller.voiceCallSnapshot.cameraState == VoiceCameraState.OFF &&
                !fakeEngine.cameraEnabled &&
                fakeEngine.videoSubscriptionsPaused
        }
        assertFalse("Camera must stop when backgrounded outside PiP", fakeEngine.cameraEnabled)
        assertTrue("Remote video subscriptions must pause when backgrounded outside PiP", fakeEngine.videoSubscriptionsPaused)
        assertEquals(VoiceSessionPhase.CONNECTED, controller.voiceCallSnapshot.phase)

        controller.close()
    }
}
