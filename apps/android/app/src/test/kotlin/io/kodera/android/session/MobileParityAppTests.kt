package io.kodera.android.session

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.kodera.android.R
import io.kodera.android.app.AppRouter
import io.kodera.android.app.AppTab
import io.kodera.android.app.DeepLinkOutcome
import io.kodera.android.app.DeepLinkParser
import io.kodera.android.app.DeepLinkTarget
import io.kodera.android.client.AttachmentDownloadMetadata
import io.kodera.android.client.AttachmentUploadPayload
import io.kodera.android.client.BootstrappedMatrixRoom
import io.kodera.android.client.ChannelConversationTransport
import io.kodera.android.client.MatrixClientError
import io.kodera.android.client.MatrixClientException
import io.kodera.android.client.MatrixDirectSyncSnapshot
import io.kodera.android.client.MatrixRawTimelineEvent
import io.kodera.android.client.MatrixRoomSyncDelta
import io.kodera.android.client.MatrixSyncBatch
import io.kodera.android.client.SessionFence
import io.kodera.android.client.WorkspaceChannel
import io.kodera.android.client.WorkspaceChannelLifecycle
import io.kodera.android.client.WorkspaceMemberDirectoryEntry
import io.kodera.android.domain.AttachmentMetadataRef
import io.kodera.android.domain.AttachmentMimeType
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.domain.DirectMap
import io.kodera.android.domain.DirectSummary
import io.kodera.android.domain.PendingDirectInvite
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.ui.screens.AttachmentPreviewState
import io.kodera.android.ui.screens.DirectMessagesScreen
import io.kodera.android.ui.screens.formatAttachmentSize
import io.kodera.android.ui.theme.KoderaTheme
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w393dp-h852dp-notnight-xxhdpi")
class MobileParityAppTests : DebugComposeTest() {
    private val orgId = "01943f15-1111-7222-8333-123456789abc"
    private val channelId = "01943f15-1111-7222-8333-123456789abd"
    private val attachmentId = "01943f15-2222-7222-8333-123456789abc"
    private val dmRoomId = "!dm_room_1:acme.kodera.test"
    private fun label(id: Int) = RuntimeEnvironment.getApplication().getString(id)
    private fun link(path: String) = "https:" + "//app.kodera.io$path"

