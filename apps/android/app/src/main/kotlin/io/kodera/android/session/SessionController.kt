package io.kodera.android.session

import io.kodera.android.client.SignOutIntent
import io.kodera.android.client.SignOutIntentStore
import io.kodera.android.client.SignOutGrant
import io.kodera.android.client.SignOutPendingException
import io.kodera.android.client.AuthPrompt
import io.kodera.android.client.ProximityCheckInReceipt
import io.kodera.android.client.ProximityRefusedException
import io.kodera.android.client.ProximityInvalidException
import io.kodera.android.client.ProximityReceiptMalformedException
import io.kodera.android.client.ProximityBrokerPeer
import io.kodera.android.client.ObservedProximityToken
import io.kodera.android.client.WorkspaceState
import io.kodera.android.client.WorkspaceSetupState
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.Timer
import java.util.TimerTask
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.kodera.android.DevelopmentBuild
import io.kodera.android.R
import io.kodera.android.auth.AndroidMatrixSsoCallbackHandler
import io.kodera.android.auth.AppAuthBackend
import io.kodera.android.auth.MatrixSsoCallbackGuard
import io.kodera.android.auth.AuthorizationPresenter
import io.kodera.android.auth.BrowserAuthorization
import io.kodera.android.auth.SessionStorage
import io.kodera.android.calls.LiveKitMediaEngine
import io.kodera.android.calls.NativeTelecomRuntime
import io.kodera.android.calls.VoiceRoomTelecomBridge
import io.kodera.android.client.MatrixAccessTokenProvider
import io.kodera.android.client.NativeCallCoordinator
import io.kodera.android.client.NativeCallResolver
import io.kodera.android.client.LiveKitWebRTCSession
import io.kodera.android.client.RoomAccessClient
import io.kodera.android.client.RoomAccessFailure
import io.kodera.android.client.RoomAccessOutcome
import io.kodera.android.client.VoiceAudioRoute
import io.kodera.android.client.VoiceCallGrantProvider
import io.kodera.android.client.VoiceCallProblem
import io.kodera.android.client.VoiceCallSession
import io.kodera.android.client.VoiceCallSnapshot
import io.kodera.android.client.VoiceCallTarget
import io.kodera.android.client.VoiceMediaEngine
import io.kodera.android.client.VoiceSystemCallBridge
import io.kodera.android.domain.ChannelKind
import io.kodera.android.client.AcceptedOwner
import io.kodera.android.client.AccessTokenException
import io.kodera.android.client.IssuerSwitchOutcome
import io.kodera.android.client.ChannelConversationTransport
import io.kodera.android.client.CoreInvitationsClient
import io.kodera.android.client.CoreMeClient
import io.kodera.android.client.CoreMembershipsClient
import io.kodera.android.client.CoreNotificationPage
import io.kodera.android.client.CoreNotificationsClient
import io.kodera.android.client.CoreProximityClient
import io.kodera.android.client.CoreRequester
import io.kodera.android.client.CoreSafetyClient
import io.kodera.android.client.MatrixTimelineMessage
import io.kodera.android.client.MatrixDeliveryStatus
import io.kodera.android.ui.screens.ReportMessageSubmission
import io.kodera.android.ui.screens.SafetyAttemptState
import io.kodera.android.client.AccountDeletionReceipt
import io.kodera.android.client.AccountDeletionStatus
import io.kodera.android.client.AbuseReportReceipt
import io.kodera.android.client.BlockedMemberRecord
import io.kodera.android.client.BlockedMembersPage
import io.kodera.android.client.MembershipsOutcome
import io.kodera.android.client.SafetyFailure
import io.kodera.android.client.SafetyOutcome
import io.kodera.android.client.CoreWorkspaceClient
import io.kodera.android.client.KnownSpace
import io.kodera.android.client.KnownSpaceDirectory
import io.kodera.android.client.KnownSpaceDirectoryLoad
import io.kodera.android.client.KoderaSignInService
import io.kodera.android.client.OidcIssuerKey
import io.kodera.android.client.OidcSessionStore
import io.kodera.android.client.orderKnownSpaces
import io.kodera.android.client.MatrixChannelConversationTransport
import io.kodera.android.client.MatrixClientError
import io.kodera.android.client.MatrixClientException
import io.kodera.android.client.MatrixHttpStub
import io.kodera.android.client.MatrixRoomClient
import io.kodera.android.client.MatrixSsoAuthorizer
import io.kodera.android.client.MatrixSessionExchangeDeadlines
import io.kodera.android.client.MatrixExchangeOutcome
import io.kodera.android.client.MatrixSsoTokenGrant
import io.kodera.android.client.MatrixSsoRedirectRequest
import io.kodera.android.client.CoreTenantClient
import io.kodera.android.client.FileMatrixSessionExchangeDeadlines
import io.kodera.android.client.MatrixExchangeAccount
import io.kodera.android.client.MatrixExchangeAccountRecord
import io.kodera.android.client.MatrixExchangeAccounts
import io.kodera.android.client.MatrixExchangeScope
import io.kodera.android.client.MatrixSpentRefreshTokens
import io.kodera.android.client.MatrixTenantLookup
import io.kodera.android.client.MatrixExchangeStorageException
import io.kodera.android.client.NotificationsFailure
import io.kodera.android.client.NotificationsOutcome
import io.kodera.android.client.readAccount
import io.kodera.android.client.readRefused
import io.kodera.android.client.readTenant
import io.kodera.android.client.writeAccount
import io.kodera.android.client.writeRefused
import io.kodera.android.client.writeTenant
import io.kodera.android.client.MatrixExchangeBinding
import io.kodera.android.client.MatrixExchangeMode
import io.kodera.android.client.MatrixExchangeReason
import io.kodera.android.client.MatrixSessionExchangeClient
import io.kodera.android.client.MatrixSessionExchangeEndpoint
import io.kodera.android.client.MatrixSessionExchangeSwitch
import io.kodera.android.client.TenantResolution
import io.kodera.android.client.MeFailure
import io.kodera.android.client.MeOutcome
import io.kodera.android.client.MemberOrganisation
import io.kodera.android.client.MemberProfile
import io.kodera.android.client.PersistedMatrixSession
import io.kodera.android.client.ProximityBootstrap
import io.kodera.android.client.Dec3PushWakeupParser
import io.kodera.android.client.Dec3WakeupPayload
import io.kodera.android.client.MatrixPusherRegistration
import io.kodera.android.client.NativePushSubscriptionPayload
import io.kodera.android.client.NativePushTransport
import io.kodera.android.client.NativePushValidation
import io.kodera.android.client.PendingPushCleanup
import io.kodera.android.client.PushCleanupStore
import io.kodera.android.client.PushWakeupCoordinator
import io.kodera.android.client.PushWakeupError
import io.kodera.android.client.PushWakeupException
import io.kodera.android.push.AndroidPushTransport
import io.kodera.android.push.AndroidPushTransportListener
import io.kodera.android.push.ForegroundConversationTracker
import io.kodera.android.push.NotificationPermissionPolicy
import io.kodera.android.push.PushEndpointRegistration
import io.kodera.android.push.PushNotificationDisplayer
import io.kodera.android.push.PushRoomRouteHint
import io.kodera.android.push.PushRuntimeBridge
import io.kodera.android.push.PushStateStore
import io.kodera.android.push.PushTapTarget
import io.kodera.android.push.UnifiedPushTransport
import io.kodera.android.client.RustSessionVault
import io.kodera.android.client.SessionVaultBinding
import io.kodera.android.client.Session
import io.kodera.android.client.SessionEndCause
import io.kodera.android.client.SessionEnded
import io.kodera.android.client.SessionFence
import io.kodera.android.client.SignInException
import io.kodera.android.client.SignInFailure
import io.kodera.android.client.SignInAttempt
import io.kodera.android.client.SignInService
import io.kodera.android.client.TokenStoreException
import io.kodera.android.client.VaultRetirement
import io.kodera.android.client.WorkspaceChannel
import io.kodera.android.client.WorkspaceChannelLifecycle
import io.kodera.android.client.WorkspaceFailure
import io.kodera.android.client.WorkspaceOutcome
import io.kodera.android.client.WorkspaceSnapshot
import io.kodera.android.client.DocsWorkspaceController
import io.kodera.android.client.confidential.ConfidentialBoundaryState
import io.kodera.android.client.confidential.ConfidentialBoundaryTracker
import io.kodera.android.client.confidential.ConfidentialChannelObservation
import io.kodera.android.client.confidential.ConfidentialRequestedFeature
import io.kodera.android.client.confidential.ConfidentialUnsupportedReason
import io.kodera.android.confidential.ConfidentialConversationController
import io.kodera.android.confidential.vault.FileConfidentialTrustStore
import io.kodera.android.domain.DocsWorkspaceScope
import io.kodera.android.domain.ChannelRoomState
import io.kodera.android.domain.DirectSummary
import io.kodera.android.domain.MatrixSessionRecord
import io.kodera.android.domain.MatrixSessionRole
import io.kodera.android.domain.VaultAccount
import io.kodera.android.domain.VaultV2Failure
import io.kodera.android.domain.TrustPolicy
import io.kodera.android.domain.UuidV7Identifier
import io.kodera.android.domain.ZeroPayloadWakeupEnvelope
import io.kodera.android.entry.Deployment
import io.kodera.android.entry.DeploymentConfiguration
import io.kodera.android.proximity.AndroidBleGattProximityDriver
import io.kodera.android.proximity.AndroidNsdMdnsProximityDriver
import io.kodera.android.proximity.RuntimeProximityPermissionChecker
import io.kodera.android.proximity.VoluntaryProximitySessionController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.concurrent.withLock

/** Captured once when opening the inbox; every operation belongs to that accepted owner. */
internal class NotificationsActions(
    val listNotifications: (String?, (NotificationsOutcome<CoreNotificationPage>) -> Unit) -> Unit,
    val markNotificationsRead: (List<String>, String, (NotificationsOutcome<Unit>) -> Unit) -> Unit,
)

/**
 * How the controller reaches the Matrix session exchange (SRV-ADR-0027). Production follows the build's
 * [MatrixSessionExchangeSwitch]; tests inject both states. While [isEnabled] is false nothing of the exchange
 * runs: no tenant read, no forced ID-token refresh, no exchange request, and the Matrix sign-in is as before.
 */
internal class MatrixSessionExchangeWiring(
    val isEnabled: Boolean,
    val client: MatrixSessionExchangeClient?,
    /** Whether this device can receive the interactive fallback's callback. */
    val fallbackAvailable: () -> Boolean,
) {
    init { require(!isEnabled || client != null) }

    companion object {
        val disabled = MatrixSessionExchangeWiring(false, null) { false }

        fun production(context: Context): MatrixSessionExchangeWiring {
            if (!MatrixSessionExchangeSwitch.isCompiledOn) return disabled
            val guard = MatrixSsoCallbackGuard(AndroidMatrixSsoCallbackHandler(context))
            // Each endpoint's Retry-After deadline, retry counts and access-ended outlive the process.
            val deadlines = FileMatrixSessionExchangeDeadlines(File(context.noBackupFilesDir, "matrix-session-exchange"))
            return MatrixSessionExchangeWiring(true, MatrixSessionExchangeClient(deadlines)) {
                guard.admits(DevelopmentBuild.matrixSsoCallbackUri, DevelopmentBuild.loopback)
            }
        }
    }
}

/** The workspace's own Matrix start-up, before any channel opens (exchange mode only). */
internal sealed interface WorkspaceMessagesState {
    data object Idle : WorkspaceMessagesState
    data object Syncing : WorkspaceMessagesState
    data object Synced : WorkspaceMessagesState
    data class Failed(val reason: MatrixClientError?) : WorkspaceMessagesState

    /**
     * Running, done, or failed in a way only the member's action changes: the workspace start-up is not run
     * again. A transient failure (try later, network, service, rate limit, unknown) runs again on the next load.
     */
    val isSettled: Boolean get() = this is Syncing || this is Synced ||
        (this is Failed && reason in TERMINAL_FAILURES)

    companion object {
        private val TERMINAL_FAILURES = setOf(MatrixClientError.ACCESS_ENDED, MatrixClientError.OPEN_MESSAGES_REQUIRED,
            MatrixClientError.MESSAGES_UNAVAILABLE, MatrixClientError.IDENTITY_UNAVAILABLE)
    }
}

/** Pending action blocked behind `LeaveCallGuard` while a voice/video call is active. */
sealed interface PendingCallLeaveAction {
    data class SwitchSpace(val target: KnownSpace) : PendingCallLeaveAction
    data class SignInAdditionalSpace(
        val issuer: String,
        val organisationId: String?,
        val organisationSlug: String?,
        val prompt: AuthPrompt?,
        val onSuccess: (() -> Unit)?,
    ) : PendingCallLeaveAction
    data class AcceptInviteWorkspace(val organisationId: String) : PendingCallLeaveAction
    data class OpenPushTargetInSpace(val targetSpace: KnownSpace, val pushTarget: PushTapTarget) : PendingCallLeaveAction
}

/** Confirmation prompt state for `LeaveCallGuard` before switching away from an active call. */
data class PendingSpaceSwitch(
    val targetName: String,
    val activeCallChannelName: String? = null,
    val target: KnownSpace? = null,
    val action: PendingCallLeaveAction = target?.let { PendingCallLeaveAction.SwitchSpace(it) }
        ?: PendingCallLeaveAction.AcceptInviteWorkspace(""),
) {
    constructor(target: KnownSpace, activeCallChannelName: String? = null) : this(
        targetName = target.name,
        activeCallChannelName = activeCallChannelName,
        target = target,
        action = PendingCallLeaveAction.SwitchSpace(target),
    )
}

sealed interface SessionPhase {
    data object Restoring : SessionPhase
    data object SignedOut : SessionPhase
    data object SigningIn : SessionPhase
    data class SignedIn(val session: Session) : SessionPhase
}

sealed interface MemberState {
    data object Loading : MemberState
    data class Loaded(val name: String, val organisation: String?) : MemberState
    data object CoreUnavailable : MemberState
    /**
     * Core answered 403. Core gives the same generic `forbidden` to an owner whose claim is not finished yet
     * and to anyone without an active membership, so the app cannot tell them apart and does not guess: one
     * state, which offers Check again and sign-out, and no link out of the app. Finishing a claim on the web changes Core's
     * answer, so `/me` is fetched again when the app returns to the foreground and on Check again
     * ([SessionController.checkMemberAgain]), never on its own.
     */
    data object NoOrganisationYet : MemberState

    companion object {
        /** What the screen shows when `/me` kept the session but named no member. */
        internal fun of(failure: MeFailure): MemberState = when (failure) {
            MeFailure.Forbidden -> NoOrganisationYet
            MeFailure.ProtocolViolation, MeFailure.ServiceUnavailable, MeFailure.IdentityUnavailable,
            is MeFailure.Transport -> CoreUnavailable
        }
    }
}

/** Only Loaded grants workspace authority; retained presentation is display-only. */
sealed interface WorkspaceViewState {
    /** Waiting for /me, not in the foreground, or no signed-in member: no second loading announcement. */
    data object Hidden : WorkspaceViewState
    data object Loading : WorkspaceViewState
    /** A successful member read did not resolve exactly one selected organisation. */
    data object TargetUnavailable : WorkspaceViewState
    data class Loaded(val snapshot: WorkspaceSnapshot, val shellWasVisible: Boolean = false) : WorkspaceViewState
    /** Display-only names and order; this is deliberately never Loaded authority. */
    data class Rereading(val presentation: ShellPresentation) : WorkspaceViewState
    data class Unavailable(@param:StringRes val message: Int, val presentation: ShellPresentation? = null) : WorkspaceViewState

    companion object {
        internal fun of(failure: WorkspaceFailure): WorkspaceViewState = Unavailable(when (failure) {
            WorkspaceFailure.Forbidden, WorkspaceFailure.NotFound -> R.string.workspace_unavailable
            WorkspaceFailure.ProtocolViolation -> R.string.workspace_invalid_response
            WorkspaceFailure.ServiceUnavailable, WorkspaceFailure.IdentityUnavailable -> R.string.workspace_service_unavailable
            is WorkspaceFailure.Transport -> R.string.workspace_connection_unavailable
        })
    }
}

/** Closed reader enums only: unknown wire states refuse the whole response before reaching the UI. */
@StringRes
internal fun workspaceRoomLabel(state: ChannelRoomState): Int? = when (state) {
    ChannelRoomState.PENDING -> R.string.workspace_room_pending
    ChannelRoomState.READY -> null
    ChannelRoomState.FAILED -> R.string.workspace_room_failed
}

/**
 * The process's one session owner: one AppAuth adapter, one [KoderaSignInService] (so one refresh
 * lock and one in-memory session per process), and what the interface shows of them. Activities come
 * and go and attach to it; it outlives them. Holds no token: those stay inside the sign-in service
 * and the sealed session file. State changes on the main thread only; the blocking sign-in, refresh
 * and Core calls run on worker threads and are fenced when they land late.
 *
 * Each signed-in session gets one [CoreRequester] (one OkHttp client and connection pool), shared by
 * every Core client of that session and closed once when the session ends or [close] runs.
 *
 * [get] builds the process's one; host tests build their own around a fake browser step, with [main]
 * a queue they drain on the test thread, and may answer `/me` themselves through [fetchMember].
 */
class SessionController internal constructor(
    private val deployment: Deployment,
    private val backend: BrowserAuthorization?,
    private val service: SignInService?,
    /** Runs a task on the main thread. */
    private val main: Executor,
    private val onMainThread: () -> Boolean,
    private val workers: Executor,
    /** Blocks, on a worker. Core's `/me` through the session's requester; a host test's script in tests. */
    private val fetchMember: (CoreMeClient) -> MeOutcome = CoreMeClient::fetch,
    /** Returns an already-decoded answer; tests can hold it across session/foreground transitions. */
    private val fetchWorkspace: (CoreWorkspaceClient, String) -> WorkspaceOutcome = CoreWorkspaceClient::fetch,
    val voluntaryProximityController: VoluntaryProximitySessionController? = null,
    private val fetchProximity: (CoreProximityClient, String) -> ProximityBootstrap? = CoreProximityClient::bootstrap,
    private val clockUnixSeconds: () -> Long = { System.currentTimeMillis() / 1_000L },
    private val rustSessionVault: RustSessionVault? = null,
    private val sessionStateDir: File? = null,
    private val registerPush: (PushWakeupCoordinator, String, String, String, String) -> Unit =
        { client, deviceId, endpoint, p256dh, auth -> client.registerDeviceWakeup(deviceId, endpoint, p256dh, auth) },
    private val revokePush: (PushWakeupCoordinator, String) -> Unit = PushWakeupCoordinator::revokeOnSignOut,
    private val matrixSsoAuthorizer: MatrixSsoAuthorizer? = null,
    private val matrixHttpStub: MatrixHttpStub? = null,
    private val conversationTransportFactory: ((
        ChannelConversationScope,
        CoreRequester?,
        AcceptedOwner?,
        MemberOrganisation?,
        String?,
        SessionFence,
    ) -> ChannelConversationTransport?)? = null,
    private val checkInProximity: (CoreProximityClient, String, String, Long, String) -> ProximityCheckInReceipt =
        { client, id, token, ttl, note -> client.checkIn(id, token, ttl, note, handle = null) },
    private val nearbyProximity: (CoreProximityClient, String) -> List<ProximityBrokerPeer> = CoreProximityClient::nearby,
    private val resolveProximity: (CoreProximityClient, String, List<ObservedProximityToken>) -> List<ProximityBrokerPeer> = CoreProximityClient::resolve,
    private val departProximity: (CoreProximityClient, String) -> Unit = CoreProximityClient::departPresence,
    private val matrixSessionExchange: MatrixSessionExchangeWiring = MatrixSessionExchangeWiring.disabled,
    private val signOutIntents: SignOutIntentStore? = null,
    /** Blocks, on a worker. Core's tenant read; read only while the exchange is enabled. */
    private val fetchTenant: (CoreTenantClient, String) -> TenantResolution = CoreTenantClient::resolve,
    /** Flushes a directory's entries to the storage device. Tests inject a failure. */
    private val syncDirectory: (java.nio.file.Path) -> Unit = ::syncDirectoryChannel,
    private val requestDeletion: (CoreSafetyClient, String?, String) -> SafetyOutcome<AccountDeletionReceipt> =
        { client, reason, key -> client.requestAccountDeletion(reason, key) },
    private val requestReport: (CoreSafetyClient, String, String, String, String, String?, String?) -> SafetyOutcome<AbuseReportReceipt> =
        CoreSafetyClient::reportAbuse,
    /** Optional verified directory lookup override; when absent, uses the in-memory B10 resolver cache. */
    private val reportMembershipId: ((organisationId: String, sender: String) -> String?)? = null,
    private val requestResolveSenders: (CoreSafetyClient, String, String, List<String>) -> SafetyOutcome<Map<String, String>> =
        CoreSafetyClient::resolveReportSenders,
    private val requestListBlocks: (CoreSafetyClient, String, String?, Int) -> SafetyOutcome<BlockedMembersPage> =
        CoreSafetyClient::listBlockedMembers,
    private val requestBlock: (CoreSafetyClient, String, String, String) -> SafetyOutcome<BlockedMemberRecord> =
        CoreSafetyClient::blockMember,
    private val requestUnblock: (CoreSafetyClient, String, String) -> SafetyOutcome<Unit> =
        CoreSafetyClient::unblockMember,
    /** Optional debug/test seam supplying a live confidential conversation controller. */
    private val confidentialConversationFactory: ((
        ChannelConversationScope,
        SessionFence,
        ConfidentialBoundaryTracker,
    ) -> ConfidentialConversationController?)? = null,
    private val voiceMediaEngine: VoiceMediaEngine? = null,
    private val voiceSystemCallBridge: VoiceSystemCallBridge = VoiceSystemCallBridge.NoOp,
    private val voiceGrantProvider: VoiceCallGrantProvider? = null,
    private val pushStateStore: PushStateStore? = null,
    private val pushCleanupStore: PushCleanupStore? = null,
    private val pushNotificationDisplayer: PushNotificationDisplayer? = null,
    private val foregroundConversationTracker: ForegroundConversationTracker = ForegroundConversationTracker(),
    private val notificationPermissionPolicy: NotificationPermissionPolicy? = null,
    private val pushTransport: AndroidPushTransport? = null,
    private val registerNativePush: (PushWakeupCoordinator, String, NativePushSubscriptionPayload) -> Unit =
        { client, deviceId, payload -> client.registerNativeSubscription(deviceId, payload) },
    private val setMatrixPusher: ((PersistedMatrixSession, MatrixPusherRegistration, SessionFence) -> Unit)? = null,
    private val deleteMatrixPusher: ((String, String, String, String) -> Boolean)? = null,
) : AutoCloseable {
    // Exact service-issued receipt returned by the accepted sign-in or restore.
    @Volatile private var generation: AcceptedOwner? = null
    @Volatile private var activeSessionFence = SessionFence()
    /** Opaque UI lifetime; stable across Activity recreation, replaced with the authenticated fence. */
    internal var navigationFenceId by mutableStateOf(java.util.UUID.randomUUID().toString())
        private set
    internal val navigationOrganisationSlug: String? get() = activeMemberOrganisation?.slug
    @Volatile internal var failedSendStore = FailedSendStore(activeSessionFence)
        private set
    private enum class MarkerState { ABSENT, PRESENT, UNAVAILABLE }
    private val vaultStateLock = Any()

    /**
     * One lock per accepted owner, serialising [rememberExchangeTenant]'s disk write with its publication. Taken
     * before [vaultStateLock], never inside it, and never by a sign-out or retirement; per owner, so a retired
     * owner's stalled write never holds back the tenant of the session that replaced it.
     */
    private val tenantWriteLocks = java.util.WeakHashMap<AcceptedOwner, Any>()

    private fun tenantWriteLock(owner: AcceptedOwner): Any = synchronized(tenantWriteLocks) { tenantWriteLocks.getOrPut(owner) { Any() } }

    /**
     * Without exchange mode: the refresh tokens Matrix already answered for, per accepted owner, shared by every
     * transport of that realm session: a channel reopened while a spent token's clean-up is blocked never sends it.
     */
    private val spentRefreshTokens = java.util.WeakHashMap<AcceptedOwner, MatrixSpentRefreshTokens>()

    private fun spentRefreshTokens(owner: AcceptedOwner): MatrixSpentRefreshTokens =
        synchronized(spentRefreshTokens) { spentRefreshTokens.getOrPut(owner) { MatrixSpentRefreshTokens() } }
    @Volatile private var vaultNotWiped = false
    /**
     * Advances at every session start, session end and push-ID registration. A late clean-up deletes
     * the shared local identifiers only when nothing happened since its session ended.
     */
    private val sessionLifecycleEpoch = java.util.concurrent.atomic.AtomicLong()
    /** A wipe without an issuer scope failed: only a later full wipe clears the marker. Guarded by [vaultStateLock]. */
    private var globalWipeFailed = false
    /**
     * Scoped retirements whose failure set the marker. Once an open or seal has run them all (and no full
     * wipe failed), the marker goes. Guarded by [vaultStateLock].
     */
    private val pendingMarkerRetirements = LinkedHashSet<VaultRetirement>()
    /** Clearing the marker file itself failed after its retirements finished; retry on the next settle. Guarded by [vaultStateLock]. */
    private var markerCleanupPending = false
    private var inMemoryVaultDeviceId: String? = null
    @Volatile private var registeredPushDeviceId: String? = null
    private var activeMemberProfile: MemberProfile? = null
    private var activeMemberOrganisation: MemberOrganisation? = null
    @Volatile private var preferredOrganisationId: String? = null
    @Volatile private var preferredOrganisationSlug: String? = null
    private var activeVaultOrganisationId: String? = null
    var nativeCalls: NativeTelecomRuntime? = null
        private set
    private var activeMatrixTransport: MatrixChannelConversationTransport? = null
    /** Exchange mode: the workspace's own transport, started when the workspace loads. */
    private var workspaceMatrixTransport: MatrixChannelConversationTransport? = null
    private var workspaceMatrixScope: Pair<String, SessionFence>? = null
    /** The workspace transport's link to the session fence it was started under, released when it stops. */
    private var workspaceFenceRegistration: Pair<SessionFence, Long?>? = null
    internal var workspaceMessages by mutableStateOf<WorkspaceMessagesState>(WorkspaceMessagesState.Idle)
        private set
    /**
     * One state per issuer and Matrix account, shared by every transport of the session: its lock (one
     * exchange or Matrix refresh at a time per device) and its terminal access-ended.
     */
    private val exchangeAccounts = MatrixExchangeAccounts()
    private val advertisedSignOut = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** Detached grants stay usable only in memory until all of their device revocations finish. */
    // False while sealing, releasing push registrations or recovering the local grant.
    private val pendingSignOutOwners = java.util.concurrent.ConcurrentHashMap<AcceptedOwner, Boolean>()
    var requestingAccountDeletion by mutableStateOf(false)
        private set
    @Volatile private var requestingAccountDeletionOnWorker = false

    private fun updateRequestingAccountDeletion(value: Boolean) {
        requireMain()
        requestingAccountDeletionOnWorker = value
        requestingAccountDeletion = value
    }

    private class SafetyAttempt<T>(val owner: AcceptedOwner, val organisationId: String? = null) {
        var state by mutableStateOf(SafetyAttemptState<T>())
            private set
        private val completions = mutableListOf<(SafetyOutcome<T>) -> Unit>()

        /** Join active work or replay a terminal result. Retryable results admit an explicit retry. */
        fun attach(completion: (SafetyOutcome<T>) -> Unit): Boolean {
            val outcome = state.outcome
            if (outcome == null) completions.add(completion)
            else if (outcome is SafetyOutcome.Refused && outcome.error.isRetryable) return false
            else completion(outcome)
            return true
        }

        fun finish(outcome: SafetyOutcome<T>) {
            state = SafetyAttemptState(outcome)
            val listeners = completions.toList()
            completions.clear()
            listeners.forEach { listener -> runCatching { listener(outcome) } }
        }
    }

    private class ReportSenderCache(
        val owner: AcceptedOwner,
        val requester: CoreRequester,
        val organisationId: String,
        val channelId: String,
        val conversation: ChannelConversationController,
    ) {
        @Volatile var invalidated = false
        val resolved = HashMap<String, String>()
        val settled = HashSet<String>()
        val inFlight = HashSet<String>()
        val retryableFailed = HashSet<String>()
    }

    /** Strictly memory-only (Cache-Control: no-store), conversation-scoped B10 sender resolution state. */
    @Volatile private var reportSenderCache: ReportSenderCache? = null
    private var reportSendersRevision by mutableLongStateOf(0L)

    /** Pending validated notification tap waiting for signed-in workspace / space switch resolution. */
    var pendingPushTapTarget by mutableStateOf<PushTapTarget?>(null)
        private set

    /** Monotonic counter incremented when a channel/DM actually opens; gates API 33+ `POST_NOTIFICATIONS` prompt. */
    var channelOpenedPromptSequence by mutableIntStateOf(0)
        private set

    private data class ActiveMatrixPusherRecord(
        val issuer: String,
        val organisationId: String,
        val homeserverOrigin: String,
        val accessToken: String,
        val pushkey: String,
        val appId: String,
    )

    private val pushLifecycleLock = Any()
    /**
     * Per-owner worker-only execution lock serializing Core/Matrix push network calls & departing
     * space teardown for the same [AcceptedOwner] without blocking detached sign-outs of other owners.
     */
    private val pushExecutionLocks = java.util.WeakHashMap<AcceptedOwner, Any>()
    private val fallbackPushExecutionLock = Any()
    private fun pushExecutionLockFor(owner: AcceptedOwner?): Any =
        if (owner == null) fallbackPushExecutionLock
        else synchronized(pushExecutionLocks) { pushExecutionLocks.getOrPut(owner) { Any() } }
    /** Single-lane serialized executor for all push registration, rotation, reconciliation, and teardown work. */
    private val pushQueue = SerialExecutor(workers)
    /** Monotonic generation counter invalidating stale push registrations across rotations and space transitions. */
    private val pushGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    /** Set when Matrix setPusher fails non-fatally or a switch rollback requires re-reconciliation. */
    private val pushReconcileNeeded = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var lastNotificationsPermitted = false
    @Volatile private var activePushRegistration: PushEndpointRegistration? = null
    @Volatile private var activeMatrixPusher: ActiveMatrixPusherRecord? = null
    private val roomToChannelHints = java.util.concurrent.ConcurrentHashMap<String, PushRoomRouteHint>()
    private var unifiedPushBridgeHandler: ((Intent) -> Boolean)? = null

    init {
        pushStateStore?.load()?.let { restored ->
            roomToChannelHints.putAll(restored.roomDirectory)
        }
        val transport = pushTransport
        if (transport != null) {
            transport.start(object : AndroidPushTransportListener {
                override fun onEndpointRegistered(registration: PushEndpointRegistration) {
                    main.execute {
                        if (closed) return@execute
                        when (phase) {
                            is SessionPhase.SignedIn -> registerNativePushEndpoint(registration)
                            SessionPhase.Restoring -> persistPendingEndpointDuringRestore(registration)
                            SessionPhase.SignedOut, SessionPhase.SigningIn -> Unit
                        }
                    }
                }

                override fun onEndpointUnregistered(reason: String?) {
                    main.execute {
                        if (closed) return@execute
                        when (phase) {
                            is SessionPhase.SignedIn -> unregisterNativePush(reason)
                            SessionPhase.Restoring -> persistPendingUnregisterDuringRestore()
                            SessionPhase.SignedOut, SessionPhase.SigningIn -> Unit
                        }
                    }
                }

                override fun onRegistrationFailed(reason: String?) {
                    // Soft failure: preserve any existing working push subscription intact.
                }

                override fun onWakeupReceived(wakeup: Dec3WakeupPayload) {
                    handleDec3PushWakeup(wakeup)
                }
            })
            if (transport is UnifiedPushTransport) {
                val handler: (Intent) -> Boolean = { intent -> transport.handleBroadcast(intent) }
                unifiedPushBridgeHandler = handler
                PushRuntimeBridge.attach(handler)
            }
        }
    }

    private val deletionAttempts = mutableStateMapOf<String, SafetyAttempt<AccountDeletionReceipt>>()
    private val reportAttempts = mutableStateMapOf<String, SafetyAttempt<AbuseReportReceipt>>()
    internal fun accountDeletionAttempt(key: String): SafetyAttemptState<AccountDeletionReceipt>? = deletionAttempts[key]?.state
    internal fun abuseReportAttempt(key: String): SafetyAttemptState<AbuseReportReceipt>? = reportAttempts[key]?.state
    private var fullSignOutRunning by mutableStateOf(false)
    private var signOutRetryRunning by mutableStateOf(false)
    @Volatile private var retryVaultSignOut: (() -> Boolean)? = null
    private data class PendingWorkspaceSignOut(
        val organisation: MemberOrganisation,
        val issuer: String?,
    )
    private val pendingWorkspaceSignOuts = linkedMapOf<String, PendingWorkspaceSignOut>()
    private val runningWorkspaceSignOuts = mutableSetOf<String>()
    var workspaceSignOutNotice by mutableStateOf<Int?>(null)
        private set
    @Volatile private var grantRemovalPending = false
    var signOutFinishing by mutableStateOf(false)
        private set

    private fun signOutGrant(owner: AcceptedOwner?): SignOutGrant? = owner?.let { accepted ->
        accepted.authenticatedSubject()?.let { subject -> SignOutGrant(accepted.session.issuer, subject) {
            freshIdToken(accepted)?.takeIf { accepted.authenticatedSubject() == subject && !accepted.isRetired }
        } }
    }

    private fun replaySignOuts(owner: AcceptedOwner? = generation, grantDefinitelyAbsent: Boolean = false,
        fence: SessionFence = SessionFence(), issuerFilter: String? = null, waitForRetry: Boolean = true,
        excludedIssuer: String? = null): Boolean = try {
        val store = signOutIntents
        val owners = (pendingSignOutOwners.filterValues { it }.keys + listOfNotNull(owner)).distinct().filter { !it.isRetired }
        val grants = owners.mapNotNull(::signOutGrant).associateBy { it.issuer to it.subject }
        val unidentifiedIssuers = owners.filter { it.authenticatedSubject() == null }.map { it.session.issuer }.toSet()
        for (binding in store?.pending(issuerFilter).orEmpty().map { it.issuer to it.subject }.distinct()) {
            if (binding.first == excludedIssuer) continue
            val grant = grants[binding]
            store?.replay(binding.first, grant, waitForRetry = waitForRetry,
                grantDefinitelyAbsent = grantDefinitelyAbsent && grant == null && binding.first !in unidentifiedIssuers, subject = binding.second, fence = fence)
        }
        for ((accepted, ready) in pendingSignOutOwners.entries.toList()) {
            fence.checkActive()
            val subject = accepted.authenticatedSubject()
            if (ready && (subject == null || store?.pending(accepted.session.issuer)?.none { it.subject == subject } != false) &&
                pendingSignOutOwners.remove(accepted, true)) accepted.signOut()
        }
        store?.pending(issuerFilter)?.isEmpty() != false
    } catch (_: TokenStoreException) { false }
    catch (error: MatrixClientException) {
        if (error.reason != MatrixClientError.SIGNED_OUT || !fence.isInvalidated) throw error
        false
    }

    /** Dedicated issuers whose OIDC grant deletion failed and still owe a retry via `retryPendingRetireIssuer`. */
    private val pendingFailedIssuerOidcCleanups = linkedSetOf<String>()
    /** Dedicated issuers whose Matrix KDV2 vault retirement failed (canonicalIssuer -> orgIds). */
    private val pendingFailedIssuerVaultCleanups = LinkedHashMap<String, MutableSet<String>>()
    /** True when remote sign-out intent replay is still incomplete or unreadable. */
    private var hasPendingSignOutReplay = false
    private var preferredOrganisationExplicit = false

    private fun hasPendingFailedIssuerCleanups(): Boolean =
        pendingFailedIssuerOidcCleanups.isNotEmpty() || pendingFailedIssuerVaultCleanups.isNotEmpty()

    private fun publishSignOutFinishing(replayComplete: Boolean? = null) {
        if (replayComplete != null) {
            hasPendingSignOutReplay = !replayComplete
        }
        signOutFinishing = hasPendingSignOutReplay || pendingWorkspaceSignOuts.isNotEmpty() || hasPendingFailedIssuerCleanups()
    }

    fun retrySignOuts() {
        requireMain()
        if (closed || fullSignOutRunning || signOutRetryRunning ||
            phase == SessionPhase.Restoring || phase == SessionPhase.SigningIn) return
        if (pendingWorkspaceSignOuts.isNotEmpty()) {
            pendingWorkspaceSignOuts.values.toList().forEach { pending ->
                signOutWorkspace(pending.organisation.id, pending.issuer)
            }
            return
        }
        val signedOut = phase == SessionPhase.SignedOut
        val failedOidcIssuers = pendingFailedIssuerOidcCleanups.toList()
        val failedVaultEntries = pendingFailedIssuerVaultCleanups.mapValues { it.value.toList() }
        val hasDedicatedRetries = failedOidcIssuers.isNotEmpty() || failedVaultEntries.isNotEmpty()
        val hasPendingPushCleanup = pushCleanupStore?.hasPendingOrUnresolved() == true
        if (signedOut && !signOutFinishing && effectiveMarkerState() == MarkerState.ABSENT && !hasDedicatedRetries && !hasPendingPushCleanup) return
        if (!signedOut && signOutIntents == null && !hasDedicatedRetries && !hasPendingPushCleanup) return
        signOutRetryRunning = true
        val svc = service
        val replayOwner = generation
        // Serialize dedicated issuer cleanup retries on spaceTransitionQueue against replacement sign-in!
        val executor: Executor = if (hasDedicatedRetries) spaceTransitionQueue else workers
        executor.execute {
            val pushReplayComplete = if (hasPendingPushCleanup) {
                synchronized(pushExecutionLockFor(replayOwner)) {
                    replayPendingPushCleanups(replayOwner)
                }
            } else true
            val recovery = if (signedOut) recoverInterruptedSignOut() else null
            val retriedOidcSucceeded = ArrayList<String>()
            var oidcRetryComplete = true
            for (failedIssuer in failedOidcIssuers) {
                if (svc?.retryPendingRetireIssuer(failedIssuer) == true) {
                    retriedOidcSucceeded += failedIssuer
                } else {
                    oidcRetryComplete = false
                }
            }
            val retriedVaultSucceeded = ArrayList<String>()
            val newFailedOidcIssuers = ArrayList<String>()
            var vaultRetryComplete = true
            val vault = rustSessionVault
            val storeProbe: Set<String>? = if (failedVaultEntries.isEmpty()) {
                emptySet()
            } else {
                try {
                    val store = svc?.oidcStore
                    if (store != null) {
                        // Probe BOTH retirement marker stores fail-closed: on any transient I/O
                        // outage, defer the entire destructive vault-retry loop rather than wiping
                        // a potentially re-authenticated issuer or deleting an outstanding marker.
                        store.pendingRetireIssuers()
                        store.pendingVaultRetirements().keys
                    } else {
                        emptySet()
                    }
                } catch (_: TokenStoreException) {
                    null
                }
            }
            if (storeProbe == null) {
                vaultRetryComplete = false
            } else {
                for ((failedIssuer, orgIds) in failedVaultEntries) {
                    val activeLiveCanon = svc?.captureAcceptedOwner()?.takeUnless { it.isRetired }
                        ?.session?.issuer?.let(::canonicalIssuerOf)
                    // saveAndActivate() atomically deletes `<hash>.vault-retire` on every fresh
                    // interactive sign-in. Protect an issuer ONLY when its durable `.vault-retire`
                    // marker is absent; if the marker is still present on disk (e.g., crash between
                    // pre-revocation mark and signOutIssuer), proceed with vault retirement AND
                    // finish OIDC revocation!
                    val markerStillOnDisk = failedIssuer in storeProbe
                    val reauthenticatedLive = !markerStillOnDisk &&
                        (activeLiveCanon == failedIssuer || svc?.hasStoredGrant(failedIssuer) == true)
                    if (reauthenticatedLive) {
                        val cleared = runCatching { svc?.oidcStore?.clearPendingVaultRetirement(failedIssuer) != false }.getOrDefault(false)
                        if (cleared) retriedVaultSucceeded += failedIssuer else vaultRetryComplete = false
                        continue
                    }
                    val wiped = if (vault != null) {
                        runCatching {
                            vault.retireAndWipe(failedIssuer, orgIds, synchronized(vaultStateLock) { storedVaultDeviceIdLocked() }) {}
                            true
                        }.getOrDefault(false)
                    } else true
                    val oidcRetired = if (markerStillOnDisk) {
                        // Interrupted dedicated sign-out may have crashed before signOutIssuer()
                        // ran; always finish OIDC revocation independently of vault retry outcome.
                        if (svc?.signOutIssuer(failedIssuer) == false) {
                            newFailedOidcIssuers += failedIssuer
                            oidcRetryComplete = false
                            false
                        } else true
                    } else true
                    if (wiped && oidcRetired) {
                        val cleared = runCatching { svc?.oidcStore?.clearPendingVaultRetirement(failedIssuer) != false }.getOrDefault(false)
                        if (cleared) retriedVaultSucceeded += failedIssuer else vaultRetryComplete = false
                    } else {
                        vaultRetryComplete = false
                    }
                }
            }
            val replayComplete = (if (signOutIntents != null || signedOut) {
                recovery?.complete ?: replaySignOuts(grantDefinitelyAbsent = signedOut)
            } else true) && pushReplayComplete && pushCleanupStore?.hasPendingOrUnresolved() != true
            val complete = replayComplete && oidcRetryComplete && vaultRetryComplete
            main.execute {
                signOutRetryRunning = false
                if (closed || fullSignOutRunning) return@execute
                pendingFailedIssuerOidcCleanups.removeAll(retriedOidcSucceeded)
                pendingFailedIssuerOidcCleanups.addAll(newFailedOidcIssuers)
                for (cleanedVaultIssuer in retriedVaultSucceeded) {
                    pendingFailedIssuerVaultCleanups.remove(cleanedVaultIssuer)
                }
                val allIssuersCleaned = !hasPendingFailedIssuerCleanups()
                if (recovery?.localComplete == false || !allIssuersCleaned) {
                    notice = R.string.session_not_wiped
                    if (!signedOut && !allIssuersCleaned) {
                        workspaceSignOutNotice = R.string.session_not_wiped
                    }
                } else {
                    if (notice == R.string.session_not_wiped) notice = null
                    if (workspaceSignOutNotice == R.string.session_not_wiped) workspaceSignOutNotice = null
                }
                val wasFinishing = signOutFinishing
                publishSignOutFinishing(replayComplete = replayComplete)
                if (signedOut && recovery?.localComplete == true && recovery.preserveActiveSession &&
                    phase == SessionPhase.SignedOut && service != null) {
                    started = true
                    phase = SessionPhase.Restoring
                    workers.execute { restoreSession(service, recovery) }
                } else if (complete && allIssuersCleaned && !hasPendingSignOutReplay && phase is SessionPhase.SignedIn && (wasFinishing ||
                    (workspaceMessages as? WorkspaceMessagesState.Failed)?.reason?.let { it != MatrixClientError.ACCESS_ENDED } == true)) retryWorkspace()
            }
        }
    }

    /**
     * The realm session the exchange store records under, per accepted owner. Retired synchronously when the
     * session ends, so a late answer of the ended session (a `403`, a deadline) records nothing.
     */
    private var exchangeScope: Pair<AcceptedOwner, MatrixExchangeScope>? = null
    /**
     * Issuers whose ended sessions still owe the removal of their exchange state from the store, with the serial
     * of the latest retirement. Each is also flagged in the session directory, so a later launch finishes the
     * removal before any exchange state of that issuer is read again. Guarded by [vaultStateLock].
     */
    private val owedExchangeCleanups = HashMap<String, Long>()
    private var exchangeCleanupSerial = 0L
    /**
     * Directories that gained a directory (the session directory, or one of its parents) whose link is not yet
     * known to be durable: synced, outermost first, before the next clean-up flag counts as kept. Guarded by
     * [vaultStateLock].
     */
    private val pendingFlagParentSyncs = LinkedHashSet<File>()
    /** Clean-up flags deleted whose directory sync has not succeeded yet. Guarded by [vaultStateLock]. */
    private val pendingFlagDeleteSyncs = HashSet<String>()
    /**
     * Whether the clean-up flags' directory was synced by this controller since it was created and since its last
     * flag deletion. False at start: a deletion an earlier process made, whose sync failed before it stopped,
     * leaves no flag behind, so the first settle here syncs the directory before any session reads the store.
     * Guarded by [vaultStateLock].
     */
    private var stateDirDeletionSynced = false
    @Volatile private var activeMatrixSession: PersistedMatrixSession? = null
    @Volatile private var activeConversationMatrixSession:
        Pair<ChannelConversationController, java.util.concurrent.atomic.AtomicReference<PersistedMatrixSession?>>? = null
    /** Cancellations still registered on the live session fence: for leak checks. */
    internal val sessionFenceCancellations: Int get() = activeSessionFence.pendingCancellations
    private val _isForeground = MutableStateFlow(false)
    val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()
    var readAttemptId by mutableLongStateOf(0L)
        private set
    private var readTicket = Any()
    private var targetOrganisation: String? = null
    private var loading = false
    private var proximityPermissionPause: Any? = null
    private var proximityScope: Pair<String, String>? = null
    private var resumed = false
    @Volatile private var closed = false
    /** The signed-in session's Core clients; null when signed out or when Core is not configured. */
    private var core: CoreClients? = null
    private var started = false
    /** The sign-in in flight was cancelled because no Activity could receive its result, not by the member. */
    private var stranded = false
    private var signInTicket: SignInAttempt? = null
    private var runningSignIn by mutableStateOf<SignInAttempt?>(null)
    private var signInReturned = false
    private var pendingSignInCompletion: (() -> Unit)? = null
    var cancellingSignIn by mutableStateOf(false)
        private set
    private class ProximityRun(val client: CoreProximityClient, val workspaceId: String, val owner: AcceptedOwner) {
        @Volatile var finished = CompletableFuture<Unit>()
        @Volatile var checkedIn = false
        @Volatile var expiresAt = 0L
        @Volatile var stopped = false
        var pollTimer: Timer? = null
    }
    private var proximityRun: ProximityRun? = null
    private var proximityDeparture = CompletableFuture.completedFuture(Unit)
    private var loadedWorkspaceKey: String? = null
    private var proximityTicket = Any()
    @Volatile private var proximityRebootstrapPending = false
    private var activeProximityConsent: ProximityConsentRequest? = null
    private var proximityConsentAnswered = false
    private var activateAfterProximityConsent = false
    private var proximityPermissionsPrompted = false
    var proximityPreparing by mutableStateOf(false)
        private set
    var proximityMessage by mutableStateOf<Int?>(null)
        private set

    var phase by mutableStateOf<SessionPhase>(SessionPhase.Restoring)
        private set
    var member by mutableStateOf<MemberState>(MemberState.Loading)
        private set
    var workspace by mutableStateOf<WorkspaceViewState>(WorkspaceViewState.Hidden)
        private set
    /** Why the last attempt did not end signed in, as a catalogue entry. */
    var notice by mutableStateOf<Int?>(null)
        private set

    val telecomCoordinator = TelecomPushCoordinator()
    val proximityV2Controller = ProximityV2CheckInController()
    val inviteCoordinator = ChannelInviteCoordinator()
    val passkeyCoordinator = PasskeySessionCoordinator()
    private val confidentialBoundaryTracker = ConfidentialBoundaryTracker()
    private val observedChannelAlgorithms = HashMap<String, String>()
    private val activeDocsControllers = java.util.Collections.newSetFromMap(java.util.WeakHashMap<DocsWorkspaceController, Boolean>())
    var activeConversation by mutableStateOf<ChannelConversationController?>(null)
        private set
    var activeConfidentialConversation by mutableStateOf<ConfidentialConversationController?>(null)
        private set
    var directMessagesController by mutableStateOf<DirectMessagesController?>(null)
        private set
    var productionInviteController by mutableStateOf<ProductionInviteController?>(null)
        private set
    /**
     * Incoming workspace/org invite deep-link target kept strictly in memory (never written to
     * Android savedInstanceState Bundles) and cleared on every sign-out or session retirement.
     */
    var pendingInviteTarget by mutableStateOf<io.kodera.android.app.DeepLinkTarget?>(null)
        private set
    private val cachedTimelineMessages = mutableStateMapOf<String, List<MatrixTimelineMessage>>()
    /** The cache keeps whole timelines, so an unblock restores them; search never sees a hidden sender's messages. */
    val cachedSearchMessages: Map<String, List<MatrixTimelineMessage>>
        get() {
            val hidden = blockedMembers?.hiddenSenders.orEmpty()
            return if (hidden.isEmpty()) cachedTimelineMessages.toMap()
                else cachedTimelineMessages.toMap().mapValues { (_, messages) -> messages.withoutSenders(hidden) }
        }
    /** The active organisation's blocked members; null outside a loaded workspace. */
    internal var blockedMembers by mutableStateOf<BlockedMembersController?>(null)
        private set
    private var directOverviewTransport: MatrixChannelConversationTransport? = null

    fun offerPendingInvite(target: io.kodera.android.app.DeepLinkTarget) {
        requireMain()
        if (closed) return
        if (target is io.kodera.android.app.DeepLinkTarget.WorkspaceInvite ||
            target is io.kodera.android.app.DeepLinkTarget.OrgInvitation
        ) {
            pendingInviteTarget = target
        }
    }

    fun dismissPendingInvite() {
        requireMain()
        pendingInviteTarget = null
    }

    fun isScopePlaintextSearchAllowed(scopeKey: String, isConfidentialFlag: Boolean? = null): Boolean =
        isConfidentialFlag != true && !confidentialBoundaryTracker.isProtected(scopeKey)
    /** App-owned voice call snapshot; survives channel switches, tab switches, and backgrounding. */
    var voiceCallSnapshot by mutableStateOf(VoiceCallSnapshot())
        private set
    private var voiceCallAppliedSeq = 0L
    private var voiceCallSession: VoiceCallSession? = null
    private var voiceCallObserver: AutoCloseable? = null
    @Volatile private var voiceRoomAccessClient: RoomAccessClient? = null
    private data class VoiceGrantContext(
        val parentFence: SessionFence,
        val owner: AcceptedOwner,
        val organisation: MemberOrganisation,
        val requester: CoreRequester,
        val cachedMatrixSession: PersistedMatrixSession?,
    )
    @Volatile private var activeVoiceGrantContext: VoiceGrantContext? = null

    /** Whether this build can sign in at all; when false, entry says sign-in is not offered yet. */
    val signInConfigured: Boolean get() = service != null
    val canSignIn: Boolean get() = !closed && service != null && phase == SessionPhase.SignedOut && runningSignIn == null &&
        !fullSignOutRunning && !signOutRetryRunning && !requestingAccountDeletion
    val developmentIssuer: String? get() = deployment.developmentIssuer
    /** The validated Console origin this build names, or null. Held only: no screen opens it. */
    val consoleOrigin: String? get() = deployment.consoleOrigin

    /** Non-authoritative local directory of known spaces, deterministically ordered (`F7`). */
    var knownSpaces by mutableStateOf<List<KnownSpace>>(emptyList())
        private set
    /** Locally signed-out shared-realm `(canonicalIssuer|organisationId)` tombstones. */
    private val signedOutSpaceKeys = linkedSetOf<String>()
    /** Retired space save keys to evict from hoisted `SaveableStateHolder`. */
    var retiredSpaceSaveKeys by mutableStateOf<List<String>>(emptyList())
        private set
    /** Incremented on full sign-out to dispose the hoisted authenticated `SaveableStateHolder`. */
    var authenticatedSessionEpoch by mutableLongStateOf(0L)
        private set
    /** True when the last local space directory write failed (surfaced for recovery, never silent). */
    var directoryPersistenceError by mutableStateOf(false)
        private set
    /**
     * True when cold-start reading `known-spaces.bin` hit a transient storage/Keystore failure.
     * While true, automatic `/me` organisation selection and directory overwrites are deferred so
     * persisted shared-realm tombstones can never be flattened or bypassed.
     */
    private var directoryHydrationBlocked = false
    /**
     * True once `known-spaces.bin` has been checked without transient failure in the current
     * authenticated lifecycle. Reset on full sign-out/close so interactive sign-in after a failed
     * cold restore always hydrates persisted tombstones before automatic `/me` org selection.
     */
    private var directoryHydrated = false
    fun dismissDirectoryPersistenceError() {
        requireMain()
        directoryPersistenceError = false
    }
    /** Single-lane serialized transition queue over [workers] preventing out-of-order space switches. */
    private val spaceTransitionQueue = SerialExecutor(workers)
    /** Strictly ordered directory writer over [workers] with epoch deletion barrier against full sign-out. */
    private val directoryWriteQueue = SerialExecutor(workers)
    private val directoryBarrierLock = Any()
    private val directoryEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    private val directoryWriteRevision = java.util.concurrent.atomic.AtomicLong(0L)
    /** Monotonic sequence shared by ALL space transitions (shared-realm, dedicated-realm, additional sign-in). */
    private val spaceTransitionSeq = java.util.concurrent.atomic.AtomicLong(0L)
    /** Number of space transition callbacks still pending main-thread delivery. */
    private var pendingSpaceTransitionCallbacks = 0
    /** Monotonic generation bumped when global sign-out / account deletion starts so queued switches abort. */
    private val globalSignOutGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    /** Active `LeaveCallGuard` async media teardown state tracked independently of visible [voiceCallSnapshot]. */
    private var voiceCallTeardownInProgress = false
    /** True when a teardown timed out or threw/rejected and has not yet completed cleanly. */
    private var voiceCallTeardownUnresolved = false
    /** True once [voiceCallTeardownBarrier]'s completion result has been applied on the main thread. */
    private var voiceCallTeardownResultApplied = true
    /** Main-thread-only waiters settled strictly once on timeout or barrier completion. */
    private val voiceCallTeardownWaiters = ArrayList<(Boolean) -> Unit>()

    private fun settleVoiceCallTeardownWaitersOnMain(ok: Boolean) {
        if (voiceCallTeardownWaiters.isEmpty()) return
        val callbacks = voiceCallTeardownWaiters.toList()
        voiceCallTeardownWaiters.clear()
        for (callback in callbacks) {
            callback(ok)
        }
    }
    /** True while [startVoiceCallTeardownBarrier] is itself registering a managed teardown barrier. */
    private var registeringManagedVoiceTeardown = false
    /** Latest system-originated teardown future captured synchronously (including off-main Telecom callbacks). */
    @Volatile private var pendingExternalVoiceTeardown: CompletableFuture<Boolean>? = null
    private var voiceCallTeardownBarrier: CompletableFuture<Boolean>? = null
    private var voiceCallTeardownTimeout: Timer? = null
    internal var voiceCallTeardownTimeoutMillis: Long = 10_000L
    private val issuerLoopback get() = deployment.signIn?.loopback ?: DevelopmentBuild.loopback
    /**
     * Conservative sibling-grant check for destructive push/device-ID teardown: if reading durable
     * retirement markers fails transiently, assume siblings may still exist rather than unregistering
     * the shared push transport or clearing the shared push device ID.
     */
    private fun hasSiblingGrantsConservatively(svc: SignInService?, endedCanonical: String?): Boolean {
        if (svc == null) return false
        val store = svc.oidcStore
        if (store != null) {
            val pendingRetire = try {
                store.pendingRetireIssuers()
            } catch (_: TokenStoreException) {
                return true
            }
            val dirLoad = try {
                store.loadKnownSpacesChecked()
            } catch (_: TokenStoreException) {
                return true
            }
            if (dirLoad is KnownSpaceDirectoryLoad.TransientFailure) return true
            val dir = (dirLoad as? KnownSpaceDirectoryLoad.Loaded)?.directory ?: return false
            val candidates = LinkedHashSet<String>()
            dir.activeIssuer?.let { candidates += it }
            candidates += dir.knownIssuers
            dir.spaces.mapNotNullTo(candidates) { it.canonicalIssuerOrNull(issuerLoopback) }
            return candidates.any { it != endedCanonical && it !in pendingRetire && store.hasStoredGrant(it) }
        }
        return svc.storedIssuers().any { it != endedCanonical }
    }

    private fun canonicalIssuerOf(raw: String): String? =
        runCatching { OidcIssuerKey.canonicalize(raw, issuerLoopback) }.getOrNull()

    /** Active `(canonicalIssuer|organisationId)` key for Space Rail / switcher highlighting. */
    val activeSpaceKey: String?
        get() {
            val issuer = generation?.session?.issuer ?: return null
            val orgId = activeMemberOrganisation?.id
                ?: (workspace as? WorkspaceViewState.Loaded)?.snapshot?.organisationId
                ?: preferredOrganisationId
                ?: return null
            val canonical = canonicalIssuerOf(issuer) ?: return null
            return "$canonical|$orgId"
        }
    /** Active canonical issuer for keying saveable shell state per `(issuer, organisationId)`. */
    val activeSpaceIssuer: String?
        get() = generation?.session?.issuer?.let(::canonicalIssuerOf)
    /** `LeaveCallGuard`: non-null when switching spaces or joining a workspace would disconnect an active call. */
    var pendingSpaceSwitchConfirmation by mutableStateOf<PendingSpaceSwitch?>(null)
        private set
    /** Inline re-auth prompt target when switching to a dedicated-realm space without a valid grant. */
    var pendingSpaceReauth by mutableStateOf<KnownSpace?>(null)
        private set
    var spaceReauthInProgress by mutableStateOf(false)
        private set
    var spaceReauthNotice by mutableStateOf<Int?>(null)
        private set
    private var spaceSwitchTicket = Any()
    private val oidcStore: OidcSessionStore? get() = service?.oidcStore

    fun selectOrganisation(organisationId: String? = null, slug: String? = null) {
        requireMain()
        if (closed) return
        // Invalidate any in-flight cross-issuer switch so a stale worker completion cannot win.
        val seq = spaceTransitionSeq.incrementAndGet()
        spaceSwitchTicket = Any()
        val ownerService = service
        val signedIn = phase as? SessionPhase.SignedIn
        val expectedIssuer = signedIn?.session?.issuer?.let(::canonicalIssuerOf)
        if (signedIn != null && ownerService?.supportsMultiIssuer == true &&
            (spaceTransitionQueue.isBusy || pendingSpaceTransitionCallbacks > 0) && expectedIssuer != null
        ) {
            val signOutGen = globalSignOutGeneration.get()
            val originEpoch = directoryEpoch.get()
            pendingSpaceTransitionCallbacks++
            spaceTransitionQueue.execute {
                val shouldRun = !closed && spaceTransitionSeq.get() == seq &&
                    globalSignOutGeneration.get() == signOutGen && !fullSignOutRunning
                val reconciled = if (shouldRun) {
                    val currentServiceIssuer = ownerService.captureAcceptedOwner()?.session?.issuer?.let(::canonicalIssuerOf)
                    if (currentServiceIssuer != expectedIssuer) {
                        ownerService.switchIssuerAccepted(expectedIssuer) {
                            !closed && spaceTransitionSeq.get() == seq && globalSignOutGeneration.get() == signOutGen && !fullSignOutRunning
                        }
                    } else {
                        ownerService.captureAcceptedOwner()
                    }
                } else null
                main.execute {
                    pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
                    if (closed || globalSignOutGeneration.get() != signOutGen || phase !is SessionPhase.SignedIn) {
                        return@execute
                    }
                    if (spaceTransitionSeq.get() != seq) {
                        reconcileControllerWithServiceOwnerOnMain()
                        return@execute
                    }
                    if (reconciled != null && reconciled !== generation) {
                        if (organisationId != null) signedOutSpaceKeys.remove("$expectedIssuer|$organisationId")
                        preferredOrganisationId = organisationId
                        preferredOrganisationSlug = slug
                        preferredOrganisationExplicit = true
                        snapshotActiveSpaceUnreadLocked()
                        teardownActiveSpaceBeforeEnter()
                        persistActiveSpacePointer(expectedIssuer, organisationId, originEpoch)
                        enter(reconciled, refreshFirst = false)
                    } else if (reconciled != null && !reconciled.isRetired) {
                        applySelectOrganisationOnMain(organisationId, slug, originEpoch)
                    } else {
                        reconcileControllerWithServiceOwnerOnMain()
                    }
                }
            }
            return
        }
        applySelectOrganisationOnMain(organisationId, slug, directoryEpoch.get())
    }

    private fun applySelectOrganisationOnMain(organisationId: String?, slug: String?, originEpoch: Long) {
        val changingOrg = activeMemberOrganisation != null && activeMemberOrganisation?.id != organisationId
        snapshotActiveSpaceUnreadLocked()
        leaveProximitySession()
        proximityPermissionsPrompted = false
        voluntaryProximityController?.updateStatusNote("")
        preferredOrganisationId = organisationId
        preferredOrganisationSlug = slug
        preferredOrganisationExplicit = true
        navigationFenceId = java.util.UUID.randomUUID().toString()
        if (changingOrg) {
            teardownActivePushForBoundary(deleteCoreSubscription = false)
            pushReconcileNeeded.set(true)
            activeMatrixSession = null
            activeConversationMatrixSession?.second?.set(null)
            activeConversationMatrixSession = null
            activeVaultOrganisationId = null
        }
        stopWorkspaceMessages()
        invalidateRead(retainPresentation = false)
        clearReportSenderCache()
        closeChannel()
        if (changingOrg) rotateSessionFence()
        resetParityControllers(clearPendingInvite = false)
        if (changingOrg) clearBlockedMembers()
        if (phase is SessionPhase.SignedIn) {
            ensureProductionInviteController()
        }
        disconnectVoiceCallForSessionBoundary()
        stopAllDocsControllers()
        confidentialBoundaryTracker.clear()
        observedChannelAlgorithms.clear()
        if (phase is SessionPhase.SignedIn) {
            val activeCanon = activeSpaceIssuer
            if (activeCanon != null && organisationId != null) {
                signedOutSpaceKeys.remove("$activeCanon|$organisationId")
            }
            persistActiveSpacePointer(generation?.session?.issuer, organisationId, originEpoch)
            loadMember(refreshFirst = false)
        }
    }

    /**
     * Requests switching to [target] (`F7`).
     * - If a voice or video call is active, triggers `LeaveCallGuard` before disconnecting or switching.
     * - If an async call teardown is still in progress, awaits the teardown barrier before activating.
     * - Otherwise switches immediately (shared realm reuses the OIDC grant; dedicated realm hot-switches
     *   stored grant or presents inline re-auth without wiping sibling issuers).
     */
    fun requestSwitchSpace(target: KnownSpace) {
        requireMain()
        if (closed || phase !is SessionPhase.SignedIn || fullSignOutRunning || spaceReauthInProgress) return
        val targetKey = runCatching { target.spaceKey }.getOrNull() ?: return
        if (targetKey == activeSpaceKey && pendingSpaceReauth == null && !voiceCallTeardownInProgress) return
        if (voiceCallSnapshot.isActive) {
            pendingSpaceSwitchConfirmation = PendingSpaceSwitch(
                target = target,
                activeCallChannelName = voiceCallSnapshot.target?.channelName,
            )
            return
        }
        if (voiceCallTeardownInProgress || voiceCallTeardownUnresolved || hasPendingExternalVoiceTeardown()) {
            adoptPendingExternalVoiceTeardownOnMain()
            if (voiceCallTeardownUnresolved && voiceCallTeardownBarrier?.isDone != false) {
                spaceReauthNotice = R.string.voice_call_error_unavailable
                return
            }
            val barrierTicket = Any().also { spaceSwitchTicket = it }
            spaceTransitionSeq.incrementAndGet()
            awaitVoiceCallTeardown { ok ->
                if (ok && !closed && spaceSwitchTicket === barrierTicket && phase is SessionPhase.SignedIn) {
                    executeSwitchSpace(target)
                }
            }
            return
        }
        executeSwitchSpace(target)
    }

    fun cancelPendingSpaceSwitch() {
        requireMain()
        val pending = pendingSpaceSwitchConfirmation
        pendingSpaceSwitchConfirmation = null
        if (pending?.action is PendingCallLeaveAction.OpenPushTargetInSpace) {
            pendingPushTapTarget = null
        }
    }

    fun confirmLeaveCallAndSwitchSpace() {
        requireMain()
        val pending = pendingSpaceSwitchConfirmation ?: return
        pendingSpaceSwitchConfirmation = null
        val barrierTicket = Any().also { spaceSwitchTicket = it }
        spaceTransitionSeq.incrementAndGet()
        // Wait for real media + camera + LiveKit + Telecom/FGS teardown completion BEFORE rotating
        // session fence and activating the target workspace transition.
        disconnectVoiceCallWithBarrier { ok ->
            if (!ok || closed || spaceSwitchTicket !== barrierTicket) return@disconnectVoiceCallWithBarrier
            when (val action = pending.action) {
                is PendingCallLeaveAction.SwitchSpace -> executeSwitchSpace(action.target)
                is PendingCallLeaveAction.SignInAdditionalSpace -> executeSignInAdditionalSpace(
                    issuer = action.issuer,
                    organisationId = action.organisationId,
                    organisationSlug = action.organisationSlug,
                    prompt = action.prompt,
                    onSuccess = action.onSuccess,
                )
                is PendingCallLeaveAction.AcceptInviteWorkspace -> {
                    pendingInviteTarget = null
                    selectOrganisation(organisationId = action.organisationId)
                }
                is PendingCallLeaveAction.OpenPushTargetInSpace -> {
                    pendingPushTapTarget = action.pushTarget
                    executeSwitchSpace(action.targetSpace)
                }
            }
        }
    }

    fun dismissSpaceReauth() {
        requireMain()
        pendingSpaceReauth = null
        spaceReauthNotice = null
    }

    /**
     * Cancels ONLY an in-flight additional-space / re-auth sign-in attempt while staying signed in
     * on the active space with its owner, workspace, and sibling grants untouched.
     */
    fun cancelAdditionalSignIn() {
        requireMain()
        if (closed || !spaceReauthInProgress) return
        val ticket = signInTicket ?: return
        val owner = service ?: return
        if (cancellingSignIn) return
        cancellingSignIn = true
        workers.execute {
            val cancelled = owner.cancelSignIn(ticket)
            main.execute {
                cancellingSignIn = false
                if (closed || signInTicket !== ticket) return@execute
                if (cancelled) {
                    signInTicket = null
                    runningSignIn = null
                    spaceReauthInProgress = false
                    pendingSignInCompletion = null
                    spaceReauthNotice = R.string.signin_cancelled
                } else {
                    pendingSignInCompletion?.also { pendingSignInCompletion = null }?.invoke()
                }
            }
        }
    }

    private fun executeSwitchSpace(target: KnownSpace) {
        requireMain()
        val currentSession = (phase as? SessionPhase.SignedIn)?.session ?: return
        val currentCanonical = canonicalIssuerOf(currentSession.issuer) ?: return
        val targetCanonical = target.canonicalIssuerOrNull(issuerLoopback) ?: return
        val ownerService = service ?: return
        pendingSpaceReauth = null
        spaceReauthNotice = null
        if (currentCanonical == targetCanonical && !ownerService.supportsMultiIssuer) {
            signedOutSpaceKeys.remove("$targetCanonical|${target.organisationId}")
            selectOrganisation(organisationId = target.organisationId, slug = target.slug)
            return
        }
        val seq = spaceTransitionSeq.incrementAndGet()
        val ticket = Any().also { spaceSwitchTicket = it }
        val signOutGen = globalSignOutGeneration.get()
        val originEpoch = directoryEpoch.get()
        snapshotActiveSpaceUnreadLocked()
        pendingSpaceTransitionCallbacks++
        // Serialize ALL space transitions (shared-realm AND dedicated-realm) on [spaceTransitionQueue]
        // so overlapping rapid taps (e.g. A -> B -> A2) can NEVER complete out of order or desync
        // KoderaSignInService's owner from SessionController.
        spaceTransitionQueue.execute {
            val stillCurrent = !closed && spaceTransitionSeq.get() == seq &&
                globalSignOutGeneration.get() == signOutGen && !fullSignOutRunning
            val shouldCommit = {
                !closed && spaceTransitionSeq.get() == seq && globalSignOutGeneration.get() == signOutGen && !fullSignOutRunning
            }
            var toreDownDepartingPush = false
            val switchOutcome = if (stillCurrent && ownerService.supportsMultiIssuer) {
                val activeSvcOwner = ownerService.captureAcceptedOwner()
                val activeSvcIssuer = activeSvcOwner?.session?.issuer?.let(::canonicalIssuerOf)
                if (activeSvcOwner != null && !activeSvcOwner.isRetired && activeSvcIssuer == targetCanonical) {
                    IssuerSwitchOutcome.Switched(activeSvcOwner)
                } else {
                    if (activeSvcOwner != null && !activeSvcOwner.isRetired) {
                        pushGeneration.incrementAndGet()
                        val departingPusher = synchronized(pushLifecycleLock) {
                            activeMatrixPusher.also { activeMatrixPusher = null }
                        }
                        val departingDeviceId = synchronized(vaultStateLock) {
                            registeredPushDeviceId ?: readPersistedPushDeviceIdLocked()
                        }
                        if (departingPusher != null || departingDeviceId != null) {
                            toreDownDepartingPush = true
                            executePushTeardownOnWorker(
                                captured = CapturedPushTeardown(
                                    issuer = activeSvcOwner.session.issuer,
                                    pusher = departingPusher,
                                    coreDeviceId = departingDeviceId,
                                ),
                                owner = activeSvcOwner,
                                deleteCore = departingDeviceId != null,
                                unregisterTransport = false,
                                wipeStateStore = false,
                            )
                        }
                    }
                    ownerService.switchIssuerResult(target.issuer, shouldCommit)
                }
            } else {
                IssuerSwitchOutcome.ReauthRequired
            }
            main.execute {
                pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
                if (closed || globalSignOutGeneration.get() != signOutGen || phase !is SessionPhase.SignedIn) {
                    return@execute
                }
                if (spaceTransitionSeq.get() != seq || spaceSwitchTicket !== ticket) {
                    reconcileControllerWithServiceOwnerOnMain()
                    if (toreDownDepartingPush) {
                        pushReconcileNeeded.set(true)
                        reconcilePushIfPermitted(lastNotificationsPermitted)
                    }
                    return@execute
                }
                when (switchOutcome) {
                    is IssuerSwitchOutcome.Switched -> {
                        val switched = switchOutcome.owner
                        signedOutSpaceKeys.remove("$targetCanonical|${target.organisationId}")
                        if (switched === generation && currentCanonical == targetCanonical) {
                            applySelectOrganisationOnMain(target.organisationId, target.slug, originEpoch)
                        } else {
                            preferredOrganisationId = target.organisationId
                            preferredOrganisationSlug = target.slug
                            preferredOrganisationExplicit = true
                            teardownActiveSpaceBeforeEnter(deleteCorePush = false)
                            updateKnownSpacesForIssuerReauth(targetCanonical, needsReauth = false, expectedEpoch = originEpoch)
                            persistActiveSpacePointer(targetCanonical, target.organisationId, originEpoch)
                            if (!enter(switched, refreshFirst = false) && !closed) {
                                markIssuerNeedsReauth(target, targetCanonical)
                                reconcileControllerWithServiceOwnerOnMain()
                                if (toreDownDepartingPush) {
                                    pushReconcileNeeded.set(true)
                                    reconcilePushIfPermitted(lastNotificationsPermitted)
                                }
                            } else {
                                pushReconcileNeeded.set(true)
                                reconcilePushIfPermitted(lastNotificationsPermitted)
                            }
                        }
                    }
                    IssuerSwitchOutcome.TransientStorageFailure -> {
                        // Transient storage failure: surface notice ONLY with ZERO store mutations
                        // (never mark target issuer needsReauth and never persist known-spaces.bin).
                        spaceReauthNotice = R.string.signin_storage
                        reconcileControllerWithServiceOwnerOnMain()
                        if (toreDownDepartingPush) {
                            pushReconcileNeeded.set(true)
                            reconcilePushIfPermitted(lastNotificationsPermitted)
                        }
                    }
                    IssuerSwitchOutcome.ReauthRequired -> {
                        markIssuerNeedsReauth(target, targetCanonical)
                        // If an earlier transition already moved KoderaSignInService to another live
                        // owner before this switch failed, reconcile controller to that live owner!
                        reconcileControllerWithServiceOwnerOnMain()
                        if (toreDownDepartingPush) {
                            pushReconcileNeeded.set(true)
                            reconcilePushIfPermitted(lastNotificationsPermitted)
                        }
                    }
                }
            }
        }
    }

    /**
     * Signs into an additional or expired-grant space while staying signed in (`F7`).
     * Enforces `LeaveCallGuard` if a voice/video call is active or still tearing down.
     * Cancelling or failing leaves the currently active space and all sibling stored issuers intact.
     */
    fun signInAdditionalSpace(
        issuer: String,
        organisationId: String? = null,
        organisationSlug: String? = null,
        prompt: AuthPrompt? = null,
        onSuccess: (() -> Unit)? = null,
    ) {
        requireMain()
        if (phase !is SessionPhase.SignedIn) {
            signIn(issuer, organisationId, organisationSlug, prompt)
            return
        }
        if (closed || spaceReauthInProgress || runningSignIn != null || fullSignOutRunning || signOutRetryRunning) return
        if (voiceCallSnapshot.isActive) {
            val label = knownSpaces.firstOrNull {
                organisationId != null && it.organisationId == organisationId
            }?.name ?: organisationSlug ?: issuer
            pendingSpaceSwitchConfirmation = PendingSpaceSwitch(
                targetName = label,
                activeCallChannelName = voiceCallSnapshot.target?.channelName,
                action = PendingCallLeaveAction.SignInAdditionalSpace(
                    issuer = issuer,
                    organisationId = organisationId,
                    organisationSlug = organisationSlug,
                    prompt = prompt,
                    onSuccess = onSuccess,
                ),
            )
            return
        }
        if (voiceCallTeardownInProgress || voiceCallTeardownUnresolved || hasPendingExternalVoiceTeardown()) {
            adoptPendingExternalVoiceTeardownOnMain()
            if (voiceCallTeardownUnresolved && voiceCallTeardownBarrier?.isDone != false) {
                spaceReauthNotice = R.string.voice_call_error_unavailable
                return
            }
            val barrierTicket = Any().also { spaceSwitchTicket = it }
            spaceTransitionSeq.incrementAndGet()
            awaitVoiceCallTeardown { ok ->
                if (ok && !closed && spaceSwitchTicket === barrierTicket && phase is SessionPhase.SignedIn) {
                    executeSignInAdditionalSpace(issuer, organisationId, organisationSlug, prompt, onSuccess)
                }
            }
            return
        }
        executeSignInAdditionalSpace(issuer, organisationId, organisationSlug, prompt, onSuccess)
    }

    private fun executeSignInAdditionalSpace(
        issuer: String,
        organisationId: String?,
        organisationSlug: String?,
        prompt: AuthPrompt?,
        onSuccess: (() -> Unit)?,
    ) {
        requireMain()
        if (phase !is SessionPhase.SignedIn) return
        val owner = service ?: return
        if (closed || spaceReauthInProgress || runningSignIn != null || fullSignOutRunning || signOutRetryRunning) return
        val ticket = SignInAttempt()
        val seq = spaceTransitionSeq.incrementAndGet()
        val transitionTicket = Any().also { spaceSwitchTicket = it }
        val signOutGen = globalSignOutGeneration.get()
        // Capture service's lock-free global retirement generation ON THE MAIN THREAD before
        // dispatching so any intervening global sign-out rejects signInAccepted fail-closed!
        val expectedServiceRetirementGen = owner.currentGlobalRetirementGeneration()
        val originEpoch = directoryEpoch.get()
        signInTicket = ticket
        runningSignIn = ticket
        signInReturned = false
        pendingSignInCompletion = null
        spaceReauthInProgress = true
        spaceReauthNotice = null
        stranded = false
        pendingSpaceTransitionCallbacks++
        spaceTransitionQueue.execute {
            var toreDownDepartingPush = false
            val outcome = if (closed || globalSignOutGeneration.get() != signOutGen || fullSignOutRunning) {
                Result.failure(SignInException(SignInFailure.CANCELLED))
            } else {
                val departingOwner = owner.captureAcceptedOwner()
                val departingCanonical = departingOwner?.session?.issuer?.let(::canonicalIssuerOf)
                val targetCanonical = canonicalIssuerOf(issuer)
                if (departingOwner != null && !departingOwner.isRetired &&
                    (targetCanonical == null || departingCanonical != targetCanonical)
                ) {
                    pushGeneration.incrementAndGet()
                    val departingPusher = synchronized(pushLifecycleLock) {
                        activeMatrixPusher.also { activeMatrixPusher = null }
                    }
                    val departingDeviceId = synchronized(vaultStateLock) {
                        registeredPushDeviceId ?: readPersistedPushDeviceIdLocked()
                    }
                    if (departingPusher != null || departingDeviceId != null) {
                        toreDownDepartingPush = true
                        executePushTeardownOnWorker(
                            captured = CapturedPushTeardown(
                                issuer = departingOwner.session.issuer,
                                pusher = departingPusher,
                                coreDeviceId = departingDeviceId,
                            ),
                            owner = departingOwner,
                            deleteCore = departingDeviceId != null,
                            unregisterTransport = false,
                            wipeStateStore = false,
                        )
                    }
                }
                try {
                    Result.success(owner.signInAccepted(issuer, prompt, ticket, expectedServiceRetirementGen))
                } catch (error: SignInException) {
                    Result.failure(error)
                }
            }
            main.execute {
                pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
                if (closed || runningSignIn !== ticket) return@execute
                signInReturned = true
                val completion: () -> Unit = completion@{
                    runningSignIn = null
                    spaceReauthInProgress = false
                    if (signInTicket !== ticket) return@completion
                    signInTicket = null
                    outcome.onSuccess { accepted ->
                        if (globalSignOutGeneration.get() != signOutGen || phase !is SessionPhase.SignedIn) {
                            return@onSuccess
                        }
                        if (spaceTransitionSeq.get() != seq || spaceSwitchTicket !== transitionTicket) {
                            reconcileControllerWithServiceOwnerOnMain()
                            if (toreDownDepartingPush) {
                                pushReconcileNeeded.set(true)
                                reconcilePushIfPermitted(lastNotificationsPermitted)
                            }
                            return@onSuccess
                        }
                        pendingSpaceReauth = null
                        spaceReauthNotice = null
                        preferredOrganisationId = organisationId
                        preferredOrganisationSlug = organisationSlug
                        preferredOrganisationExplicit = organisationId != null || organisationSlug != null
                        snapshotActiveSpaceUnreadLocked()
                        teardownActiveSpaceBeforeEnter(deleteCorePush = false)
                        val canonical = canonicalIssuerOf(accepted.session.issuer)
                        if (canonical != null) {
                            // Fresh reauthentication supersedes any earlier pending cleanup retry for this issuer
                            // ONLY — never hide an outstanding sign-out intent replay obligation!
                            pendingFailedIssuerOidcCleanups.remove(canonical)
                            pendingFailedIssuerVaultCleanups.remove(canonical)
                            spaceTransitionQueue.execute {
                                runCatching { oidcStore?.clearPendingVaultRetirement(canonical) }
                            }
                            if (!hasPendingFailedIssuerCleanups() && !hasPendingSignOutReplay) {
                                if (workspaceSignOutNotice == R.string.session_not_wiped) workspaceSignOutNotice = null
                                if (notice == R.string.session_not_wiped) notice = null
                            }
                            publishSignOutFinishing()
                            if (organisationId != null) {
                                signedOutSpaceKeys.remove("$canonical|$organisationId")
                            }
                            updateKnownSpacesForIssuerReauth(canonical, needsReauth = false, expectedEpoch = originEpoch)
                            persistActiveSpacePointer(canonical, organisationId, originEpoch)
                        }
                        if (enter(accepted, refreshFirst = false)) {
                            pushReconcileNeeded.set(true)
                            reconcilePushIfPermitted(lastNotificationsPermitted)
                            onSuccess?.invoke()
                        } else {
                            reconcileControllerWithServiceOwnerOnMain()
                            if (toreDownDepartingPush) {
                                pushReconcileNeeded.set(true)
                                reconcilePushIfPermitted(lastNotificationsPermitted)
                            }
                        }
                    }.onFailure { error ->
                        if (globalSignOutGeneration.get() != signOutGen || phase !is SessionPhase.SignedIn) {
                            return@onFailure
                        }
                        val failure = (error as SignInException).failure
                        spaceReauthNotice = if (stranded && failure == SignInFailure.CANCELLED) {
                            R.string.signin_interrupted
                        } else {
                            noticeFor(failure)
                        }
                        reconcileControllerWithServiceOwnerOnMain()
                        if (toreDownDepartingPush) {
                            pushReconcileNeeded.set(true)
                            reconcilePushIfPermitted(lastNotificationsPermitted)
                        }
                    }
                }
                if (cancellingSignIn) pendingSignInCompletion = completion else completion()
            }
        }
    }

    /**
     * Ensures `SessionController.generation` never stays diverged from `KoderaSignInService`'s
     * live accepted owner after a superseded or failed transition settles on the main thread.
     */
    private fun reconcileControllerWithServiceOwnerOnMain() {
        if (closed || fullSignOutRunning || phase !is SessionPhase.SignedIn || pendingSpaceTransitionCallbacks > 0) return
        val liveServiceOwner = service?.captureAcceptedOwner()
        if (liveServiceOwner != null && !liveServiceOwner.isRetired) {
            if (liveServiceOwner !== generation) {
                val liveCanonical = canonicalIssuerOf(liveServiceOwner.session.issuer)
                val matchingSpace = liveCanonical?.let { canon ->
                    knownSpaces.firstOrNull { it.canonicalIssuerOrNull(issuerLoopback) == canon }
                }
                preferredOrganisationId = matchingSpace?.organisationId
                preferredOrganisationSlug = matchingSpace?.slug
                preferredOrganisationExplicit = false
                teardownActiveSpaceBeforeEnter()
                enter(liveServiceOwner, refreshFirst = false)
            }
        } else if (generation != null && generation?.isRetired == true) {
            leaveEndedSession(allowSiblingSwitch = false)
        }
    }

    private fun teardownActiveSpaceBeforeEnter(
        disconnectVoice: Boolean = true,
        useVoiceBarrier: Boolean = false,
        deleteCorePush: Boolean = true,
    ) {
        teardownActivePushForBoundary(deleteCoreSubscription = deleteCorePush)
        leaveProximitySession()
        proximityPermissionsPrompted = false
        voluntaryProximityController?.updateStatusNote("")
        navigationFenceId = java.util.UUID.randomUUID().toString()
        // Explicitly clear all issuer/space-bound state and rotate fences BEFORE entering next owner.
        activeMatrixSession = null
        activeConversationMatrixSession?.second?.set(null)
        activeConversationMatrixSession = null
        activeMemberProfile = null
        activeMemberOrganisation = null
        activeVaultOrganisationId = null
        stopWorkspaceMessages()
        rotateSessionFence()
        clearReportSenderCache()
        closeChannel()
        resetParityControllers(clearPendingInvite = true)
        clearBlockedMembers()
        if (disconnectVoice) {
            if (useVoiceBarrier) {
                disconnectVoiceCallWithBarrier { }
            } else {
                disconnectVoiceCallForSessionBoundary()
            }
        }
        stopAllDocsControllers()
        confidentialBoundaryTracker.clear()
        observedChannelAlgorithms.clear()
    }

    private fun markIssuerNeedsReauth(target: KnownSpace, canonicalIssuer: String) {
        updateKnownSpacesForIssuerReauth(canonicalIssuer, needsReauth = true)
        pendingSpaceReauth = target.copy(needsReauth = true)
    }

    private fun updateKnownSpacesForIssuerReauth(
        canonicalIssuer: String,
        needsReauth: Boolean,
        expectedEpoch: Long = directoryEpoch.get(),
    ) {
        val updated = orderKnownSpaces(
            knownSpaces.map { space ->
                if (space.canonicalIssuerOrNull(issuerLoopback) == canonicalIssuer) {
                    space.copy(needsReauth = needsReauth)
                } else space
            }
        )
        knownSpaces = updated
        persistKnownSpacesAsync(updated, activeSpaceIssuer, activeMemberOrganisation?.id ?: preferredOrganisationId, expectedEpoch)
    }

    private fun snapshotActiveSpaceUnreadLocked() {
        val currentKey = activeSpaceKey ?: return
        val unread = directMessagesController?.directs?.sumOf { it.unread }?.coerceAtLeast(0) ?: return
        val updated = knownSpaces.map { space ->
            if (runCatching { space.spaceKey }.getOrNull() == currentKey) {
                space.copy(lastKnownUnreadCount = unread)
            } else space
        }
        if (updated != knownSpaces) {
            knownSpaces = orderKnownSpaces(updated)
        }
    }

    private fun mergeAuthoritativeSpacesFromMe(
        issuer: String,
        realm: String,
        organisations: List<MemberOrganisation>,
        activeOrgId: String?,
    ) {
        val canonical = canonicalIssuerOf(issuer) ?: return
        if (activeOrgId != null) {
            signedOutSpaceKeys.remove("$canonical|$activeOrgId")
        }
        val previousByKey = knownSpaces.mapNotNull { s ->
            runCatching { s.spaceKey to s }.getOrNull()
        }.toMap()
        val otherIssuerSpaces = knownSpaces.filter { it.canonicalIssuerOrNull(issuerLoopback) != canonical }
        val authoritativeForIssuer = organisations
            .filter { it.realm == realm || it.id == activeOrgId }
            .filter { org ->
                val key = "$canonical|${org.id}"
                org.id == activeOrgId || key !in signedOutSpaceKeys
            }
            .map { org ->
                val isCommunity = org.slug.equals("community", ignoreCase = true)
                val key = "$canonical|${org.id}"
                val priorUnread = previousByKey[key]?.lastKnownUnreadCount ?: 0
                KnownSpace(
                    organisationId = org.id,
                    slug = org.slug,
                    name = org.name,
                    issuer = canonical,
                    realm = org.realm ?: realm,
                    isDefaultCommunity = isCommunity,
                    lastKnownUnreadCount = if (org.id == activeOrgId) 0 else priorUnread,
                    needsReauth = false,
                )
            }
        val merged = orderKnownSpaces(otherIssuerSpaces + authoritativeForIssuer)
        knownSpaces = merged
        persistKnownSpacesAsync(merged, canonical, activeOrgId)
    }

    private fun persistActiveSpacePointer(
        issuer: String?,
        organisationId: String?,
        expectedEpoch: Long = directoryEpoch.get(),
    ) {
        val canonical = issuer?.let(::canonicalIssuerOf)
        persistKnownSpacesAsync(knownSpaces, canonical, organisationId, expectedEpoch)
    }

    private fun persistKnownSpacesAsync(
        spaces: List<KnownSpace>,
        activeIssuer: String?,
        activeOrgId: String?,
        expectedEpoch: Long = directoryEpoch.get(),
    ) {
        val store = oidcStore ?: return
        if (directoryHydrationBlocked || directoryEpoch.get() != expectedEpoch) return
        val revision = directoryWriteRevision.incrementAndGet()
        val issuers = LinkedHashSet<String>()
        activeIssuer?.let { issuers += it }
        spaces.mapNotNullTo(issuers) { it.canonicalIssuerOrNull(issuerLoopback) }
        val snapshot = KnownSpaceDirectory(
            activeIssuer = activeIssuer,
            activeOrganisationId = activeOrgId,
            spaces = orderKnownSpaces(spaces),
            signedOutSpaceKeys = signedOutSpaceKeys.toSet(),
            knownIssuers = issuers,
        )
        runCatching {
            directoryWriteQueue.execute {
                val persisted = synchronized(directoryBarrierLock) {
                    if (closed || directoryEpoch.get() != expectedEpoch || directoryWriteRevision.get() != revision) {
                        return@synchronized null
                    }
                    try {
                        store.saveKnownSpaces(snapshot)
                        true
                    } catch (_: TokenStoreException) {
                        false
                    }
                } ?: return@execute
                runCatching {
                    main.execute {
                        if (!closed && directoryEpoch.get() == expectedEpoch) {
                            directoryPersistenceError = !persisted
                        }
                    }
                }
            }
        }
    }

    private fun recordRetiredSpaceSaveKey(canonicalIssuer: String, organisationId: String) {
        val key = "$canonicalIssuer|$organisationId"
        if (key !in retiredSpaceSaveKeys) {
            retiredSpaceSaveKeys = (retiredSpaceSaveKeys + key).takeLast(64)
        }
    }

    init {
        // A session that ends anywhere (a refused refresh, Core refusing a fresh token, sign-out)
        // returns the interface to sign-in. A2 adds its own listener to purge what it derived.
        service?.addSessionEndedListener { event ->
            // The event already owns its receipt; listeners must never query/reenter the service here.
            val endedOwner = event.owner
            // Purge bodies at the service's retirement event, before queued UI publication.
            if (endedOwner != null && generation === endedOwner) {
                failedSendStore.end()
                activeConfidentialConversation?.wipeAndClose()
                confidentialBoundaryTracker.clear()
                observedChannelAlgorithms.clear()
            }
            main.execute { if (!closed && endedOwner != null && generation === endedOwner) onSessionEnded(event) }
        }
        voluntaryProximityController?.onAuthenticatedRebootstrapRequired = { deadline ->
            proximityRebootstrapPending = true
            main.execute { rebootstrapProximityUntil(deadline) }
        }
        voluntaryProximityController?.onConsentExpired = {
            main.execute {
                if (!closed && proximityRun != null && voluntaryProximityController.isSessionActive != true) {
                    leaveProximitySession()
                }
            }
        }
    }

    /**
     * The "session ended" signal for features that keep data derived from the session (A2's Matrix
     * stores): told once per ended session, with which one and why, at the wipe, on the thread that
     * ended it and under the service's lock (see [SignInService.addSessionEndedListener]).
     */
    fun addSessionEndedListener(listener: (SessionEnded) -> Unit) { service?.addSessionEndedListener(listener) }

    private fun requireMain() = check(onMainThread())

    internal fun attachPresenter(presenter: AuthorizationPresenter) { backend?.attach(presenter) }
    internal fun detachPresenter(presenter: AuthorizationPresenter) { backend?.detach(presenter) }

    /**
     * The browser step's result. When no open browser step waits for it, the process was recreated
     * while the browser was open (or the sign-in was cancelled or timed out first): the request is
     * gone, so the member is told to start again rather than left with nothing. Not while a sign-in
     * is in flight, whose own outcome will speak, nor once signed in.
     */
    fun onAuthorizationResult(data: Intent?) {
        requireMain()
        val consumed = backend?.onAuthorizationResult(data) ?: false
        if (!consumed && (phase == SessionPhase.Restoring || phase == SessionPhase.SignedOut)) {
            notice = R.string.signin_interrupted
        }
    }

    /** The member's Cancel while signing in: ends the sign-in at whatever step it is, as "cancelled". */
    fun cancelSignIn() {
        requireMain()
        val ticket = signInTicket ?: return
        val owner = service ?: return
        if (closed || cancellingSignIn || phase != SessionPhase.SigningIn) return
        cancellingSignIn = true
        workers.execute {
            val cancelled = owner.cancelSignIn(ticket)
            main.execute {
                if (closed || signInTicket !== ticket) return@execute
                cancellingSignIn = false
                if (cancelled) {
                    signInTicket = null
                    preferredOrganisationId = null
                    preferredOrganisationSlug = null
                    phase = SessionPhase.SignedOut
                    notice = R.string.signin_cancelled
                }
                val completion = pendingSignInCompletion
                pendingSignInCompletion = null
                completion?.invoke()
                if (signInReturned && runningSignIn === ticket) runningSignIn = null
            }
        }
    }

    /** Entry lookup and search start before the service owns a ticket. */
    fun clearEntryNotice() { requireMain(); if (!closed && notice != R.string.session_not_wiped) notice = null }

    fun communityAccessCancelled() {
        requireMain()
        if (!closed && phase == SessionPhase.SignedOut && runningSignIn == null && notice != R.string.session_not_wiped) {
            notice = R.string.signin_cancelled
        }
    }

    /**
     * An Activity was created. A fresh one ([fresh], not restored from saved state) that carries no
     * browser answer can never receive the result of a browser step an earlier instance opened, so
     * that sign-in is cancelled rather than left waiting.
     */
    internal fun onActivityCreated(fresh: Boolean, carriesResult: Boolean) {
        requireMain()
        if (fresh && !carriesResult && backend?.cancelAuthorization() == true) stranded = true
    }

    /**
     * Launch: the sealed session is read back without the network, so a cold start offline enters
     * the signed-in screen at once. The one silent forced refresh runs behind it; if the provider
     * refuses it, the session has been purged and the ended signal returns the interface to sign-in.
     */
    fun start(fence: SessionFence = SessionFence()) {
        requireMain()
        if (closed || started || fullSignOutRunning || signOutRetryRunning || fence.isInvalidated) return
        started = true
        if (phase == SessionPhase.SignedOut && notice == R.string.session_not_wiped) {
            phase = SessionPhase.Restoring
        }
        val owner = service ?: run {
            workers.execute {
                val marker = effectiveMarkerState()
                if (marker == MarkerState.PRESENT) {
                    // Without the grant store's owner, disk-grant deletion cannot be confirmed.
                    synchronized(vaultStateLock) { grantRemovalPending = true }
                    wipeVaultBlocking(clearPushDeviceId = true)
                }
                val complete = replaySignOuts(null, fence = fence)
                main.execute {
                    if (closed) return@execute
                    if (marker != MarkerState.ABSENT) {
                        started = false
                        notice = R.string.session_not_wiped
                    }
                    publishSignOutFinishing(complete && marker == MarkerState.ABSENT)
                    phase = SessionPhase.SignedOut
                    finishBackgroundMaintenance()
                }
            }
            return
        }
        workers.execute {
            val recovery = when (effectiveMarkerState()) {
                MarkerState.UNAVAILABLE -> {
                    main.execute {
                        if (closed || phase != SessionPhase.Restoring) return@execute
                        started = false
                        publishSignOutFinishing(false)
                        phase = SessionPhase.SignedOut
                        notice = R.string.session_not_wiped
                        finishBackgroundMaintenance()
                    }
                    return@execute
                }
                MarkerState.PRESENT -> {
                    val recovered = recoverInterruptedSignOut(fence)
                    if (recovered != null && (!recovered.localComplete || !recovered.preserveActiveSession)) {
                        main.execute {
                            if (closed || phase != SessionPhase.Restoring) return@execute
                            if (!recovered.localComplete) started = false
                            publishSignOutFinishing(recovered.complete)
                            phase = SessionPhase.SignedOut
                            notice = if (recovered.localComplete) null else R.string.session_not_wiped
                            finishBackgroundMaintenance()
                        }
                        return@execute
                    }
                    recovered
                }
                MarkerState.ABSENT -> null
            }
            restoreSession(owner, recovery, fence)
        }
    }

    /** Continues startup or a successful retry on a worker while the main thread is restoring. */
    private fun restoreSession(owner: SignInService, recovery: SignOutRecovery?, fence: SessionFence = SessionFence()) {
        val session = try { owner.restoreAccepted() } catch (_: Exception) {
            main.execute {
                if (closed || phase != SessionPhase.Restoring) return@execute
                started = false
                if (service?.supportsMultiIssuer == true && oidcStore != null) {
                    directoryHydrationBlocked = true
                    directoryHydrated = false
                    directoryPersistenceError = true
                }
                phase = SessionPhase.SignedOut
                notice = R.string.session_not_wiped
                finishBackgroundMaintenance()
            }
            return
        }
        val directoryLoad = owner.oidcStore?.loadKnownSpacesChecked()
        val restoredDirectory = (directoryLoad as? KnownSpaceDirectoryLoad.Loaded)?.directory
        val directoryReadFailedTransiently = directoryLoad is KnownSpaceDirectoryLoad.TransientFailure
        val hydratedSpaces = restoredDirectory?.spaces?.map { space ->
            space.copy(needsReauth = !owner.hasStoredGrant(space.issuer))
        }.orEmpty()
        val hydratedTombstones = restoredDirectory?.signedOutSpaceKeys.orEmpty()
        val persistedPendingOidc: Set<String>
        val persistedPendingVault: Map<String, Set<String>>
        try {
            persistedPendingOidc = owner.oidcStore?.pendingRetireIssuers().orEmpty()
            persistedPendingVault = owner.oidcStore?.pendingVaultRetirements().orEmpty()
        } catch (_: TokenStoreException) {
            main.execute {
                if (closed || phase != SessionPhase.Restoring) return@execute
                started = false
                phase = SessionPhase.SignedOut
                notice = R.string.session_not_wiped
                publishSignOutFinishing(false)
                finishBackgroundMaintenance()
            }
            return
        }
        // If cold restore handed back an issuer whose dedicated sign-out crashed right between
        // writing `.vault-retire` and calling `signOutIssuer()`, do NOT enter it (which would
        // repopulate its vault via Matrix exchange): finish vault retirement & OIDC sign-out first!
        val restoredSessionCanon = session?.session?.issuer?.let(::canonicalIssuerOf)
        val effectiveSession = if (restoredSessionCanon != null && restoredSessionCanon in persistedPendingVault) {
            null
        } else {
            session
        }
        val complete = recovery?.complete ?: replaySignOuts(effectiveSession, grantDefinitelyAbsent = true, fence = fence)
        main.execute {
            if (closed || phase != SessionPhase.Restoring) return@execute
            if (persistedPendingOidc.isNotEmpty()) {
                pendingFailedIssuerOidcCleanups.addAll(persistedPendingOidc)
            }
            for ((failedIssuer, failedOrgs) in persistedPendingVault) {
                pendingFailedIssuerVaultCleanups.getOrPut(failedIssuer) { LinkedHashSet() }.addAll(failedOrgs)
            }
            if (hasPendingFailedIssuerCleanups()) {
                notice = R.string.session_not_wiped
                if (effectiveSession != null) workspaceSignOutNotice = R.string.session_not_wiped
            }
            if (directoryReadFailedTransiently) {
                // Never flatten tombstones or allow automatic /me selection to resurrect a retired
                // workspace while known-spaces.bin is transiently unreadable.
                directoryHydrationBlocked = true
                directoryHydrated = false
                directoryPersistenceError = true
            } else {
                directoryHydrationBlocked = false
                directoryHydrated = true
                directoryPersistenceError = false
                signedOutSpaceKeys.clear()
                signedOutSpaceKeys.addAll(hydratedTombstones)
                if (hydratedSpaces.isNotEmpty()) {
                    knownSpaces = orderKnownSpaces(hydratedSpaces)
                }
            }
            if (effectiveSession != null && restoredDirectory != null && preferredOrganisationId == null) {
                val restoredCanonical = canonicalIssuerOf(effectiveSession.session.issuer)
                val restoredOrgId = restoredDirectory.activeOrganisationId
                if (restoredCanonical != null && restoredDirectory.activeIssuer == restoredCanonical &&
                    restoredOrgId != null && "$restoredCanonical|$restoredOrgId" !in signedOutSpaceKeys
                ) {
                    preferredOrganisationId = restoredOrgId
                    preferredOrganisationExplicit = false
                }
            }
            publishSignOutFinishing(complete)
            if (effectiveSession == null) {
                phase = SessionPhase.SignedOut
                if (restoredSessionCanon != null && restoredSessionCanon in persistedPendingVault) {
                    retrySignOuts()
                }
                finishBackgroundMaintenance()
            } else if (!enter(effectiveSession, refreshFirst = true) && !closed && phase == SessionPhase.Restoring) leaveEndedSession()
        }
    }

    fun signIn(issuer: String, organisationId: String? = null, organisationSlug: String? = null, prompt: AuthPrompt? = null) {
        requireMain()
        val owner = service ?: return
        if (!canSignIn) return
        val ticket = SignInAttempt()
        signInTicket = ticket
        runningSignIn = ticket
        signInReturned = false
        pendingSignInCompletion = null
        preferredOrganisationId = organisationId
        preferredOrganisationSlug = organisationSlug
        preferredOrganisationExplicit = organisationId != null || organisationSlug != null
        phase = SessionPhase.SigningIn
        notice = null
        stranded = false
        workers.execute {
            val recovery = recoverInterruptedSignOut()
            if (recovery?.localComplete == false) {
                main.execute {
                    if (closed || runningSignIn !== ticket) return@execute
                    signInReturned = true
                    // Failed storage cleanup must remain visible even after cancellation.
                    val completion = {
                        signInTicket = null
                        runningSignIn = null
                        preferredOrganisationId = null
                        preferredOrganisationSlug = null
                        phase = SessionPhase.SignedOut
                        notice = R.string.session_not_wiped
                        publishSignOutFinishing(false)
                    }
                    if (cancellingSignIn) pendingSignInCompletion = completion else completion()
                }
                return@execute
            }
            val outcome = try { Result.success(owner.signInAccepted(issuer, prompt, ticket)) } catch (error: SignInException) { Result.failure(error) }
            main.execute {
                if (closed || runningSignIn !== ticket) return@execute
                signInReturned = true
                val completion: () -> Unit = completion@{
                    runningSignIn = null
                    if (signInTicket !== ticket) return@completion
                    signInTicket = null
                    outcome.onSuccess {
                        canonicalIssuerOf(it.session.issuer)?.let { canon ->
                            pendingFailedIssuerOidcCleanups.remove(canon)
                            pendingFailedIssuerVaultCleanups.remove(canon)
                            spaceTransitionQueue.execute {
                                runCatching { oidcStore?.clearPendingVaultRetirement(canon) }
                            }
                            if (!hasPendingFailedIssuerCleanups() && !hasPendingSignOutReplay) {
                                if (workspaceSignOutNotice == R.string.session_not_wiped) workspaceSignOutNotice = null
                            }
                            publishSignOutFinishing()
                        }
                        if (!enter(it, refreshFirst = false) && !closed && phase == SessionPhase.SigningIn) leaveEndedSession()
                    }.onFailure { error ->
                        val failure = (error as SignInException).failure
                        preferredOrganisationId = null
                        preferredOrganisationSlug = null
                        phase = SessionPhase.SignedOut
                        // The member did not cancel a sign-in no Activity could finish: it was interrupted.
                        notice = if (stranded && failure == SignInFailure.CANCELLED) R.string.signin_interrupted else noticeFor(failure)
                    }
                }
                if (cancellingSignIn) pendingSignInCompletion = completion else completion()
            }
        }
    }

    fun reloadMember() {
        requireMain()
        if (!closed && !loading && phase is SessionPhase.SignedIn) loadMember(refreshFirst = false)
    }

    /** Explicit retry supersedes either in-flight read; its late answer cannot publish. */
    fun retryMember() {
        requireMain()
        if (!closed && resumed && phase is SessionPhase.SignedIn) loadMember(refreshFirst = true)
    }

    /**
     * Explicit Check again from the no-organisation state. Foreground entry has its own single chain.
     * A current chain suppresses repeated taps, and no answer calls this, so it never loops.
     */
    fun checkMemberAgain() {
        requireMain()
        if (!closed && !loading && member == MemberState.NoOrganisationYet) loadMember(refreshFirst = false)
    }

    /** One fresh /me→channels chain per actual resumed entry, never a duplicate notification. */
    fun onForeground() {
        requireMain()
        if (closed || resumed) return
        resumed = true
        _isForeground.value = true
        foregroundConversationTracker.setForeground(true)
        retrySignOuts()
        activeConversation?.onForegroundChanged(true)
        voluntaryProximityController?.onForegroundChanged(true)
        proximityV2Controller.onForeground()
        invalidateRead()
        if (phase is SessionPhase.SignedIn) loadMember(refreshFirst = false)
    }

    /** Obsolete physical calls may finish; their publication binding is already invalid. */
    fun onBackground() {
        requireMain()
        if (closed || (!resumed && proximityPermissionPause == null)) return
        proximityPermissionPause = null
        resumed = false
        _isForeground.value = false
        foregroundConversationTracker.setForeground(false)
        activeConversation?.onForegroundChanged(false)
        voluntaryProximityController?.onForegroundChanged(false)
        proximityV2Controller.onBackground()
        inviteCoordinator.dismissSheet(null)
        invalidateRead()
    }

    /** Retry revalidates membership first; no queued taps or automatic refusal loop. */
    fun retryWorkspace() {
        requireMain()
        if (!closed && resumed && !loading && phase is SessionPhase.SignedIn) loadMember(refreshFirst = false)
    }

    private fun invalidateRead(retainPresentation: Boolean = true) {
        val presentation = if (retainPresentation) shellPresentation(member, workspace) else null
        stopProximityRun()
        proximityPermissionPause = null
        proximityScope = null
        proximityTicket = Any()
        proximityRebootstrapPending = false
        proximityPreparing = false
        proximityMessage = null
        activeProximityConsent = null
        proximityConsentAnswered = false
        activateAfterProximityConsent = false
        voluntaryProximityController?.clearProvisioning()
        readTicket = Any()
        readAttemptId++
        targetOrganisation = null
        loading = false
        workspace = presentation?.let(WorkspaceViewState::Rereading) ?: WorkspaceViewState.Hidden
    }

    fun signOutWorkspace(organisationId: String, issuer: String? = null) {
        requireMain()
        val owner = generation ?: return
        val multiIssuer = service?.supportsMultiIssuer == true
        val activeCanonical = canonicalIssuerOf(owner.session.issuer) ?: return
        val requestedCanonical = if (issuer != null) {
            canonicalIssuerOf(issuer) ?: return
        } else {
            activeCanonical
        }
        val targetSpaceKey = "$requestedCanonical|$organisationId"
        val knownTarget = knownSpaces.firstOrNull {
            runCatching { it.spaceKey }.getOrNull() == targetSpaceKey
        } ?: if (issuer == null) knownSpaces.firstOrNull { it.organisationId == organisationId } else null
        val activeOrg = if (requestedCanonical == activeCanonical) {
            pendingWorkspaceSignOuts[targetSpaceKey]?.organisation
                ?: activeMemberProfile?.organisations?.firstOrNull { it.id == organisationId }
        } else null
        if (multiIssuer && (activeOrg == null || requestedCanonical != activeCanonical) && knownTarget != null) {
            signOutInactiveKnownSpace(knownTarget)
            return
        }
        val org = activeOrg ?: return
        val issuerCanonical = activeCanonical
        val otherSpacesOnSameIssuer = (
            activeMemberProfile?.organisations.orEmpty()
                .filter { it.id != org.id && it.realm == owner.session.realm && "$issuerCanonical|${it.id}" !in signedOutSpaceKeys }
                .map { it.id } +
                knownSpaces.filter { it.organisationId != org.id && it.canonicalIssuerOrNull(issuerLoopback) == issuerCanonical }
                    .map { it.organisationId }
            ).toSet()
        val retireDedicatedIssuer = multiIssuer && otherSpacesOnSameIssuer.isEmpty()
        val capturedPushTeardown = if (activeMemberOrganisation?.id == org.id) {
            if (retireDedicatedIssuer) {
                // Dedicated issuer: capture on main and execute Core DELETE strictly on spaceTransitionQueue
                // BEFORE service.signOutIssuer(...) retires the active owner.
                capturePushTeardownOnMain(
                    issuer = owner.session.issuer,
                    clearTransportRegistration = false,
                    wipeLocalUiState = false,
                )
            } else {
                teardownActivePushForBoundary(deleteCoreSubscription = false)
                null
            }
        } else null

        val subject = owner.cachedAuthenticatedSubject() ?: owner.authenticatedSubject()
        val vault = rustSessionVault
        val intents = signOutIntents
        val domain = deployment.coreApiOrigin?.let { MatrixRoomClient.deriveMatrixDomain(it, DevelopmentBuild.loopback) }
        if (intents == null || vault == null || subject == null || domain == null) {
            if (retireDedicatedIssuer) {
                retireDedicatedSpaceWithoutIntents(owner, org.id, issuerCanonical, capturedPushTeardown)
            } else if (multiIssuer) {
                retireSharedSpaceWithoutIntents(owner, org, issuerCanonical, subject, domain)
            }
            return
        }
        if (!runningWorkspaceSignOuts.add(targetSpaceKey)) return
        pendingWorkspaceSignOuts[targetSpaceKey] = PendingWorkspaceSignOut(org, issuerCanonical)
        workspaceSignOutNotice = null
        publishSignOutFinishing()
        val organisations = activeMemberProfile?.organisations.orEmpty()
        val spacesSnapshot = knownSpaces.toList()
        val originEpoch = directoryEpoch.get()
        val signOutGen = globalSignOutGeneration.get()
        val release = intents.reserveIssuer(owner.session.issuer)
        pendingSpaceTransitionCallbacks++
        try { spaceTransitionQueue.execute {
            if (closed || globalSignOutGeneration.get() != signOutGen || fullSignOutRunning) {
                release()
                main.execute {
                    pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
                    runningWorkspaceSignOuts.remove(targetSpaceKey)
                }
                return@execute
            }
            var shared = false
            val sealedPair = try { runCatching {
                fun slugFor(target: MemberOrganisation): String = matrixSessionExchange.client?.store?.let { store ->
                    rememberedTenant(owner, exchangeTenantKey(owner.session.issuer, subject, target.id), target.id, store) {
                        exchangeScopeFor(owner)
                    }
                } ?: target.slug
                val slug = slugFor(org)
                shared = organisations.any { it.id != org.id && slugFor(it) == slug }
                if (shared) return@runCatching (true to false)
                val server = "$slug.$domain"
                val account = exchangeAccount(owner, subject, org.id, server)
                val binding = SessionVaultBinding(owner.session.issuer, VaultAccount(server, "@$subject:$server"), org.id, loadOrCreateVaultDeviceId())
                account.markEndedNow()
                main.execute { if (generation === owner && activeMemberOrganisation?.id == org.id) {
                    activeConfidentialConversation?.onAccessEnded()
                    closeChannel()
                    resetParityControllers(clearPendingInvite = true)
                    if (!retireDedicatedIssuer) ensureProductionInviteController()
                    disconnectVoiceCallWithBarrier { }
                    stopWorkspaceMessages()
                    workspaceMessages = WorkspaceMessagesState.Failed(MatrixClientError.ACCESS_ENDED)
                } }
                var vaultWipeFailed = false
                var removed = false
                account.endAccess {
                    for (admission in intents.admissions(owner.session.issuer).filter { it.subject == subject && it.serverName == server }) {
                        intents.seal(admission)
                        intents.forgetAdmission(admission)
                    }
                    val seal = { installation: String, record: MatrixSessionRecord ->
                        val endpoint = advertisedSignOut["${owner.session.issuer}\n$server"]
                            ?.takeIf { matrixSessionExchange.isEnabled && installation.isNotEmpty() && record.deviceId.startsWith("KDR") }
                            ?.takeIf { signOutOriginMatches(it, server, record.homeserverOrigin) }
                        intents.seal(SignOutIntent(owner.session.issuer, subject, record.homeserverOrigin, server,
                            endpoint, installation.takeIf { endpoint != null }, record.accessToken))
                    }
                    vault.removeSessionIfActive(binding, seal) { !owner.isRetired && generation === owner }.also { removed = it }
                }
                if (retireDedicatedIssuer && removed) {
                    runCatching { vault.retireAndWipe(owner.session.issuer, listOf(org.id), synchronized(vaultStateLock) { storedVaultDeviceIdLocked() }) {} }
                        .onFailure { vaultWipeFailed = true }
                }
                removed to vaultWipeFailed
            }.getOrDefault(false to false) } finally { release() }
            val (sealed, dedicatedVaultWipeFailed) = sealedPair
            if (retireDedicatedIssuer && !shared && sealed) {
                // Only after removeSessionIfActive sealed the SignOutIntent: persist durable
                // .vault-retire BEFORE synchronous OIDC revocation if retireAndWipe failed.
                // Never write .retire here (only signOutIssuer / OidcSessionStore.wipe owns .retire).
                if (dedicatedVaultWipeFailed) {
                    runCatching { service?.oidcStore?.markPendingVaultRetirement(issuerCanonical, organisationId) }
                } else {
                    runCatching { service?.oidcStore?.clearPendingVaultRetirement(issuerCanonical) }
                }
            }
            val replayed = sealed && replaySignOuts(owner)
            val pushClean = if (retireDedicatedIssuer && sealed && !shared && capturedPushTeardown != null) {
                // Sequence Core DELETE BEFORE signOutIssuer retires the active owner so CoreRequester admits it.
                executePushTeardownOnWorker(
                    captured = capturedPushTeardown,
                    owner = owner,
                    deleteCore = true,
                    unregisterTransport = false,
                    wipeStateStore = false,
                )
            } else true
            val oidcRetired = if (retireDedicatedIssuer && sealed && !shared) {
                service?.signOutIssuer(owner.session.issuer) == true
            } else true
            main.execute {
                pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
                if (closed) return@execute
                runningWorkspaceSignOuts.remove(targetSpaceKey)
                if (sealed && (oidcRetired || (retireDedicatedIssuer && !shared))) {
                    pendingWorkspaceSignOuts.remove(targetSpaceKey)
                }
                if (shared) workspaceSignOutNotice = R.string.workspace_sign_out_shared
                if (dedicatedVaultWipeFailed && retireDedicatedIssuer && sealed && !shared) {
                    pendingFailedIssuerVaultCleanups.getOrPut(issuerCanonical) { LinkedHashSet() }.add(organisationId)
                }
                if (!oidcRetired || dedicatedVaultWipeFailed) {
                    if (!oidcRetired && retireDedicatedIssuer && sealed && !shared) {
                        pendingFailedIssuerOidcCleanups += issuerCanonical
                    }
                    notice = R.string.session_not_wiped
                    workspaceSignOutNotice = R.string.session_not_wiped
                }
                publishSignOutFinishing(replayComplete = replayed && pushClean && pushCleanupStore?.hasPendingOrUnresolved() != true)
                if (globalSignOutGeneration.get() != signOutGen) return@execute
                if (retireDedicatedIssuer && sealed && !shared) {
                    recordRetiredSpaceSaveKey(issuerCanonical, organisationId)
                    completeDedicatedSpaceSignOutWithVoiceBarrierOnMain(
                        retiredOwner = owner,
                        issuerCanonical = issuerCanonical,
                        originEpoch = originEpoch,
                        signOutGen = signOutGen,
                        preserveNotWipedNotice = !oidcRetired || dedicatedVaultWipeFailed,
                    )
                } else if (multiIssuer && sealed && !shared) {
                    val key = "$issuerCanonical|$organisationId"
                    signedOutSpaceKeys += key
                    recordRetiredSpaceSaveKey(issuerCanonical, organisationId)
                    val remaining = orderKnownSpaces(knownSpaces.filterNot {
                        runCatching { it.spaceKey }.getOrNull() == key
                    })
                    knownSpaces = remaining
                    val nextOnIssuer = remaining.firstOrNull { it.canonicalIssuerOrNull(issuerLoopback) == issuerCanonical }
                    if (activeMemberOrganisation?.id == organisationId && nextOnIssuer != null) {
                        disconnectVoiceCallWithBarrier { teardownOk ->
                            if (teardownOk && !closed && globalSignOutGeneration.get() == signOutGen && phase is SessionPhase.SignedIn) {
                                selectOrganisation(nextOnIssuer.organisationId, nextOnIssuer.slug)
                            }
                        }
                    } else {
                        persistKnownSpacesAsync(remaining, activeSpaceIssuer, activeMemberOrganisation?.id, originEpoch)
                    }
                } else {
                    reconcileControllerWithServiceOwnerOnMain()
                }
            }
        } } catch (error: Exception) {
            pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
            release()
            runningWorkspaceSignOuts.remove(targetSpaceKey)
            throw error
        }
    }

    private fun retireSharedSpaceWithoutIntents(
        owner: AcceptedOwner,
        org: MemberOrganisation,
        issuerCanonical: String,
        subject: String?,
        domain: String?,
    ) {
        val key = "$issuerCanonical|${org.id}"
        val originEpoch = directoryEpoch.get()
        val signOutGen = globalSignOutGeneration.get()
        signedOutSpaceKeys += key
        recordRetiredSpaceSaveKey(issuerCanonical, org.id)
        val remaining = orderKnownSpaces(knownSpaces.filterNot { runCatching { it.spaceKey }.getOrNull() == key })
        knownSpaces = remaining
        val nextOnIssuer = remaining.firstOrNull { it.canonicalIssuerOrNull(issuerLoopback) == issuerCanonical }
        pendingSpaceTransitionCallbacks++
        spaceTransitionQueue.execute {
            if (closed || globalSignOutGeneration.get() != signOutGen || fullSignOutRunning) {
                main.execute { pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0) }
                return@execute
            }
            var cleanupOk = true
            val vault = rustSessionVault
            if (vault != null && domain != null) {
                val server = "${org.slug}.$domain"
                val deviceId = synchronized(vaultStateLock) { storedVaultDeviceIdLocked() }
                if (subject != null && deviceId != null) {
                    val account = runCatching { VaultAccount(server, "@$subject:$server") }.getOrNull()
                    if (account != null) {
                        val binding = SessionVaultBinding(owner.session.issuer, account, org.id, deviceId)
                        runCatching { vault.removeSessionIfActive(binding) { true } }.onFailure { cleanupOk = false }
                    }
                } else {
                    runCatching { vault.removeSessionsForServer(owner.session.issuer, server, org.id, deviceId) }
                        .onFailure { cleanupOk = false }
                }
            }
            main.execute {
                pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
                if (closed || globalSignOutGeneration.get() != signOutGen) return@execute
                if (!cleanupOk) {
                    notice = R.string.session_not_wiped
                    publishSignOutFinishing(false)
                }
                if (activeMemberOrganisation?.id == org.id && nextOnIssuer != null) {
                    disconnectVoiceCallWithBarrier { teardownOk ->
                        if (teardownOk && !closed && globalSignOutGeneration.get() == signOutGen && phase is SessionPhase.SignedIn) {
                            selectOrganisation(nextOnIssuer.organisationId, nextOnIssuer.slug)
                        }
                    }
                } else {
                    persistKnownSpacesAsync(remaining, activeSpaceIssuer, activeMemberOrganisation?.id, originEpoch)
                }
            }
        }
    }

    private fun signOutInactiveKnownSpace(target: KnownSpace) {
        val ownerService = service ?: return
        val targetCanonical = target.canonicalIssuerOrNull(issuerLoopback) ?: return
        val targetKey = "$targetCanonical|${target.organisationId}"
        val originEpoch = directoryEpoch.get()
        val signOutGen = globalSignOutGeneration.get()
        // Check activeSpaceIssuer as occupied so removing an inactive space on the active issuer
        // can NEVER wipe the active issuer's OIDC grant.
        val issuerStillOccupied = activeSpaceIssuer == targetCanonical ||
            knownSpaces.any {
                runCatching { it.spaceKey }.getOrNull() != targetKey &&
                    it.canonicalIssuerOrNull(issuerLoopback) == targetCanonical
            }
        signedOutSpaceKeys += targetKey
        recordRetiredSpaceSaveKey(targetCanonical, target.organisationId)
        val remaining = orderKnownSpaces(knownSpaces.filterNot { runCatching { it.spaceKey }.getOrNull() == targetKey })
        knownSpaces = remaining
        persistKnownSpacesAsync(remaining, activeSpaceIssuer, activeMemberOrganisation?.id, originEpoch)
        if (pendingSpaceReauth?.let { runCatching { it.spaceKey }.getOrNull() == targetKey } == true) {
            pendingSpaceReauth = null
        }
        val domain = deployment.coreApiOrigin?.let { MatrixRoomClient.deriveMatrixDomain(it, DevelopmentBuild.loopback) }
        val intents = signOutIntents
        pendingSpaceTransitionCallbacks++
        try {
            spaceTransitionQueue.execute {
                if (closed || globalSignOutGeneration.get() != signOutGen || fullSignOutRunning) {
                    main.execute {
                        pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
                        reconcileControllerWithServiceOwnerOnMain()
                    }
                    return@execute
                }
                var vaultCleanupOk = true
                var oidcCleanupOk = true
                val vault = rustSessionVault
                if (vault != null) {
                    val deviceId = synchronized(vaultStateLock) { storedVaultDeviceIdLocked() }
                    if (!issuerStillOccupied) {
                        runCatching {
                            vault.retireAndWipe(target.issuer, listOf(target.organisationId), deviceId) {}
                        }.onFailure { vaultCleanupOk = false }
                    } else if (domain != null) {
                        // Always retire the target workspace's Matrix KDV2 slot using the TARGET issuer's
                        // own subject (never another issuer's subject) or direct server-scoped removal!
                        val targetSubject = ownerService.storedSubjectForIssuer(target.issuer)
                        val rememberedSlug = targetSubject?.let { sub ->
                            matrixSessionExchange.client?.store?.let { store ->
                                runCatching {
                                    store.readTenant(
                                        store.beginSession(target.issuer, sub),
                                        exchangeTenantKey(target.issuer, sub, target.organisationId),
                                    )
                                }.getOrNull()
                            }
                        } ?: target.slug
                        val server = "$rememberedSlug.$domain"
                        val sealSlot: ((String, VaultAccount, MatrixSessionRecord) -> Unit)? = intents?.let { store ->
                            { installation, account, record ->
                                val endpoint = advertisedSignOut["${target.issuer}\n${account.serverName}"]
                                    ?.takeIf { matrixSessionExchange.isEnabled && installation.isNotEmpty() && record.deviceId.startsWith("KDR") }
                                    ?.takeIf { signOutOriginMatches(it, account.serverName, record.homeserverOrigin) }
                                val sub = account.userId.removePrefix("@").removeSuffix(":${account.serverName}")
                                store.seal(SignOutIntent(target.issuer, sub, record.homeserverOrigin, account.serverName,
                                    endpoint, installation.takeIf { endpoint != null }, record.accessToken))
                            }
                        }
                        if (targetSubject != null && deviceId != null) {
                            val account = runCatching { VaultAccount(server, "@$targetSubject:$server") }.getOrNull()
                            if (account != null) {
                                val binding = SessionVaultBinding(target.issuer, account, target.organisationId, deviceId)
                                runCatching {
                                    vault.removeSessionIfActive(
                                        binding,
                                        sealSignOut = sealSlot?.let { s -> { inst, rec -> s(inst, account, rec) } },
                                    ) { true }
                                }.onFailure { vaultCleanupOk = false }
                            } else {
                                runCatching {
                                    vault.removeSessionsForServer(target.issuer, server, target.organisationId, deviceId, sealSlot)
                                }.onFailure { vaultCleanupOk = false }
                            }
                        } else {
                            runCatching {
                                vault.removeSessionsForServer(target.issuer, server, target.organisationId, deviceId, sealSlot)
                            }.onFailure { vaultCleanupOk = false }
                        }
                    }
                }
                if (!issuerStillOccupied) {
                    // Persist failed vault cleanup BEFORE synchronous remote OIDC revocation so
                    // process termination during revocation cannot lose the vault retry!
                    if (!vaultCleanupOk) {
                        runCatching { ownerService.oidcStore?.markPendingVaultRetirement(targetCanonical, target.organisationId) }
                    } else {
                        runCatching { ownerService.oidcStore?.clearPendingVaultRetirement(targetCanonical) }
                    }
                    if (!ownerService.signOutIssuer(target.issuer)) oidcCleanupOk = false
                }
                main.execute {
                    pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
                    if (!closed && (!vaultCleanupOk || !oidcCleanupOk)) {
                        if (!issuerStillOccupied && !oidcCleanupOk) {
                            pendingFailedIssuerOidcCleanups += targetCanonical
                        }
                        if (!issuerStillOccupied && !vaultCleanupOk) {
                            pendingFailedIssuerVaultCleanups.getOrPut(targetCanonical) { LinkedHashSet() }.add(target.organisationId)
                        }
                        notice = R.string.session_not_wiped
                        workspaceSignOutNotice = R.string.session_not_wiped
                        publishSignOutFinishing(replayComplete = if (issuerStillOccupied) false else null)
                    }
                    reconcileControllerWithServiceOwnerOnMain()
                }
            }
        } catch (error: Exception) {
            pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
            throw error
        }
    }

    private data class SiblingFallbackResult(
        val candidate: KnownSpace? = null,
        val switchedOwner: AcceptedOwner? = null,
        val failedIssuers: List<String> = emptyList(),
        val hadTransientFailure: Boolean = false,
    )

    private fun selectHealthySiblingFallback(
        ownerService: SignInService,
        candidates: List<KnownSpace>,
        excludedIssuerCanonical: String,
        shouldCommit: () -> Boolean,
    ): SiblingFallbackResult {
        val distinctCandidates = candidates
            .filter { candidate ->
                val candCanon = candidate.canonicalIssuerOrNull(issuerLoopback)
                candCanon != null && candCanon != excludedIssuerCanonical && !candidate.needsReauth
            }
            .distinctBy { it.canonicalIssuerOrNull(issuerLoopback) }
        val failedIssuers = ArrayList<String>()
        var hadTransientFailure = false
        for (candidate in distinctCandidates) {
            val candCanon = candidate.canonicalIssuerOrNull(issuerLoopback) ?: continue
            val outcome = if (shouldCommit()) {
                ownerService.switchIssuerResult(candidate.issuer, shouldCommit)
            } else IssuerSwitchOutcome.ReauthRequired
            when (outcome) {
                is IssuerSwitchOutcome.Switched -> {
                    return SiblingFallbackResult(
                        candidate = candidate,
                        switchedOwner = outcome.owner,
                        failedIssuers = failedIssuers,
                        hadTransientFailure = hadTransientFailure,
                    )
                }
                IssuerSwitchOutcome.TransientStorageFailure -> {
                    hadTransientFailure = true
                }
                IssuerSwitchOutcome.ReauthRequired -> {
                    failedIssuers += candCanon
                }
            }
        }
        return SiblingFallbackResult(
            failedIssuers = failedIssuers,
            hadTransientFailure = hadTransientFailure,
        )
    }

    private fun retireDedicatedSpaceWithoutIntents(
        owner: AcceptedOwner,
        organisationId: String,
        issuerCanonical: String,
        capturedPushTeardown: CapturedPushTeardown? = null,
    ) {
        val ownerService = service ?: return
        val pushTeardown = capturedPushTeardown ?: capturePushTeardownOnMain(
            issuer = owner.session.issuer,
            clearTransportRegistration = false,
            wipeLocalUiState = false,
        )
        teardownActiveSpaceBeforeEnter(useVoiceBarrier = true, deleteCorePush = false)
        val originEpoch = directoryEpoch.get()
        val signOutGen = globalSignOutGeneration.get()
        pendingSpaceTransitionCallbacks++
        spaceTransitionQueue.execute {
            if (closed || globalSignOutGeneration.get() != signOutGen || fullSignOutRunning) {
                main.execute {
                    pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
                    reconcileControllerWithServiceOwnerOnMain()
                }
                return@execute
            }
            // Sequence Core DELETE BEFORE signOutIssuer retires owner so CoreRequester admits it.
            val pushClean = executePushTeardownOnWorker(
                captured = pushTeardown,
                owner = owner,
                deleteCore = true,
                unregisterTransport = false,
                wipeStateStore = false,
            )
            var vaultOk = true
            var oidcOk = true
            runCatching {
                rustSessionVault?.retireAndWipe(owner.session.issuer, listOf(organisationId), synchronized(vaultStateLock) { storedVaultDeviceIdLocked() }) {}
            }.onFailure { vaultOk = false }
            // Persist failed vault cleanup BEFORE synchronous remote OIDC revocation so
            // process termination during revocation cannot lose the vault retry!
            if (!vaultOk) {
                runCatching { ownerService.oidcStore?.markPendingVaultRetirement(issuerCanonical, organisationId) }
            } else {
                runCatching { ownerService.oidcStore?.clearPendingVaultRetirement(issuerCanonical) }
            }
            if (!ownerService.signOutIssuer(owner.session.issuer)) oidcOk = false
            val ok = vaultOk && oidcOk
            main.execute {
                pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
                if (closed || globalSignOutGeneration.get() != signOutGen) return@execute
                if (!oidcOk) pendingFailedIssuerOidcCleanups += issuerCanonical
                if (!vaultOk) pendingFailedIssuerVaultCleanups.getOrPut(issuerCanonical) { LinkedHashSet() }.add(organisationId)
                if (!ok) {
                    notice = R.string.session_not_wiped
                    workspaceSignOutNotice = R.string.session_not_wiped
                    publishSignOutFinishing(replayComplete = pushClean)
                } else if (!pushClean) {
                    publishSignOutFinishing(replayComplete = false)
                }
                recordRetiredSpaceSaveKey(issuerCanonical, organisationId)
                completeDedicatedSpaceSignOutWithVoiceBarrierOnMain(
                    retiredOwner = owner,
                    issuerCanonical = issuerCanonical,
                    originEpoch = originEpoch,
                    signOutGen = signOutGen,
                    preserveNotWipedNotice = !ok,
                )
            }
        }
    }

    /**
     * Retires the signed-out dedicated issuer immediately from UI/controller state, then gates
     * selecting and activating any replacement sibling issuer on [disconnectVoiceCallWithBarrier]
     * completing cleanly (fail-closed on blocked timeout or throwing disconnect).
     */
    private fun completeDedicatedSpaceSignOutWithVoiceBarrierOnMain(
        retiredOwner: AcceptedOwner,
        issuerCanonical: String,
        originEpoch: Long,
        signOutGen: Long,
        preserveNotWipedNotice: Boolean = false,
    ) {
        // Composite-key isolation: retiring a dedicated issuer removes ONLY spaces on that exact
        // issuer, NEVER a sibling space on another issuer that happens to share an organisationId.
        val remaining = orderKnownSpaces(
            knownSpaces.filterNot {
                it.canonicalIssuerOrNull(issuerLoopback) == issuerCanonical
            }
        )
        knownSpaces = remaining
        if (generation !== retiredOwner && generation != null) {
            persistKnownSpacesAsync(knownSpaces, activeSpaceIssuer, activeMemberOrganisation?.id, originEpoch)
            reconcileControllerWithServiceOwnerOnMain()
            return
        }
        // Immediately retire the ended session from memory/UI before awaiting voice teardown.
        synchronized(vaultStateLock) {
            generation = null
            rotateSessionFence()
        }
        activeMemberProfile = null
        activeMemberOrganisation = null
        preferredOrganisationId = null
        preferredOrganisationSlug = null
        activeVaultOrganisationId = null
        teardownActiveSpaceBeforeEnter(disconnectVoice = false, deleteCorePush = false)
        invalidateRead(retainPresentation = false)
        endCore()
        val svc = service
        val siblingCandidates = remaining.filter { candidate ->
            val candCanon = candidate.canonicalIssuerOrNull(issuerLoopback)
            candCanon != null && candCanon != issuerCanonical && !candidate.needsReauth
        }
        if (siblingCandidates.isEmpty() || svc == null) {
            val finalPushTeardown = capturePushTeardownOnMain(
                issuer = retiredOwner.session.issuer,
                clearTransportRegistration = true,
                wipeLocalUiState = true,
            )
            pushQueue.execute {
                executePushTeardownOnWorker(
                    captured = finalPushTeardown,
                    owner = null,
                    deleteCore = false,
                    unregisterTransport = true,
                    wipeStateStore = true,
                )
            }
            disconnectVoiceCallWithBarrier { }
            persistKnownSpacesAsync(knownSpaces, null, null, originEpoch)
            authenticatedSessionEpoch++
            phase = SessionPhase.SignedOut
            member = MemberState.Loading
            notice = if (preserveNotWipedNotice || notice == R.string.session_not_wiped) R.string.session_not_wiped else null
            return
        }
        val seq = spaceTransitionSeq.incrementAndGet()
        phase = SessionPhase.Restoring
        member = MemberState.Loading
        pendingSpaceTransitionCallbacks++
        disconnectVoiceCallWithBarrier { teardownOk ->
            if (closed || globalSignOutGeneration.get() != signOutGen || spaceTransitionSeq.get() != seq || fullSignOutRunning) {
                pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
                return@disconnectVoiceCallWithBarrier
            }
            if (!teardownOk) {
                pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
                persistKnownSpacesAsync(knownSpaces, null, null, originEpoch)
                spaceReauthNotice = R.string.voice_call_error_unavailable
                if (phase == SessionPhase.Restoring) {
                    authenticatedSessionEpoch++
                    phase = SessionPhase.SignedOut
                    member = MemberState.Loading
                    notice = if (preserveNotWipedNotice || hasPendingFailedIssuerCleanups() || notice == R.string.session_not_wiped) {
                        R.string.session_not_wiped
                    } else {
                        R.string.voice_call_error_unavailable
                    }
                }
                return@disconnectVoiceCallWithBarrier
            }
            val spacesSnapshot = knownSpaces.toList()
            spaceTransitionQueue.execute {
                val fallback = selectHealthySiblingFallback(
                    ownerService = svc,
                    candidates = spacesSnapshot,
                    excludedIssuerCanonical = issuerCanonical,
                    shouldCommit = {
                        !closed && globalSignOutGeneration.get() == signOutGen &&
                            spaceTransitionSeq.get() == seq && !fullSignOutRunning
                    },
                )
                main.execute {
                    pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
                    if (closed || globalSignOutGeneration.get() != signOutGen) return@execute
                    if (spaceTransitionSeq.get() != seq) {
                        reconcileControllerWithServiceOwnerOnMain()
                        return@execute
                    }
                    finishDedicatedSpaceSignOutOnMain(
                        retiredOwner = retiredOwner,
                        issuerCanonical = issuerCanonical,
                        fallback = fallback,
                        originEpoch = originEpoch,
                        preserveNotWipedNotice = preserveNotWipedNotice,
                    )
                }
            }
        }
    }

    private fun finishDedicatedSpaceSignOutOnMain(
        retiredOwner: AcceptedOwner,
        issuerCanonical: String,
        fallback: SiblingFallbackResult,
        originEpoch: Long,
        preserveNotWipedNotice: Boolean = false,
    ) {
        // Composite-key isolation: retiring a dedicated issuer removes ONLY spaces on that exact
        // issuer, NEVER a sibling space on another issuer that happens to share an organisationId.
        val remaining = orderKnownSpaces(
            knownSpaces.filterNot {
                it.canonicalIssuerOrNull(issuerLoopback) == issuerCanonical
            }
        )
        knownSpaces = remaining
        for (failedIssuer in fallback.failedIssuers) {
            updateKnownSpacesForIssuerReauth(failedIssuer, needsReauth = true, expectedEpoch = originEpoch)
        }
        if (generation !== retiredOwner && generation != null) {
            persistKnownSpacesAsync(knownSpaces, activeSpaceIssuer, activeMemberOrganisation?.id, originEpoch)
            reconcileControllerWithServiceOwnerOnMain()
            return
        }
        val fallbackCandidate = fallback.candidate
        val switchedOwner = fallback.switchedOwner
        if (fallbackCandidate != null && switchedOwner != null && !switchedOwner.isRetired &&
            knownSpaces.any { runCatching { it.spaceKey == fallbackCandidate.spaceKey }.getOrDefault(false) }
        ) {
            val nextCanon = fallbackCandidate.canonicalIssuerOrNull(issuerLoopback)
            preferredOrganisationId = fallbackCandidate.organisationId
            preferredOrganisationSlug = fallbackCandidate.slug
            preferredOrganisationExplicit = false
            teardownActiveSpaceBeforeEnter(deleteCorePush = false)
            persistKnownSpacesAsync(knownSpaces, nextCanon, fallbackCandidate.organisationId, originEpoch)
            if (enter(switchedOwner, refreshFirst = false)) {
                if (preserveNotWipedNotice || hasPendingFailedIssuerCleanups()) {
                    notice = R.string.session_not_wiped
                    workspaceSignOutNotice = R.string.session_not_wiped
                    publishSignOutFinishing()
                }
                return
            }
        }
        // No remaining healthy stored space: transition cleanly to the signed-out shell.
        val finalFallbackPushTeardown = capturePushTeardownOnMain(
            issuer = retiredOwner.session.issuer,
            clearTransportRegistration = true,
            wipeLocalUiState = true,
        )
        pushQueue.execute {
            executePushTeardownOnWorker(
                captured = finalFallbackPushTeardown,
                owner = null,
                deleteCore = false,
                unregisterTransport = true,
                wipeStateStore = true,
            )
        }
        persistKnownSpacesAsync(knownSpaces, null, null, originEpoch)
        synchronized(vaultStateLock) {
            generation = null
            rotateSessionFence()
        }
        activeMemberProfile = null
        activeMemberOrganisation = null
        preferredOrganisationId = null
        preferredOrganisationSlug = null
        activeVaultOrganisationId = null
        teardownActiveSpaceBeforeEnter(deleteCorePush = false)
        invalidateRead(retainPresentation = false)
        endCore()
        authenticatedSessionEpoch++
        phase = SessionPhase.SignedOut
        member = MemberState.Loading
        notice = when {
            preserveNotWipedNotice || notice == R.string.session_not_wiped -> R.string.session_not_wiped
            fallback.hadTransientFailure -> R.string.signin_storage
            else -> null
        }
    }

    private fun signOutOriginMatches(endpoint: String, server: String, origin: String): Boolean =
        MatrixSessionExchangeEndpoint.validate(endpoint.removeSuffix("/sign-out"), server)?.homeserverOrigin == origin

    /** Main-thread admission; the worker's answer can retire only the owner that submitted it. */
    fun requestAccountDeletion(
        reason: String?,
        idempotencyKey: String,
        completion: (SafetyOutcome<AccountDeletionReceipt>) -> Unit,
    ) {
        requireMain()
        val owner = generation
        val existing = deletionAttempts[idempotencyKey]
        if (existing != null && (existing.state.outcome == null || existing.owner === owner) && existing.attach(completion)) return
        if (closed || phase !is SessionPhase.SignedIn || owner == null) { completion(SafetyOutcome.SignedOut); return }
        val attempt = SafetyAttempt<AccountDeletionReceipt>(owner).also { it.attach(completion) }
        deletionAttempts[idempotencyKey] = attempt
        if (requestingAccountDeletionOnWorker) { attempt.finish(SafetyOutcome.Refused(SafetyFailure.Unavailable)); return }
        val requester = core?.requester ?: run { attempt.finish(SafetyOutcome.Refused(SafetyFailure.Unavailable)); return }
        updateRequestingAccountDeletion(true)
        try {
            workers.execute {
                val outcome = runCatching { requestDeletion(CoreSafetyClient(requester), reason, idempotencyKey) }
                    .getOrElse { SafetyOutcome.Refused(SafetyFailure.ProtocolViolation) }
                try {
                    main.execute {
                        val delivered = try {
                            if (closed || generation !== owner || phase !is SessionPhase.SignedIn) {
                                SafetyOutcome.SignedOut
                            } else if (outcome is SafetyOutcome.Accepted) {
                                if (outcome.receipt.status == AccountDeletionStatus.Failed) {
                                    SafetyOutcome.Refused(SafetyFailure.Rejected)
                                } else {
                                    // No workspace authorisation is awaited. Sign-out invalidates its fences.
                                    runCatching { signOut() }
                                    if (phase is SessionPhase.SignedIn && (generation === owner || generation == null)) {
                                        // A marker/storage refusal must never leave a deleted account usable.
                                        val svc = service
                                        val fallbackPushTeardown = capturePushTeardownOnMain(
                                            issuer = owner.session.issuer,
                                            clearTransportRegistration = true,
                                            wipeLocalUiState = true,
                                        )
                                        val fallbackLegacyOwners = LinkedHashMap<String, MutableSet<String>>()
                                        for (space in knownSpaces) {
                                            fallbackLegacyOwners.getOrPut(space.organisationId) { LinkedHashSet() }.add(space.issuer)
                                        }
                                        for (org in activeMemberProfile?.organisations.orEmpty()) {
                                            fallbackLegacyOwners.getOrPut(org.id) { LinkedHashSet() }.add(owner.session.issuer)
                                        }
                                        listOfNotNull(activeMemberOrganisation?.id, preferredOrganisationId, activeVaultOrganisationId).forEach { orgId ->
                                            fallbackLegacyOwners.getOrPut(orgId) { LinkedHashSet() }.add(owner.session.issuer)
                                        }
                                        globalSignOutGeneration.incrementAndGet()
                                        spaceTransitionSeq.incrementAndGet()
                                        authenticatedSessionEpoch++
                                        svc?.beginGlobalSignOut(owner)
                                        directoryEpoch.incrementAndGet()
                                        directoryHydrated = false
                                        if (svc?.supportsMultiIssuer == true) {
                                            synchronized(vaultStateLock) {
                                                grantRemovalPending = true
                                                globalWipeFailed = true
                                                markVaultUnwipedLocked(fallbackLegacyOwners.keys.toList(), null, fallbackLegacyOwners)
                                            }
                                            knownSpaces = emptyList()
                                            signedOutSpaceKeys.clear()
                                        }
                                        try { leaveEndedSession(allowSiblingSwitch = false) }
                                        catch (_: java.util.concurrent.RejectedExecutionException) { /* Local fencing precedes cleanup. */ }
                                        try {
                                            workers.execute {
                                                runCatching { svc?.cancelRunningAuthorization() }
                                                synchronized(directoryBarrierLock) { /* Drain any in-flight pre-signout directory write off-main. */ }
                                                // Enqueue durable cleanup & attempt Core DELETE BEFORE retiring owner or wiping deviceId!
                                                runCatching {
                                                    executePushTeardownOnWorker(
                                                        captured = fallbackPushTeardown,
                                                        owner = owner,
                                                        deleteCore = true,
                                                        unregisterTransport = true,
                                                        wipeStateStore = true,
                                                    )
                                                }
                                                if (svc?.supportsMultiIssuer == true) {
                                                    runCatching { wipeVaultBlocking(clearPushDeviceId = true) }
                                                    runCatching { svc.signOutAllStrict() }
                                                } else {
                                                    runCatching { owner.signOut() }
                                                }
                                            }
                                        } catch (_: java.util.concurrent.RejectedExecutionException) { /* Already fenced locally. */ }
                                    }
                                    outcome
                                }
                            } else outcome
                        } finally {
                            // Re-entrant callbacks and Compose reads must see both flags cleared.
                            updateRequestingAccountDeletion(false)
                        }
                        attempt.finish(delivered)
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    // The main executor is shutting down; never strand worker-side admission/SSO.
                    requestingAccountDeletionOnWorker = false
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            updateRequestingAccountDeletion(false)
            attempt.finish(SafetyOutcome.Refused(SafetyFailure.Unavailable))
        }
    }

    private fun clearReportSenderCache() {
        requireMain()
        val previous = reportSenderCache
        if (previous != null) {
            previous.invalidated = true
            previous.resolved.clear()
            previous.settled.clear()
            previous.inFlight.clear()
            previous.retryableFailed.clear()
            reportSenderCache = null
            reportSendersRevision++
        }
    }

    private fun isReportResolutionActive(
        owner: AcceptedOwner,
        requester: CoreRequester,
        conversation: ChannelConversationController,
        organisationId: String,
    ): Boolean = !closed && phase is SessionPhase.SignedIn && !requestingAccountDeletion &&
        !owner.isRetired && generation === owner && core?.requester === requester && !requester.isClosed &&
        activeConversation === conversation && !conversation.isCleared && !conversation.fence.isInvalidated &&
        conversation.messagesNotice != MatrixClientError.ACCESS_ENDED &&
        (workspaceMessages as? WorkspaceMessagesState.Failed)?.reason != MatrixClientError.ACCESS_ENDED &&
        (workspace as? WorkspaceViewState.Loaded)?.snapshot?.organisationId == organisationId &&
        activeMemberOrganisation?.id == organisationId

    private fun verifiedOwnUserId(conversation: ChannelConversationController): String? {
        if (activeConversation !== conversation) return null
        if (conversationTransportFactory != null) {
            if (!conversation.isBootstrapped) return null
            return conversation.ownUserId.takeIf { CoreSafetyClient.isValidMatrixUserId(it) }
        }
        val bound = activeConversationMatrixSession?.takeIf { it.first === conversation } ?: return null
        return bound.second.get()?.userId?.takeIf { CoreSafetyClient.isValidMatrixUserId(it) }
    }

    private fun activeReportSenderCache(
        owner: AcceptedOwner,
        requester: CoreRequester,
        organisationId: String,
        channelId: String,
        conversation: ChannelConversationController,
    ): ReportSenderCache {
        val existing = reportSenderCache
        if (existing != null && !existing.invalidated &&
            existing.owner === owner && existing.requester === requester &&
            existing.organisationId == organisationId && existing.channelId == channelId &&
            existing.conversation === conversation
        ) {
            return existing
        }
        clearReportSenderCache()
        return ReportSenderCache(owner, requester, organisationId, channelId, conversation).also {
            reportSenderCache = it
        }
    }

    private fun lookupReportMembershipId(
        owner: AcceptedOwner,
        requester: CoreRequester,
        scope: ChannelConversationScope,
        conversation: ChannelConversationController,
        sender: String,
    ): String? {
        reportMembershipId?.let { return it.invoke(scope.organisationId, sender) }
        val cache = reportSenderCache ?: return null
        if (cache.invalidated || cache.owner !== owner || cache.requester !== requester ||
            cache.organisationId != scope.organisationId || cache.channelId != scope.channelId ||
            cache.conversation !== conversation
        ) return null
        return cache.resolved[sender]
    }

    private fun resolveReportSendersForActiveConversation(messages: List<MatrixTimelineMessage>) {
        resolveReportSenders(messages, retryTransientFailures = false)
    }

    internal fun prepareReportActions(message: MatrixTimelineMessage) {
        resolveReportSenders(listOf(message), retryTransientFailures = true)
    }

    private fun resolveReportSenders(
        candidates: Iterable<MatrixTimelineMessage>,
        retryTransientFailures: Boolean,
    ) {
        requireMain()
        if (reportMembershipId != null) return
        val conversation = activeConversation ?: return
        val requester = core?.requester ?: return
        val owner = generation ?: return
        val scope = conversation.scope
        if (!TrustPolicy.canonicalNonNilUUID(scope.organisationId) || !TrustPolicy.canonicalNonNilUUID(scope.channelId)) return
        if (!isReportResolutionActive(owner, requester, conversation, scope.organisationId)) return
        val ownUserId = verifiedOwnUserId(conversation) ?: return
        val boundSessionRef = if (conversationTransportFactory == null) {
            activeConversationMatrixSession?.takeIf { it.first === conversation }?.second ?: return
        } else null
        val cache = activeReportSenderCache(owner, requester, scope.organisationId, scope.channelId, conversation)
        val toResolve = LinkedHashSet<String>()
        for (message in candidates) {
            if (message.isRedacted || message.deliveryStatus != MatrixDeliveryStatus.SENT) continue
            val eventId = message.eventId
            if (eventId == null || eventId.isBlank()) continue
            // Someone blocked may have written nothing here, and only reacted.
            for (sender in listOf(message.sender) + message.reactions.flatMap { it.senders }) {
                if (sender == ownUserId || !CoreSafetyClient.isValidMatrixUserId(sender)) continue
                if (sender in cache.resolved || sender in cache.settled || sender in cache.inFlight) continue
                if (!retryTransientFailures && sender in cache.retryableFailed) continue
                toResolve.add(sender)
            }
        }
        if (toResolve.isEmpty()) return
        if (retryTransientFailures) cache.retryableFailed.removeAll(toResolve)
        for (batch in toResolve.toList().chunked(CoreSafetyClient.MAX_RESOLVE_REPORT_SENDERS_BATCH_SIZE)) {
            cache.inFlight.addAll(batch)
            try {
                workers.execute {
                    val outcome = if (cache.invalidated || closed || owner.isRetired || generation !== owner ||
                        requester.isClosed || conversation.isCleared || conversation.fence.isInvalidated ||
                        (boundSessionRef != null && boundSessionRef.get()?.userId != ownUserId)
                    ) {
                        null
                    } else {
                        runCatching {
                            requestResolveSenders(CoreSafetyClient(requester), scope.organisationId, scope.channelId, batch)
                        }.getOrElse { SafetyOutcome.Refused(SafetyFailure.ProtocolViolation) }
                    }
                    try {
                        main.execute {
                            if (closed) return@execute
                            if (outcome === SafetyOutcome.SignedOut) {
                                if (generation === owner || reportSenderCache === cache) {
                                    clearReportSenderCache()
                                }
                                return@execute
                            }
                            cache.inFlight.removeAll(batch)
                            if (cache.invalidated || reportSenderCache !== cache ||
                                !isReportResolutionActive(owner, requester, conversation, scope.organisationId)
                            ) {
                                return@execute
                            }
                            when (outcome) {
                                is SafetyOutcome.Accepted -> {
                                    var changed = false
                                    for (sender in batch) {
                                        cache.retryableFailed.remove(sender)
                                        cache.settled.add(sender)
                                        val membershipId = outcome.receipt[sender]
                                        if (membershipId != null && TrustPolicy.canonicalNonNilUUID(membershipId)) {
                                            if (cache.resolved.put(sender, membershipId) != membershipId) {
                                                changed = true
                                            }
                                        }
                                    }
                                    if (changed) {
                                        reportSendersRevision++
                                        blockedMembers?.onSendersResolved()
                                    }
                                }
                                is SafetyOutcome.Refused -> {
                                    if (outcome.error.isRetryable) {
                                        cache.retryableFailed.addAll(batch)
                                    } else {
                                        cache.retryableFailed.removeAll(batch)
                                        cache.settled.addAll(batch)
                                    }
                                }
                                null, SafetyOutcome.SignedOut -> Unit
                            }
                        }
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        // Main executor shutting down; no further main-thread publication is possible.
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                cache.inFlight.removeAll(batch)
            }
        }
    }

    /** A verified, conversation-bound submission; no directory lookup means no report action. */
    internal fun reportSubmission(message: MatrixTimelineMessage): ReportMessageSubmission? {
        requireMain()
        if (reportMembershipId == null) {
            // Subscribe Compose callers to cache updates even before resolution populates a membership ID.
            reportSendersRevision
        }
        val conversation = activeConversation ?: return null
        val requester = core?.requester ?: return null
        val owner = generation ?: return null
        val ownUserId = verifiedOwnUserId(conversation) ?: return null
        val scope = conversation.scope
        val eventId = message.eventId ?: return null
        if (reportMembershipId == null && !CoreSafetyClient.isValidMatrixUserId(message.sender)) return null
        val membershipId = lookupReportMembershipId(owner, requester, scope, conversation, message.sender) ?: return null
        if (!TrustPolicy.canonicalNonNilUUID(membershipId) || !TrustPolicy.canonicalNonNilUUID(scope.organisationId) ||
            !TrustPolicy.canonicalNonNilUUID(scope.channelId) || eventId.isBlank() || message.sender == ownUserId) return null
        fun current(): Boolean = isReportResolutionActive(owner, requester, conversation, scope.organisationId) &&
            verifiedOwnUserId(conversation)?.let { it == ownUserId && message.sender != it } == true &&
            lookupReportMembershipId(owner, requester, scope, conversation, message.sender) == membershipId &&
            conversation.messages.any { it.eventId == eventId && it.sender == message.sender &&
                !it.isRedacted && it.deliveryStatus == MatrixDeliveryStatus.SENT }
        if (!current() || message.isRedacted || message.deliveryStatus != MatrixDeliveryStatus.SENT) return null
        return { reason, key, completion ->
            requireMain()
            val existing = reportAttempts[key]
            if (existing != null && existing.owner === owner && existing.organisationId == scope.organisationId &&
                existing.attach(completion)) Unit
            else if (!current()) {
                val refused = SafetyAttempt<AbuseReportReceipt>(owner, scope.organisationId).also { it.attach(completion) }
                reportAttempts[key] = refused
                refused.finish(SafetyOutcome.Refused(SafetyFailure.Forbidden))
            }
            else reportAbuse(membershipId, scope.channelId, eventId, reason, key, completion)
        }
    }

    /** A message whose sender may be reported names a verified member, who may be blocked too. */
    internal fun blockAction(message: MatrixTimelineMessage): BlockMemberAction? {
        requireMain()
        if (reportSubmission(message) == null) return null
        val conversation = activeConversation ?: return null
        val requester = core?.requester ?: return null
        val owner = generation ?: return null
        val organisationId = conversation.scope.organisationId
        val blocks = blockedMembers?.takeIf {
            it.owner === owner && it.organisationId == organisationId && it.isSupported
        } ?: return null
        val membershipId = lookupReportMembershipId(owner, requester, conversation.scope, conversation, message.sender)
            ?: return null
        return blocks.action(membershipId, message.sender, message.senderDisplayName)
    }

    /** The same owner and organisation keep their list, across a renewed session included; anything else starts anew. */
    private fun ensureBlockedMembers(organisationId: String): BlockedMembersController? {
        val owner = generation ?: return null
        blockedMembers?.let { if (it.owner === owner && it.organisationId == organisationId) return it }
        clearBlockedMembers()
        if (!BlockedMembersController.canServe(organisationId)) return null
        return BlockedMembersController(
            owner = owner,
            organisationId = organisationId,
            mainExecutor = main,
            workerExecutor = workers,
            clientProvider = {
                core?.requester?.takeIf { !it.isClosed && !requestingAccountDeletion }?.let(::CoreSafetyClient)
            },
            isCurrent = {
                !closed && phase is SessionPhase.SignedIn && generation === owner && !owner.isRetired &&
                    activeMemberOrganisation?.id == organisationId
            },
            requestList = requestListBlocks,
            requestBlock = { client, membershipId, key -> requestBlock(client, organisationId, membershipId, key) },
            requestUnblock = { client, membershipId -> requestUnblock(client, organisationId, membershipId) },
            fetchNames = { missing -> blockedMemberNames(organisationId, missing) },
            resolvedSenders = {
                reportSenderCache?.takeIf { it.owner === owner && it.organisationId == organisationId && !it.invalidated }
                    ?.resolved.orEmpty()
            },
            onHiddenSendersChanged = { hidden ->
                activeConversation?.takeIf { it.scope.organisationId == organisationId }?.hideSenders(hidden)
                directMessagesController?.takeIf { it.organisationId == organisationId }?.hideSenders(hidden)
            },
        ).also { blockedMembers = it }
    }

    private fun clearBlockedMembers() {
        blockedMembers?.close()
        blockedMembers = null
    }

    private fun hiddenSendersIn(organisationId: String): Set<String> =
        blockedMembers?.takeIf { it.owner === generation && it.organisationId == organisationId }?.hiddenSenders.orEmpty()

    /** Blocks, on a worker. Bounded: names are a courtesy, and a member not found keeps a generic label. */
    private fun blockedMemberNames(organisationId: String, missing: Set<String>): Map<String, String> {
        val found = HashMap<String, String>()
        var cursor: String? = null
        var pagesLeft = 10
        while (pagesLeft-- > 0) {
            val outcome = core?.memberships?.fetch(organisationId, cursor, 200) as? MembershipsOutcome.Loaded ?: break
            for (member in outcome.page.members) {
                val name = member.displayName
                if (member.id in missing && !name.isNullOrBlank()) found[member.id] = name
            }
            cursor = outcome.page.nextCursor
            if (found.size == missing.size || !outcome.page.hasMore || cursor == null) break
        }
        return found
    }

    /** The caller supplies a verified Core membership; Core rechecks target and channel visibility. */
    fun reportAbuse(
        membershipId: String,
        channelId: String?,
        eventId: String?,
        reason: String,
        idempotencyKey: String,
        completion: (SafetyOutcome<AbuseReportReceipt>) -> Unit,
    ) {
        requireMain()
        val owner = generation
        val organisationId = activeMemberOrganisation?.id
        val requester = core?.requester
        val existing = reportAttempts[idempotencyKey]
        if (existing != null && (existing.state.outcome == null ||
                (existing.owner === owner && existing.organisationId == organisationId)) &&
            existing.attach(completion)) return
        if (owner == null) {
            completion(SafetyOutcome.Refused(SafetyFailure.Forbidden)); return
        }
        val attempt = SafetyAttempt<AbuseReportReceipt>(owner, organisationId).also { it.attach(completion) }
        reportAttempts[idempotencyKey] = attempt
        if (closed || requestingAccountDeletion || phase !is SessionPhase.SignedIn || organisationId == null || requester == null) {
            attempt.finish(SafetyOutcome.Refused(SafetyFailure.Forbidden)); return
        }
        try {
            workers.execute {
                val outcome = runCatching { requestReport(CoreSafetyClient(requester), organisationId, membershipId, reason,
                    idempotencyKey, channelId, eventId) }
                    .getOrElse { SafetyOutcome.Refused(SafetyFailure.ProtocolViolation) }
                main.execute {
                    attempt.finish(if (!closed && generation === owner && phase is SessionPhase.SignedIn &&
                        activeMemberOrganisation?.id == organisationId) outcome else SafetyOutcome.SignedOut)
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            attempt.finish(SafetyOutcome.Refused(SafetyFailure.Unavailable))
        }
    }

    fun signOut() {
        requireMain()
        if (closed || phase !is SessionPhase.SignedIn) return
        val owner = generation ?: return
        val matrixToLogout = activeMatrixTransport
        val retainedMatrixSession = activeMatrixSession
        // Read-only & lock-free on main thread: never acquire KoderaSignInService.lock on UI thread.
        val subjectAtSignOut = owner.cachedAuthenticatedSubject()
        val logoutAccount = if (retainedMatrixSession == null) vaultAccountForSubject(activeMemberOrganisation, subjectAtSignOut) else null
        val issuerAtSignOut = owner.session.issuer
        val multiIssuer = service?.supportsMultiIssuer == true
        val legacyOrgIssuers = LinkedHashMap<String, MutableSet<String>>()
        for (space in knownSpaces) {
            legacyOrgIssuers.getOrPut(space.organisationId) { LinkedHashSet() }.add(space.issuer)
        }
        for (org in activeMemberProfile?.organisations.orEmpty()) {
            legacyOrgIssuers.getOrPut(org.id) { LinkedHashSet() }.add(issuerAtSignOut)
        }
        listOfNotNull(activeMemberOrganisation?.id, preferredOrganisationId, activeVaultOrganisationId).forEach { orgId ->
            legacyOrgIssuers.getOrPut(orgId) { LinkedHashSet() }.add(issuerAtSignOut)
        }
        val legacyOrganisations = legacyOrgIssuers.keys.toList()
        // Multi-issuer full sign-out persists a durable GLOBAL retirement marker (issuer = null)
        // BEFORE transitioning to SignedOut so cold-start recovery always wipes ALL issuers/vaults.
        if (multiIssuer) {
            if (!synchronized(vaultStateLock) {
                grantRemovalPending = true
                markVaultUnwipedLocked(legacyOrganisations, null, legacyOrgIssuers)
            }) { notice = R.string.session_not_wiped; return }
        } else if (signOutIntents != null && !synchronized(vaultStateLock) {
            grantRemovalPending = true
            markVaultUnwipedLocked(legacyOrganisations, issuerAtSignOut)
        }) { notice = R.string.session_not_wiped; return }
        // Clear pusher/notification UI tracking ONLY AFTER durable unwiped-marker writes succeed so a
        // marker refusal never loses active pusher tracking while keeping the user signed in.
        val capturedPushTeardown = capturePushTeardownOnMain(
            issuer = issuerAtSignOut,
            clearTransportRegistration = true,
            wipeLocalUiState = true,
        )
        // Fence pending authorizations, queued space transitions, and directory writes lock-free
        // BEFORE transitioning to SignedOut so nothing can resurrect a session or known-spaces.bin.
        globalSignOutGeneration.incrementAndGet()
        spaceTransitionSeq.incrementAndGet()
        authenticatedSessionEpoch++
        service?.beginGlobalSignOut(owner)
        directoryEpoch.incrementAndGet()
        directoryHydrated = false
        spaceSwitchTicket = Any()
        val issuersToReserve = if (multiIssuer) {
            (knownSpaces.map { it.issuer } + issuerAtSignOut).distinct()
        } else {
            listOf(issuerAtSignOut)
        }
        val retiredKeys = knownSpaces.mapNotNull { runCatching { it.spaceKey }.getOrNull() }
        if (retiredKeys.isNotEmpty()) retiredSpaceSaveKeys = (retiredSpaceSaveKeys + retiredKeys).distinct().takeLast(64)
        knownSpaces = emptyList()
        signedOutSpaceKeys.clear()
        pendingFailedIssuerOidcCleanups.clear()
        pendingFailedIssuerVaultCleanups.clear()
        preferredOrganisationExplicit = false
        directoryHydrationBlocked = false
        directoryPersistenceError = false
        pendingSpaceSwitchConfirmation = null
        pendingSpaceReauth = null
        spaceReauthNotice = null
        spaceReauthInProgress = false
        val releaseReservations = signOutIntents?.let { intents ->
            issuersToReserve.map { intents.reserveIssuer(it) }
        }.orEmpty()
        val releaseReservation = { releaseReservations.forEach { it.invoke() } }
        try {
            val pushDeviceId: String?
            val retiringEpoch: Long
            val retiringFence: SessionFence
            synchronized(vaultStateLock) {
                pushDeviceId = registeredPushDeviceId ?: readPersistedPushDeviceIdLocked()
                retiringEpoch = sessionLifecycleEpoch.incrementAndGet()
                registeredPushDeviceId = null
                generation = null
                retiringFence = rotateSessionFence()
            }
            activeMatrixTransport = null
            activeMatrixSession = null
            activeConversationMatrixSession?.second?.set(null)
            activeConversationMatrixSession = null
            activeMemberProfile = null
            activeMemberOrganisation = null
            preferredOrganisationId = null
            preferredOrganisationSlug = null
            activeVaultOrganisationId = null
            disconnectVoiceCallForSessionBoundary()
            // Decided before sign-in is possible again: a replacement's first open or seal of this issuer runs
            // it first, so the clean-up below can never wipe what a newer session stores.
            // For multi-issuer full sign-out, pass issuer = null AND an issuer-aware sealing callback so
            // EVERY populated KDV2 issuer entry + all admissions are sealed BEFORE destruction!
            val sealedRetainedSession = java.util.concurrent.atomic.AtomicBoolean(false)
            val retirement = if (multiIssuer) {
                beginVaultRetirement(
                    issuer = null,
                    legacyOrganisations = legacyOrganisations,
                    retiringFence = retiringFence,
                    logoutAccount = logoutAccount,
                    sealSignOut = null,
                    legacyOrganisationIssuers = legacyOrgIssuers,
                    sealSignOutForIssuer = signOutIntents?.let { intents ->
                        { entryIssuer, installation, records ->
                            for ((account, record) in records) {
                                val endpoint = advertisedSignOut["$entryIssuer\n${account.serverName}"]
                                    ?.takeIf { record.deviceId.startsWith("KDR") && matrixSessionExchange.isEnabled && installation.isNotEmpty() }
                                    ?.takeIf { signOutOriginMatches(it, account.serverName, record.homeserverOrigin) }
                                intents.seal(
                                    SignOutIntent(
                                        entryIssuer,
                                        account.userId.removePrefix("@").removeSuffix(":${account.serverName}"),
                                        record.homeserverOrigin,
                                        account.serverName,
                                        endpoint,
                                        installation.takeIf { endpoint != null },
                                        record.accessToken,
                                    )
                                )
                            }
                            for (admission in intents.admissions(entryIssuer)) {
                                intents.seal(admission)
                                intents.forgetAdmission(admission)
                            }
                            if (entryIssuer == issuerAtSignOut && retainedMatrixSession != null &&
                                records.none { it.second.accessToken == retainedMatrixSession.accessToken } &&
                                sealedRetainedSession.compareAndSet(false, true)
                            ) {
                                intents.seal(
                                    SignOutIntent(
                                        issuerAtSignOut,
                                        retainedMatrixSession.userId.removePrefix("@").removeSuffix(":${retainedMatrixSession.serverName}"),
                                        retainedMatrixSession.homeserverOrigin,
                                        retainedMatrixSession.serverName,
                                        accessToken = retainedMatrixSession.accessToken,
                                    )
                                )
                            }
                        }
                    },
                    finalizeSealSignOut = signOutIntents?.let { intents ->
                        {
                            // Seal any remaining admissions for issuers that had no committed .kdv2 file yet.
                            for (admission in intents.admissions(null)) {
                                intents.seal(admission)
                                intents.forgetAdmission(admission)
                            }
                            if (retainedMatrixSession != null && sealedRetainedSession.compareAndSet(false, true)) {
                                intents.seal(
                                    SignOutIntent(
                                        issuerAtSignOut,
                                        retainedMatrixSession.userId.removePrefix("@").removeSuffix(":${retainedMatrixSession.serverName}"),
                                        retainedMatrixSession.homeserverOrigin,
                                        retainedMatrixSession.serverName,
                                        accessToken = retainedMatrixSession.accessToken,
                                    )
                                )
                            }
                        }
                    },
                )
            } else {
                beginVaultRetirement(
                    issuer = issuerAtSignOut,
                    legacyOrganisations = legacyOrganisations,
                    retiringFence = retiringFence,
                    logoutAccount = logoutAccount,
                    sealSignOut = signOutIntents?.let { intents -> { installation, records ->
                        for ((account, record) in records) {
                            val endpoint = advertisedSignOut["$issuerAtSignOut\n${account.serverName}"]
                                ?.takeIf { record.deviceId.startsWith("KDR") && matrixSessionExchange.isEnabled && installation.isNotEmpty() }
                                ?.takeIf { signOutOriginMatches(it, account.serverName, record.homeserverOrigin) }
                            intents.seal(SignOutIntent(issuerAtSignOut, account.userId.removePrefix("@").removeSuffix(":${account.serverName}"),
                                record.homeserverOrigin, account.serverName, endpoint, installation.takeIf { endpoint != null }, record.accessToken))
                        }
                        // An admission in flight may have no stored token yet. Its old installation still needs revocation.
                        val subject = subjectAtSignOut ?: owner.authenticatedSubject()
                        if (subject != null) for (admission in intents.admissions(issuerAtSignOut).filter { it.subject == subject }) {
                            intents.seal(admission)
                            intents.forgetAdmission(admission)
                        }
                        // A just-established legacy session may not have reached a vault slot yet.
                        if (retainedMatrixSession != null && records.none { it.second.accessToken == retainedMatrixSession.accessToken }) {
                            intents.seal(SignOutIntent(issuerAtSignOut, retainedMatrixSession.userId.removePrefix("@").removeSuffix(":${retainedMatrixSession.serverName}"), retainedMatrixSession.homeserverOrigin,
                                retainedMatrixSession.serverName, accessToken = retainedMatrixSession.accessToken))
                        }
                    } },
                )
            }
            val exchangeRetired = retireExchangeState(issuerAtSignOut)
            clearReportSenderCache()
            invalidateRead(retainPresentation = false)
            stopAllDocsControllers()
            confidentialBoundaryTracker.clear()
            observedChannelAlgorithms.clear()
            endCore()
            if (signOutIntents != null) {
                fullSignOutRunning = true
                pendingSignOutOwners[owner] = false
            }
            phase = SessionPhase.SignedOut
            member = MemberState.Loading
            notice = null
            val coreOrigin = deployment.coreApiOrigin
            workers.execute {
                runCatching { service?.cancelRunningAuthorization() }
                // Drain any in-flight pre-signout directory write OFF the main thread before wiping.
                synchronized(directoryBarrierLock) { }
                val effectivePushTeardown = capturedPushTeardown.copy(
                    coreDeviceId = capturedPushTeardown.coreDeviceId ?: pushDeviceId,
                )
                // Always persist durable cleanup BEFORE wipeVaultBlocking can delete push-device-id.txt!
                val pushEnqueued = enqueuePushCleanupDurable(
                    captured = effectivePushTeardown,
                    owner = owner,
                    deleteCore = effectivePushTeardown.coreDeviceId != null,
                )
                // If durable enqueue failed (e.g. Keystore/storage outage), attempt direct remote revocation
                // while owner is STILL live; if neither succeeded, preserve push-device-id.txt and recovery marker!
                val directCleanupConfirmed = if (!pushEnqueued) {
                    directRemotePushDeleteOnWorker(
                        captured = effectivePushTeardown,
                        owner = owner,
                        deleteCore = effectivePushTeardown.coreDeviceId != null,
                    )
                } else false
                // Unregister push transport BEFORE wiping PushStateStore so UnifiedPushTransport can
                // read its pinned distributor + instanceToken and send ACTION_DISTRIBUTOR_UNREGISTER,
                // then wipe PushStateStore BEFORE deciding whether push-device-id.txt can be deleted!
                runCatching { pushTransport?.unregister() }
                val pushStateWipedOk = wipePushStateStoreOnWorker()
                val pushSafeToClearId = (pushEnqueued || directCleanupConfirmed) && pushStateWipedOk
                var pushClean = pushSafeToClearId
                val revokeDevice = {
                    val outcome = replayCapturedPushTeardownWithStatusOnWorker(
                        captured = effectivePushTeardown,
                        owner = owner,
                        deleteCore = effectivePushTeardown.coreDeviceId != null,
                        unregisterTransport = false,
                        wipeStateStore = false,
                        directFallbackAlreadyDone = !pushEnqueued && directCleanupConfirmed,
                    )
                    pushClean = pushSafeToClearId && outcome.replayOk
                    Unit
                }
                if (signOutIntents == null) revokeDevice()
                val legacyLogout = if (signOutIntents == null) retainedMatrixSession
                    ?: readPersistedMatrixSessionForLogout(logoutAccount, retirement) else null
                // Sealing runs inside retirement, before destroying either the installation or its key.
                val wiped: Boolean
                val grantForgotten: Boolean
                try {
                    // Without replay storage, forget the disk grant first. The delayed fallback worker
                    // still retires only its own vault generation and preserves replacement identifiers.
                    val forgottenBeforeWipe = signOutIntents == null && !multiIssuer &&
                        runCatching { owner.forgetLocalGrantForSignOut() }.isSuccess
                    if (signOutIntents == null && !multiIssuer && !forgottenBeforeWipe) synchronized(vaultStateLock) {
                        grantRemovalPending = true
                        markVaultUnwipedLocked(legacyOrganisations, issuerAtSignOut)
                    }
                    val wipe = {
                        wipeVaultBlocking(clearPushDeviceId = pushSafeToClearId, retiringFence = retiringFence, retirement = retirement,
                            retiringEpoch = retiringEpoch)
                    }
                    wiped = wipe()
                    if (!wiped && (signOutIntents != null || multiIssuer) && retirement != null) retryVaultSignOut = wipe
                    grantForgotten = when {
                        multiIssuer && signOutIntents != null ->
                            wiped && runCatching { owner.forgetLocalGrantForSignOut() }.isSuccess
                        multiIssuer ->
                            wiped && (service?.signOutAllStrict() == true)
                        signOutIntents == null -> forgottenBeforeWipe
                        else -> wiped && runCatching { owner.forgetLocalGrantForSignOut() }.isSuccess
                    }
                    if (!multiIssuer || signOutIntents == null) {
                        synchronized(vaultStateLock) {
                            if (grantForgotten) {
                                val markerHeldForGrant = grantRemovalPending
                                grantRemovalPending = false
                                if (markerHeldForGrant && wiped && pushSafeToClearId && pushStateWipedOk &&
                                    !globalWipeFailed && pendingMarkerRetirements.isEmpty()
                                ) {
                                    clearVaultUnwipedMarkerLocked()
                                }
                            }
                            if (!pushSafeToClearId || !pushStateWipedOk) {
                                markVaultUnwipedLocked(legacyOrganisations, if (multiIssuer) null else issuerAtSignOut)
                            }
                        }
                    }
                } finally { releaseReservation() }
                if (signOutIntents != null) revokeDevice()
                var allMultiGrantsWiped = true
                if (signOutIntents != null) {
                    if (grantForgotten && !pendingSignOutOwners.replace(owner, false, true)) owner.signOut()
                    val replayed = grantForgotten && replaySignOuts(owner)
                    if (multiIssuer) {
                        allMultiGrantsWiped = service?.signOutAllStrict() == true
                        synchronized(vaultStateLock) {
                            if (grantForgotten && allMultiGrantsWiped && wiped && pushSafeToClearId && pushStateWipedOk &&
                                !globalWipeFailed && pendingMarkerRetirements.isEmpty()
                            ) {
                                grantRemovalPending = false
                                clearVaultUnwipedMarkerLocked()
                            } else {
                                grantRemovalPending = true
                                markVaultUnwipedLocked(legacyOrganisations, null)
                            }
                        }
                    } else if (!pushSafeToClearId || !pushStateWipedOk) {
                        synchronized(vaultStateLock) {
                            markVaultUnwipedLocked(legacyOrganisations, issuerAtSignOut)
                        }
                    }
                    val complete = replayed && allMultiGrantsWiped && pushStateWipedOk &&
                        (pushCleanupStore == null || (pushClean && !pushCleanupStore.hasPendingOrUnresolved()))
                    main.execute {
                        fullSignOutRunning = false
                        if (!closed) {
                            if (!pushSafeToClearId || !pushStateWipedOk) {
                                notice = R.string.session_not_wiped
                            }
                            publishSignOutFinishing(complete)
                        }
                    }
                } else {
                    val sessionFromVault = legacyLogout
                    val loggedOut = runCatching { matrixToLogout?.logoutIfAuthenticated() ?: false }.getOrDefault(false)
                    if (!loggedOut && sessionFromVault != null) runCatching {
                        MatrixRoomClient.logoutStandalone(sessionFromVault.homeserverOrigin, sessionFromVault.accessToken,
                            DevelopmentBuild.loopback, matrixHttpStub)
                    }
                    if (!pushClean || !pushStateWipedOk) {
                        main.execute {
                            if (!closed) {
                                if (!pushSafeToClearId || !pushStateWipedOk) {
                                    notice = R.string.session_not_wiped
                                }
                                publishSignOutFinishing(replayComplete = false)
                            }
                        }
                    }
                }
                retirement?.forgetLogoutSession()
                runCatching { matrixToLogout?.close() }
                if (!wiped || !exchangeRetired || !grantForgotten || !allMultiGrantsWiped) {
                    main.execute {
                        if (!closed && phase == SessionPhase.SignedOut) {
                            notice = R.string.session_not_wiped
                        }
                    }
                }
                if (signOutIntents == null && !multiIssuer) {
                    owner.signOut()
                }
            }
        } catch (error: Exception) { releaseReservation(); throw error }
    }

    /**
     * Decided on the cause, not on whether the service holds a session: a replaced session's signal
     * comes inside the sign-in that replaced it, when the service holds none. The service tells it at the
     * wipe, before any later session is held, and this queue keeps its order, so a signal that reaches a
     * signed-in phase is never a late one from a session that phase replaced.
     */
    private fun onSessionEnded(event: SessionEnded) {
        // The sign-in that replaced it speaks for itself: this controller signs in only from signed-out,
        // and that sign-in's own outcome sets the phase.
        if (event.cause == SessionEndCause.REPLACED) {
            val endedIssuer = event.owner?.session?.issuer
            val legacyOrganisations = activeMemberProfile?.organisations?.map { it.id }.orEmpty()
            val retiringEpoch: Long
            val retiringFence: SessionFence
            synchronized(vaultStateLock) {
                retiringEpoch = sessionLifecycleEpoch.incrementAndGet()
                registeredPushDeviceId = null
                generation = null
                retiringFence = rotateSessionFence()
            }
            val matrixToClose = activeMatrixTransport
            activeMatrixTransport = null
            activeMatrixSession = null
            activeConversationMatrixSession?.second?.set(null)
            activeConversationMatrixSession = null
            activeMemberProfile = null
            activeMemberOrganisation = null
            activeVaultOrganisationId = null
            disconnectVoiceCallForSessionBoundary()
            val retirement = beginVaultRetirement(endedIssuer, legacyOrganisations, retiringFence)
            val exchangeRetired = retireExchangeState(endedIssuer)
            clearReportSenderCache()
            invalidateRead(retainPresentation = false)
            stopAllDocsControllers()
            confidentialBoundaryTracker.clear()
            observedChannelAlgorithms.clear()
            endCore()
            if (phase is SessionPhase.SignedIn) member = MemberState.CoreUnavailable
            if (matrixToClose != null || rustSessionVault != null || sessionStateDir != null) {
                workers.execute {
                    runCatching { matrixToClose?.close() }
                    if (!wipeVaultBlocking(clearPushDeviceId = true, retiringFence = retiringFence, retirement = retirement,
                            retiringEpoch = retiringEpoch) || !exchangeRetired) {
                        main.execute {
                            if (!closed) notice = R.string.session_not_wiped
                        }
                    }
                }
            }
            return
        }
        // Signing out or in already: nothing shown to leave.
        if (phase !is SessionPhase.SignedIn) return
        leaveEndedSession()
    }

    private fun leaveEndedSession(allowSiblingSwitch: Boolean = true) {
        val endedOwner = generation
        val endedIssuer = endedOwner?.session?.issuer
        val multiIssuer = service?.supportsMultiIssuer == true
        val endedCanonical = endedIssuer?.let(::canonicalIssuerOf)
        val originEpoch = directoryEpoch.get()
        if (endedCanonical != null && multiIssuer) {
            updateKnownSpacesForIssuerReauth(endedCanonical, needsReauth = true, expectedEpoch = originEpoch)
        }
        val siblingCandidates = if (allowSiblingSwitch && multiIssuer && endedCanonical != null) {
            knownSpaces.filter {
                val candCanon = it.canonicalIssuerOrNull(issuerLoopback)
                candCanon != null && candCanon != endedCanonical && !it.needsReauth
            }
        } else {
            emptyList()
        }
        val endingFully = siblingCandidates.isEmpty() || service == null
        val capturedPushTeardown = capturePushTeardownOnMain(
            issuer = endedIssuer,
            clearTransportRegistration = endingFully,
            wipeLocalUiState = endingFully,
        )
        pendingSpaceSwitchConfirmation = null
        pendingSpaceReauth = null
        spaceReauthNotice = null
        val legacyOrganisations = activeMemberProfile?.organisations?.map { it.id }.orEmpty()
        val retiringEpoch: Long
        val retiringFence: SessionFence
        synchronized(vaultStateLock) {
            retiringEpoch = sessionLifecycleEpoch.incrementAndGet()
            if (!multiIssuer) registeredPushDeviceId = null
            generation = null
            retiringFence = rotateSessionFence()
        }
        val matrixToClose = activeMatrixTransport
        activeMatrixTransport = null
        activeMatrixSession = null
        activeConversationMatrixSession?.second?.set(null)
        activeConversationMatrixSession = null
        activeMemberProfile = null
        activeMemberOrganisation = null
        preferredOrganisationId = null
        preferredOrganisationSlug = null
        activeVaultOrganisationId = null
        val retirement = beginVaultRetirement(endedIssuer, legacyOrganisations, retiringFence)
        val exchangeRetired = retireExchangeState(endedIssuer)
        clearReportSenderCache()
        resetParityControllers()
        invalidateRead(retainPresentation = false)
        stopAllDocsControllers()
        confidentialBoundaryTracker.clear()
        observedChannelAlgorithms.clear()
        endCore()
        val svc = service
        if (siblingCandidates.isNotEmpty() && svc != null) {
            val seq = spaceTransitionSeq.incrementAndGet()
            val signOutGen = globalSignOutGeneration.get()
            phase = SessionPhase.Restoring
            member = MemberState.Loading
            // Immediately retire and wipe the ended session's vault without delaying for voice teardown.
            val vaultWipeFuture = CompletableFuture<Boolean>()
            workers.execute {
                runCatching { matrixToClose?.close() }
                val hasSiblingGrants = hasSiblingGrantsConservatively(svc, endedCanonical)
                runCatching {
                    executePushTeardownOnWorker(
                        captured = capturedPushTeardown,
                        owner = endedOwner,
                        deleteCore = capturedPushTeardown.coreDeviceId != null,
                        unregisterTransport = !hasSiblingGrants,
                        wipeStateStore = !hasSiblingGrants,
                    )
                }
                val ok = wipeVaultBlocking(
                    clearPushDeviceId = !hasSiblingGrants,
                    retiringFence = retiringFence,
                    retirement = retirement,
                    retiringEpoch = retiringEpoch,
                ) && exchangeRetired
                vaultWipeFuture.complete(ok)
            }
            vaultWipeFuture.whenComplete { ok, _ ->
                if (ok != true) {
                    runCatching {
                        main.execute {
                            if (!closed && phase == SessionPhase.SignedOut) {
                                notice = R.string.session_not_wiped
                            }
                        }
                    }
                }
            }
            pendingSpaceTransitionCallbacks++
            // Gate replacement sibling activation on real voice/video media teardown succeeding!
            disconnectVoiceCallWithBarrier { teardownOk ->
                if (closed || globalSignOutGeneration.get() != signOutGen || spaceTransitionSeq.get() != seq || fullSignOutRunning) {
                    pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
                    return@disconnectVoiceCallWithBarrier
                }
                if (!teardownOk) {
                    pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
                    spaceReauthNotice = R.string.voice_call_error_unavailable
                    if (phase == SessionPhase.Restoring) {
                        authenticatedSessionEpoch++
                        phase = SessionPhase.SignedOut
                        member = MemberState.Loading
                        notice = if (vaultWipeFuture.isDone && vaultWipeFuture.getNow(true) != true) {
                            R.string.session_not_wiped
                        } else {
                            R.string.voice_call_error_unavailable
                        }
                    }
                    return@disconnectVoiceCallWithBarrier
                }
                spaceTransitionQueue.execute {
                    val distinctCandidates = siblingCandidates.distinctBy { it.canonicalIssuerOrNull(issuerLoopback) }
                    var chosenFallback: KnownSpace? = null
                    var switched: AcceptedOwner? = null
                    val failedSiblingIssuers = ArrayList<String>()
                    var hadTransientFailure = false
                    for (candidate in distinctCandidates) {
                        val candCanon = candidate.canonicalIssuerOrNull(issuerLoopback) ?: continue
                        val outcome = if (!closed && spaceTransitionSeq.get() == seq &&
                            globalSignOutGeneration.get() == signOutGen && !fullSignOutRunning
                        ) {
                            svc.switchIssuerResult(candidate.issuer) {
                                !closed && spaceTransitionSeq.get() == seq && globalSignOutGeneration.get() == signOutGen && !fullSignOutRunning
                            }
                        } else IssuerSwitchOutcome.ReauthRequired
                        when (outcome) {
                            is IssuerSwitchOutcome.Switched -> {
                                chosenFallback = candidate
                                switched = outcome.owner
                                break
                            }
                            IssuerSwitchOutcome.TransientStorageFailure -> {
                                hadTransientFailure = true
                            }
                            IssuerSwitchOutcome.ReauthRequired -> {
                                failedSiblingIssuers += candCanon
                            }
                        }
                    }
                    main.execute {
                        pendingSpaceTransitionCallbacks = (pendingSpaceTransitionCallbacks - 1).coerceAtLeast(0)
                        if (closed || globalSignOutGeneration.get() != signOutGen) return@execute
                        for (failedIssuer in failedSiblingIssuers) {
                            updateKnownSpacesForIssuerReauth(failedIssuer, needsReauth = true, expectedEpoch = originEpoch)
                        }
                        val fallback = chosenFallback
                        if (switched != null && fallback != null && spaceTransitionSeq.get() == seq) {
                            preferredOrganisationId = fallback.organisationId
                            preferredOrganisationSlug = fallback.slug
                            preferredOrganisationExplicit = false
                            val nextCanon = fallback.canonicalIssuerOrNull(issuerLoopback)
                            persistActiveSpacePointer(nextCanon, fallback.organisationId, originEpoch)
                            if (enter(switched, refreshFirst = false)) {
                                return@execute
                            }
                        }
                        if (phase == SessionPhase.Restoring) {
                            val fallbackSignedOutPush = capturePushTeardownOnMain(
                                issuer = endedIssuer,
                                clearTransportRegistration = true,
                                wipeLocalUiState = true,
                            )
                            pushQueue.execute {
                                executePushTeardownOnWorker(
                                    captured = fallbackSignedOutPush,
                                    owner = null,
                                    deleteCore = false,
                                    unregisterTransport = true,
                                    wipeStateStore = true,
                                )
                            }
                            authenticatedSessionEpoch++
                            phase = SessionPhase.SignedOut
                            member = MemberState.Loading
                            val vaultOk = if (vaultWipeFuture.isDone) vaultWipeFuture.getNow(false) == true else true
                            notice = when {
                                !vaultOk -> R.string.session_not_wiped
                                hadTransientFailure -> R.string.signin_storage
                                else -> R.string.session_ended
                            }
                        }
                    }
                }
            }
            return
        }
        disconnectVoiceCallWithBarrier { }
        authenticatedSessionEpoch++
        phase = SessionPhase.SignedOut
        member = MemberState.Loading
        notice = R.string.session_ended
        if (matrixToClose != null || rustSessionVault != null || sessionStateDir != null ||
            pushStateStore != null || pushCleanupStore != null || pushTransport != null ||
            capturedPushTeardown.pusher != null || capturedPushTeardown.coreDeviceId != null
        ) {
            workers.execute {
                runCatching { matrixToClose?.close() }
                // Preserve shared push device ID when healthy sibling issuers remain stored
                // (or conservatively when retirement markers are transiently unreadable).
                val hasSiblingGrants = multiIssuer && hasSiblingGrantsConservatively(svc, endedCanonical)
                val pushClean = runCatching {
                    executePushTeardownOnWorker(
                        captured = capturedPushTeardown,
                        owner = endedOwner,
                        deleteCore = capturedPushTeardown.coreDeviceId != null,
                        unregisterTransport = !hasSiblingGrants,
                        wipeStateStore = !hasSiblingGrants,
                    )
                }.getOrDefault(false)
                if (!pushClean) {
                    main.execute {
                        if (!closed) publishSignOutFinishing(replayComplete = false)
                    }
                }
                if (!wipeVaultBlocking(clearPushDeviceId = !hasSiblingGrants, retiringFence = retiringFence, retirement = retirement,
                        retiringEpoch = retiringEpoch) || !exchangeRetired) {
                    main.execute {
                        if (!closed && phase == SessionPhase.SignedOut) {
                            notice = R.string.session_not_wiped
                        }
                    }
                }
            }
        }
    }

    /** Reports actual owner adoption so a declined current pending entry can settle. Main thread only. */
    internal fun enter(accepted: AcceptedOwner, refreshFirst: Boolean): Boolean {
        requireMain()
        // Every way out of a session closes its requester (signOut, onSessionEnded, close). Closed here
        // too, so a path that enters without one of them can never leave a requester or pool open behind it.
        if (closed || accepted.isRetired) return false
        clearReportSenderCache()
        invalidateRead(retainPresentation = false)
        val previousOwner = generation
        synchronized(vaultStateLock) {
            // A session starts: a late clean-up of an earlier one leaves the shared local identifiers alone.
            sessionLifecycleEpoch.incrementAndGet()
            // Same-owner rebuilds retain unsent rows and push registration. endCore closes child
            // conversation fences; invalidateRead below separately retires previous member reads.
            if (generation !== accepted) {
                rotateSessionFence()
                // The first workspace this session opens migrates its legacy vault item.
                activeVaultOrganisationId = null
            disconnectVoiceCallForSessionBoundary()
            }
            generation = accepted
        }
        // A rebuild for the same owner keeps the accounts' shared state (an ended access, a refused token).
        endCore(
            clearExchangeAccounts = previousOwner !== accepted,
            clearPendingInvite = previousOwner != null && previousOwner !== accepted,
        )
        core = coreClients(accepted)
        phase = SessionPhase.SignedIn(accepted.session)
        ensureProductionInviteController()
        // Require checked directory hydration on interactive sign-in whenever known-spaces.bin has
        // not yet been hydrated cleanly (e.g. after a transient cold-restore storage failure).
        if (service?.supportsMultiIssuer == true && oidcStore != null && !directoryHydrated) {
            directoryHydrationBlocked = true
        }
        // Whatever the last attempt left (an interrupted step included) no longer applies.
        notice = null
        loadMember(refreshFirst)
        reconcilePushIfPermitted(lastNotificationsPermitted)
        return true
    }

    private fun loadMember(refreshFirst: Boolean) {
        val signedIn = phase as? SessionPhase.SignedIn ?: return
        val ownerGeneration = generation ?: return
        invalidateRead()
        val ticket = readTicket
        val clients = core
        loading = true
        member = MemberState.Loading
        val owner = service
        val retryDirectoryHydration = directoryHydrationBlocked
        workers.execute {
            val directoryRetry = if (retryDirectoryHydration) owner?.oidcStore?.loadKnownSpacesChecked() else null
            // Launch's silent forced refresh. Unreachable keeps the session; refused has ended it.
            if (refreshFirst) try { ownerGeneration.refresh() } catch (_: AccessTokenException) { }
            val outcome = if (directoryRetry is KnownSpaceDirectoryLoad.TransientFailure) {
                null
            } else {
                runCatching { clients?.me?.let(fetchMember) }.getOrNull()
            }
            main.execute {
                if (closed || ownerGeneration.isRetired || generation !== ownerGeneration || readTicket !== ticket || phase != signedIn ||
                    core !== clients || clients?.requester?.isClosed == true) { finishBackgroundMaintenance(); return@execute }
                loading = false
                if (directoryRetry is KnownSpaceDirectoryLoad.TransientFailure) {
                    directoryHydrationBlocked = true
                    directoryHydrated = false
                    directoryPersistenceError = true
                    workspace = WorkspaceViewState.Unavailable(R.string.signin_storage, shellPresentation(member, workspace))
                    finishBackgroundMaintenance()
                    return@execute
                }
                if (retryDirectoryHydration) {
                    directoryHydrationBlocked = false
                    directoryHydrated = true
                    directoryPersistenceError = false
                    if (directoryRetry is KnownSpaceDirectoryLoad.Loaded) {
                        signedOutSpaceKeys.clear()
                        signedOutSpaceKeys.addAll(directoryRetry.directory.signedOutSpaceKeys)
                        if (directoryRetry.directory.spaces.isNotEmpty()) {
                            knownSpaces = orderKnownSpaces(directoryRetry.directory.spaces)
                        }
                        if (preferredOrganisationId == null) {
                            val restoredCanonical = canonicalIssuerOf(signedIn.session.issuer)
                            val restoredOrgId = directoryRetry.directory.activeOrganisationId
                            if (restoredCanonical != null && directoryRetry.directory.activeIssuer == restoredCanonical &&
                                restoredOrgId != null && "$restoredCanonical|$restoredOrgId" !in signedOutSpaceKeys
                            ) {
                                preferredOrganisationId = restoredOrgId
                                preferredOrganisationExplicit = false
                            }
                        }
                    }
                }
                if (outcome !is MeOutcome.Member) finishBackgroundMaintenance()
                when (outcome) {
                    null -> member = MemberState.CoreUnavailable
                    is MeOutcome.Member -> {
                        val memberClients = clients ?: run { finishBackgroundMaintenance(); return@execute }
                        val activeCanon = canonicalIssuerOf(signedIn.session.issuer)
                        // Exclude locally signed-out shared-realm tombstones BEFORE automatic /me
                        // organisation selection so a retired workspace can never be resurrected
                        // by automatic/restored preferences; only explicit user action re-enters.
                        val eligibleOrganisations = if (activeCanon != null && signedOutSpaceKeys.isNotEmpty()) {
                            outcome.profile.organisations.filter { org ->
                                val key = "$activeCanon|${org.id}"
                                key !in signedOutSpaceKeys ||
                                    (preferredOrganisationExplicit && (
                                        preferredOrganisationId == org.id ||
                                        (preferredOrganisationSlug != null && org.slug.equals(preferredOrganisationSlug, ignoreCase = true))
                                    ))
                            }
                        } else {
                            outcome.profile.organisations
                        }
                        val eligibleProfile = if (eligibleOrganisations.size == outcome.profile.organisations.size) {
                            outcome.profile
                        } else {
                            outcome.profile.copy(organisations = eligibleOrganisations)
                        }
                        val organisation = eligibleProfile.organisation(
                            realm = signedIn.session.realm,
                            preferredOrganisationId = preferredOrganisationId,
                            preferredSlug = preferredOrganisationSlug,
                        )
                        preferredOrganisationExplicit = false
                        val previous = activeMemberOrganisation
                        if ((previous != null && previous.id != organisation?.id) ||
                            activeMemberProfile?.id?.let { it != outcome.profile.id } == true) {
                            workspace = WorkspaceViewState.Hidden
                            if (!hasPendingFailedIssuerCleanups()) workspaceSignOutNotice = null
                            rotateSessionFence()
                            closeChannel()
                            clearBlockedMembers()
                        }
                        activeMemberProfile = outcome.profile
                        activeMemberOrganisation = organisation
                        mergeAuthoritativeSpacesFromMe(
                            issuer = signedIn.session.issuer,
                            realm = signedIn.session.realm,
                            organisations = outcome.profile.organisations,
                            activeOrgId = organisation?.id,
                        )
                        if (maintenanceCallbacks.isEmpty()) maintainStoredMatrixSessions()
                        else finishBackgroundMaintenance()
                        configureSessionCoordinators(organisation?.id)
                        member = MemberState.Loaded(outcome.profile.displayName ?: outcome.profile.email, organisation?.name)
                        if (resumed) {
                            if (organisation == null) workspace = WorkspaceViewState.TargetUnavailable
                            else {
                                targetOrganisation = organisation.id
                                loadWorkspace(PublicationBinding(ownerGeneration, ticket, organisation.id, memberClients.requester), memberClients.workspace)
                            }
                        }
                    }
                    MeOutcome.SignedOut -> {
                        if (owner?.isSignedIn == true) member = MemberState.CoreUnavailable else leaveEndedSession()
                    }
                    is MeOutcome.Unavailable -> {
                        if (outcome.failure == MeFailure.Forbidden) {
                            activeMemberOrganisation = null
                            workspace = WorkspaceViewState.Hidden
                            closeChannel()
                            clearBlockedMembers()
                            configureSessionCoordinators(null)
                        }
                        member = MemberState.of(outcome.failure)
                    }
                }
                if (member == MemberState.CoreUnavailable) {
                    workspace = WorkspaceViewState.Unavailable(R.string.workspace_service_unavailable,
                        shellPresentation(member, workspace))
                }
            }
        }
    }

    private data class PublicationBinding(val generation: AcceptedOwner, val ticket: Any, val organisation: String,
        val requester: CoreRequester)

    private fun loadWorkspace(binding: PublicationBinding, client: CoreWorkspaceClient) {
        loading = true
        workspace = shellPresentation(member, workspace)?.let(WorkspaceViewState::Rereading) ?: WorkspaceViewState.Loading
        workers.execute {
            val outcome = fetchWorkspace(client, binding.organisation)
            main.execute { workspaceAnswered(binding, outcome) }
        }
    }

    /** Complete controller publication fence; the held-answer calibration targets this whole predicate. */
    private fun isCurrentPublication(binding: PublicationBinding): Boolean = resumed && isCurrentOwnerScope(binding)

    private fun isCurrentOwnerScope(binding: PublicationBinding): Boolean =
        !closed && phase is SessionPhase.SignedIn && !binding.generation.isRetired && generation === binding.generation &&
            readTicket === binding.ticket && targetOrganisation == binding.organisation &&
            core?.requester === binding.requester && !binding.requester.isClosed

    val canActivateProximity: Boolean get() {
        val snapshot = (workspace as? WorkspaceViewState.Loaded)?.snapshot ?: return false
        return !closed && phase is SessionPhase.SignedIn && member is MemberState.Loaded &&
            snapshot.state == WorkspaceState.INITIALISED && snapshot.setup.state == WorkspaceSetupState.READY &&
            snapshot.id != null && core != null && voluntaryProximityController != null &&
            !proximityPreparing && !proximityRebootstrapPending
    }

    private val proximityChannels: List<WorkspaceChannel> get() {
        val snapshot = (workspace as? WorkspaceViewState.Loaded)?.snapshot ?: return emptyList()
        return (snapshot.uncategorisedChannels + snapshot.categories.flatMap { it.channels })
            .filter { it.lifecycle == WorkspaceChannelLifecycle.ACTIVE }
    }
    val proximityTextChannel: WorkspaceChannel? get() = proximityChannels.firstOrNull {
        it.kind == ChannelKind.TEXT && it.name.equals("proximity", ignoreCase = true)
    }

    fun openProximityChannel() {
        requireMain()
        val channel = proximityTextChannel ?: return
        val organisation = (workspace as? WorkspaceViewState.Loaded)?.snapshot?.organisationId ?: return
        openChannel(channel, organisation)
    }

    /** Explicit foreground consent can run with only the broker transport available. */
    fun activateProximity() {
        requireMain()
        val radio = voluntaryProximityController ?: return
        if (proximityRun != null && !radio.isSessionActive && !proximityPreparing && !proximityRebootstrapPending) {
            leaveProximitySession()
        }
        if (!canActivateProximity || !resumed || proximityPreparing || proximityRebootstrapPending || proximityRun != null) return
        val snapshot = (workspace as? WorkspaceViewState.Loaded)?.snapshot ?: return
        val workspaceId = snapshot.id ?: return
        val clients = core ?: return
        val owner = generation ?: return
        val organisation = targetOrganisation ?: return
        val binding = PublicationBinding(owner, readTicket, organisation, clients.requester)
        if (!isCurrentPublication(binding) || snapshot.organisationId != organisation) return
        val ticket = Any()
        proximityTicket = ticket
        val run = ProximityRun(clients.proximity, workspaceId, owner)
        proximityRun = run
        proximityScope = organisation to workspaceId
        proximityPreparing = true
        proximityMessage = null
        proximityDeparture.whenComplete { _, _ ->
            if (run.stopped) { run.finished.complete(Unit); return@whenComplete }
            val task = FutureTask {
                val material = runCatching { fetchProximity(clients.proximity, workspaceId) }.getOrNull()
                main.execute publish@{
                    try {
                        if (run.stopped || proximityTicket !== ticket || !isCurrentPublication(binding)) {
                            run.finished.complete(Unit)
                            return@publish
                        }
                        if (material == null || material.workspaceId != workspaceId) {
                            run.finished.complete(Unit)
                            failProximity(run)
                            return@publish
                        }
                        val seed = ByteArray(32).also(SecureRandom()::nextBytes)
                        try {
                            radio.provisionEpoch(workspaceId, material.scopeTag, material.epoch,
                                material.epochExpiresAtUnixSeconds, material.epochMacKey, seed, clockUnixSeconds())
                            radio.grantForegroundConsent()
                            radio.startVoluntarySession(clockUnixSeconds())
                            run.expiresAt = radio.expiresAtUnixSeconds ?: clockUnixSeconds()
                            val token = radio.activeTokenHex ?: throw ProximityInvalidException()
                            val ttl = run.expiresAt - clockUnixSeconds()
                            val note = radio.statusNote
                            val checkInTask = FutureTask {
                                try {
                                    if (!run.stopped) {
                                        run.checkedIn = true
                                        val receipt = checkInProximity(run.client, workspaceId, token, ttl, note)
                                        run.expiresAt = minOf(run.expiresAt, receipt.expiresAt)
                                    }
                                    main.execute {
                                        if (!run.stopped && proximityRun === run && isCurrentPublication(binding)) {
                                            proximityPreparing = false
                                            radio.constrainSessionExpiry(run.expiresAt, clockUnixSeconds())
                                            if (run.expiresAt <= clockUnixSeconds()) leaveProximitySession()
                                            else pollProximity(run, binding)
                                        }
                                    }
                                } catch (error: Exception) {
                                    if ((error is ProximityInvalidException && error !is ProximityReceiptMalformedException) ||
                                        error is ProximityRefusedException
                                    ) {
                                        run.checkedIn = false
                                    }
                                    main.execute { if (!run.stopped && proximityRun === run) failProximity(run) }
                                } finally { run.finished.complete(Unit) }
                            }
                            workers.execute(checkInTask)
                        } catch (_: Exception) {
                            run.finished.complete(Unit)
                            failProximity(run)
                        } finally { seed.fill(0) }
                    } finally { material?.epochMacKey?.fill(0) }
                }
            }
            workers.execute(task)
        }
    }

    fun completeProximityConsentAndActivate() = activateProximity()

    internal fun activateProximityWithPermissionCheck(launch: (Array<String>) -> Boolean) {
        requireMain()
        val missing = voluntaryProximityController?.refreshPermissionState().orEmpty()
        if (missing.isEmpty() || proximityPermissionsPrompted) {
            activateProximity()
            return
        }
        proximityPermissionsPrompted = true
        requestProximityPermissionFlow(activateAfter = true, launch = launch)
    }

    internal fun requestProximityPermissionFlow(activateAfter: Boolean = false, launch: (Array<String>) -> Boolean) {
        requireMain()
        if (activeProximityConsent != null || !resumed) return
        val wasActive = voluntaryProximityController?.isSessionActive == true
        if (wasActive && !activateAfter) leaveProximitySession()
        val shouldActivate = activateAfter || wasActive
        val request = proximityConsentRequest() ?: run {
            if (shouldActivate) activateProximity()
            return
        }
        if (request.permissions.isEmpty()) {
            if (shouldActivate) completeProximityConsentAndActivate() else request.complete()
            return
        }
        activeProximityConsent = request
        proximityConsentAnswered = false
        activateAfterProximityConsent = shouldActivate
        val launched = runCatching { launch(request.permissions) }.getOrDefault(false)
        if (!launched) {
            cancelProximityPermissionFlow()
            if (shouldActivate) activateProximity()
        }
    }

    internal fun onProximityPermissionResult() {
        requireMain()
        proximityConsentAnswered = activeProximityConsent != null
    }

    internal fun resumeMainActivity() {
        requireMain()
        if (activeProximityConsent?.resumeAfterDialog?.invoke() != true) onForeground()
    }

    internal fun completeProximityPermissionWhenResumed() {
        requireMain()
        if (!proximityConsentAnswered) return
        val request = activeProximityConsent
        val activateAfter = activateAfterProximityConsent
        activeProximityConsent = null
        proximityConsentAnswered = false
        activateAfterProximityConsent = false
        if (activateAfter) {
            if (request != null) completeProximityConsentAndActivate()
        } else {
            request?.complete?.invoke()
        }
    }

    internal fun pauseMainActivity(isChangingConfigurations: Boolean) {
        requireMain()
        if (!isChangingConfigurations && activeProximityConsent?.pauseForDialog?.invoke() != true) onBackground()
    }

    internal fun stopMainActivity(isChangingConfigurations: Boolean) {
        requireMain()
        if (!isChangingConfigurations) {
            cancelProximityPermissionFlow()
            onBackground()
        }
    }

    internal fun destroyMainActivity(isChangingConfigurations: Boolean, presenter: AuthorizationPresenter) {
        requireMain()
        if (!isChangingConfigurations) cancelProximityPermissionFlow()
        detachPresenter(presenter)
    }

    private fun cancelProximityPermissionFlow() {
        activeProximityConsent?.cancel?.invoke()
        activeProximityConsent = null
        proximityConsentAnswered = false
        activateAfterProximityConsent = false
    }

    private fun pollProximity(run: ProximityRun, binding: PublicationBinding) {
        if (run.stopped || proximityRun !== run || !isCurrentPublication(binding)) return
        val radio = voluntaryProximityController ?: return
        if (clockUnixSeconds() >= run.expiresAt) { leaveProximitySession(); return }
        if (proximityPreparing || proximityRebootstrapPending) { scheduleProximityPoll(run, binding); return }
        if (!radio.isSessionActive) { leaveProximitySession(); return }
        val observed = radio.observedTokens
        val task = FutureTask poll@{
            try {
                if (run.stopped) return@poll
                val nearby = nearbyProximity(run.client, run.workspaceId)
                if (run.stopped) return@poll
                val resolved = if (observed.isEmpty()) emptyList() else resolveProximity(run.client, run.workspaceId, observed)
                main.execute {
                    if (!run.stopped && proximityRun === run && isCurrentPublication(binding)) {
                        val now = clockUnixSeconds()
                        radio.mergeBrokerPeers(nearby, now, reconcileRoster = true)
                        if (resolved.isNotEmpty()) radio.mergeBrokerPeers(resolved, now, reconcileRoster = false)
                        if (now >= run.expiresAt) leaveProximitySession()
                        else scheduleProximityPoll(run, binding)
                    }
                }
            } catch (error: Exception) {
                main.execute {
                    if (!run.stopped && proximityRun === run && isCurrentPublication(binding)) {
                        if (error is ProximityRefusedException) failProximity(run)
                        else scheduleProximityPoll(run, binding)
                    }
                }
            }
        }
        workers.execute(task)
    }

    private fun scheduleProximityPoll(run: ProximityRun, binding: PublicationBinding) {
        run.pollTimer?.cancel()
        run.pollTimer = Timer("proximity-poll", true).apply {
            schedule(object : TimerTask() {
                override fun run() { main.execute { pollProximity(run, binding) } }
            }, 8_000L)
        }
    }

    private fun failProximity(run: ProximityRun) {
        if (proximityRun !== run) return
        leaveProximitySession()
        proximityMessage = R.string.proximity_voluntary_bootstrap_unavailable
    }

    private fun stopProximityRun() {
        val run = proximityRun ?: return
        proximityRun = null
        run.stopped = true
        run.pollTimer?.cancel()
        // Finish the in-flight check-in before deciding whether a departure is still timely.
        val previous = proximityDeparture
        proximityDeparture = previous.thenCombine(run.finished) { _, _ -> Unit }.thenApplyAsync({
            if (run.checkedIn && run.expiresAt > clockUnixSeconds()) {
                // The ordinary requester closes immediately at session end. Cleanup retains only this owner.
                val origin = deployment.coreApiOrigin
                if (origin != null) runCatching {
                    CoreRequester(origin, DevelopmentBuild.loopback, run.owner).use { requester ->
                        if (run.expiresAt > clockUnixSeconds()) departProximity(CoreProximityClient(requester), run.workspaceId)
                    }
                }
            }
        }, workers)
    }

    fun leaveProximitySession() {
        requireMain()
        stopProximityRun()
        proximityTicket = Any()
        proximityScope = null
        proximityRebootstrapPending = false
        proximityPreparing = false
        proximityMessage = null
        voluntaryProximityController?.clearProvisioning()
    }

    internal class ProximityConsentRequest(
        val permissions: Array<String>,
        val pauseForDialog: () -> Boolean,
        val resumeAfterDialog: () -> Boolean,
        val cancel: () -> Unit,
        val complete: () -> Unit,
    )

    /** Created only by an explicit consent gesture; permission answers retain this exact owner/scope. */
    internal fun proximityConsentRequest(): ProximityConsentRequest? {
        requireMain()
        val radio = voluntaryProximityController ?: return null
        val snapshot = (workspace as? WorkspaceViewState.Loaded)?.snapshot ?: return null
        val workspaceId = snapshot.id ?: return null
        val owner = generation ?: return null
        val clients = core ?: return null
        val organisation = targetOrganisation ?: return null
        val binding = PublicationBinding(owner, readTicket, organisation, clients.requester)
        if (!isCurrentPublication(binding) || snapshot.organisationId != organisation || proximityPreparing) return null
        val ticket = Any()
        proximityTicket = ticket
        var answered = false
        return ProximityConsentRequest(
            permissions = radio.refreshPermissionState().toTypedArray(),
            pauseForDialog = {
                requireMain()
                val current = !answered && proximityTicket === ticket && isCurrentPublication(binding) &&
                    (workspace as? WorkspaceViewState.Loaded)?.snapshot?.id == workspaceId
                if (current) {
                    // The system permission dialog is visible; no radio capability survives focus loss.
                    proximityPermissionPause = ticket
                    resumed = false
                    _isForeground.value = false
                    activeConversation?.onForegroundChanged(false)
                    radio.onForegroundChanged(false)
                    radio.clearProvisioning()
                    proximityV2Controller.onBackground()
                    inviteCoordinator.dismissSheet(null)
                }
                current
            },
            resumeAfterDialog = {
                requireMain()
                val current = !answered && proximityPermissionPause === ticket && proximityTicket === ticket &&
                    isCurrentOwnerScope(binding) && (workspace as? WorkspaceViewState.Loaded)?.snapshot?.id == workspaceId
                if (current) {
                    proximityPermissionPause = null
                    resumed = true
                    _isForeground.value = true
                    activeConversation?.onForegroundChanged(true)
                    radio.onForegroundChanged(true)
                    proximityV2Controller.onForeground()
                }
                current
            },
            cancel = {
                requireMain()
                if (proximityPermissionPause === ticket) invalidateRead()
                else if (proximityTicket === ticket) {
                    proximityTicket = Any()
                    proximityPreparing = false
                    radio.clearProvisioning()
                }
            },
            complete = complete@{
                requireMain()
                if (answered) return@complete
                answered = true
                if (proximityTicket === ticket && isCurrentPublication(binding) &&
                    (workspace as? WorkspaceViewState.Loaded)?.snapshot?.id == workspaceId) {
                    if (radio.refreshPermissionState().isNotEmpty()) {
                        proximityMessage = R.string.proximity_voluntary_permissions_missing
                    } else {
                        proximityPreparing = true
                        proximityMessage = null
                        workers.execute {
                            val material = runCatching { fetchProximity(clients.proximity, workspaceId) }.getOrNull()
                            main.execute publish@{
                                try {
                                    if (proximityTicket !== ticket || !isCurrentPublication(binding) ||
                                        (workspace as? WorkspaceViewState.Loaded)?.snapshot?.id != workspaceId) return@publish
                                    proximityPreparing = false
                                    if (material == null || material.workspaceId != workspaceId || radio.refreshPermissionState().isNotEmpty()) {
                                        proximityMessage = R.string.proximity_voluntary_bootstrap_unavailable
                                    } else {
                                        val seed = ByteArray(32).also(SecureRandom()::nextBytes)
                                        try {
                                            radio.provisionEpoch(workspaceId, material.scopeTag, material.epoch,
                                                material.epochExpiresAtUnixSeconds, material.epochMacKey, seed,
                                                nowUnixSeconds = clockUnixSeconds())
                                            radio.grantForegroundConsent()
                                            proximityScope = organisation to workspaceId
                                        } catch (_: Exception) {
                                            proximityScope = null
                                            radio.clearProvisioning()
                                            proximityMessage = R.string.proximity_voluntary_bootstrap_unavailable
                                        } finally { seed.fill(0) }
                                    }
                                } finally { material?.epochMacKey?.fill(0) }
                            }
                        }
                    }
                }
            },
        )
    }

    /**
     * Renews an active voluntary proximity session across the 15-minute epoch-lease boundary up to
     * the member's original consent deadline (`deadlineUnixSeconds`), without extending consent or
     * surviving backgrounding, workspace changes, or sign-out.
     */
    private fun rebootstrapProximityUntil(deadlineUnixSeconds: Long) {
        requireMain()
        proximityRebootstrapPending = false
        if (closed || !resumed || proximityPreparing) return
        val nowAtRequest = clockUnixSeconds()
        val effectiveDeadline = minOf(deadlineUnixSeconds, proximityRun?.expiresAt ?: Long.MAX_VALUE)
        if (effectiveDeadline <= nowAtRequest) return
        val radio = voluntaryProximityController ?: return
        val snapshot = (workspace as? WorkspaceViewState.Loaded)?.snapshot ?: return
        val workspaceId = snapshot.id ?: return
        val owner = generation ?: return
        val clients = core ?: return
        val organisation = targetOrganisation ?: return
        val binding = PublicationBinding(owner, readTicket, organisation, clients.requester)
        if (!isCurrentPublication(binding) || snapshot.organisationId != organisation) return
        if (proximityScope != (organisation to workspaceId)) return
        val ticket = Any()
        proximityTicket = ticket
        proximityPreparing = true
        proximityMessage = null
        workers.execute {
            val material = runCatching { fetchProximity(clients.proximity, workspaceId) }.getOrNull()
            main.execute publish@{
                try {
                    if (proximityTicket !== ticket || !isCurrentPublication(binding) ||
                        (workspace as? WorkspaceViewState.Loaded)?.snapshot?.id != workspaceId ||
                        proximityScope != (organisation to workspaceId)
                    ) {
                        return@publish
                    }
                    val now = clockUnixSeconds()
                    if (now >= effectiveDeadline) {
                        proximityPreparing = false
                        if (proximityRun != null) {
                            leaveProximitySession()
                        } else {
                            proximityScope = null
                            radio.clearProvisioning()
                        }
                    } else if (material == null || material.workspaceId != workspaceId) {
                        proximityPreparing = false
                        proximityRun?.let { failProximity(it) } ?: run {
                            proximityScope = null
                            radio.clearProvisioning()
                            proximityMessage = R.string.proximity_voluntary_bootstrap_unavailable
                        }
                    } else {
                        val seed = ByteArray(32).also(SecureRandom()::nextBytes)
                        try {
                            radio.provisionEpoch(
                                workspaceId,
                                material.scopeTag,
                                material.epoch,
                                material.epochExpiresAtUnixSeconds,
                                material.epochMacKey,
                                seed,
                                nowUnixSeconds = now,
                            )
                            radio.grantForegroundConsent()
                            radio.startVoluntarySession(
                                nowUnixSeconds = now,
                                consentExpiresAtUnixSeconds = effectiveDeadline,
                            )
                            val run = proximityRun
                            if (run == null || run.stopped) {
                                proximityPreparing = false
                            } else {
                                val remaining = effectiveDeadline - now
                                run.expiresAt = minOf(run.expiresAt, effectiveDeadline)
                                if (remaining < 60L) {
                                    // Core /checkin enforces ttl_seconds in 60..7200; let the provisioned final tail
                                    // expire at the member's deadline without extending consent or failing.
                                    proximityPreparing = false
                                    radio.constrainSessionExpiry(run.expiresAt, now)
                                    if (run.expiresAt <= clockUnixSeconds()) leaveProximitySession()
                                } else {
                                    val token = radio.activeTokenHex ?: throw ProximityInvalidException()
                                    val note = radio.statusNote
                                    val checkInDone = CompletableFuture<Unit>()
                                    run.finished = checkInDone
                                    val checkInTask = FutureTask {
                                        try {
                                            if (!run.stopped) {
                                                val receipt = checkInProximity(run.client, workspaceId, token, remaining, note)
                                                run.checkedIn = true
                                                run.expiresAt = minOf(effectiveDeadline, receipt.expiresAt)
                                            }
                                            main.execute {
                                                if (!run.stopped && proximityRun === run && isCurrentPublication(binding)) {
                                                    proximityPreparing = false
                                                    radio.constrainSessionExpiry(run.expiresAt, clockUnixSeconds())
                                                    if (run.expiresAt <= clockUnixSeconds()) leaveProximitySession()
                                                }
                                            }
                                        } catch (_: Exception) {
                                            main.execute { if (!run.stopped && proximityRun === run) failProximity(run) }
                                        } finally {
                                            checkInDone.complete(Unit)
                                        }
                                    }
                                    workers.execute(checkInTask)
                                }
                            }
                        } catch (_: Exception) {
                            proximityPreparing = false
                            proximityRun?.let { failProximity(it) } ?: run {
                                proximityScope = null
                                radio.clearProvisioning()
                                proximityMessage = R.string.proximity_voluntary_bootstrap_unavailable
                            }
                        } finally {
                            seed.fill(0)
                        }
                    }
                } finally {
                    material?.epochMacKey?.fill(0)
                }
            }
        }
    }

    private fun workspaceAnswered(binding: PublicationBinding, outcome: WorkspaceOutcome) {
        if (!isCurrentPublication(binding)) return
        loading = false
        val presentation = shellPresentation(member, workspace)
        workspace = when (outcome) {
            is WorkspaceOutcome.Loaded -> if (outcome.workspace.organisationId == binding.organisation)
                WorkspaceViewState.Loaded(outcome.workspace,
                    shellWasVisible = presentation != null && outcome.workspace.state == WorkspaceState.INITIALISED &&
                        outcome.workspace.setup.state != WorkspaceSetupState.READY)
                // A wrong-organisation response fails closed, including the retained shell (R4).
                else WorkspaceViewState.Unavailable(R.string.workspace_invalid_response)
            is WorkspaceOutcome.Unavailable -> {
                val state = WorkspaceViewState.of(outcome.failure) as WorkspaceViewState.Unavailable
                if (outcome.failure == WorkspaceFailure.Forbidden || outcome.failure == WorkspaceFailure.NotFound) state
                else state.copy(presentation = presentation)
            }
            WorkspaceOutcome.SignedOut -> {
                if (service?.isSignedIn == true) WorkspaceViewState.Unavailable(R.string.workspace_service_unavailable, presentation)
                else { leaveEndedSession(); WorkspaceViewState.Hidden }
            }
        }
        if ((workspace as? WorkspaceViewState.Loaded)?.snapshot?.state == WorkspaceState.NOT_INITIALISED) {
            closeChannel()
            disconnectVoiceCallForSessionBoundary()
        }
        val nextWorkspace = (workspace as? WorkspaceViewState.Loaded)?.snapshot
        val nextKey = nextWorkspace?.let { "${it.organisationId}:${it.id}" }
        if (nextKey != null && nextKey != loadedWorkspaceKey) {
            val switchedWorkspace = loadedWorkspaceKey != null
            leaveProximitySession()
            voluntaryProximityController?.updateStatusNote("")
            loadedWorkspaceKey = nextKey
            if (switchedWorkspace) {
                productionInviteController?.close()
                productionInviteController = null
                ensureProductionInviteController()
            }
        }
        if (nextWorkspace != null && nextWorkspace.state == WorkspaceState.INITIALISED &&
            nextWorkspace.setup.state == WorkspaceSetupState.READY) {
            ensureParityControllers(nextWorkspace.organisationId)
            reconcilePushIfPermitted(lastNotificationsPermitted)
        }
        if (outcome is WorkspaceOutcome.Loaded && matrixSessionExchange.isEnabled &&
            workspace is WorkspaceViewState.Loaded) startWorkspaceMessages(outcome.workspace)
        if (outcome is WorkspaceOutcome.Loaded) {
            val loadedChannels = outcome.workspace.uncategorisedChannels + outcome.workspace.categories.flatMap { it.channels }
            for (workspaceChannel in loadedChannels) {
                val scopeKey = "${outcome.workspace.organisationId}:${workspaceChannel.id}"
                val chBoundary = confidentialBoundaryTracker.observeChannelFlag(
                    scopeKey,
                    workspaceChannel.isConfidential,
                )
                if (!chBoundary.permitsPlaintext) {
                    cachedTimelineMessages.remove(scopeKey)
                }
            }
            activeConversation?.let { conversation ->
                if (conversation.scope.isDirectMessage) {
                    val workspaceUnavailable = outcome.workspace.organisationId != conversation.scope.organisationId ||
                        outcome.workspace.state != WorkspaceState.INITIALISED ||
                        outcome.workspace.setup.state != WorkspaceSetupState.READY ||
                        confidentialBoundaryTracker.isProtected(conversation.scope.key)
                    if (workspaceUnavailable) {
                        if (confidentialBoundaryTracker.isProtected(conversation.scope.key)) {
                            cachedTimelineMessages.remove(conversation.scope.key)
                        }
                        closeChannel()
                    }
                    return@let
                }
                val channel = loadedChannels.firstOrNull { it.id == conversation.scope.channelId }
                if (outcome.workspace.organisationId != conversation.scope.organisationId || channel == null || channel.lifecycle != WorkspaceChannelLifecycle.ACTIVE) closeChannel()
                else {
                    val boundary = confidentialBoundaryTracker.observeChannelFlag(
                        conversation.scope.key,
                        channel.isConfidential,
                    )
                    val observedAlg = observedChannelAlgorithms[conversation.scope.key]
                    val unsupportedReason = ConfidentialBoundaryTracker.checkFeatureSupport(
                        isConfidentialOrQuarantined = !boundary.permitsPlaintext,
                        algorithm = observedAlg,
                        requestedFeature = ConfidentialRequestedFeature.MESSAGING,
                    )
                    val wasOrdinary = activeConfidentialConversation == null
                    if ((!boundary.permitsPlaintext || unsupportedReason != null) && wasOrdinary) {
                        // Invariant 1: synchronously revoke plaintext, invalidate fence, and tear down
                        // ordinary conversation BEFORE attempting confidential replacement.
                        cachedTimelineMessages.remove(conversation.scope.key)
                        conversation.updateChannelSecurity(channel.isConfidential)
                        if (boundary is ConfidentialBoundaryState.Quarantined) {
                            conversation.latchQuarantine()
                        }
                        val nextScope = conversation.scope.copy(isConfidential = channel.isConfidential)
                        closeChannel()
                        if (outcome.workspace.state == WorkspaceState.INITIALISED &&
                            outcome.workspace.setup.state == WorkspaceSetupState.READY
                        ) {
                            openConfidentialReplacement(nextScope, boundary)
                        }
                    } else {
                        if (!boundary.permitsPlaintext) {
                            cachedTimelineMessages.remove(conversation.scope.key)
                        }
                        conversation.updateChannelSecurity(channel.isConfidential)
                        if (boundary is ConfidentialBoundaryState.Quarantined) {
                            conversation.latchQuarantine()
                            activeConfidentialConversation?.quarantine(boundary.reason)
                        }
                    }
                }
            }
            // Revalidate active voice call against live workspace confidentiality & lifecycle changes.
            voiceCallSnapshot.takeIf { it.isActive }?.target?.let { activeTarget ->
                if (activeTarget.organisationId == outcome.workspace.organisationId) {
                    val voiceChannel = loadedChannels.firstOrNull { it.id == activeTarget.channelId }
                    when {
                        voiceChannel == null || voiceChannel.lifecycle != WorkspaceChannelLifecycle.ACTIVE ->
                            disconnectVoiceCallForSessionBoundary()
                        isChannelConfidentialOrQuarantined(
                            activeTarget.organisationId,
                            activeTarget.channelId,
                            voiceChannel.isConfidential,
                        ) -> voiceCallSession?.disconnectForConfidentialBoundary(
                            activeTarget.organisationId,
                            activeTarget.channelId,
                        )
                    }
                }
            }
            // Notify Docs observers strictly AFTER ordinary plaintext permissions have been revoked.
            revalidateDocsConfidentiality()
        } else if (
            outcome is WorkspaceOutcome.Unavailable &&
            (outcome.failure == WorkspaceFailure.Forbidden || outcome.failure == WorkspaceFailure.NotFound)
        ) {
            closeChannel()
            resetParityControllers(clearPendingInvite = false)
            clearBlockedMembers()
            ensureProductionInviteController()
            disconnectVoiceCallForSessionBoundary()
        }
        // After everything that may close the workspace, and on every refresh: other devices block people too.
        if (nextWorkspace != null && nextWorkspace.state == WorkspaceState.INITIALISED &&
            nextWorkspace.setup.state == WorkspaceSetupState.READY) {
            ensureBlockedMembers(nextWorkspace.organisationId)?.load()
        }
    }

    /**
     * The session's one requester, handed to every Core client of the session (A2 adds its own here).
     * Null when Core is not configured or its origin is refused.
     */
    fun openChannel(channel: WorkspaceChannel, organisationId: String) {
        requireMain()
        if (closed || requestingAccountDeletion || phase !is SessionPhase.SignedIn || member !is MemberState.Loaded) return
        val snapshot = (workspace as? WorkspaceViewState.Loaded)?.snapshot ?: return
        if (snapshot.organisationId != organisationId || snapshot.state != WorkspaceState.INITIALISED ||
            snapshot.setup.state != WorkspaceSetupState.READY) return
        val visible = snapshot.uncategorisedChannels + snapshot.categories.flatMap { it.channels }
        if (visible.none { it == channel && it.kind == ChannelKind.TEXT && it.lifecycle == WorkspaceChannelLifecycle.ACTIVE }) return
        val scope = ChannelConversationScope.fromChannel(organisationId, channel, snapshot.allowLinkPreviews) ?: return
        val boundary = confidentialBoundaryTracker.observeChannelFlag(scope.key, channel.isConfidential)
        val observedAlg = observedChannelAlgorithms[scope.key]
        val unsupportedReason = ConfidentialBoundaryTracker.checkFeatureSupport(
            isConfidentialOrQuarantined = !boundary.permitsPlaintext,
            algorithm = observedAlg,
            requestedFeature = ConfidentialRequestedFeature.MESSAGING,
        )
        closeChannel()
        if (!boundary.permitsPlaintext || unsupportedReason != null) {
            openConfidentialReplacement(scope, boundary)
            return
        }
        val conversationFence = SessionFence()
        activeSessionFence.registerCancellation { conversationFence.invalidate() }
        val owner = generation ?: return
        val ownerSubject = owner.authenticatedSubject()
        val establishedConversationSession = java.util.concurrent.atomic.AtomicReference<PersistedMatrixSession?>(null)
        val transport = if (conversationTransportFactory != null) {
            conversationTransportFactory.invoke(
                scope,
                core?.requester,
                owner,
                activeMemberOrganisation,
                ownerSubject,
                conversationFence,
            )
        } else {
            buildMatrixTransport(
                scope.organisationId,
                conversationFence,
                onConversationSessionEstablished = { established ->
                    if (!conversationFence.isInvalidated && !owner.isRetired) {
                        establishedConversationSession.set(established)
                    }
                },
            )?.also { activeMatrixTransport = it }
        }
        val ownId = transport?.ownUserId
            ?: ownerSubject?.let { sub ->
                val slug = activeMemberOrganisation?.slug?.lowercase()
                val domain = deployment.coreApiOrigin?.let { MatrixRoomClient.deriveMatrixDomain(it, DevelopmentBuild.loopback) }
                if (slug != null && domain != null) "@$sub:$slug.$domain" else "@me:kodera.local"
            }
            ?: "@me:kodera.local"
        val conversation = ChannelConversationController(
            scope = scope,
            transport = transport,
            ownUserId = ownId,
            mainExecutor = main,
            workerExecutor = workers,
            fence = conversationFence,
            initialForeground = _isForeground.value,
            failedSendStore = failedSendStore,
            onAuthenticatedSync = { roomId, batch ->
                if (!conversationFence.isInvalidated) {
                    nativeCalls?.coordinator?.consumeAuthenticatedSync(batch, roomId)
                    val observedAlg = batch.roomEncryptionAlgorithms[roomId]
                    val sawEncryption = roomId in batch.encryptedRooms || observedAlg != null
                    recordRoomRouteHint(
                        roomId = roomId,
                        hint = PushRoomRouteHint(
                            canonicalIssuer = activeSpaceIssuer,
                            organisationId = scope.organisationId,
                            channelId = scope.channelId,
                            isConfidential = sawEncryption || scope.isConfidential == true ||
                                confidentialBoundaryTracker.isProtected(scope.key),
                            isDirect = false,
                        ),
                    )
                    if (activeConversation?.scope?.key == scope.key) {
                        foregroundConversationTracker.setActiveConversation(
                            canonicalIssuer = activeSpaceIssuer,
                            organisationId = scope.organisationId,
                            channelId = scope.channelId,
                            roomId = roomId,
                        )
                    }
                    if (sawEncryption) {
                        cachedTimelineMessages.remove(scope.key)
                        if (observedAlg != null) {
                            observedChannelAlgorithms[scope.key] = observedAlg
                        }
                        val nextBoundary = confidentialBoundaryTracker.observeRoomState(
                            scope.key,
                            ConfidentialChannelObservation(
                                isConfidential = scope.isConfidential,
                                hasEncryptionState = true,
                                algorithm = observedAlg,
                            ),
                        )
                        // Invariant 1 & 2: immediately tear down ordinary conversation on encryption detection
                        // BEFORE notifying Docs observers so reentrant callbacks never observe active plaintext.
                        val current = activeConversation
                        if (current != null && current.scope.key == scope.key && activeConfidentialConversation == null) {
                            current.updateChannelSecurity(true)
                            if (nextBoundary is ConfidentialBoundaryState.Quarantined) {
                                current.latchQuarantine()
                            }
                            closeChannel()
                            openConfidentialReplacement(scope, nextBoundary)
                        }
                        revalidateDocsConfidentiality()
                        voiceCallSession?.disconnectForConfidentialBoundary(scope.organisationId, scope.channelId)
                    }
                }
            },
            onTransportFailure = { failure ->
                if (!conversationFence.isInvalidated) {
                    nativeCalls?.coordinator?.consumeTransportFailure(failure)
                    if (failure.reason == MatrixClientError.ACCESS_ENDED) {
                        activeConfidentialConversation?.onAccessEnded()
                    }
                }
                if (failure.reason == MatrixClientError.ACCESS_ENDED) clearReportSenderCache()
            },
            onSecurityBoundaryChanged = {
                if (!conversationFence.isInvalidated) nativeCalls?.coordinator?.revoke()
            },
            onMessagesUpdated = { updatedMessages ->
                if (!conversationFence.isInvalidated) {
                    resolveReportSendersForActiveConversation(updatedMessages)
                    if (scope.isConfidential == false && !confidentialBoundaryTracker.isProtected(scope.key)) {
                        cachedTimelineMessages[scope.key] = updatedMessages
                    }
                }
            },
        )
        conversation.hideSenders(hiddenSendersIn(scope.organisationId))
        activeConversationMatrixSession = conversation to establishedConversationSession
        activeConversation = conversation
        blockedMembers?.loadIfFailed()
        val knownRoomId = roomToChannelHints.entries.firstOrNull { (_, hint) ->
            hint.organisationId == scope.organisationId && hint.channelId == scope.channelId &&
                (hint.canonicalIssuer == null || activeSpaceIssuer == null || hint.canonicalIssuer == activeSpaceIssuer)
        }?.key
        foregroundConversationTracker.setActiveConversation(
            organisationId = scope.organisationId,
            channelId = scope.channelId,
            roomId = knownRoomId,
            canonicalIssuer = activeSpaceIssuer,
        )
        channelOpenedPromptSequence++
    }

    /** Opens a Direct Message room (`B6`) scoped by `roomId` with `B5` DM attachment support. */
    fun openDirectRoom(summary: DirectSummary, organisationId: String) {
        requireMain()
        if (closed || requestingAccountDeletion || phase !is SessionPhase.SignedIn || member !is MemberState.Loaded) return
        val snapshot = (workspace as? WorkspaceViewState.Loaded)?.snapshot ?: return
        if (snapshot.organisationId != organisationId || snapshot.state != WorkspaceState.INITIALISED ||
            snapshot.setup.state != WorkspaceSetupState.READY) return
        val scope = ChannelConversationScope.fromDirect(organisationId, summary, snapshot.allowLinkPreviews) ?: return
        if (confidentialBoundaryTracker.isProtected(scope.key)) {
            cachedTimelineMessages.remove(scope.key)
            return
        }
        closeChannel()
        val conversationFence = SessionFence()
        activeSessionFence.registerCancellation { conversationFence.invalidate() }
        val owner = generation ?: return
        val ownerSubject = owner.authenticatedSubject()
        val establishedConversationSession = java.util.concurrent.atomic.AtomicReference<PersistedMatrixSession?>(null)
        val transport = if (conversationTransportFactory != null) {
            conversationTransportFactory.invoke(
                scope,
                core?.requester,
                owner,
                activeMemberOrganisation,
                ownerSubject,
                conversationFence,
            )
        } else {
            buildMatrixTransport(
                scope.organisationId,
                conversationFence,
                onConversationSessionEstablished = { established ->
                    if (!conversationFence.isInvalidated && !owner.isRetired) {
                        establishedConversationSession.set(established)
                    }
                },
            )?.also { activeMatrixTransport = it }
        }
        val ownId = transport?.ownUserId
            ?: ownerSubject?.let { sub ->
                val slug = activeMemberOrganisation?.slug?.lowercase()
                val domain = deployment.coreApiOrigin?.let { MatrixRoomClient.deriveMatrixDomain(it, DevelopmentBuild.loopback) }
                if (slug != null && domain != null) "@$sub:$slug.$domain" else "@me:kodera.local"
            }
            ?: "@me:kodera.local"
        val conversation = ChannelConversationController(
            scope = scope,
            transport = transport,
            ownUserId = ownId,
            mainExecutor = main,
            workerExecutor = workers,
            fence = conversationFence,
            initialForeground = _isForeground.value,
            failedSendStore = failedSendStore,
            onAuthenticatedSync = { roomId, batch ->
                if (!conversationFence.isInvalidated) {
                    val observedAlg = batch.roomEncryptionAlgorithms[roomId]
                    val sawEncryption = roomId in batch.encryptedRooms || observedAlg != null
                    recordRoomRouteHint(
                        roomId = roomId,
                        hint = PushRoomRouteHint(
                            canonicalIssuer = activeSpaceIssuer,
                            organisationId = scope.organisationId,
                            channelId = null,
                            isConfidential = sawEncryption || confidentialBoundaryTracker.isProtected(scope.key),
                            isDirect = true,
                        ),
                    )
                    if (sawEncryption) {
                        cachedTimelineMessages.remove(scope.key)
                        directMessagesController?.markRoomProtected(roomId)
                        if (observedAlg != null) {
                            observedChannelAlgorithms[scope.key] = observedAlg
                        }
                        confidentialBoundaryTracker.observeRoomState(
                            scope.key,
                            ConfidentialChannelObservation(
                                isConfidential = false,
                                hasEncryptionState = true,
                                algorithm = observedAlg,
                            ),
                        )
                        val current = activeConversation
                        if (current != null && current.scope.key == scope.key) {
                            current.updateChannelSecurity(true)
                            current.latchQuarantine()
                            closeChannel()
                        }
                    }
                }
            },
            onTransportFailure = { failure ->
                if (!conversationFence.isInvalidated && failure.reason == MatrixClientError.ACCESS_ENDED) {
                    clearReportSenderCache()
                }
            },
            onMessagesUpdated = { updatedMessages ->
                if (!conversationFence.isInvalidated && !confidentialBoundaryTracker.isProtected(scope.key)) {
                    cachedTimelineMessages[scope.key] = updatedMessages
                }
            },
        )
        conversation.hideSenders(hiddenSendersIn(scope.organisationId))
        activeConversationMatrixSession = conversation to establishedConversationSession
        activeConversation = conversation
        blockedMembers?.loadIfFailed()
        val dmRoomId = scope.directRoomId
        if (dmRoomId != null) {
            recordRoomRouteHint(
                roomId = dmRoomId,
                hint = PushRoomRouteHint(
                    canonicalIssuer = activeSpaceIssuer,
                    organisationId = scope.organisationId,
                    channelId = null,
                    isConfidential = confidentialBoundaryTracker.isProtected(scope.key),
                    isDirect = true,
                ),
            )
        }
        foregroundConversationTracker.setActiveConversation(
            organisationId = scope.organisationId,
            channelId = scope.channelId,
            roomId = dmRoomId,
            canonicalIssuer = activeSpaceIssuer,
        )
        channelOpenedPromptSequence++
    }

    private fun ensureProductionInviteController() {
        if (closed) return
        val existing = productionInviteController
        if (existing != null && existing.isActive) return
        existing?.close()
        productionInviteController = null
        val inviteFence = SessionFence()
        activeSessionFence.registerCancellation { inviteFence.invalidate() }
        productionInviteController = ProductionInviteController(
            clientProvider = { core?.invitations },
            mainExecutor = main,
            workerExecutor = workers,
            fence = inviteFence,
            onWorkspaceJoined = { joinedOrgId ->
                if (!closed && phase is SessionPhase.SignedIn) {
                    pendingInviteTarget = null
                    if (joinedOrgId != null) {
                        if (voiceCallSnapshot.isActive) {
                            val label = knownSpaces.firstOrNull { it.organisationId == joinedOrgId }?.name
                                ?: activeMemberOrganisation?.name
                                ?: joinedOrgId
                            pendingSpaceSwitchConfirmation = PendingSpaceSwitch(
                                targetName = label,
                                activeCallChannelName = voiceCallSnapshot.target?.channelName,
                                action = PendingCallLeaveAction.AcceptInviteWorkspace(joinedOrgId),
                            )
                        } else if (voiceCallTeardownInProgress || voiceCallTeardownUnresolved || hasPendingExternalVoiceTeardown()) {
                            adoptPendingExternalVoiceTeardownOnMain()
                            if (voiceCallTeardownUnresolved && voiceCallTeardownBarrier?.isDone != false) {
                                spaceReauthNotice = R.string.voice_call_error_unavailable
                                return@ProductionInviteController
                            }
                            val barrierTicket = Any().also { spaceSwitchTicket = it }
                            spaceTransitionSeq.incrementAndGet()
                            awaitVoiceCallTeardown { ok ->
                                if (ok && !closed && spaceSwitchTicket === barrierTicket && phase is SessionPhase.SignedIn) {
                                    selectOrganisation(organisationId = joinedOrgId)
                                }
                            }
                        } else {
                            selectOrganisation(organisationId = joinedOrgId)
                        }
                    } else {
                        loadMember(refreshFirst = false)
                    }
                }
            },
        )
    }

    private fun ensureParityControllers(organisationId: String) {
        if (directMessagesController?.organisationId != organisationId) {
            directMessagesController?.close()
            val previousOverview = directOverviewTransport
            directOverviewTransport = null
            if (previousOverview != null) {
                workers.execute { runCatching { previousOverview.close() } }
            }
            val dmFence = SessionFence()
            activeSessionFence.registerCancellation { dmFence.invalidate() }
            directMessagesController = DirectMessagesController(
                organisationId = organisationId,
                transportProvider = {
                    val sharedWorkspace = workspaceMatrixTransport?.takeIf {
                        workspaceMatrixScope?.first == organisationId &&
                            workspaceMatrixScope?.second?.isInvalidated == false
                    }
                    sharedWorkspace ?: directOverviewTransport ?: buildMatrixTransport(organisationId, dmFence)?.also {
                        directOverviewTransport = it
                    }
                },
                fetchDirectory = { orgId ->
                    core?.memberships?.fetch(orgId)
                        ?: io.kodera.android.client.MembershipsOutcome.Unavailable(
                            io.kodera.android.client.MembershipsFailure.ServiceUnavailable
                        )
                },
                mainExecutor = main,
                workerExecutor = workers,
                fence = dmFence,
                onEncryptedRoomsObserved = { encryptedRooms ->
                    for (roomId in encryptedRooms) {
                        val scopeKey = "$organisationId:dm:$roomId"
                        cachedTimelineMessages.remove(scopeKey)
                        directMessagesController?.markRoomProtected(roomId)
                        confidentialBoundaryTracker.observeRoomState(
                            scopeKey,
                            ConfidentialChannelObservation(
                                isConfidential = false,
                                hasEncryptionState = true,
                                algorithm = null,
                            ),
                        )
                        if (activeConversation?.scope?.key == scopeKey) {
                            activeConversation?.updateChannelSecurity(true)
                            activeConversation?.latchQuarantine()
                            closeChannel()
                        }
                    }
                },
            ).also { it.hideSenders(hiddenSendersIn(organisationId)) }
        }
        ensureProductionInviteController()
    }

    private fun resetParityControllers(clearPendingInvite: Boolean = true) {
        directMessagesController?.close()
        directMessagesController = null
        val overview = directOverviewTransport
        directOverviewTransport = null
        if (overview != null) {
            workers.execute { runCatching { overview.close() } }
        }
        productionInviteController?.close()
        productionInviteController = null
        cachedTimelineMessages.clear()
        if (clearPendingInvite) {
            pendingInviteTarget = null
        }
    }

    /** Provisioned call adapters share the selected audio channel's authenticated transport. */
    fun provisionNativeCalls(context: Context, localPartyId: String, resolver: NativeCallResolver, media: LiveKitWebRTCSession) {
        requireMain()
        check(phase is SessionPhase.SignedIn && member is MemberState.Loaded)
        val scope = activeConversation?.scope ?: error("channel unavailable")
        check(
            scope.kind == ChannelKind.AUDIO &&
                activeConversation?.isConfidential == false &&
                activeConversation?.isQuarantined != true &&
                activeConfidentialConversation == null &&
                !confidentialBoundaryTracker.isProtected(scope.key)
        )
        val transport = activeMatrixTransport ?: error("transport unavailable")
        nativeCalls?.stop(); nativeCalls = null
        val coordinator = NativeCallCoordinator(scope.organisationId, localPartyId, resolver, media, transport, clockUnixSeconds)
        val runtime = NativeTelecomRuntime(context.applicationContext, coordinator)
        runtime.start(); nativeCalls = runtime
    }

    /**
     * Joins an ordinary active voice channel using the app-owned [VoiceCallSession].
     * Survives channel switches, tab switches, and backgrounding; refuses confidential channels fail-closed.
     */
    fun enterVoiceChannel(
        channel: WorkspaceChannel,
        organisationId: String,
        microphoneDenied: Boolean = false,
    ) {
        requireMain()
        if (closed || requestingAccountDeletion || phase !is SessionPhase.SignedIn || member !is MemberState.Loaded) return
        adoptPendingExternalVoiceTeardownOnMain()
        if (pendingSpaceTransitionCallbacks > 0 ||
            voiceCallTeardownUnresolved || voiceCallTeardownInProgress || !voiceCallTeardownResultApplied
        ) {
            spaceReauthNotice = R.string.voice_call_error_unavailable
            return
        }
        val snapshot = (workspace as? WorkspaceViewState.Loaded)?.snapshot ?: return
        if (snapshot.organisationId != organisationId || snapshot.state != WorkspaceState.INITIALISED ||
            snapshot.setup.state != WorkspaceSetupState.READY) return
        val visible = snapshot.uncategorisedChannels + snapshot.categories.flatMap { it.channels }
        if (visible.none { it == channel && it.kind == ChannelKind.AUDIO && it.lifecycle == WorkspaceChannelLifecycle.ACTIVE }) return
        val confidential = isChannelConfidentialOrQuarantined(organisationId, channel.id, channel.isConfidential)
        val session = ensureVoiceCallSession() ?: return
        val owner = generation
        val org = activeMemberOrganisation?.takeIf { it.id == organisationId }
        val requester = core?.requester
        if (owner != null && org != null && requester != null) {
            activeVoiceGrantContext = VoiceGrantContext(
                parentFence = activeSessionFence,
                owner = owner,
                organisation = org,
                requester = requester,
                cachedMatrixSession = activeMatrixSession,
            )
        }
        val target = VoiceCallTarget(
            organisationId = organisationId,
            channelId = channel.id,
            channelName = channel.name,
            matrixRoomId = "",
            isConfidential = confidential,
        )
        session.join(
            target = target,
            initialMuted = if (microphoneDenied) true else null,
            initialProblem = if (microphoneDenied) VoiceCallProblem.MICROPHONE_DENIED else null,
        )
    }

    internal val liveKitMediaEngine: LiveKitMediaEngine?
        get() = voiceMediaEngine as? LiveKitMediaEngine

    fun toggleVoiceMute() {
        requireMain()
        voiceCallSession?.toggleMute()
    }

    fun toggleVoiceMuteForCall(callId: String) {
        requireMain()
        voiceCallSession?.toggleMuteForCall(callId)
    }

    fun leaveVoiceChannelForCall(callId: String) {
        requireMain()
        startVoiceCallTeardownBarrier(clearSessionContext = false) { session, done ->
            session.leaveCallAsync(callId, done)
        }
    }

    fun setVoiceCameraEnabled(enabled: Boolean) {
        requireMain()
        voiceCallSession?.setCameraEnabled(enabled)
    }

    fun setVoiceCameraEnabledForCall(
        callId: String,
        callGeneration: Long,
        connectionEpoch: Long,
        enabled: Boolean,
    ) {
        requireMain()
        voiceCallSession?.setCameraEnabledForCall(callId, callGeneration, connectionEpoch, enabled)
    }

    fun reportVoiceCameraDenied() {
        requireMain()
        voiceCallSession?.reportCameraPermissionDenied()
    }

    fun reportVoiceCameraDeniedForCall(
        callId: String,
        callGeneration: Long,
        connectionEpoch: Long,
    ) {
        requireMain()
        voiceCallSession?.reportCameraPermissionDeniedForCall(callId, callGeneration, connectionEpoch)
    }

    /**
     * Handles Activity `onStop`: outside configuration changes, pauses remote video subscriptions
     * when not in Picture-in-Picture and stops local camera capture so pressing Home or dismissing
     * PiP never leaves the camera capturing invisibly in the background.
     */
    fun handleActivityStopped(
        isChangingConfigurations: Boolean,
        isInPictureInPictureMode: Boolean,
    ) {
        requireMain()
        if (isChangingConfigurations) return
        setVoiceVideoSubscriptionsPaused(!isInPictureInPictureMode)
        if (!isInPictureInPictureMode) {
            // Stop local camera unconditionally when backgrounded outside PiP; never gate OFF
            // on a potentially stale UI snapshot epoch.
            voiceCallSession?.setCameraEnabled(false)
        }
    }

    /**
     * Handles exiting Picture-in-Picture mode.
     * On real Android PiP dismissal, `onStop` fires while `isInPictureInPictureMode == true` and
     * `onPictureInPictureModeChanged(false)` fires afterward in `CREATED` (`!isAtLeastStarted`).
     * Returns `true` when the user expanded PiP back to the foreground and the call sheet should open.
     */
    fun handlePipModeExited(isAtLeastStarted: Boolean): Boolean {
        requireMain()
        if (!isAtLeastStarted) {
            handleActivityStopped(isChangingConfigurations = false, isInPictureInPictureMode = false)
            return false
        }
        return voiceCallSnapshot.isActive
    }

    fun flipVoiceCamera() {
        requireMain()
        voiceCallSession?.flipCamera()
    }

    fun pinCallVideo(feedKey: String?) {
        requireMain()
        voiceCallSession?.setPinnedVideo(feedKey)
    }

    fun setVoiceVideoSubscriptionsPaused(paused: Boolean) {
        requireMain()
        voiceCallSession?.setVideoSubscriptionsPaused(paused)
    }

    fun setVoiceAudioRoute(route: VoiceAudioRoute) {
        requireMain()
        voiceCallSession?.setAudioRoute(route)
    }

    fun leaveVoiceChannel() {
        requireMain()
        startVoiceCallTeardownBarrier(clearSessionContext = false) { session, done ->
            session.leaveAsync(done)
        }
    }

    fun dismissVoiceEndedNotice() {
        requireMain()
        voiceCallSession?.dismissEndedState()
    }

    private fun ensureVoiceCallSession(): VoiceCallSession? {
        voiceCallSession?.let { return it }
        val engine = voiceMediaEngine ?: return null
        val provider = voiceGrantProvider ?: VoiceCallGrantProvider { target ->
            resolveAndFetchVoiceGrant(target)
        }
        val session = VoiceCallSession(
            grantProvider = provider,
            mediaEngine = engine,
            systemBridge = voiceSystemCallBridge,
            workerExecutor = workers,
        )
        voiceCallSession = session
        session.onTeardownStarted = { teardownFuture ->
            onVoiceSessionTeardownStarted(teardownFuture)
        }
        VoiceRoomTelecomBridge.pipToggleMuteHandler = { callId -> main.execute { if (!closed) toggleVoiceMuteForCall(callId) } }
        VoiceRoomTelecomBridge.pipLeaveHandler = { callId -> main.execute { if (!closed) leaveVoiceChannelForCall(callId) } }
        voiceCallObserver = session.observe {
            val publishLatest = {
                if (!closed && voiceCallSession === session) {
                    val latest = session.snapshot()
                    if (latest.seq >= voiceCallAppliedSeq) {
                        voiceCallAppliedSeq = latest.seq
                        voiceCallSnapshot = latest
                    }
                }
            }
            if (onMainThread()) {
                publishLatest()
            } else {
                main.execute(publishLatest)
            }
        }
        return session
    }

    private fun resolveAndFetchVoiceGrant(target: VoiceCallTarget): RoomAccessOutcome {
        val ctx = activeVoiceGrantContext
            ?: return RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated)
        val parentFence = ctx.parentFence
        if (parentFence.isInvalidated || ctx.owner.isRetired || closed) {
            return RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated)
        }
        if (target.isConfidential || isChannelConfidentialOrQuarantined(target.organisationId, target.channelId, null)) {
            return RoomAccessOutcome.Failed(RoomAccessFailure.ConfidentialVoiceUnavailable)
        }
        if (ctx.organisation.id != target.organisationId) {
            return RoomAccessOutcome.Failed(RoomAccessFailure.Forbidden)
        }

        // P1 #3: Dedicated child fence linked to parentFence — closing the short-lived MatrixRoomClient
        // invalidates ONLY this child fence, NEVER the shared activeSessionFence!
        val voiceFence = SessionFence()
        val parentCancelToken = parentFence.registerCancellation { voiceFence.invalidate() }
        val isOwnerActive = { !voiceFence.isInvalidated && !parentFence.isInvalidated && !ctx.owner.isRetired && !closed }

        try {
            val expectedDomain = deployment.coreApiOrigin?.let { origin ->
                MatrixRoomClient.deriveMatrixDomain(origin, DevelopmentBuild.loopback)
            }?.lowercase()
            val expectedAccount = vaultAccount(ctx.organisation, ctx.owner)

            fun matchesBoundSession(candidate: PersistedMatrixSession): Boolean {
                // Fail closed when expected domain or vault account binding cannot be resolved.
                val domain = expectedDomain ?: return false
                val account = expectedAccount ?: return false
                val host = candidate.serverName.lowercase()
                val domainOk = host == domain || host.endsWith(".$domain")
                val accountOk = candidate.userId == account.userId && candidate.serverName == account.serverName
                return domainOk && accountOk
            }

            val sessionRef = java.util.concurrent.atomic.AtomicReference<PersistedMatrixSession?>(
                (activeMatrixSession ?: ctx.cachedMatrixSession)?.takeIf(::matchesBoundSession)
            )
            var resolvedRoomId = target.matrixRoomId

            fun publishMatrixSessionOnMain(established: PersistedMatrixSession) {
                main.execute {
                    if (!closed && generation === ctx.owner && !parentFence.isInvalidated && !ctx.owner.isRetired) {
                        activeMatrixSession = established
                    }
                }
            }

            // Load sealed Matrix session from vault if not yet in memory.
            val vault = rustSessionVault
            val binding = vaultBinding(ctx.organisation, ctx.owner)
            if (sessionRef.get() == null && vault != null && binding != null) {
                runCatching {
                    vault.open(binding, isOwnerActive)
                        ?.session?.let { persistedSession(it, binding.account) }
                }.getOrNull()?.takeIf(::matchesBoundSession)?.let { restored ->
                    sessionRef.set(restored)
                    publishMatrixSessionOnMain(restored)
                }
            }

            // If still no Matrix session, bootstrap via MatrixChannelConversationTransport (handles SSO/exchange).
            // Use a SEPARATE child bootstrapFence so closing bootstrapTransport NEVER invalidates voiceFence!
            if (sessionRef.get() == null) {
                val bootstrapFence = SessionFence()
                val bootstrapCancelToken = parentFence.registerCancellation { bootstrapFence.invalidate() }
                try {
                    val bootstrapTransport = buildMatrixTransport(
                        organisationId = target.organisationId,
                        conversationFence = bootstrapFence,
                        recordActiveSession = false,
                        onConversationSessionEstablished = { established ->
                            if (isOwnerActive()) {
                                sessionRef.set(established)
                                publishMatrixSessionOnMain(established)
                            }
                        },
                    ) ?: return RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated)
                    try {
                        val bootstrapped = bootstrapTransport.asMemberAction {
                            bootstrapTransport.bootstrapRoom(target.organisationId, target.channelId, bootstrapFence)
                        }
                        if (resolvedRoomId.isEmpty()) resolvedRoomId = bootstrapped.roomId
                    } catch (error: MatrixClientException) {
                        return mapMatrixErrorToRoomAccess(error.reason)
                    } finally {
                        runCatching { bootstrapTransport.close() }
                    }
                } finally {
                    parentFence.unregisterCancellation(bootstrapCancelToken)
                    bootstrapFence.invalidate()
                }
            }

            val initialSession = sessionRef.get()
                ?: return RoomAccessOutcome.Failed(RoomAccessFailure.Unauthenticated)

            val matrixClient = MatrixRoomClient(
                coreRequester = ctx.requester,
                loopback = DevelopmentBuild.loopback,
                fence = voiceFence,
                httpStub = matrixHttpStub,
                ssoCallbackUri = DevelopmentBuild.matrixSsoCallbackUri,
            )
            val accessClient = RoomAccessClient(
                loopback = DevelopmentBuild.loopback,
                fence = voiceFence,
                httpStub = matrixHttpStub,
            ).also { voiceRoomAccessClient = it }

            return try {
                val tokenProvider = object : MatrixAccessTokenProvider {
                    override fun currentAccessToken(): String = sessionRef.get()?.accessToken ?: initialSession.accessToken

                    override fun refreshAccessToken(staleToken: String): String? {
                        if (!isOwnerActive()) return null
                        val current = sessionRef.get() ?: return null
                        val refresh = current.refreshToken ?: return null
                        val (newAccess, newRefresh) = matrixClient.refreshSession(current.homeserverOrigin, refresh)
                        val updated = current.copy(accessToken = newAccess, refreshToken = newRefresh ?: current.refreshToken)
                        // Fail closed if a vault is configured and binding cannot be resolved or sealing fails:
                        // never publish or adopt unsealed rotated credentials!
                        if (vault != null) {
                            val resolvedBinding = binding
                                ?: throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
                            val vaultReadFailed = java.util.concurrent.atomic.AtomicBoolean(false)
                            val sealed = sealAfterRetirements(vault, resolvedBinding) {
                                sealIntoVault(vault, updated.encodeVaultBytes(), resolvedBinding, isOwnerActive, vaultReadFailed)
                            }
                            if (!sealed || vaultReadFailed.get()) {
                                throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
                            }
                        }
                        sessionRef.set(updated)
                        publishMatrixSessionOnMain(updated)
                        return newAccess
                    }
                }

                if (resolvedRoomId.isEmpty()) {
                    val roomIdObj = try {
                        matrixClient.resolveChannelRoomId(
                            homeserverOrigin = initialSession.homeserverOrigin,
                            matrixAccessToken = tokenProvider.currentAccessToken(),
                            channelId = target.channelId,
                            serverName = initialSession.serverName,
                            extraFence = voiceFence,
                        )
                    } catch (error: MatrixClientException) {
                        if (error.reason == MatrixClientError.UNAUTHORIZED) {
                            val refreshed = tokenProvider.refreshAccessToken(tokenProvider.currentAccessToken())
                                ?: throw error
                            matrixClient.resolveChannelRoomId(
                                homeserverOrigin = initialSession.homeserverOrigin,
                                matrixAccessToken = refreshed,
                                channelId = target.channelId,
                                serverName = initialSession.serverName,
                                extraFence = voiceFence,
                            )
                        } else {
                            throw error
                        }
                    }
                    resolvedRoomId = roomIdObj.rawValue
                    runCatching {
                        matrixClient.joinRoom(
                            initialSession.homeserverOrigin,
                            tokenProvider.currentAccessToken(),
                            resolvedRoomId,
                        )
                    }
                }

                accessClient.fetchGrant(
                    homeserverOrigin = initialSession.homeserverOrigin,
                    tokenProvider = tokenProvider,
                    roomId = resolvedRoomId,
                    serverName = initialSession.serverName,
                )
            } catch (error: MatrixClientException) {
                mapMatrixErrorToRoomAccess(error.reason)
            } finally {
                runCatching { matrixClient.close() }
                runCatching { accessClient.close() }
                if (voiceRoomAccessClient === accessClient) voiceRoomAccessClient = null
            }
        } finally {
            parentFence.unregisterCancellation(parentCancelToken)
            voiceFence.invalidate()
        }
    }

    private fun mapMatrixErrorToRoomAccess(reason: MatrixClientError): RoomAccessOutcome =
        RoomAccessOutcome.Failed(
            when (reason) {
                MatrixClientError.PLAINTEXT_FORBIDDEN -> RoomAccessFailure.ConfidentialVoiceUnavailable
                MatrixClientError.UNAUTHORIZED,
                MatrixClientError.SIGNED_OUT,
                MatrixClientError.ACCESS_ENDED,
                MatrixClientError.OPEN_MESSAGES_REQUIRED,
                MatrixClientError.SSO_CALLBACK_UNAVAILABLE,
                -> RoomAccessFailure.Unauthenticated
                MatrixClientError.FORBIDDEN,
                MatrixClientError.NOT_FOUND,
                -> RoomAccessFailure.Forbidden
                MatrixClientError.RATE_LIMITED -> RoomAccessFailure.RateLimited(null)
                MatrixClientError.TRANSPORT,
                MatrixClientError.NETWORK,
                -> RoomAccessFailure.Network
                else -> RoomAccessFailure.Unavailable
            }
        )

    private fun disconnectVoiceCallForSessionBoundary() {
        activeVoiceGrantContext = null
        voiceCallSession?.disconnectForSessionEnd()
        runCatching { voiceRoomAccessClient?.close() }
        voiceRoomAccessClient = null
        val latest = voiceCallSession?.snapshot() ?: VoiceCallSnapshot()
        if (latest.seq >= voiceCallAppliedSeq) {
            voiceCallAppliedSeq = latest.seq
        }
        voiceCallSnapshot = VoiceCallSnapshot(seq = voiceCallAppliedSeq)
    }

    /**
     * Disconnects the active voice/video call and invokes [onComplete] on the main thread ONLY
     * AFTER serial media teardown (camera off + LiveKit disconnect + Telecom/FGS end) completes.
     * Tracks [voiceCallTeardownInProgress] and [voiceCallTeardownUnresolved] independently of
     * [voiceCallSnapshot] so a timeout, exception, or rejected executor NEVER fails open on a
     * subsequent switch until real media cleanup completes cleanly.
     */
    private fun disconnectVoiceCallWithBarrier(onComplete: (Boolean) -> Unit) {
        startVoiceCallTeardownBarrier(clearSessionContext = true, onComplete = onComplete) { session, done ->
            session.disconnectForSessionEndAsync(done)
            true
        }
    }

    private fun hasPendingExternalVoiceTeardown(): Boolean {
        val ext = pendingExternalVoiceTeardown ?: return false
        return !ext.isDone || ext.getNow(false) != true
    }

    private fun onVoiceSessionTeardownStarted(teardownFuture: CompletableFuture<Boolean>) {
        if (onMainThread() && registeringManagedVoiceTeardown) return
        pendingExternalVoiceTeardown = teardownFuture
        if (onMainThread()) {
            if (!closed) adoptExternalVoiceTeardownBarrierOnMain(teardownFuture)
        } else {
            runCatching {
                main.execute {
                    if (!closed) adoptExternalVoiceTeardownBarrierOnMain(teardownFuture)
                }
            }
        }
    }

    private fun adoptPendingExternalVoiceTeardownOnMain() {
        val ext = pendingExternalVoiceTeardown ?: return
        adoptExternalVoiceTeardownBarrierOnMain(ext)
    }

    private fun adoptExternalVoiceTeardownBarrierOnMain(teardownFuture: CompletableFuture<Boolean>) {
        if (voiceCallTeardownBarrier === teardownFuture) return
        val existingBarrier = voiceCallTeardownBarrier
        if (existingBarrier != null && (!existingBarrier.isDone || !voiceCallTeardownResultApplied)) {
            if (existingBarrier.isDone && existingBarrier.getNow(false) != true) {
                voiceCallTeardownUnresolved = true
                voiceCallTeardownInProgress = true
                spaceReauthNotice = R.string.voice_call_error_unavailable
            }
            return
        }
        if (voiceCallTeardownUnresolved) {
            spaceReauthNotice = R.string.voice_call_error_unavailable
            return
        }
        if (teardownFuture.isDone && teardownFuture.getNow(false) == true) {
            if (pendingExternalVoiceTeardown === teardownFuture) pendingExternalVoiceTeardown = null
            return
        }
        voiceCallTeardownInProgress = true
        voiceCallTeardownResultApplied = false
        voiceCallTeardownBarrier = teardownFuture
        val timeoutMs = voiceCallTeardownTimeoutMillis
        if (timeoutMs > 0L) {
            voiceCallTeardownTimeout?.cancel()
            voiceCallTeardownTimeout = Timer("voice-teardown-timeout", true).apply {
                schedule(object : TimerTask() {
                    override fun run() {
                        if (!teardownFuture.isDone) {
                            runCatching {
                                main.execute {
                                    if (!closed && voiceCallTeardownBarrier === teardownFuture && !teardownFuture.isDone) {
                                        voiceCallTeardownUnresolved = true
                                        spaceReauthNotice = R.string.voice_call_error_unavailable
                                        settleVoiceCallTeardownWaitersOnMain(false)
                                    }
                                }
                            }
                        }
                    }
                }, timeoutMs)
            }
        }
        teardownFuture.whenComplete { succeeded, _ ->
            runCatching {
                main.execute {
                    val ok = succeeded == true
                    if (pendingExternalVoiceTeardown === teardownFuture && ok) {
                        pendingExternalVoiceTeardown = null
                    }
                    if (voiceCallTeardownBarrier === teardownFuture) {
                        voiceCallTeardownTimeout?.cancel()
                        voiceCallTeardownTimeout = null
                        voiceCallTeardownResultApplied = true
                        if (ok) {
                            voiceCallTeardownBarrier = null
                            voiceCallTeardownInProgress = false
                            voiceCallTeardownUnresolved = false
                        } else {
                            voiceCallTeardownUnresolved = true
                            voiceCallTeardownInProgress = true
                        }
                    }
                    if (!closed && !ok) {
                        spaceReauthNotice = R.string.voice_call_error_unavailable
                    }
                    if (!closed) {
                        settleVoiceCallTeardownWaitersOnMain(ok)
                    }
                }
            }
        }
    }

    /**
     * Shared async teardown barrier used by `LeaveCallGuard` switches, explicit [leaveVoiceChannel],
     * PiP [leaveVoiceChannelForCall], and system-originated hang-ups so every leave path awaits real
     * camera/LiveKit/Telecom teardown completion and latches failures fail-closed.
     */
    private fun startVoiceCallTeardownBarrier(
        clearSessionContext: Boolean,
        onComplete: ((Boolean) -> Unit)? = null,
        startTeardown: (VoiceCallSession, (Boolean) -> Unit) -> Boolean,
    ) {
        adoptPendingExternalVoiceTeardownOnMain()
        if (clearSessionContext) {
            activeVoiceGrantContext = null
            runCatching { voiceRoomAccessClient?.close() }
            voiceRoomAccessClient = null
        }
        val existingBarrier = voiceCallTeardownBarrier
        if (existingBarrier != null && (!existingBarrier.isDone || !voiceCallTeardownResultApplied)) {
            if (existingBarrier.isDone && existingBarrier.getNow(false) != true) {
                // Previous barrier already completed FALSE on mediaExecutor before its main-thread
                // callback ran: latch unresolved immediately and NEVER overwrite the barrier!
                voiceCallTeardownUnresolved = true
                voiceCallTeardownInProgress = true
                spaceReauthNotice = R.string.voice_call_error_unavailable
                onComplete?.invoke(false)
                return
            }
            if (onComplete != null) awaitVoiceCallTeardown(onComplete)
            return
        }
        if (voiceCallTeardownUnresolved) {
            // A previous media teardown already failed (or threw/rejected) and has not been
            // confirmed clean: never overwrite or clear the unresolved obligation with a new barrier!
            spaceReauthNotice = R.string.voice_call_error_unavailable
            onComplete?.invoke(false)
            return
        }
        val session = voiceCallSession
        if (session == null) {
            voiceCallTeardownInProgress = voiceCallTeardownUnresolved
            voiceCallTeardownBarrier = null
            voiceCallTeardownResultApplied = true
            if (clearSessionContext) {
                voiceCallSnapshot = VoiceCallSnapshot(seq = voiceCallAppliedSeq)
            }
            onComplete?.invoke(!voiceCallTeardownUnresolved)
            return
        }
        val barrier = CompletableFuture<Boolean>()
        if (onComplete != null) {
            voiceCallTeardownWaiters += onComplete
        }
        voiceCallTeardownInProgress = true
        voiceCallTeardownResultApplied = false
        voiceCallTeardownBarrier = barrier
        val timeoutMs = voiceCallTeardownTimeoutMillis
        if (timeoutMs > 0L) {
            voiceCallTeardownTimeout?.cancel()
            voiceCallTeardownTimeout = Timer("voice-teardown-timeout", true).apply {
                schedule(object : TimerTask() {
                    override fun run() {
                        // Arbitrate timeout vs normal completion strictly on the main thread
                        // (never claim settlement on the timer thread) so callers receive
                        // guaranteed exactly-once delivery and can never strand in Restoring.
                        if (!barrier.isDone) {
                            runCatching {
                                main.execute {
                                    if (!closed && voiceCallTeardownBarrier === barrier && !barrier.isDone) {
                                        voiceCallTeardownUnresolved = true
                                        spaceReauthNotice = R.string.voice_call_error_unavailable
                                        settleVoiceCallTeardownWaitersOnMain(false)
                                    }
                                }
                            }
                        }
                    }
                }, timeoutMs)
            }
        }
        barrier.whenComplete { succeeded, _ ->
            runCatching {
                main.execute {
                    val ok = succeeded == true
                    if (voiceCallTeardownBarrier === barrier) {
                        voiceCallTeardownTimeout?.cancel()
                        voiceCallTeardownTimeout = null
                        voiceCallTeardownResultApplied = true
                        if (ok) {
                            voiceCallTeardownBarrier = null
                            voiceCallTeardownInProgress = false
                            voiceCallTeardownUnresolved = false
                        } else {
                            // Teardown threw or mediaExecutor rejected: keep guard CLOSED (never fail open).
                            voiceCallTeardownUnresolved = true
                            voiceCallTeardownInProgress = true
                        }
                    }
                    val latest = voiceCallSession?.snapshot() ?: VoiceCallSnapshot()
                    if (latest.seq >= voiceCallAppliedSeq) {
                        voiceCallAppliedSeq = latest.seq
                    }
                    voiceCallSnapshot = if (clearSessionContext) {
                        VoiceCallSnapshot(seq = voiceCallAppliedSeq)
                    } else {
                        latest
                    }
                    if (!closed) {
                        if (!ok) spaceReauthNotice = R.string.voice_call_error_unavailable
                        settleVoiceCallTeardownWaitersOnMain(ok)
                    }
                }
            }
        }
        val started = try {
            registeringManagedVoiceTeardown = true
            startTeardown(session) { completedCleanly ->
                barrier.complete(completedCleanly)
            }
        } finally {
            registeringManagedVoiceTeardown = false
        }
        if (!started && !barrier.isDone) {
            voiceCallTeardownTimeout?.cancel()
            voiceCallTeardownTimeout = null
            if (voiceCallTeardownBarrier === barrier) {
                voiceCallTeardownBarrier = null
                voiceCallTeardownResultApplied = true
                voiceCallTeardownInProgress = voiceCallTeardownUnresolved
            }
            settleVoiceCallTeardownWaitersOnMain(!voiceCallTeardownUnresolved)
            return
        }
        if (!barrier.isDone) {
            val latest = session.snapshot()
            if (latest.seq >= voiceCallAppliedSeq) {
                voiceCallAppliedSeq = latest.seq
            }
            voiceCallSnapshot = if (clearSessionContext) {
                VoiceCallSnapshot(seq = voiceCallAppliedSeq)
            } else {
                latest
            }
        }
    }

    private fun awaitVoiceCallTeardown(onComplete: (Boolean) -> Unit) {
        val barrier = voiceCallTeardownBarrier
        if (barrier == null) {
            onComplete(!voiceCallTeardownUnresolved)
            return
        }
        if (barrier.isDone) {
            onComplete(barrier.getNow(false) == true && !voiceCallTeardownUnresolved)
            return
        }
        voiceCallTeardownWaiters += onComplete
    }

    /** Returns true when a channel is confidential or sticky-quarantined in this session. */
    fun isChannelConfidentialOrQuarantined(
        organisationId: String,
        channelId: String,
        isConfidential: Boolean?,
    ): Boolean {
        val key = "$organisationId:$channelId"
        return isConfidential == true || confidentialBoundaryTracker.isProtected(key)
    }

    /** Clean refusal per D-G5 / KDE1: Pages are never opened on confidential, unknown, or quarantined channels. */
    fun refusePagesIfConfidential(
        docsScope: DocsWorkspaceScope,
        isConfidential: Boolean? = null,
    ): ConfidentialUnsupportedReason? {
        val resolvedFlag = resolveChannelConfidentialityForPages(docsScope, isConfidential)
        val nonPlaintext = resolvedFlag != false ||
            confidentialBoundaryTracker.isProtected("${docsScope.organisationId}:${docsScope.channelId}")
        return ConfidentialBoundaryTracker.checkFeatureSupport(
            isConfidentialOrQuarantined = nonPlaintext,
            requestedFeature = ConfidentialRequestedFeature.PAGES_DOCUMENT,
        )
    }

    /**
     * Opens a Docs controller strictly bound to [docsScope]. Refuses confidential, unknown, or
     * quarantined channels and revalidates live on every scope switch and preview start.
     */
    fun createDocsControllerForChannel(
        docsScope: DocsWorkspaceScope,
        isConfidential: Boolean? = null,
    ): DocsWorkspaceController? {
        if (refusePagesIfConfidential(docsScope, isConfidential) != null) {
            return null
        }
        return DocsWorkspaceController(
            scope = docsScope,
            isConfidentialChannel = false,
            isScopeConfidential = { target ->
                refusePagesIfConfidential(target) != null
            },
        ).also { controller ->
            synchronized(activeDocsControllers) {
                activeDocsControllers.add(controller)
            }
        }
    }

    private fun revalidateDocsConfidentiality() {
        val snapshot = synchronized(activeDocsControllers) { activeDocsControllers.toList() }
        snapshot.forEach { runCatching { it.revalidateConfidentiality() } }
    }

    private fun stopAllDocsControllers() {
        val snapshot = synchronized(activeDocsControllers) {
            activeDocsControllers.toList().also { activeDocsControllers.clear() }
        }
        snapshot.forEach { runCatching { it.stop() } }
    }

    private fun resolveChannelConfidentialityForPages(
        docsScope: DocsWorkspaceScope,
        explicitFlag: Boolean?,
    ): Boolean? {
        if (explicitFlag == true) return true
        val snapshot = (workspace as? WorkspaceViewState.Loaded)?.snapshot
        val loadedChannel = if (snapshot != null && snapshot.organisationId == docsScope.organisationId) {
            (snapshot.uncategorisedChannels + snapshot.categories.flatMap { it.channels })
                .firstOrNull { it.id == docsScope.channelId }
        } else {
            null
        }
        return when {
            loadedChannel != null -> loadedChannel.isConfidential
            else -> explicitFlag
        }
    }

    private fun openConfidentialReplacement(
        scope: ChannelConversationScope,
        boundary: ConfidentialBoundaryState,
    ) {
        val conversationFence = SessionFence()
        activeSessionFence.registerCancellation { conversationFence.invalidate() }
        val observedAlgorithm = observedChannelAlgorithms[scope.key]
        val unsupportedReason = ConfidentialBoundaryTracker.checkFeatureSupport(
            isConfidentialOrQuarantined = !boundary.permitsPlaintext,
            algorithm = observedAlgorithm,
            requestedFeature = ConfidentialRequestedFeature.MESSAGING,
        )
        val confidentialController = if (boundary is ConfidentialBoundaryState.Quarantined ||
            boundary == ConfidentialBoundaryState.Unknown ||
            unsupportedReason != null
        ) {
            ConfidentialConversationController.createDefault(
                scope = scope,
                boundary = boundary,
                boundaryTracker = confidentialBoundaryTracker,
                fence = conversationFence,
                mainExecutor = main,
                workerExecutor = workers,
                unsupportedReason = unsupportedReason,
            )
        } else {
            confidentialConversationFactory?.invoke(
                scope,
                conversationFence,
                confidentialBoundaryTracker,
            ) ?: ConfidentialConversationController.createDefault(
                scope = scope,
                boundary = boundary,
                boundaryTracker = confidentialBoundaryTracker,
                fence = conversationFence,
                mainExecutor = main,
                workerExecutor = workers,
            )
        }
        activeConfidentialConversation = confidentialController
        val wrapper = ChannelConversationController(
            scope = scope,
            transport = null,
            ownUserId = "@me:kodera.local",
            mainExecutor = main,
            workerExecutor = workers,
            fence = conversationFence,
            initialForeground = _isForeground.value,
            failedSendStore = failedSendStore,
        )
        if (boundary is ConfidentialBoundaryState.Quarantined) {
            wrapper.latchQuarantine()
        }
        activeConversation = wrapper
        foregroundConversationTracker.setActiveConversation(
            organisationId = scope.organisationId,
            channelId = scope.channelId,
            roomId = null,
            canonicalIssuer = activeSpaceIssuer,
        )
        channelOpenedPromptSequence++
    }

    fun closeChannel() {
        requireMain()
        foregroundConversationTracker.setActiveConversation(null, null, null, null)
        clearReportSenderCache()
        nativeCalls?.stop(); nativeCalls = null
        activeConversationMatrixSession?.second?.set(null)
        activeConversationMatrixSession = null
        activeConfidentialConversation?.wipeAndClose()
        activeConfidentialConversation = null
        activeConversation?.clear()
        activeConversation = null
        val matrixToClose = activeMatrixTransport
        activeMatrixTransport = null
        if (matrixToClose != null) {
            workers.execute { runCatching { matrixToClose.close() } }
        }
    }

    /** Registers a payload-free wakeup endpoint (`endpoint`, `p256dh`, `auth`) on Core for the active session. */
    fun registerPushWakeup(
        deviceId: String,
        endpoint: String,
        p256dh: String,
        auth: String,
        onComplete: ((Boolean) -> Unit)? = null,
    ) {
        requireMain()
        if (closed || phase !is SessionPhase.SignedIn) {
            onComplete?.invoke(false)
            return
        }
        val owner = generation ?: run { onComplete?.invoke(false); return }
        val clients = core ?: run { onComplete?.invoke(false); return }
        val fenceSnapshot = activeSessionFence
        workers.execute {
            if (fenceSnapshot.isInvalidated || owner.isRetired) {
                main.execute { onComplete?.invoke(false) }
                return@execute
            }
            val succeeded = runCatching {
                registerPush(clients.pushWakeup, deviceId, endpoint, p256dh, auth)
            }.isSuccess
            val committed = succeeded && persistPushDeviceId(deviceId, owner, fenceSnapshot)
            main.execute { onComplete?.invoke(committed) }
        }
    }

    /** Admits a zero-payload wakeup envelope (`kodera-rs` schema) and triggers a fenced sync if a conversation is open. */
    fun handleIncomingPushWakeup(rawPayload: ByteArray): Boolean {
        requireMain()
        if (closed || phase !is SessionPhase.SignedIn) return false
        val orgId = activeMemberOrganisation?.id ?: targetOrganisation ?: return false
        val envelope = runCatching { ZeroPayloadWakeupEnvelope.admit(rawPayload) }.getOrNull() ?: return false
        if (envelope.organisationId != orgId) return false
        activeConversation?.refreshAutomatically()
        return true
    }

    /** Checks whether `POST_NOTIFICATIONS` should be prompted on API 33+ after a channel opens. */
    internal fun shouldPromptNotificationPermission(sdkInt: Int, isGranted: Boolean): Boolean =
        notificationPermissionPolicy?.shouldPromptOnChannelOpen(sdkInt, isGranted) == true

    internal fun markNotificationPermissionPromptLaunched() {
        notificationPermissionPolicy?.markPromptLaunched()
    }

    /** Clears transient in-flight permission dialog tracking on Activity creation. */
    internal fun resetNotificationPermissionPromptInFlight() {
        notificationPermissionPolicy?.resetPromptInFlight()
    }

    /** Returns the per-install HMAC key for authenticating tap intents, or null if not yet initialized. */
    internal fun pushTapHmacKey(): ByteArray? = pushStateStore?.existingTapHmacKey()

    internal fun onNotificationPermissionResult(granted: Boolean) {
        notificationPermissionPolicy?.onPermissionResult(granted)
        if (granted) {
            pushNotificationDisplayer?.ensureChannel()
            reconcilePushIfPermitted(notificationsPermitted = true)
        }
    }

    private fun persistPendingEndpointDuringRestore(registration: PushEndpointRegistration) {
        val stateStore = pushStateStore ?: return
        pushQueue.execute {
            runCatching {
                stateStore.update { prev ->
                    prev.copy(
                        pendingTransport = registration.transport.wireValue,
                        pendingEndpoint = registration.pushkey,
                        pendingUnregister = false,
                        activeAppId = registration.appId,
                    )
                }
            }
        }
    }

    private fun persistPendingUnregisterDuringRestore() {
        val stateStore = pushStateStore ?: return
        pushQueue.execute {
            runCatching {
                stateStore.update { prev ->
                    prev.copy(
                        pendingTransport = null,
                        pendingEndpoint = null,
                        pendingUnregister = true,
                    )
                }
            }
        }
    }

    /**
     * Decoupled, idempotent push reconciliation executed on reaching `SignedIn`, after space switches,
     * on foreground return, and when `POST_NOTIFICATIONS` is already granted (or on API 26–32).
     * Reconciles cold/restoring `pendingEndpoint` and `pendingUnregister` transitions durably.
     */
    fun reconcilePushIfPermitted(
        notificationsPermitted: Boolean,
        onComplete: ((Boolean) -> Unit)? = null,
    ) {
        requireMain()
        if (closed || phase !is SessionPhase.SignedIn) {
            onComplete?.invoke(false)
            return
        }
        if (notificationsPermitted) {
            lastNotificationsPermitted = true
            pushNotificationDisplayer?.ensureChannel()
        }
        if (pushStateStore == null && pushCleanupStore == null && pushTransport == null && activePushRegistration == null) {
            onComplete?.invoke(true)
            return
        }
        val owner = generation ?: run { onComplete?.invoke(false); return }
        val clients = core ?: run { onComplete?.invoke(false); return }
        val coreOrigin = deployment.coreApiOrigin ?: run { onComplete?.invoke(false); return }
        val fenceSnapshot = activeSessionFence
        val transport = pushTransport
        val stateStore = pushStateStore
        // Capture generation BEFORE entering pushQueue so a queued reconciliation never supersedes
        // a newer registerNativePushEndpoint or boundary teardown scheduled while it was waiting.
        val observedGen = pushGeneration.get()
        pushQueue.execute {
            if (closed || fenceSnapshot.isInvalidated || owner.isRetired || generation !== owner ||
                pushGeneration.get() != observedGen
            ) {
                main.execute { onComplete?.invoke(false) }
                return@execute
            }
            val orgId = activeMemberOrganisation?.id ?: targetOrganisation
            val matrixSessionSnapshot = activeMatrixSession
            val inMemoryRegistration = activePushRegistration
            val loadedState = if (stateStore != null) {
                try {
                    stateStore.loadStrict()
                } catch (_: Exception) {
                    // Transient Keystore/IO failure: preserve persisted state intact without wiping.
                    main.execute { onComplete?.invoke(false) }
                    return@execute
                }
            } else null

            if (stateStore != null && loadedState != null && (!loadedState.signedInActive || loadedState.tapHmacKeyBase64.isNullOrBlank())) {
                runCatching {
                    val key = stateStore.getOrCreateTapHmacKey()
                    if (!loadedState.signedInActive && key != null) {
                        stateStore.update { prev -> prev.copy(signedInActive = true) }
                    }
                }
            }

            if (loadedState?.pendingUnregister == true) {
                if (!pushGeneration.compareAndSet(observedGen, observedGen + 1)) {
                    main.execute { onComplete?.invoke(false) }
                    return@execute
                }
                val deviceId = synchronized(vaultStateLock) {
                    registeredPushDeviceId ?: readPersistedPushDeviceIdLocked()
                }
                val pusherSnapshot = synchronized(pushLifecycleLock) {
                    activePushRegistration = null
                    activeMatrixPusher.also { activeMatrixPusher = null }
                }
                telecomCoordinator.provisionMatrixPusher(null)
                val clean = executePushTeardownOnWorker(
                    captured = CapturedPushTeardown(
                        issuer = owner.session.issuer,
                        pusher = pusherSnapshot,
                        coreDeviceId = deviceId,
                    ),
                    owner = owner,
                    deleteCore = deviceId != null,
                    unregisterTransport = false,
                    wipeStateStore = false,
                )
                if (clean) {
                    synchronized(vaultStateLock) { registeredPushDeviceId = null }
                    runCatching {
                        stateStore?.update { prev ->
                            prev.copy(
                                activeTransport = null,
                                activePushkey = null,
                                activeOrganisationId = null,
                                activeHomeserverOrigin = null,
                                pendingTransport = null,
                                pendingEndpoint = null,
                                pendingUnregister = false,
                                signedInActive = true,
                            )
                        }
                    }
                }
                main.execute { onComplete?.invoke(clean) }
                return@execute
            }

            fun decodeRegistration(rawTransport: String?, rawKey: String?, rawAppId: String?): PushEndpointRegistration? {
                val kind = NativePushTransport.entries.firstOrNull { it.wireValue == rawTransport } ?: return null
                val key = rawKey?.takeIf { it.isNotBlank() } ?: return null
                val appId = rawAppId?.let(NativePushValidation::validateMatrixAppId) ?: NativePushValidation.DEFAULT_APP_ID
                return runCatching {
                    when (kind) {
                        NativePushTransport.UNIFIED_PUSH -> PushEndpointRegistration.UnifiedPush(key, appId)
                        NativePushTransport.FCM -> PushEndpointRegistration.Fcm(key, appId)
                    }
                }.getOrNull()
            }

            val pendingReg = loadedState?.let { state ->
                decodeRegistration(state.pendingTransport, state.pendingEndpoint, state.activeAppId)
            }

            if (pendingReg != null) {
                val gen = observedGen + 1
                if (!pushGeneration.compareAndSet(observedGen, gen)) {
                    main.execute { onComplete?.invoke(false) }
                    return@execute
                }
                val ok = executeNativePushRegistrationOnQueue(
                    gen = gen,
                    owner = owner,
                    clients = clients,
                    coreOrigin = coreOrigin,
                    orgId = orgId,
                    fenceSnapshot = fenceSnapshot,
                    matrixSessionSnapshot = matrixSessionSnapshot,
                    registration = pendingReg,
                    clearPendingFields = true,
                )
                if (pushCleanupStore?.hasPendingOrUnresolved() == true) {
                    synchronized(pushExecutionLockFor(owner)) { replayPendingPushCleanups(owner) }
                }
                main.execute { onComplete?.invoke(ok) }
                return@execute
            }

            if (!notificationsPermitted && !pushReconcileNeeded.get()) {
                if (pushCleanupStore?.hasPendingOrUnresolved() == true) {
                    synchronized(pushExecutionLockFor(owner)) { replayPendingPushCleanups(owner) }
                }
                main.execute { onComplete?.invoke(true) }
                return@execute
            }

            val existingReg = inMemoryRegistration ?: loadedState?.let { state ->
                decodeRegistration(state.activeTransport, state.activePushkey, state.activeAppId)
            }

            if (existingReg == null) {
                if (pushCleanupStore?.hasPendingOrUnresolved() == true) {
                    synchronized(pushExecutionLockFor(owner)) { replayPendingPushCleanups(owner) }
                }
                if (notificationsPermitted) {
                    runCatching { transport?.register() }
                }
                main.execute { onComplete?.invoke(true) }
                return@execute
            }

            val currentDeviceId = synchronized(vaultStateLock) {
                registeredPushDeviceId?.takeIf(TrustPolicy::canonicalNonNilUUID)
                    ?: readPersistedPushDeviceIdLocked()?.takeIf(TrustPolicy::canonicalNonNilUUID)
            }
            val currentPusher = activeMatrixPusher
            val needsCoreSync = currentDeviceId == null ||
                loadedState?.activeIssuer != owner.session.issuer ||
                loadedState.activePushkey != existingReg.pushkey ||
                loadedState.activeTransport != existingReg.transport.wireValue
            val needsMatrixSync = matrixSessionSnapshot != null &&
                orgId != null &&
                TrustPolicy.canonicalNonNilUUID(orgId) &&
                (currentPusher == null ||
                    currentPusher.issuer != owner.session.issuer ||
                    currentPusher.organisationId != orgId ||
                    currentPusher.homeserverOrigin != matrixSessionSnapshot.homeserverOrigin ||
                    currentPusher.pushkey != existingReg.pushkey ||
                    currentPusher.appId != existingReg.appId)

            if (needsCoreSync || needsMatrixSync || pushReconcileNeeded.get()) {
                val gen = observedGen + 1
                if (!pushGeneration.compareAndSet(observedGen, gen)) {
                    main.execute { onComplete?.invoke(false) }
                    return@execute
                }
                val ok = executeNativePushRegistrationOnQueue(
                    gen = gen,
                    owner = owner,
                    clients = clients,
                    coreOrigin = coreOrigin,
                    orgId = orgId,
                    fenceSnapshot = fenceSnapshot,
                    matrixSessionSnapshot = matrixSessionSnapshot,
                    registration = existingReg,
                    clearPendingFields = false,
                )
                // Replay any remaining unrelated cleanups AFTER re-registration superseded matching Core DELETE.
                if (pushCleanupStore?.hasPendingOrUnresolved() == true) {
                    synchronized(pushExecutionLockFor(owner)) { replayPendingPushCleanups(owner) }
                }
                main.execute { onComplete?.invoke(ok) }
            } else {
                // Keep unscoped base pusher provisioned on telecomCoordinator for subsequent Matrix sessions.
                provisionUnscopedBasePusher(coreOrigin, existingReg)
                if (pushCleanupStore?.hasPendingOrUnresolved() == true) {
                    synchronized(pushExecutionLockFor(owner)) { replayPendingPushCleanups(owner) }
                }
                main.execute { onComplete?.invoke(true) }
            }
        }
    }

    private fun provisionUnscopedBasePusher(
        coreOrigin: String,
        registration: PushEndpointRegistration,
    ): MatrixPusherRegistration? {
        val lang = java.util.Locale.getDefault().language.takeIf {
            it.length in 2..8 && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' }
        } ?: "en"
        val unscoped = runCatching {
            MatrixPusherRegistration.forCoreGateway(
                coreOrigin = coreOrigin,
                pushkey = registration.pushkey,
                appId = registration.appId,
                organisationId = null,
                lang = lang,
            )
        }.getOrNull() ?: return null
        telecomCoordinator.provisionMatrixPusher(unscoped)
        return unscoped
    }

    /**
     * Registers a Core `0.77.0` native Android push subscription (`fcm` or `unifiedpush`) AND
     * registers the corresponding Matrix HTTP pusher (`format: event_id_only`, scoped by `organisation_id`).
     * All operations run strictly serialized on [pushQueue] with monotonic [pushGeneration] fencing.
     */
    fun registerNativePushEndpoint(
        registration: PushEndpointRegistration,
        onComplete: ((Boolean) -> Unit)? = null,
    ) {
        requireMain()
        if (closed || phase !is SessionPhase.SignedIn) {
            onComplete?.invoke(false)
            return
        }
        val owner = generation ?: run { onComplete?.invoke(false); return }
        val clients = core ?: run { onComplete?.invoke(false); return }
        val coreOrigin = deployment.coreApiOrigin ?: run { onComplete?.invoke(false); return }
        val orgId = activeMemberOrganisation?.id ?: targetOrganisation
        val fenceSnapshot = activeSessionFence
        lastNotificationsPermitted = true
        val gen = pushGeneration.incrementAndGet()
        val unscopedPusher = provisionUnscopedBasePusher(coreOrigin, registration)
            ?: run { onComplete?.invoke(false); return }
        val matrixSessionSnapshot = activeMatrixSession
        pushQueue.execute {
            val done = executeNativePushRegistrationOnQueue(
                gen = gen,
                owner = owner,
                clients = clients,
                coreOrigin = coreOrigin,
                orgId = orgId,
                fenceSnapshot = fenceSnapshot,
                matrixSessionSnapshot = matrixSessionSnapshot,
                registration = registration,
                clearPendingFields = true,
                precomputedUnscopedPusher = unscopedPusher,
            )
            main.execute { onComplete?.invoke(done) }
        }
    }

    private fun executeNativePushRegistrationOnQueue(
        gen: Long,
        owner: AcceptedOwner,
        clients: CoreClients,
        coreOrigin: String,
        orgId: String?,
        fenceSnapshot: SessionFence,
        matrixSessionSnapshot: PersistedMatrixSession?,
        registration: PushEndpointRegistration,
        clearPendingFields: Boolean,
        precomputedUnscopedPusher: MatrixPusherRegistration? = null,
    ): Boolean = synchronized(pushExecutionLockFor(owner)) {
        if (closed || pushGeneration.get() != gen || fenceSnapshot.isInvalidated || owner.isRetired || generation !== owner) {
            return@synchronized false
        }
        val unscopedPusher = precomputedUnscopedPusher ?: provisionUnscopedBasePusher(coreOrigin, registration)
            ?: return@synchronized false
        val previousPusher = synchronized(pushLifecycleLock) {
            activePushRegistration = registration
            val prev = activeMatrixPusher
            if (prev != null && (prev.pushkey != registration.pushkey || prev.appId != registration.appId)) {
                activeMatrixPusher = null
                prev
            } else null
        }
        if (previousPusher != null) {
            enqueueAndReplayMatrixPusherCleanup(previousPusher)
        }
        // Reserve and persist a single canonical UUID deviceId BEFORE Core PUT so concurrent/retried
        // registrations never mint duplicate UUIDs on Core.
        val deviceId = synchronized(vaultStateLock) {
            registeredPushDeviceId?.takeIf(TrustPolicy::canonicalNonNilUUID)
                ?: readPersistedPushDeviceIdLocked()?.takeIf(TrustPolicy::canonicalNonNilUUID)
                ?: java.util.UUID.randomUUID().toString()
        }
        if (!persistPushDeviceId(deviceId, owner, fenceSnapshot)) {
            return@synchronized false
        }
        val coreOk = runCatching {
            registerNativePush(clients.pushWakeup, deviceId, registration.toCorePayload())
        }.isSuccess
        if (!coreOk) {
            pushReconcileNeeded.set(true)
            return@synchronized false
        }
        val stillOwnerAfterPut = !closed && !fenceSnapshot.isInvalidated && !owner.isRetired && generation === owner
        if (!stillOwnerAfterPut) {
            // Session/owner was invalidated while Core PUT was in flight: enqueue durable cleanup immediately!
            enqueuePushCleanupDurable(
                captured = CapturedPushTeardown(
                    issuer = owner.session.issuer,
                    pusher = null,
                    coreDeviceId = deviceId,
                ),
                owner = owner,
                deleteCore = true,
            )
            return@synchronized false
        }
        if (pushGeneration.get() != gen) {
            // A newer registration on the same live session superseded us; it will overwrite Core using the same deviceId.
            return@synchronized false
        }
        // Core PUT succeeded for active (issuer, deviceId): supersede any deferred Core DELETE cleanup for this
        // same (issuer, deviceId) (e.g. from a rolled-back dedicated-issuer switch) so delayed replay cannot revoke it!
        runCatching { pushCleanupStore?.supersedeCoreCleanup(owner.session.issuer, deviceId) }
        var matrixOk = true
        if (matrixSessionSnapshot != null) {
            val scopedPusher = if (orgId != null && TrustPolicy.canonicalNonNilUUID(orgId)) {
                unscopedPusher.withOrganisationId(orgId)
            } else unscopedPusher
            val setPusherOk = runCatching {
                invokeSetMatrixPusher(matrixSessionSnapshot, scopedPusher, fenceSnapshot)
            }.isSuccess
            if (setPusherOk) {
                val stillCurrentForMatrix = !closed &&
                    !fenceSnapshot.isInvalidated &&
                    !owner.isRetired &&
                    generation === owner &&
                    pushGeneration.get() == gen &&
                    (orgId == null || activeMemberOrganisation?.id == orgId || targetOrganisation == orgId)
                val record = ActiveMatrixPusherRecord(
                    issuer = owner.session.issuer,
                    organisationId = orgId ?: "",
                    homeserverOrigin = matrixSessionSnapshot.homeserverOrigin,
                    accessToken = matrixSessionSnapshot.accessToken,
                    pushkey = scopedPusher.pushkey,
                    appId = scopedPusher.appId,
                )
                if (stillCurrentForMatrix) {
                    if (orgId != null) {
                        synchronized(pushLifecycleLock) { activeMatrixPusher = record }
                    }
                    // Supersede any deferred Matrix pusher cleanup for this exact restored pusher!
                    runCatching {
                        pushCleanupStore?.supersedeMatrixCleanup(
                            homeserverOrigin = matrixSessionSnapshot.homeserverOrigin,
                            pushkey = scopedPusher.pushkey,
                            appId = scopedPusher.appId,
                        )
                    }
                    pushReconcileNeeded.set(false)
                } else {
                    // Invalidated or space switched while setPusher was in flight: enqueue durable cleanup!
                    val ownerInvalidated = closed || fenceSnapshot.isInvalidated || owner.isRetired || generation !== owner
                    enqueuePushCleanupDurable(
                        captured = CapturedPushTeardown(
                            issuer = owner.session.issuer,
                            pusher = record,
                            coreDeviceId = if (ownerInvalidated) deviceId else null,
                        ),
                        owner = owner,
                        deleteCore = ownerInvalidated,
                    )
                    return@synchronized false
                }
            } else {
                matrixOk = false
                pushReconcileNeeded.set(true)
            }
        } else {
            pushReconcileNeeded.set(false)
        }
        runCatching {
            pushStateStore?.getOrCreateTapHmacKey()
            pushStateStore?.update { prev ->
                // Clear pendingTransport/pendingEndpoint ONLY when they still match the registration that just
                // succeeded, so a newer rotation arriving mid-flight is NEVER erased!
                val matchesPending = clearPendingFields &&
                    prev.pendingTransport == registration.transport.wireValue &&
                    prev.pendingEndpoint == registration.pushkey
                prev.copy(
                    activeTransport = registration.transport.wireValue,
                    activePushkey = registration.pushkey,
                    activeAppId = registration.appId,
                    activeOrganisationId = orgId,
                    activeIssuer = owner.session.issuer,
                    activeHomeserverOrigin = matrixSessionSnapshot?.homeserverOrigin ?: prev.activeHomeserverOrigin,
                    pendingTransport = if (matchesPending) null else prev.pendingTransport,
                    pendingEndpoint = if (matchesPending) null else prev.pendingEndpoint,
                    pendingUnregister = if (matchesPending) false else prev.pendingUnregister,
                    signedInActive = true,
                )
            }
        }
        matrixOk
    }

    /**
     * Unregisters the active native push transport (Core `DELETE /api/v1/push/subscriptions/{device_id}`
     * and Matrix `POST /_matrix/client/v3/pushers/set` with `kind: null`), persisting durable cleanup
     * on transient network errors.
     */
    fun unregisterNativePush(
        reason: String? = null,
        onComplete: ((Boolean) -> Unit)? = null,
    ) {
        requireMain()
        if (closed) {
            onComplete?.invoke(false)
            return
        }
        val owner = generation
        val captured = capturePushTeardownOnMain(
            issuer = owner?.session?.issuer,
            clearTransportRegistration = true,
            wipeLocalUiState = false,
        )
        pushQueue.execute {
            val allClean = executePushTeardownOnWorker(
                captured = captured,
                owner = owner,
                deleteCore = captured.coreDeviceId != null,
                unregisterTransport = false,
                wipeStateStore = false,
            )
            if (allClean) {
                synchronized(vaultStateLock) {
                    if (registeredPushDeviceId == captured.coreDeviceId) {
                        registeredPushDeviceId = null
                    }
                }
                runCatching {
                    pushStateStore?.update { prev ->
                        prev.copy(
                            activeTransport = null,
                            activePushkey = null,
                            activeOrganisationId = null,
                            activeHomeserverOrigin = null,
                            pendingTransport = null,
                            pendingEndpoint = null,
                            pendingUnregister = false,
                        )
                    }
                }
            }
            main.execute {
                if (!closed && !allClean) publishSignOutFinishing(replayComplete = false)
                onComplete?.invoke(allClean)
            }
        }
    }

    /**
     * Handles a strict `DEC-3` wakeup payload (from UnifiedPush or FCM data-only bridge):
     * fails closed when signed out, suppresses OS notification when viewing the matching active
     * `(canonicalIssuer, orgId, channelId/roomId)` in foreground (refreshing timeline instead),
     * otherwise renders fail-closed generic copy.
     */
    fun handleDec3PushWakeup(wakeup: Dec3WakeupPayload): Boolean {
        if (closed || phase !is SessionPhase.SignedIn) return false
        val roomHint = wakeup.roomId?.let { roomId ->
            roomToChannelHints[roomId] ?: runCatching { pushStateStore?.load()?.roomDirectory?.get(roomId) }.getOrNull()
        }
        if (foregroundConversationTracker.isViewing(
                canonicalIssuer = roomHint?.canonicalIssuer,
                organisationId = roomHint?.organisationId,
                channelId = roomHint?.channelId,
                roomId = wakeup.roomId,
            )
        ) {
            main.execute {
                if (!closed && phase is SessionPhase.SignedIn) {
                    activeConversation?.refreshAutomatically()
                }
            }
            return false
        }
        return pushNotificationDisplayer?.displayWakeup(wakeup, roomHint) ?: false
    }

    /** Admits a data-only FCM map via [Dec3PushWakeupParser] and routes through [handleDec3PushWakeup]. */
    fun handleFcmDataWakeup(
        data: Map<String, String>,
        hasNotificationBlock: Boolean = false,
    ): Boolean {
        val wakeup = Dec3PushWakeupParser.parseFcmData(data, hasNotificationBlock) ?: return false
        return handleDec3PushWakeup(wakeup)
    }

    /**
     * Resolves a single unambiguous [KnownSpace] for [target] using composite `(canonicalIssuer, organisationId)`
     * identity (`F7`). Refuses ambiguous `organisationId`-only matches across multiple issuers.
     */
    private fun resolveKnownSpaceForPushTarget(target: PushTapTarget): KnownSpace? {
        val targetOrgId = target.organisationId ?: return null
        val targetCanonical = target.canonicalIssuer
        if (targetCanonical != null) {
            return knownSpaces.singleOrNull { space ->
                space.organisationId == targetOrgId &&
                    space.canonicalIssuerOrNull(issuerLoopback) == targetCanonical
            }
        }
        val matches = knownSpaces.filter { it.organisationId == targetOrgId }
        return if (matches.size == 1) matches.single() else null
    }

    /** Accepts a validated [PushTapTarget] from `MainActivity` and initiates space switch / `LeaveCallGuard` if needed. */
    fun offerPushTapTarget(target: PushTapTarget) {
        requireMain()
        if (closed || phase == SessionPhase.SignedOut) return
        pendingPushTapTarget = target
        if (phase !is SessionPhase.SignedIn) return
        val targetOrgId = target.organisationId ?: return
        val activeOrgId = activeMemberOrganisation?.id
        val sameIssuer = target.canonicalIssuer == null || activeSpaceIssuer == target.canonicalIssuer
        if (activeOrgId != null && activeOrgId == targetOrgId && sameIssuer) return
        val targetSpace = resolveKnownSpaceForPushTarget(target) ?: return
        val targetKey = runCatching { targetSpace.spaceKey }.getOrNull() ?: return
        if (targetKey == activeSpaceKey) return
        if (voiceCallSnapshot.isActive) {
            pendingSpaceSwitchConfirmation = PendingSpaceSwitch(
                targetName = targetSpace.name,
                activeCallChannelName = voiceCallSnapshot.target?.channelName,
                target = targetSpace,
                action = PendingCallLeaveAction.OpenPushTargetInSpace(targetSpace, target),
            )
            return
        }
        requestSwitchSpace(targetSpace)
    }

    /**
     * Resolves and opens [pendingPushTapTarget] once the target workspace is loaded.
     * Enforces composite `(canonicalIssuer, organisationId)` `F7` isolation, `LeaveCallGuard`,
     * cold-start DM directory loading (`hasLoadedOnce`), and confidential channel boundaries.
     */
    fun consumePendingPushTapTarget(router: io.kodera.android.app.AppRouter): Boolean {
        requireMain()
        val target = pendingPushTapTarget ?: return false
        if (closed || phase !is SessionPhase.SignedIn) {
            if (phase == SessionPhase.SignedOut) pendingPushTapTarget = null
            return false
        }
        val snapshot = (workspace as? WorkspaceViewState.Loaded)?.snapshot ?: return false
        if (snapshot.state != WorkspaceState.INITIALISED || snapshot.setup.state != WorkspaceSetupState.READY) {
            return false
        }
        val targetOrgId = target.organisationId
        val targetIssuer = target.canonicalIssuer
        val sameIssuer = targetIssuer == null || activeSpaceIssuer == targetIssuer
        val sameOrg = targetOrgId == null || targetOrgId == snapshot.organisationId
        if (!sameIssuer || !sameOrg) {
            val targetSpace = resolveKnownSpaceForPushTarget(target)
            if (targetSpace == null) {
                // Unknown, inaccessible, or ambiguous space: fail closed and discard tap target.
                pendingPushTapTarget = null
                return false
            }
            if (voiceCallSnapshot.isActive) {
                if (pendingSpaceSwitchConfirmation == null) {
                    pendingSpaceSwitchConfirmation = PendingSpaceSwitch(
                        targetName = targetSpace.name,
                        activeCallChannelName = voiceCallSnapshot.target?.channelName,
                        target = targetSpace,
                        action = PendingCallLeaveAction.OpenPushTargetInSpace(targetSpace, target),
                    )
                }
                return false
            }
            if (pendingSpaceReauth == null) {
                requestSwitchSpace(targetSpace)
            }
            return false
        }
        // 1. Try resolving as a workspace text channel (by explicit channelId or recorded roomId -> channelId hint).
        val resolvedChannelId = target.channelId
            ?: roomToChannelHints[target.roomId]?.takeIf { hint ->
                hint.organisationId == snapshot.organisationId &&
                    (hint.canonicalIssuer == null || activeSpaceIssuer == null || hint.canonicalIssuer == activeSpaceIssuer)
            }?.channelId
        if (resolvedChannelId != null) {
            val channel = (snapshot.uncategorisedChannels + snapshot.categories.flatMap { it.channels })
                .firstOrNull {
                    it.id == resolvedChannelId &&
                        it.kind == ChannelKind.TEXT &&
                        it.lifecycle == WorkspaceChannelLifecycle.ACTIVE
                }
            if (channel != null) {
                pendingPushTapTarget = null
                openChannel(channel, snapshot.organisationId)
                val opened = activeConversation?.scope?.let {
                    it.organisationId == snapshot.organisationId && it.channelId == channel.id
                } == true || activeConfidentialConversation?.scope?.let {
                    it.organisationId == snapshot.organisationId && it.channelId == channel.id
                } == true
                if (opened) {
                    router.openConversation(
                        io.kodera.android.app.AppRoute.Conversation(
                            organisationId = snapshot.organisationId,
                            channelId = channel.id,
                            focusEventId = target.eventId,
                        )
                    )
                    return true
                }
                return false
            }
        }
        // 2. Try resolving as an active Direct Message room (initiating cold-start DM sync if not yet loaded).
        if (directMessagesController == null || directMessagesController?.organisationId != snapshot.organisationId) {
            ensureParityControllers(snapshot.organisationId)
        }
        val dmController = directMessagesController
        val dm = dmController?.directs?.firstOrNull { it.roomId == target.roomId }
        if (dm != null) {
            pendingPushTapTarget = null
            openDirectRoom(dm, snapshot.organisationId)
            val opened = activeConversation?.scope?.let {
                it.organisationId == snapshot.organisationId && it.directRoomId == dm.roomId
            } == true
            if (opened) {
                router.openConversation(
                    io.kodera.android.app.AppRoute.Conversation(
                        organisationId = snapshot.organisationId,
                        channelId = dm.roomId,
                        focusEventId = target.eventId,
                        directRoomId = dm.roomId,
                    )
                )
                return true
            }
            return false
        }
        if (dmController != null) {
            if (!dmController.hasLoadedOnce) {
                if (!dmController.isLoading) {
                    dmController.refresh()
                }
                // Retain pendingPushTapTarget until initial DM load settles.
                return false
            }
            if (dmController.isLoading) {
                return false
            }
        }
        // Fail closed on unknown/unmapped room IDs.
        pendingPushTapTarget = null
        return false
    }

    private fun recordRoomRouteHint(roomId: String, hint: PushRoomRouteHint) {
        if (!Dec3PushWakeupParser.validRoomId(roomId)) return
        val previous = roomToChannelHints.put(roomId, hint)
        val stateStore = pushStateStore
        if (previous != hint && stateStore != null) {
            pushQueue.execute {
                runCatching {
                    stateStore.update { state ->
                        val nextMap = LinkedHashMap(state.roomDirectory)
                        nextMap[roomId] = hint
                        while (nextMap.size > io.kodera.android.push.PersistedPushState.MAX_ROOM_DIRECTORY_ENTRIES) {
                            val firstKey = nextMap.keys.firstOrNull() ?: break
                            nextMap.remove(firstKey)
                        }
                        state.copy(roomDirectory = nextMap)
                    }
                }
            }
        }
    }

    private data class CapturedPushTeardown(
        val issuer: String?,
        val pusher: ActiveMatrixPusherRecord?,
        val coreDeviceId: String?,
    )

    private fun capturePushTeardownOnMain(
        issuer: String?,
        clearTransportRegistration: Boolean,
        wipeLocalUiState: Boolean,
    ): CapturedPushTeardown {
        pushGeneration.incrementAndGet()
        val pusherSnapshot = synchronized(pushLifecycleLock) {
            if (clearTransportRegistration) {
                activePushRegistration = null
            }
            activeMatrixPusher.also { activeMatrixPusher = null }
        }
        if (clearTransportRegistration) {
            telecomCoordinator.provisionMatrixPusher(null)
            lastNotificationsPermitted = false
        }
        val deviceId = synchronized(vaultStateLock) {
            registeredPushDeviceId ?: readPersistedPushDeviceIdLocked()
        }
        if (wipeLocalUiState) {
            pendingPushTapTarget = null
            roomToChannelHints.clear()
            foregroundConversationTracker.clear()
            pushNotificationDisplayer?.cancelAll()
            runCatching { notificationPermissionPolicy?.clearOnSignOut() }
        }
        return CapturedPushTeardown(
            issuer = issuer,
            pusher = pusherSnapshot,
            coreDeviceId = deviceId,
        )
    }

    private fun teardownActivePushForBoundary(deleteCoreSubscription: Boolean) {
        val owner = generation
        val effectiveDeleteCore = deleteCoreSubscription && owner != null
        val captured = capturePushTeardownOnMain(
            issuer = owner?.session?.issuer,
            clearTransportRegistration = false,
            wipeLocalUiState = false,
        )
        if (captured.pusher == null && (!effectiveDeleteCore || captured.coreDeviceId == null)) return
        pushQueue.execute {
            val clean = executePushTeardownOnWorker(
                captured = captured,
                owner = owner,
                deleteCore = effectiveDeleteCore && captured.coreDeviceId != null,
                unregisterTransport = false,
                wipeStateStore = false,
            )
            if (!clean) {
                main.execute {
                    if (!closed) publishSignOutFinishing(replayComplete = false)
                }
            }
        }
    }

    private fun enqueuePushCleanupDurable(
        captured: CapturedPushTeardown,
        owner: AcceptedOwner?,
        deleteCore: Boolean,
    ): Boolean {
        val store = pushCleanupStore ?: return true
        val validCoreId = captured.coreDeviceId?.takeIf { deleteCore && TrustPolicy.canonicalNonNilUUID(it) }
        val pusher = captured.pusher
        if (pusher == null && validCoreId == null) return true
        val appId = pusher?.appId ?: NativePushValidation.DEFAULT_APP_ID
        val pushkey = pusher?.pushkey ?: validCoreId ?: "revoked"
        val effectiveIssuer = pusher?.issuer ?: captured.issuer ?: owner?.session?.issuer
        val id = PendingPushCleanup.deterministicId(
            appId = appId,
            pushkey = pushkey,
            coreDeviceId = validCoreId,
            issuer = effectiveIssuer,
            matrixHomeserverOrigin = pusher?.homeserverOrigin,
        )
        return try {
            store.enqueue(
                PendingPushCleanup(
                    id = id,
                    appId = appId,
                    pushkey = pushkey,
                    coreDeviceId = validCoreId,
                    issuer = effectiveIssuer,
                    organisationId = pusher?.organisationId,
                    matrixHomeserverOrigin = pusher?.homeserverOrigin,
                    matrixAccessToken = pusher?.accessToken,
                    corePending = validCoreId != null,
                    matrixPending = pusher != null,
                )
            )
            true
        } catch (_: TokenStoreException) {
            false
        }
    }

    private data class PushTeardownOutcome(
        val replayOk: Boolean,
        val stateWiped: Boolean,
    ) {
        val allClean: Boolean get() = replayOk && stateWiped
    }

    private fun directRemotePushDeleteOnWorker(
        captured: CapturedPushTeardown,
        owner: AcceptedOwner?,
        deleteCore: Boolean,
    ): Boolean = synchronized(pushExecutionLockFor(owner)) {
        var ok = true
        captured.pusher?.let { pusher ->
            ok = runCatching {
                invokeDeleteMatrixPusher(pusher.homeserverOrigin, pusher.accessToken, pusher.pushkey, pusher.appId)
            }.getOrDefault(false) && ok
        }
        val rawDeviceId = captured.coreDeviceId
        if (deleteCore && rawDeviceId != null) {
            ok = if (owner != null) deleteCorePushWithOwner(owner, rawDeviceId) && ok else false
        }
        ok
    }

    private fun wipePushStateStoreOnWorker(): Boolean {
        val wiped = runCatching { pushStateStore?.wipe() ?: true }.getOrDefault(false)
        if (!wiped) {
            runCatching {
                pushStateStore?.update { prev ->
                    prev.copy(
                        signedInActive = false,
                        roomDirectory = emptyMap(),
                        activePushkey = null,
                        activeTransport = null,
                        pendingEndpoint = null,
                        pendingTransport = null,
                    )
                }
            }
        }
        return wiped
    }

    private fun replayCapturedPushTeardownWithStatusOnWorker(
        captured: CapturedPushTeardown,
        owner: AcceptedOwner?,
        deleteCore: Boolean,
        unregisterTransport: Boolean,
        wipeStateStore: Boolean,
        directFallbackAlreadyDone: Boolean = false,
    ): PushTeardownOutcome = synchronized(pushExecutionLockFor(owner)) {
        val store = pushCleanupStore
        val replayOk = when {
            directFallbackAlreadyDone -> if (store != null) replayPendingPushCleanups(owner) else true
            store != null -> replayPendingPushCleanups(owner)
            else -> directRemotePushDeleteOnWorker(captured, owner, deleteCore)
        }
        if (unregisterTransport) {
            runCatching { pushTransport?.unregister() }
        }
        val stateWiped = if (wipeStateStore) wipePushStateStoreOnWorker() else true
        PushTeardownOutcome(replayOk = replayOk, stateWiped = stateWiped)
    }

    private fun replayCapturedPushTeardownOnWorker(
        captured: CapturedPushTeardown,
        owner: AcceptedOwner?,
        deleteCore: Boolean,
        unregisterTransport: Boolean,
        wipeStateStore: Boolean,
    ): Boolean = replayCapturedPushTeardownWithStatusOnWorker(
        captured = captured,
        owner = owner,
        deleteCore = deleteCore,
        unregisterTransport = unregisterTransport,
        wipeStateStore = wipeStateStore,
    ).allClean

    private fun executePushTeardownOnWorker(
        captured: CapturedPushTeardown,
        owner: AcceptedOwner?,
        deleteCore: Boolean,
        unregisterTransport: Boolean,
        wipeStateStore: Boolean,
    ): Boolean = synchronized(pushExecutionLockFor(owner)) {
        val enqueued = enqueuePushCleanupDurable(captured, owner, deleteCore)
        val directConfirmed = if (!enqueued) {
            directRemotePushDeleteOnWorker(captured, owner, deleteCore)
        } else false
        val outcome = replayCapturedPushTeardownWithStatusOnWorker(
            captured = captured,
            owner = owner,
            deleteCore = deleteCore,
            unregisterTransport = unregisterTransport,
            wipeStateStore = wipeStateStore,
            directFallbackAlreadyDone = !enqueued && directConfirmed,
        )
        (enqueued || directConfirmed) && outcome.allClean
    }

    private fun enqueueAndReplayMatrixPusherCleanup(
        pusher: ActiveMatrixPusherRecord,
        owner: AcceptedOwner? = null,
    ): Boolean =
        executePushTeardownOnWorker(
            captured = CapturedPushTeardown(issuer = pusher.issuer, pusher = pusher, coreDeviceId = null),
            owner = owner,
            deleteCore = false,
            unregisterTransport = false,
            wipeStateStore = false,
        )

    private fun replayPendingPushCleanups(owner: AcceptedOwner?): Boolean {
        val store = pushCleanupStore ?: return true
        return store.replay(
            deleteCore = { item ->
                val deviceId = item.coreDeviceId ?: return@replay true
                val candidateOwner = owner?.takeIf {
                    !it.isRetired && (item.issuer == null || it.session.issuer == item.issuer)
                }
                if (candidateOwner == null) false
                else deleteCorePushWithOwner(candidateOwner, deviceId)
            },
            deleteMatrix = { item ->
                val origin = item.matrixHomeserverOrigin ?: return@replay true
                val token = item.matrixAccessToken ?: return@replay true
                invokeDeleteMatrixPusher(origin, token, item.pushkey, item.appId)
            },
        )
    }

    private fun deleteCorePushWithOwner(owner: AcceptedOwner, deviceId: String): Boolean {
        val coreOrigin = deployment.coreApiOrigin ?: return false
        val tempRequester = try {
            CoreRequester(coreOrigin, DevelopmentBuild.loopback, owner)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return tempRequester.use { requester ->
            try {
                revokePush(PushWakeupCoordinator(requester), deviceId)
                true
            } catch (error: PushWakeupException) {
                // HTTP 403 (ended/banned membership) and invalid UUID are terminal; transient/auth errors retry.
                error.reason == PushWakeupError.FORBIDDEN || error.reason == PushWakeupError.INVALID_INPUT
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun invokeSetMatrixPusher(
        session: PersistedMatrixSession,
        registration: MatrixPusherRegistration,
        fence: SessionFence,
    ) {
        val custom = setMatrixPusher
        if (custom != null) {
            custom.invoke(session, registration, fence)
            return
        }
        val exchangeClient = matrixSessionExchange.client
        if (exchangeClient != null) {
            exchangeClient.setPusher(session, registration, fence)
            return
        }
        val ok = MatrixRoomClient.setPusherStandalone(
            homeserverOrigin = session.homeserverOrigin,
            matrixAccessToken = session.accessToken,
            registration = registration,
            loopback = DevelopmentBuild.loopback,
            httpStub = matrixHttpStub,
        )
        if (!ok) throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
    }

    private fun invokeDeleteMatrixPusher(
        homeserverOrigin: String,
        accessToken: String,
        pushkey: String,
        appId: String,
    ): Boolean {
        val custom = deleteMatrixPusher
        if (custom != null) {
            return custom.invoke(homeserverOrigin, accessToken, pushkey, appId)
        }
        val exchangeClient = matrixSessionExchange.client
        if (exchangeClient != null) {
            return exchangeClient.deletePusher(homeserverOrigin, accessToken, pushkey, appId)
        }
        return MatrixRoomClient.deletePusherStandalone(
            homeserverOrigin = homeserverOrigin,
            matrixAccessToken = accessToken,
            pushkey = pushkey,
            appId = appId,
            loopback = DevelopmentBuild.loopback,
            httpStub = matrixHttpStub,
        )
    }

    /**
     * Exchange mode: once the workspace has loaded, its session is established silently and one
     * workspace-wide sync runs, before any channel opens. Never a prompt or a browser. Once per workspace
     * and session fence.
     */
    private val maintenanceCallbacks = ArrayList<() -> Unit>()

    internal fun runBackgroundMaintenance(fence: SessionFence = SessionFence(), onComplete: () -> Unit) {
        requireMain()
        val finished = java.util.concurrent.atomic.AtomicBoolean()
        val done = { if (finished.compareAndSet(false, true)) main.execute(onComplete); Unit }
        val registration = fence.registerCancellation(done)
        if (fence.isInvalidated) return
        if (!closed && phase == SessionPhase.Restoring) {
            maintenanceCallbacks += {
                fence.unregisterCancellation(registration)
                if (fence.isInvalidated || phase !is SessionPhase.SignedIn) done()
                else runBackgroundMaintenance(fence, done)
            }
            try { start(fence) } catch (_: Exception) { finishBackgroundMaintenance() }
            return
        }
        if (closed || phase !is SessionPhase.SignedIn || loading) {
            fence.unregisterCancellation(registration)
            done()
            return
        }
        try { maintainStoredMatrixSessions(fence) { fence.unregisterCancellation(registration); done() } }
        catch (_: Exception) { fence.unregisterCancellation(registration); done() }
    }

    private fun finishBackgroundMaintenance() {
        val callbacks = maintenanceCallbacks.toList()
        maintenanceCallbacks.clear()
        callbacks.forEach { it() }
    }

    internal fun maintainStoredMatrixSessions(jobFence: SessionFence = SessionFence(), onComplete: () -> Unit = {}) {
        requireMain()
        val owner = generation
        val vault = rustSessionVault
        if (!matrixSessionExchange.isEnabled || owner == null || vault == null) { onComplete(); return }
        val parent = activeSessionFence
        val organisations = activeMemberProfile?.organisations.orEmpty()
            .filter { !resumed || it.id != activeMemberOrganisation?.id }
        val subject = owner.cachedAuthenticatedSubject() ?: owner.authenticatedSubject()
        val domain = deployment.coreApiOrigin?.let { MatrixRoomClient.deriveMatrixDomain(it, DevelopmentBuild.loopback) }
        workers.execute {
            try {
                jobFence.checkActive()
                replaySignOuts(owner, fence = jobFence)
                for (org in organisations) {
                    jobFence.checkActive()
                    val child = SessionFence()
                    val registration = parent.registerCancellation { child.invalidate() }
                    val jobRegistration = jobFence.registerCancellation { child.invalidate() }
                    try {
                        child.checkActive()
                        val device = synchronized(vaultStateLock) { storedVaultDeviceIdLocked() } ?: continue
                        // F7 active-space-only sync: inspect sealed local KDV2 metadata BEFORE
                        // constructing any transport or calling Core tenant resolution. Zero Core
                        // or Matrix network traffic for inactive spaces outside the 20h renewal window!
                        if (subject != null && domain != null) {
                            val rememberedSlug = matrixSessionExchange.client?.store?.let { store ->
                                rememberedTenant(owner, exchangeTenantKey(owner.session.issuer, subject, org.id), org.id, store) {
                                    exchangeScopeFor(owner)
                                }
                            }
                            val candidateSlugs = listOfNotNull(rememberedSlug, org.slug).distinct()
                            var foundLocalRecord = false
                            val dueLocally = candidateSlugs.any { slug ->
                                val server = "$slug.$domain"
                                val account = runCatching { VaultAccount(server, "@$subject:$server") }.getOrNull() ?: return@any false
                                val binding = SessionVaultBinding(owner.session.issuer, account, org.id, device)
                                val record = runCatching {
                                    vault.open(binding) { !child.isInvalidated && !owner.isRetired && generation === owner }?.session
                                }.getOrNull()
                                if (record != null) foundLocalRecord = true
                                record != null && record.deviceId.startsWith("KDR") &&
                                    (clockUnixSeconds() * 1000L - record.issuedAtMs >= MatrixReexchangeJobService.INTERVAL_MS)
                            }
                            if ((foundLocalRecord || service?.supportsMultiIssuer == true) && !dueLocally) continue
                        }
                        val transport = buildMatrixTransport(
                            org.id,
                            child,
                            cancelExchange = true,
                            storedDeviceId = device,
                            recordActiveSession = false,
                        ) ?: continue
                        try { transport.maintainSession() } finally { transport.close() }
                    } catch (_: Exception) {
                        // A workspace whose session ended or whose storage is unavailable cannot block the others.
                    } finally {
                        parent.unregisterCancellation(registration)
                        jobFence.unregisterCancellation(jobRegistration)
                    }
                }
            } catch (_: Exception) { /* Maintenance is retried by the next scheduled execution. */ }
            finally { main.execute(onComplete) }
        }
    }

    private fun startWorkspaceMessages(snapshot: WorkspaceSnapshot) {
        if (conversationTransportFactory != null || snapshot.state != WorkspaceState.INITIALISED ||
            snapshot.setup.state != WorkspaceSetupState.READY) return
        val running = workspaceMatrixScope
        if (running != null && running.first == snapshot.organisationId && !running.second.isInvalidated &&
            workspaceMessages.isSettled) {
            val transport = workspaceMatrixTransport ?: return
            if (workspaceMessages is WorkspaceMessagesState.Synced) workers.execute {
                val result = runCatching { transport.syncWorkspace(revalidateTenant = true) }
                main.execute {
                    if (workspaceMatrixTransport === transport && !running.second.isInvalidated) {
                        handleWorkspaceMessagesResult(result)
                    }
                }
            }
            return
        }
        val fence = SessionFence()
        val sessionFence = activeSessionFence
        val registration = sessionFence.registerCancellation { fence.invalidate() }
        val transport = buildMatrixTransport(snapshot.organisationId, fence) ?: run {
            sessionFence.unregisterCancellation(registration)
            return
        }
        stopWorkspaceMessages()
        workspaceMatrixTransport = transport
        workspaceMatrixScope = snapshot.organisationId to fence
        workspaceFenceRegistration = sessionFence to registration
        workspaceMessages = WorkspaceMessagesState.Syncing
        workers.execute {
            val result = runCatching { transport.syncWorkspace() }
            main.execute {
                if (workspaceMatrixTransport !== transport || fence.isInvalidated) return@execute
                handleWorkspaceMessagesResult(result)
            }
        }
    }

    internal fun handleWorkspaceMessagesResult(result: Result<*>) {
        val next = result.fold(
            { WorkspaceMessagesState.Synced },
            { WorkspaceMessagesState.Failed((it as? MatrixClientException)?.reason) },
        )
        workspaceMessages = next
        if ((next as? WorkspaceMessagesState.Failed)?.reason == MatrixClientError.ACCESS_ENDED) {
            clearReportSenderCache()
            val confidential = activeConfidentialConversation
            if (confidential != null) {
                confidential.onAccessEnded()
                closeChannel()
            }
        }
    }

    private fun stopWorkspaceMessages() {
        // Synchronously invalidate the workspace child fence BEFORE unregistering from its parent
        // so no in-flight sync/exchange callback can publish after space teardown begins.
        workspaceMatrixScope?.second?.invalidate()
        workspaceFenceRegistration?.let { (sessionFence, registration) -> sessionFence.unregisterCancellation(registration) }
        workspaceFenceRegistration = null
        val previous = workspaceMatrixTransport ?: run {
            workspaceMatrixScope = null
            workspaceMessages = WorkspaceMessagesState.Idle
            return
        }
        workspaceMatrixTransport = null
        workspaceMatrixScope = null
        workspaceMessages = WorkspaceMessagesState.Idle
        workers.execute { runCatching { previous.close() } }
    }

    private fun buildMatrixTransport(
        organisationId: String,
        conversationFence: SessionFence,
        cancelExchange: Boolean = false,
        storedDeviceId: String? = null,
        recordActiveSession: Boolean = true,
        onConversationSessionEstablished: ((PersistedMatrixSession) -> Unit)? = null,
    ): MatrixChannelConversationTransport? {
        if (requestingAccountDeletionOnWorker) return null
        val clients = core ?: return null
        val requester = clients.requester
        val owner = generation ?: return null
        val coreOrigin = deployment.coreApiOrigin ?: return null
        val org = activeMemberProfile?.organisations?.firstOrNull { it.id == organisationId }
            ?: activeMemberOrganisation?.takeIf { it.id == organisationId } ?: return null
        val matrixDomain = MatrixRoomClient.deriveMatrixDomain(coreOrigin, DevelopmentBuild.loopback) ?: return null
        val vault = rustSessionVault
        val binding = vaultBinding(org, owner, storedDeviceId)
        if (vault != null && binding == null) return null
        val vaultDeviceId = binding?.deviceId ?: loadOrCreateVaultDeviceId()
        val roomClient = MatrixRoomClient(
            coreRequester = requester,
            loopback = DevelopmentBuild.loopback,
            fence = conversationFence,
            httpStub = matrixHttpStub,
            ssoCallbackUri = DevelopmentBuild.matrixSsoCallbackUri,
        )
        val ssoAuthorizer = matrixSsoAuthorizer ?: object : MatrixSsoAuthorizer {
            override fun authorize(request: MatrixSsoRedirectRequest): MatrixSsoTokenGrant = authorize(request) {}

            override fun authorize(request: MatrixSsoRedirectRequest, beforePresent: () -> Unit): MatrixSsoTokenGrant =
                backend?.authorizeMatrixSso(request, beforePresent)
                    ?: throw MatrixClientException(MatrixClientError.IDENTITY_UNAVAILABLE)
        }
        // The transport's load callback cannot fail. A failed vault read is carried to the SSO step, so
        // storage that cannot be read never leads to a sign-in prompt or to overwriting the session.
        val vaultReadFailed = java.util.concurrent.atomic.AtomicBoolean(false)
        val isActive = { !conversationFence.isInvalidated && !owner.isRetired }
        val transport = MatrixChannelConversationTransport(
            roomClient = roomClient,
            fetchWorkspace = { orgId -> this.fetchWorkspace(clients.workspace, orgId) },
            organisationId = organisationId,
            organisationSlug = org.slug,
            matrixDomain = matrixDomain,
            vaultDeviceId = vaultDeviceId,
            owner = owner,
            ssoAuthorizer = object : MatrixSsoAuthorizer {
                override fun authorize(request: MatrixSsoRedirectRequest): MatrixSsoTokenGrant = authorize(request) {}

                override fun authorize(request: MatrixSsoRedirectRequest, beforePresent: () -> Unit): MatrixSsoTokenGrant {
                    if (vaultReadFailed.get() || requestingAccountDeletionOnWorker || !isActive())
                        throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
                    return ssoAuthorizer.authorize(request) {
                        if (requestingAccountDeletionOnWorker || !isActive())
                            throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
                        beforePresent()
                    }
                }
            },
            loadVault = { _, _ ->
                if (vault == null || binding == null || !isActive()) null
                else try {
                    // Read live on every load: a session rotated after this transport was built is the one used.
                    val restored = vault.open(binding, isActive)?.session?.let { persistedSession(it, binding.account) }
                    vaultReadFailed.set(false)
                    if (isActive()) restored?.encodeVaultBytes() else null
                } catch (_: TokenStoreException) {
                    vaultReadFailed.set(true); null
                } catch (_: MatrixClientException) {
                    vaultReadFailed.set(true); null
                } finally {
                    settleDrainedRetirements(vault)
                }
            },
            saveVault = { _, _, bytes ->
                if (vault == null || binding == null) isActive()
                else sealAfterRetirements(vault, binding) {
                    sealIntoVault(vault, bytes, binding, isActive, vaultReadFailed)
                }
            },
            onSessionEstablished = { established ->
                if (!conversationFence.isInvalidated && !owner.isRetired && generation === owner) {
                    if (recordActiveSession && activeMemberOrganisation?.id == organisationId) {
                        activeMatrixSession = established
                        if (TrustPolicy.canonicalNonNilUUID(organisationId) && telecomCoordinator.matrixPusher != null) {
                            // Synchronize Matrix setPusher + activeMatrixPusher publication under pushExecutionLockFor(owner)
                            // synchronously on this worker thread so pusher registration completes before session ready
                            // while staying strictly serialized against concurrent rotations, teardowns, and cleanup replay.
                            synchronized(pushExecutionLockFor(owner)) {
                                if (closed || conversationFence.isInvalidated || owner.isRetired ||
                                    generation !== owner || activeMemberOrganisation?.id != organisationId
                                ) {
                                    return@synchronized
                                }
                                val observedGen = pushGeneration.get()
                                val basePusher = telecomCoordinator.matrixPusher ?: return@synchronized
                                val scopedPusher = basePusher.withOrganisationId(organisationId)
                                val setOk = runCatching {
                                    invokeSetMatrixPusher(established, scopedPusher, conversationFence)
                                }.isSuccess
                                if (setOk) {
                                    val record = ActiveMatrixPusherRecord(
                                        issuer = owner.session.issuer,
                                        organisationId = organisationId,
                                        homeserverOrigin = established.homeserverOrigin,
                                        accessToken = established.accessToken,
                                        pushkey = scopedPusher.pushkey,
                                        appId = scopedPusher.appId,
                                    )
                                    val stillCurrent = !closed &&
                                        !conversationFence.isInvalidated &&
                                        !owner.isRetired &&
                                        generation === owner &&
                                        activeMemberOrganisation?.id == organisationId &&
                                        pushGeneration.get() == observedGen
                                    if (stillCurrent) {
                                        val displaced = synchronized(pushLifecycleLock) {
                                            val prev = activeMatrixPusher
                                            activeMatrixPusher = record
                                            if (prev != null &&
                                                (prev.homeserverOrigin != record.homeserverOrigin ||
                                                    prev.appId != record.appId ||
                                                    prev.pushkey != record.pushkey)
                                            ) prev else null
                                        }
                                        // Supersede any deferred Matrix pusher cleanup for the newly active pusher B
                                        // BEFORE replaying displaced pusher A's cleanup so replay cannot revoke B!
                                        runCatching {
                                            pushCleanupStore?.supersedeMatrixCleanup(
                                                homeserverOrigin = established.homeserverOrigin,
                                                pushkey = scopedPusher.pushkey,
                                                appId = scopedPusher.appId,
                                            )
                                        }
                                        if (displaced != null) {
                                            enqueueAndReplayMatrixPusherCleanup(displaced, owner)
                                        }
                                        pushReconcileNeeded.set(false)
                                    } else {
                                        enqueuePushCleanupDurable(
                                            captured = CapturedPushTeardown(
                                                issuer = owner.session.issuer,
                                                pusher = record,
                                                coreDeviceId = null,
                                            ),
                                            owner = owner,
                                            deleteCore = false,
                                        )
                                    }
                                } else {
                                    // Non-fatal to Matrix session adoption: schedule reconciliation retry.
                                    pushReconcileNeeded.set(true)
                                }
                            }
                        }
                    }
                    onConversationSessionEstablished?.invoke(established)
                }
            },
            exchange = if (matrixSessionExchange.isEnabled) {
                exchangeMode(org, owner, requester, conversationFence, matrixDomain, isActive, vaultReadFailed, cancelExchange, vaultDeviceId)
            } else null,
            // Fenced by the realm session, not this channel: a channel closed while Matrix answered a refresh
            // still drops the spent token, so the next channel never sends it again.
            stripSpentRefreshToken = { _, _, spentAccessToken ->
                if (vault == null || binding == null) false
                else try {
                    vault.stripRefreshTokenIfMatching(binding, spentAccessToken) { !owner.isRetired && generation === owner }
                } catch (_: TokenStoreException) {
                    false
                } finally {
                    settleDrainedRetirements(vault)
                }
            },
            spentRefreshTokens = spentRefreshTokens(owner),
        )
        return transport
    }

    /**
     * Exchange mode for one transport. The homeserver, the vault slot and the expected Matrix user all come
     * from the organisation's newest tenant that is not deleted (its slug can differ from the organisation's).
     * Core's advertised URL is checked before anything is sent; without a usable one nothing is sent.
     */
    private fun exchangeMode(
        org: MemberOrganisation,
        owner: AcceptedOwner,
        requester: CoreRequester,
        fence: SessionFence,
        matrixDomain: String,
        isActive: () -> Boolean,
        vaultReadFailed: java.util.concurrent.atomic.AtomicBoolean,
        cancelExchange: Boolean,
        deviceId: String,
    ): MatrixExchangeMode? {
        val client = matrixSessionExchange.client ?: return null
        val vault = rustSessionVault ?: return null
        val issuer = owner.session.issuer
        // The session, not the conversation: an access that ends after its channel closed is still purged.
        val sessionActive = { !owner.isRetired && generation === owner }
        val store = client.store
        val subject = owner.cachedAuthenticatedSubject() ?: owner.authenticatedSubject()
        val tenantKey = exchangeTenantKey(issuer, subject, org.id)
        // Taken on a worker, at first use: it throws [MatrixExchangeStorageException] while an ended session's
        // exchange state is still owed its removal, so nothing of that session is read or written meanwhile.
        val scope = { exchangeScopeFor(owner) }
        return MatrixExchangeMode(
            resolve = resolve@{
                val tenant = (fetchTenant(CoreTenantClient(requester), org.id) as? TenantResolution.Tenant)?.tenant
                    ?: return@resolve null
                val subject = owner.cachedAuthenticatedSubject() ?: owner.authenticatedSubject() ?: return@resolve null
                val serverName = tenant.serverName(matrixDomain)
                val account = try { VaultAccount(serverName, "@$subject:$serverName") } catch (_: VaultV2Failure) { return@resolve null }
                val binding = SessionVaultBinding(issuer, account, org.id, deviceId)
                val endpoint = MatrixSessionExchangeEndpoint.validate(tenant.exchangeUrl, serverName)
                val signOutKey = "$issuer\n$serverName"
                if (endpoint == null) advertisedSignOut.remove(signOutKey) else advertisedSignOut[signOutKey] = endpoint.signOutUrl
                MatrixExchangeBinding(
                    serverSlug = tenant.slug,
                    exchange = endpoint?.let { checked ->
                        exchange@{ _: MatrixExchangeReason, onAccessEnded: () -> Unit, owedLogouts: MutableList<() -> Unit> ->
                            val realm = try { scope() } catch (_: MatrixExchangeStorageException) {
                                return@exchange MatrixExchangeOutcome.StorageUnavailable
                            } ?: throw MatrixClientException(MatrixClientError.SIGNED_OUT)
                            val installationId = installationId(vault, binding, isActive)
                            val admission = SignOutIntent(issuer, subject, checked.homeserverOrigin,
                                serverName, checked.signOutUrl, installationId)
                            val perform = { admit: (SignOutIntent, SessionFence) -> Boolean ->
                                client.exchange(checked, serverName, account.userId, installationId,
                                    idToken = { freshIdToken(owner) }, fence = fence, scope = realm,
                                    waitOutside = true, sessionActive = sessionActive, onAccessEnded = onAccessEnded,
                                    owedLogouts = owedLogouts,
                                    beforeAttempt = { admit(admission, fence) },
                                    forgetAdmission = { signOutIntents?.forgetAdmission(admission) }, cancelInFlight = cancelExchange)
                            }
                            try {
                                val outcome = if (signOutIntents == null) perform { _, _ -> false } else {
                                    if (!replaySignOuts(owner, grantDefinitelyAbsent = true, fence = fence, issuerFilter = issuer)) throw SignOutPendingException()
                                    signOutIntents.beforeExchange(issuer, signOutGrant(owner), fence, perform)
                                }
                                // Confirm ALL issuers' sign-out intents are empty before clearing hasPendingSignOutReplay!
                                val intentsStore = signOutIntents
                                val allSignOutIntentsEmpty = intentsStore == null ||
                                    runCatching { intentsStore.pending(null).isEmpty() }.getOrDefault(false)
                                main.execute { if (!closed && generation === owner) publishSignOutFinishing(replayComplete = allSignOutIntentsEmpty) }
                                outcome
                            } catch (_: SignOutPendingException) {
                                main.execute { if (!closed && generation === owner) publishSignOutFinishing(false) }
                                throw MatrixClientException(MatrixClientError.SIGN_OUT_FINISHING)
                            } catch (_: TokenStoreException) {
                                MatrixExchangeOutcome.StorageUnavailable
                            }
                        }
                    },
                    loadVault = {
                        if (!isActive()) null
                        else try {
                            val restored = vault.open(binding, isActive)?.session?.let { persistedSession(it, account) }
                            vaultReadFailed.set(false)
                            restored?.takeIf { isActive() }?.encodeVaultBytes()
                        } catch (_: TokenStoreException) {
                            // An outage, never an empty slot: nothing exchanges or signs in over it.
                            vaultReadFailed.set(true)
                            throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
                        } catch (_: MatrixClientException) {
                            vaultReadFailed.set(true)
                            throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
                        } finally { settleDrainedRetirements(vault) }
                    },
                    saveVault = { bytes ->
                        sealAfterRetirements(vault, binding) { sealIntoVault(vault, bytes, binding, isActive, vaultReadFailed) }
                    },
                    renewalDue = { held ->
                        vault.open(binding, isActive)?.session?.let { record ->
                            record.deviceId.startsWith("KDR") && record.accessToken == held.accessToken &&
                                clockUnixSeconds() * 1000L - record.issuedAtMs >= MatrixReexchangeJobService.INTERVAL_MS
                        } == true
                    },
                    saveExchangedVault = { bytes ->
                        sealAfterRetirements(vault, binding) {
                            vault.sealExchangedIfActive(bytes, binding, isActive)
                        }.also { saved ->
                            if (saved) signOutIntents?.admissions(issuer)?.filter { it.subject == subject && it.serverName == serverName }
                                ?.forEach { signOutIntents.forgetAdmission(it) }
                        }
                    },
                    endAccess = { endHomeserverAccess(vault, binding, sessionActive) },
                    logout = client::logout,
                    pause = { millis -> client.pause(millis, fence) },
                )
            },
            fallbackAvailable = matrixSessionExchange.fallbackAvailable,
            accountFor = { serverName -> exchangeAccount(owner, subject, org.id, serverName) },
            rememberTenant = { slug -> rememberExchangeTenant(owner, subject, org.id, slug) },
            rememberedTenant = { rememberedTenant(owner, tenantKey, org.id, store, scope) },
            // Memory only (no disk, no lock): asked on the main thread just before the browser shows.
            rememberedTenantNow = {
                exchangeAccounts.tenant(tenantKey)?.let { slug ->
                    exchangeAccounts.existingAccount("$issuer\n@${subject.orEmpty()}:$slug.$matrixDomain")
                }
            },
            tenantPublishReadLock = exchangeAccounts.tenantPublishLock.readLock(),
        )
    }

    private fun exchangeTenantKey(issuer: String, subject: String?, organisationId: String): String =
        "$issuer\n$subject\n${organisationId.lowercase()}"

    /**
     * The tenant [organisationId] last resolved to for [owner], read from disk at most once per process and key:
     * what that read found (a slug, or none) is held in memory from then on, so a slug a sibling wrote to disk but
     * has not yet published (under the publication write lock) never appears between two reads of one section
     * holding the read lock. The disk read runs with no lock held; a failed read is never held (it throws again).
     */
    private fun rememberedTenant(
        owner: AcceptedOwner,
        tenantKey: String,
        organisationId: String,
        store: MatrixSessionExchangeDeadlines,
        scope: () -> MatrixExchangeScope?,
    ): String? {
        fun held(): MatrixTenantLookup = exchangeAccounts.tenantLookup(tenantKey)
        when (val lookup = held()) {
            is MatrixTenantLookup.Found -> return lookup.slug
            MatrixTenantLookup.KnownAbsent -> return null
            MatrixTenantLookup.Unloaded -> Unit
        }
        // The first read from disk runs under the read side of the publication lock: a writer holds the write side
        // from its disk write to its publication, so no slug is read here before it is published.
        return exchangeAccounts.tenantPublishLock.readLock().withLock {
            when (val lookup = held()) {
                is MatrixTenantLookup.Found -> return@withLock lookup.slug
                MatrixTenantLookup.KnownAbsent -> return@withLock null
                MatrixTenantLookup.Unloaded -> Unit
            }
            val realm = scope() ?: return@withLock null
            val read = store.readTenant(realm, organisationId)
            // Held only for the owner that is still the session: a read that overtook the sign-out's clear never
            // leaves an ended session's tenant (or its absence) for the next one.
            synchronized(vaultStateLock) {
                if (owner.isRetired || generation !== owner) read
                else exchangeAccounts.cacheTenantIfUnloaded(tenantKey, read)
            }
        }
    }

    /**
     * The process's shared [MatrixExchangeAccount] of [serverName] for [owner]'s member ([subject] as its transport
     * was built with), created with [owner]'s own record closures. Admitted under [vaultStateLock], where every
     * owner retirement happens: a retired owner answering late never registers its closures in the shared map,
     * where a newer session of the same member would find them.
     * @throws MatrixClientException [MatrixClientError.SIGNED_OUT] once [owner] is retired.
     */
    internal fun exchangeAccount(owner: AcceptedOwner, subject: String?, organisationId: String, serverName: String): MatrixExchangeAccount {
        val issuer = owner.session.issuer
        val store = matrixSessionExchange.client?.store
        val vault = rustSessionVault
        val sessionActive = { !owner.isRetired && generation === owner }
        val scope = { exchangeScopeFor(owner) }
        return synchronized(vaultStateLock) {
            if (!sessionActive()) throw MatrixClientException(MatrixClientError.SIGNED_OUT)
            exchangeAccounts.account("$issuer\n@${subject.orEmpty()}:$serverName") {
                if (subject == null || store == null || vault == null) MatrixExchangeAccount()
                else MatrixExchangeAccount(MatrixExchangeAccountRecord(
                    read = { store.readAccount(scope() ?: throw MatrixClientException(MatrixClientError.SIGNED_OUT), serverName) },
                    write = { state -> sessionActive() && scope()?.let { store.writeAccount(it, serverName, state) } == true },
                    // An earlier process's pending removal: the slot is named without a tenant read.
                    remove = { removeEndedSession(vault, issuer, subject, serverName, organisationId, sessionActive) },
                    readRefused = { store.readRefused(scope() ?: throw MatrixClientException(MatrixClientError.SIGNED_OUT), serverName) },
                    writeRefused = { digests -> sessionActive() && scope()?.let { store.writeRefused(it, serverName, digests) } == true },
                ))
            }
        }
    }

    /**
     * Keeps [slug] as the tenant [organisationId] resolved to for [owner] ([subject] as its transport was built
     * with). Kept in memory only once this realm session was admitted and the slug is on disk: a retired owner
     * answering late is refused (false) and never overwrites the tenant a newer session of the same member
     * remembers. The slug is written outside [vaultStateLock] (a write never holds a sign-out back); the final
     * admission and the publication run together under it, where every owner retirement happens, so an owner
     * retired after its write publishes nothing. Throws [MatrixExchangeStorageException] when the slug cannot
     * be made durable.
     */
    internal fun rememberExchangeTenant(owner: AcceptedOwner, subject: String?, organisationId: String, slug: String): Boolean {
        val store = matrixSessionExchange.client?.store ?: return false
        val realm = exchangeScopeFor(owner) ?: return false
        // One writer at a time, from the disk write to the publication: the slug kept in memory is always the
        // one left on disk, whichever of two concurrent resolutions writes last.
        val tenantKey = exchangeTenantKey(owner.session.issuer, subject, organisationId)
        synchronized(tenantWriteLock(owner)) {
            if (owner.isRetired || generation !== owner) return false
            // Written and published under the write side of the tenant-publication lock: a transport between the
            // comparison of its locked accounts and the commit of its seal holds the read side, and a first read
            // from disk takes it too, so no tenant appears unseen there, and no incoming slug is ever read back
            // before it is published (or after its write failed).
            exchangeAccounts.tenantPublishLock.writeLock().withLock {
                // What the disk held before this write is held in memory first: a write that fails after its slug
                // reached the disk never becomes what a later first read finds.
                if (exchangeAccounts.tenantLookup(tenantKey) == MatrixTenantLookup.Unloaded) {
                    val prior = store.readTenant(realm, organisationId)
                    synchronized(vaultStateLock) {
                        if (owner.isRetired || generation !== owner) return false
                        exchangeAccounts.cacheTenantIfUnloaded(tenantKey, prior)
                    }
                }
                if (!store.writeTenant(realm, organisationId, slug)) return false
                synchronized(vaultStateLock) {
                    if (owner.isRetired || generation !== owner) return false
                    exchangeAccounts.rememberTenant(tenantKey, slug)
                }
            }
        }
        return true
    }

    /** The remembered tenant as [owner]'s transports read it (memory first, the disk at most once); for tests. */
    internal fun readRememberedExchangeTenant(owner: AcceptedOwner, subject: String?, organisationId: String): String? {
        val store = matrixSessionExchange.client?.store ?: return null
        return rememberedTenant(owner, exchangeTenantKey(owner.session.issuer, subject, organisationId), organisationId, store) {
            exchangeScopeFor(owner)
        }
    }

    /** What this process holds for [organisationId]'s remembered tenant (unread, known absent, or a slug); for tests. */
    internal fun exchangeTenantLookup(issuer: String, subject: String?, organisationId: String): MatrixTenantLookup =
        exchangeAccounts.tenantLookup(exchangeTenantKey(issuer, subject, organisationId))

    /** The tenant-publication lock every transport of this process shares; for tests. */
    internal val exchangeTenantPublishLock: java.util.concurrent.locks.ReentrantReadWriteLock
        get() = exchangeAccounts.tenantPublishLock

    /** The tenant slug this process remembers for [organisationId] of [issuer]'s [subject]; null when none. */
    internal fun rememberedExchangeTenant(issuer: String, subject: String?, organisationId: String): String? =
        exchangeAccounts.tenant(exchangeTenantKey(issuer, subject, organisationId))

    /** The exchange store's realm session of [owner]: one per accepted owner, begun on its first use. */
    private fun exchangeScopeFor(owner: AcceptedOwner): MatrixExchangeScope? {
        val store = matrixSessionExchange.client?.store ?: return null
        val subject = owner.cachedAuthenticatedSubject() ?: owner.authenticatedSubject() ?: return null
        synchronized(vaultStateLock) {
            exchangeScope?.takeIf { it.first === owner && it.second.subject == subject }?.let { return it.second }
            if (owner.isRetired || generation !== owner) return null
            settleOwedExchangeCleanupLocked(store, owner.session.issuer)
            return store.beginSession(owner.session.issuer, subject).also { exchangeScope = owner to it }
        }
    }

    /**
     * Callers hold [vaultStateLock]. Finishes the removal an ended session of [issuer] still owes (in this process
     * or an earlier one) before any session of that issuer reads the store again.
     * @throws MatrixExchangeStorageException while the removal, or the flag that records it, cannot finish.
     */
    private fun settleOwedExchangeCleanupLocked(store: MatrixSessionExchangeDeadlines, issuer: String) {
        val flag = sessionStateDir?.let { exchangeCleanupFlag(it, issuer) }
        val flagged = flag?.let { file ->
            val path = file.toPath()
            when {
                java.nio.file.Files.exists(path) -> true
                java.nio.file.Files.notExists(path) -> false
                else -> throw MatrixExchangeStorageException("clean-up flag unreadable")
            }
        } ?: false
        if (!flagged && issuer !in owedExchangeCleanups) {
            // No flag left, but an earlier deletion's sync may still be owed (an earlier process's included).
            if (flag != null && !stateDirDeletionSynced && flag.absoluteFile.parentFile?.isDirectory == true &&
                !deleteFlagDurablyLocked(flag)) throw MatrixExchangeStorageException("clean-up flag sync owed")
            return
        }
        if (!store.beginRetirement(issuer).forget()) throw MatrixExchangeStorageException("clean-up owed")
        if (flag != null && !deleteFlagDurablyLocked(flag)) throw MatrixExchangeStorageException("clean-up flag kept")
        owedExchangeCleanups.remove(issuer)
    }

    /** What [oweExchangeCleanupLocked] recorded: the debt's serial, and whether its flag reached the disk. */
    private class OwedExchangeCleanup(val serial: Long, val flagPersisted: Boolean)

    /**
     * Callers hold [vaultStateLock]. Records that [issuer]'s ended sessions owe their exchange state's removal:
     * always in the process, and on disk where [sessionStateDir] takes the flag. A flag that could not be
     * written or synced is reported, never taken as kept.
     */
    private fun oweExchangeCleanupLocked(issuer: String): OwedExchangeCleanup {
        val serial = ++exchangeCleanupSerial
        owedExchangeCleanups[issuer] = serial
        val dir = sessionStateDir ?: return OwedExchangeCleanup(serial, flagPersisted = true)
        val persisted = try {
            ensureFlagDirectoryLocked(dir)
            val flag = exchangeCleanupFlag(dir, issuer)
            java.io.FileOutputStream(flag).use { out -> out.write(byteArrayOf('1'.code.toByte())); out.fd.sync() }
            // The flag's link in its directory is durable only once the directory itself is synced.
            syncDirectory(dir.toPath())
            pendingFlagDeleteSyncs -= flag.absolutePath
            // The same sync made every earlier deletion in the directory durable.
            stateDirDeletionSynced = true
            true
        } catch (_: java.io.IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
        return OwedExchangeCleanup(serial, persisted)
    }

    /** Callers hold [vaultStateLock]. The removal owed under [serial] finished; a later retirement still owes its own. */
    private fun settleExchangeCleanupLocked(issuer: String, serial: Long) {
        if (owedExchangeCleanups[issuer] != serial) return
        val dir = sessionStateDir
        if (dir == null || deleteFlagDurablyLocked(exchangeCleanupFlag(dir, issuer))) owedExchangeCleanups.remove(issuer)
    }

    /**
     * Callers hold [vaultStateLock]. Creates [dir] with its missing parents, then syncs, outermost first, the parent
     * of each directory created; a parent whose sync failed stays owed until one succeeds, so a retry never skips it.
     */
    private fun ensureFlagDirectoryLocked(dir: File) {
        val missing = ArrayList<File>()
        var cursor: File? = dir.absoluteFile
        while (cursor != null && !cursor.isDirectory) {
            missing += cursor
            cursor = cursor.parentFile
        }
        for (created in missing.asReversed()) created.parentFile?.let { pendingFlagParentSyncs += it }
        if (missing.isNotEmpty() && !dir.mkdirs() && !dir.isDirectory) throw java.io.IOException("no directory")
        for (parent in pendingFlagParentSyncs.toList()) {
            syncDirectory(parent.toPath())
            pendingFlagParentSyncs -= parent
        }
    }

    /**
     * Callers hold [vaultStateLock]. Deletes a clean-up [flag] and syncs its directory; false while either fails. A
     * deletion whose sync failed stays owed: a retry that finds nothing left to delete still syncs before it counts.
     */
    private fun deleteFlagDurablyLocked(flag: File): Boolean = try {
        val key = flag.absolutePath
        if (java.nio.file.Files.deleteIfExists(flag.toPath())) {
            pendingFlagDeleteSyncs += key
            stateDirDeletionSynced = false
        }
        if (key in pendingFlagDeleteSyncs || !stateDirDeletionSynced) {
            val dir = flag.absoluteFile.parentFile
            if (dir.isDirectory) syncDirectory(dir.toPath())
            pendingFlagDeleteSyncs -= key
            stateDirDeletionSynced = true
        }
        true
    } catch (_: java.io.IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    /** One flag per issuer, named by a digest of it (no identifier is written in a file name). */
    private fun exchangeCleanupFlag(dir: File, issuer: String): File = File(dir, "exchange-cleanup-" +
        java.security.MessageDigest.getInstance("SHA-256").digest(issuer.toByteArray(Charsets.UTF_8))
            .take(16).joinToString("") { "%02x".format(it) } + ".flag")

    /** Removes [serverName]'s session of [subject] from the vault, while the realm session holds. */
    private fun removeEndedSession(vault: RustSessionVault, issuer: String, subject: String, serverName: String,
        organisationId: String, sessionActive: () -> Boolean): Boolean {
        val account = try { VaultAccount(serverName, "@$subject:$serverName") } catch (_: VaultV2Failure) { return false }
        val deviceId = try { loadOrCreateVaultDeviceId() } catch (_: TokenStoreException) { return false }
        return endHomeserverAccess(vault, SessionVaultBinding(issuer, account, organisationId, deviceId), sessionActive)
    }

    /**
     * The realm session of [issuer] ended: its exchange state (endpoint deadlines and retry counts, account
     * ends, remembered tenants) goes with it, so the next sign-in starts afresh. Retired here, synchronously:
     * an answer of the ended session still in flight records nothing from now on, and the clean-up on the
     * worker removes only what the ended sessions recorded, never what a later sign-in records. A removal that
     * cannot finish stays owed, in memory and flagged on disk: the issuer's next session (in this process or a
     * later one) finishes it before reading the store, and fails closed until it can. The process's shared
     * account states go in [endCore].
     *
     * Where the flag cannot be made durable, the removal runs here, at once: a process stopped before the
     * worker ran would otherwise lose the debt and revive the ended session's records. False when neither the
     * flag nor that removal could be committed: the caller reports the sign-out's wipe as incomplete, and the
     * debt stays owed in this process.
     */
    private fun retireExchangeState(issuer: String?): Boolean {
        synchronized(vaultStateLock) { exchangeScope = null }
        val store = matrixSessionExchange.client?.store ?: return true
        if (issuer == null) return true
        // Owed (and flagged on disk) before the retirement: a removal that fails, or never runs because the
        // process stops, is finished before the issuer's next session reads the store.
        val owed = synchronized(vaultStateLock) { oweExchangeCleanupLocked(issuer) }
        val retirement = store.beginRetirement(issuer)
        if (!owed.flagPersisted) {
            val removed = try { retirement.forget() } catch (_: RuntimeException) { false }
            if (removed) synchronized(vaultStateLock) { settleExchangeCleanupLocked(issuer, owed.serial) }
            return removed
        }
        workers.execute {
            val removed = try { retirement.forget() } catch (_: RuntimeException) { false }
            if (removed) synchronized(vaultStateLock) { settleExchangeCleanupLocked(issuer, owed.serial) }
        }
        return true
    }

    /** The issuer's `installation_id`, read from its vault entry (made there on first use). */
    private fun installationId(vault: RustSessionVault, binding: SessionVaultBinding, isActive: () -> Boolean): String {
        val slot = try { vault.open(binding, isActive) } catch (_: TokenStoreException) {
            throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
        } finally { settleDrainedRetirements(vault) }
        return slot?.installationId ?: throw MatrixClientException(MatrixClientError.SIGNED_OUT)
    }

    /** One forced refresh, and its ID token taken once; null when the realm cannot give one now. */
    private fun freshIdToken(owner: AcceptedOwner): String? =
        try { owner.refreshWithIdToken().takeIdToken() } catch (_: AccessTokenException) { null }

    /**
     * `403 access-ended`: only this homeserver's session and the pushers it recorded go, in the vault and in
     * memory. Other homeservers' sessions, the `installation_id` and the realm grant stay. [sessionActive] is
     * the realm session's, not a conversation's. True once the vault no longer holds the session; a storage
     * failure or a skipped removal returns false (or throws), and the shared account keeps it pending.
     */
    private fun endHomeserverAccess(vault: RustSessionVault, binding: SessionVaultBinding, sessionActive: () -> Boolean): Boolean {
        val ended = binding.account
        if (activeMatrixSession?.let { it.serverName == ended.serverName && it.userId == ended.userId } == true) {
            activeMatrixSession = null
            reportSenderCache?.invalidated = true
            runCatching {
                main.execute {
                    if (!closed) {
                        clearReportSenderCache()
                        if (voiceCallSnapshot.target?.organisationId == binding.organisationId) {
                            disconnectVoiceCallForSessionBoundary()
                        }
                    }
                }
            }
        }
        activeConversationMatrixSession?.second?.let { ref ->
            val current = ref.get()
            if (current != null && current.serverName == ended.serverName && current.userId == ended.userId) {
                ref.compareAndSet(current, null)
                reportSenderCache?.invalidated = true
                runCatching { main.execute { if (!closed) clearReportSenderCache() } }
            }
        }
        return try { vault.removeSessionIfActive(binding, isActive = sessionActive) } finally { settleDrainedRetirements(vault) }
    }

    private fun coreClients(owner: AcceptedOwner): CoreClients? {
        val origin = deployment.coreApiOrigin ?: return null
        val requester = try { CoreRequester(origin, DevelopmentBuild.loopback, owner) }
            catch (_: IllegalArgumentException) { return null }
        return CoreClients(
            requester,
            CoreMeClient(requester),
            CoreWorkspaceClient(requester),
            CoreProximityClient(requester),
            PushWakeupCoordinator(requester),
            CoreInvitationsClient(requester, DevelopmentBuild.loopback),
            CoreMembershipsClient(requester),
        )
    }

    private fun configureSessionCoordinators(organisationId: String?) {
        val currentOpenOrg = activeConversation?.scope?.organisationId
        if (currentOpenOrg != null && currentOpenOrg != organisationId) {
            clearReportSenderCache()
            closeChannel()
        }
        val previousVaultOrg = activeVaultOrganisationId
        if (organisationId != null && previousVaultOrg != null && previousVaultOrg != organisationId) {
            // Switching workspace keeps every vault entry: each workspace's session stays sealed in its slot.
            rotateSessionFence()
            clearReportSenderCache()
            closeChannel()
            disconnectVoiceCallForSessionBoundary()
            stopWorkspaceMessages()
            activeMatrixSession = null
        }
        if (organisationId == null) {
            disconnectVoiceCallForSessionBoundary()
        }
        if (organisationId != null && previousVaultOrg != organisationId) {
            activeVaultOrganisationId = organisationId
            migrateOnFirstOpen(organisationId)
        }
        runCatching { telecomCoordinator.configureOrganisation(organisationId) }
        val activeReg = activePushRegistration
        val coreOrigin = deployment.coreApiOrigin
        if (organisationId != null && activeReg != null && coreOrigin != null) {
            val lang = java.util.Locale.getDefault().language.takeIf {
                it.length in 2..8 && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' }
            } ?: "en"
            runCatching {
                MatrixPusherRegistration.forCoreGateway(
                    coreOrigin = coreOrigin,
                    pushkey = activeReg.pushkey,
                    appId = activeReg.appId,
                    organisationId = organisationId,
                    lang = lang,
                )
            }.getOrNull()?.let { telecomCoordinator.provisionMatrixPusher(it) }
        }
        runCatching { proximityV2Controller.configureOrganisation(organisationId) }
        inviteCoordinator.configureOrganisation(organisationId)
        passkeyCoordinator.configureOrganisation(organisationId)
    }

    private fun rotateSessionFence(): SessionFence {
        val previous = activeSessionFence
        activeSessionFence = SessionFence()
        navigationFenceId = java.util.UUID.randomUUID().toString()
        previous.invalidate()
        failedSendStore = FailedSendStore(activeSessionFence)
        return previous
    }

    /** Closes the ended session's requester, once: a request still in flight finishes and is fenced. */
    private fun endCore(clearExchangeAccounts: Boolean = true, clearPendingInvite: Boolean = true) {
        leaveProximitySession()
        proximityPermissionsPrompted = false
        voluntaryProximityController?.updateStatusNote("")
        loadedWorkspaceKey = null
        closeChannel()
        resetParityControllers(clearPendingInvite = clearPendingInvite)
        disconnectVoiceCallForSessionBoundary()
        stopWorkspaceMessages()
        if (clearExchangeAccounts) {
            // Every end of a session comes through here; only a rebuild for the same owner keeps the list.
            clearBlockedMembers()
            pendingWorkspaceSignOuts.clear()
            runningWorkspaceSignOuts.clear()
            if (!hasPendingFailedIssuerCleanups()) {
                workspaceSignOutNotice = null
            }
            // Never while a transport is between the comparison of its locked accounts and its committed seal.
            exchangeAccounts.tenantPublishLock.writeLock().withLock { synchronized(vaultStateLock) { exchangeAccounts.clear() } }
        }
        configureSessionCoordinators(null)
        core?.requester?.close()
        core = null
    }

    /**
     * The `KDV2` slot of [owner]'s account in [organisation]: the issuer, the Matrix account
     * `@{subject}:{slug}.{matrix domain}`, and the local device that authenticates a legacy item. Null
     * when any part is unknown or invalid.
     */
    private fun vaultBinding(organisation: MemberOrganisation?, owner: AcceptedOwner?, storedDeviceId: String? = null): SessionVaultBinding? {
        val issuer = owner?.session?.issuer ?: return null
        val account = vaultAccount(organisation, owner) ?: return null
        val org = organisation ?: return null
        // A local device ID that cannot be read is not replaced: the legacy item it authenticates waits.
        val deviceId = storedDeviceId ?: try { loadOrCreateVaultDeviceId() } catch (_: TokenStoreException) { return null }
        return SessionVaultBinding(issuer, account, org.id, deviceId)
    }

    /**
     * [owner]'s Matrix account in [organisation], `@{subject}:{slug}.{matrix domain}`: the slot in its
     * issuer's entry. Touches no file: a sign-out uses it to name the session it logs out.
     */
    private fun vaultAccount(organisation: MemberOrganisation?, owner: AcceptedOwner?): VaultAccount? =
        vaultAccountForSubject(organisation, owner?.cachedAuthenticatedSubject() ?: owner?.authenticatedSubject())

    private fun vaultAccountForSubject(organisation: MemberOrganisation?, subject: String?): VaultAccount? {
        val sub = subject ?: return null
        val org = organisation ?: return null
        val domain = deployment.coreApiOrigin?.let { MatrixRoomClient.deriveMatrixDomain(it, DevelopmentBuild.loopback) } ?: return null
        val server = "${org.slug.lowercase()}.${domain.lowercase()}"
        return try { VaultAccount(server, "@$sub:$server") } catch (_: VaultV2Failure) { null }
    }

    /**
     * Records the vault retirement of a session that just ended, before anything can sign in again: see
     * [RustSessionVault.beginRetirement]. An unknown ended issuer retires every entry. Null without a vault.
     */
    private fun beginVaultRetirement(
        issuer: String?,
        legacyOrganisations: List<String>,
        retiringFence: SessionFence,
        logoutAccount: VaultAccount? = null,
        sealSignOut: ((String, List<Pair<VaultAccount, MatrixSessionRecord>>) -> Unit)? = null,
        sealSignOutForIssuer: ((String, String, List<Pair<VaultAccount, MatrixSessionRecord>>) -> Unit)? = null,
        finalizeSealSignOut: (() -> Unit)? = null,
        legacyOrganisationIssuers: Map<String, Set<String>> = emptyMap(),
    ): VaultRetirement? {
        val vault = rustSessionVault ?: return null
        return vault.beginRetirement(
            issuer = issuer,
            legacyOrganisationIds = legacyOrganisations,
            logoutAccount = logoutAccount,
            sealSignOut = sealSignOut,
            sealSignOutForIssuer = sealSignOutForIssuer,
            finalizeSealSignOut = finalizeSealSignOut,
            legacyOrganisationIssuers = legacyOrganisationIssuers,
        ) { retiringFence.invalidate() }
    }

    /** The first open of a workspace migrates its legacy item, even if no conversation opens. Storage errors wait for the next open. */
    private fun migrateOnFirstOpen(organisationId: String) {
        val vault = rustSessionVault ?: return
        val binding = vaultBinding(activeMemberOrganisation?.takeIf { it.id == organisationId }, generation) ?: return
        val fence = activeSessionFence
        workers.execute {
            try { runCatching { vault.open(binding) { !fence.isInvalidated } } } finally { settleDrainedRetirements(vault) }
        }
    }

    /**
     * The ending session's Matrix session for the logout call: read before its retirement runs, or the
     * copy kept by a replacement's open that ran the retirement first.
     */
    private fun readPersistedMatrixSessionForLogout(account: VaultAccount?, retirement: VaultRetirement?): PersistedMatrixSession? {
        val vault = rustSessionVault ?: return null
        val target = account ?: return null
        val ending = retirement ?: return null
        return runCatching { vault.sessionBeforeRetirement(ending)?.let { persistedSession(it, target) } }.getOrNull()
    }

    /**
     * Called after an operation releases the vault. Remove completed scopes before a restart can
     * wipe a replacement session. Never called with the vault's lock held.
     */
    private fun settleDrainedRetirements(vault: RustSessionVault): Boolean =
        synchronized(vaultStateLock) { settleDrainedRetirementsLocked(vault) }

    /** The marker check and seal share the lock with recovery and marker writes. */
    private fun sealAfterRetirements(vault: RustSessionVault, binding: SessionVaultBinding, seal: () -> Boolean): Boolean =
        synchronized(vaultStateLock) {
            if (!settleDrainedRetirementsLocked(vault)) return@synchronized false
            val dir = sessionStateDir
            if (dir != null) {
                val scopes = try {
                    if (java.nio.file.Files.notExists(SessionStorage.unwipedMarkerFile(dir).toPath())) emptyMap()
                    else readRecoveryMarkerLocked().scopes
                } catch (_: TokenStoreException) {
                    return@synchronized false
                } catch (_: SecurityException) {
                    return@synchronized false
                }
                if (scopes.containsKey(null) || scopes.containsKey(binding.issuer)) return@synchronized false
            }
            seal()
        }

    /** Callers hold [vaultStateLock]. */
    private fun settleDrainedRetirementsLocked(vault: RustSessionVault?, afterWipe: Boolean = false): Boolean {
        if (!afterWipe && pendingMarkerRetirements.isEmpty() && !markerCleanupPending) return true
        val drained = pendingMarkerRetirements.filter { vault?.isPending(it) == false }
        pendingMarkerRetirements.removeAll(drained)
        if (pendingMarkerRetirements.isEmpty() && !globalWipeFailed && !grantRemovalPending) {
            return clearVaultUnwipedMarkerLocked().also { markerCleanupPending = !it }
        }
        if (drained.isNotEmpty() && !globalWipeFailed && !pruneRecoveryMarkerLocked(drained)) {
            // Keep the completed retirements available to retry the marker write.
            pendingMarkerRetirements.addAll(drained)
            return false
        }
        return true
    }

    private fun pruneRecoveryMarkerLocked(drained: List<VaultRetirement>): Boolean {
        val dir = sessionStateDir ?: return true
        val marker = try {
            if (java.nio.file.Files.notExists(SessionStorage.unwipedMarkerFile(dir).toPath())) return true
            readRecoveryMarkerLocked()
        } catch (_: TokenStoreException) {
            return false
        } catch (_: SecurityException) {
            return false
        }
        if (marker.scopes.containsKey(null)) return true
        val pendingIssuers = pendingMarkerRetirements.mapTo(HashSet()) { it.issuer }
        val completedIssuers = drained.map { it.issuer }.filterNot { it in pendingIssuers }
        val remaining = marker.scopes - completedIssuers
        return remaining == marker.scopes || writeRecoveryMarkerLocked(RecoveryMarker(remaining))
    }

    /**
     * The local device ID: the Matrix device ID, and the binding that authenticates a legacy `KDV1`
     * item. A new one is minted only when none is stored, and returned only once it is durably written.
     * @throws TokenStoreException when the stored one cannot be read, or a new one cannot be written:
     * never replaced then, since the legacy item stays bound to the stored one.
     */
    private fun loadOrCreateVaultDeviceId(): String = synchronized(vaultStateLock) {
        val dir = sessionStateDir
        if (dir != null) {
            val file = SessionStorage.vaultDeviceIdFile(dir)
            val existing = readVaultDeviceIdLocked(file)
            if (existing != null && TrustPolicy.canonicalNonNilUUID(existing)) return existing
            // Absent, or written partially by an interrupted mint: nothing can be bound to it.
            val fresh = UuidV7Identifier.mint().toString()
            writeVaultDeviceIdLocked(dir, file, fresh)
            return fresh
        }
        val mem = inMemoryVaultDeviceId
        if (mem != null) return mem
        return UuidV7Identifier.mint().toString().also { inMemoryVaultDeviceId = it }
    }

    /** Callers hold [vaultStateLock]. The stored device ID, or null when none is stored. */
    private fun readVaultDeviceIdLocked(file: File): String? = try {
        String(java.nio.file.Files.readAllBytes(file.toPath()), Charsets.UTF_8).trim()
    } catch (_: java.nio.file.NoSuchFileException) {
        null
    } catch (_: java.io.IOException) {
        throw TokenStoreException("vault device ID unreadable")
    } catch (_: SecurityException) {
        throw TokenStoreException("vault device ID unreadable")
    }

    /** Callers hold [vaultStateLock]. Writes, syncs and renames into place; a failure leaves no ID behind. */
    private fun writeVaultDeviceIdLocked(dir: File, file: File, deviceId: String) {
        val pending = File(dir, file.name + ".pending")
        try {
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw java.io.IOException("no directory")
            java.io.FileOutputStream(pending).use { out ->
                out.write(deviceId.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!pending.renameTo(file)) throw java.io.IOException("rename failed")
            RustSessionVault.fsync(dir)
        } catch (_: java.io.IOException) {
            pending.delete()
            throw TokenStoreException("vault device ID unwritable")
        }
    }

    /** Callers hold [vaultStateLock]. Reads the stored device binding without minting one. */
    private fun storedVaultDeviceIdLocked(): String? {
        val dir = sessionStateDir ?: return inMemoryVaultDeviceId
        return readVaultDeviceIdLocked(SessionStorage.vaultDeviceIdFile(dir))
            ?.takeIf(TrustPolicy::canonicalNonNilUUID)
    }

    private fun persistPushDeviceId(deviceId: String, owner: AcceptedOwner, fence: SessionFence): Boolean =
        synchronized(vaultStateLock) {
            if (closed || generation !== owner || fence.isInvalidated || owner.isRetired) return@synchronized false
            // The push ID now belongs to this session: a late clean-up of an earlier one leaves it.
            sessionLifecycleEpoch.incrementAndGet()
            registeredPushDeviceId = deviceId
            val dir = sessionStateDir ?: return@synchronized true
            runCatching {
                dir.mkdirs()
                val target = SessionStorage.pushDeviceIdFile(dir)
                val pending = File(dir, "${target.name}.pending")
                java.io.FileOutputStream(pending).use { out ->
                    out.write(deviceId.toByteArray(Charsets.UTF_8))
                    out.fd.sync()
                }
                runCatching {
                    java.nio.file.Files.setPosixFilePermissions(
                        pending.toPath(),
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
                    )
                }
                java.nio.file.Files.move(
                    pending.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
                runCatching {
                    java.nio.file.Files.setPosixFilePermissions(
                        target.toPath(),
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
                    )
                }
                RustSessionVault.fsync(dir)
            }.isSuccess
        }

    private fun readPersistedPushDeviceId(): String? = synchronized(vaultStateLock) {
        readPersistedPushDeviceIdLocked()
    }

    /** Callers hold [vaultStateLock]. */
    private fun readPersistedPushDeviceIdLocked(): String? {
        val dir = sessionStateDir ?: return null
        val file = SessionStorage.pushDeviceIdFile(dir)
        if (!file.isFile) return null
        val raw = runCatching { file.readText(Charsets.UTF_8).trim() }.getOrNull() ?: return null
        return raw.takeIf { it.isNotEmpty() }
    }

    private fun effectiveMarkerState(): MarkerState =
        if (vaultNotWiped) MarkerState.PRESENT else unwipedMarkerState()

    private fun unwipedMarkerState(): MarkerState = synchronized(vaultStateLock) {
        val dir = sessionStateDir ?: return MarkerState.ABSENT
        val marker = SessionStorage.unwipedMarkerFile(dir).toPath()
        when {
            java.nio.file.Files.exists(marker) -> MarkerState.PRESENT
            java.nio.file.Files.notExists(marker) -> MarkerState.ABSENT
            else -> MarkerState.UNAVAILABLE
        }
    }

    private data class RecoveryMarker(
        val scopes: Map<String?, List<String>>,
        val globalLegacyOwners: Map<String, Set<String>> = emptyMap(),
    )

    private fun markVaultUnwipedLocked(
        legacyOrganisations: List<String> = emptyList(),
        issuer: String? = null,
        legacyOrgOwners: Map<String, Set<String>> = emptyMap(),
    ): Boolean {
        vaultNotWiped = true
        val dir = sessionStateDir ?: return true
        return runCatching {
            val marker = SessionStorage.unwipedMarkerFile(dir)
            val existing = if (java.nio.file.Files.notExists(marker.toPath())) RecoveryMarker(emptyMap()) else readRecoveryMarkerLocked()
            val updated: RecoveryMarker = when {
                existing.scopes.containsKey(null) || issuer == null -> {
                    val mergedOwners = LinkedHashMap<String, MutableSet<String>>()
                    for ((orgId, owners) in existing.globalLegacyOwners) {
                        mergedOwners.getOrPut(orgId) { LinkedHashSet() }.addAll(owners)
                    }
                    // When escalating from scoped v2/v3 to global "1", preserve every scoped (orgId -> issuer) owner!
                    for ((scopedIssuer, orgIds) in existing.scopes) {
                        if (scopedIssuer != null) {
                            for (orgId in orgIds) {
                                mergedOwners.getOrPut(orgId) { LinkedHashSet() }.add(scopedIssuer)
                            }
                        }
                    }
                    for ((orgId, owners) in legacyOrgOwners) {
                        mergedOwners.getOrPut(orgId) { LinkedHashSet() }.addAll(owners)
                    }
                    val mergedOrgs = (existing.scopes.values.flatten() + legacyOrganisations + mergedOwners.keys).distinct()
                    RecoveryMarker(mapOf(null to mergedOrgs), mergedOwners)
                }
                else ->
                    RecoveryMarker(existing.scopes + (issuer to (existing.scopes[issuer].orEmpty() + legacyOrganisations).distinct()))
            }
            writeRecoveryMarkerLocked(updated)
        }.getOrDefault(false)
    }

    /** Callers hold [vaultStateLock]. */
    private fun writeRecoveryMarkerLocked(markerData: RecoveryMarker): Boolean {
        val dir = sessionStateDir ?: return true
        val scopes = markerData.scopes
        return runCatching {
            dir.mkdirs()
            val marker = SessionStorage.unwipedMarkerFile(dir)
            val content = when {
                scopes.size == 1 && scopes.containsKey(null) -> {
                    val organisations = scopes[null].orEmpty()
                    val lines = ArrayList<String>()
                    lines += "1"
                    val emitted = LinkedHashSet<String>()
                    for ((orgId, owners) in markerData.globalLegacyOwners) {
                        if (!TrustPolicy.canonicalNonNilUUID(orgId)) continue
                        for (ownerIssuer in owners) {
                            if (ownerIssuer.isNotBlank()) {
                                lines += "$orgId\t$ownerIssuer"
                                emitted += orgId
                            }
                        }
                    }
                    for (orgId in organisations) {
                        if (orgId !in emitted && TrustPolicy.canonicalNonNilUUID(orgId)) {
                            lines += orgId
                        }
                    }
                    lines.joinToString("\n")
                }
                scopes.size == 1 -> {
                    val (scope, organisations) = scopes.entries.single()
                    (listOf("v2", checkNotNull(scope)) + organisations).joinToString("\n")
                }
                // One tab-separated issuer and its legacy organisation IDs per line.
                else -> (listOf("v3") + scopes.map { (scope, organisations) ->
                    (listOf(checkNotNull(scope)) + organisations).joinToString("\t")
                }).joinToString("\n")
            }
            val pending = File(dir, marker.name + ".pending")
            java.io.FileOutputStream(pending).use { it.write(content.toByteArray()); it.fd.sync() }
            java.nio.file.Files.move(pending.toPath(), marker.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            dir.parentFile?.parentFile?.let(RustSessionVault::fsync)
            dir.parentFile?.let(RustSessionVault::fsync)
            RustSessionVault.fsync(dir)
        }.isSuccess
    }

    private fun clearVaultUnwipedMarkerLocked(): Boolean {
        val dir = sessionStateDir ?: run {
            vaultNotWiped = false
            return true
        }
        val marker = SessionStorage.unwipedMarkerFile(dir)
        if (!deleteFileStrict(marker)) {
            vaultNotWiped = true
            return false
        }
        vaultNotWiped = false
        return true
    }

    /** Deletes [file] if present; false when deletion or parent lookup fails (e.g. EACCES). */
    private fun deleteFileStrict(file: File): Boolean = try {
        java.nio.file.Files.deleteIfExists(file.toPath())
        true
    } catch (_: java.io.IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    /**
     * Runs an ended session's [retirement] (its issuer's entry, and the legacy item when it is that
     * session's), or uses the refusal marker's scope, then clears the local identifiers. When a newer
     * session's open already ran the retirement, the identifiers are that session's now and stay too.
     *
     * A scoped clean-up ([retirement] set) shares the local identifiers with every other session of the
     * device: it deletes them only when no session started, ended or registered a push ID since its own
     * ended ([retiringEpoch]); and it keeps the device ID while a legacy item it authenticates, or any
     * other issuer's entry, is still stored.
     */
    private fun wipeVaultBlocking(
        clearPushDeviceId: Boolean,
        retiringFence: SessionFence? = null,
        retirement: VaultRetirement? = null,
        retiringEpoch: Long? = null,
    ): Boolean = synchronized(vaultStateLock) {
        var vaultWiped = true
        var globalWipe = retirement?.issuer == null
        val vault = rustSessionVault
        if (vault != null) {
            try {
                if (retirement != null) {
                    if (!vault.retire(retirement, storedVaultDeviceIdLocked()) &&
                        sessionLifecycleEpoch.get() != retiringEpoch) return@synchronized true
                } else {
                    if (pendingMarkerRetirements.isNotEmpty() && !settleDrainedRetirementsLocked(vault))
                        return@synchronized false
                    val recovery: RecoveryMarker
                    val legacyDeviceId: String?
                    try {
                        recovery = readRecoveryMarkerLocked()
                        legacyDeviceId = storedVaultDeviceIdLocked()
                    } catch (_: TokenStoreException) {
                        vaultNotWiped = true
                        return@synchronized false
                    }
                    globalWipe = recovery.scopes.containsKey(null)
                    for ((issuer, organisations) in recovery.scopes) {
                        signOutIntents?.let { intents -> for (admission in intents.admissions(issuer)) {
                            intents.seal(admission)
                            intents.forgetAdmission(admission)
                        } }
                        // A retry in this process still owns the original scoped retirements.
                        for (pending in pendingMarkerRetirements.filter { it.issuer == issuer }) {
                            vault.retire(pending, legacyDeviceId)
                        }
                        vault.retireAndWipe(
                            issuer = issuer,
                            legacyOrganisationIds = organisations,
                            legacyDeviceId = legacyDeviceId,
                            legacyOrganisationIssuers = if (issuer == null) recovery.globalLegacyOwners else emptyMap(),
                            requireLegacySeal = (issuer == null && signOutIntents != null),
                        ) { retiringFence?.invalidate() }
                    }
                }
            } catch (_: TokenStoreException) {
                vaultWiped = false
            }
        } else {
            retiringFence?.invalidate()
        }
        // A newer session's open ran the failed retirement since: the identifiers are that session's.
        if (!vaultWiped && retirement != null && vault?.isPending(retirement) == false) return@synchronized true
        var identifiersCleared = true
        val unchangedSinceEnd = retiringEpoch == null || sessionLifecycleEpoch.get() == retiringEpoch
        val dir = sessionStateDir
        if (globalWipe || unchangedSinceEnd) inMemoryVaultDeviceId = null
        if (dir != null) {
            val deviceFile = SessionStorage.vaultDeviceIdFile(dir)
            val deviceIdUnused = vault?.holdsLegacyItem() != true &&
                (globalWipe || (unchangedSinceEnd && vault?.hasEntries() != true))
            if (deviceIdUnused && !deleteFileStrict(deviceFile)) {
                identifiersCleared = false
            }
            if (clearPushDeviceId && (globalWipe || unchangedSinceEnd)) {
                val pushFile = SessionStorage.pushDeviceIdFile(dir)
                if (!deleteFileStrict(pushFile)) {
                    identifiersCleared = false
                }
            }
            if (globalWipe || unchangedSinceEnd) {
                if (!FileConfidentialTrustStore.wipeAllUnderBaseDir(dir.parentFile)) {
                    identifiersCleared = false
                }
            }
        }
        if (vaultWiped && identifiersCleared) {
            if (globalWipe) {
                globalWipeFailed = false
                pendingMarkerRetirements.clear()
                markerCleanupPending = false
            }
            settleDrainedRetirementsLocked(vault, afterWipe = true)
        } else {
            markerCleanupPending = false
            if (retirement != null && identifiersCleared) pendingMarkerRetirements += retirement
            else if (globalWipe) globalWipeFailed = true
            if (retirement != null) {
                markVaultUnwipedLocked(retirement.legacyOrganisationIds, retirement.issuer, retirement.legacyOrganisationIssuers)
            } else if (globalWipe) {
                markVaultUnwipedLocked(emptyList(), null)
            } else {
                // Scoped recovery from an existing v2/v3 marker failed: preserve the scoped marker on disk.
                vaultNotWiped = true
            }
            false
        }
    }

    /** Callers hold [vaultStateLock]. A read failure leaves the recovery metadata intact. */
    private fun readRecoveryMarkerLocked(): RecoveryMarker {
        val dir = sessionStateDir ?: throw TokenStoreException("sign-out marker unavailable")
        val lines = try {
            java.nio.file.Files.readAllLines(SessionStorage.unwipedMarkerFile(dir).toPath())
        } catch (_: java.io.IOException) {
            throw TokenStoreException("sign-out marker unreadable")
        } catch (_: SecurityException) {
            throw TokenStoreException("sign-out marker unreadable")
        }
        fun scope(fields: List<String>): Pair<String?, List<String>> {
            val issuer = fields.firstOrNull()?.takeIf(String::isNotBlank)
                ?: throw TokenStoreException("sign-out marker issuer missing")
            return issuer to fields.drop(1).filter(TrustPolicy::canonicalNonNilUUID)
        }
        return when (lines.firstOrNull()) {
            "1" -> {
                val orgs = LinkedHashSet<String>()
                val owners = LinkedHashMap<String, MutableSet<String>>()
                for (raw in lines.drop(1)) {
                    val parts = raw.split('\t')
                    val orgId = parts.firstOrNull()?.takeIf(TrustPolicy::canonicalNonNilUUID) ?: continue
                    orgs += orgId
                    val ownerIssuer = parts.getOrNull(1)?.takeIf(String::isNotBlank)
                    if (ownerIssuer != null) {
                        owners.getOrPut(orgId) { LinkedHashSet() }.add(ownerIssuer)
                    }
                }
                RecoveryMarker(mapOf(null to orgs.toList()), owners)
            }
            "v2" -> RecoveryMarker(mapOf(scope(lines.drop(1))))
            // A header alone holds the marker until the disk grant has been removed.
            "v3" -> RecoveryMarker(
                lines.drop(1).associate { scope(it.split('\t')) }
                    .takeIf { it.size == lines.size - 1 }
                    ?: throw TokenStoreException("invalid sign-out marker scopes")
            )
            else -> throw TokenStoreException("invalid sign-out marker")
        }
    }

    private class SignOutRecovery(
        val localComplete: Boolean,
        val complete: Boolean = false,
        val preserveActiveSession: Boolean = false,
    )

    private fun recoverInterruptedSignOut(fence: SessionFence = SessionFence()): SignOutRecovery? {
        when (effectiveMarkerState()) {
            MarkerState.ABSENT -> return null
            MarkerState.UNAVAILABLE -> return SignOutRecovery(false)
            MarkerState.PRESENT -> Unit
        }
        val recoveryService = service ?: return SignOutRecovery(false)
        // Inspect the recovery marker scope BEFORE attempting OIDC grant restore so global recovery
        // can distinguish a permanently keyless .bin left over from a crash mid-wipe (proceed to
        // global cleanup without permanent lockout) from a transient Keystore outage (retry later).
        val initialScopes = synchronized(vaultStateLock) {
            try { readRecoveryMarkerLocked().scopes } catch (_: TokenStoreException) { return SignOutRecovery(false) }
        }
        val isGlobalMarker = initialScopes.containsKey(null)
        val detached = pendingSignOutOwners.keys.firstOrNull { !it.isRetired }
        val accepted = try {
            detached ?: recoveryService.restoreAcceptedForSignOut()
        } catch (error: TokenStoreException) {
            if (isGlobalMarker && !error.isTransient) {
                null
            } else {
                return SignOutRecovery(false)
            }
        }
        val recoveredPushDeviceId = synchronized(vaultStateLock) {
            registeredPushDeviceId ?: readPersistedPushDeviceIdLocked()
        }
        val hasPushInfra = pushCleanupStore != null || pushStateStore != null || pushTransport != null
        val recoveredCapturedPush = CapturedPushTeardown(
            issuer = accepted?.session?.issuer,
            pusher = null,
            coreDeviceId = recoveredPushDeviceId,
        )
        var pushEnqueuedForRecovery = true
        var directCoreDeletedForRecovery = false
        var pushStateWipedForRecovery = true
        val isGlobalRecovery: Boolean
        val preserveActiveSession = synchronized(vaultStateLock) {
            val scopes = try { readRecoveryMarkerLocked().scopes } catch (_: TokenStoreException) { return SignOutRecovery(false) }
            isGlobalRecovery = scopes.containsKey(null)
            val grantRetired = detached != null || isGlobalRecovery || scopes.isEmpty() ||
                (accepted != null && scopes.containsKey(accepted.session.issuer))
            val preserve = !isGlobalRecovery && accepted != null && !grantRetired
            grantRemovalPending = !preserve
            if (accepted != null && grantRetired) pendingSignOutOwners[accepted] = false
            // Persist any orphaned push device ID into the durable cleanup store BEFORE wiping push-device-id.txt!
            if (!preserve && recoveredPushDeviceId != null) {
                pushEnqueuedForRecovery = enqueuePushCleanupDurable(
                    captured = recoveredCapturedPush,
                    owner = accepted,
                    deleteCore = true,
                )
                if (!pushEnqueuedForRecovery && accepted != null) {
                    directCoreDeletedForRecovery = deleteCorePushWithOwner(accepted, recoveredPushDeviceId)
                }
            }
            // Unregister transport BEFORE wiping PushStateStore so UnifiedPushTransport reads its
            // pinned distributor + instanceToken and sends ACTION_DISTRIBUTOR_UNREGISTER, then check
            // PushStateStore.wipe() BEFORE deleting push-device-id.txt!
            if (!preserve && hasPushInfra) {
                runCatching { pushTransport?.unregister() }
                pushStateWipedForRecovery = wipePushStateStoreOnWorker()
            }
            val safeToClearPushDeviceId = !preserve &&
                (pushEnqueuedForRecovery || directCoreDeletedForRecovery) &&
                pushStateWipedForRecovery
            // A captured retirement already carries the issuer and local identifier cleanup.
            val retry = retryVaultSignOut
            if (retry != null && !preserve) {
                if (!retry()) return SignOutRecovery(false)
                retryVaultSignOut = null
            } else if (!wipeVaultBlocking(clearPushDeviceId = safeToClearPushDeviceId)) {
                return SignOutRecovery(false)
            }
            preserve
        }
        if (preserveActiveSession) {
            val complete = replaySignOuts(null, grantDefinitelyAbsent = true, fence = fence, waitForRetry = false,
                excludedIssuer = checkNotNull(accepted).session.issuer)
            return SignOutRecovery(true, complete, preserveActiveSession = true)
        }
        // Replay Core/Matrix push cleanups BEFORE finishRecoveredSignOut / signOutAllStrict retires the owner,
        // and clean up local push state, cooldown, transport, and notifications on global/full recovery.
        val pushOutcome = if (hasPushInfra) {
            replayCapturedPushTeardownWithStatusOnWorker(
                captured = recoveredCapturedPush,
                owner = accepted,
                deleteCore = recoveredPushDeviceId != null,
                unregisterTransport = false,
                wipeStateStore = false,
                directFallbackAlreadyDone = !pushEnqueuedForRecovery && directCoreDeletedForRecovery,
            )
        } else PushTeardownOutcome(replayOk = true, stateWiped = true)
        val pushObligationPreserved = pushEnqueuedForRecovery || directCoreDeletedForRecovery || recoveredPushDeviceId == null
        val pushClean = pushObligationPreserved && pushOutcome.replayOk && pushStateWipedForRecovery
        runCatching { notificationPermissionPolicy?.clearOnSignOut() }
        runCatching { pushNotificationDisplayer?.cancelAll() }
        roomToChannelHints.clear()
        foregroundConversationTracker.clear()
        // If durable enqueue failed without confirmed deletion or push-state wipe failed, preserve the
        // recovery marker and return incomplete so recovery retries rather than silently dropping it!
        if (hasPushInfra && (!pushObligationPreserved || !pushStateWipedForRecovery)) {
            return SignOutRecovery(localComplete = false, complete = false)
        }
        // Keep a readable grant available across another restart until device revocations finish.
        if (accepted != null && !replaySignOuts(accepted, grantDefinitelyAbsent = true, fence = fence,
                issuerFilter = accepted.session.issuer))
            return SignOutRecovery(false)
        try {
            if (isGlobalRecovery && recoveryService.supportsMultiIssuer) {
                // Global sign-out recovery: revoke the recovered owner if present AND wipe EVERY
                // stored issuer grant, key, legacy file, and known-spaces.bin regardless of directory integrity.
                accepted?.finishRecoveredSignOut()
                if (!recoveryService.signOutAllStrict()) return SignOutRecovery(false)
            } else if (accepted?.finishRecoveredSignOut() != true) {
                recoveryService.forgetStoredGrantForSignOut()
            }
        } catch (_: TokenStoreException) { return SignOutRecovery(false) }
        if (accepted != null) pendingSignOutOwners.remove(accepted, false)
        val cleared = synchronized(vaultStateLock) {
            grantRemovalPending = false
            pendingMarkerRetirements.isEmpty() && !globalWipeFailed && clearVaultUnwipedMarkerLocked()
        }
        // Other issuers can finish bearer logout now or wait for their own sign-in.
        val replayComplete = replaySignOuts(null, grantDefinitelyAbsent = true, fence = fence, waitForRetry = accepted == null) &&
            pushClean && pushCleanupStore?.hasPendingOrUnresolved() != true
        return SignOutRecovery(cleared, cleared && replayComplete)
    }

    internal fun notificationsActions(): NotificationsActions? {
        requireMain()
        val owner = generation ?: return null
        val requester = core?.requester ?: return null
        if (closed || owner.isRetired || phase !is SessionPhase.SignedIn) return null
        val client = CoreNotificationsClient(requester)
        return NotificationsActions(
            listNotifications = { cursor, complete -> listNotifications(owner, client, cursor, complete) },
            markNotificationsRead = { ids, key, complete -> markNotificationsRead(owner, client, ids.toList(), key, complete) },
        )
    }

    private fun listNotifications(owner: AcceptedOwner, client: CoreNotificationsClient, cursor: String?,
        complete: (NotificationsOutcome<CoreNotificationPage>) -> Unit) =
        runNotifications(owner, { client.listNotifications(cursor = cursor) }, complete)

    private fun markNotificationsRead(owner: AcceptedOwner, client: CoreNotificationsClient, ids: List<String>, key: String,
        complete: (NotificationsOutcome<Unit>) -> Unit) =
        runNotifications(owner, { client.markNotificationsRead(ids, key) }, complete)

    private fun <T> runNotifications(owner: AcceptedOwner, operation: () -> NotificationsOutcome<T>,
        complete: (NotificationsOutcome<T>) -> Unit) {
        requireMain()
        if (closed || owner.isRetired || generation !== owner) {
            complete(NotificationsOutcome.SignedOut)
            return
        }
        val publish: (NotificationsOutcome<T>) -> Unit = { result ->
            try {
                main.execute {
                    val current = !closed && !owner.isRetired && generation === owner
                    complete(if (current) result else NotificationsOutcome.SignedOut)
                }
            } catch (_: RejectedExecutionException) {}
        }
        try {
            workers.execute {
                var result: NotificationsOutcome<T> = NotificationsOutcome.Refused(NotificationsFailure.Unavailable)
                try {
                    result = if (owner.isRetired || generation !== owner) NotificationsOutcome.SignedOut else operation()
                } catch (_: Exception) {
                } finally {
                    publish(result)
                }
            }
        } catch (_: RejectedExecutionException) {
            complete(NotificationsOutcome.Refused(NotificationsFailure.Unavailable))
        }
    }

    /** The current session's requester, for host tests. */
    internal val coreRequester: CoreRequester? get() = core?.requester

    /** Shuts the controller's Core clients down; the process's own controller never needs it. */
    override fun close() {
        requireMain()
        if (closed) return
        val detached = synchronized(vaultStateLock) {
            closed = true
            pendingSignOutOwners.filterValues { it }.keys.toList().also { pendingSignOutOwners.clear() }
        }
        detached.forEach { accepted -> workers.execute { accepted.signOut() } }
        // Close voice call session cleanly before shutting down Core/background resources.
        VoiceRoomTelecomBridge.pipToggleMuteHandler = null
        VoiceRoomTelecomBridge.pipLeaveHandler = null
        unifiedPushBridgeHandler?.let(PushRuntimeBridge::detach)
        unifiedPushBridgeHandler = null
        runCatching { pushTransport?.stop() }
        foregroundConversationTracker.clear()
        activeVoiceGrantContext = null
        runCatching { voiceCallObserver?.close() }
        voiceCallObserver = null
        runCatching { voiceCallSession?.close() }
        voiceCallSession = null
        runCatching { voiceRoomAccessClient?.close() }
        voiceRoomAccessClient = null
        voiceCallSnapshot = VoiceCallSnapshot()
        voiceCallTeardownTimeout?.cancel()
        voiceCallTeardownTimeout = null
        voiceCallTeardownBarrier?.complete(false)
        voiceCallTeardownBarrier = null
        voiceCallTeardownInProgress = false
        voiceCallTeardownUnresolved = false
        voiceCallTeardownResultApplied = true
        voiceCallTeardownWaiters.clear()
        pendingExternalVoiceTeardown = null
        registeringManagedVoiceTeardown = false
        directoryHydrationBlocked = false
        directoryHydrated = false
        pendingFailedIssuerOidcCleanups.clear()
        pendingFailedIssuerVaultCleanups.clear()
        hasPendingSignOutReplay = false
        preferredOrganisationExplicit = false
        globalSignOutGeneration.incrementAndGet()
        spaceTransitionSeq.incrementAndGet()
        directoryEpoch.incrementAndGet()
        spaceSwitchTicket = Any()
        pendingSpaceSwitchConfirmation = null
        pendingSpaceReauth = null
        spaceReauthNotice = null
        spaceReauthInProgress = false
        finishBackgroundMaintenance()
        _isForeground.value = false
        generation = null
        activeMatrixSession = null
        activeConversationMatrixSession?.second?.set(null)
        activeConversationMatrixSession = null
        activeMemberProfile = null
        activeMemberOrganisation = null
        activeVaultOrganisationId = null
        rotateSessionFence()
        clearReportSenderCache()
        resetParityControllers()
        invalidateRead(retainPresentation = false)
        stopAllDocsControllers()
        confidentialBoundaryTracker.clear()
        observedChannelAlgorithms.clear()
        endCore()
        telecomCoordinator.stop()
        proximityV2Controller.close()
        voluntaryProximityController?.onAuthenticatedRebootstrapRequired = null
        voluntaryProximityController?.close()
        inviteCoordinator.stop()
        passkeyCoordinator.clear()
    }

    private class CoreClients(
        val requester: CoreRequester,
        val me: CoreMeClient,
        val workspace: CoreWorkspaceClient,
        val proximity: CoreProximityClient,
        val pushWakeup: PushWakeupCoordinator,
        val invitations: CoreInvitationsClient,
        val memberships: CoreMembershipsClient,
    )

    /** IN_PROGRESS has no notice: another sign-in is already open, and its own outcome will speak. */
    @StringRes
    private fun noticeFor(failure: SignInFailure): Int? = when (failure) {
        SignInFailure.CANCELLED -> R.string.signin_cancelled
        SignInFailure.IN_PROGRESS -> null
        SignInFailure.UNTRUSTED_ISSUER -> R.string.signin_untrusted
        SignInFailure.IDENTITY_UNAVAILABLE -> R.string.signin_unavailable
        SignInFailure.REFUSED -> R.string.signin_refused
        SignInFailure.STORAGE -> R.string.signin_storage
        SignInFailure.NOT_CONFIGURED -> R.string.login_unavailable
    }

    companion object {
        @Volatile private var instance: SessionController? = null

        /** Reuse the published owner only; standalone UI hosts never create a session or touch storage. */
        internal fun safetyController(member: MemberState, workspace: WorkspaceViewState): SessionController? =
            instance?.takeIf { !it.closed && it.phase is SessionPhase.SignedIn &&
                it.member === member && it.workspace === workspace }

        /** Reuse the published owner only; standalone UI hosts never create a session or touch storage. */
        internal fun notificationsActions(member: MemberState): NotificationsActions? =
            instance?.takeIf { !it.closed && it.phase is SessionPhase.SignedIn && it.member === member }
                ?.notificationsActions()

        /** The transport's `PersistedMatrixSession` view of an `app` record; any other role is refused. */
        internal fun persistedSession(record: MatrixSessionRecord, account: VaultAccount): PersistedMatrixSession {
            if (record.role != MatrixSessionRole.APP) throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
            return PersistedMatrixSession(
                homeserverOrigin = record.homeserverOrigin,
                serverName = account.serverName,
                userId = account.userId,
                deviceId = record.deviceId,
                accessToken = record.accessToken,
                refreshToken = record.refreshToken,
            )
        }

        /**
         * The transport's save: seals [bytes] into [binding]'s slot while [isActive]. A storage or Keystore
         * failure is an outage, not a protocol error: it marks the vault unreadable (so no Matrix sign-in
         * prompt follows) and surfaces as [MatrixClientError.SERVICE_UNAVAILABLE]. Only a payload that is
         * not a session of the binding's account is a [MatrixClientError.PROTOCOL_VIOLATION].
         */
        internal fun sealIntoVault(
            vault: RustSessionVault,
            bytes: ByteArray,
            binding: SessionVaultBinding,
            isActive: () -> Boolean,
            vaultReadFailed: java.util.concurrent.atomic.AtomicBoolean,
        ): Boolean = try {
            vault.sealIfActive(bytes, binding, isActive).also { sealed ->
                if (sealed) vaultReadFailed.set(false)
            }
        } catch (_: TokenStoreException) {
            vaultReadFailed.set(true)
            throw MatrixClientException(MatrixClientError.SERVICE_UNAVAILABLE)
        } catch (_: VaultV2Failure) {
            throw MatrixClientException(MatrixClientError.PROTOCOL_VIOLATION)
        }

        /** The process's one controller, created on first use from the application context. */
        fun get(context: Context): SessionController = instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }

        private fun create(context: Context): SessionController {
            val deployment = DeploymentConfiguration.read()
            val backend = deployment.signIn?.let { AppAuthBackend(context, DevelopmentBuild.loopback) }
            val service = deployment.signIn?.let { configuration ->
                backend?.let { KoderaSignInService(configuration, SessionStorage.oidcSessionStore(context), it) }
            }
            val handler = Handler(Looper.getMainLooper())
            // Process-wide and never shut down; idle threads time out.
            val workers = Executors.newCachedThreadPool { task -> Thread(task, "kodera-session").apply { isDaemon = true } }
            val radio = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val permissions = RuntimeProximityPermissionChecker(context)
                VoluntaryProximitySessionController(AndroidBleGattProximityDriver(context, permissions),
                    AndroidNsdMdnsProximityDriver(context, permissions), permissions)
            } else null
            val exchange = MatrixSessionExchangeWiring.production(context)
            val intentClient = exchange.client ?: MatrixSessionExchangeClient()
            val intents = SessionStorage.signOutIntents(context, intentClient)
            val pushStateStore = SessionStorage.pushStateStore(context)
            val pushCleanupStore = SessionStorage.pushCleanupStore(context)
            val pushPermissionPolicy = NotificationPermissionPolicy(SessionStorage.pushPromptCooldownStore(context))
            val pushDisplayer = PushNotificationDisplayer(
                context = context,
                foregroundTracker = PushRuntimeBridge.foregroundTracker,
                tapHmacKeyProvider = { pushStateStore.getOrCreateTapHmacKey() },
            )
            val unifiedPushTransport = UnifiedPushTransport(context, pushStateStore)
            MatrixReexchangeJobService.schedule(context)
            return SessionController(
                deployment = deployment,
                backend = backend,
                service = service,
                main = Executor { task -> handler.post(task) },
                onMainThread = { Looper.myLooper() == Looper.getMainLooper() },
                workers = workers,
                voluntaryProximityController = radio,
                rustSessionVault = SessionStorage.rustVault(context, intents),
                sessionStateDir = SessionStorage.sessionDirectory(context.filesDir),
                matrixSessionExchange = exchange,
                signOutIntents = intents,
                voiceMediaEngine = LiveKitMediaEngine(context.applicationContext),
                voiceSystemCallBridge = VoiceRoomTelecomBridge(context.applicationContext),
                pushStateStore = pushStateStore,
                pushCleanupStore = pushCleanupStore,
                pushNotificationDisplayer = pushDisplayer,
                foregroundConversationTracker = PushRuntimeBridge.foregroundTracker,
                notificationPermissionPolicy = pushPermissionPolicy,
                pushTransport = unifiedPushTransport,
            ).also { controller ->
                val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
                connectivity.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: android.net.Network) { handler.post { controller.retrySignOuts() } }
                })
            }
        }
    }
}

/** Flushes [directory]'s entries (a created, replaced or deleted file's link) to the storage device. */
internal fun syncDirectoryChannel(directory: java.nio.file.Path) {
    java.nio.channels.FileChannel.open(directory, java.nio.file.StandardOpenOption.READ).use { it.force(true) }
}

/**
 * Lightweight FIFO serial executor running on top of a delegate [Executor].
 * Guarantees strict in-order execution while remaining 100% deterministic under controlled/manual
 * test executors (no hidden thread pools).
 */
internal class SerialExecutor(private val delegate: Executor) : Executor {
    private val lock = Any()
    private val queue = ArrayDeque<Runnable>()
    private var active: Runnable? = null

    val isBusy: Boolean get() = synchronized(lock) { active != null || queue.isNotEmpty() }

    override fun execute(command: Runnable) {
        val nextToRun: Runnable? = synchronized(lock) {
            queue.addLast(Runnable {
                try {
                    command.run()
                } finally {
                    scheduleNext()
                }
            })
            if (active == null) {
                queue.removeFirst().also { active = it }
            } else null
        }
        nextToRun?.let { delegate.execute(it) }
    }

    private fun scheduleNext() {
        val next: Runnable? = synchronized(lock) {
            queue.removeFirstOrNull().also { active = it }
        }
        next?.let { delegate.execute(it) }
    }
}
