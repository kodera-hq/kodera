package io.kodera.android.push

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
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
import io.kodera.android.client.CoreRequester
import io.kodera.android.client.Dec3WakeupPayload
import io.kodera.android.client.FreshToken
import io.kodera.android.client.InMemoryOidcSessionStore
import io.kodera.android.client.KoderaSignInService
import io.kodera.android.client.MatrixClientError
import io.kodera.android.client.MatrixClientException
import io.kodera.android.client.MatrixHttpReply
import io.kodera.android.client.MatrixHttpStub
import io.kodera.android.client.MatrixPusherRegistration
import io.kodera.android.client.MatrixSessionExchangeClient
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
import io.kodera.android.client.SessionFence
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
import io.kodera.android.domain.DirectSummary
import io.kodera.android.domain.LoopbackPolicy
import io.kodera.android.entry.Deployment
import io.kodera.android.session.MatrixSessionExchangeWiring
import io.kodera.android.session.PendingCallLeaveAction
import io.kodera.android.session.SessionController
import io.kodera.android.session.SessionPhase
import io.kodera.android.session.WorkspaceViewState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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
import javax.crypto.AEADBadTagException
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
    private val validUpEndpoint2 = url(ConnectionPolicy.HTTPS, "push.ntfy.example.org/up_tok_456")
    private val validFcmToken = "fcm_valid_token_0123456789_abcdef"
    private val ntfyCertSha256 = "a".repeat(64)
    private val otherCertSha256 = "b".repeat(64)
    private val testHmacKey = ByteArray(PushTapTarget.HMAC_KEY_BYTES) { (it + 7).toByte() }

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
                distributorResolver = { listOf(UnifiedPushDistributorInfo("io.heckel.ntfy", ntfyCertSha256)) },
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
            tapHmacKeyProvider = { testHmacKey },
        )

        val ordinaryWakeup = Dec3WakeupPayload(
            eventId = "\$ev_ord",
            roomId = roomGeneral,
            unreadCount = 2,
            source = Dec3WakeupPayload.Source.UNIFIED_PUSH_JSON,
        )
        val ordinaryHint = PushRoomRouteHint(
            canonicalIssuer = issuerCommunity,
            organisationId = orgCommunityId,
            channelId = channelGeneralId,
            isConfidential = false,
            isDirect = false,
        )

        // 1. Foreground viewing the exact matching (issuer, orgId, channelId/roomId) -> SUPPRESSED!
        tracker.setForeground(true)
        tracker.setActiveConversation(
            organisationId = orgCommunityId,
            channelId = channelGeneralId,
            roomId = roomGeneral,
            canonicalIssuer = issuerCommunity,
        )
        assertFalse(displayer.displayWakeup(ordinaryWakeup, ordinaryHint))
        assertEquals(0, shadowNm.allNotifications.size)

        // 2. Backgrounded -> posts notification on dedicated VISIBILITY_PRIVATE channel with generic copy & authenticated explicit tap intent!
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
        assertEquals("$issuerCommunity|$orgCommunityId|$roomGeneral", tapIntent.identifier)
        val parsedTap = PushTapTarget.fromIntent(tapIntent, testHmacKey)
        assertEquals(
            PushTapTarget(
                roomId = roomGeneral,
                eventId = "\$ev_ord",
                canonicalIssuer = issuerCommunity,
                organisationId = orgCommunityId,
                channelId = channelGeneralId,
            ),
            parsedTap,
        )

        // 3. Confidential room -> renders generic confidential copy with ZERO cleartext leak!
        nm.cancelAll()
        val confidentialWakeup = Dec3WakeupPayload("\$ev_sec", roomConfidential, 1, Dec3WakeupPayload.Source.FCM_DATA)
        val confidentialHint = PushRoomRouteHint(
            organisationId = orgCommunityId,
            channelId = channelGeneralId,
            isConfidential = true,
            canonicalIssuer = issuerCommunity,
        )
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
    fun pushTapTargetRejectsHistoryReplayWrongActionMalformedExtrasAndForgedHmac() {
        val valid = PushTapTarget(
            roomId = roomGeneral,
            eventId = "\$ev1",
            canonicalIssuer = issuerCommunity,
            organisationId = orgCommunityId,
            channelId = channelGeneralId,
        )
        val intent = valid.toActivityIntent(context, MainActivity::class.java, testHmacKey)
        assertEquals(valid, PushTapTarget.fromIntent(intent, testHmacKey))

        // Forged intent without HMAC tag, wrong HMAC tag, missing key, or tampered extra MUST be rejected!
        assertNull(PushTapTarget.fromIntent(intent, expectedHmacKey = null))
        val wrongKey = ByteArray(PushTapTarget.HMAC_KEY_BYTES) { 0x55 }
        assertNull(PushTapTarget.fromIntent(intent, expectedHmacKey = wrongKey))
        val strippedTag = Intent(intent).apply { removeExtra(PushTapTarget.EXTRA_AUTH_TAG) }
        assertNull(PushTapTarget.fromIntent(strippedTag, testHmacKey))
        val tamperedRoom = Intent(intent).putExtra(PushTapTarget.EXTRA_ROOM_ID, roomBeta)
        assertNull(PushTapTarget.fromIntent(tamperedRoom, testHmacKey))
        val tamperedIssuer = Intent(intent).putExtra(PushTapTarget.EXTRA_CANONICAL_ISSUER, issuerBeta)
        assertNull(PushTapTarget.fromIntent(tamperedIssuer, testHmacKey))

        // Recents history replay MUST be ignored
        val historyIntent = Intent(intent).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        assertNull(PushTapTarget.fromIntent(historyIntent, testHmacKey))

        // Wrong action MUST be ignored
        assertNull(PushTapTarget.fromIntent(Intent(intent).setAction("io.kodera.android.action.OTHER"), testHmacKey))

        // Malformed room_id, event_id, org_id, channel_id MUST fail closed
        assertNull(PushTapTarget.fromIntent(Intent(intent).putExtra(PushTapTarget.EXTRA_ROOM_ID, "../bad"), testHmacKey))
        assertNull(PushTapTarget.fromIntent(Intent(intent).putExtra(PushTapTarget.EXTRA_EVENT_ID, "missing_dollar"), testHmacKey))
        assertNull(PushTapTarget.fromIntent(Intent(intent).putExtra(PushTapTarget.EXTRA_ORGANISATION_ID, "not-a-uuid"), testHmacKey))
        assertNull(PushTapTarget.fromIntent(Intent(intent).putExtra(PushTapTarget.EXTRA_CHANNEL_ID, "00000000-0000-0000-0000-000000000000"), testHmacKey))

        // Distinct rooms produce distinct PendingIntent request codes and Intent identifiers (zero collisions!)
        val intentA = PushTapTarget(
            roomId = roomGeneral,
            eventId = "\$e1",
            canonicalIssuer = issuerCommunity,
            organisationId = orgCommunityId,
            channelId = channelGeneralId,
        ).toActivityIntent(context, MainActivity::class.java, testHmacKey)
        val intentB = PushTapTarget(
            roomId = roomBeta,
            eventId = "\$e2",
            canonicalIssuer = issuerBeta,
            organisationId = orgBetaId,
            channelId = channelGeneralId,
        ).toActivityIntent(context, MainActivity::class.java, testHmacKey)
        assertNotEquals(intentA.identifier, intentB.identifier)
        assertNotEquals(
            PushNotificationDisplayer.requestCodeForRoom(issuerCommunity, orgCommunityId, roomGeneral),
            PushNotificationDisplayer.requestCodeForRoom(issuerBeta, orgBetaId, roomBeta),
        )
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
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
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

            // 2. Register native UnifiedPush endpoint -> calls Core PUT + provisions unscoped base Matrix pusher!
            var regDone = false
            controller.registerNativePushEndpoint(PushEndpointRegistration.UnifiedPush(validUpEndpoint)) { regDone = it }
            assertTrue(regDone)
            assertEquals(1, corePuts.size)
            assertEquals(NativePushTransport.UNIFIED_PUSH, corePuts[0].second.transport)
            assertEquals(validUpEndpoint, corePuts[0].second.canonicalPushkey)
            assertNull("Base telecomCoordinator.matrixPusher stays unscoped", controller.telecomCoordinator.matrixPusher?.organisationId)

            // 3. Push tap for active space opens target channel & sets AppRouter focusEventId + increments prompt counter!
            val router = AppRouter()
            controller.offerPushTapTarget(
                PushTapTarget(
                    roomId = roomGeneral,
                    eventId = "\$ev_tap_1",
                    canonicalIssuer = issuerCommunity,
                    organisationId = orgCommunityId,
                    channelId = channelGeneralId,
                )
            )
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
            val crossSpaceTap = PushTapTarget(
                roomId = roomBeta,
                eventId = "\$ev_beta_9",
                canonicalIssuer = issuerBeta,
                organisationId = orgBetaId,
                channelId = channelGeneralId,
            )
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

    @Test
    fun unifiedPushRefusesSilentMultiDistributorPickPinsSigningCertHandlesSoftFailuresAndSendsMessageAck() {
        val root = Files.createTempDirectory("kodera-up-pinning").toFile()
        try {
            val stateStore = PushStateStore(SessionStorage.pushStateFile(root), SoftwareKeys())
            val sentBroadcasts = CopyOnWriteArrayList<Intent>()
            val registered = CopyOnWriteArrayList<PushEndpointRegistration>()
            val unregistered = CopyOnWriteArrayList<String>()
            val softFailures = CopyOnWriteArrayList<String>()
            val wakeups = CopyOnWriteArrayList<Dec3WakeupPayload>()
            var currentCert = ntfyCertSha256

            // 1. Multiple distributors installed with none saved -> MUST refuse silent auto-pick!
            val multiTransport = UnifiedPushTransport(
                context = context,
                stateStore = stateStore,
                broadcastSender = { sentBroadcasts += it },
                distributorResolver = {
                    listOf(
                        UnifiedPushDistributorInfo("io.heckel.ntfy", currentCert),
                        UnifiedPushDistributorInfo("org.unifiedpush.distributor.nextpush", otherCertSha256),
                    )
                },
            )
            multiTransport.start(object : AndroidPushTransportListener {
                override fun onEndpointRegistered(registration: PushEndpointRegistration) { registered += registration }
                override fun onEndpointUnregistered(reason: String?) { unregistered += (reason ?: "") }
                override fun onRegistrationFailed(reason: String?) { softFailures += (reason ?: "") }
                override fun onWakeupReceived(wakeup: Dec3WakeupPayload) { wakeups += wakeup }
            })
            assertFalse("Multiple distributors without explicit choice must NOT auto-pick", multiTransport.register())
            assertTrue(sentBroadcasts.isEmpty())

            // 2. Explicit selection pins BOTH package name AND signing-cert SHA-256 digest!
            assertTrue(multiTransport.registerWithDistributor("io.heckel.ntfy"))
            assertEquals(1, sentBroadcasts.size)
            val regIntent = sentBroadcasts[0]
            assertEquals(UnifiedPushTransport.ACTION_DISTRIBUTOR_REGISTER, regIntent.action)
            assertEquals("io.heckel.ntfy", regIntent.`package`)
            assertNotNull("REGISTER must carry PendingIntent identity extra", regIntent.getParcelableExtra<PendingIntent>(UnifiedPushTransport.EXTRA_PENDING_INTENT))
            val pinnedState = stateStore.load()
            assertEquals("io.heckel.ntfy", pinnedState.unifiedPushDistributorPackage)
            assertEquals(ntfyCertSha256, pinnedState.unifiedPushDistributorCertSha256)
            val boundToken = checkNotNull(pinnedState.unifiedPushInstanceToken)

            // 3. REGISTRATION_FAILED is a soft failure: preserves existing token & never fires onEndpointUnregistered!
            assertTrue(
                multiTransport.handleBroadcast(
                    Intent(UnifiedPushTransport.ACTION_REGISTRATION_FAILED).apply {
                        putExtra(UnifiedPushTransport.EXTRA_TOKEN, boundToken)
                        putExtra(UnifiedPushTransport.EXTRA_MESSAGE, "NETWORK")
                    }
                )
            )
            assertEquals(listOf("NETWORK"), softFailures.toList())
            assertTrue("Soft REGISTRATION_FAILED must not trigger unregister", unregistered.isEmpty())
            assertEquals(boundToken, stateStore.load().unifiedPushInstanceToken)

            // 4. MESSAGE with messageIdentifier sends MESSAGE_ACK back to pinned distributor!
            val msgIntent = Intent(UnifiedPushTransport.ACTION_MESSAGE).apply {
                putExtra(UnifiedPushTransport.EXTRA_TOKEN, boundToken)
                putExtra(UnifiedPushTransport.EXTRA_MESSAGE_ID, "msg-ack-42")
                putExtra(
                    UnifiedPushTransport.EXTRA_BYTES_MESSAGE,
                    """{"notification":{"event_id":"${'$'}ev_ack","room_id":"$roomGeneral"}}""".toByteArray(),
                )
            }
            assertTrue(multiTransport.handleBroadcast(msgIntent))
            assertEquals(1, wakeups.size)
            val ackIntent = sentBroadcasts.last()
            assertEquals(UnifiedPushTransport.ACTION_DISTRIBUTOR_MESSAGE_ACK, ackIntent.action)
            assertEquals("io.heckel.ntfy", ackIntent.`package`)
            assertEquals(boundToken, ackIntent.getStringExtra(UnifiedPushTransport.EXTRA_TOKEN))
            assertEquals("msg-ack-42", ackIntent.getStringExtra(UnifiedPushTransport.EXTRA_MESSAGE_ID))

            // 5. Signing-certificate mismatch (hijacked/re-signed distributor package) MUST reject both broadcasts & re-register!
            currentCert = otherCertSha256
            assertFalse("Cert-mismatched distributor broadcast must be rejected", multiTransport.handleBroadcast(msgIntent))
            assertFalse("Cert-mismatched distributor REGISTER must be refused", multiTransport.register())
            assertEquals(1, wakeups.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun pushStateStoreLoadStrictPreservesFileOnTransientKeystoreErrorResetsOnAeadFailureAndParsesV2Fixture() {
        val root = Files.createTempDirectory("kodera-push-state-safety").toFile()
        try {
            val file = SessionStorage.pushStateFile(root)
            val realKeys = SoftwareKeys()
            var transientOutage = false
            val flakyKeys = object : SessionKeys {
                override fun existing(): SecretKey? {
                    if (transientOutage) throw IllegalStateException("keystore transient outage")
                    return realKeys.existing()
                }
                override fun getOrCreate(): SecretKey {
                    if (transientOutage) throw IllegalStateException("keystore transient outage")
                    return realKeys.getOrCreate()
                }
                override fun destroy() = realKeys.destroy()
            }
            val store = PushStateStore(file, flakyKeys)
            store.save(
                PersistedPushState(
                    unifiedPushDistributorPackage = "io.heckel.ntfy",
                    unifiedPushDistributorCertSha256 = ntfyCertSha256,
                    unifiedPushInstanceToken = "inst_tok_1",
                    activeTransport = "unifiedpush",
                    activePushkey = validUpEndpoint,
                    activeAppId = NativePushValidation.DEFAULT_APP_ID,
                    activeOrganisationId = orgCommunityId,
                    activeIssuer = issuerCommunity,
                    pendingTransport = "unifiedpush",
                    pendingEndpoint = validUpEndpoint2,
                    pendingUnregister = false,
                    signedInActive = true,
                    roomDirectory = mapOf(
                        roomGeneral to PushRoomRouteHint(
                            organisationId = orgCommunityId,
                            channelId = channelGeneralId,
                            isConfidential = false,
                            isDirect = false,
                            canonicalIssuer = issuerCommunity,
                        )
                    ),
                )
            )
            assertTrue(file.isFile)

            // 1. Transient Keystore outage -> loadStrict() throws TokenStoreException WITHOUT deleting push-state.bin!
            transientOutage = true
            assertThrows(io.kodera.android.client.TokenStoreException::class.java) { store.loadStrict() }
            assertTrue("Transient Keystore outage MUST NOT delete push-state.bin", file.isFile)

            // 2. Once Keystore recovers, full state (including pendingEndpoint & cert digest) is still intact!
            transientOutage = false
            val recovered = store.loadStrict()
            assertEquals(ntfyCertSha256, recovered.unifiedPushDistributorCertSha256)
            assertEquals(validUpEndpoint2, recovered.pendingEndpoint)
            assertTrue(recovered.signedInActive)
            assertEquals(issuerCommunity, recovered.roomDirectory[roomGeneral]?.canonicalIssuer)

            // 3. AEADBadTagException (tampered ciphertext) -> resets cleanly and deletes corrupt file!
            val bytes = file.readBytes()
            bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
            file.writeBytes(bytes)
            val resetState = store.loadStrict()
            assertEquals(PersistedPushState(), resetState)
            assertFalse("Corrupt AEAD file should be deleted on reset", file.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun notificationPermissionPolicyHandlesClockRollbackAndResetPromptInFlight() {
        val root = Files.createTempDirectory("kodera-push-clock").toFile()
        try {
            val promptStore = PushPromptCooldownStore(SessionStorage.pushPromptFile(root))
            val nowMs = AtomicLong(1_700_000_000_000L)
            val policy = NotificationPermissionPolicy(promptStore, clockMs = nowMs::get)

            // Launching prompt sets in-flight; resetPromptInFlight() (called on Activity.onCreate) clears it!
            policy.markPromptLaunched()
            assertFalse(policy.shouldPromptOnChannelOpen(sdkInt = 34, isGranted = false))
            policy.resetPromptInFlight()
            assertTrue(policy.shouldPromptOnChannelOpen(sdkInt = 34, isGranted = false))

            // Declining writes timestamp; clock rollback (now < lastDeclined) MUST stay inside 7-day cooldown!
            policy.onPermissionResult(granted = false)
            nowMs.addAndGet(-60_000L)
            assertFalse("Clock rollback must stay inside 7-day refusal cooldown", policy.shouldPromptOnChannelOpen(sdkInt = 34, isGranted = false))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun coldProcessAndRestoringEndpointUnregisterReconcileOnSignedInAndDropWakeupsWhenSignedOut() {
        val root = Files.createTempDirectory("kodera-push-cold").toFile()
        val stateStore = PushStateStore(SessionStorage.pushStateFile(root), SoftwareKeys())
        val cleanupStore = PushCleanupStore(SessionStorage.pushCleanupDirectory(root), SoftwareKeys(), LoopbackPolicy.REFUSE)
        val nm = context.getSystemService(NotificationManager::class.java)
        val shadowNm = Shadows.shadowOf(nm)
        nm.cancelAll()
        val displayer = PushNotificationDisplayer(
            context = context,
            foregroundTracker = ForegroundConversationTracker(),
            notificationManager = nm,
            sdkIntProvider = { 34 },
            hasPostPermission = { true },
            tapHmacKeyProvider = { stateStore.getOrCreateTapHmacKey() },
        )
        try {
            val coldToken = "cold_inst_token_xyz"
            stateStore.save(
                PersistedPushState(
                    unifiedPushDistributorPackage = "io.heckel.ntfy",
                    unifiedPushDistributorCertSha256 = ntfyCertSha256,
                    unifiedPushInstanceToken = coldToken,
                    activeTransport = "unifiedpush",
                    activePushkey = validUpEndpoint,
                    signedInActive = false,
                )
            )
            val coldDistributors = { listOf(UnifiedPushDistributorInfo("io.heckel.ntfy", ntfyCertSha256)) }

            // 1. Cold MESSAGE wakeup while signedInActive == false MUST be dropped!
            val wakeupIntent = Intent(UnifiedPushTransport.ACTION_MESSAGE).apply {
                putExtra(UnifiedPushTransport.EXTRA_TOKEN, coldToken)
                putExtra(
                    UnifiedPushTransport.EXTRA_BYTES_MESSAGE,
                    """{"notification":{"event_id":"${'$'}ev_cold","room_id":"$roomGeneral"}}""".toByteArray(),
                )
            }
            assertTrue(
                PushRuntimeBridge.onUnifiedPushBroadcast(
                    context = context,
                    intent = wakeupIntent,
                    stateStoreOverride = stateStore,
                    displayerOverride = displayer,
                    distributorResolverOverride = coldDistributors,
                )
            )
            assertEquals("Cold wakeup while signed out must NOT post any notification", 0, shadowNm.allNotifications.size)

            // 2. Cold NEW_ENDPOINT persists pendingEndpoint WITHOUT clobbering confirmed activePushkey!
            val newEndpointIntent = Intent(UnifiedPushTransport.ACTION_NEW_ENDPOINT).apply {
                putExtra(UnifiedPushTransport.EXTRA_TOKEN, coldToken)
                putExtra(UnifiedPushTransport.EXTRA_ENDPOINT, validUpEndpoint2)
            }
            assertTrue(
                PushRuntimeBridge.onUnifiedPushBroadcast(
                    context = context,
                    intent = newEndpointIntent,
                    stateStoreOverride = stateStore,
                    displayerOverride = displayer,
                    distributorResolverOverride = coldDistributors,
                )
            )
            val afterColdEndpoint = stateStore.loadStrict()
            assertEquals(validUpEndpoint, afterColdEndpoint.activePushkey)
            assertEquals(validUpEndpoint2, afterColdEndpoint.pendingEndpoint)
            assertEquals("unifiedpush", afterColdEndpoint.pendingTransport)

            // 3. Signing in reconciles pendingEndpoint -> Core PUT + clears pendingEndpoint + sets signedInActive=true!
            val corePuts = CopyOnWriteArrayList<Pair<String, NativePushSubscriptionPayload>>()
            val coreDeletes = CopyOnWriteArrayList<String>()
            val orgCommunity = MemberOrganisation(orgCommunityId, "community", "Community", "community", "member", "active")
            val store = InMemoryOidcSessionStore()
            val appClient = "test-mobile-client"
            val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
            val service = KoderaSignInService(config, store, FakeBackend())
            val immediate = Executor { it.run() }
            val controller = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = service,
                main = immediate,
                onMainThread = { true },
                workers = immediate,
                fetchMember = {
                    MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "Member", listOf(orgCommunity)))
                },
                requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                fetchWorkspace = { _, orgId ->
                    WorkspaceOutcome.Loaded(
                        WorkspaceSnapshot(
                            organisationId = orgId,
                            state = WorkspaceState.INITIALISED,
                            setup = WorkspaceSetup(WorkspaceSetupState.READY, null),
                            canInitialise = false,
                            id = "77777777-7777-4777-8777-777777777777",
                            categories = emptyList(),
                            uncategorisedChannels = emptyList(),
                        )
                    )
                },
                sessionStateDir = SessionStorage.sessionDirectory(root),
                pushStateStore = stateStore,
                pushCleanupStore = cleanupStore,
                pushNotificationDisplayer = displayer,
                registerNativePush = { _, devId, payload -> corePuts += devId to payload },
                revokePush = { _, devId -> coreDeletes += devId },
            )
            try {
                // Warm wakeup while Restoring / SignedOut must ALSO be rejected!
                assertFalse(
                    controller.handleDec3PushWakeup(
                        Dec3WakeupPayload("\$ev_warm_out", roomGeneral, 1, Dec3WakeupPayload.Source.FCM_DATA)
                    )
                )
                controller.onForeground()
                controller.start()
                controller.signIn(issuerCommunity, orgCommunityId, "community")
                assertEquals(1, corePuts.size)
                assertEquals(validUpEndpoint2, corePuts[0].second.canonicalPushkey)
                val reconciled = stateStore.loadStrict()
                assertNull("pendingEndpoint cleared after confirmed PUT", reconciled.pendingEndpoint)
                assertEquals(validUpEndpoint2, reconciled.activePushkey)
                assertTrue(reconciled.signedInActive)

                // 4. Cold UNREGISTERED sets pendingUnregister -> next reconcile tears down Core subscription!
                stateStore.update { it.copy(pendingUnregister = true) }
                controller.reconcilePushIfPermitted(notificationsPermitted = true)
                assertEquals(1, coreDeletes.size)
                assertEquals(corePuts[0].first, coreDeletes[0])
                assertFalse(stateStore.loadStrict().pendingUnregister)
                assertNull(stateStore.loadStrict().activePushkey)
            } finally {
                controller.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun concurrentEndpointRegistrationsShareSingleReservedDeviceIdAndEnqueueCleanupOnStaleInvalidation() {
        val root = Files.createTempDirectory("kodera-push-concurrency").toFile()
        val orgCommunity = MemberOrganisation(orgCommunityId, "community", "Community", "community", "member", "active")
        val stateStore = PushStateStore(SessionStorage.pushStateFile(root), SoftwareKeys())
        val cleanupStore = PushCleanupStore(SessionStorage.pushCleanupDirectory(root), SoftwareKeys(), LoopbackPolicy.REFUSE)
        val store = InMemoryOidcSessionStore()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, FakeBackend())
        val manualWorkers = ArrayDeque<Runnable>()
        val controlledWorkers = Executor { task -> manualWorkers.addLast(task) }
        val immediateMain = Executor { it.run() }

        val putCalls = CopyOnWriteArrayList<Pair<String, String>>()
        val signOutDuringPut = AtomicBoolean(false)
        lateinit var controller: SessionController

        controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediateMain,
            onMainThread = { true },
            workers = controlledWorkers,
            fetchMember = {
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "Member", listOf(orgCommunity)))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId ->
                WorkspaceOutcome.Loaded(
                    WorkspaceSnapshot(
                        organisationId = orgId,
                        state = WorkspaceState.INITIALISED,
                        setup = WorkspaceSetup(WorkspaceSetupState.READY, null),
                        canInitialise = false,
                        id = "77777777-7777-4777-8777-777777777777",
                        categories = emptyList(),
                        uncategorisedChannels = emptyList(),
                    )
                )
            },
            sessionStateDir = SessionStorage.sessionDirectory(root),
            pushStateStore = stateStore,
            pushCleanupStore = cleanupStore,
            registerNativePush = { _, devId, payload ->
                // Assert deviceId was persisted BEFORE Core PUT hit the wire!
                val persistedId = SessionStorage.pushDeviceIdFile(SessionStorage.sessionDirectory(root)).readText().trim()
                assertEquals("deviceId MUST be persisted before Core PUT", devId, persistedId)
                putCalls += devId to payload.canonicalPushkey
                if (signOutDuringPut.compareAndSet(true, false)) {
                    controller.signOut()
                }
            },
            revokePush = { _, _ -> throw RuntimeException("offline") },
        )
        fun drainAll() {
            while (manualWorkers.isNotEmpty()) {
                manualWorkers.removeFirst().run()
            }
        }
        try {
            controller.onForeground()
            controller.start()
            drainAll()
            controller.signIn(issuerCommunity, orgCommunityId, "community")
            drainAll()

            // Enqueue TWO overlapping endpoint registrations before draining workers:
            // SerialExecutor + pushGeneration ensures the superseded first one is skipped, and BOTH use one UUID!
            val completions = CopyOnWriteArrayList<Boolean>()
            controller.registerNativePushEndpoint(PushEndpointRegistration.UnifiedPush(validUpEndpoint)) { completions += it }
            controller.registerNativePushEndpoint(PushEndpointRegistration.UnifiedPush(validUpEndpoint2)) { completions += it }
            drainAll()

            assertEquals("Only latest generation should PUT on Core", 1, putCalls.size)
            assertEquals(validUpEndpoint2, putCalls[0].second)
            assertEquals(listOf(false, true), completions.toList())
            val reservedDeviceId = putCalls[0].first

            // Now simulate session invalidation (signOut) occurring WHILE a Core PUT is in flight!
            // The stale completion MUST immediately enqueue durable PendingPushCleanup instead of dropping it!
            signOutDuringPut.set(true)
            controller.registerNativePushEndpoint(PushEndpointRegistration.UnifiedPush(validUpEndpoint))
            drainAll()

            assertEquals("Same reserved deviceId reused on rotation", reservedDeviceId, putCalls.last().first)
            val pendingCleanups = cleanupStore.pending()
            assertTrue("Stale completion after sign-out must enqueue durable Core cleanup", pendingCleanups.any { it.coreDeviceId == reservedDeviceId && it.corePending })
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun backgroundMaintenanceDoesNotClobberActivePusherAndSetPusherFailureIsNonFatal() {
        val root = Files.createTempDirectory("kodera-push-maintenance").toFile()
        val orgCommunity = MemberOrganisation(orgCommunityId, "community", "Community", "community", "member", "active")
        val orgBeta = MemberOrganisation(orgBetaId, "beta-corp", "Beta Corp", "community", "member", "active")
        val textChan = WorkspaceChannel(
            id = channelGeneralId, kind = ChannelKind.TEXT, name = "General",
            templateKey = null, topic = "", lifecycle = WorkspaceChannelLifecycle.ACTIVE,
            roomState = ChannelRoomState.READY, isConfidential = false,
        )
        val setPusherCalls = CopyOnWriteArrayList<MatrixPusherRegistration>()
        val failNextSetPusher = AtomicBoolean(true)

        val stub = MatrixHttpStub { req ->
            when {
                req.url.contains("/_matrix/client/v3/sync") -> MatrixHttpReply(200, """{"next_batch":"b1","rooms":{"join":{}}}""".toByteArray())
                req.url.contains("/_matrix/client/v3/login/get_token") -> MatrixHttpReply(200, "{}".toByteArray())
                else -> MatrixHttpReply(200, "{}".toByteArray())
            }
        }
        val stateStore = PushStateStore(SessionStorage.pushStateFile(root), SoftwareKeys())
        val store = InMemoryOidcSessionStore()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, FakeBackend())
        val immediate = Executor { it.run() }

        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediate,
            onMainThread = { true },
            workers = immediate,
            fetchMember = {
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "Member", listOf(orgCommunity, orgBeta)))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId ->
                WorkspaceOutcome.Loaded(
                    WorkspaceSnapshot(
                        organisationId = orgId,
                        state = WorkspaceState.INITIALISED,
                        setup = WorkspaceSetup(WorkspaceSetupState.READY, null),
                        canInitialise = false,
                        id = "77777777-7777-4777-8777-777777777777",
                        categories = emptyList(),
                        uncategorisedChannels = listOf(textChan),
                    )
                )
            },
            sessionStateDir = SessionStorage.sessionDirectory(root),
            matrixHttpStub = stub,
            pushStateStore = stateStore,
            registerNativePush = { _, _, _ -> },
            setMatrixPusher = { _, reg, _ ->
                setPusherCalls += reg
                if (failNextSetPusher.compareAndSet(true, false)) {
                    throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
                }
            },
        )
        try {
            controller.onForeground()
            controller.start()
            controller.signIn(issuerCommunity, orgCommunityId, "community")
            controller.registerNativePushEndpoint(PushEndpointRegistration.UnifiedPush(validUpEndpoint))

            // Base pusher on telecomCoordinator stays unscoped (organisationId == null).
            assertNull(controller.telecomCoordinator.matrixPusher?.organisationId)

            // Invoking buildMatrixTransport with recordActiveSession = false (as background maintenance does)
            // MUST NOT call setPusher or clobber activeMatrixPusher!
            val buildMethod = SessionController::class.java.getDeclaredMethod(
                "buildMatrixTransport",
                String::class.java,
                SessionFence::class.java,
                Boolean::class.javaPrimitiveType,
                String::class.java,
                Boolean::class.javaPrimitiveType,
                Function1::class.java,
            )
            buildMethod.isAccessible = true
            val bgTransport = buildMethod.invoke(controller, orgBetaId, SessionFence(), false, null, false, null)
            assertNotNull(bgTransport)
            val strategyField = bgTransport!!.javaClass.getDeclaredField("authStrategy")
            strategyField.isAccessible = true
            val bgStrategy = strategyField.get(bgTransport)!!
            val callbackField = bgStrategy.javaClass.getDeclaredField("onSessionEstablished")
            callbackField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val onBgSession = callbackField.get(bgStrategy) as (PersistedMatrixSession) -> Unit
            val bgSession = PersistedMatrixSession(
                homeserverOrigin = url(ConnectionPolicy.HTTPS, "beta-corp.matrix.kodera.test"),
                serverName = "beta-corp.matrix.kodera.test",
                userId = "@u:beta-corp.matrix.kodera.test",
                deviceId = "KDRBG00000000000000000001",
                accessToken = "mtx_bg_tok",
                refreshToken = "mtx_bg_ref",
            )
            onBgSession(bgSession)
            assertTrue("Background renewal (recordActiveSession=false) MUST NOT call setPusher", setPusherCalls.isEmpty())

            // Active-space session establishment: first setPusher throws -> NON-FATAL (session adopted) + reconcile retries!
            val fgTransport = buildMethod.invoke(controller, orgCommunityId, SessionFence(), false, null, true, null)!!
            val fgStrategy = strategyField.get(fgTransport)!!
            @Suppress("UNCHECKED_CAST")
            val onFgSession = callbackField.get(fgStrategy) as (PersistedMatrixSession) -> Unit
            val fgSession = PersistedMatrixSession(
                homeserverOrigin = url(ConnectionPolicy.HTTPS, "community.matrix.kodera.test"),
                serverName = "community.matrix.kodera.test",
                userId = "@u:community.matrix.kodera.test",
                deviceId = "KDRFG00000000000000000001",
                accessToken = "mtx_fg_tok",
                refreshToken = "mtx_fg_ref",
            )
            // Must NOT throw even though first setPusher fails!
            onFgSession(fgSession)
            assertEquals(1, setPusherCalls.size)
            assertEquals(orgCommunityId, setPusherCalls[0].organisationId)

            // Reconcile retries and succeeds on the second call!
            controller.reconcilePushIfPermitted(notificationsPermitted = true)
            assertEquals(2, setPusherCalls.size)
            assertEquals(orgCommunityId, setPusherCalls[1].organisationId)

            // Displacing activeMatrixPusher A with rotated pusher B inside onSessionEstablished MUST delete A!
            val matrixDeletes = CopyOnWriteArrayList<String>()
            val cleanupDir = SessionStorage.pushCleanupDirectory(root)
            val cleanupStore2 = PushCleanupStore(cleanupDir, SoftwareKeys(), LoopbackPolicy.REFUSE)
            val controller2 = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = KoderaSignInService(config, InMemoryOidcSessionStore(), FakeBackend()),
                main = immediate,
                onMainThread = { true },
                workers = immediate,
                fetchMember = {
                    MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "Member", listOf(orgCommunity)))
                },
                requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
                fetchWorkspace = { _, orgId ->
                    WorkspaceOutcome.Loaded(
                        WorkspaceSnapshot(
                            organisationId = orgId,
                            state = WorkspaceState.INITIALISED,
                            setup = WorkspaceSetup(WorkspaceSetupState.READY, null),
                            canInitialise = false,
                            id = "77777777-7777-4777-8777-777777777777",
                            categories = emptyList(),
                            uncategorisedChannels = listOf(textChan),
                        )
                    )
                },
                sessionStateDir = SessionStorage.sessionDirectory(root),
                matrixHttpStub = stub,
                pushStateStore = PushStateStore(File(root, "push-state-2.bin"), SoftwareKeys()),
                pushCleanupStore = cleanupStore2,
                registerNativePush = { _, _, _ -> },
                setMatrixPusher = { _, _, _ -> },
                deleteMatrixPusher = { _, _, pushkey, _ ->
                    matrixDeletes += pushkey
                    true
                },
            )
            try {
                controller2.onForeground()
                controller2.start()
                controller2.signIn(issuerCommunity, orgCommunityId, "community")
                controller2.registerNativePushEndpoint(PushEndpointRegistration.UnifiedPush(validUpEndpoint))
                val fgTransport2 = buildMethod.invoke(controller2, orgCommunityId, SessionFence(), false, null, true, null)!!
                val fgStrategy2 = strategyField.get(fgTransport2)!!
                @Suppress("UNCHECKED_CAST")
                val onFgSession2 = callbackField.get(fgStrategy2) as (PersistedMatrixSession) -> Unit
                // 1. Establish session -> registers pusher A (validUpEndpoint) as activeMatrixPusher
                onFgSession2(fgSession)
                assertTrue(matrixDeletes.isEmpty())

                // 2. Seed a previously queued pending deletion for B (validUpEndpoint2), then rotate to B!
                val staleCleanupBId = io.kodera.android.client.PendingPushCleanup.deterministicId(
                    appId = NativePushValidation.DEFAULT_APP_ID,
                    pushkey = validUpEndpoint2,
                    coreDeviceId = null,
                    issuer = issuerCommunity,
                    matrixHomeserverOrigin = fgSession.homeserverOrigin,
                )
                cleanupStore2.enqueue(
                    io.kodera.android.client.PendingPushCleanup(
                        id = staleCleanupBId,
                        appId = NativePushValidation.DEFAULT_APP_ID,
                        pushkey = validUpEndpoint2,
                        coreDeviceId = null,
                        issuer = issuerCommunity,
                        organisationId = orgCommunityId,
                        matrixHomeserverOrigin = fgSession.homeserverOrigin,
                        matrixAccessToken = fgSession.accessToken,
                        corePending = false,
                        matrixPending = true,
                    )
                )
                controller2.telecomCoordinator.provisionMatrixPusher(
                    MatrixPusherRegistration.forCoreGateway(coreOrigin, validUpEndpoint2, organisationId = null)
                )
                // 3. onSessionEstablished runs first, registers B, supersedes stale B cleanup BEFORE replaying displaced A!
                onFgSession2(fgSession)
                assertEquals(
                    "ONLY displaced older activeMatrixPusher A must be deleted; newly registered B must NOT be deleted",
                    listOf(validUpEndpoint),
                    matrixDeletes.toList(),
                )
                assertTrue("Stale pending deletion for B must be superseded cleanly", cleanupStore2.pending().isEmpty())
            } finally {
                controller2.close()
            }
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun dedicatedIssuerSwitchProvisionsDestinationAndRestoresPreviousPushOnSwitchFailure() {
        val root = Files.createTempDirectory("kodera-push-switch").toFile()
        val orgCommunity = MemberOrganisation(orgCommunityId, "community", "Community", "community", "member", "active")
        val orgBeta = MemberOrganisation(orgBetaId, "beta-corp", "Beta Corp", "beta-sa", "member", "active")
        val stateStore = PushStateStore(SessionStorage.pushStateFile(root), SoftwareKeys())
        val cleanupStore = PushCleanupStore(SessionStorage.pushCleanupDirectory(root), SoftwareKeys(), LoopbackPolicy.REFUSE)
        val store = InMemoryOidcSessionStore()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, FakeBackend())
        val immediate = Executor { it.run() }

        val corePuts = CopyOnWriteArrayList<Pair<String?, String>>()
        val coreDeletes = CopyOnWriteArrayList<String>()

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
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId ->
                WorkspaceOutcome.Loaded(
                    WorkspaceSnapshot(
                        organisationId = orgId,
                        state = WorkspaceState.INITIALISED,
                        setup = WorkspaceSetup(WorkspaceSetupState.READY, null),
                        canInitialise = false,
                        id = "77777777-7777-4777-8777-777777777777",
                        categories = emptyList(),
                        uncategorisedChannels = emptyList(),
                    )
                )
            },
            sessionStateDir = SessionStorage.sessionDirectory(root),
            pushStateStore = stateStore,
            pushCleanupStore = cleanupStore,
            registerNativePush = { _, devId, _ ->
                corePuts += service.captureAcceptedOwner()?.session?.issuer to devId
            },
            revokePush = { _, devId -> coreDeletes += devId },
        )
        try {
            controller.onForeground()
            controller.start()
            controller.signIn(issuerCommunity, orgCommunityId, "community")
            controller.signInAdditionalSpace(issuerBeta, orgBetaId, "beta-corp")
            val communitySpace = controller.knownSpaces.first { it.organisationId == orgCommunityId }
            val betaSpace = controller.knownSpaces.first { it.organisationId == orgBetaId }
            controller.requestSwitchSpace(communitySpace)

            // Register push on Community
            controller.registerNativePushEndpoint(PushEndpointRegistration.UnifiedPush(validUpEndpoint))
            assertEquals(1, corePuts.size)
            assertEquals(issuerCommunity, corePuts.last().first)

            // 1. Switch to Beta -> tears down Community Core push AND provisions destination Beta Core push!
            controller.requestSwitchSpace(betaSpace)
            assertEquals(1, coreDeletes.size)
            assertTrue("Destination issuer push must be provisioned after switch", corePuts.any { it.first == issuerBeta })

            // 2. Wipe Community's stored OIDC grant so switching back FAILS -> Beta's push MUST be restored/re-reconciled!
            store.wipe(issuerCommunity)
            val putsBeforeRollback = corePuts.size
            controller.requestSwitchSpace(communitySpace)
            assertNotNull("Switch to expired grant sets pendingSpaceReauth", controller.pendingSpaceReauth)
            assertTrue(
                "Previous space (Beta) push must be re-reconciled after failed switch",
                corePuts.size > putsBeforeRollback && corePuts.last().first == issuerBeta,
            )
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun workspaceAndGlobalSignOutDeleteCoreBeforeOwnerRetirementAndLeaveEndedAndColdRecoveryTeardownPush() {
        val root = Files.createTempDirectory("kodera-push-signout-order").toFile()
        val orgCommunity = MemberOrganisation(orgCommunityId, "community", "Community", "community", "member", "active")
        val orgBeta = MemberOrganisation(orgBetaId, "beta-corp", "Beta Corp", "beta-sa", "member", "active")
        val stateStore = PushStateStore(SessionStorage.pushStateFile(root), SoftwareKeys())
        val cleanupStore = PushCleanupStore(SessionStorage.pushCleanupDirectory(root), SoftwareKeys(), LoopbackPolicy.REFUSE)
        val promptStore = PushPromptCooldownStore(SessionStorage.pushPromptFile(root))
        val policy = NotificationPermissionPolicy(promptStore)
        val store = InMemoryOidcSessionStore()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, FakeBackend())
        val immediate = Executor { it.run() }

        val ownerAliveAtCoreDelete = CopyOnWriteArrayList<Boolean>()
        val unregisteredTransport = AtomicInteger(0)
        val fakeTransport = object : AndroidPushTransport {
            override val kind: NativePushTransport = NativePushTransport.UNIFIED_PUSH
            override fun start(listener: AndroidPushTransportListener) = Unit
            override fun register(): Boolean = true
            override fun unregister() { unregisteredTransport.incrementAndGet() }
            override fun stop() = Unit
        }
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
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId ->
                WorkspaceOutcome.Loaded(
                    WorkspaceSnapshot(
                        organisationId = orgId,
                        state = WorkspaceState.INITIALISED,
                        setup = WorkspaceSetup(WorkspaceSetupState.READY, null),
                        canInitialise = false,
                        id = "77777777-7777-4777-8777-777777777777",
                        categories = emptyList(),
                        uncategorisedChannels = emptyList(),
                    )
                )
            },
            sessionStateDir = SessionStorage.sessionDirectory(root),
            pushStateStore = stateStore,
            pushCleanupStore = cleanupStore,
            notificationPermissionPolicy = policy,
            pushTransport = fakeTransport,
            registerNativePush = { _, _, _ -> },
            revokePush = { coordinator, _ ->
                // Prove the real CoreRequester's owner is LIVE (not retired!) at the moment Core DELETE runs!
                val reqField = coordinator.javaClass.getDeclaredField("requester")
                reqField.isAccessible = true
                val requester = reqField.get(coordinator) as CoreRequester
                val tokensField = requester.javaClass.getDeclaredField("tokens")
                tokensField.isAccessible = true
                val tokenProvider = tokensField.get(requester) as io.kodera.android.client.AccessTokenProvider
                val live = runCatching { tokenProvider.accessToken(forceRefresh = false) }.isSuccess
                ownerAliveAtCoreDelete += live
            },
        )
        try {
            controller.onForeground()
            controller.start()
            controller.signIn(issuerCommunity, orgCommunityId, "community")
            controller.signInAdditionalSpace(issuerBeta, orgBetaId, "beta-corp")
            controller.registerNativePushEndpoint(PushEndpointRegistration.UnifiedPush(validUpEndpoint))

            // 1. Dedicated workspace sign-out: Core DELETE runs BEFORE service.signOutIssuer retires the owner!
            controller.signOutWorkspace(orgBetaId, issuerBeta)
            assertEquals("Dedicated workspace signOut must execute Core DELETE with live owner", listOf(true), ownerAliveAtCoreDelete.toList())
            assertTrue(cleanupStore.pending().isEmpty())

            // 2. Global sign-out: Core DELETE runs BEFORE owner retirement!
            controller.registerNativePushEndpoint(PushEndpointRegistration.UnifiedPush(validUpEndpoint))
            controller.signOut()
            assertEquals(listOf(true, true), ownerAliveAtCoreDelete.toList())
            assertTrue("Transport unregistered on global signOut", unregisteredTransport.get() >= 1)
            assertFalse(SessionStorage.pushStateFile(root).exists())

            // 3. Session ended externally (leaveEndedSession): tears down push cleanly & unregisters transport!
            controller.signIn(issuerCommunity, orgCommunityId, "community")
            controller.registerNativePushEndpoint(PushEndpointRegistration.UnifiedPush(validUpEndpoint))
            promptStore.writeLastDeclinedAtMs(1_700_000_000_000L)
            val beforeUnreg = unregisteredTransport.get()
            val leaveMethod = SessionController::class.java.getDeclaredMethod("leaveEndedSession", Boolean::class.javaPrimitiveType)
            leaveMethod.isAccessible = true
            leaveMethod.invoke(controller, false)
            assertEquals(SessionPhase.SignedOut, controller.phase)
            assertTrue("leaveEndedSession must unregister transport", unregisteredTransport.get() > beforeUnreg)
            assertFalse("leaveEndedSession must wipe push-state.bin", SessionStorage.pushStateFile(root).exists())
            assertFalse("leaveEndedSession must clear push-prompt.txt", SessionStorage.pushPromptFile(root).exists())

            // 4. Cold interrupted global sign-out recovery: replays Core DELETE with recovered live owner & wipes push state!
            controller.signIn(issuerCommunity, orgCommunityId, "community")
            controller.registerNativePushEndpoint(PushEndpointRegistration.UnifiedPush(validUpEndpoint))
            promptStore.writeLastDeclinedAtMs(1_700_000_000_000L)
            // Write global unwiped marker (version 1: global scope, simulating crash mid-signOut) and create a fresh cold controller!
            SessionStorage.unwipedMarkerFile(SessionStorage.sessionDirectory(root)).writeText("1\n$orgCommunityId\t$issuerCommunity\n")
            controller.close()

            val coldDeletes = CopyOnWriteArrayList<Boolean>()
            val coldController = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = KoderaSignInService(config, store, FakeBackend()),
                main = immediate,
                onMainThread = { true },
                workers = immediate,
                sessionStateDir = SessionStorage.sessionDirectory(root),
                pushStateStore = stateStore,
                pushCleanupStore = cleanupStore,
                notificationPermissionPolicy = policy,
                pushTransport = fakeTransport,
                revokePush = { coordinator, _ ->
                    val reqField = coordinator.javaClass.getDeclaredField("requester")
                    reqField.isAccessible = true
                    val requester = reqField.get(coordinator) as CoreRequester
                    val tokensField = requester.javaClass.getDeclaredField("tokens")
                    tokensField.isAccessible = true
                    val tokenProvider = tokensField.get(requester) as io.kodera.android.client.AccessTokenProvider
                    coldDeletes += runCatching { tokenProvider.accessToken(forceRefresh = false) }.isSuccess
                },
            )
            try {
                coldController.start()
                assertEquals(SessionPhase.SignedOut, coldController.phase)
                assertEquals("Cold recovery must replay Core DELETE before retiring recovered owner", listOf(true), coldDeletes.toList())
                assertFalse("Cold recovery wipes push-state.bin", SessionStorage.pushStateFile(root).exists())
                assertFalse("Cold recovery clears push-prompt.txt", SessionStorage.pushPromptFile(root).exists())
            } finally {
                coldController.close()
            }
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun compositeSpaceIdentityTapRoutingRefusesAmbiguousOrgAndColdStartDmTapLoadsBeforeResolving() {
        val root = Files.createTempDirectory("kodera-push-composite-dm").toFile()
        val sharedOrgId = orgCommunityId
        val dmRoomId = "!dmColdStart:community.kodera.test"
        val orgOnA = MemberOrganisation(sharedOrgId, "shared-a", "Shared A", "community", "member", "active")
        val orgOnB = MemberOrganisation(sharedOrgId, "shared-b", "Shared B", "beta-sa", "member", "active")
        val textChan = WorkspaceChannel(
            id = channelGeneralId, kind = ChannelKind.TEXT, name = "General",
            templateKey = null, topic = "", lifecycle = WorkspaceChannelLifecycle.ACTIVE,
            roomState = ChannelRoomState.READY, isConfidential = false,
        )
        val stub = MatrixHttpStub { req ->
            when {
                req.url.contains("/_matrix/client/v3/sync") -> MatrixHttpReply(200, """{"next_batch":"dm_b1","rooms":{"join":{}}}""".toByteArray())
                else -> MatrixHttpReply(200, "{}".toByteArray())
            }
        }

        val store = InMemoryOidcSessionStore()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, FakeBackend())
        val manualWorkers = ArrayDeque<Runnable>()
        val controlledWorkers = Executor { task -> manualWorkers.addLast(task) }
        val immediateMain = Executor { it.run() }

        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediateMain,
            onMainThread = { true },
            workers = controlledWorkers,
            fetchMember = {
                val activeIssuer = service.captureAcceptedOwner()?.session?.issuer
                val orgs = if (activeIssuer == issuerBeta) listOf(orgOnB) else listOf(orgOnA)
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "Member", orgs))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId ->
                WorkspaceOutcome.Loaded(
                    WorkspaceSnapshot(
                        organisationId = orgId,
                        state = WorkspaceState.INITIALISED,
                        setup = WorkspaceSetup(WorkspaceSetupState.READY, null),
                        canInitialise = false,
                        id = "77777777-7777-4777-8777-777777777777",
                        categories = emptyList(),
                        uncategorisedChannels = listOf(textChan),
                    )
                )
            },
            matrixHttpStub = stub,
            sessionStateDir = SessionStorage.sessionDirectory(root),
        )
        fun drainAll() {
            while (manualWorkers.isNotEmpty()) {
                manualWorkers.removeFirst().run()
            }
        }
        try {
            controller.onForeground()
            controller.start()
            drainAll()
            controller.signIn(issuerCommunity, sharedOrgId, "shared-a")
            drainAll()
            controller.signInAdditionalSpace(issuerBeta, sharedOrgId, "shared-b")
            drainAll()
            // Switch back to issuerCommunity (now BOTH issuerCommunity and issuerBeta share sharedOrgId!)
            val spaceA = controller.knownSpaces.first { it.issuer == issuerCommunity }
            controller.requestSwitchSpace(spaceA)
            drainAll()
            assertEquals(issuerCommunity, controller.activeSpaceIssuer)

            val router = AppRouter()
            // 1a. Ambiguous organisationId-only tap when TWO known spaces share sharedOrgId -> refused fail-closed!
            val resolveMethod = SessionController::class.java.getDeclaredMethod("resolveKnownSpaceForPushTarget", PushTapTarget::class.java)
            resolveMethod.isAccessible = true
            val ambiguousTarget = PushTapTarget(
                roomId = roomBeta,
                eventId = "\$ev_amb",
                canonicalIssuer = null,
                organisationId = sharedOrgId,
                channelId = channelGeneralId,
            )
            assertNull(
                "Ambiguous organisationId-only target shared across 2 issuers must be refused",
                resolveMethod.invoke(controller, ambiguousTarget),
            )
            // 1b. Explicit composite (issuerBeta, sharedOrgId) resolves unambiguously and switches cleanly to issuerBeta!
            val compositeBetaTap = PushTapTarget(
                roomId = roomBeta,
                eventId = "\$ev_b",
                canonicalIssuer = issuerBeta,
                organisationId = sharedOrgId,
                channelId = channelGeneralId,
            )
            controller.offerPushTapTarget(compositeBetaTap)
            drainAll()
            assertEquals("Composite (issuerBeta, orgId) must switch to issuerBeta", issuerBeta, controller.activeSpaceIssuer)
            assertTrue(controller.consumePendingPushTapTarget(router))
            assertEquals(channelGeneralId, router.conversation?.channelId)

            // 2. Cold-start DM tap when DM directory has NOT loaded yet (hasLoadedOnce == false):
            // First consumePendingPushTapTarget MUST initiate DM refresh and RETAIN pendingPushTapTarget!
            controller.requestSwitchSpace(spaceA)
            drainAll()
            val dmCtrl = checkNotNull(controller.directMessagesController)
            assertFalse("DM controller has not loaded yet on cold start", dmCtrl.hasLoadedOnce)
            val coldDmTap = PushTapTarget(
                roomId = dmRoomId,
                eventId = "\$ev_dm_1",
                canonicalIssuer = issuerCommunity,
                organisationId = sharedOrgId,
                channelId = null,
            )
            controller.offerPushTapTarget(coldDmTap)
            assertFalse("First pass triggers DM refresh and waits", controller.consumePendingPushTapTarget(router))
            assertNotNull("pendingPushTapTarget MUST be retained while cold-start DM loads", controller.pendingPushTapTarget)
            assertTrue("DM refresh task was queued", manualWorkers.isNotEmpty())
            drainAll()
            assertTrue("DM controller marks hasLoadedOnce after refresh completes", dmCtrl.hasLoadedOnce)
            // Seed the loaded DM room to verify the next pass opens the DM conversation cleanly
            dmCtrl.seedForTest(listOf(DirectSummary(dmRoomId, listOf("@alice:community.kodera.test"), "Alice")))
            controller.offerPushTapTarget(coldDmTap)
            assertTrue("Once DM directory is loaded, tap resolves and opens DM", controller.consumePendingPushTapTarget(router))
            assertEquals(dmRoomId, router.conversation?.directRoomId)
            assertEquals("\$ev_dm_1", router.conversation?.focusEventId)
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun unifiedPushNewEndpointSendsMessageAckPersistsPendingBeforeListenerAndRegisterSetsShareIdentityOnApi34() {
        val root = Files.createTempDirectory("kodera-up-r3-ack").toFile()
        try {
            val stateStore = PushStateStore(SessionStorage.pushStateFile(root), SoftwareKeys())
            val sentBroadcasts = CopyOnWriteArrayList<Intent>()
            val registerOptions = CopyOnWriteArrayList<android.os.Bundle?>()
            var pendingAtListenerTime: String? = null

            val transport = UnifiedPushTransport(
                context = context,
                stateStore = stateStore,
                broadcastSender = { sentBroadcasts += it },
                distributorResolver = { listOf(UnifiedPushDistributorInfo("io.heckel.ntfy", ntfyCertSha256)) },
                registerBroadcastSender = { intent, options ->
                    sentBroadcasts += intent
                    registerOptions += options
                },
            )
            transport.start(object : AndroidPushTransportListener {
                override fun onEndpointRegistered(registration: PushEndpointRegistration) {
                    // Pending endpoint MUST already be persisted durably BEFORE the listener runs!
                    pendingAtListenerTime = stateStore.loadStrict().pendingEndpoint
                }
                override fun onEndpointUnregistered(reason: String?) = Unit
                override fun onWakeupReceived(wakeup: Dec3WakeupPayload) = Unit
            })

            // 1. REGISTER on API 34 attaches BroadcastOptions with shareIdentityEnabled = true!
            assertTrue(transport.register())
            assertEquals(1, registerOptions.size)
            val opts = registerOptions[0]
            assertNotNull("API 34+ REGISTER must supply BroadcastOptions bundle", opts)
            assertFalse("BroadcastOptions bundle must be non-empty", opts!!.isEmpty)
            val boundToken = checkNotNull(stateStore.loadStrict().unifiedPushInstanceToken)

            // 2. Live NEW_ENDPOINT with messageIdentifier sends MESSAGE_ACK AND persists pendingEndpoint BEFORE listener!
            val newEndpointIntent = Intent(UnifiedPushTransport.ACTION_NEW_ENDPOINT).apply {
                putExtra(UnifiedPushTransport.EXTRA_TOKEN, boundToken)
                putExtra(UnifiedPushTransport.EXTRA_ENDPOINT, validUpEndpoint)
                putExtra(UnifiedPushTransport.EXTRA_MESSAGE_IDENTIFIER, "ep-ack-99")
            }
            assertTrue(transport.handleBroadcast(newEndpointIntent))
            assertEquals("Pending endpoint persisted BEFORE listener invocation", validUpEndpoint, pendingAtListenerTime)
            val ack = sentBroadcasts.last()
            assertEquals(UnifiedPushTransport.ACTION_DISTRIBUTOR_MESSAGE_ACK, ack.action)
            assertEquals("io.heckel.ntfy", ack.`package`)
            assertEquals(boundToken, ack.getStringExtra(UnifiedPushTransport.EXTRA_TOKEN))
            assertEquals("ep-ack-99", ack.getStringExtra(UnifiedPushTransport.EXTRA_MESSAGE_ID))

            // 3. If PushStateStore persistence throws on NEW_ENDPOINT, MUST send NO MESSAGE_ACK and call NO listener!
            val failRoot = Files.createTempDirectory("kodera-up-r4-persist-fail").toFile()
            try {
                val realKeys = SoftwareKeys()
                var failOnWrite = false
                val flakyKeys = object : SessionKeys {
                    override fun existing(): SecretKey? = realKeys.existing()
                    override fun getOrCreate(): SecretKey {
                        if (failOnWrite) throw IllegalStateException("keystore write outage")
                        return realKeys.getOrCreate()
                    }
                    override fun destroy() = realKeys.destroy()
                }
                val flakyStore = PushStateStore(SessionStorage.pushStateFile(failRoot), flakyKeys)
                val ackBroadcasts = CopyOnWriteArrayList<Intent>()
                val listenerCalls = AtomicInteger(0)
                val flakyTransport = UnifiedPushTransport(
                    context = context,
                    stateStore = flakyStore,
                    broadcastSender = { ackBroadcasts += it },
                    distributorResolver = { listOf(UnifiedPushDistributorInfo("io.heckel.ntfy", ntfyCertSha256)) },
                )
                flakyTransport.start(object : AndroidPushTransportListener {
                    override fun onEndpointRegistered(registration: PushEndpointRegistration) { listenerCalls.incrementAndGet() }
                    override fun onEndpointUnregistered(reason: String?) = Unit
                    override fun onWakeupReceived(wakeup: Dec3WakeupPayload) = Unit
                })
                assertTrue(flakyTransport.register())
                val tok = checkNotNull(flakyStore.loadStrict().unifiedPushInstanceToken)
                ackBroadcasts.clear()

                failOnWrite = true
                val failingEndpointIntent = Intent(UnifiedPushTransport.ACTION_NEW_ENDPOINT).apply {
                    putExtra(UnifiedPushTransport.EXTRA_TOKEN, tok)
                    putExtra(UnifiedPushTransport.EXTRA_ENDPOINT, validUpEndpoint2)
                    putExtra(UnifiedPushTransport.EXTRA_MESSAGE_IDENTIFIER, "ep-no-ack-1")
                }
                assertFalse("Persistence failure must return false", flakyTransport.handleBroadcast(failingEndpointIntent))
                assertTrue("No MESSAGE_ACK may be sent when persistence fails", ackBroadcasts.isEmpty())
                assertEquals("Listener must not be called when persistence fails", 0, listenerCalls.get())
            } finally {
                failRoot.deleteRecursively()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun reconcilePushIfPermittedDoesNotSupersedeConcurrentNewerEndpointAndDoesNotEraseNewerPendingRotation() {
        val root = Files.createTempDirectory("kodera-push-r3-reconcile").toFile()
        val orgCommunity = MemberOrganisation(orgCommunityId, "community", "Community", "community", "member", "active")
        val stateStore = PushStateStore(SessionStorage.pushStateFile(root), SoftwareKeys())
        val store = InMemoryOidcSessionStore()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, FakeBackend())
        val manualWorkers = ArrayDeque<Runnable>()
        val controlledWorkers = Executor { task -> manualWorkers.addLast(task) }
        val immediateMain = Executor { it.run() }
        val corePuts = CopyOnWriteArrayList<String>()
        var rotatePendingMidFlight = false

        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediateMain,
            onMainThread = { true },
            workers = controlledWorkers,
            fetchMember = {
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "Member", listOf(orgCommunity)))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId ->
                WorkspaceOutcome.Loaded(
                    WorkspaceSnapshot(
                        organisationId = orgId,
                        state = WorkspaceState.INITIALISED,
                        setup = WorkspaceSetup(WorkspaceSetupState.READY, null),
                        canInitialise = false,
                        id = "77777777-7777-4777-8777-777777777777",
                        categories = emptyList(),
                        uncategorisedChannels = emptyList(),
                    )
                )
            },
            sessionStateDir = SessionStorage.sessionDirectory(root),
            pushStateStore = stateStore,
            registerNativePush = { _, _, payload ->
                corePuts += payload.canonicalPushkey
                if (rotatePendingMidFlight) {
                    rotatePendingMidFlight = false
                    // Simulate a newer NEW_ENDPOINT arriving while endpoint A's PUT is in flight!
                    stateStore.update { prev ->
                        prev.copy(
                            pendingTransport = NativePushTransport.UNIFIED_PUSH.wireValue,
                            pendingEndpoint = validUpEndpoint2,
                            pendingUnregister = false,
                        )
                    }
                }
            },
        )
        fun drainAll() {
            while (manualWorkers.isNotEmpty()) {
                manualWorkers.removeFirst().run()
            }
        }
        try {
            controller.onForeground()
            controller.start()
            drainAll()
            controller.signIn(issuerCommunity, orgCommunityId, "community")
            drainAll()

            // Seed persisted pending endpoint A, queue reconcilePushIfPermitted, THEN BEFORE draining
            // queue a newer registerNativePushEndpoint(B): reconcile MUST NOT supersede B!
            stateStore.update { prev ->
                prev.copy(
                    pendingTransport = NativePushTransport.UNIFIED_PUSH.wireValue,
                    pendingEndpoint = validUpEndpoint,
                )
            }
            var reconcileResult: Boolean? = null
            var registerBResult: Boolean? = null
            controller.reconcilePushIfPermitted(notificationsPermitted = true) { reconcileResult = it }
            controller.registerNativePushEndpoint(PushEndpointRegistration.UnifiedPush(validUpEndpoint2)) { registerBResult = it }
            drainAll()

            assertEquals("Queued reconcile must yield to newer registerNativePushEndpoint", false, reconcileResult)
            assertEquals(true, registerBResult)
            assertEquals("Only newer endpoint B should be PUT on Core", listOf(validUpEndpoint2), corePuts.toList())

            // Now prove that when endpoint A succeeds while newer endpoint B arrived mid-flight in PushStateStore,
            // A's completion MUST NOT erase B's pendingEndpoint!
            corePuts.clear()
            stateStore.update { prev ->
                prev.copy(
                    pendingTransport = NativePushTransport.UNIFIED_PUSH.wireValue,
                    pendingEndpoint = validUpEndpoint,
                )
            }
            rotatePendingMidFlight = true
            controller.registerNativePushEndpoint(PushEndpointRegistration.UnifiedPush(validUpEndpoint))
            drainAll()
            assertEquals(
                "Completion of endpoint A must preserve newer mid-flight pendingEndpoint B",
                validUpEndpoint2,
                stateStore.loadStrict().pendingEndpoint,
            )
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun rollbackReRegistrationSupersedesDeferredCoreDeleteAndSignInAdditionalSpaceDeletesBeforeRetirement() {
        val root = Files.createTempDirectory("kodera-push-r3-rollback-signin").toFile()
        val orgCommunity = MemberOrganisation(orgCommunityId, "community", "Community", "community", "member", "active")
        val orgBeta = MemberOrganisation(orgBetaId, "beta-corp", "Beta Corp", "beta-sa", "member", "active")
        val stateStore = PushStateStore(SessionStorage.pushStateFile(root), SoftwareKeys())
        val cleanupStore = PushCleanupStore(SessionStorage.pushCleanupDirectory(root), SoftwareKeys(), LoopbackPolicy.REFUSE)
        val store = InMemoryOidcSessionStore()
        val failAuthorize = AtomicBoolean(false)
        val backend = object : AuthorizationBackend {
            override fun authorize(issuer: AdmittedIssuer, configuration: SignInConfiguration): StoredGrant {
                if (failAuthorize.get()) throw io.kodera.android.client.SignInException(io.kodera.android.client.SignInFailure.CANCELLED)
                return StoredGrant(issuer.issuer, "grant-${issuer.realm}", subject = "sub-${issuer.realm}")
            }
            override fun freshAccessToken(grant: StoredGrant, forceRefresh: Boolean) = FreshToken("tok-${grant.state}", grant)
            override fun revoke(grant: StoredGrant, issuer: AdmittedIssuer, configuration: SignInConfiguration) = Unit
            override fun authenticatedSubject(grant: StoredGrant): String = "sub-${grant.state}"
        }
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, backend)
        val immediate = Executor { it.run() }

        val corePuts = CopyOnWriteArrayList<Pair<String?, String>>()
        val coreDeleteLiveChecks = CopyOnWriteArrayList<Pair<String?, Boolean>>()
        val matrixPusherSets = CopyOnWriteArrayList<MatrixPusherRegistration>()
        val matrixDeleteCalls = CopyOnWriteArrayList<Pair<String, String>>()
        val coreDeleteShouldFail = AtomicBoolean(false)
        val matrixDeleteShouldFail = AtomicBoolean(false)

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
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId ->
                WorkspaceOutcome.Loaded(
                    WorkspaceSnapshot(
                        organisationId = orgId,
                        state = WorkspaceState.INITIALISED,
                        setup = WorkspaceSetup(WorkspaceSetupState.READY, null),
                        canInitialise = false,
                        id = "77777777-7777-4777-8777-777777777777",
                        categories = emptyList(),
                        uncategorisedChannels = emptyList(),
                    )
                )
            },
            sessionStateDir = SessionStorage.sessionDirectory(root),
            pushStateStore = stateStore,
            pushCleanupStore = cleanupStore,
            registerNativePush = { _, devId, _ ->
                corePuts += service.captureAcceptedOwner()?.session?.issuer to devId
            },
            revokePush = { coordinator, _ ->
                if (coreDeleteShouldFail.get()) throw RuntimeException("offline")
                val reqField = coordinator.javaClass.getDeclaredField("requester")
                reqField.isAccessible = true
                val requester = reqField.get(coordinator) as CoreRequester
                val tokensField = requester.javaClass.getDeclaredField("tokens")
                tokensField.isAccessible = true
                val tokenProvider = tokensField.get(requester) as io.kodera.android.client.AccessTokenProvider
                val live = runCatching { tokenProvider.accessToken(forceRefresh = false) }.isSuccess
                coreDeleteLiveChecks += service.captureAcceptedOwner()?.session?.issuer to live
            },
            setMatrixPusher = { _, reg, _ -> matrixPusherSets += reg },
            deleteMatrixPusher = { origin, _, pushkey, _ ->
                if (matrixDeleteShouldFail.get()) false
                else {
                    matrixDeleteCalls += origin to pushkey
                    true
                }
            },
        )
        try {
            controller.onForeground()
            controller.start()
            controller.signIn(issuerCommunity, orgCommunityId, "community")
            controller.registerNativePushEndpoint(PushEndpointRegistration.UnifiedPush(validUpEndpoint))
            assertEquals(1, corePuts.size)

            // 1. signInAdditionalSpace to Beta (succeeds): Core DELETE for Community MUST run BEFORE owner retirement!
            controller.signInAdditionalSpace(issuerBeta, orgBetaId, "beta-corp")
            assertEquals("signInAdditionalSpace must delete departing issuer Core push with live owner", 1, coreDeleteLiveChecks.size)
            assertEquals(issuerCommunity to true, coreDeleteLiveChecks[0])
            assertTrue("Destination Beta push provisioned after signInAdditionalSpace", corePuts.any { it.first == issuerBeta })

            // Attach an active Matrix session on Beta so BOTH Core AND Matrix pushers are active before rollback test!
            val betaHsOrigin = url(ConnectionPolicy.HTTPS, "beta-corp.matrix.kodera.test")
            val activeMatrixField = SessionController::class.java.getDeclaredField("activeMatrixSession")
            activeMatrixField.isAccessible = true
            activeMatrixField.set(
                controller,
                PersistedMatrixSession(
                    homeserverOrigin = betaHsOrigin,
                    serverName = "beta-corp.matrix.kodera.test",
                    userId = "@u:beta-corp.matrix.kodera.test",
                    deviceId = "KDRBETA000000000000000001",
                    accessToken = "mtx_beta_tok",
                    refreshToken = "mtx_beta_ref",
                ),
            )
            controller.registerNativePushEndpoint(PushEndpointRegistration.UnifiedPush(validUpEndpoint))
            assertTrue("Beta Matrix pusher registered", matrixPusherSets.any { it.organisationId == orgBetaId })

            // 2. Dedicated-issuer switch to expired Community while BOTH Core DELETE AND Matrix delete fail transiently ->
            //    Rollback re-reconciles Beta -> supersedes BOTH deferred Core DELETE AND deferred Matrix delete!
            store.wipe(issuerCommunity)
            val communitySpace = controller.knownSpaces.first { it.organisationId == orgCommunityId }
            coreDeleteShouldFail.set(true)
            matrixDeleteShouldFail.set(true)
            val matrixSetsBeforeRollback = matrixPusherSets.size
            controller.requestSwitchSpace(communitySpace)
            assertNotNull(controller.pendingSpaceReauth)
            assertTrue("Beta Matrix pusher restored on rollback", matrixPusherSets.size > matrixSetsBeforeRollback)
            assertTrue(
                "Deferred Core DELETE for Beta must be superseded on rollback re-registration",
                cleanupStore.pending().none { it.issuer == issuerBeta && it.corePending },
            )
            assertTrue(
                "Deferred Matrix deletePusher for Beta must be superseded on rollback re-registration",
                cleanupStore.pending().none { it.matrixHomeserverOrigin == betaHsOrigin && it.matrixPending },
            )
            // Network returns and retrySignOuts() runs: ZERO Core DELETEs and ZERO Matrix deletes fire for restored Beta!
            coreDeleteShouldFail.set(false)
            matrixDeleteShouldFail.set(false)
            val coreDeletesBeforeRetry = coreDeleteLiveChecks.size
            val matrixDeletesBeforeRetry = matrixDeleteCalls.size
            controller.retrySignOuts()
            assertEquals("Superseding prevents delayed replay from revoking restored Beta Core push", coreDeletesBeforeRetry, coreDeleteLiveChecks.size)
            assertEquals("Superseding prevents delayed replay from revoking restored Beta Matrix pusher", matrixDeletesBeforeRetry, matrixDeleteCalls.size)

            // 3. Cancelled interactive signInAdditionalSpace back to Community restores Beta's push!
            failAuthorize.set(true)
            val putsBeforeCancelledSignIn = corePuts.size
            controller.signInAdditionalSpace(issuerCommunity, orgCommunityId, "community")
            assertTrue("Cancelled signInAdditionalSpace must restore previous space push", corePuts.size > putsBeforeCancelledSignIn && corePuts.last().first == issuerBeta)
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun signOutAndColdRecoveryPreserveRecoveryObligationWhenEnqueueOrStateWipeFails() {
        val root = Files.createTempDirectory("kodera-push-r3-fail-closed").toFile()
        val orgCommunity = MemberOrganisation(orgCommunityId, "community", "Community", "community", "member", "active")
        val realKeys = SoftwareKeys()
        var cleanupKeysBroken = false
        val flakyCleanupKeys = object : SessionKeys {
            override fun existing(): SecretKey? {
                if (cleanupKeysBroken) throw IllegalStateException("keystore down")
                return realKeys.existing()
            }
            override fun getOrCreate(): SecretKey {
                if (cleanupKeysBroken) throw IllegalStateException("keystore down")
                return realKeys.getOrCreate()
            }
            override fun destroy() = realKeys.destroy()
        }
        val stateStore = PushStateStore(SessionStorage.pushStateFile(root), SoftwareKeys())
        val cleanupStore = PushCleanupStore(SessionStorage.pushCleanupDirectory(root), flakyCleanupKeys, LoopbackPolicy.REFUSE)
        val store = InMemoryOidcSessionStore()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, FakeBackend())
        val immediate = Executor { it.run() }

        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediate,
            onMainThread = { true },
            workers = immediate,
            fetchMember = {
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "Member", listOf(orgCommunity)))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId ->
                WorkspaceOutcome.Loaded(
                    WorkspaceSnapshot(
                        organisationId = orgId,
                        state = WorkspaceState.INITIALISED,
                        setup = WorkspaceSetup(WorkspaceSetupState.READY, null),
                        canInitialise = false,
                        id = "77777777-7777-4777-8777-777777777777",
                        categories = emptyList(),
                        uncategorisedChannels = emptyList(),
                    )
                )
            },
            sessionStateDir = SessionStorage.sessionDirectory(root),
            pushStateStore = stateStore,
            pushCleanupStore = cleanupStore,
            registerNativePush = { _, _, _ -> },
            revokePush = { _, _ -> throw RuntimeException("offline") },
        )
        try {
            controller.onForeground()
            controller.start()
            controller.signIn(issuerCommunity, orgCommunityId, "community")
            controller.registerNativePushEndpoint(PushEndpointRegistration.UnifiedPush(validUpEndpoint))

            // 1. Both enqueue (Keystore down) AND direct Core DELETE (offline) fail during signOut():
            //    MUST preserve push-device-id.txt, unwiped recovery marker, notice, and signOutFinishing!
            cleanupKeysBroken = true
            controller.signOut()
            assertEquals(SessionPhase.SignedOut, controller.phase)
            assertTrue(
                "push-device-id.txt must be preserved when enqueue & direct delete both fail",
                SessionStorage.pushDeviceIdFile(SessionStorage.sessionDirectory(root)).isFile,
            )
            assertTrue(
                "Recovery marker must remain on disk when cleanup obligation was not persisted",
                SessionStorage.unwipedMarkerFile(SessionStorage.sessionDirectory(root)).isFile,
            )
            assertEquals(R.string.session_not_wiped, controller.notice)
            assertTrue(controller.signOutFinishing)
            controller.close()

            // 2. Cold recovery when PushStateStore.wipe() returns false (simulate non-empty directory at push-state.bin path):
            //    MUST propagate wipe() == false and preserve the unwiped recovery marker!
            cleanupKeysBroken = false
            val pushStatePath = SessionStorage.pushStateFile(root)
            pushStatePath.delete()
            pushStatePath.mkdirs()
            File(pushStatePath, "blocker").writeText("cannot-delete-dir")
            assertFalse("Sanity: wipe() returns false for non-empty directory", stateStore.wipe())

            val coldController = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = KoderaSignInService(config, store, FakeBackend()),
                main = immediate,
                onMainThread = { true },
                workers = immediate,
                sessionStateDir = SessionStorage.sessionDirectory(root),
                pushStateStore = stateStore,
                pushCleanupStore = cleanupStore,
                revokePush = { _, _ -> },
            )
            try {
                coldController.start()
                assertEquals(SessionPhase.SignedOut, coldController.phase)
                assertTrue(
                    "Recovery marker must stay intact when PushStateStore.wipe() returns false",
                    SessionStorage.unwipedMarkerFile(SessionStorage.sessionDirectory(root)).isFile,
                )
                assertTrue(
                    "push-device-id.txt must stay intact when PushStateStore.wipe() returns false",
                    SessionStorage.pushDeviceIdFile(SessionStorage.sessionDirectory(root)).isFile,
                )
                assertEquals(R.string.session_not_wiped, coldController.notice)
            } finally {
                coldController.close()
                pushStatePath.deleteRecursively()
            }
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun realUnifiedPushTransportUnregistersBeforeWipeAndLeavesPushStateAbsentOnSignOutAndColdRecovery() {
        val root = Files.createTempDirectory("kodera-push-r5-unreg-order").toFile()
        val orgCommunity = MemberOrganisation(orgCommunityId, "community", "Community", "community", "member", "active")
        val stateKeys = SoftwareKeys()
        val stateFile = SessionStorage.pushStateFile(root)
        val stateStore = PushStateStore(stateFile, stateKeys)
        val cleanupStore = PushCleanupStore(SessionStorage.pushCleanupDirectory(root), SoftwareKeys(), LoopbackPolicy.REFUSE)
        val sentBroadcasts = CopyOnWriteArrayList<Intent>()
        val realTransport = UnifiedPushTransport(
            context = context,
            stateStore = stateStore,
            broadcastSender = { sentBroadcasts += it },
            distributorResolver = { listOf(UnifiedPushDistributorInfo("io.heckel.ntfy", ntfyCertSha256)) },
        )
        val store = InMemoryOidcSessionStore()
        val appClient = "test-mobile-client"
        val config = SignInConfiguration(appClient, setOf(issuerOrigin), LoopbackPolicy.REFUSE)
        val service = KoderaSignInService(config, store, FakeBackend())
        val immediate = Executor { it.run() }

        val controller = SessionController(
            deployment = Deployment(null, config, coreOrigin, null, null),
            backend = null,
            service = service,
            main = immediate,
            onMainThread = { true },
            workers = immediate,
            fetchMember = {
                MeOutcome.Member(MemberProfile("66666666-6666-4666-8666-666666666666", "m@kodera.test", "Member", listOf(orgCommunity)))
            },
            requestListBlocks = { _, _, _, _ -> io.kodera.android.client.SafetyOutcome.Accepted(io.kodera.android.client.BlockedMembersPage(emptyList(), false, null)) },
            fetchWorkspace = { _, orgId ->
                WorkspaceOutcome.Loaded(
                    WorkspaceSnapshot(
                        organisationId = orgId,
                        state = WorkspaceState.INITIALISED,
                        setup = WorkspaceSetup(WorkspaceSetupState.READY, null),
                        canInitialise = false,
                        id = "77777777-7777-4777-8777-777777777777",
                        categories = emptyList(),
                        uncategorisedChannels = emptyList(),
                    )
                )
            },
            sessionStateDir = SessionStorage.sessionDirectory(root),
            pushStateStore = stateStore,
            pushCleanupStore = cleanupStore,
            pushTransport = realTransport,
            registerNativePush = { _, _, _ -> },
            revokePush = { _, _ -> },
        )
        try {
            controller.onForeground()
            controller.start()
            controller.signIn(issuerCommunity, orgCommunityId, "community")
            controller.reconcilePushIfPermitted(notificationsPermitted = true)
            val boundToken1 = checkNotNull(stateStore.loadStrict().unifiedPushInstanceToken)
            assertTrue(
                realTransport.handleBroadcast(
                    Intent(UnifiedPushTransport.ACTION_NEW_ENDPOINT).apply {
                        putExtra(UnifiedPushTransport.EXTRA_TOKEN, boundToken1)
                        putExtra(UnifiedPushTransport.EXTRA_ENDPOINT, validUpEndpoint)
                    }
                )
            )
            assertTrue("push-state.bin exists before signOut", stateFile.isFile)
            sentBroadcasts.clear()

            // 1. Global signOut(): sends ACTION_DISTRIBUTOR_UNREGISTER with bound token AND leaves push-state.bin absent!
            controller.signOut()
            val unregBroadcast1 = sentBroadcasts.firstOrNull { it.action == UnifiedPushTransport.ACTION_DISTRIBUTOR_UNREGISTER }
            assertNotNull("signOut must dispatch ACTION_DISTRIBUTOR_UNREGISTER BEFORE wiping push-state.bin", unregBroadcast1)
            assertEquals("io.heckel.ntfy", unregBroadcast1!!.`package`)
            assertEquals(boundToken1, unregBroadcast1.getStringExtra(UnifiedPushTransport.EXTRA_TOKEN))
            assertFalse("push-state.bin MUST remain absent after signOut", stateFile.exists())
            assertNull("PushStateStore Keystore key must stay destroyed after signOut", stateKeys.existing())

            // Calling unregister() again on an already-wiped store must NOT recreate push-state.bin or mint a key!
            realTransport.unregister()
            assertFalse("Redundant unregister() must not recreate push-state.bin", stateFile.exists())
            assertNull("Redundant unregister() must not mint a new Keystore key", stateKeys.existing())

            // 2. Cold recoverInterruptedSignOut(): sends ACTION_DISTRIBUTOR_UNREGISTER AND leaves push-state.bin absent!
            controller.signIn(issuerCommunity, orgCommunityId, "community")
            controller.reconcilePushIfPermitted(notificationsPermitted = true)
            val boundToken2 = checkNotNull(stateStore.loadStrict().unifiedPushInstanceToken)
            assertTrue(
                realTransport.handleBroadcast(
                    Intent(UnifiedPushTransport.ACTION_NEW_ENDPOINT).apply {
                        putExtra(UnifiedPushTransport.EXTRA_TOKEN, boundToken2)
                        putExtra(UnifiedPushTransport.EXTRA_ENDPOINT, validUpEndpoint2)
                    }
                )
            )
            assertTrue(stateFile.isFile)
            SessionStorage.unwipedMarkerFile(SessionStorage.sessionDirectory(root)).writeText("1\n$orgCommunityId\t$issuerCommunity\n")
            controller.close()

            val coldBroadcasts = CopyOnWriteArrayList<Intent>()
            val coldTransport = UnifiedPushTransport(
                context = context,
                stateStore = stateStore,
                broadcastSender = { coldBroadcasts += it },
                distributorResolver = { listOf(UnifiedPushDistributorInfo("io.heckel.ntfy", ntfyCertSha256)) },
            )
            val coldController = SessionController(
                deployment = Deployment(null, config, coreOrigin, null, null),
                backend = null,
                service = KoderaSignInService(config, store, FakeBackend()),
                main = immediate,
                onMainThread = { true },
                workers = immediate,
                sessionStateDir = SessionStorage.sessionDirectory(root),
                pushStateStore = stateStore,
                pushCleanupStore = cleanupStore,
                pushTransport = coldTransport,
                revokePush = { _, _ -> },
            )
            try {
                coldController.start()
                assertEquals(SessionPhase.SignedOut, coldController.phase)
                val unregBroadcast2 = coldBroadcasts.firstOrNull { it.action == UnifiedPushTransport.ACTION_DISTRIBUTOR_UNREGISTER }
                assertNotNull("Cold recovery must dispatch ACTION_DISTRIBUTOR_UNREGISTER BEFORE wiping push-state.bin", unregBroadcast2)
                assertEquals("io.heckel.ntfy", unregBroadcast2!!.`package`)
                assertEquals(boundToken2, unregBroadcast2.getStringExtra(UnifiedPushTransport.EXTRA_TOKEN))
                assertFalse("push-state.bin MUST remain absent after cold recovery", stateFile.exists())
                assertNull("PushStateStore Keystore key must stay destroyed after cold recovery", stateKeys.existing())
            } finally {
                coldController.close()
            }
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
