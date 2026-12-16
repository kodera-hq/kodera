package io.kodera.android.session

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.kodera.android.client.ChannelConversationTransport
import io.kodera.android.client.MatrixClientError
import io.kodera.android.domain.ChannelKind
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.ui.theme.KoderaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The exchange notices as a member reads them, and the one action that may open the interactive fallback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "fr-w393dp-h852dp-xxhdpi")
class MessagesNoticeScreenTests : DebugComposeTest() {
    /** Counts the calls made as the member's own action; the first such call succeeds. */
    private class MemberTransport(private val calls: ConversationCallTransport = ConversationCallTransport()) :
        ChannelConversationTransport by calls {
        var memberActions = 0
        var failure: MatrixClientError?
            get() = calls.failure
            set(value) { calls.failure = value }
        override fun <T> asMemberAction(block: () -> T): T {
            memberActions++
            calls.failure = null
            return block()
        }
    }

    private fun render(notice: MatrixClientError): Pair<ChannelConversationController, MemberTransport> {
        val transport = MemberTransport().apply { failure = notice }
        val controller = ChannelConversationController(ChannelConversationScope("organisation", "channel", "general", "",
            ChannelKind.TEXT, ChannelRoomState.READY, false), transport)
        controller.bootstrap()
        assertEquals(notice, controller.messagesNotice)
        compose.setContent { KoderaTheme { ChannelConversationScreen(controller, onBack = {}) } }
        return controller to transport
    }

    @Test fun openMessagesIsTheMembersActionAndOpensMessages() {
        val (controller, transport) = render(MatrixClientError.OPEN_MESSAGES_REQUIRED)
        compose.onNodeWithText("Impossible de charger les messages.").assertIsDisplayed()
        compose.onNodeWithText("Ouvrir les messages").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(1, transport.memberActions)
        compose.runOnIdle { assertTrue(controller.isBootstrapped) }
        compose.onAllNodesWithText("Ouvrir les messages").assertCountEquals(0)
        compose.runOnIdle { controller.clear() }
    }

    @Test fun messagesNotAvailableOffersTryAgain() {
        val (controller, transport) = render(MatrixClientError.MESSAGES_UNAVAILABLE)
        compose.onNodeWithText("Les messages ne sont pas encore disponibles.").assertIsDisplayed()
        compose.onNodeWithText("Réessayer").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(1, transport.memberActions)
        compose.runOnIdle { controller.clear() }
    }

    @Test fun accessEndedOffersNoAction() {
        val (controller, transport) = render(MatrixClientError.ACCESS_ENDED)
        compose.onNodeWithText("Vous n’avez plus accès à cet espace.").assertIsDisplayed()
        compose.onAllNodesWithText("Réessayer").assertCountEquals(0)
        compose.onAllNodesWithText("Ouvrir les messages").assertCountEquals(0)
        assertEquals(0, transport.memberActions)
        compose.runOnIdle { controller.clear() }
    }

    @Test @Config(qualifiers = "en-w393dp-h852dp-xxhdpi")
    fun englishCopy() {
        val (controller, transport) = render(MatrixClientError.OPEN_MESSAGES_REQUIRED)
        compose.onNodeWithText("Open messages").assertIsDisplayed()
        compose.runOnIdle { controller.clear() }
        for ((notice, copy) in listOf(MatrixClientError.MESSAGES_UNAVAILABLE to "Messages are not available yet.",
            MatrixClientError.ACCESS_ENDED to "You no longer have access to this workspace.",
            MatrixClientError.TRY_LATER to "Try again in a moment.")) {
            val other = ChannelConversationController(ChannelConversationScope("organisation", "channel", "general", "",
                ChannelKind.TEXT, ChannelRoomState.READY, false), MemberTransport().apply { failure = notice })
            other.bootstrap()
            assertEquals(copy, org.robolectric.RuntimeEnvironment.getApplication().getString(checkNotNull(other.timelineErrorRes)))
            other.clear()
        }
        assertEquals(0, transport.memberActions)
    }

    /** A confidential channel whose messages loaded, then a refresh that met [notice]. */
    private fun renderLoadedConfidential(notice: MatrixClientError): Pair<ChannelConversationController, MemberTransport> {
        val transport = MemberTransport()
        val controller = ChannelConversationController(ChannelConversationScope("organisation", "channel", "general", "",
            ChannelKind.TEXT, ChannelRoomState.READY, true), transport)
        controller.bootstrap()
        assertTrue(controller.isBootstrapped)
        assertEquals(io.kodera.android.R.string.conversation_status_secure_transport_required, controller.headerStatusRes)
        transport.failure = notice
        controller.refreshSync()
        assertEquals(notice, controller.messagesNotice)
        assertEquals(ConversationTimelineState.UNAVAILABLE, controller.timelineState)
        assertTrue(controller.composerEnabled)
        compose.setContent { KoderaTheme { ChannelConversationScreen(controller, onBack = {}) } }
        return controller to transport
    }

    /** Access ended while a confidential channel's messages stay on screen: the notice is never hidden behind its own. */
    @Test fun accessEndedInALoadedConfidentialChannelIsShownWithNoAction() {
        val (controller, transport) = renderLoadedConfidential(MatrixClientError.ACCESS_ENDED)
        compose.onNodeWithText("Vous n’avez plus accès à cet espace.").assertIsDisplayed()
        compose.onAllNodesWithText("Aucun message dans ce salon pour l’instant.").assertCountEquals(0)
        compose.onAllNodesWithText("L’envoi n’est pas encore possible ici sur mobile.", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("Réessayer").assertCountEquals(0)
        compose.onAllNodesWithText("Actualiser").assertCountEquals(0)
        compose.onAllNodesWithText("Ouvrir les messages").assertCountEquals(0)
        controller.refreshAutomatically()
        assertEquals(0, transport.memberActions)
        compose.runOnIdle { controller.clear() }
    }

    /** "Open messages" in a loaded confidential channel: the header keeps its notice and offers the member's action. */
    @Test fun openMessagesInALoadedConfidentialChannelIsOffered() {
        val (controller, transport) = renderLoadedConfidential(MatrixClientError.OPEN_MESSAGES_REQUIRED)
        compose.onNodeWithText("L’envoi n’est pas encore possible ici sur mobile.", substring = true).assertIsDisplayed()
        compose.onAllNodesWithText("Aucun message dans ce salon pour l’instant.").assertCountEquals(0)
        compose.onNodeWithText("Ouvrir les messages").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(1, transport.memberActions)
        compose.runOnIdle { controller.clear() }
    }
}
