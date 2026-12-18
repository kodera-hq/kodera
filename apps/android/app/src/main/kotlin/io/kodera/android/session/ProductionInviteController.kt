package io.kodera.android.session

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.kodera.android.R
import io.kodera.android.client.AcceptedOrgMembership
import io.kodera.android.client.CoreInvitationsClient
import io.kodera.android.client.CreatedWorkspaceInviteLink
import io.kodera.android.client.InvitationsOutcome
import io.kodera.android.client.OrgInvitation
import io.kodera.android.client.OrgInvitationDraft
import io.kodera.android.client.OrgInvitationPreview
import io.kodera.android.client.SessionFence
import io.kodera.android.client.WorkspaceInviteLink
import io.kodera.android.client.WorkspaceInvitePreview
import io.kodera.android.client.WorkspaceInviteRedemption
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.Executor

sealed interface IncomingInvitePreviewState {
    data object Idle : IncomingInvitePreviewState
    data object Loading : IncomingInvitePreviewState
    data class WorkspaceReady(val code: String, val preview: WorkspaceInvitePreview) : IncomingInvitePreviewState
    data class OrgReady(
        val token: String,
        val preview: OrgInvitationPreview,
        val expectedOrganisationId: String? = null,
    ) : IncomingInvitePreviewState
    data class Accepted(val organisationId: String?) : IncomingInvitePreviewState
    data object Invalid : IncomingInvitePreviewState
}

/**
 * Session-fenced controller for production `B14` invitations:
 * - Server-issued workspace & channel invite links (list / create / revoke)
 * - Organisation email invitations for workspace managers (list / send / resend / revoke)
 * - Incoming invite deep-link preview & redeem / accept confirmation
 */