    private class ParityFakeTransport(
        override val ownUserId: String = "@me:acme.kodera.test",
    ) : ChannelConversationTransport {
        val uploadedRoomIds = mutableListOf<String>()
        val cancelledAttachmentIds = mutableListOf<String>()
        val joinedRooms = mutableListOf<String>()
        val leftRooms = mutableListOf<String>()
        val createdDirectPeers = mutableListOf<List<String>>()
        var storedDirectMap: DirectMap = emptyMap()
        var failDownload = false
        var failSendMessage = false
        var overviewSnapshot: MatrixDirectSyncSnapshot = MatrixDirectSyncSnapshot(
            nextBatch = "s1",
            directMap = emptyMap(),
            pendingInvites = emptyList(),
            joinedDirects = emptyList(),
        )
        var timelineEvents: List<MatrixRawTimelineEvent> = emptyList()

        override fun bootstrapRoom(organisationId: String, channelId: String): BootstrappedMatrixRoom =
            BootstrappedMatrixRoom(
                roomId = "!ch_room:acme.kodera.test",
                initialBatch = MatrixSyncBatch(
                    nextBatch = "b1",
                    roomEvents = mapOf("!ch_room:acme.kodera.test" to timelineEvents),
                    roomDeltas = mapOf("!ch_room:acme.kodera.test" to MatrixRoomSyncDelta(timelineEvents)),
                    plaintextAllowedRooms = setOf("!ch_room:acme.kodera.test"),
                ),
            )

        override fun bootstrapDirectRoom(organisationId: String, roomId: String, syncFence: SessionFence?): BootstrappedMatrixRoom =
            BootstrappedMatrixRoom(
                roomId = roomId,
                initialBatch = MatrixSyncBatch(
                    nextBatch = "b_dm_1",
                    roomEvents = mapOf(roomId to timelineEvents),
                    roomDeltas = mapOf(roomId to MatrixRoomSyncDelta(timelineEvents)),
                    plaintextAllowedRooms = setOf(roomId),
                ),
            )

        override fun syncRoom(roomId: String, since: String?): MatrixSyncBatch = MatrixSyncBatch(
            nextBatch = "b2",
            roomEvents = emptyMap(),
            plaintextAllowedRooms = setOf(roomId),
        )

        override fun sendMessage(
            roomId: String,
            transactionId: String,
            body: String,
            replyToEventId: String?,
            attachments: List<AttachmentMetadataRef>,
        ): String {
            if (failSendMessage) throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
            return "\$evt_sent"
        }

        override fun editMessage(roomId: String, transactionId: String, targetEventId: String, newBody: String): String = "\$ed"
        override fun redactEvent(roomId: String, transactionId: String, targetEventId: String): String = "\$red"
        override fun sendReaction(roomId: String, transactionId: String, targetEventId: String, emojiKey: String): String = "\$rx"

        override fun uploadAttachment(
            organisationId: String,
            channelId: String,
            payload: AttachmentUploadPayload,
        ): AttachmentMetadataRef = AttachmentMetadataRef.create(
            id = "01943f15-9999-7222-8333-123456789abc",
            filename = payload.filename,
            contentType = payload.contentType,
            sizeBytes = payload.sizeBytes,
        )

        override fun uploadRoomAttachment(
            organisationId: String,
            roomId: String,
            payload: AttachmentUploadPayload,
        ): AttachmentMetadataRef {
            uploadedRoomIds += roomId
            return AttachmentMetadataRef.create(
                id = "01943f15-8888-7222-8333-123456789abc",
                filename = payload.filename,
                contentType = payload.contentType,
                sizeBytes = payload.sizeBytes,
            )
        }

        override fun resolveAttachmentDownload(organisationId: String, attachmentId: String): AttachmentDownloadMetadata {
            if (failDownload) throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
            return AttachmentDownloadMetadata(
                id = attachmentId,
                filename = "brief.txt",
                contentType = AttachmentMimeType.PLAIN_TEXT,
                sizeBytes = 11,
                sha256 = "a".repeat(64),
                downloadUrl = "https:" + "//storage.kodera.test/brief.txt",
                expiresAt = "2026-12-31T00:00:00Z",
            )
        }

        override fun downloadAttachmentBytes(downloadUrl: String, maxBytes: Int): ByteArray {
            if (failDownload) throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
            return "hello world".toByteArray(Charsets.UTF_8)
        }

        override fun cancelAttachmentUpload(organisationId: String, attachmentId: String) {
            cancelledAttachmentIds += attachmentId
        }

        override fun joinRoom(roomId: String) {
            joinedRooms += roomId
        }

        override fun leaveRoom(roomId: String) {
            leftRooms += roomId
        }

        override fun getDirectAccountData(): DirectMap = storedDirectMap

        override fun setDirectAccountData(map: DirectMap) {
            storedDirectMap = map
        }

        override fun createDirectRoom(inviteUserIds: List<String>): String {
            createdDirectPeers += inviteUserIds
            return "!created_dm_${createdDirectPeers.size}:acme.kodera.test"
        }

        override fun syncDirectOverview(
            since: String?,
            existingDirectMap: DirectMap,
            syncFence: SessionFence?,
        ): MatrixDirectSyncSnapshot = overviewSnapshot
    }

    // ── B5: Attachment Preview, Retry, DM roomId Upload & Cancel ──────────

    @Test
    fun attachmentPreviewLoadsRetriesAndFormatsSizesInEnAndFr() {
        val transport = ParityFakeTransport()
        val scope = ChannelConversationScope(
            organisationId = orgId,
            channelId = channelId,
            channelName = "General",
            channelTopic = "",
            kind = ChannelKind.TEXT,
            roomState = ChannelRoomState.READY,
            isConfidential = false,
        )
        val controller = ChannelConversationController(scope, transport)
        val ref = AttachmentMetadataRef.create(attachmentId, "brief.txt", AttachmentMimeType.PLAIN_TEXT, 11)

        transport.failDownload = true
        controller.openAttachmentPreview(ref)
        assertTrue(controller.attachmentPreviewState is AttachmentPreviewState.Failed)

        transport.failDownload = false
        controller.retryAttachmentPreview()
        val ready = controller.attachmentPreviewState as AttachmentPreviewState.Ready
        assertArrayEquals("hello world".toByteArray(Charsets.UTF_8), ready.bytes)
        controller.dismissAttachmentPreview()
        assertNull(controller.attachmentPreviewState)

        assertEquals("512 B", formatAttachmentSize(512, Locale.ENGLISH))
        assertEquals("512 o", formatAttachmentSize(512, Locale.FRENCH))
        assertEquals("2.5 KB", formatAttachmentSize(2500, Locale.ENGLISH))
        assertEquals("2,5 Ko", formatAttachmentSize(2500, Locale.FRENCH))
        assertEquals("1.5 MB", formatAttachmentSize(1_500_000, Locale.ENGLISH))
        assertEquals("1,5 Mo", formatAttachmentSize(1_500_000, Locale.FRENCH))
        controller.clear()
    }

