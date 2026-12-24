package io.kodera.android.session

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import io.kodera.android.R
import io.kodera.android.client.*
import io.kodera.android.snapshots.DebugComposeTest
import io.kodera.android.ui.screens.*
import io.kodera.android.ui.theme.KoderaTheme
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w393dp-h852dp-notnight-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SafetySheetRestorationTests : DebugComposeTest() {
    private fun text(id: Int) = RuntimeEnvironment.getApplication().getString(id)
    private fun button(id: Int) = compose.onNode(hasText(text(id)) and
        SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))

    @Test fun deletionRestoresBusyThenReceivesFailureAndRetriesTheOriginalAttempt() {
        val f = SafetyControllerFixture()
        var dismissed = 0
        val restoration = StateRestorationTester(compose)
        restoration.setContent { KoderaTheme {
            CompositionLocalProvider(LocalAccountDeletionAttempts provides f.controller::accountDeletionAttempt) {
                AccountDeletionSheet({ dismissed++ }, f.controller::requestAccountDeletion)
            }
        } }
        compose.onNodeWithText(text(R.string.safety_deletion_confirmation)).performClick()
        button(R.string.safety_delete_account).performClick()
        restoration.emulateSavedInstanceStateRestore()
        button(R.string.session_retry).assertIsNotEnabled()
        compose.onNodeWithContentDescription(text(R.string.kit_sheet_close)).performClick()
        assertEquals(0, dismissed)
        compose.runOnIdle { f.complete() }
        compose.onNodeWithText(text(R.string.safety_try_again)).assertIsDisplayed()
        button(R.string.session_retry).assertIsEnabled()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(text(R.string.safety_try_again)).assertIsDisplayed()
        button(R.string.session_retry).performClick()
        compose.runOnIdle { f.complete() }
        assertEquals(2, f.deletionCalls)
        assertEquals(f.deletionBodies[0], f.deletionBodies[1])
    }

    @Test fun reportRestoresBusyAndReceivesAcceptedOutcomeWithoutResubmitting() {
        val f = SafetyControllerFixture()
        var dismissed = 0
        val restoration = StateRestorationTester(compose)
        restoration.setContent { KoderaTheme {
            CompositionLocalProvider(LocalAbuseReportAttempts provides f.controller::abuseReportAttempt) {
                ReportMessageSheet({ dismissed++ }) { reason, key, completion ->
                    f.controller.reportAbuse(SafetyControllerFixture.membershipId, null, null, reason, key, completion)
                }
            }
        } }
        button(R.string.safety_send_report).performClick()
        restoration.emulateSavedInstanceStateRestore()
        button(R.string.session_retry).assertIsNotEnabled()
        compose.onNodeWithContentDescription(text(R.string.kit_sheet_close)).performClick()
        assertEquals(0, dismissed)
        compose.runOnIdle { f.complete() }
        compose.onNodeWithText(text(R.string.safety_report_sent)).assertIsDisplayed().assert(
            hasAnyAncestor(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)))
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(text(R.string.safety_report_sent)).assertIsDisplayed()
        assertEquals(1, f.reportCalls)
    }

    @Test fun standaloneDeletionStillUsesItsInjectedCompletion() {
        var complete: ((SafetyOutcome<AccountDeletionReceipt>) -> Unit)? = null
        compose.setContent { KoderaTheme {
            AccountDeletionSheet({}) { _, _, callback -> complete = callback }
        } }
        compose.onNodeWithText(text(R.string.safety_deletion_confirmation)).performClick()
        button(R.string.safety_delete_account).performClick()
        button(R.string.session_retry).assertIsNotEnabled()
        compose.runOnIdle { requireNotNull(complete)(SafetyOutcome.Refused(SafetyFailure.Unavailable)) }
        button(R.string.session_retry).assertIsEnabled()
        compose.onNodeWithText(text(R.string.safety_try_again)).assertIsDisplayed()
    }

    @Test fun reportKeepsTheCapturedSubmissionAndSentBannerWhenTheActionBecomesUnavailable() {
        var complete: ((SafetyOutcome<AbuseReportReceipt>) -> Unit)? = null
        var onReport by mutableStateOf<ReportMessageSubmission?>({ _, _, callback -> complete = callback })
        val message = MatrixTimelineMessage("event", "\$event:example.test", null, "@sender:example.test",
            "Sender", "Message", 0L, MatrixDeliveryStatus.SENT)
        val restoration = StateRestorationTester(compose)
        restoration.setContent { KoderaTheme {
            MessageActionSheet(message, false, {}, null, null, {}, {}, onReport)
        } }
        compose.onNodeWithText(text(R.string.safety_report_message)).performClick()
        compose.runOnIdle { onReport = null }
        button(R.string.safety_send_report).performClick()
        button(R.string.session_retry).assertIsNotEnabled()
        compose.runOnIdle { requireNotNull(complete)(SafetyOutcome.Accepted(SafetyControllerFixture.reportReceipt)) }
        compose.onNodeWithText(text(R.string.safety_report_sent)).assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(text(R.string.safety_report_sent)).assertIsDisplayed()
    }

    @Test fun blockSheetClosesAndForgetsItsActionWhenBlockingBecomesUnavailable() {
        fun action(blocked: MutableList<String>, name: String) = object : BlockMemberAction {
            override val displayName = name
            override val isBlocked = false
            override val isBlocking = false
            override val failure: SafetyFailure? = null
            override fun block() { blocked += name }
            override fun dismissFailure() {}
        }
        val blocked = mutableListOf<String>()
        var onBlock by mutableStateOf<BlockMemberAction?>(action(blocked, "before"))
        val message = MatrixTimelineMessage("event", "\$event:example.test", null, "@sender:example.test",
            "Sender", "Message", 0L, MatrixDeliveryStatus.SENT)
        compose.setContent { KoderaTheme {
            MessageActionSheet(message, false, {}, null, null, {}, {}, onReport = null, onBlock = onBlock)
        } }
        compose.onNodeWithText(text(R.string.safety_block_user)).performClick()
        compose.onNodeWithText(text(R.string.safety_block_explanation)).assertIsDisplayed()

        compose.runOnIdle { onBlock = null }
        compose.onNodeWithText(text(R.string.safety_block_explanation)).assertDoesNotExist()
        compose.runOnIdle { onBlock = action(blocked, "after") }
        compose.onNodeWithText(text(R.string.safety_block_explanation)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.safety_block_user)).performClick()
        button(R.string.safety_block_user).performClick()
        compose.runOnIdle { assertEquals(listOf("after"), blocked) }
    }

    @Test fun messageActionSheetPreparesReportAndRecomposesLiveWhenSenderResolves() {
        val f = ReportResolverFixture()
        f.roomEventsByChannel[ReportResolverFixture.CHANNEL_A] = listOf(
            ReportResolverFixture.textEvent("\$evt-alice", ReportResolverFixture.ALICE, "hello"),
        )
        f.resolveHandler = { _, _, _ -> SafetyOutcome.Refused(SafetyFailure.Unavailable) }
        val conversation = f.openChannelA()
        val aliceMessage = conversation.messages.first { it.eventId == "\$evt-alice" }
        assertEquals(1, f.resolveCalls.size)

        // Core recovers before the user opens MessageActionSheet.
        f.resolveHandler = { _, _, _ ->
            SafetyOutcome.Accepted(mapOf(ReportResolverFixture.ALICE to ReportResolverFixture.ALICE_MEMBERSHIP))
        }
        compose.setContent {
            KoderaTheme {
                CompositionLocalProvider(
                    LocalSafetyReportActions provides SafetyReportActions(
                        f.controller::reportSubmission,
                        f.controller::prepareReportActions,
                    ),
                    LocalAbuseReportAttempts provides f.controller::abuseReportAttempt,
                ) {
                    MessageActionSheet(aliceMessage, false, {}, null, null, {}, {})
                }
            }
        }
        // Initially hidden while the retry resolve is still queued on workers.
        compose.onNodeWithText(text(R.string.safety_report_message)).assertDoesNotExist()
        assertEquals(1, f.workers.size)

        // Complete the async resolve; MessageActionSheet must recompose live via reportSendersRevision.
        compose.runOnIdle { f.drainAll() }
        compose.onNodeWithText(text(R.string.safety_report_message)).assertIsDisplayed().performClick()
        button(R.string.safety_send_report).performClick()
        compose.runOnIdle { f.drainAll() }
        compose.onNodeWithText(text(R.string.safety_report_sent)).assertIsDisplayed()
        assertEquals(1, f.reportCalls.size)
        assertEquals(ReportResolverFixture.ALICE_MEMBERSHIP, f.reportCalls.single().membershipId)
    }
}