class ProductionInviteController internal constructor(
    private val clientProvider: () -> CoreInvitationsClient?,
    private val mainExecutor: Executor = Executor { it.run() },
    private val workerExecutor: Executor = Executor { it.run() },
    private val fence: SessionFence = SessionFence(),
    private val onWorkspaceJoined: ((String?) -> Unit)? = null,
) {
    @Volatile private var closed = false

    var inviteLinks by mutableStateOf<List<WorkspaceInviteLink>>(emptyList())
        private set

    var latestCreatedLink by mutableStateOf<CreatedWorkspaceInviteLink?>(null)
        private set

    var orgInvitations by mutableStateOf<List<OrgInvitation>>(emptyList())
        private set

    var isBusy by mutableStateOf(false)
        private set

    @get:StringRes
    var statusNoticeRes by mutableStateOf<Int?>(null)
        private set

    @get:StringRes
    var errorRes by mutableStateOf<Int?>(null)
        private set

    var incomingState by mutableStateOf<IncomingInvitePreviewState>(IncomingInvitePreviewState.Idle)
        private set

    private val isActive: Boolean get() = !closed && !fence.isInvalidated

    fun resetNotices() {
        statusNoticeRes = null
        errorRes = null
    }

    fun loadInviteLinks(organisationId: String) {
        if (!isActive) return
        val client = clientProvider() ?: return
        isBusy = true
        errorRes = null
        workerExecutor.execute {
            if (!isActive) return@execute
            val outcome = runCatching { client.listInviteLinks(organisationId) }.getOrNull()
            mainExecutor.execute {
                if (!isActive) return@execute
                isBusy = false
                if (outcome is InvitationsOutcome.Success) {
                    inviteLinks = outcome.value.links.filter { it.revokedAt == null }
                } else {
                    errorRes = R.string.prod_invite_error
                }
            }
        }
    }

    fun createInviteLink(
        organisationId: String,
        channelId: String? = null,
        maxUses: Int = 25,
        validDays: Long = 7L,
    ) {
        if (!isActive || isBusy) return
        val client = clientProvider() ?: run {
            errorRes = R.string.prod_invite_error
            return
        }
        isBusy = true
        errorRes = null
        statusNoticeRes = null
        val expiresAt = Instant.now().plus(validDays, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).toString()
        workerExecutor.execute {
            if (!isActive) return@execute
            val outcome = runCatching {
                client.createInviteLink(
                    organisationId = organisationId,
                    expiresAt = expiresAt,
                    maxUses = maxUses,
                    channelId = channelId,
                )
            }.getOrNull()
            mainExecutor.execute {
                if (!isActive) return@execute
                isBusy = false
                if (outcome is InvitationsOutcome.Success) {
                    latestCreatedLink = outcome.value
                    inviteLinks = listOf(outcome.value.link) + inviteLinks.filterNot { it.id == outcome.value.link.id }
                } else {
                    errorRes = R.string.prod_invite_error
                }
            }
        }
    }

    fun revokeInviteLink(organisationId: String, linkId: String) {
        if (!isActive || isBusy) return
        val client = clientProvider() ?: return
        isBusy = true
        errorRes = null
        workerExecutor.execute {
            if (!isActive) return@execute
            val outcome = runCatching { client.revokeInviteLink(organisationId, linkId) }.getOrNull()
            mainExecutor.execute {
                if (!isActive) return@execute
                isBusy = false
                if (outcome is InvitationsOutcome.Success) {
                    inviteLinks = inviteLinks.filterNot { it.id == linkId }
                    if (latestCreatedLink?.link?.id == linkId) latestCreatedLink = null
                } else {
                    errorRes = R.string.prod_invite_error
                }
            }
        }
    }

    fun loadOrgInvitations(organisationId: String) {
        if (!isActive) return
        val client = clientProvider() ?: return
        workerExecutor.execute {
            if (!isActive) return@execute
            val outcome = runCatching { client.listOrgInvitations(organisationId) }.getOrNull()
            mainExecutor.execute {
                if (!isActive) return@execute
                if (outcome is InvitationsOutcome.Success) {
                    orgInvitations = outcome.value.invitations.filter { it.state == "pending" }
                }
            }
        }
    }

    fun sendEmailInvitation(organisationId: String, rawEmail: String, locale: String = "en") {
        if (!isActive || isBusy) return
        val email = rawEmail.trim()
        if (email.isEmpty() || '@' !in email) {
            errorRes = R.string.prod_invite_error
            return
        }
        val client = clientProvider() ?: run {
            errorRes = R.string.prod_invite_error
            return
        }
        isBusy = true
        errorRes = null
        statusNoticeRes = null
        workerExecutor.execute {
            if (!isActive) return@execute
            val outcome = runCatching {
                client.createOrgInvitation(
                    organisationId = organisationId,
                    invitations = listOf(OrgInvitationDraft(email = email, role = "org_member")),
                    sendEmail = true,
                    locale = if (locale.startsWith("fr")) "fr" else "en",
                )
            }.getOrNull()
            mainExecutor.execute {
                if (!isActive) return@execute
                isBusy = false
                if (outcome is InvitationsOutcome.Success && outcome.value.created > 0) {
                    statusNoticeRes = R.string.prod_invite_email_sent
                    val created = outcome.value.results.mapNotNull { it.invitation }
                    if (created.isNotEmpty()) {
                        orgInvitations = created + orgInvitations.filterNot { existing -> created.any { it.id == existing.id } }
                    }
                } else {
                    errorRes = R.string.prod_invite_error
                }
            }
        }
    }

    fun resendEmailInvitation(invitationId: String) {
        if (!isActive || isBusy) return
        val client = clientProvider() ?: return
        isBusy = true
        errorRes = null
        workerExecutor.execute {
            if (!isActive) return@execute
            val outcome = runCatching { client.resendOrgInvitation(invitationId) }.getOrNull()
            mainExecutor.execute {
                if (!isActive) return@execute
                isBusy = false
                if (outcome is InvitationsOutcome.Success) {
                    statusNoticeRes = R.string.prod_invite_email_sent
                    orgInvitations = orgInvitations.map { if (it.id == invitationId) outcome.value else it }
                } else {
                    errorRes = R.string.prod_invite_error
                }
            }
        }
    }

    fun revokeEmailInvitation(invitationId: String) {
        if (!isActive || isBusy) return
        val client = clientProvider() ?: return
        isBusy = true
        errorRes = null
        workerExecutor.execute {
            if (!isActive) return@execute
            val outcome = runCatching { client.revokeOrgInvitation(invitationId) }.getOrNull()
            mainExecutor.execute {
                if (!isActive) return@execute
                isBusy = false
                if (outcome is InvitationsOutcome.Success) {
                    orgInvitations = orgInvitations.filterNot { it.id == invitationId }
                } else {
                    errorRes = R.string.prod_invite_error
                }
            }
        }
    }

    fun previewIncomingWorkspaceInvite(code: String) {
        if (!isActive) return
        val client = clientProvider() ?: run {
            incomingState = IncomingInvitePreviewState.Invalid
            return
        }
        incomingState = IncomingInvitePreviewState.Loading
        workerExecutor.execute {
            if (!isActive) return@execute
            val outcome = runCatching { client.previewWorkspaceInvite(code) }.getOrNull()
            mainExecutor.execute {
                if (!isActive) return@execute
                incomingState = when (outcome) {
                    is InvitationsOutcome.Success -> IncomingInvitePreviewState.WorkspaceReady(code, outcome.value)
                    else -> IncomingInvitePreviewState.Invalid
                }
            }
        }
    }

    fun redeemIncomingWorkspaceInvite(code: String) {
        if (!isActive || isBusy) return
        val client = clientProvider() ?: return
        isBusy = true
        errorRes = null
        workerExecutor.execute {
            if (!isActive) return@execute
            val outcome = runCatching { client.redeemWorkspaceInvite(code) }.getOrNull()
            mainExecutor.execute {
                if (!isActive) return@execute
                isBusy = false
                if (outcome is InvitationsOutcome.Success) {
                    val redeemed: WorkspaceInviteRedemption = outcome.value
                    incomingState = IncomingInvitePreviewState.Accepted(redeemed.organisationId)
                    onWorkspaceJoined?.invoke(redeemed.organisationId)
                } else {
                    errorRes = R.string.prod_invite_error
                }
            }
        }
    }

    fun previewIncomingOrgInvitation(token: String, expectedOrganisationId: String? = null) {
        if (!isActive) return
        val client = clientProvider() ?: run {
            incomingState = IncomingInvitePreviewState.Invalid
            return
        }
        incomingState = IncomingInvitePreviewState.Loading
        workerExecutor.execute {
            if (!isActive) return@execute
            val outcome = runCatching { client.previewOrgInvitation(token) }.getOrNull()
            mainExecutor.execute {
                if (!isActive) return@execute
                incomingState = when (outcome) {
                    is InvitationsOutcome.Success -> IncomingInvitePreviewState.OrgReady(
                        token = token,
                        preview = outcome.value,
                        expectedOrganisationId = expectedOrganisationId,
                    )
                    else -> IncomingInvitePreviewState.Invalid
                }
            }
        }
    }

    fun acceptIncomingOrgInvitation(token: String, expectedOrganisationId: String? = null) {
        if (!isActive || isBusy) return
        val client = clientProvider() ?: return
        isBusy = true
        errorRes = null
        workerExecutor.execute {
            if (!isActive) return@execute
            val outcome = runCatching { client.acceptOrgInvitation(token) }.getOrNull()
            mainExecutor.execute {
                if (!isActive) return@execute
                isBusy = false
                if (outcome is InvitationsOutcome.Success) {
                    val accepted: AcceptedOrgMembership = outcome.value
                    if (expectedOrganisationId != null && accepted.organisationId != expectedOrganisationId) {
                        errorRes = R.string.prod_invite_error
                        return@execute
                    }
                    incomingState = IncomingInvitePreviewState.Accepted(accepted.organisationId)
                    onWorkspaceJoined?.invoke(accepted.organisationId)
                } else {
                    errorRes = R.string.prod_invite_error
                }
            }
        }
    }

    fun clearIncomingPreview() {
        incomingState = IncomingInvitePreviewState.Idle
        errorRes = null
    }

    fun close() {
        closed = true
        fence.invalidate()
        inviteLinks = emptyList()
        latestCreatedLink = null
        orgInvitations = emptyList()
        incomingState = IncomingInvitePreviewState.Idle
        statusNoticeRes = null
        errorRes = null
    }
}
