package io.kodera.android.push

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.kodera.android.MainActivity
import io.kodera.android.R
import io.kodera.android.app.AppRoute
import io.kodera.android.app.AppRouter
import io.kodera.android.auth.ConnectionPolicy
import io.kodera.android.auth.SessionStorage
import io.kodera.android.auth.url
import io.kodera.android.client.AuthorizationBackend
import io.kodera.android.client.Dec3WakeupPayload
import io.kodera.android.client.FreshToken
import io.kodera.android.client.InMemoryOidcSessionStore
import io.kodera.android.client.KoderaSignInService
import io.kodera.android.client.MatrixPusherRegistration
import io.kodera.android.client.MeOutcome
import io.kodera.android.client.MemberOrganisation
import io.kodera.android.client.MemberProfile
import io.kodera.android.client.NativePushSubscriptionPayload
import io.kodera.android.client.NativePushTransport
import io.kodera.android.client.NativePushValidation
import io.kodera.android.client.PersistedMatrixSession
import io.kodera.android.client.PushCleanupStore
import io.kodera.android.client.RoomAccessOutcome
import io.kodera.android.client.RoomGrant
import io.kodera.android.client.SessionKeys
import io.kodera.android.client.SignInConfiguration
import io.kodera.android.client.StoredGrant
import io.kodera.android.client.VoiceCallGrantProvider
import io.kodera.android.client.VoiceCallTarget
import io.kodera.android.client.VoiceCameraFacing
import io.kodera.android.client.VoiceMediaCallbacks
import io.kodera.android.client.VoiceMediaConnectResult
import io.kodera.android.client.VoiceMediaEngine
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
import io.kodera.android.entry.Deployment
import io.kodera.android.session.PendingCallLeaveAction
import io.kodera.android.session.SessionController
import io.kodera.android.session.WorkspaceViewState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidPushTests {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val issuerOrigin = url(ConnectionPolicy.HTTPS, "auth.kodera.test")
    private val issuerCommunity = "$issuerOrigin/realms/community"
    private val issuerBeta = "$issuerOrigin/realms/beta-sa"
    private val coreOrigin = url(ConnectionPolicy.HTTPS, "core.kodera.test")
    private val orgCommunityId = "11111111-1111-4111-8111-111111111111"
    private val orgBetaId = "33333333-3333-4333-8333-333333333333"
    private val channelGeneralId = "44444444-4444-4444-8444-444444444444"
    private val channelVoiceId = "55555555-5555-4555-8555-555555555555"
    private val roomGeneral = "!roomGeneral:community.kodera.test"
    private val roomConfidential = "!roomSecret:community.kodera.test"
    private val roomBeta = "!roomBeta:beta.kodera.test"
    private val validUpEndpoint = url(ConnectionPolicy.HTTPS, "push.ntfy.example.org/up_tok_123")
    private val validFcmToken = "fcm_valid_token_0123456789_abcdef"

    private class SoftwareKeys : SessionKeys {
        private var key: SecretKey? = null
        override fun existing(): SecretKey? = key
        override fun getOrCreate(): SecretKey =
            key ?: KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }
        override fun destroy() { key = null }
    }

    private class FakeBackend : AuthorizationBackend {
        override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration): StoredGrant =
            StoredGrant(issuer.issuer, "grant-${issuer.realm}", subject = "sub-${issuer.realm}")
        override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) = FreshToken("tok-${grant.state}", grant)
        override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
        override fun authenticatedSubject(grant: StoredGrant): String = "sub-${grant.state}"
    }

    private class FakeVoiceMedia : VoiceMediaEngine {
        val disconnectCalls = AtomicInteger(0)
        override fun connect(grant: RoomGrant, publishMicrophone: Boolean, callbacks: VoiceMediaCallbacks) =
            VoiceMediaConnectResult(handle = Any(), microphonePublished = publishMicrophone)
        override fun setMicrophoneEnabled(handle: Any, enabled: Boolean) = true
        override fun setRemoteAudioPaused(handle: Any, paused: Boolean) = Unit
        override fun setCameraEnabled(handle: Any, enabled: Boolean, facing: VoiceCameraFacing) = true
        override fun disconnect(handle: Any) { disconnectCalls.incrementAndGet() }
    }

    @Test
    fun unifiedPushTransportBindsInstanceTokenRejectsSpoofingAndValidatesEndpointsAndDec3() {
        val root = Files.createTempDirectory("kodera-up-transport").toFile()
        try {
            val stateStore = PushStateStore(SessionStorage.pushStateFile(root), SoftwareKeys())
            val sentBroadcasts = CopyOnWriteArrayList<Intent>()
            val registered = CopyOnWriteArrayList<PushEndpointRegistration>()
            val unregistered = CopyOnWriteArrayList<String>()
            val wakeups = CopyOnWriteArrayList<Dec3WakeupPayload>()

            val transport = UnifiedPushTransport(
                context = context,
                stateStore = stateStore,
                broadcastSender = { sentBroadcasts += it },
                distributorResolver = { listOf("io.heckel.ntfy") },
            )
            transport.start(object : AndroidPushTransportListener {
                override fun onEndpointRegistered(registration: PushEndpointRegistration) { registered += registration }
                override fun onEndpointUnregistered(reason: String?) { unregistered += (reason ?: "") }
                override fun onWakeupReceived(wakeup: Dec3WakeupPayload) { wakeups += wakeup }
            })

            assertTrue(transport.register())
            assertEquals(1, sentBroadcasts.size)
            assertEquals(UnifiedPushTransport.ACTION_DISTRIBUTOR_REGISTER, sentBroadcasts[0].action)
            assertEquals("io.heckel.ntfy", sentBroadcasts[0].`package`)
            val boundToken = sentBroadcasts[0].getStringExtra(UnifiedPushTransport.EXTRA_TOKEN)
            assertNotNull(boundToken)
            assertEquals(boundToken, stateStore.load().unifiedPushInstanceToken)

            // 1. Spoofed broadcast from arbitrary third-party app with WRONG or MISSING token MUST be dropped!
            val spoofedEndpoint = Intent(UnifiedPushTransport.ACTION_NEW_ENDPOINT).apply {
                putExtra(UnifiedPushTransport.EXTRA_TOKEN, "forged_attacker_token")
                putExtra(UnifiedPushTransport.EXTRA_ENDPOINT, validUpEndpoint)
            }
            assertFalse(transport.handleBroadcast(spoofedEndpoint))
            val missingTokenMsg = Intent(UnifiedPushTransport.ACTION_MESSAGE).apply {
                putExtra(UnifiedPushTransport.EXTRA_BYTES_MESSAGE, """{"notification":{"event_id":"${'$'}ev1","room_id":"$roomGeneral"}}""".toByteArray())
            }
            assertFalse(transport.handleBroadcast(missingTokenMsg))
            assertTrue(registered.isEmpty())
            assertTrue(wakeups.isEmpty())

            // 2. Valid token with HTTP / IP-literal / fragment endpoint MUST be rejected fail-closed!
            for (badEndpoint in listOf(
                url("http", "push.ntfy.example.org/up"),
                url(ConnectionPolicy.HTTPS, "127.0.0.1/up"),
                url(ConnectionPolicy.HTTPS, "push.ntfy.example.org/up#frag"),
            )) {
                val badIntent = Intent(UnifiedPushTransport.ACTION_NEW_ENDPOINT).apply {
                    putExtra(UnifiedPushTransport.EXTRA_TOKEN, boundToken)
                    putExtra(UnifiedPushTransport.EXTRA_ENDPOINT, badEndpoint)
                }
                assertFalse("Rejected endpoint $badEndpoint", transport.handleBroadcast(badIntent))
            }
            assertTrue(registered.isEmpty())

            // 3. Valid token + valid HTTPS endpoint -> canonicalized & registered!
            val goodEndpointIntent = Intent(UnifiedPushTransport.ACTION_NEW_ENDPOINT).apply {
                putExtra(UnifiedPushTransport.EXTRA_TOKEN, boundToken)
                putExtra(UnifiedPushTransport.EXTRA_ENDPOINT, url(ConnectionPolicy.HTTPS, "PUSH.NTFY.EXAMPLE.ORG:443/up_tok_123"))
            }
            assertTrue(transport.handleBroadcast(goodEndpointIntent))
            assertEquals(1, registered.size)
            assertEquals(validUpEndpoint, registered[0].pushkey)

            // 4. Valid token + cleartext DEC-3 violation -> DROPPED fail-closed!
            val cleartextMsg = Intent(UnifiedPushTransport.ACTION_MESSAGE).apply {
                putExtra(UnifiedPushTransport.EXTRA_TOKEN, boundToken)
                putExtra(
                    UnifiedPushTransport.EXTRA_BYTES_MESSAGE,
                    """{"notification":{"event_id":"${'$'}ev1","room_id":"$roomGeneral","body":"leaked plaintext"}}""".toByteArray(),
                )
            }
            assertFalse(transport.handleBroadcast(cleartextMsg))
            assertTrue(wakeups.isEmpty())

            // 5. Valid token + strict DEC-3 JSON -> delivered!
            val dec3Msg = Intent(UnifiedPushTransport.ACTION_MESSAGE).apply {
                putExtra(UnifiedPushTransport.EXTRA_TOKEN, boundToken)
                putExtra(
                    UnifiedPushTransport.EXTRA_BYTES_MESSAGE,
                    """{"notification":{"event_id":"${'$'}ev1","room_id":"$roomGeneral","counts":{"unread":2}}}""".toByteArray(),
                )
            }
            assertTrue(transport.handleBroadcast(dec3Msg))
            assertEquals(1, wakeups.size)
            assertEquals("\$ev1", wakeups[0].eventId)
            assertEquals(roomGeneral, wakeups[0].roomId)
            assertEquals(2, wakeups[0].unreadCount)

            // 6. UNREGISTERED clears bound token so replays with old token are dropped!
            val unregIntent = Intent(UnifiedPushTransport.ACTION_UNREGISTERED).apply {
                putExtra(UnifiedPushTransport.EXTRA_TOKEN, boundToken)
            }
            assertTrue(transport.handleBroadcast(unregIntent))
            assertEquals(1, unregistered.size)
            assertNull(stateStore.load().unifiedPushInstanceToken)
            assertFalse("Replayed broadcast after UNREGISTERED must be dropped", transport.handleBroadcast(dec3Msg))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun fcmTokenBridgeSeamDefaultsToNoOpAndValidatesBridgeCallbacksStrictly() {
        val noOpTransport = FcmBridgePushTransport(FcmTokenBridge.NoOp)
        assertFalse(FcmTokenBridge.NoOp.isAvailable)
        assertFalse(noOpTransport.register())

        var tokenCallback: ((String) -> Unit)? = null
        var dataCallback: ((Map<String, String>, Boolean) -> Boolean)? = null
        val customBridge = object : FcmTokenBridge {
            override val isAvailable: Boolean = true
            override fun attachReceiver(
                onToken: (String) -> Unit,
                onDataMessage: (Map<String, String>, Boolean) -> Boolean,
            ) {
                tokenCallback = onToken
                dataCallback = onDataMessage
            }
            override fun requestToken(onResult: (String?) -> Unit) {
                onResult(validFcmToken)
            }
        }
        val registered = CopyOnWriteArrayList<PushEndpointRegistration>()
        val wakeups = CopyOnWriteArrayList<Dec3WakeupPayload>()
        val bridgeTransport = FcmBridgePushTransport(customBridge)
        bridgeTransport.start(object : AndroidPushTransportListener {
            override fun onEndpointRegistered(registration: PushEndpointRegistration) { registered += registration }
            override fun onEndpointUnregistered(reason: String?) = Unit
            override fun onWakeupReceived(wakeup: Dec3WakeupPayload) { wakeups += wakeup }
        })
        assertTrue(bridgeTransport.register())
        assertEquals(1, registered.size)
        assertEquals(NativePushTransport.FCM, registered[0].transport)
        assertEquals(validFcmToken, registered[0].pushkey)

        // Rejects notification block and cleartext keys
        val onData = checkNotNull(dataCallback)
        val onToken = checkNotNull(tokenCallback)
        assertFalse(onData.invoke(mapOf("event_id" to "\$e1", "room_id" to roomGeneral), true))
        assertFalse(onData.invoke(mapOf("event_id" to "\$e1", "room_id" to roomGeneral, "sender" to "Alice"), false))
        assertTrue(wakeups.isEmpty())

        // Accepts strict data-only map
        assertTrue(onData.invoke(mapOf("event_id" to "\$e1", "room_id" to roomGeneral, "unread" to "5"), false))
        assertEquals(1, wakeups.size)
        assertEquals(5, wakeups[0].unreadCount)
        onToken.invoke("short")
        assertEquals("Invalid short token must be ignored", 1, registered.size)
    }

    @Test
    fun notificationDisplayerEnforcesDec3GenericCopyForegroundSuppressionAndExplicitTapIntent() {
        val nm = context.getSystemService(NotificationManager::class.java)
        val shadowNm = Shadows.shadowOf(nm)
        nm.cancelAll()
        val tracker = ForegroundConversationTracker()
        val displayer = PushNotificationDisplayer(
            context = context,
            foregroundTracker = tracker,
            notificationManager = nm,
            sdkIntProvider = { 34 },
            hasPostPermission = { true },
        )

        val ordinaryWakeup = Dec3WakeupPayload(
            eventId = "\$ev_ord",
            roomId = roomGeneral,
            unreadCount = 2,
            source = Dec3WakeupPayload.Source.UNIFIED_PUSH_JSON,
        )
        val ordinaryHint = PushRoomRouteHint(
            organisationId = orgCommunityId,
            channelId = channelGeneralId,
            isConfidential = false,
            isDirect = false,
        )

        // 1. Foreground viewing the exact matching (orgId, channelId/roomId) -> SUPPRESSED!
        tracker.setForeground(true)
        tracker.setActiveConversation(orgCommunityId, channelGeneralId, roomGeneral)
        assertFalse(displayer.displayWakeup(ordinaryWakeup, ordinaryHint))
        assertEquals(0, shadowNm.allNotifications.size)

        // 2. Backgrounded -> posts notification on dedicated VISIBILITY_PRIVATE channel with generic copy & explicit tap intent!
        tracker.setForeground(false)
        assertTrue(displayer.displayWakeup(ordinaryWakeup, ordinaryHint))
        val channel = nm.getNotificationChannel(PushNotificationDisplayer.CHANNEL_ID_MESSAGES)
        assertNotNull(channel)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, channel.importance)
        assertEquals(Notification.VISIBILITY_PRIVATE, channel.lockscreenVisibility)

        assertEquals(1, shadowNm.allNotifications.size)
        val posted = shadowNm.allNotifications[0]
        assertEquals(Notification.VISIBILITY_PRIVATE, posted.visibility)
        assertEquals(context.getString(R.string.brand_name), posted.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals(context.getString(R.string.push_new_message), posted.extras.getCharSequence(Notification.EXTRA_TEXT))
        val tapIntent = Shadows.shadowOf(posted.contentIntent).savedIntent
        assertEquals(PushTapTarget.ACTION_OPEN_PUSH_TARGET, tapIntent.action)
        assertEquals(MainActivity::class.java.name, tapIntent.component?.className)
        val parsedTap = PushTapTarget.fromIntent(tapIntent)
        assertEquals(PushTapTarget(roomGeneral, "\$ev_ord", orgCommunityId, channelGeneralId), parsedTap)

        // 3. Confidential room -> renders generic confidential copy with ZERO cleartext leak!
        nm.cancelAll()
        val confidentialWakeup = Dec3WakeupPayload("\$ev_sec", roomConfidential, 1, Dec3WakeupPayload.Source.FCM_DATA)
        val confidentialHint = PushRoomRouteHint(orgCommunityId, channelGeneralId, isConfidential = true)
        assertTrue(displayer.displayWakeup(confidentialWakeup, confidentialHint))
        val postedConfidential = shadowNm.allNotifications.single()
        assertEquals(
            context.getString(R.string.push_new_confidential_message),
            postedConfidential.extras.getCharSequence(Notification.EXTRA_TEXT),
        )

        // 4. Unknown/unmapped room -> fail-closed generic message copy!
        nm.cancelAll()
        val unknownWakeup = Dec3WakeupPayload("\$ev_unk", "!unknown:other.test", null, Dec3WakeupPayload.Source.FCM_DATA)
        assertTrue(displayer.displayWakeup(unknownWakeup, null))
        assertEquals(
            context.getString(R.string.push_new_message),
            shadowNm.allNotifications.single().extras.getCharSequence(Notification.EXTRA_TEXT),
        )

        // 5. Silent badge-only wakeup -> does not post visible notification.
        nm.cancelAll()
        assertFalse(displayer.displayWakeup(Dec3WakeupPayload(null, null, 3, Dec3WakeupPayload.Source.FCM_DATA), null))
        assertEquals(0, shadowNm.allNotifications.size)
    }

    @Test
    fun notificationPermissionPolicyEnforcesApi33Gate7DayRefusalCooldownAndSignOutClear() {
        val root = Files.createTempDirectory("kodera-push-prompt").toFile()
        try {
            val promptFile = SessionStorage.pushPromptFile(root)
            val store = PushPromptCooldownStore(promptFile)
            val nowMs = AtomicLong(1_700_000_000_000L)
            val policy = NotificationPermissionPolicy(store, clockMs = nowMs::get)

            // Below API 33 or already granted -> never prompt
            assertFalse(policy.shouldPromptOnChannelOpen(sdkInt = 32, isGranted = false))
            assertFalse(policy.shouldPromptOnChannelOpen(sdkInt = 34, isGranted = true))

            // First channel open on API 33+ -> prompt!
            assertTrue(policy.shouldPromptOnChannelOpen(sdkInt = 33, isGranted = false))
            policy.markPromptLaunched()
            assertFalse("In-flight prompt must not re-fire", policy.shouldPromptOnChannelOpen(sdkInt = 33, isGranted = false))

            // User refuses -> persisted with 0600 permissions, suppressed for full 7 days!
            policy.onPermissionResult(granted = false)
            assertTrue(promptFile.isFile)
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(promptFile.toPath()))
            nowMs.addAndGet(NotificationPermissionPolicy.REFUSAL_COOLDOWN_MS - 1_000L)
            assertFalse("Still within 7-day refusal cooldown", policy.shouldPromptOnChannelOpen(sdkInt = 34, isGranted = false))

            // Exactly 7 days elapsed -> eligible to prompt again!
            nowMs.addAndGet(1_000L)
            assertTrue("Cooldown elapsed at 7 days", policy.shouldPromptOnChannelOpen(sdkInt = 34, isGranted = false))

            // Sign-out clears persisted cooldown file immediately
            policy.onPermissionResult(granted = false)
            assertTrue(promptFile.isFile)
            assertTrue(policy.clearOnSignOut())
            assertFalse(promptFile.exists())
            assertTrue(policy.shouldPromptOnChannelOpen(sdkInt = 34, isGranted = false))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun pushTapTargetRejectsHistoryReplayWrongActionAndMalformedExtras() {
        val valid = PushTapTarget(roomGeneral, "\$ev1", orgCommunityId, channelGeneralId)
        val intent = valid.toActivityIntent(context, MainActivity::class.java)
        assertEquals(valid, PushTapTarget.fromIntent(intent))

        // Recents history replay MUST be ignored
        val historyIntent = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        assertNull(PushTapTarget.fromIntent(historyIntent))

        // Wrong action MUST be ignored
        assertNull(PushTapTarget.fromIntent(Intent(intent).setAction("io.kodera.android.action.OTHER")))

        // Malformed room_id, event_id, org_id, channel_id MUST fail closed
        assertNull(PushTapTarget.fromIntent(Intent(intent).putExtra(PushTapTarget.EXTRA_ROOM_ID, "../bad")))
        assertNull(PushTapTarget.fromIntent(Intent(intent).putExtra(PushTapTarget.EXTRA_EVENT_ID, "missing_dollar")))
        assertNull(PushTapTarget.fromIntent(Intent(intent).putExtra(PushTapTarget.EXTRA_ORGANISATION_ID, "not-a-uuid")))
        assertNull(PushTapTarget.fromIntent(Intent(intent).putExtra(PushTapTarget.EXTRA_CHANNEL_ID, "00000000-0000-0000-0000-000000000000")))
    }

    @Test
    fun sessionControllerTapRoutingRespectsMultiSpaceSwitchLeaveCallGuardAndSignOutCleanup() {
        val root = Files.createTempDirectory("kodera-push-session").toFile()
        val orgCommunity = MemberOrganisation(orgCommunityId, "community", "Community", "community", "member", "active")
        val orgBeta = MemberOrganisation(orgBetaId, "beta-corp", "Beta Corp", "beta-sa", "member", "active")
        val textChan = WorkspaceChannel(
            id = channelGeneralId, kind = ChannelKind.TEXT, name = "General",
            templateKey = null, topic = "", lifecycle = WorkspaceChannelLifecycle.ACTIVE,
            roomState = ChannelRoomState.READY, isConfidential = false,
        )
        val voiceChan = WorkspaceChannel(
            id = channelVoiceId, kind = ChannelKind.AUDIO, name = "Standup",
            templateKey = null, topic = "", lifecycle = WorkspaceChannelLifecycle.ACTIVE,
            roomState = ChannelRoomState.READY, isConfidential = false,
        )
        fun workspaceOf(orgId: String) = WorkspaceSnapshot(
            organisationId = orgId,
            state = WorkspaceState.INITIALISED,
            setup = WorkspaceSetup(WorkspaceSetupState.READY, null),
            canInitialise = false,
            id = "77777777-7777-4777-8777-777777777777",
            categories = emptyList(),
            uncategorisedChannels = listOf(textChan, voiceChan),
        )

        val corePuts = CopyOnWriteArrayList<Pair<String, NativePushSubscriptionPayload>>()
        val coreDeletes = CopyOnWriteArrayList<String>()
        val matrixPusherSets = CopyOnWriteArrayList<MatrixPusherRegistration>()
        val matrixPusherDeletes = CopyOnWriteArrayList<Pair<String, String>>()
        val coreDeleteShouldFail = AtomicBoolean(false)
        val matrixDeleteShouldFail = AtomicBoolean(false)

        val pushStateStore = PushStateStore(SessionStorage.pushStateFile(root), SoftwareKeys())
        val pushCleanupStore = PushCleanupStore(SessionStorage.pushCleanupDirectory(root), SoftwareKeys(), LoopbackPolicy.REFUSE)
        val promptStore = PushPromptCooldownStore(SessionStorage.pushPromptFile(root))
        val permissionPolicy = NotificationPermissionPolicy(promptStore)
        val tracker = ForegroundConversationTracker()
        val voiceMedia = FakeVoiceMedia()
        val store = InMemoryOidcSessionStore()
        val backend = FakeBackend()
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
                val orgs = if (activeIssuer == issuerBeta) listOf(orgBeta) else listOf(orgCommunity)
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "Member", orgs))
            },
            fetchWorkspace = { _, orgId -> WorkspaceOutcome.Loaded(workspaceOf(orgId)) },
            sessionStateDir = SessionStorage.sessionDirectory(root),
            voiceMediaEngine = voiceMedia,
            voiceGrantProvider = VoiceCallGrantProvider { _: VoiceCallTarget ->
                RoomAccessOutcome.Granted(
                    RoomGrant(
                        url = url(ConnectionPolicy.HTTPS, "lk.kodera.test"),
                        token = "lk_tok_1",
                        listenOnly = false,
                    )
                )
            },
            pushStateStore = pushStateStore,
            pushCleanupStore = pushCleanupStore,
            foregroundConversationTracker = tracker,
            notificationPermissionPolicy = permissionPolicy,
            registerNativePush = { _, deviceId, payload -> corePuts += deviceId to payload },
            revokePush = { _, deviceId ->
                if (coreDeleteShouldFail.get()) throw RuntimeException("offline")
                coreDeletes += deviceId
            },
            setMatrixPusher = { _, reg, _ -> matrixPusherSets += reg },
            deleteMatrixPusher = { origin, _, pushkey, _ ->
                if (matrixDeleteShouldFail.get()) false
                else {
                    matrixPusherDeletes += origin to pushkey
                    true
                }
            },
        )
        try {
            controller.onForeground()
            controller.start()
            controller.signIn(issuerCommunity, orgCommunityId, "community")
            controller.signInAdditionalSpace(issuerBeta, orgBetaId, "beta-corp")
            // Switch back to Community so both Community & Beta are known spaces with stored grants!
            val communitySpace = controller.knownSpaces.first { it.organisationId == orgCommunityId }
            controller.requestSwitchSpace(communitySpace)
            assertEquals(orgCommunityId, (controller.workspace as? WorkspaceViewState.Loaded)?.snapshot?.organisationId)

            // 1. Prompt sequence is 0 before opening any channel!
            assertEquals(0, controller.channelOpenedPromptSequence)

            // 2. Register native UnifiedPush endpoint -> calls Core PUT + provisions Matrix pusher with orgId!
            var regDone = false
            controller.registerNativePushEndpoint(PushEndpointRegistration.UnifiedPush(validUpEndpoint)) { regDone = it }
            assertTrue(regDone)
            assertEquals(1, corePuts.size)
            assertEquals(NativePushTransport.UNIFIED_PUSH, corePuts[0].second.transport)
            assertEquals(validUpEndpoint, corePuts[0].second.canonicalPushkey)
            assertEquals(orgCommunityId, controller.telecomCoordinator.matrixPusher?.organisationId)

            // 3. Push tap for active space opens target channel & sets AppRouter focusEventId + increments prompt counter!
            val router = AppRouter()
            controller.offerPushTapTarget(PushTapTarget(roomGeneral, "\$ev_tap_1", orgCommunityId, channelGeneralId))
            assertTrue(controller.consumePendingPushTapTarget(router))
            assertEquals(1, controller.channelOpenedPromptSequence)
            val conv = router.conversation
            assertNotNull(conv)
            assertEquals(orgCommunityId, conv!!.organisationId)
            assertEquals(channelGeneralId, conv.channelId)
            assertEquals("\$ev_tap_1", conv.focusEventId)

            // 4. Enter voice call in Community, then tap notification for Beta Corp -> MUST trigger LeaveCallGuard!
            controller.enterVoiceChannel(voiceChan, orgCommunityId, microphoneDenied = false)
            assertTrue(controller.voiceCallSnapshot.isActive)
            val crossSpaceTap = PushTapTarget(roomBeta, "\$ev_beta_9", orgBetaId, channelGeneralId)
            controller.offerPushTapTarget(crossSpaceTap)
            val guard = controller.pendingSpaceSwitchConfirmation
            assertNotNull("Cross-space push tap during active call MUST trigger LeaveCallGuard", guard)
            assertTrue(guard!!.action is PendingCallLeaveAction.OpenPushTargetInSpace)
            assertEquals(orgCommunityId, (controller.workspace as? WorkspaceViewState.Loaded)?.snapshot?.organisationId)

            // Cancel LeaveCallGuard -> stays in call & clears pending push tap!
            controller.cancelPendingSpaceSwitch()
            assertTrue(controller.voiceCallSnapshot.isActive)
            assertNull(controller.pendingPushTapTarget)

            // Re-offer cross-space tap and CONFIRM LeaveCallGuard -> disconnects call, switches to Beta Corp, routes tap!
            controller.offerPushTapTarget(crossSpaceTap)
            assertNotNull(controller.pendingSpaceSwitchConfirmation)
            controller.confirmLeaveCallAndSwitchSpace()
            waitUntil { voiceMedia.disconnectCalls.get() == 1 }
            waitUntil { (controller.workspace as? WorkspaceViewState.Loaded)?.snapshot?.organisationId == orgBetaId }
            assertTrue(controller.consumePendingPushTapTarget(router))
            assertEquals(orgBetaId, router.conversation?.organisationId)
            assertEquals("\$ev_beta_9", router.conversation?.focusEventId)

            // 5. Simulate transient Core delete outage on sign-out -> durable PushCleanupStore retains record until retry!
            coreDeleteShouldFail.set(true)
            promptStore.writeLastDeclinedAtMs(1_700_000_000_000L)
            assertTrue(SessionStorage.pushPromptFile(root).isFile)
            controller.signOut()
            assertFalse("POST_NOTIFICATIONS cooldown cleared on sign-out", SessionStorage.pushPromptFile(root).exists())
            assertFalse("Push state wiped on sign-out", SessionStorage.pushStateFile(root).exists())
            assertEquals("Pending Core cleanup retained durably on transient error", 1, pushCleanupStore.pending().size)

            // Re-sign in and recover network -> retrySignOuts() drains durable cleanup cleanly!
            coreDeleteShouldFail.set(false)
            controller.signIn(issuerBeta, orgBetaId, "beta-corp")
            controller.retrySignOuts()
            assertTrue("Durable push cleanup drained after retry", pushCleanupStore.pending().isEmpty())
            assertTrue("Core DELETE executed on retry", coreDeletes.isNotEmpty())
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) {
                throw AssertionError("Condition was not met within ${timeoutMs}ms")
            }
            Thread.sleep(10)
        }
    }
}