    @Test
    fun dmConversationUsesRoomIdAttachmentUploadAndCancelsUploadedOnFailedDelete() {
        val transport = ParityFakeTransport().apply { failSendMessage = true }
        val summary = DirectSummary(dmRoomId, listOf("@alice:acme.kodera.test"), "Alice")
        val scope = ChannelConversationScope.fromDirect(orgId, summary)!!
        assertTrue(scope.isDirectMessage)

        val controller = ChannelConversationController(scope, transport)
        controller.bootstrap()
        controller.stageAttachment(AttachmentUploadPayload("doc.txt", AttachmentMimeType.PLAIN_TEXT, "abc".toByteArray()))
        controller.sendComposerMessage()

        assertEquals(listOf(dmRoomId), transport.uploadedRoomIds)
        val failedTxn = controller.messages.first().transactionId!!
        assertTrue(controller.deleteFailedMessage(failedTxn))
        assertEquals(listOf("01943f15-8888-7222-8333-123456789abc"), transport.cancelledAttachmentIds)
        controller.clear()
    }

    // ── B6: DirectMessagesController & Screen ─────────────────────────────

    @Test
    fun directMessagesControllerSyncsAcceptsDeclinesAndStartsOrReusesDms() {
        val transport = ParityFakeTransport()
        val invite = PendingDirectInvite("!inv1:acme.kodera.test", "@bob:acme.kodera.test", "Bob Martin")
        val existingDm = DirectSummary(dmRoomId, listOf("@alice:acme.kodera.test"), "Alice", unread = 2, lastPreview = "Salut")
        transport.storedDirectMap = mapOf("@alice:acme.kodera.test" to listOf(dmRoomId))
        transport.overviewSnapshot = MatrixDirectSyncSnapshot(
            nextBatch = "s2",
            directMap = transport.storedDirectMap,
            pendingInvites = listOf(invite),
            joinedDirects = listOf(existingDm),
        )

        val controller = DirectMessagesController(orgId, { transport })
        controller.refresh()
        assertEquals(1, controller.directs.size)
        assertEquals(1, controller.pendingInvites.size)

        // Reuse existing DM for Alice without creating a duplicate room.
        var opened: DirectSummary? = null
        controller.startConversation(listOf("@alice:acme.kodera.test")) { opened = it }
        assertEquals(dmRoomId, opened?.roomId)
        assertTrue(transport.createdDirectPeers.isEmpty())

        // Create new DM for Carol.
        controller.startConversation(listOf("@carol:acme.kodera.test")) { opened = it }
        assertEquals("!created_dm_1:acme.kodera.test", opened?.roomId)
        assertEquals(listOf(listOf("@carol:acme.kodera.test")), transport.createdDirectPeers)
        assertEquals(listOf("!created_dm_1:acme.kodera.test"), transport.storedDirectMap["@carol:acme.kodera.test"])

        // Accept pending invite from Bob -> joins room and updates m.direct.
        controller.acceptInvite(invite)
        assertEquals(listOf("!inv1:acme.kodera.test"), transport.joinedRooms)
        assertTrue(controller.pendingInvites.isEmpty())
        assertEquals(listOf("!inv1:acme.kodera.test"), transport.storedDirectMap["@bob:acme.kodera.test"])

        // Decline another invite -> leaves room.
        val invite2 = PendingDirectInvite("!inv2:acme.kodera.test", "@dave:acme.kodera.test", "Dave")
        controller.seedForTest(controller.directs, listOf(invite2))
        controller.declineInvite(invite2)
        assertEquals(listOf("!inv2:acme.kodera.test"), transport.leftRooms)
        assertTrue(controller.pendingInvites.isEmpty())
        controller.close()
    }

    @Test
    fun directMessagesScreenRendersPendingInvitesAndDmRows() {
        val controller = DirectMessagesController(orgId, { ParityFakeTransport() })
        val dm = DirectSummary(dmRoomId, listOf("@alice:acme.kodera.test"), "Alice Dupont", unread = 4, lastPreview = "Rendez-vous 14h")
        val invite = PendingDirectInvite("!inv1:acme.kodera.test", "@bob:acme.kodera.test", "Bob Martin")
        controller.seedForTest(
            items = listOf(dm),
            invites = listOf(invite),
            members = listOf(WorkspaceMemberDirectoryEntry("01943f15-5555-7222-8333-123456789abc", orgId, "Claire", "org_member", "active")),
        )
        var openedRoomId: String? = null
        compose.setContent {
            KoderaTheme {
                DirectMessagesScreen(
                    controller = controller,
                    actionsEnabled = true,
                    onOpenDirect = { openedRoomId = it.roomId },
                )
            }
        }
        compose.onNodeWithText("Alice Dupont").assertIsDisplayed().performClick()
        assertEquals(dmRoomId, openedRoomId)
        compose.onNodeWithText("Bob Martin").assertIsDisplayed()
        compose.onNodeWithText(label(R.string.direct_messages_accept)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.direct_messages_decline)).assertIsDisplayed()
        controller.close()
    }

    // ── B7: In-Conversation Search & B3: Invite Button Gating ─────────────

    @Test
    fun conversationSearchMatchesAccentsAndAttachmentsAndGatesInviteStrictlyOnCanInvite() {
        val transport = ParityFakeTransport().apply {
            timelineEvents = listOf(
                MatrixRawTimelineEvent(
                    type = "m.room.message",
                    eventId = "\$m1",
                    sender = "@alice:acme.kodera.test",
                    originServerTs = 1_000L,
                    msgtype = "m.text",
                    body = "Compte rendu d’été",
                ),
                MatrixRawTimelineEvent(
                    type = "m.room.message",
                    eventId = "\$m2",
                    sender = "@bob:acme.kodera.test",
                    originServerTs = 2_000L,
                    msgtype = "m.text",
                    body = "Document joint",
                    attachments = listOf(AttachmentMetadataRef.create(attachmentId, "bilan-annuel.pdf", AttachmentMimeType.PDF, 1024)),
                ),
            )
        }
        val restrictedChannel = WorkspaceChannel(
            id = channelId,
            kind = ChannelKind.TEXT,
            name = "General",
            templateKey = null,
            topic = "",
            lifecycle = WorkspaceChannelLifecycle.ACTIVE,
            roomState = ChannelRoomState.READY,
            isConfidential = false,
            canInvite = false,
        )
        val controller = ChannelConversationController(
            ChannelConversationScope.fromChannel(orgId, restrictedChannel)!!,
            transport,
        )
        controller.bootstrap()

        val hits1 = controller.searchLoadedMessages("compte ete")
        assertEquals(listOf("\$m1"), hits1.messages.map { it.eventId })
        val hits2 = controller.searchLoadedMessages("bilan pdf")
        assertEquals(listOf("\$m2"), hits2.messages.map { it.eventId })

        compose.setContent {
            KoderaTheme {
                ChannelConversationScreen(
                    controller = controller,
                    onBack = {},
                    onInvite = {},
                )
            }
        }
        // canInvite == false -> Invite button MUST NOT appear even if onInvite callback is supplied.
        compose.onNodeWithContentDescription(label(R.string.prod_invite_action)).assertDoesNotExist()
        // Search button appears because messages are loaded.
        compose.onNodeWithContentDescription(label(R.string.search_conversation_action)).assertIsDisplayed()
        controller.clear()
    }

    // ── B14: Production Invite Deep Link Parsing & Router Consumption ─────

    @Test
    fun deepLinkParserHandlesWorkspaceAndOrgInvitesWithoutRegressingUnsupportedRoutes() {
        val hosts = setOf("app.kodera.io")

        val wsHash = DeepLinkParser.parse(link("/join#AbCdEf123456"), hosts)
        assertEquals(DeepLinkTarget.WorkspaceInvite("AbCdEf123456"), wsHash)

        val wsPath = DeepLinkParser.parse(link("/invite/AbCdEf123456"), hosts)
        assertEquals(DeepLinkTarget.WorkspaceInvite("AbCdEf123456"), wsPath)

        val token = "t".repeat(48)
        val orgHash = DeepLinkParser.parse(link("/invitations/accept/$orgId/samourai#$token"), hosts)
        assertEquals(DeepLinkTarget.OrgInvitation(orgId, "samourai", token), orgHash)

        val orgQuery = DeepLinkParser.parse(link("/invitations/accept/$orgId/samourai?token=$token"), hosts)
        assertEquals(DeepLinkTarget.OrgInvitation(orgId, "samourai", token), orgQuery)

        // Existing negative test: short `/invitations/accept/abc` remains Unsupported.
        assertEquals(DeepLinkOutcome.Unsupported, DeepLinkParser.parse(link("/invitations/accept/abc"), hosts))
        // Too-short code or token rejected as null.
        assertNull(DeepLinkParser.parse(link("/join#short"), hosts))
        assertNull(DeepLinkParser.parse(link("/invitations/accept/$orgId/samourai#short"), hosts))

        // AppRouter consumes incoming invites into pendingInviteTarget.
        val router = AppRouter()
        assertTrue(router.receive(link("/join#AbCdEf123456"), hosts))
        router.consume(WorkspaceViewState.Hidden, null) { _, _ -> false }
        assertEquals(DeepLinkTarget.WorkspaceInvite("AbCdEf123456"), router.pendingInviteTarget)
        assertNotNull(AppTab.MESSAGES)
        router.dismissPendingInvite()
        assertNull(router.pendingInviteTarget)
    }
}
