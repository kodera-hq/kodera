import AVFoundation
import SwiftUI
import UIKit
import KoderaAuth
import KoderaClient
import KoderaDomain
import KoderaMedia
import KoderaNotificationSession
import CryptoKit
import os

/// Whether the member is signed in, and what Core says about them. Authentication tokens stay inside
/// the sign-in service and Keychain; foreground radio capabilities are volatile and epoch-bounded.
@MainActor
final class AppSessionModel: ObservableObject {
    enum Phase: Equatable {
        case restoring, signedOut, signingIn, signedIn(Session)
    }
    typealias Member = OrganisationChannelsLoader.Member

    @Published private(set) var phase: Phase = .restoring {
        // Leaving a session drops its Core clients, so nothing of it outlives it.
        didSet {
            if oldValue != phase, case .signedIn = oldValue { router.reset() }
            defer { router.consumePendingDeepLink() }
            guard case let .signedIn(session) = phase, core?.session == session else {
                workspaceSignOutNotice = nil
                core = nil
                if phase == .signedOut { pendingOrganisationSelection = (nil, nil) }
                return
            }
        }
    }
    @Published private(set) var readAttemptID: UInt64 = 0
    @Published private(set) var member: Member = .loading
    @Published private(set) var workspace: OrganisationChannelsLoader.Workspace = .hidden
    @Published private(set) var presentationWorkspace: WorkspaceSnapshot?
    @Published private(set) var presentationOrganisationName: String?
    var showsWorkspaceShell: Bool { presentationWorkspace != nil }
    lazy var router = AppRouter(session: self)
    var loadedOrganisationSlug: String? {
        guard case let .loaded(snapshot) = workspace,
              let organisation = channels.loadedOrganisation, organisation.id == snapshot.organisationId else { return nil }
        return organisation.slug
    }
    private var conversationParentRegistration: (fence: SessionFence, token: UUID?)?
    private let channels: OrganisationChannelsLoader
    /// Why the last attempt did not end signed in, as a catalogue key.
    @Published private(set) var noticeKey: String?
    @Published private(set) var signOutFinishing = false
    @Published var workspaceSignOutNotice: String?
    @Published var knownSpaces: [KnownSpace] = []
    @Published var activeSpaceKey: String?
    @Published var pendingLeaveCallSwitch: PendingSpaceSwitch?
    @Published var isPresentingAddSpaceSheet = false
    @Published var pendingReauthSpace: KnownSpace?
    @Published var isAddingSpace = false
    @Published var addSpaceNoticeKey: String?
    @Published var voiceCallTeardownUnresolved = false
    var additionalSignInTask: Task<Void, Never>?
    var additionalSignInAttempt: SignInAttempt?
    var isCancellingAdditionalSignIn = false
    var additionalSignInCancelTask: Task<Void, Never>?
    let switchCommitGate = SwitchCommitGate()
    var activeSpaceSwitchTask: Task<Void, Never>?
    var queuedSpaceSwitch: KnownSpace?
    var currentSignInFence: SessionFence { signInFence }
    var canRunBackgroundRefresh: Bool {
        loadGlobalRetirementMarker() == nil && !signingOut && !requestingAccountDeletion && !switchCommitGate.isGlobalRetirementActive
    }
    var knownSpaceDirectoryCache = KnownSpaceDirectory()
    var signedOutSpaceKeys: Set<String> = []
    var pendingSpaceTransitions: Int = 0
    var pendingVoiceTeardownTask: Task<Bool, Never>?
    var isVoiceTeardownInFlight = false
    var pendingFailedIssuerOidcCleanups: Set<String> = []
    var pendingFailedIssuerVaultCleanups: Set<String> = []
    var pendingFailedIssuerNotificationCleanups: Set<String> = []
    var pendingFailedRecordKeyNotificationCleanups: Set<String> = []
    var hasPendingSignOutReplay = false
    private var signOutReplayTask: Task<Void, Never>?
    private var signOutReplayFence: SessionFence?
    var signingOut = false
    var requestingAccountDeletion = false
    private var retiringRealm = false
    private var realmOnlySignOutID: UUID?
    private var detachedGrant: DetachedRealmGrant?
    private var retirementRequesterBasis: CoreRequester?
    private static let explicitRetirementKey = "io.kodera.app.session.explicit_retirement"
    static let globalRetirementMarkerKey = "io.kodera.app.session.global_retirement_marker"
    static let failedIssuerOidcCleanupsKey = "io.kodera.app.session.failed_issuer_oidc_cleanups"
    static let failedIssuerVaultCleanupsKey = "io.kodera.app.session.failed_issuer_vault_cleanups"
    static let failedIssuerNotificationCleanupsKey = "io.kodera.app.session.failed_issuer_notification_cleanups"
    static let failedRecordKeyNotificationCleanupsKey = "io.kodera.app.session.failed_record_key_notification_cleanups"

    let configuration: AppConfiguration
    let service: (any SignInService)?
    private let store: any TokenStore
    let issuerStore: (any MultiIssuerTokenStore)?
    let knownSpaceDirectoryQueue: KnownSpaceDirectoryPersistenceQueue?
    let defaults: UserDefaults
    typealias RequesterFactory = @MainActor (String, LoopbackPolicy, any SignInService) throws -> CoreRequester
    private let fetchWorkspace: (@Sendable (String) async -> WorkspaceOutcome)?
    private let requesterFactory: RequesterFactory
    let proximityRadioSession: VoluntaryProximityRadioSession
    /// App-owned LiveKit voice call session: survives channel switches, tab switches, and backgrounding.
    let voiceCallSession: VoiceCallSession
    let voiceVideoTrackRegistry: LiveKitVideoTrackRegistry?
    @Published var isPresentingVoiceCallSheet = false
    private let voiceGrantRouter: VoiceGrantRouter
    var voiceCallTask: Task<Void, Never>?
    @Published private(set) var isPreparingProximity = false
    @Published private(set) var proximityPreparationErrorKey: String?
    private var proximityTask: Task<UInt64?, Never>?
    private var proximityPollTask: Task<Void, Never>?
    private(set) var proximityDepartureTask: Task<Void, Never>?
    private var proximityAttempt = UUID()
    private var proximityScope: (organisation: String, workspace: String)?
    private var proximityCheckedIn = false
    private var proximityExpiresAt: UInt64?
    private var loadedWorkspaceKey: String?
    private(set) var isForegroundActive = false
    private(set) var isSceneVisible = false
    /// Completion includes the coordinator reducer and synchronous App effects; actions remain Void.
    private static let vaultDeviceIdDefaultsKey = "io.kodera.app.session.vault_device_id"
    private static let pushDeviceIdDefaultsKey = "io.kodera.app.session.push_device_id"
    static let vaultUnwipedDefaultsKey = "io.kodera.app.session.vault_unwiped"
    /// Set when the confidential trust store wipe failed during sign-out or account deletion
    /// so `retryVaultWipe` retries it cleanly (even on an issuerless path) without stranding in `SessionNotWiped`.
    static let trustStoreUnwipedDefaultsKey = "io.kodera.app.session.confidential_trust_unwiped"
    /// This install's session vault was wiped (first launch) or has been written since: a cleared first-launch
    /// marker (`FirstLaunch.requireWipe`, an OIDC copy that must go) is then never read as a reinstall, and the
    /// whole vault, every issuer's sessions, keys and installation IDs included, is never wiped for it.
    private static let vaultInstalledDefaultsKey = "io.kodera.app.session.vault_installed"
    /// A reinstall's leftover vault could not be wiped yet: the whole-vault wipe is retried at the next launch
    /// and before the next sign-in, and nothing marks the vault installed until it succeeded.
    private static let reinstallVaultWipePendingKey = "io.kodera.app.session.reinstall_vault_wipe_pending"

    private(set) var signInTask: Task<Void, Never>?
    /// The running sign-in's ticket, passed to the service as its attempt. Nil once the attempt completed
    /// or once its cancel was accepted: a completion whose ticket is no longer this one changes nothing.
    private(set) var signInAttempt: SignInAttempt?
    /// A Cancel is waiting for the service's answer: the busy button stays and Cancel is disabled.
    @Published private(set) var isCancellingSignIn = false
    /// A cancelled attempt has not returned from the service yet: the start buttons stay disabled, so a
    /// new attempt never meets the service's `inProgress` refusal.
    @Published private(set) var isCancelledSignInReturning = false
    private(set) var signInCancelTask: Task<Void, Never>?
    private(set) var signOutTask: Task<Void, Never>?
    struct ConfidentialUnsupportedPrompt: Equatable, Identifiable {
        let reason: ConfidentialUnsupportedReason
        let channelName: String
        var id: String { "\(reason):\(channelName)" }
    }

    @Published private(set) var activeConversation: ChannelConversationModel?
    @Published private(set) var activeConfidentialConversation: ConfidentialConversationModel?
    @Published var confidentialUnsupportedPrompt: ConfidentialUnsupportedPrompt?
    @Published private(set) var activeConversationHighlightEventId: String?
    @Published private(set) var activeMatrixCapabilities: MatrixCapabilities = .failClosed
    @Published private(set) var searchInvalidationRevision: UInt64 = 0
    private var capabilitiesRequestGeneration: UInt64 = 0
    private var directRefreshBootstrapTask: Task<Void, Never>?
    private var pendingDirectOpenTask: Task<Void, Never>?
    private var pendingDirectOpenGeneration: UInt64 = 0
    var currentWorkspaceOperationFence: SessionFence { workspaceOperationFence }
    private var workspaceOperationFence = SessionFence()
    private var workspaceOperationParentRegistration: (fence: SessionFence, token: UUID?)?
    let coreChannelRoomRegistry = CoreChannelRoomRegistry()
    var observedChannelRoomIds: [String: (channelId: String, isConfidential: Bool)] = [:]
    var pendingPushTap: PushTapTarget?
    var retiringIssuers: Set<String> = []
    let pushCoordinator: AppPushCoordinator
    private var lastConfirmedAuthorityLostState = false
    let directMessagesController = DirectMessagesController()
    let invitationsController = InvitationsController()
    let workspaceSearchCache = WorkspaceSearchCache()
    let blockedMembersController = BlockedMembersController()
    private let blockedMembersReader: BlockedMembersController.PageReader
    var activeChannelScope: ChannelConversationScope? {
        activeConfidentialConversation?.scope ?? activeConversation?.scope
    }
    private(set) var confidentialBoundaryTracker = ConfidentialBoundaryTracker()
    private let confidentialFeatureGate: ConfidentialRelayFeatureGate
    typealias ConfidentialConversationControllerFactory = @MainActor (ChannelConversationScope, SessionFence) -> (any ConfidentialConversationController)?
    typealias ConfidentialAttachmentSealerFactory = @MainActor (ChannelConversationScope) -> any ConfidentialAttachmentSealer
    typealias ConfidentialTrustStoreWipe = @Sendable () throws -> Void
    private let confidentialConversationControllerFactory: ConfidentialConversationControllerFactory?
    private let confidentialAttachmentSealerFactory: ConfidentialAttachmentSealerFactory?
    let confidentialTrustStoreWipe: ConfidentialTrustStoreWipe
#if DEBUG
    typealias KeyBackupServiceFactory = @MainActor () -> any KeyBackupService
    /// Injectable DEBUG seam so development builds and integration tests can wire a live
    /// `CoordinatorKeyBackupService` while defaulting fail-closed to `UnavailableKeyBackupService`.
    var keyBackupServiceFactory: KeyBackupServiceFactory?
    func makeKeyBackupService() -> any KeyBackupService {
        keyBackupServiceFactory?() ?? UnavailableKeyBackupService()
    }
#endif
    typealias ConversationTransportFactory = @MainActor (ChannelConversationScope, CoreRequester?) -> (any ChannelConversationTransport)?
    private let conversationTransportFactory: ConversationTransportFactory?
    private let matrixSsoAuthorizerFactory: (@MainActor (SessionFence) -> MatrixSsoAuthorizer)?
    let matrixProtocolClass: URLProtocol.Type?
    /// Build and tenant gates for native session exchange.
    let matrixSessionExchange: MatrixSessionExchangeWiring
    private let matrixPusher: MatrixPusherRegistration?
    nonisolated static let reexchangeInterval: TimeInterval = 20 * 3600
    private var foregroundMaintenance: Task<Void, Never>?
    private var foregroundMaintenanceFence: SessionFence?
    private var maintenanceByWorkspace: [String: SessionFence] = [:]
    private var wasInBackground = false
    private let workspaceAuthority = SessionEpoch()
    let sessionVault: KeychainSessionVault
    private var vaultUnwiped = false
    var activeSessionFence: SessionFence
    /// The signed-in session's own fence, for account-wide outcomes (a `403`'s record and removal, a recovery
    /// deciding a logout): it retires only when the sign-in ends or is replaced, never on an organisation switch,
    /// which rotates `activeSessionFence` while the account's cleanup must still finish.
    private var signInFence = SessionFence()
    /// Failed sends of the signed-in session, in memory only. Bound to `activeSessionFence`: every rotation of the
    /// fence (sign-out, an ended or replaced session, another organisation) releases it and starts an empty one,
    /// before anything of the new session is shown.
    private(set) var failedSends: FailedSendStore
    /// Which signed-in session the App is on. The sign-in service's session-ended listener reads it off the main
    /// actor, so an end it reports late can never close a session entered after it.
    private let sessionEpoch = SessionEpoch()
    /// Session ends the sign-in service reports, as the epoch each one ended. The listener only queues them here;
    /// `sessionEndObservation` applies them on the main actor, one after the other.
    private let sessionEnds: AsyncStream<UInt64>.Continuation
    /// The one task that applies the session ends the service reports. The App model owns it: it returns once
    /// `stopObservingSessionEnds()` ends the queue, or the model goes away. No other task is started for them.
    private(set) var sessionEndObservation: Task<Void, Never>?
    private var sessionEndListenerRegistered = false
    private static let wipeIssuerKey = "io.kodera.app.session.vault_wipe_issuer"
    var vaultIssuer: String?
    var vaultSubject: String?
    var activeVaultOrganisationId: String?
    private var registeredPushDeviceId: String?
    private(set) var nativeCalls: NativeVoIPRuntime?
    private var activeMatrixTransport: MatrixChannelConversationTransport?
    var activeMatrixSession: PersistedMatrixSession?
    /// With the exchange on: the active workspace's start, which resolves its tenant, exchanges and runs the
    /// first sync before any channel opens (SRV-ADR-0027 "At app start"). Its value is the tenant slug, `nil`
    /// when Core could not say. Nothing of it exists while the exchange is switched off.
    private var workspaceMatrixStart: (organisationId: String, id: UUID, task: Task<String?, Never>)?
    /// How many cancellation handlers the signed-in session's fence holds (a failed workspace start leaves none).
    var activeSessionFenceRegistrations: Int { activeSessionFence.registeredCancellationCount }
    /// The shared record of homeserver accounts whose access ended, as every transport of this model sees it.
    var endedMatrixAccounts: MatrixAccessEndedAccounts { matrixAccessEndedAccounts }
    private var workspaceMatrixTransport: MatrixChannelConversationTransport?
    /// The active organisation's newest tenant slug, once Core gave it (exchange on only).
    private var resolvedTenantSlug: (organisationId: String, slug: String)?
    /// Where the active workspace's messages stand before any channel opens (exchange on only).
    enum WorkspaceMessagesState: Equatable {
        case idle, connecting, synced
        case failed(MatrixClientFailure)
    }
    @Published private(set) var workspaceMessages: WorkspaceMessagesState = .idle
    /// Homeserver accounts whose access ended (exchange `403`), for every transport of this model: a reopened
    /// channel and the workspace start see them too. Keyed by issuer, server name and user ID. A pending removal
    /// is read back from its store here, before anything can read the vault: a relaunch retries it first.
    private let matrixAccessEndedAccounts: MatrixAccessEndedAccounts
    private var pendingOrganisationSelection: (id: String?, slug: String?) = (nil, nil)
    /// The signed-in session's Core clients: one `CoreRequester`, bound to the configured Core origin and
    /// shared by every Core client of that session. Nil when signed out or when Core is not configured.
    var core: CoreClients? {
        // A requester let go of, by leaving its session or by a replacement, is invalidated on the spot: a
        // client that still holds it sends nothing more, so no bearer outlives the session that owned it.
        didSet {
            if let left = oldValue?.requester, left !== core?.requester {
                reportMembershipId = nil
                resetReportSenderResolution()
                presentationWorkspace = nil
                presentationOrganisationName = nil
                left.invalidate()
                rotateSessionFence()
                loadedWorkspaceKey = nil
                coreChannelRoomRegistry.clear()
                proximityRadioSession.statusNote = ""
                resetProximity()
                disconnectVoiceCallForAccountBoundary()
                closeChannel()
                confidentialBoundaryTracker.clear()
                resetParityControllers(clearPendingIncoming: true)
            }
        }
    }

    struct CoreClients: Sendable {
        let session: Session
        let requester: CoreRequester
        let me: CoreMeClient
        let workspace: CoreWorkspaceClient
        let pushWakeup: PushWakeupCoordinator
    }

    convenience init(configuration: AppConfiguration) {
        let store = KeychainTokenStore()
        let issuerStore = KeychainMultiIssuerTokenStore(legacyStore: store, loopback: AppConfiguration.loopback)
        let service: KoderaSignInService?
        if let signIn = configuration.signIn {
            let backend = AppAuthBackend(presenter: { Self.presentingViewController() })
            service = KoderaSignInService(configuration: signIn, issuerStore: issuerStore, backend: backend)
        } else {
            service = nil
        }
        let ssoBackend = MatrixSsoAuthorizerBackend(presenter: { Self.presentingViewController() })
        self.init(configuration: configuration, service: service, store: store, defaults: .standard,
                  channels: OrganisationChannelsLoader(), requesterFactory: { origin, policy, service in
            try CoreRequester(coreApiOrigin: origin, loopback: policy, tokens: service)
        }, sessionVault: KeychainSessionVault(),
                  matrixSsoAuthorizerFactory: { fence in ssoBackend.makeAuthorizer(fence: fence) },
                  matrixAccessEndedStore: Self.productionMatrixAccessEndedStore(),
                  issuerStore: issuerStore,
                  notificationSessionStore: SharedNotificationKeychainStore(loopback: AppConfiguration.loopback),
                  pushCleanupStore: PushCleanupStore(
                      storage: KeychainPushCleanupStorage(),
                      loopback: AppConfiguration.loopback
                  ),
                  pushOwnershipStore: PushOwnershipStore(),
                  pushBridge: SystemPushNotificationCenterBridge())
    }

    /// The file under Application Support (where that directory cannot be had, a record that fails every read
    /// and write, so homeserver accounts are held back rather than run on a record a relaunch would lose),
    /// backed up in `UserDefaults` (account keys only): a `403` whose file write failed while the directory was
    /// read-only is still held back after the process ends and the directory recovers.
    static func productionMatrixAccessEndedStore(defaults: UserDefaults = .standard) -> any MatrixAccessEndedStore {
        CompositeMatrixAccessEndedStore(
            primary: FileMatrixAccessEndedStore.applicationSupport() ?? FailingMatrixAccessEndedStore(),
            backup: UserDefaultsMatrixAccessEndedStore(defaults: defaults))
    }

    /// Internal composition boundary: production and hosted tests share every state/effect mapping.
    init(configuration: AppConfiguration, service: (any SignInService)?, store: any TokenStore,
         defaults: UserDefaults, channels: OrganisationChannelsLoader,
         requesterFactory: @escaping RequesterFactory,
         sessionVault: KeychainSessionVault = KeychainSessionVault(
             keyStore: InMemoryTokenStore(),
             sealedStore: InMemoryTokenStore()
         ),
         conversationTransportFactory: ConversationTransportFactory? = nil,
         matrixSsoAuthorizerFactory: (@MainActor (SessionFence) -> MatrixSsoAuthorizer)? = nil,
         matrixProtocolClass: URLProtocol.Type? = nil,
         fetchWorkspace: (@Sendable (String) async -> WorkspaceOutcome)? = nil,
         blockedMembersReader: @escaping BlockedMembersController.PageReader = BlockedMembersController.readFromCore,
         proximityRadioSession: VoluntaryProximityRadioSession? = nil,
         matrixSessionExchange: MatrixSessionExchangeWiring = .production,
         matrixAccessEndedStore: (any MatrixAccessEndedStore)? = nil,
         matrixPusher: MatrixPusherRegistration? = nil,
         confidentialFeatureGate: ConfidentialRelayFeatureGate = .current,
         confidentialConversationControllerFactory: ConfidentialConversationControllerFactory? = nil,
         confidentialAttachmentSealerFactory: ConfidentialAttachmentSealerFactory? = nil,
         voiceMediaEngine: (any VoiceMediaEngine)? = nil,
         voiceCallSystemBridge: (any VoiceCallSystemBridge)? = nil,
         voiceGrantProvider: VoiceCallSession.GrantProvider? = nil,
         voiceCameraPermissionProvider: (@MainActor () async -> Bool)? = nil,
         confidentialTrustStoreWipe: ConfidentialTrustStoreWipe? = nil,
         issuerStore: (any MultiIssuerTokenStore)? = nil,
         notificationSessionStore: (any NotificationSessionStore)? = nil,
         pushCleanupStore: PushCleanupStore? = nil,
         pushOwnershipStore: PushOwnershipStore? = nil,
         pushBridge: (any PushNotificationCenterBridge)? = nil,
         apnsEnvironment: ApnsEnvironment = AppPushCoordinator.compiledApnsEnvironment,
         pushClock: @escaping @Sendable () -> Date = { Date() }) {
        self.pushCoordinator = AppPushCoordinator(
            defaults: defaults,
            deviceIdDefaultsKey: Self.pushDeviceIdDefaultsKey,
            notificationSessionStore: notificationSessionStore ?? InMemoryNotificationSessionStore(loopback: AppConfiguration.loopback),
            cleanupStore: pushCleanupStore ?? PushCleanupStore(
                storage: InMemoryPushCleanupStorage(),
                loopback: AppConfiguration.loopback
            ),
            ownershipStore: pushOwnershipStore ?? PushOwnershipStore(storage: InMemoryPushCleanupStorage()),
            bridge: pushBridge ?? NoOpPushNotificationCenterBridge(),
            apnsEnvironment: apnsEnvironment,
            loopback: AppConfiguration.loopback,
            matrixProtocolClass: matrixProtocolClass,
            clock: pushClock
        )
        self.proximityRadioSession = proximityRadioSession ?? VoluntaryProximityRadioSession(
            gattDriver: CoreBluetoothGattRadioDriver(), bonjourDriver: NetworkBonjourProximityDriver()
        )
        let grantRouter = VoiceGrantRouter()
        self.voiceGrantRouter = grantRouter
        let resolvedLiveKitEngine: LiveKitMediaEngine?
        let resolvedVoiceEngine: any VoiceMediaEngine
        if let voiceMediaEngine {
            resolvedVoiceEngine = voiceMediaEngine
            resolvedLiveKitEngine = voiceMediaEngine as? LiveKitMediaEngine
        } else {
            let liveKitEngine = LiveKitMediaEngine()
            resolvedVoiceEngine = liveKitEngine
            resolvedLiveKitEngine = liveKitEngine
        }
        self.voiceVideoTrackRegistry = resolvedLiveKitEngine?.videoTrackRegistry
        let session = VoiceCallSession(
            engine: resolvedVoiceEngine,
            systemBridge: voiceCallSystemBridge ?? VoiceCallKitSystemBridge(),
            grantProvider: { (target: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                try await grantRouter.requestGrant(for: target)
            },
            cameraPermissionProvider: voiceCameraPermissionProvider ?? {
                await AppSessionModel.requestSystemCameraAccess()
            }
        )
        self.voiceCallSession = session
        resolvedLiveKitEngine?.onNetworkConstrainedChanged = { [weak session] constrained in
            Task { @MainActor [weak session] in
                await session?.setLowDataMode(constrained)
            }
        }
        self.configuration = configuration
        self.service = service
        self.store = store
        let resolvedIssuerStore = issuerStore ?? (service as? KoderaSignInService)?.multiIssuerStore
        self.issuerStore = resolvedIssuerStore
        self.knownSpaceDirectoryQueue = resolvedIssuerStore.map { KnownSpaceDirectoryPersistenceQueue(store: $0) }
        self.defaults = defaults
        self.channels = channels
        self.requesterFactory = requesterFactory
        self.fetchWorkspace = fetchWorkspace
        self.blockedMembersReader = blockedMembersReader
        self.sessionVault = sessionVault
        self.conversationTransportFactory = conversationTransportFactory
        self.confidentialFeatureGate = confidentialFeatureGate
        self.confidentialConversationControllerFactory = confidentialConversationControllerFactory
        self.confidentialAttachmentSealerFactory = confidentialAttachmentSealerFactory
        self.confidentialTrustStoreWipe = confidentialTrustStoreWipe ?? {
            try FileConfidentialTrustStore.wipeAllVaultTrustStoresSync()
        }
        self.matrixSsoAuthorizerFactory = matrixSsoAuthorizerFactory
        self.matrixProtocolClass = matrixProtocolClass
        self.matrixSessionExchange = matrixSessionExchange
        self.matrixPusher = matrixPusher
        self.matrixAccessEndedAccounts = MatrixAccessEndedAccounts(store: matrixAccessEndedStore)
        let sessionFence = SessionFence()
        self.activeSessionFence = sessionFence
        let wsFence = SessionFence()
        let wsReg = sessionFence.registerCancellation { wsFence.invalidate() }
        self.workspaceOperationFence = wsFence
        self.workspaceOperationParentRegistration = (sessionFence, wsReg)
        self.failedSends = FailedSendStore(fence: sessionFence)
        let (reportedEnds, sessionEnds) = AsyncStream.makeStream(of: UInt64.self)
        self.sessionEnds = sessionEnds
        self.vaultUnwiped = defaults.bool(forKey: Self.vaultUnwipedDefaultsKey)
        Self.markLaunchedInstall(defaults)
        self.loadPendingFailedIssuerCleanups()
        self.voiceCallSession.onTeardownStarted = { [weak self] verifiedTask in
            self?.registerVoiceTeardownBarrier(verifiedTask)
        }
        self.proximityRadioSession.onAuthenticatedRebootstrapRequired = { [weak self] deadline in
            self?.prepareProximity(renewUntil: deadline)
        }
        if let voiceGrantProvider {
            grantRouter.handler = voiceGrantProvider
        } else {
            grantRouter.handler = { [weak self] (target: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant in
                guard let self else { throw .unauthenticated }
                return try await self.requestProductionVoiceGrant(for: target)
            }
        }
        blockedMembersController.onBlockedSendersChanged = { [weak self] in self?.applyBlockedSenders() }
        channels.onChange = { [weak self] state in
            defer { self?.router.consumePendingDeepLink() }
            self?.readAttemptID = state.readAttemptID
            self?.presentationWorkspace = state.presentationWorkspace
            if state.presentationWorkspace == nil { self?.closeChannel() }
            self?.presentationOrganisationName = state.presentationOrganisationName
            self?.member = state.member
            self?.workspace = state.workspace
            if let self, Self.workspaceAuthorityConfirmedLost(state) {
                self.retireWorkspaceParityOnConfirmedAuthorityLoss()
            }
            if let self, case let .loaded(snapshot) = state.workspace {
                self.lastConfirmedAuthorityLostState = false
                self.searchInvalidationRevision &+= 1
                self.observeWorkspaceConfidentialBoundaries(snapshot)
                // Only channels explicitly confirmed ordinary (`isConfidential == false`) remain searchable.
                let ordinaryActiveChannelIds = Set(
                    (snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels))
                        .filter { $0.lifecycle == .active && $0.isConfidential == false }
                        .map(\.id)
                )
                self.workspaceSearchCache.reconcileActiveRooms(
                    organisationId: snapshot.organisationId,
                    activeChannelIds: ordinaryActiveChannelIds
                )
                if let activeVoiceOrg = self.voiceCallSession.target?.organisationId,
                   activeVoiceOrg != snapshot.organisationId {
                    self.disconnectVoiceCallForAccountBoundary()
                }
                if let previousOrg = self.activeVaultOrganisationId, previousOrg != snapshot.organisationId {
                    self.disconnectVoiceCallForAccountBoundary()
                    self.rotateSessionFence(preservingPendingDeepLink: true)
                    self.closeChannel()
                    self.activeMatrixSession = nil
                    self.defaults.removeObject(forKey: Self.pushDeviceIdDefaultsKey)
                    self.registeredPushDeviceId = nil
                }
                if self.activeVaultOrganisationId != snapshot.organisationId {
                    self.activeVaultOrganisationId = snapshot.organisationId
                    // With the exchange on, the slot is the tenant's: the workspace start opens it once resolved.
                    // An account held back (a pending or unconfirmed removal, an unreadable record) is not
                    // opened: its transport's admission retries the removal first.
                    if !self.matrixSessionExchange.isEnabled,
                       let binding = self.vaultBinding(), binding.organisationId == snapshot.organisationId,
                       self.matrixAccessEndedAccounts.isClear(Self.accountKey(binding)) {
                        // First workspace open migrates even if no conversation is opened.
                        // A storage failure is retried before a Matrix transport can start.
                        // Strict: an unreadable row stops it before anything (an installation ID) is written.
                        try? self.sessionVault.rememberWorkspace(binding, fence: self.activeSessionFence)
                        _ = try? self.sessionVault.open(binding, allowUnreadableSession: false,
                                                        validateRecord: Self.vaultRecordValidator(binding))
                    }
                }
            }
            if let self, let confidential = self.activeConfidentialConversation {
                if Self.conversationAuthorityLost(scope: confidential.scope, state: state) {
                    self.closeChannel()
                } else if case let .loaded(snapshot) = state.workspace {
                    let channels = snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels)
                    if let channel = channels.first(where: { $0.id == confidential.scope.channelId }) {
                        let boundary = self.confidentialBoundaryTracker.observeChannel(
                            organisationId: snapshot.organisationId,
                            channelId: channel.id,
                            isConfidential: channel.isConfidential
                        )
                        if case let .quarantined(reason) = boundary {
                            self.workspaceSearchCache.evictRoom(organisationId: snapshot.organisationId, roomKey: channel.id)
                            confidential.applyQuarantine(reason)
                        }
                    }
                }
            }
            if let self, let conversation = self.activeConversation {
                if Self.conversationAuthorityLost(scope: conversation.scope, state: state) {
                    self.closeChannel()
                } else if !conversation.scope.isDirectMessage, case let .loaded(snapshot) = state.workspace {
                    let channels = snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels)
                    if let channel = channels.first(where: { $0.id == conversation.scope.channelId }) {
                        let boundary = self.confidentialBoundaryTracker.observeChannel(
                            organisationId: snapshot.organisationId,
                            channelId: channel.id,
                            isConfidential: channel.isConfidential
                        )
                        if !boundary.permitsPlaintext {
                            // P0: Always revoke plaintext and tear down activeConversation BEFORE
                            // attempting confidential replacement so an early return in openChannel
                            // (e.g. setup not ready) never leaves a plaintext composer/transport live.
                            self.workspaceSearchCache.evictRoom(organisationId: snapshot.organisationId, roomKey: channel.id)
                            self.revokeAndClearPlaintextConversation()
                            self.openChannel(channel, organisationId: snapshot.organisationId)
                            if self.activeConfidentialConversation == nil {
                                self.router.conversationClosed()
                            }
                        } else {
                            conversation.updateChannelSecurity(isConfidential: channel.isConfidential)
                        }
                    }
                }
            }
            if let self, case let .loaded(snapshot) = state.workspace {
                if self.workspaceIsSignedOut(snapshot.organisationId),
                   let alternative = self.channels.loadedMemberProfile?.organisations.first(where: {
                       $0.id != snapshot.organisationId && !self.workspaceIsSignedOut($0.id)
                   }) {
                    let owner = self.signInFence
                    Task { @MainActor [weak self] in
                        guard let self, !owner.isInvalidated, self.channels.loadedOrganisation?.id == snapshot.organisationId,
                              self.workspaceIsSignedOut(snapshot.organisationId) else { return }
                        self.channels.selectOrganisation(id: alternative.id)
                    }
                } else {
                    self.startWorkspaceMessages(organisationId: snapshot.organisationId)
                    self.loadBlockedMembersIfNeeded()
                }
            }
            if let self {
                if case let .loaded(snapshot) = state.workspace {
                    let nextKey = "\(snapshot.organisationId):\(snapshot.id ?? "")"
                    let workspaceChanged = self.loadedWorkspaceKey != nextKey
                    if let previous = self.loadedWorkspaceKey, previous != nextKey {
                        self.proximityRadioSession.statusNote = ""
                    }
                    self.loadedWorkspaceKey = nextKey
                    if case let .signedIn(activeSession) = self.phase,
                       let profile = self.channels.loadedMemberProfile {
                        self.syncKnownSpacesFromLoadedProfile(
                            session: activeSession,
                            profile: profile,
                            activeOrganisation: self.channels.loadedOrganisation
                        )
                        self.pushCoordinator.syncNotificationSessionHints(owner: self.currentPushOwnerContext())
                        if workspaceChanged {
                            self.pushCoordinator.reconcileIfAuthorized { [weak self] in self?.currentPushOwnerContext() }
                        }
                        self.consumePendingPushTap()
                    }
                }
                if let scope = self.proximityScope {
                    guard case .loaded = state.member, case let .loaded(snapshot) = state.workspace,
                          snapshot.organisationId == scope.organisation, snapshot.id == scope.workspace else {
                        self.resetProximity()
                        return
                    }
                }
            }
        }
        channels.onEffect = { [weak self] effect in
            guard let self else { return }
            // Exhaustive synchronous mapping: ownership and monotonicity were decided by the coordinator.
            switch effect {
            case let .ended(explicit):
                self.disconnectVoiceCallForAccountBoundary()
                self.rotateSignInFence()
                let retiringFence = self.rotateSessionFence()
                self.activeVaultOrganisationId = nil
                self.activeMatrixSession = nil
                self.closeChannel()
                self.confidentialBoundaryTracker.clear()
                let wiped = self.signingOut
                    ? !self.vaultUnwiped
                    : self.wipeSessionVaultAndDeviceIds(invalidating: retiringFence)
                self.phase = .signedOut
                self.noticeKey = wiped ? (explicit ? nil : "session.ended") : "session.not_wiped"
            case .requireWipe:
                self.disconnectVoiceCallForAccountBoundary()
                self.workspaceSignOutNotice = nil
                self.rotateSignInFence()
                let retiringFence = self.rotateSessionFence()
                self.activeVaultOrganisationId = nil
                self.activeMatrixSession = nil
                self.closeChannel()
                self.confidentialBoundaryTracker.clear()
                _ = self.wipeSessionVaultAndDeviceIds(invalidating: retiringFence)
                self.sessionNotWiped()
            case .clearNotice: noticeKey = nil
            case .authenticationStopped:
                self.disconnectVoiceCallForAccountBoundary()
                self.rotateSignInFence()
                _ = self.rotateSessionFence()
                self.closeChannel()
                self.confidentialBoundaryTracker.clear()
                self.phase = .signedOut
            }
        }
        if service != nil {
            sessionEndObservation = Self.applySessionEnds(reportedEnds, to: self)
        }
    }

    /// The task that applies each reported session end to the model, on the main actor, one after the other.
    /// Detached, so it inherits nothing from whoever created the model; it holds the model weakly and returns when
    /// the queue ends.
    private nonisolated static func applySessionEnds(_ ends: AsyncStream<UInt64>,
                                                     to model: AppSessionModel) -> Task<Void, Never> {
        Task.detached { [weak model] in
            for await ended in ends {
                await model?.signInServiceEndedSession(epoch: ended)
            }
        }
    }

    deinit {
        sessionEnds.finish()
    }

    /// Ends the queue of reported session ends and waits until the task applying them has returned. Nothing the
    /// App model started for them is still running after this; session ends reported later are not applied.
    func stopObservingSessionEnds() async {
        sessionEnds.finish()
        await sessionEndObservation?.value
    }

    /// Cancels and drains all session, workspace, channel and foreground maintenance tasks for test teardown.
    func stopForTeardown() async {
        let resolutionTasks = Array(reportSenderResolution.tasks.values)
        let blockedMembersTask = blockedMembersController.loadTask
        queuedSpaceSwitch = nil
        activeSpaceSwitchTask?.cancel()
        activeSpaceSwitchTask = nil
        additionalSignInTask?.cancel()
        additionalSignInTask = nil
        additionalSignInCancelTask?.cancel()
        additionalSignInCancelTask = nil
        voiceCallTask?.cancel()
        voiceCallTask = nil
        await voiceCallSession.disconnectForAccountBoundary()
        isPresentingVoiceCallSheet = false
        closeChannel()
        resetParityControllers(clearPendingIncoming: true)
        handleScenePhase(.background)
        let startTask = workspaceMatrixStart?.task
        let maintenanceTask = foregroundMaintenance
        _ = rotateSessionFence()
        rotateSignInFence()
        startTask?.cancel()
        maintenanceTask?.cancel()
        for task in resolutionTasks {
            task.cancel()
            await task.value
        }
        blockedMembersTask?.cancel()
        await blockedMembersTask?.value
        _ = await startTask?.value
        await maintenanceTask?.value
        await stopObservingSessionEnds()
    }

    /// Listens, once, to every session end the service decides, whichever request met it: a refused renewal or
    /// Core's second refusal during a channel's own load, as much as the paths the coordinator hears of. Awaited
    /// before anything is restored or signed in, so no session can end unheard. The listener runs on the service,
    /// synchronously, before any later sign-in can complete, so the epoch it reads is the ended session's; it only
    /// queues that epoch, and starts no task.
    private func listenToSessionEnds(of service: any SignInService) async {
        guard !sessionEndListenerRegistered else { return }
        sessionEndListenerRegistered = true
        let epoch = sessionEpoch
        let reported = sessionEnds
        await service.addSessionEndedListener { _ in reported.yield(epoch.current) }
    }

    /// The sign-in service ended the session the App is on. What belongs to it goes now: its fence rotates, which
    /// releases its failed sends (unsent message bodies included) and closes the open channel. Moving to the
    /// sign-in screen stays the coordinator's decision, on its own paths.
    static func makeHasGrantCheck(service: (any SignInService)?) -> (@Sendable (String) async -> Bool)? {
        guard let service else { return nil }
        return { issuer in
            await service.hasStoredGrant(issuer: issuer)
        }
    }

    private func signInServiceEndedSession(epoch ended: UInt64) {
        guard sessionEpoch.current == ended, case let .signedIn(endedSession) = phase else { return }
        let endedCanonical = canonicalIssuerKey(endedSession.issuer)
        workspaceSignOutNotice = nil
        pendingPushTap = nil
        let initialEndedClaim = pushCoordinator.claimSharedNotificationSessionsForSignOut(issuer: endedCanonical)
        let retiringRequester = core?.requester
        let retiringService = service
        if let endedCanonical { retiringIssuers.insert(endedCanonical) }
        Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if let endedCanonical { self.retiringIssuers.remove(endedCanonical) }
                self.updateSignOutFinishing()
            }
            let retired = await self.pushCoordinator.retirePushForBoundary(
                issuer: endedCanonical,
                requester: retiringRequester,
                isGlobalBoundary: false,
                initialClaimedSessions: initialEndedClaim.claimed,
                hasGrantForIssuer: Self.makeHasGrantCheck(service: retiringService)
            )
            if !retired, let endedCanonical {
                self.pendingFailedIssuerNotificationCleanups.insert(endedCanonical)
                self.savePendingFailedIssuerCleanups()
            }
        }
        disconnectVoiceCallForAccountBoundary()
        rotateSessionFence()
        closeChannel()
        resetParityControllers(clearPendingIncoming: true)
    }

    var canSignIn: Bool {
        service != nil && phase == .signedOut && !requestingAccountDeletion
            && !channels.isAuthenticating && !isCancelledSignInReturning
    }
    /// A sign-in runs and can still be cancelled.
    var canCancelSignIn: Bool { phase == .signingIn && signInAttempt != nil && !isCancellingSignIn }
    var canRetryChannels: Bool {
        guard showsWorkspaceShell || member == .unavailable(.coreUnavailable) || memberIsLoaded else { return false }
        return channels.canRetry
    }

    private var memberIsLoaded: Bool { if case .loaded = member { true } else { false } }

    /// Launch: a reinstall's leftover Keychain item is wiped first, then the stored session is resumed
    /// with one silent refresh. A refused refresh has purged everything, and the member signs in again.
    func start() async {
        guard phase == .restoring else { return }
        guard let service else { phase = .signedOut; return }
        await listenToSessionEnds(of: service)
        guard phase == .restoring, !requestingAccountDeletion, let context = channels.beginAuthentication() else { return }
        if let marker = loadGlobalRetirementMarker() {
            guard await recoverGlobalRetirement(marker: marker, service: service) else {
                channels.completeAuthentication(context, failed: true) {
                    phase = .signedOut
                    noticeKey = "session.not_wiped"
                }
                return
            }
        }
        if let issuer = defaults.string(forKey: Self.explicitRetirementKey),
           let service = service as? KoderaSignInService {
            guard await recoverRetirement(issuer: issuer, service: service) else {
                channels.completeAuthentication(context, failed: true) {
                    phase = .signedOut
                    noticeKey = "session.not_wiped"
                }
                return
            }
        }
        updateSignOutFinishing()
        let isNewInstall = !defaults.bool(forKey: FirstLaunch.markerKey)
        // Before anything (a failed resume, a required wipe) can clear the marker again.
        Self.markLaunchedInstall(defaults)
        if isNewInstall && !defaults.bool(forKey: Self.vaultInstalledDefaultsKey) {
            // Recorded before the first-launch wipe can fail or the process can end after it sets the marker:
            // a later launch or sign-in then still owes the reinstall's leftover vault its wipe.
            defaults.set(true, forKey: Self.reinstallVaultWipePendingKey)
        }
        do throws(TokenStoreFailure) {
            try FirstLaunch.wipeIfNewInstall(
                store: store,
                issuerStore: issuerStore,
                defaults: defaults,
                extraWipes: [
                    { try self.pushCoordinator.wipeAllForNewInstall() }
                ]
            )
        } catch {
            channels.completeAuthentication(context, failed: true) {
                phase = .signedOut
                noticeKey = "signin.storage"
            }
            return
        }
        if vaultUnwiped || defaults.bool(forKey: Self.vaultUnwipedDefaultsKey) {
            defaults.removeObject(forKey: Self.pushDeviceIdDefaultsKey)
            do {
                try retryVaultWipe()
                vaultUnwiped = false
                defaults.removeObject(forKey: Self.vaultUnwipedDefaultsKey)
                defaults.set(true, forKey: Self.vaultInstalledDefaultsKey)
            } catch {
                vaultUnwiped = true
                defaults.set(true, forKey: Self.vaultUnwipedDefaultsKey)
                if service.supportsMultiIssuer {
                    if let failed = canonicalIssuerKey(defaults.string(forKey: Self.wipeIssuerKey) ?? vaultIssuer ?? issuerStore?.activeIssuer()) {
                        pendingFailedIssuerVaultCleanups.insert(failed)
                        savePendingFailedIssuerCleanups()
                    }
                    channels.completeAuthentication(context, failed: true) {
                        phase = .signedOut
                        noticeKey = "session.not_wiped"
                    }
                    updateSignOutFinishing()
                } else {
                    FirstLaunch.requireWipe(defaults: defaults)
                    channels.completeAuthentication(context, failed: true, notWiped: true) {}
                }
                return
            }
        } else if defaults.bool(forKey: Self.trustStoreUnwipedDefaultsKey) {
            do {
                try confidentialTrustStoreWipe()
                defaults.removeObject(forKey: Self.trustStoreUnwipedDefaultsKey)
            } catch {
                // Keep pending marker durable across relaunches without disturbing other workspaces' sessions.
                defaults.set(true, forKey: Self.trustStoreUnwipedDefaultsKey)
                updateSignOutFinishing()
            }
        } else if (isNewInstall && !defaults.bool(forKey: Self.vaultInstalledDefaultsKey))
                    || defaults.bool(forKey: Self.reinstallVaultWipePendingKey) {
            // A reinstall's leftover vault, or one whose wipe failed before. A first-launch marker cleared only
            // for the OIDC copy (an install whose vault was already wiped or written) never reaches here.
            defaults.removeObject(forKey: Self.vaultDeviceIdDefaultsKey)
            defaults.removeObject(forKey: Self.pushDeviceIdDefaultsKey)
            do {
                try pushCoordinator.wipeAllForNewInstall()
                try sessionVault.wipe()
                try confidentialTrustStoreWipe()
                defaults.removeObject(forKey: Self.trustStoreUnwipedDefaultsKey)
                defaults.removeObject(forKey: Self.reinstallVaultWipePendingKey)
                defaults.set(true, forKey: Self.vaultInstalledDefaultsKey)
            } catch {
                // Kept across launches and checked before the next sign-in: the old installation's sessions are
                // never adopted as this one's.
                defaults.set(true, forKey: Self.reinstallVaultWipePendingKey)
                FirstLaunch.requireWipe(defaults: defaults)
                channels.completeAuthentication(context, failed: true) {
                    phase = .signedOut
                    noticeKey = "signin.storage"
                }
                return
            }
        }
        guard await prepareForRestoration(service: service) else {
            channels.completeAuthentication(context, failed: true) {
                phase = .signedOut
                noticeKey = "session.not_wiped"
            }
            return
        }
        let resumeCandidateIssuer = canonicalIssuerKey(issuerStore?.activeIssuer() ?? issuerStore?.storedIssuers().sorted().first)
        let result: Result<Session?, SessionNotWiped>
        do throws(SessionNotWiped) { result = .success(try await service.resume()) }
        catch { result = .failure(error) }
        await hydrateKnownSpacesFromStore()
        let subject: String?
        if case .success(.some) = result { subject = await service.authenticatedSubject() } else { subject = nil }
        let failed: Bool
        if case .failure = result { failed = true } else { failed = false }
        // P1-05: Cold-resume auth refusal (`.success(.none)` or `.failure`) must retire any persisted
        // push ownership or surviving shared NSE records BEFORE transitioning to `.signedOut`!
        let coldResumeRejected: Bool
        switch result {
        case .success(.some): coldResumeRejected = false
        case .success(.none), .failure: coldResumeRejected = true
        }
        if coldResumeRejected, pushCoordinator.hasPersistedOrSharedPushState() {
            let coldClaim = pushCoordinator.claimSharedNotificationSessionsForSignOut(issuer: resumeCandidateIssuer)
            let coldPushCleared = await pushCoordinator.retirePushForBoundary(
                issuer: resumeCandidateIssuer,
                requester: nil,
                isGlobalBoundary: resumeCandidateIssuer == nil,
                initialClaimedSessions: coldClaim.claimed,
                hasGrantForIssuer: Self.makeHasGrantCheck(service: service)
            )
            if !coldPushCleared, service.supportsMultiIssuer, let resumeCandidateIssuer {
                pendingFailedIssuerNotificationCleanups.insert(resumeCandidateIssuer)
                savePendingFailedIssuerCleanups()
            }
        }
        if failed, service.supportsMultiIssuer {
            // Never escalate a single issuer's cold-resume wipe failure into `FirstLaunch.requireWipe`
            // (which wipes all unrelated issuers on next launch). Scope cleanup strictly to the failed issuer(s).
            let servicePending = await service.pendingRetireIssuersSnapshot()
            if !servicePending.isEmpty {
                pendingFailedIssuerOidcCleanups.formUnion(servicePending)
            } else if let resumeCandidateIssuer {
                pendingFailedIssuerOidcCleanups.insert(resumeCandidateIssuer)
            }
            savePendingFailedIssuerCleanups()
            channels.completeAuthentication(context, failed: true) {
                phase = .signedOut
                noticeKey = "session.not_wiped"
            }
            updateSignOutFinishing()
            return
        }
        channels.completeAuthentication(context, failed: failed, notWiped: failed) {
            switch result {
            case let .success(.some(session)):
                if let canonical = canonicalIssuerKey(session.issuer),
                   knownSpaceDirectoryCache.activeIssuer == canonical,
                   let restoredOrgId = knownSpaceDirectoryCache.activeOrganisationId,
                   !isWorkspaceTombstoned(restoredOrgId, issuer: canonical) {
                    pendingOrganisationSelection = (restoredOrgId, nil)
                }
                enter(session, subject: subject)
            case .success(.none): phase = .signedOut; retrySignOut()
            case .failure: break // The coordinator synchronously emitted the distinct wipe-required effect.
            }
        }
    }

    func signIn(issuer: String, organisationId: String? = nil, organisationSlug: String? = nil, prompt: AuthPrompt? = nil) {
        guard let service, !signingOut, !requestingAccountDeletion, phase == .signedOut else { return }
        if let marker = loadGlobalRetirementMarker() {
            let previous = signOutTask
            signOutReplayFence?.invalidate()
            signOutTask = Task {
                await previous?.value
                if await recoverGlobalRetirement(marker: marker, service: service) {
                    signIn(issuer: issuer,
                           organisationId: organisationId, organisationSlug: organisationSlug, prompt: prompt)
                } else {
                    noticeKey = "session.not_wiped"
                }
            }
            return
        }
        if realmOnlySignOutID == nil, let retiringIssuer = defaults.string(forKey: Self.explicitRetirementKey),
           let concrete = service as? KoderaSignInService {
            let previous = signOutTask
            signOutReplayFence?.invalidate()
            signOutTask = Task {
                await previous?.value
                if await recoverRetirement(issuer: retiringIssuer, service: concrete) {
                    signIn(issuer: issuer,
                           organisationId: organisationId, organisationSlug: organisationSlug, prompt: prompt)
                }
            }
            return
        }
        guard let context = channels.beginAuthentication() else { return }
        pendingOrganisationSelection = (organisationId, organisationSlug)
        let hasUnwipedVault = vaultUnwiped || defaults.bool(forKey: Self.vaultUnwipedDefaultsKey)
        let hasTerminalNotWiped = channels.terminalStrength == .signedOutNotWiped || noticeKey == "session.not_wiped"
        if hasUnwipedVault || hasTerminalNotWiped {
            // Only a vault left unwiped, or a named issuer, is wiped again. An OIDC copy that alone could not be
            // deleted (its vault already wiped) never widens to the whole vault, which holds other issuers.
            if hasUnwipedVault || defaults.string(forKey: Self.wipeIssuerKey) != nil || vaultIssuer != nil {
                do {
                    try retryVaultWipe()
                    vaultUnwiped = false
                    defaults.removeObject(forKey: Self.vaultUnwipedDefaultsKey)
                    defaults.set(true, forKey: Self.vaultInstalledDefaultsKey)
                } catch {
                    vaultUnwiped = true
                    defaults.set(true, forKey: Self.vaultUnwipedDefaultsKey)
                    channels.completeAuthentication(context, failed: true, notWiped: true) {}
                    return
                }
            }
            if hasTerminalNotWiped, !service.supportsMultiIssuer {
                do {
                    try store.wipe()
                    defaults.set(true, forKey: FirstLaunch.markerKey)
                } catch {
                    channels.completeAuthentication(context, failed: true, notWiped: true) {}
                    return
                }
            }
        }
        if defaults.bool(forKey: Self.reinstallVaultWipePendingKey) {
            // A reinstall's leftover vault whose wipe failed at launch: it goes before this sign-in can enter
            // and mark the vault installed.
            defaults.removeObject(forKey: Self.vaultDeviceIdDefaultsKey)
            defaults.removeObject(forKey: Self.pushDeviceIdDefaultsKey)
            if !defaults.bool(forKey: FirstLaunch.markerKey) {
                // The launch's OIDC wipe failed too: the old installation's grant goes before its vault does.
                do throws(TokenStoreFailure) {
                    try FirstLaunch.wipeIfNewInstall(
                        store: store,
                        issuerStore: issuerStore,
                        defaults: defaults,
                        extraWipes: [
                            { try self.pushCoordinator.wipeAllForNewInstall() }
                        ]
                    )
                } catch {
                    channels.completeAuthentication(context, failed: true) {
                        phase = .signedOut
                        noticeKey = "signin.storage"
                    }
                    return
                }
            }
            do {
                try pushCoordinator.wipeAllForNewInstall()
                try sessionVault.wipe()
                try confidentialTrustStoreWipe()
                defaults.removeObject(forKey: Self.trustStoreUnwipedDefaultsKey)
                defaults.removeObject(forKey: Self.reinstallVaultWipePendingKey)
                defaults.set(true, forKey: Self.vaultInstalledDefaultsKey)
                defaults.set(true, forKey: FirstLaunch.markerKey)
            } catch {
                channels.completeAuthentication(context, failed: true) {
                    phase = .signedOut
                    noticeKey = "signin.storage"
                }
                return
            }
        }
        // Every obligation a previous attempt left is discharged: this attempt starts with no notice.
        noticeKey = nil
        let attempt = SignInAttempt()
        signInAttempt = attempt
        isCancellingSignIn = false
        phase = .signingIn
        signInTask = Task {
            // The realm service already orders its ordinary revocation. A detached owner additionally
            // has a Matrix replay to stop before the service can revoke its latest rotated grant.
            if retiringRealm, let signOutTask {
                signOutReplayFence?.invalidate()
                await signOutTask.value
            }
            if detachedGrant != nil {
                signOutReplayFence?.invalidate()
                if let replay = signOutReplayTask { await replay.value }
                await finishDetachedGrant(force: true)
            }
            let result: Result<Session, SignInFailure>
            do throws(SignInFailure) {
                result = .success(try await service.signIn(issuer: issuer, prompt: prompt, attempt: attempt))
            } catch { result = .failure(error) }
            let subject: String?
            if case .success = result { subject = await service.authenticatedSubject() } else { subject = nil }
            // A Cancel still waiting for the service's answer decides first: a true answer always wins for
            // its ticket, even when the attempt ended with another failure while the Cancel was in flight.
            if signInAttempt === attempt, isCancellingSignIn, let pendingCancel = signInCancelTask {
                await pendingCancel.value
            }
            let failed: Bool
            let notWiped: Bool
            switch result {
            case .success: failed = false; notWiped = false
            case .failure(.sessionNotWiped): failed = true; notWiped = true
            case .failure: failed = true; notWiped = false
            }
            let current = signInAttempt === attempt
            if current {
                signInAttempt = nil
                isCancellingSignIn = false
            }
            isCancelledSignInReturning = false
            channels.completeAuthentication(context, failed: failed, notWiped: notWiped) {
                // A completion from an invalidated or superseded ticket changes nothing on screen.
                guard current else { return }
                switch result {
                case let .success(session): enter(session, subject: subject)
                case .failure(.sessionNotWiped): break // Already mapped through the coordinator's terminal reducer.
                case let .failure(failure):
                    guard let notice = Self.notice(for: failure) else { return }
                    phase = .signedOut
                    noticeKey = notice
                }
            }
            if notWiped {
                // Whatever the ticket, a copy the service could not delete makes the next launch wipe it, and
                // says so: an invalidated ticket never masks that obligation.
                sessionNotWiped()
            } else if current, case .failure(.cancelled) = result, phase == .signedOut {
                // Also when the coordinator stopped the attempt without applying it.
                showCancelledNotice()
            }
        }
    }

    /// Cancel for the running sign-in, at whatever step it is. The screen follows the service's answer: true,
    /// the ticket is invalidated and the screen returns signed out with "Sign-in cancelled."; false, the
    /// attempt had already stored its grant, and the screen follows its signed-in completion.
    func cancelSignIn() {
        guard canCancelSignIn, let service, let attempt = signInAttempt else { return }
        isCancellingSignIn = true
        signInCancelTask = Task {
            let cancelled = await service.cancelSignIn(attempt)
            // Applied only while the ticket is still the one it cancelled.
            guard signInAttempt === attempt else { return }
            isCancellingSignIn = false
            guard cancelled else { return }
            signInAttempt = nil
            isCancelledSignInReturning = true
            phase = .signedOut
            showCancelledNotice()
        }
    }

    /// A step before sign-in (the Community lookup, a manual search) starts a new attempt: the previous notice
    /// goes. A copy that could not be deleted stays announced until a sign-in wipes it.
    func clearNotice() {
        guard noticeKey != "session.not_wiped" else { return }
        noticeKey = nil
    }

    /// A Community lookup cancelled before it reached the service: nothing ran, so nothing is cancelled here.
    func noteLookupCancelled() {
        guard phase == .signedOut else { return }
        showCancelledNotice()
    }

    /// "Sign-in cancelled.", unless a copy that could not be deleted is announced: nothing was wiped by the
    /// cancel, so that notice stays until a sign-in wipes the copy.
    private func showCancelledNotice() {
        guard noticeKey != "session.not_wiped" else { return }
        noticeKey = "signin.cancelled"
    }

    /// The catalogue key for a sign-in that did not end signed in; nil when there is nothing to say yet.
    private static func notice(for failure: SignInFailure) -> String? {
        switch failure {
        case .inProgress: nil
        case .cancelled: "signin.cancelled"
        case .untrustedIssuer: "signin.untrusted"
        case .identityUnavailable: "signin.unavailable"
        case .refused: "signin.refused"
        case .storage: "signin.storage"
        case .sessionNotWiped: "session.not_wiped"
        case .notConfigured: "login.unavailable"
        }
    }

    /// The session ended but its Keychain copy is still there: say so, and make the next launch wipe it
    /// before anything is restored. In multi-issuer mode, NEVER call `FirstLaunch.requireWipe` for a
    /// non-global failure (which would wipe every unrelated sibling issuer on next launch); record the
    /// failed issuer in `pendingFailedIssuerVaultCleanups` instead.
    private func sessionNotWiped(scopedToIssuer: String? = nil) {
        if service?.supportsMultiIssuer == true, !switchCommitGate.isGlobalRetirementActive {
            if let scoped = canonicalIssuerKey(
                scopedToIssuer ?? defaults.string(forKey: Self.wipeIssuerKey) ?? vaultIssuer ?? issuerStore?.activeIssuer()
            ) {
                pendingFailedIssuerVaultCleanups.insert(scoped)
                savePendingFailedIssuerCleanups()
            }
            noticeKey = "session.not_wiped"
            updateSignOutFinishing()
            return
        }
        FirstLaunch.requireWipe(defaults: defaults)
        noticeKey = "session.not_wiped"
    }

    func reloadMember() { channels.retry() }
    func checkMemberAgain() { channels.checkAgain() }
    func retryChannels() { channels.retry() }
    func retrySlowChannels() { channels.retry(supersedingInFlight: true) }
    func selectOrganisation(id: String? = nil, slug: String? = nil) {
        guard !requestingAccountDeletion else { return }
        router.reset()
        resetReportSenderResolution()
        if let issuer = vaultIssuer, let subject = vaultSubject,
           let selected = id ?? channels.loadedMemberProfile?.organisations.first(where: { $0.slug == slug })?.id {
            clearWorkspaceTombstone(organisationId: selected, issuer: issuer)
            try? sessionVault.reopenWorkspace(issuer: issuer, subject: subject, organisationId: selected)
        }
        workspaceSignOutNotice = nil
        proximityRadioSession.statusNote = ""
        resetProximity()
        let selectedOrgId = id ?? channels.loadedMemberProfile?.organisations.first(where: { $0.slug == slug })?.id
        if let activeOrg = loadedOrganisationIdForMultiSpace,
           selectedOrgId == nil || activeOrg != selectedOrgId {
            pendingPushTap = nil
            let outgoingIssuer = canonicalIssuerKey(core?.session.issuer)
            let outgoingOrigin = activeMatrixSession?.homeserverOrigin
            let outgoingSubject = vaultSubject
            Task { @MainActor [weak self] in
                await self?.pushCoordinator.retireMatrixOwnershipForWorkspace(
                    issuer: outgoingIssuer,
                    organisationId: activeOrg,
                    homeserverOrigin: outgoingOrigin,
                    subject: outgoingSubject
                )
            }
        }
        if let activeVoiceOrg = voiceCallSession.target?.organisationId,
           selectedOrgId == nil || activeVoiceOrg != selectedOrgId {
            disconnectVoiceCallForAccountBoundary()
        }
        pendingOrganisationSelection = (id, slug)
        channels.selectOrganisation(id: id, slug: slug)
    }
    func setForeground(_ active: Bool) {
        applyScene(visible: active, interactive: active)
    }

    /// The window's scene phase. `.inactive` is a system alert, the sign-in sheet or Control Center over the app:
    /// the member is still here, so channel and conversation reads keep running (stopping them cancelled the
    /// sign-in the alert belonged to). Only `.background` stops them. Proximity radio still needs `.active`.
    func handleScenePhase(_ phase: ScenePhase) {
        let activity = Self.sceneActivity(for: phase)
        applyScene(visible: activity.visible, interactive: activity.interactive)
    }

    static func sceneActivity(for phase: ScenePhase) -> (visible: Bool, interactive: Bool) {
        switch phase {
        case .active: (true, true)
        case .inactive: (true, false)
        case .background: (false, false)
        @unknown default: (false, false)
        }
    }

    private func applyScene(visible: Bool, interactive: Bool) {
        let returning = visible && wasInBackground
        if !visible {
            wasInBackground = true
            foregroundMaintenanceFence?.invalidate()
            foregroundMaintenance?.cancel()
            Task { @MainActor [weak self] in
                await self?.voiceCallSession.handleAppDidEnterBackground()
            }
        } else if returning {
            wasInBackground = false
            Task { @MainActor [weak self] in
                await self?.voiceCallSession.handleAppWillEnterForeground()
            }
        }
        isForegroundActive = interactive
        isSceneVisible = visible
        if returning && matrixSessionExchange.isEnabled {
            workspaceAuthority.advance()
            workspaceMatrixStart = nil
            workspaceMatrixTransport = nil
            resolvedTenantSlug = nil
            if let id = channels.loadedOrganisation?.id { startWorkspaceMessages(organisationId: id) }
        }
        activeConversation?.setForeground(visible)
        activeConfidentialConversation?.setForeground(visible)
        proximityRadioSession.handleSceneForegroundChange(isActive: interactive)
        if !interactive { resetProximity() }
        channels.setForeground(visible)
        if returning {
            if signOutFinishing { retrySignOut() }
            startForegroundMaintenance()
            // The member may have blocked or unblocked somebody on another device meanwhile. While the workspace
            // itself is still loading, its arrival reads the list.
            blockedMembersController.expire()
            refreshBlockedMembers()
            pushCoordinator.reconcileIfAuthorized { [weak self] in self?.currentPushOwnerContext() }
        }
    }

    private func startForegroundMaintenance() {
        guard matrixSessionExchange.isEnabled, core != nil else { return }
        foregroundMaintenanceFence?.invalidate()
        foregroundMaintenance?.cancel()
        let fence = SessionFence()
        foregroundMaintenanceFence = fence
        foregroundMaintenance = Task {
            _ = await refreshStoredWorkspaces(fence: fence, includeSelected: false)
        }
    }

    /// The persisted list alone does not authorize an exchange. Resolve every workspace again, then
    /// check the current tenant's exact slot before constructing a transport or asking for an ID token.
    func refreshStoredWorkspaces(fence: SessionFence, includeSelected: Bool = true) async -> Bool {
        guard matrixSessionExchange.isEnabled, let origin = configuration.coreApiOrigin,
              let domain = MatrixRoomClient.deriveMatrixDomain(fromCoreApiOrigin: origin, loopback: AppConfiguration.loopback)
        else { return !fence.isInvalidated }
        let parent = signInFence
        let cancellation = parent.registerCancellation { fence.invalidate() }
        defer { parent.unregisterCancellation(cancellation) }
        let source: CoreClients
        let subject: String
        let temporary: Bool
        if let core, let vaultSubject {
            source = core
            subject = vaultSubject
            temporary = false
        } else {
            // A background-only launch may restore a grant without entering an unopened workspace,
            // sharing the exact same retirement-aware prerequisite as foreground `start()`.
            guard includeSelected, phase == .restoring, canRunBackgroundRefresh,
                  defaults.bool(forKey: AppSessionModel.vaultInstalledDefaultsKey),
                  defaults.bool(forKey: FirstLaunch.markerKey), !vaultUnwiped,
                  defaults.string(forKey: AppSessionModel.explicitRetirementKey) == nil,
                  let service else { return !fence.isInvalidated }
            guard await prepareForRestoration(service: service) else { return false }
            guard let held = await service.restore(), let sub = await service.authenticatedSubject(),
                  !fence.isInvalidated, let clients = coreClients(for: held) else { return !fence.isInvalidated }
            source = clients
            subject = sub
            temporary = true
        }
        defer { if temporary { source.requester.invalidate() } }
        let issuer = source.session.issuer
        let tenants = CoreTenantClient(requester: source.requester)
        let selected = channels.loadedOrganisation?.id
        let bindings: [SessionVaultBinding]
        do { bindings = try sessionVault.knownWorkspaces(issuer: issuer) } catch { return false }
        let organisations = Set(bindings.filter {
            $0.account.userId == "@\(subject):\($0.account.serverName)"
        }.map(\.organisationId))
        var complete = true
        for organisationId in organisations.sorted() {
            if !includeSelected && (selected == organisationId || channels.loadedOrganisation?.id == organisationId) { continue }
            guard !fence.isInvalidated, !Task.isCancelled else { return false }
            guard !workspaceIsSignedOut(organisationId, issuer: issuer, subject: subject),
                  maintenanceByWorkspace[organisationId] == nil else { continue }
            // F7: Check local sealed metadata for `exchangeIsDue` BEFORE building any network
            // transport or issuing preliminary Core tenant-resolution requests for inactive spaces!
            let now = matrixSessionExchange.wallClock()
            let orgBindings = bindings.filter {
                $0.organisationId == organisationId
                    && $0.account.userId == "@\(subject):\($0.account.serverName)"
            }
            var hasDueExchangedSession = false
            for candidateBinding in orgBindings {
                do {
                    if let row = try sessionVault.existingSession(candidateBinding),
                       MatrixSessionExchangeEndpoint.isExchangedDevice(row.deviceId),
                       Self.exchangeIsDue(row, now: now) {
                        hasDueExchangedSession = true
                        break
                    }
                } catch {
                    complete = false
                }
            }
            guard hasDueExchangedSession else { continue }
            let workspaceFence = SessionFence()
            maintenanceByWorkspace[organisationId] = workspaceFence
            let registered = fence.registerCancellation { workspaceFence.invalidate() }
            defer {
                fence.unregisterCancellation(registered)
                if maintenanceByWorkspace[organisationId] === workspaceFence {
                    maintenanceByWorkspace.removeValue(forKey: organisationId)
                }
            }
            let resolution = await tenants.resolveTenant(organisationId: organisationId)
            guard !workspaceFence.isInvalidated else { complete = false; continue }
            if case .unavailable = resolution { complete = false }
            guard case let .tenant(tenant) = resolution else { continue }
            let serverName = tenant.serverName(matrixDomain: domain)
            guard let binding = bindings.last(where: { $0.organisationId == organisationId
                    && $0.account.serverName == serverName && $0.account.userId == "@\(subject):\(serverName)" }) else { continue }
            do {
                guard let row = try sessionVault.existingSession(binding),
                      MatrixSessionExchangeEndpoint.isExchangedDevice(row.deviceId),
                      Self.exchangeIsDue(row, now: matrixSessionExchange.wallClock()) else { continue }
                guard let endpoint = MatrixSessionExchangeEndpoint.validate(tenant.exchangeURL, serverName: serverName),
                      endpoint.origin == row.homeserverOrigin else { continue }
                let makeSlug: @Sendable () async throws(MatrixClientFailure) -> String = { () async throws(MatrixClientFailure) in
                    tenant.slug
                }
                guard let transport = makeMatrixTransport(organisationId: organisationId, fence: workspaceFence,
                    accountFence: workspaceFence, homeserver: .tenant(makeSlug), maintenanceBinding: binding,
                    maintenanceCore: source, maintenanceSubject: subject) else { continue }
                let renewal: @Sendable (PersistedMatrixSession) throws(MatrixClientFailure) -> Bool = {
                    (_: PersistedMatrixSession) throws(MatrixClientFailure) in true
                }
                _ = try await transport.syncWorkspace(renew: renewal, existingOnly: true)
            } catch {
                // A failed workspace does not prevent other workspaces from receiving maintenance.
                if (error as? MatrixClientFailure) != .notFound { complete = false }
            }
        }
        return complete && !fence.isInvalidated && !Task.isCancelled
    }

    nonisolated static func exchangeIsDue(_ row: MatrixSessionRecord, now: Date) -> Bool {
        now.timeIntervalSince1970 - Double(row.issuedAtMs) / 1000 >= reexchangeInterval
    }

    func nextBackgroundRefresh() -> Date? {
        guard matrixSessionExchange.isEnabled, configuration.signIn != nil else { return nil }
        let now = matrixSessionExchange.wallClock()
        guard let issuer = vaultIssuer, let subject = vaultSubject,
              let workspaces = try? sessionVault.knownWorkspaces(issuer: issuer) else {
            return now.addingTimeInterval(Self.reexchangeInterval)
        }
        let dates = workspaces.compactMap { binding -> Date? in
            guard binding.account.userId == "@\(subject):\(binding.account.serverName)",
                  !workspaceIsSignedOut(binding.organisationId),
                  let row = try? sessionVault.existingSession(binding),
                  MatrixSessionExchangeEndpoint.isExchangedDevice(row.deviceId) else { return nil }
            return Date(timeIntervalSince1970: Double(row.issuedAtMs) / 1000 + Self.reexchangeInterval)
        }
        return max(now.addingTimeInterval(15 * 60), dates.min() ?? now.addingTimeInterval(Self.reexchangeInterval))
    }

    var canActivateProximity: Bool {
        guard case .signedIn = phase, case .loaded = member,
              case let .loaded(snapshot) = workspace, snapshot.state == .initialised,
              snapshot.setup.state == .ready, snapshot.id != nil, core != nil else { return false }
        return true
    }

    /// An explicit consent action obtains fresh current-member radio material; no automatic scan.
    func prepareProximity() { activateProximity() }

    func activateProximity() {
        proximityPreparationErrorKey = nil
        prepareProximity(renewUntil: nil)
    }

    private func prepareProximity(renewUntil: UInt64?) {
        guard isForegroundActive, case .signedIn = phase, case .loaded = member,
              case let .loaded(snapshot) = workspace, snapshot.state == .initialised,
              snapshot.setup.state == .ready, let workspaceId = snapshot.id, let clients = core else { return }
        if let renewUntil {
            guard renewUntil > ProximityBounds.currentUnixSeconds(),
                  proximityScope?.organisation == snapshot.organisationId, proximityScope?.workspace == workspaceId else { return }
        }
        resetProximity()
        let attempt = proximityAttempt
        proximityScope = (snapshot.organisationId, workspaceId)
        isPreparingProximity = true
        let departure = proximityDepartureTask
        proximityTask = Task { [weak self] () -> UInt64? in
            var attemptedCheckIn = false
            var provisionalExpiry: UInt64? = nil
            do {
                await departure?.value
                try Task.checkCancellation()
                let client = CoreProximityClient(requester: clients.requester)
                let material = try await client.bootstrap(workspaceId: workspaceId)
                guard !Task.isCancelled, let self, self.proximityAttempt == attempt else { return nil }
                guard self.isForegroundActive, self.core?.requester === clients.requester,
                      case .signedIn = self.phase, case .loaded = self.member,
                      case let .loaded(current) = self.workspace,
                      current.state == .initialised, current.setup.state == .ready,
                      current.organisationId == snapshot.organisationId, current.id == workspaceId else {
                    self.resetProximity()
                    return nil
                }
                let seed = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
                try self.proximityRadioSession.provisionEpoch(
                    organisationId: material.workspaceId, scopeTag: material.scopeTag,
                    epoch: material.epoch, epochExpiresAtUnixSeconds: material.epochExpiresAtUnixSeconds,
                    epochMacKey: material.epochMacKey, deviceSeed: seed
                )
                try self.proximityRadioSession.grantForegroundConsent()
                try self.proximityRadioSession.startVoluntarySession(consentExpiresAtUnixSeconds: renewUntil)
                guard let token = self.proximityRadioSession.activeTokenHex,
                      let deadline = self.proximityRadioSession.expiresAtUnixSeconds else { throw ProximityBootstrapFailure.malformed }
                let now = ProximityBounds.currentUnixSeconds()
                guard deadline >= now + 60 else { throw ProximityBootstrapFailure.malformed }
                let ttl = min(self.proximityRadioSession.selectedDuration.durationSeconds, deadline - now)
                let localExpiry = now + ttl
                attemptedCheckIn = true
                provisionalExpiry = localExpiry
                self.proximityCheckedIn = true
                self.proximityExpiresAt = localExpiry
                let receipt = try await client.checkIn(workspaceId: workspaceId, beaconTokenHex: token,
                    ttlSeconds: ttl, statusNote: self.proximityRadioSession.statusNote, handle: nil)
                let effectiveExpiry = min(receipt.expiresAt, localExpiry)
                guard !Task.isCancelled, self.proximityAttempt == attempt else { return effectiveExpiry }
                self.proximityExpiresAt = effectiveExpiry
                guard self.isForegroundActive, self.core?.requester === clients.requester,
                      case .signedIn = self.phase, case .loaded = self.member,
                      case let .loaded(current) = self.workspace,
                      current.state == .initialised, current.setup.state == .ready,
                      current.organisationId == snapshot.organisationId, current.id == workspaceId,
                      self.proximityRadioSession.isSessionActive else {
                    self.resetProximity()
                    if self.isForegroundActive {
                        self.proximityPreparationErrorKey = "proximity.voluntary_unavailable"
                    }
                    return effectiveExpiry
                }
                self.startProximityPolling(client: client, workspaceId: workspaceId, attempt: attempt)
                self.isPreparingProximity = false
                self.proximityTask = nil
                return effectiveExpiry
            } catch {
                let failure = error as? ProximityBootstrapFailure
                let noCheckInCreated = failure == .malformed || failure == .refused
                if let self, self.proximityAttempt == attempt {
                    if noCheckInCreated { self.proximityCheckedIn = false }
                    self.resetProximity()
                    self.proximityPreparationErrorKey = "proximity.voluntary_unavailable"
                    self.proximityTask = nil
                }
                return noCheckInCreated || !attemptedCheckIn ? nil : provisionalExpiry
            }
        }
    }

    private func startProximityPolling(client: CoreProximityClient, workspaceId: String, attempt: UUID) {
        proximityPollTask?.cancel()
        proximityPollTask = Task { [weak self] in
            while !Task.isCancelled {
                guard let self, self.proximityAttempt == attempt else { return }
                guard self.isForegroundActive, self.proximityRadioSession.isSessionActive else {
                    self.resetProximity()
                    return
                }
                do {
                    let nearby = try await client.nearby(workspaceId: workspaceId)
                    guard !Task.isCancelled, self.proximityAttempt == attempt, self.isForegroundActive else { return }
                    self.proximityRadioSession.mergeBrokerPeers(nearby, reconcileRoster: true)
                    guard !Task.isCancelled, self.proximityAttempt == attempt, self.proximityRadioSession.isSessionActive else { return }
                    let observed = self.proximityRadioSession.observedTokens
                    let resolved = try await client.resolve(workspaceId: workspaceId, observedTokens: observed)
                    guard !Task.isCancelled, self.proximityAttempt == attempt, self.isForegroundActive else { return }
                    self.proximityRadioSession.mergeBrokerPeers(resolved, reconcileRoster: false)
                } catch ProximityBootstrapFailure.refused {
                    guard !Task.isCancelled, self.proximityAttempt == attempt else { return }
                    self.resetProximity()
                    self.proximityPreparationErrorKey = "proximity.voluntary_unavailable"
                    return
                } catch {
                    guard !Task.isCancelled, self.proximityAttempt == attempt else { return }
                }
                do { try await Task.sleep(nanoseconds: 8_000_000_000) }
                catch { return }
            }
        }
    }

    func leaveProximitySession() {
        proximityRadioSession.leaveProximity()
        resetProximity()
    }

    private func resetProximity() {
        let pending = proximityTask
        let checkedInExpiry = proximityCheckedIn ? proximityExpiresAt : nil
        proximityAttempt = UUID()
        pending?.cancel()
        proximityTask = nil
        proximityPollTask?.cancel()
        proximityPollTask = nil
        if let scope = proximityScope,
           pending != nil || (checkedInExpiry.map { $0 > ProximityBounds.currentUnixSeconds() } ?? false),
           let origin = configuration.coreApiOrigin, let service,
           let requester = try? requesterFactory(origin, AppConfiguration.loopback, service) {
            let previous = proximityDepartureTask
            proximityDepartureTask = Task {
                await previous?.value
                let resolvedExpiry: UInt64?
                if let pending {
                    resolvedExpiry = await pending.value
                } else {
                    resolvedExpiry = checkedInExpiry
                }
                if let expiry = resolvedExpiry, expiry > ProximityBounds.currentUnixSeconds() {
                    await CoreProximityClient(requester: requester).departPresence(workspaceId: scope.workspace)
                }
                requester.invalidate()
            }
        }
        proximityCheckedIn = false
        proximityExpiresAt = nil
        proximityScope = nil
        isPreparingProximity = false
        proximityPreparationErrorKey = nil
        proximityRadioSession.clearProvisioning()
    }

    var proximityTextChannel: WorkspaceChannel? {
        guard case let .loaded(snapshot) = workspace else { return nil }
        let activeText = (snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels))
            .filter { $0.lifecycle == .active && $0.kind == .text }
        return activeText.first(where: { $0.name.lowercased() == "proximity" })
    }

    func openProximityChannel() {
        guard case let .loaded(snapshot) = workspace, let channel = proximityTextChannel else { return }
        openChannel(channel, organisationId: snapshot.organisationId)
    }

    /// Capture authority when the sheet is offered, so an old sheet can never call a new account.
    var notificationSessionGeneration: UInt64 { sessionEpoch.current }

    var notificationsActions: NotificationsInboxActions? {
        guard let owner = core?.requester,
              notificationsSessionIsCurrent(owner, generation: sessionEpoch.current) else { return nil }
        let generation = sessionEpoch.current
        return NotificationsInboxActions(generation: generation, list: { [weak self] cursor, limit in
            guard let self else { return .failure(.signedOut) }
            return await self.listNotifications(cursor: cursor, limit: limit, owner: owner, generation: generation)
        }, markRead: { [weak self] ids, key in
            guard let self else { return .failure(.signedOut) }
            return await self.markNotificationsRead(ids: ids, idempotencyKey: key, owner: owner, generation: generation)
        })
    }

    func listNotifications(cursor: String? = nil, limit: Int = 50) async
        -> Result<CoreNotificationPage, CoreSafetyError> {
        guard let actions = notificationsActions else { return .failure(.signedOut) }
        return await actions.list(cursor, limit)
    }

    func markNotificationsRead(ids: [String], idempotencyKey: String) async -> Result<Void, CoreSafetyError> {
        guard let actions = notificationsActions else { return .failure(.signedOut) }
        return await actions.markRead(ids, idempotencyKey)
    }

    private func notificationsSessionIsCurrent(_ owner: CoreRequester, generation: UInt64) -> Bool {
        guard case .signedIn = phase else { return false }
        return core?.requester === owner && sessionEpoch.current == generation && !owner.isInvalidated
            && !signingOut && !requestingAccountDeletion && !channels.isAuthenticating
    }

    private func listNotifications(cursor: String?, limit: Int, owner: CoreRequester, generation: UInt64) async
        -> Result<CoreNotificationPage, CoreSafetyError> {
        guard notificationsSessionIsCurrent(owner, generation: generation) else { return .failure(.signedOut) }
        let result = await CoreNotificationsClient(requester: owner).listNotifications(cursor: cursor, limit: limit)
        guard !Task.isCancelled, !signingOut, core?.requester === owner,
              sessionEpoch.current == generation else { return .failure(.signedOut) }
        if case let .failure(error) = result {
            applySafetySessionEnd(error)
            if error == .signedOut || error == .signedOutNotWiped { return result }
        }
        guard !Task.isCancelled, notificationsSessionIsCurrent(owner, generation: generation) else {
            return .failure(.signedOut)
        }
        return result
    }

    private func markNotificationsRead(ids: [String], idempotencyKey: String,
                                       owner: CoreRequester, generation: UInt64) async -> Result<Void, CoreSafetyError> {
        guard notificationsSessionIsCurrent(owner, generation: generation) else { return .failure(.signedOut) }
        let result = await CoreNotificationsClient(requester: owner).markNotificationsRead(ids: ids, idempotencyKey: idempotencyKey)
        guard !Task.isCancelled, !signingOut, core?.requester === owner,
              sessionEpoch.current == generation else { return .failure(.signedOut) }
        if case let .failure(error) = result {
            applySafetySessionEnd(error)
            if error == .signedOut || error == .signedOutNotWiped { return result }
        }
        guard !Task.isCancelled, notificationsSessionIsCurrent(owner, generation: generation) else {
            return .failure(.signedOut)
        }
        return result
    }

    func requestAccountDeletion(reason: String?, idempotencyKey: UUID) async
        -> Result<AccountDeletionReceipt, CoreSafetyError> {
        guard !requestingAccountDeletion, !signingOut, !channels.isAuthenticating,
              case .signedIn = phase, let _ = service, let core else { return .failure(.unavailable) }
        requestingAccountDeletion = true
        switchCommitGate.beginGlobalRetirement()
        queuedSpaceSwitch = nil
        activeSpaceSwitchTask?.cancel()
        activeSpaceSwitchTask = nil
        defer {
            requestingAccountDeletion = false
            if !signingOut && loadGlobalRetirementMarker() == nil {
                switchCommitGate.endGlobalRetirement()
            }
        }
        let requester = core.requester
        let result = await CoreSafetyClient(requester: requester).requestAccountDeletion(
            reason: reason, idempotencyKey: idempotencyKey)
        // An answer belonging to a replaced sign-in must never sign the new account out.
        guard self.core?.requester === requester else { return .failure(.unavailable) }
        switch result {
        case let .success(receipt):
            guard receipt.status != .failed else { return .failure(.rejected) }
            // No authentication can start while this request owns the deletion fence. Close the
            // requester immediately; signOut rotates the workspace fences and cancels their work.
            let initialClaim = pushCoordinator.claimSharedNotificationSessionsForSignOut(issuer: nil)
            requester.invalidate()
            workspaceMatrixStart?.task.cancel()
            try? confidentialTrustStoreWipe()
            signOut(initialClaimedSessions: initialClaim.claimed, initialClaimOk: initialClaim.ok)
        case let .failure(error): applySafetySessionEnd(error)
        }
        return result
    }

    /// Supplied only by a verified directory binding, scoped by organisation and full Matrix sender ID.
    /// The timeline itself has no Core membership IDs. An absent binding must keep reporting hidden.
    var reportMembershipId: (@MainActor (String, String) -> UUID?)?
    /// Bumped whenever the in-memory resolved sender directory changes for the active conversation.
    @Published private(set) var reportSendersRevision: UInt64 = 0

    private struct ReportSenderResolutionScope: Equatable {
        let organisationId: String
        let channelId: String
        let conversationId: ObjectIdentifier
    }

    private struct ReportSenderResolutionState {
        var scope: ReportSenderResolutionScope?
        var generation: UInt64 = 0
        var resolved: [String: UUID] = [:]
        var settled: Set<String> = []
        var inFlight: Set<String> = []
        var tasks: [UUID: Task<Void, Never>] = [:]
    }

    /// Memory-only (`Cache-Control: no-store`), conversation-scoped and generation-fenced directory cache.
    private var reportSenderResolution = ReportSenderResolutionState()

    private func resetReportSenderResolution() {
        let hadState = !reportSenderResolution.resolved.isEmpty
            || !reportSenderResolution.settled.isEmpty
            || !reportSenderResolution.inFlight.isEmpty
            || !reportSenderResolution.tasks.isEmpty
            || reportSenderResolution.scope != nil
        let tasks = Array(reportSenderResolution.tasks.values)
        reportSenderResolution.generation &+= 1
        reportSenderResolution.scope = nil
        reportSenderResolution.resolved.removeAll()
        reportSenderResolution.settled.removeAll()
        reportSenderResolution.inFlight.removeAll()
        reportSenderResolution.tasks.removeAll()
        for task in tasks { task.cancel() }
        if hadState {
            reportSendersRevision &+= 1
        }
    }

    private func resolvedReportMembershipId(for conversation: ChannelConversationModel, sender: String) -> UUID? {
        if let override = reportMembershipId {
            return override(conversation.scope.organisationId, sender)
        }
        let expected = ReportSenderResolutionScope(
            organisationId: conversation.scope.organisationId,
            channelId: conversation.scope.channelId,
            conversationId: ObjectIdentifier(conversation)
        )
        guard reportSenderResolution.scope == expected else { return nil }
        return reportSenderResolution.resolved[sender]
    }

    func resolveActiveConversationReportSenders() {
        guard reportMembershipId == nil,
              case .signedIn = phase, !signingOut, !requestingAccountDeletion,
              let requester = core?.requester, !requester.isInvalidated,
              let conversation = activeConversation, !conversation.fence.isInvalidated,
              !conversation.accessEnded,
              let ownUserId = activeMatrixSession?.userId,
              channels.loadedOrganisation?.id == conversation.scope.organisationId else { return }
        var seen: Set<String> = []
        var candidates: [String] = []
        // Hidden messages included: a block without a user ID is matched through this very resolution.
        for message in conversation.loadedMessages {
            guard !message.isRedacted,
                  message.deliveryStatus == .sent,
                  let eventId = message.eventId, !eventId.isEmpty,
                  message.sender != ownUserId,
                  CoreSafetyClient.isValidMatrixUserId(message.sender),
                  seen.insert(message.sender).inserted else { continue }
            candidates.append(message.sender)
        }
        enqueueReportSenderResolution(senders: candidates, for: conversation, requester: requester)
    }

    func resolveReportSenderIfNeeded(for message: MatrixTimelineMessage) {
        guard reportMembershipId == nil,
              case .signedIn = phase, !signingOut, !requestingAccountDeletion,
              let requester = core?.requester, !requester.isInvalidated,
              let conversation = activeConversation, !conversation.fence.isInvalidated,
              !conversation.accessEnded,
              let ownUserId = activeMatrixSession?.userId,
              channels.loadedOrganisation?.id == conversation.scope.organisationId,
              !message.isRedacted,
              message.deliveryStatus == .sent,
              let eventId = message.eventId, !eventId.isEmpty,
              message.sender != ownUserId,
              CoreSafetyClient.isValidMatrixUserId(message.sender),
              conversation.messages.contains(where: {
                  $0.eventId == eventId && $0.sender == message.sender && !$0.isRedacted && $0.deliveryStatus == .sent
              }) else { return }
        enqueueReportSenderResolution(senders: [message.sender], for: conversation, requester: requester)
    }

    private func enqueueReportSenderResolution(
        senders: [String],
        for conversation: ChannelConversationModel,
        requester: CoreRequester
    ) {
        guard !senders.isEmpty,
              TrustPolicy.canonicalNonNilUUID(conversation.scope.organisationId),
              let organisationId = UUID(uuidString: conversation.scope.organisationId),
              TrustPolicy.canonicalNonNilUUID(conversation.scope.channelId),
              let channelId = UUID(uuidString: conversation.scope.channelId) else { return }
        let expectedScope = ReportSenderResolutionScope(
            organisationId: conversation.scope.organisationId,
            channelId: conversation.scope.channelId,
            conversationId: ObjectIdentifier(conversation)
        )
        if reportSenderResolution.scope != expectedScope {
            resetReportSenderResolution()
            reportSenderResolution.scope = expectedScope
        }
        let pending = senders.filter { sender in
            reportSenderResolution.resolved[sender] == nil
                && !reportSenderResolution.settled.contains(sender)
                && !reportSenderResolution.inFlight.contains(sender)
        }
        guard !pending.isEmpty else { return }
        let batchSize = CoreSafetyClient.maxResolveReportSendersBatchSize
        let chunks = stride(from: 0, to: pending.count, by: batchSize).map { start in
            Array(pending[start..<min(start + batchSize, pending.count)])
        }
        let generation = reportSenderResolution.generation
        let taskId = UUID()
        reportSenderResolution.inFlight.formUnion(pending)
        let task = Task { @MainActor [weak self, weak conversation] in
            var remaining = Set(pending)
            defer {
                if let self, self.reportSenderResolution.generation == generation {
                    self.reportSenderResolution.tasks.removeValue(forKey: taskId)
                    self.reportSenderResolution.inFlight.subtract(remaining)
                }
            }
            for chunk in chunks {
                guard !Task.isCancelled,
                      let self, let conversation,
                      self.reportSenderResolution.generation == generation,
                      self.reportSenderResolution.scope == expectedScope,
                      self.activeConversation === conversation,
                      !conversation.fence.isInvalidated,
                      !conversation.accessEnded,
                      case .signedIn = self.phase,
                      !self.signingOut, !self.requestingAccountDeletion,
                      self.core?.requester === requester, !requester.isInvalidated,
                      self.channels.loadedOrganisation?.id == conversation.scope.organisationId else {
                    return
                }
                let result = await CoreSafetyClient(requester: requester).resolveReportSenders(
                    organisationId: organisationId,
                    channelId: channelId,
                    matrixUserIds: chunk
                )
                if case let .failure(error) = result,
                   error == .signedOut || error == .signedOutNotWiped,
                   self.core?.requester === requester {
                    self.applySafetySessionEnd(error)
                    return
                }
                guard !Task.isCancelled,
                      self.reportSenderResolution.generation == generation,
                      self.reportSenderResolution.scope == expectedScope,
                      self.activeConversation === conversation,
                      !conversation.fence.isInvalidated,
                      !conversation.accessEnded,
                      case .signedIn = self.phase,
                      !self.signingOut, !self.requestingAccountDeletion,
                      self.core?.requester === requester, !requester.isInvalidated,
                      self.channels.loadedOrganisation?.id == conversation.scope.organisationId else {
                    return
                }
                self.reportSenderResolution.inFlight.subtract(chunk)
                remaining.subtract(chunk)
                switch result {
                case let .success(members):
                    var changed = false
                    for sender in chunk {
                        self.reportSenderResolution.settled.insert(sender)
                        if let membershipId = members[sender],
                           TrustPolicy.canonicalNonNilUUID(membershipId.uuidString.lowercased()) {
                            if self.reportSenderResolution.resolved[sender] != membershipId {
                                self.reportSenderResolution.resolved[sender] = membershipId
                                changed = true
                            }
                        }
                    }
                    if changed {
                        self.reportSendersRevision &+= 1
                        self.blockedMembersController.recordResolvedSenders(
                            self.reportSenderResolution.resolved, organisationId: organisationId)
                    }
                case let .failure(error):
                    if !error.isRetryable {
                        self.reportSenderResolution.settled.formUnion(chunk)
                    }
                    return
                }
            }
        }
        reportSenderResolution.tasks[taskId] = task
    }

    func reportSubmission(for message: MatrixTimelineMessage) ->
        (@MainActor @Sendable (String, UUID) async -> Result<AbuseReportReceipt, CoreSafetyError>)? {
        guard case .signedIn = phase, !signingOut, !requestingAccountDeletion,
              let requester = core?.requester, !requester.isInvalidated,
              let conversation = activeConversation, !conversation.fence.isInvalidated,
              !conversation.accessEnded, let ownUserId = activeMatrixSession?.userId,
              !message.isRedacted, message.deliveryStatus == .sent, message.sender != ownUserId,
              let eventId = message.eventId, !eventId.isEmpty,
              TrustPolicy.canonicalNonNilUUID(conversation.scope.organisationId),
              let organisationId = UUID(uuidString: conversation.scope.organisationId),
              TrustPolicy.canonicalNonNilUUID(conversation.scope.channelId),
              let channelId = UUID(uuidString: conversation.scope.channelId),
              let membershipId = resolvedReportMembershipId(for: conversation, sender: message.sender),
              TrustPolicy.canonicalNonNilUUID(membershipId.uuidString.lowercased()),
              channels.loadedOrganisation?.id == conversation.scope.organisationId else { return nil }
        return { [weak self, weak conversation] reason, key in
            guard let self, let conversation, self.activeConversation === conversation,
                  case .signedIn = self.phase, !self.signingOut, !self.requestingAccountDeletion,
                  !requester.isInvalidated,
                  self.channels.loadedOrganisation?.id == conversation.scope.organisationId,
                  self.core?.requester === requester, !conversation.fence.isInvalidated,
                  !conversation.accessEnded,
                  self.resolvedReportMembershipId(for: conversation, sender: message.sender) == membershipId,
                  conversation.messages.contains(where: {
                      $0.eventId == eventId && $0.sender == message.sender && !$0.isRedacted && $0.deliveryStatus == .sent
                  }) else { return .failure(.unavailable) }
            let result = await CoreSafetyClient(requester: requester).createAbuseReport(
                organisationId: organisationId, membershipId: membershipId, channelId: channelId,
                eventId: eventId, reason: reason, idempotencyKey: key)
            // Session-end receipts precede conversation/requester liveness: the token service may
            // already have cleared the grant and closed the conversation on a repeated 401.
            guard self.core?.requester === requester else { return .failure(.unavailable) }
            if case let .failure(error) = result { self.applySafetySessionEnd(error) }
            guard !requester.isInvalidated, !conversation.fence.isInvalidated else {
                if case .failure(.signedOut) = result { return result }
                if case .failure(.signedOutNotWiped) = result { return result }
                return .failure(.unavailable)
            }
            return result
        }
    }

    // MARK: Blocked members

    /// The members blocked in the loaded organisation, as the server last confirmed them.
    var blockedMembers: [BlockedMemberRecord] { blockedMembersController.members }

    /// Who may read or change the blocks right now: the signed-in requester and the organisation on screen.
    private func blockedMembersOwner() -> (requester: CoreRequester, organisationId: UUID)? {
        guard case .signedIn = phase, !signingOut, !requestingAccountDeletion,
              let requester = core?.requester, !requester.isInvalidated,
              let loaded = channels.loadedOrganisation?.id, !workspaceIsSignedOut(loaded),
              TrustPolicy.canonicalNonNilUUID(loaded), let organisationId = UUID(uuidString: loaded) else { return nil }
        return (requester, organisationId)
    }

    /// A workspace reload keeps the list it has; another organisation, a new session or an earlier failure reads it.
    private func loadBlockedMembersIfNeeded() {
        guard let owner = blockedMembersOwner() else { return }
        if blockedMembersController.organisationId == owner.organisationId {
            switch blockedMembersController.loadState {
            case .loading, .loaded: return
            case .idle, .failed: break
            }
        }
        refreshBlockedMembers()
    }

    @discardableResult
    func refreshBlockedMembers() -> Task<Void, Never>? {
        guard let owner = blockedMembersOwner() else { return nil }
        let requester = owner.requester
        return blockedMembersController.refresh(organisationId: owner.organisationId, requester: requester,
                                                reader: blockedMembersReader) { [weak self] error in
            guard let self, self.core?.requester === requester else { return }
            self.applySafetySessionEnd(error)
        }
    }

    /// Hides the member's messages as soon as the server confirms the block. `sender` is the verified sender the
    /// membership was resolved from, needed when the server has no user ID for the member.
    func blockUser(membershipId: UUID, sender: String? = nil, idempotencyKey: UUID) async
        -> Result<BlockedMemberRecord, CoreSafetyError> {
        guard let owner = blockedMembersOwner() else { return .failure(.unavailable) }
        let result = await blockedMembersController.block(
            membershipId: membershipId, sender: sender, organisationId: owner.organisationId,
            idempotencyKey: idempotencyKey, requester: owner.requester)
        guard core?.requester === owner.requester else { return .failure(.unavailable) }
        if case let .failure(error) = result { settleBlockFailure(error) }
        return result
    }

    private func settleBlockFailure(_ error: CoreSafetyError) {
        applySafetySessionEnd(error)
        // The server may have accepted a change whose answer was lost: its list says so, once read after the change.
        guard error.isRetryable else { return }
        blockedMembersController.noteAmbiguousMutation()
        refreshBlockedMembers()
    }

    /// Shows the member's messages again once the server confirms that they are no longer blocked.
    func unblockUser(membershipId: UUID) async -> Result<Void, CoreSafetyError> {
        guard let owner = blockedMembersOwner() else { return .failure(.unavailable) }
        let result = await blockedMembersController.unblock(
            membershipId: membershipId, organisationId: owner.organisationId, requester: owner.requester)
        guard core?.requester === owner.requester else { return .failure(.unavailable) }
        if case let .failure(error) = result { settleBlockFailure(error) }
        return result
    }

    /// Offered exactly where reporting is: another member's sent message whose sender is a verified membership.
    func blockSubmission(for message: MatrixTimelineMessage) ->
        (@MainActor @Sendable (UUID) async -> Result<BlockedMemberRecord, CoreSafetyError>)? {
        guard reportSubmission(for: message) != nil, let conversation = activeConversation,
              let membershipId = resolvedReportMembershipId(for: conversation, sender: message.sender),
              let owner = blockedMembersOwner() else { return nil }
        let sender = message.sender
        // The message is not checked again: a list read between two attempts may already have hidden it.
        return { [weak self] key in
            guard let self, let current = self.blockedMembersOwner(), current.requester === owner.requester,
                  current.organisationId == owner.organisationId else { return .failure(.unavailable) }
            return await self.blockUser(membershipId: membershipId, sender: sender, idempotencyKey: key)
        }
    }

    /// Captured when the sheet is offered, so an old sheet never acts for a new account or organisation.
    var blockedUsersActions: BlockedUsersActions? {
        guard let owner = blockedMembersOwner() else { return nil }
        let isCurrent: @MainActor (AppSessionModel) -> Bool = { session in
            guard let current = session.blockedMembersOwner() else { return false }
            return current.requester === owner.requester && current.organisationId == owner.organisationId
        }
        return BlockedUsersActions(generation: sessionEpoch.current, controller: blockedMembersController,
                                   refresh: { [weak self] in
            guard let self, isCurrent(self) else { return }
            await self.refreshBlockedMembers()?.value
        }, unblock: { [weak self] membershipId in
            guard let self, isCurrent(self) else { return .failure(.unavailable) }
            return await self.unblockUser(membershipId: membershipId)
        }, name: { [weak self] record in
            guard let self, let sender = self.blockedMembersController.sender(for: record) else { return nil }
            let known = self.directMessagesController.knownRoster.first { $0.userId == sender }?.displayName
            return known.flatMap { $0.isEmpty ? nil : $0 } ?? MatrixTimelineReducer.displayName(fromSender: sender)
        })
    }

    private func applyBlockedSenders() {
        let senders = blockedMembersController.blockedSenders
        // Cached messages do not say who sent them, so the rooms are cached again as they are opened.
        if let organisationId = channels.loadedOrganisation?.id { workspaceSearchCache.clearOrganisation(organisationId) }
        directMessagesController.setBlockedSenders(senders)
        activeConversation?.setBlockedSenders(senders)
        // An open search drops the results it shows and searches again.
        searchInvalidationRevision &+= 1
    }

    /// Forgets every block at an account or organisation boundary. A conversation still open is about to close and
    /// keeps its own filter until then, so nothing hidden shows up on the way out.
    private func resetBlockedMembers() {
        blockedMembersController.reset()
        directMessagesController.setBlockedSenders([])
    }

    private func applySafetySessionEnd(_ error: CoreSafetyError) {
        guard error == .signedOut || error == .signedOutNotWiped else { return }
        resetReportSenderResolution()
        core?.requester.invalidate()
        if let context = channels.beginSignOut() {
            channels.completeSignOut(context, notWiped: error == .signedOutNotWiped)
        }
        // A terminal or busy coordinator must not leave the UI signed in after tokens were cleared.
        if case .signedIn = phase {
            disconnectVoiceCallForAccountBoundary()
            channels.closeReads()
            rotateSignInFence()
            let retiringFence = rotateSessionFence()
            activeVaultOrganisationId = nil
            activeMatrixSession = nil
            closeChannel()
            let wiped = wipeSessionVaultAndDeviceIds(invalidating: retiringFence)
            phase = .signedOut
            noticeKey = wiped ? "session.ended" : "session.not_wiped"
        }
        // Whichever path ended the session above, no block outlives it.
        resetBlockedMembers()
        if error == .signedOutNotWiped { sessionNotWiped() }
    }

    func signOut() {
        signOut(initialClaimedSessions: [], initialClaimOk: true)
    }

    private func signOut(
        initialClaimedSessions: [ClaimedNotificationSession],
        initialClaimOk: Bool
    ) {
        guard !signingOut, !channels.isAuthenticating, case let .signedIn(session) = phase, let service else { return }
        if service.supportsMultiIssuer {
            signOutAllMultiIssuer(
                activeSession: session,
                service: service,
                initialClaimedSessions: initialClaimedSessions,
                initialClaimOk: initialClaimOk
            )
            return
        }
        signingOut = true
        workspaceSignOutNotice = nil
        pendingPushTap = nil
        let singleCanonical = canonicalIssuerKey(session.issuer)
        if let singleCanonical { retiringIssuers.insert(singleCanonical) }
        let singleInitialClaim = pushCoordinator.claimSharedNotificationSessionsForSignOut(issuer: nil)
        let combinedInitialClaimed = initialClaimedSessions + singleInitialClaim.claimed
        let combinedInitialClaimOk = initialClaimOk && singleInitialClaim.ok
        resetProximity()
        disconnectVoiceCallForAccountBoundary()
        let departure = proximityDepartureTask
        let pushDeviceId = registeredPushDeviceId ?? defaults.string(forKey: Self.pushDeviceIdDefaultsKey)
        let legacy = retirementLegacyBinding()
        let retiringFence = rotateSessionFence()
        rotateSignInFence()
        closeChannel()
        signOutReplayFence?.invalidate()
        let fence = SessionFence()
        signOutReplayFence = fence
        let concrete = service as? KoderaSignInService
        if concrete != nil { defaults.set(session.issuer, forKey: Self.explicitRetirementKey) }
        let vaultWiped = wipeSessionVaultAndDeviceIds(invalidating: retiringFence, legacy: legacy)
        let owed = try? sessionVault.pendingSignOuts().contains { $0.target.issuer == session.issuer }
        let needsRetirementOwner = owed != false || !vaultWiped || pushDeviceId != nil

        if needsRetirementOwner, let concrete {
            retirementRequesterBasis = core?.requester
            retiringRealm = true
            signOutTask = Task {
                defer { retiringRealm = false; updateSignOutFinishing() }
                var grantWiped = false
                do {
                    detachedGrant = try await concrete.detachForSignOut(issuer: session.issuer)
                    grantWiped = detachedGrant?.wiped ?? true
                } catch {
                    // In particular, a transient read failure must never delete the cold grant.
                }
                let context = channels.beginSignOut()
                signingOut = false
                if vaultWiped && grantWiped {
                    defaults.removeObject(forKey: AppSessionModel.explicitRetirementKey)
                }
                updateSignOutFinishing()
                await departure?.value
                let retiredRequester = makeRetirementRequester(detachedGrant, basedOn: retirementRequesterBasis)
                await replayRetirement(issuer: session.issuer, requester: retiredRequester, fence: fence,
                                       detached: detachedGrant, liveService: nil, allowUnwiped: true)
                let sharedCleared = await pushCoordinator.retirePushForBoundary(
                    issuer: singleCanonical,
                    requester: retiredRequester,
                    isGlobalBoundary: true,
                    initialClaimedSessions: combinedInitialClaimed,
                    hasGrantForIssuer: Self.makeHasGrantCheck(service: service)
                ) && combinedInitialClaimOk
                if let singleCanonical { retiringIssuers.remove(singleCanonical) }
                await revokePushWakeup(pushDeviceId, requester: retiredRequester)
                retiredRequester?.invalidate()
                if vaultWiped && grantWiped && sharedCleared { await finishDetachedGrant() }
                if let context { channels.completeSignOut(context, notWiped: !vaultWiped || !grantWiped || !sharedCleared) }
            }
        } else {
            // A realm-only sign-out keeps the service's ordinary generation and revocation ordering.
            // A cold launch still owes the realm wipe while this task owns the recovery marker.
            let id = UUID()
            if concrete != nil { realmOnlySignOutID = id }
            updateSignOutFinishing()
            let requester = needsRetirementOwner
                ? configuration.coreApiOrigin.flatMap { try? requesterFactory($0, AppConfiguration.loopback, service) } : nil
            let context = channels.beginSignOut()
            signOutTask = Task {
                await departure?.value
                await replayRetirement(issuer: session.issuer, requester: requester, fence: fence, detached: nil,
                                       liveService: service)
                let sharedCleared = await pushCoordinator.retirePushForBoundary(
                    issuer: singleCanonical,
                    requester: requester,
                    isGlobalBoundary: true,
                    initialClaimedSessions: combinedInitialClaimed,
                    hasGrantForIssuer: Self.makeHasGrantCheck(service: service)
                ) && combinedInitialClaimOk
                if let singleCanonical { retiringIssuers.remove(singleCanonical) }
                await revokePushWakeup(pushDeviceId, requester: requester)
                requester?.invalidate()
                signingOut = false
                let serviceNotWiped: Bool
                do throws(SessionNotWiped) { try await service.signOut(); serviceNotWiped = false }
                catch { serviceNotWiped = true }
                if realmOnlySignOutID == id {
                    realmOnlySignOutID = nil
                    if !serviceNotWiped && vaultWiped && sharedCleared {
                        defaults.removeObject(forKey: Self.explicitRetirementKey)
                    }
                }
                updateSignOutFinishing()
                if let context { channels.completeSignOut(context, notWiped: serviceNotWiped || !vaultWiped || !sharedCleared) }
            }
        }
    }

    private func retirementLegacyBinding() -> SessionVaultBinding? {
        if let binding = vaultBinding() { return binding }
        guard let parts = vaultBindingParts(), let organisation = channels.loadedOrganisation else { return nil }
        return parts.binding(slug: organisation.slug)
    }

    private func makeRetirementRequester(_ grant: DetachedRealmGrant?, basedOn previous: CoreRequester? = nil) -> CoreRequester? {
        guard let grant, let origin = configuration.coreApiOrigin else { return nil }
        if let previous { return try? previous.replacingTokens(grant, loopback: AppConfiguration.loopback) }
        return try? CoreRequester(coreApiOrigin: origin, loopback: AppConfiguration.loopback, tokens: grant)
    }

    private func revokePushWakeup(_ deviceId: String?, requester: CoreRequester?) async {
        guard let deviceId, let requester else { return }
        try? await PushWakeupCoordinator(requester: requester).revokeOnSignOut(deviceId: deviceId)
    }

    private func recoverRetirement(issuer: String, service: KoderaSignInService) async -> Bool {
        guard !signingOut else { return false }
        signingOut = true
        defer { signingOut = false; updateSignOutFinishing() }
        do {
            // Acquire the readable grant before any first-launch wipe can remove its persisted copy.
            let owner: DetachedRealmGrant?
            if let existing = detachedGrant, existing.issuer == issuer {
                try await service.wipeDetachedCopy(issuer: issuer)
                owner = existing
            } else {
                owner = try await service.detachForSignOut(issuer: issuer)
                detachedGrant = owner
                if owner?.wiped == false { throw SessionNotWiped() }
            }
            try sessionVault.retireSessions(issuer: issuer) {}
            try confidentialTrustStoreWipe()
            guard matrixAccessEndedAccounts.vaultWiped(issuer: issuer) else { throw SessionNotWiped() }
            defaults.removeObject(forKey: Self.explicitRetirementKey)
            defaults.removeObject(forKey: Self.wipeIssuerKey)
            defaults.removeObject(forKey: Self.vaultUnwipedDefaultsKey)
            defaults.removeObject(forKey: Self.trustStoreUnwipedDefaultsKey)
            vaultUnwiped = false
            defaults.set(true, forKey: FirstLaunch.markerKey)
            let requester = makeRetirementRequester(owner, basedOn: retirementRequesterBasis)
            await replayRetirement(issuer: issuer, requester: requester, fence: SessionFence(), detached: owner, liveService: nil)
            requester?.invalidate()
            await finishDetachedGrant()
            return true
        } catch { return false }
    }

    private func finishDetachedGrant(force: Bool = false) async {
        if let owner = detachedGrant {
            if !force {
                // A surviving tokenless admission still needs this exact subject after a reconnect.
                // Keep its detached grant in memory while the device is signed out.
                guard let pending = try? sessionVault.pendingSignOuts() else { return }
                for intent in pending where intent.needsRealmGrant && intent.target.issuer == owner.issuer {
                    if await owner.hasSubject(intent.target.subject) { return }
                }
            }
            await owner.revoke()
        }
        detachedGrant = nil
        retirementRequesterBasis = nil
    }

    private func signOutAllMultiIssuer(
        activeSession session: Session,
        service: any SignInService,
        initialClaimedSessions: [ClaimedNotificationSession] = [],
        initialClaimOk: Bool = true
    ) {
        signingOut = true
        workspaceSignOutNotice = nil
        pendingLeaveCallSwitch = nil
        isPresentingAddSpaceSheet = false
        pendingReauthSpace = nil
        additionalSignInAttempt = nil
        isAddingSpace = false
        additionalSignInTask?.cancel()
        additionalSignInTask = nil
        queuedSpaceSwitch = nil
        activeSpaceSwitchTask?.cancel()
        activeSpaceSwitchTask = nil

        // Capture explicit retiring issuer & owner generation BEFORE `channels.beginSignOut()` clears `core`,
        // then raise the lock-free global retirement barrier + directory deletion barrier synchronously.
        let retiringIssuer = session.issuer
        let retiringCanonical = canonicalIssuerKey(retiringIssuer)
        let retiringOwner = service.currentOwnerGenerationSnapshot()
        pendingPushTap = nil
        if let retiringCanonical { retiringIssuers.insert(retiringCanonical) }
        let initialSharedClaim = pushCoordinator.claimSharedNotificationSessionsForSignOut(issuer: nil)
        let combinedInitialClaimed = initialClaimedSessions + initialSharedClaim.claimed
        let combinedInitialClaimOk = initialClaimOk && initialSharedClaim.ok
        switchCommitGate.beginGlobalRetirement()
        service.beginGlobalSignOut(retiringOwner: retiringOwner)
        knownSpaceDirectoryQueue?.raiseSignOutDeletionBarrier()
        persistGlobalRetirementMarker(activeIssuer: retiringIssuer)

        resetProximity()
        disconnectVoiceCallForAccountBoundary()
        let departure = proximityDepartureTask
        let pushDeviceId = registeredPushDeviceId ?? defaults.string(forKey: Self.pushDeviceIdDefaultsKey)
        let retiringFence = rotateSessionFence()
        rotateSignInFence()
        closeChannel()
        signOutReplayFence?.invalidate()
        let fence = SessionFence()
        signOutReplayFence = fence

        // Build owner-bound retirement requester BEFORE `channels.beginSignOut()` clears `core`.
        let requester = configuration.coreApiOrigin.flatMap {
            try? requesterFactory($0, AppConfiguration.loopback, service)
        }
        if let retiringOwner, let requester {
            requester.bindTokens(OwnerBoundAccessTokenProvider(service: service, owner: retiringOwner, issuer: retiringIssuer))
        }

        // Wipe ALL issuers' vault slots + confidential trust store.
        // Keep `pushDeviceIdDefaultsKey` intact until `retirePushForBoundary` captures & enqueues it!
        registeredPushDeviceId = nil
        var vaultWiped = true
        do {
            try sessionVault.retireSessions(issuer: nil) {
                retiringFence.invalidate()
            }
            do {
                try confidentialTrustStoreWipe()
                defaults.removeObject(forKey: Self.trustStoreUnwipedDefaultsKey)
            } catch {
                defaults.set(true, forKey: Self.trustStoreUnwipedDefaultsKey)
                vaultWiped = false
            }
            if vaultWiped {
                vaultUnwiped = false
                defaults.removeObject(forKey: Self.vaultUnwipedDefaultsKey)
            }
        } catch {
            vaultWiped = false
            vaultUnwiped = true
            defaults.set(true, forKey: Self.vaultUnwipedDefaultsKey)
        }

        vaultIssuer = nil
        vaultSubject = nil
        core = nil
        let context = channels.beginSignOut()
        knownSpaces = []
        activeSpaceKey = nil
        signedOutSpaceKeys = []
        knownSpaceDirectoryCache = KnownSpaceDirectory()
        updateSignOutFinishing()

        signOutTask = Task {
            await departure?.value
            await knownSpaceDirectoryQueue?.drainBarrier()
            // Complete grant-dependent Matrix retirement replay for the retiring issuer BEFORE
            // `signOutAllStrict()` wipes all OIDC grants.
            await replayRetirement(
                issuer: retiringIssuer,
                requester: requester,
                fence: fence,
                detached: nil,
                liveService: service,
                allowUnwiped: true
            )
            let sharedCleared = await pushCoordinator.retirePushForBoundary(
                issuer: retiringCanonical,
                requester: requester,
                isGlobalBoundary: true,
                initialClaimedSessions: combinedInitialClaimed,
                hasGrantForIssuer: Self.makeHasGrantCheck(service: service)
            )
            if let retiringCanonical { retiringIssuers.remove(retiringCanonical) }
            await revokePushWakeup(pushDeviceId, requester: requester)
            requester?.invalidate()
            let oidcWiped = await service.signOutAllStrict()
            let remainingVaults = (try? sessionVault.hasAnyStoredSessions()) ?? true
            let remainingGrants = issuerStore?.hasAnyStoredGrant() ?? false
            let remainingSharedNotifications = pushCoordinator.hasSurvivingSharedNotificationRecords()
            let allWiped = vaultWiped && oidcWiped && combinedInitialClaimOk && sharedCleared
                && !remainingVaults && !remainingGrants && !remainingSharedNotifications
            if allWiped {
                finalizeGlobalRetirementSuccess()
            }
            signingOut = false
            updateSignOutFinishing()
            if let context { channels.completeSignOut(context, notWiped: !allWiped) }
        }
    }

    /// Centralized completion reset for global sign-out and cold recovery.
    func finalizeGlobalRetirementSuccess() {
        clearGlobalRetirementMarker()
        pendingFailedIssuerOidcCleanups.removeAll()
        pendingFailedIssuerVaultCleanups.removeAll()
        pendingFailedIssuerNotificationCleanups.removeAll()
        pendingFailedRecordKeyNotificationCleanups.removeAll()
        savePendingFailedIssuerCleanups()
        knownSpaces = []
        activeSpaceKey = nil
        signedOutSpaceKeys = []
        knownSpaceDirectoryCache = KnownSpaceDirectory()
        vaultUnwiped = false
        defaults.removeObject(forKey: Self.vaultUnwipedDefaultsKey)
        defaults.removeObject(forKey: Self.wipeIssuerKey)
        defaults.removeObject(forKey: Self.explicitRetirementKey)
        defaults.removeObject(forKey: Self.trustStoreUnwipedDefaultsKey)
        defaults.set(true, forKey: FirstLaunch.markerKey)
        switchCommitGate.endGlobalRetirement()
    }

    private func updateSignOutFinishing() {
        let unfilteredPendingSignOuts = (try? sessionVault.pendingSignOuts().isEmpty) != true
        hasPendingSignOutReplay = unfilteredPendingSignOuts
        signOutFinishing = vaultUnwiped
            || defaults.string(forKey: Self.explicitRetirementKey) != nil
            || loadGlobalRetirementMarker() != nil
            || defaults.bool(forKey: Self.trustStoreUnwipedDefaultsKey)
            || ((try? sessionVault.hasPendingLocalRetirement()) != false)
            || hasPendingSignOutReplay
            || !pendingFailedIssuerOidcCleanups.isEmpty
            || !pendingFailedIssuerVaultCleanups.isEmpty
            || !pendingFailedIssuerNotificationCleanups.isEmpty
            || !pendingFailedRecordKeyNotificationCleanups.isEmpty
            || pushCoordinator.hasPendingCleanups()
    }

    private func replayRetirement(issuer: String?, requester: CoreRequester?, fence: SessionFence,
                                  detached: DetachedRealmGrant?, liveService: (any SignInService)?,
                                  allowUnwiped: Bool = false, excludingIssuer: String? = nil) async {
        guard allowUnwiped || !vaultUnwiped else { return }
        let domain = configuration.coreApiOrigin.flatMap {
            MatrixRoomClient.deriveMatrixDomain(fromCoreApiOrigin: $0, loopback: AppConfiguration.loopback)
        }
        let replay = MatrixSignOutReplay(vault: sessionVault, protocolClass: matrixProtocolClass,
            loopback: AppConfiguration.loopback, sleep: matrixSessionExchange.sleepForRetry,
            now: matrixSessionExchange.wallClock)
        let liveIssuer = core?.session.issuer ?? issuer
        try? await replay.run(issuer: issuer, excludingIssuer: excludingIssuer, fence: fence, lookup: { intent in
            guard let requester, let domain, let organisationId = intent.organisationId,
                  intent.target.issuer == (detached?.issuer ?? liveIssuer) else { return .notAdvertised }
            return await CoreTenantClient(requester: requester).exchangeEndpoint(
                organisationId: organisationId, serverName: intent.target.serverName, matrixDomain: domain)
        }, hasGrant: { target in
            if let detached, detached.issuer == target.issuer { return await detached.hasSubject(target.subject) }
            guard liveIssuer == target.issuer, liveService is any ExchangeIDTokenSource else { return false }
            return await liveService?.authenticatedSubject() == target.subject
        }, token: { (target: MatrixSignOutTarget) async throws(AccessTokenFailure) in
            if let detached, detached.issuer == target.issuer { return try await detached.idToken(subject: target.subject) }
            guard liveIssuer == target.issuer else { throw .signedOut }
            if let concrete = liveService as? KoderaSignInService {
                return try await concrete.signOutIDToken(issuer: target.issuer, subject: target.subject)
            }
            guard let liveService, let source = liveService as? any ExchangeIDTokenSource,
                  await liveService.authenticatedSubject() == target.subject else { throw .signedOut }
            let token = try await source.exchangeIDToken()
            guard await liveService.authenticatedSubject() == target.subject else { throw .signedOut }
            return token
        })
        updateSignOutFinishing()
    }

    func retrySignOut() {
        guard signOutReplayTask == nil, !signingOut, !retiringRealm, realmOnlySignOutID == nil,
              phase != .signingIn else { return }
        let fence = SessionFence()
        signOutReplayFence = fence
        let parent = signInFence
        let registration = parent.registerCancellation { fence.invalidate() }
        signOutReplayTask = Task {
            defer {
                signOutReplayTask = nil
                parent.unregisterCancellation(registration)
                updateSignOutFinishing()
            }
            if let marker = loadGlobalRetirementMarker(), let service {
                _ = await recoverGlobalRetirement(marker: marker, service: service)
                return
            }
            if let issuer = defaults.string(forKey: AppSessionModel.explicitRetirementKey),
               let concrete = service as? KoderaSignInService {
                _ = await recoverRetirement(issuer: issuer, service: concrete)
                return
            }
            if !pendingFailedIssuerOidcCleanups.isEmpty
                || !pendingFailedIssuerVaultCleanups.isEmpty
                || !pendingFailedIssuerNotificationCleanups.isEmpty
                || !pendingFailedRecordKeyNotificationCleanups.isEmpty {
                await retryPendingFailedIssuerCleanups()
            }
            if vaultUnwiped {
                do {
                    try retryVaultWipe()
                    vaultUnwiped = false
                    defaults.removeObject(forKey: AppSessionModel.vaultUnwipedDefaultsKey)
                } catch { return }
            } else if defaults.bool(forKey: AppSessionModel.trustStoreUnwipedDefaultsKey) {
                do {
                    try confidentialTrustStoreWipe()
                    defaults.removeObject(forKey: AppSessionModel.trustStoreUnwipedDefaultsKey)
                } catch {
                    // Retain the retry marker without blocking independent Matrix retirement replay.
                }
            }
            do { try sessionVault.finishPendingWorkspaceRetirements() } catch { return }
            let detachedIssuer = detachedGrant?.issuer
            if let detachedGrant {
                let retiredRequester = makeRetirementRequester(detachedGrant, basedOn: retirementRequesterBasis)
                await replayRetirement(issuer: detachedGrant.issuer, requester: retiredRequester, fence: fence,
                                       detached: detachedGrant, liveService: nil)
                retiredRequester?.invalidate()
                await finishDetachedGrant()
            }
            await replayRetirement(issuer: nil, requester: core?.requester, fence: fence, detached: nil,
                                   liveService: service, excludingIssuer: detachedIssuer)
            _ = await pushCoordinator.replayPendingCleanupsNow(
                requester: core?.requester,
                activeIssuer: canonicalIssuerKey(core?.session.issuer),
                hasGrantForIssuer: Self.makeHasGrantCheck(service: service)
            )
            if let start = workspaceMatrixStart { _ = await start.task.value }
            if !fence.isInvalidated, let organisationId = channels.loadedOrganisation?.id {
                startWorkspaceMessages(organisationId: organisationId)
            }
        }
    }

    private func workspaceIsSignedOut(_ organisationId: String, issuer: String? = nil, subject: String? = nil) -> Bool {
        guard let issuer = issuer ?? vaultIssuer, let subject = subject ?? vaultSubject else { return false }
        return (try? sessionVault.workspaceIsRetired(issuer: issuer, subject: subject, organisationId: organisationId)) != false
    }

    func signOutWorkspace() {
        guard !signingOut, !requestingAccountDeletion, let organisation = channels.loadedOrganisation,
              let profile = channels.loadedMemberProfile else { return }
        guard let issuer = vaultIssuer, let subject = vaultSubject else {
            workspaceSignOutNotice = "session.workspace_sign_out_retry"
            return
        }
        let activeRealm = core?.session.realm
        let others: [MemberOrganisation]
        do {
            others = try profile.organisations.filter {
                guard $0.id != organisation.id else { return false }
                // Restrict shared-realm siblings strictly to memberships matching the active session's realm.
                if let activeRealm, $0.realm != activeRealm { return false }
                guard !isWorkspaceTombstoned($0.id, issuer: issuer) else { return false }
                return try !sessionVault.workspaceIsRetired(issuer: issuer, subject: subject, organisationId: $0.id)
            }
        } catch {
            workspaceSignOutNotice = "session.workspace_sign_out_retry"
            updateSignOutFinishing()
            return
        }
        if others.isEmpty {
            // In multi-issuer mode, ALWAYS execute issuer-scoped retirement (`signOutIssuer`) even when
            // `siblingCandidates` is empty so unrelated issuers' Keychain grants & vaults are NEVER wiped!
            if let service, service.supportsMultiIssuer {
                guard let canonical = canonicalIssuerKey(issuer) else {
                    // Never fall back to global `signOut()` if issuer canonicalization fails.
                    workspaceSignOutNotice = "session.workspace_sign_out_retry"
                    return
                }
                let siblingCandidates = knownSpaces.filter { candidate in
                    guard let candidateIssuer = candidate.canonicalIssuer(loopback: AppConfiguration.loopback) else { return false }
                    return candidateIssuer != canonical
                        && !candidate.needsReauth
                        && !pendingFailedIssuerOidcCleanups.contains(candidateIssuer)
                        && !pendingFailedIssuerVaultCleanups.contains(candidateIssuer)
                        && !isWorkspaceTombstoned(candidate.organisationId, issuer: candidateIssuer)
                }
                signOutDedicatedIssuerWorkspace(
                    issuer: canonical,
                    organisation: organisation,
                    siblingCandidates: siblingCandidates,
                    service: service
                )
                return
            }
            signOut()
            return
        }
        guard let requester = core?.requester, let parts = vaultBindingParts() else {
            workspaceSignOutNotice = "session.workspace_sign_out_retry"
            return
        }
        let known: [SessionVaultBinding]
        do {
            known = try sessionVault.knownWorkspaces(issuer: issuer).filter {
                $0.deviceId == parts.deviceId && $0.account.userId == "@\(subject):\($0.account.serverName)"
            }
        } catch {
            workspaceSignOutNotice = "session.workspace_sign_out_retry"
            updateSignOutFinishing()
            return
        }
        let selected = known.filter { $0.organisationId == organisation.id }
        guard let binding = vaultBinding() ?? (selected.count == 1 ? selected.first : nil) else {
            workspaceSignOutNotice = "session.workspace_sign_out_retry"
            return
        }
        let fence = activeSessionFence
        Task {
            let tenants = CoreTenantClient(requester: requester)
            for other in others {
                let result = await tenants.resolveTenant(organisationId: other.id)
                guard !fence.isInvalidated else { return }
                let servers: Set<String>
                switch result {
                case let .tenant(tenant):
                    servers = [tenant.serverName(matrixDomain: parts.matrixDomain)]
                case .unavailable:
                    servers = Set(known.filter { $0.organisationId == other.id }.map(\.account.serverName))
                case .none:
                    if matrixSessionExchange.isEnabled { continue }
                    servers = Set([parts.binding(slug: other.slug)?.account.serverName].compactMap { $0 })
                }
                if servers.contains(binding.account.serverName) {
                    workspaceSignOutNotice = "session.workspace_sign_out_shared"
                    return
                }
                if servers.isEmpty {
                    workspaceSignOutNotice = "session.workspace_sign_out_retry"
                    return
                }
            }
            guard !fence.isInvalidated, !requestingAccountDeletion,
                  channels.loadedOrganisation?.id == organisation.id else { return }
            let retired = rotateSessionFence()
            maintenanceByWorkspace.removeValue(forKey: organisation.id)?.invalidate()
            let outgoingIssuer = canonicalIssuerKey(binding.issuer)
            let outgoingOrigin = activeMatrixSession?.homeserverOrigin
                ?? (pushCoordinator.activeMatrixPusher?.organisationId.lowercased() == organisation.id.lowercased()
                    ? pushCoordinator.activeMatrixPusher?.homeserverOrigin : nil)
            let outgoingSubject = vaultSubject
            activeMatrixSession = nil
            let workspacePushOk = await pushCoordinator.retireMatrixOwnershipForWorkspace(
                issuer: outgoingIssuer,
                organisationId: organisation.id,
                homeserverOrigin: outgoingOrigin,
                subject: outgoingSubject
            )
            if !workspacePushOk {
                if let outgoingIssuer, let outgoingSubject, let outgoingOrigin {
                    let recordKey = NotificationSessionRecord.makeRecordKey(
                        canonicalIssuer: outgoingIssuer,
                        subject: outgoingSubject,
                        homeserverOrigin: outgoingOrigin
                    )
                    pendingFailedRecordKeyNotificationCleanups.insert(recordKey)
                } else if let outgoingIssuer {
                    pendingFailedIssuerNotificationCleanups.insert(outgoingIssuer)
                }
                savePendingFailedIssuerCleanups()
            }
            disconnectVoiceCallForAccountBoundary()
            closeChannel()
            do {
                try sessionVault.retireSessions(issuer: binding.issuer, workspace: binding, legacy: binding) {
                    retired.invalidate()
                }
                do {
                    try confidentialTrustStoreWipe()
                    defaults.removeObject(forKey: Self.trustStoreUnwipedDefaultsKey)
                } catch {
                    defaults.set(true, forKey: Self.trustStoreUnwipedDefaultsKey)
                    throw error
                }
            } catch {
                updateSignOutFinishing()
                workspaceSignOutNotice = "session.workspace_sign_out_retry"
                if workspaceIsSignedOut(organisation.id) { channels.selectOrganisation(id: others.first?.id) }
                return
            }
            workspaceSignOutNotice = workspacePushOk ? nil : "session.sign_out_finishing"
            if let spaceKey = makeSpaceKey(issuer: binding.issuer, organisationId: organisation.id) {
                signedOutSpaceKeys.insert(spaceKey)
                knownSpaces.removeAll { $0.spaceKey(loopback: AppConfiguration.loopback) == spaceKey }
                persistCurrentKnownSpaceDirectory()
            }
            channels.selectOrganisation(id: others.first?.id)
            updateSignOutFinishing()
            retrySignOut()
        }
    }

    private func signOutDedicatedIssuerWorkspace(
        issuer canonicalIssuer: String,
        organisation: MemberOrganisation,
        siblingCandidates: [KnownSpace],
        service: any SignInService
    ) {
        signingOut = true
        workspaceSignOutNotice = nil
        pendingLeaveCallSwitch = nil
        queuedSpaceSwitch = nil
        activeSpaceSwitchTask?.cancel()
        activeSpaceSwitchTask = nil
        let transitionId = switchCommitGate.beginTransition()
        let expectedGlobalGen = service.currentGlobalRetirementGeneration()
        let expectedBarrier = knownSpaceDirectoryQueue?.currentBarrierGeneration()
        pendingSpaceTransitions += 1

        // Synchronously invalidate all fences, clear issuer-bound state, clear owner (`core`,
        // `vaultIssuer`, `vaultSubject`), and retire `channels` via `beginSignOut()` BEFORE any await!
        let retiringOwner = service.currentOwnerGenerationSnapshot()
        let retiringRequester = configuration.coreApiOrigin.flatMap {
            try? requesterFactory($0, AppConfiguration.loopback, service)
        }
        if let retiringOwner, let retiringRequester {
            retiringRequester.bindTokens(OwnerBoundAccessTokenProvider(service: service, owner: retiringOwner, issuer: canonicalIssuer))
        }
        pendingPushTap = nil
        retiringIssuers.insert(canonicalIssuer)
        let dedicatedInitialClaim = pushCoordinator.claimSharedNotificationSessionsForSignOut(issuer: canonicalIssuer)
        clearIssuerBoundStateBeforeOwnerPublish(rotatingSignInFence: true, preservingPendingDeepLink: false)
        disconnectVoiceCallForAccountBoundary()
        let retiringFence = activeSessionFence
        vaultIssuer = nil
        vaultSubject = nil
        core = nil

        var vaultOk = true
        do {
            try sessionVault.retireSessions(issuer: canonicalIssuer) {
                retiringFence.invalidate()
            }
            pendingFailedIssuerVaultCleanups.remove(canonicalIssuer)
        } catch {
            vaultOk = false
            pendingFailedIssuerVaultCleanups.insert(canonicalIssuer)
        }

        // Remove ONLY the retired issuer's spaces from the local directory; preserve all siblings.
        knownSpaces.removeAll { $0.canonicalIssuer(loopback: AppConfiguration.loopback) == canonicalIssuer }
        activeSpaceKey = nil
        knownSpaceDirectoryCache = knownSpaceDirectoryCache.updating(
            activeIssuer: .some(nil),
            activeOrganisationId: .some(nil),
            spaces: knownSpaces,
            knownIssuers: knownSpaceDirectoryCache.knownIssuers.subtracting([canonicalIssuer])
        )
        persistCurrentKnownSpaceDirectory(expectedBarrier: expectedBarrier, allowDuringScopedSignOut: true)

        let signOutContext = channels.beginSignOut()

        Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                self.retiringIssuers.remove(canonicalIssuer)
                self.signingOut = false
                self.pendingSpaceTransitions -= 1
                self.savePendingFailedIssuerCleanups()
                self.updateSignOutFinishing()
            }

            let pushOk = await pushCoordinator.retirePushForBoundary(
                issuer: canonicalIssuer,
                requester: retiringRequester,
                isGlobalBoundary: false,
                initialClaimedSessions: dedicatedInitialClaim.claimed,
                hasGrantForIssuer: Self.makeHasGrantCheck(service: service)
            )
            let notifOk = dedicatedInitialClaim.ok && pushOk
            if notifOk {
                self.pendingFailedIssuerNotificationCleanups.remove(canonicalIssuer)
            } else {
                self.pendingFailedIssuerNotificationCleanups.insert(canonicalIssuer)
            }
            retiringRequester?.invalidate()
            let oidcOk = await service.signOutIssuer(canonicalIssuer)
            if oidcOk {
                self.pendingFailedIssuerOidcCleanups.remove(canonicalIssuer)
            } else {
                self.pendingFailedIssuerOidcCleanups.insert(canonicalIssuer)
            }
            self.savePendingFailedIssuerCleanups()

            guard !self.requestingAccountDeletion,
                  !self.switchCommitGate.isGlobalRetirementActive,
                  service.currentGlobalRetirementGeneration() == expectedGlobalGen else {
                if let signOutContext { self.channels.completeSignOut(signOutContext, notWiped: false) }
                return
            }

            // Iterate all distinct sibling issuer candidates and activate the first healthy sibling.
            var seenIssuers = Set<String>()
            var hadTransientSiblingFailure = false
            let commitGate = self.switchCommitGate
            for candidate in siblingCandidates {
                guard let candidateIssuer = candidate.canonicalIssuer(loopback: AppConfiguration.loopback),
                      seenIssuers.insert(candidateIssuer).inserted else { continue }
                let outcome = await service.switchIssuer(to: candidateIssuer) {
                    commitGate.shouldCommit(transitionId: transitionId)
                }
                guard !self.requestingAccountDeletion,
                      !self.switchCommitGate.isGlobalRetirementActive,
                      service.currentGlobalRetirementGeneration() == expectedGlobalGen else {
                    if let signOutContext { self.channels.completeSignOut(signOutContext, notWiped: false) }
                    return
                }
                switch outcome {
                case let .switched(siblingSession, resolvedSubject):
                    self.clearIssuerBoundStateBeforeOwnerPublish(rotatingSignInFence: true, preservingPendingDeepLink: false)
                    self.activeSpaceKey = KnownSpace.makeSpaceKey(
                        canonicalIssuer: candidateIssuer,
                        organisationId: candidate.organisationId
                    )
                    self.knownSpaceDirectoryCache = self.knownSpaceDirectoryCache.updating(
                        activeIssuer: .some(candidateIssuer),
                        activeOrganisationId: .some(candidate.organisationId)
                    )
                    self.persistCurrentKnownSpaceDirectory(expectedBarrier: expectedBarrier, allowDuringScopedSignOut: true)
                    self.pendingOrganisationSelection = (candidate.organisationId, candidate.slug)
                    self.enter(siblingSession, subject: resolvedSubject)
                    if !oidcOk || !vaultOk || !notifOk {
                        self.workspaceSignOutNotice = "session.sign_out_finishing"
                    }
                    return
                case .transientStorageFailure:
                    hadTransientSiblingFailure = true
                case .reauthRequired, .superseded:
                    break
                }
            }

            // No sibling could be activated: complete `channels` sign-out cleanly without calling
            // `FirstLaunch.requireWipe` (so sibling issuers remain intact), and surface a retryable
            // notice when a sibling switch failed transiently.
            if let signOutContext {
                self.channels.completeSignOut(signOutContext, notWiped: false)
            }
            self.phase = .signedOut
            if hadTransientSiblingFailure {
                self.noticeKey = "signin.storage"
                self.workspaceSignOutNotice = "signin.storage"
            } else if !oidcOk || !vaultOk || !notifOk {
                self.noticeKey = "session.not_wiped"
            } else {
                self.noticeKey = nil
            }
        }
    }

    func registerPushWakeup(
        deviceId: String,
        endpoint: String,
        p256dh: String,
        auth: String
    ) async throws(PushWakeupFailure) {
        guard case .signedIn = phase, let clients = core else {
            throw .signedOut
        }
        try await clients.pushWakeup.registerDeviceWakeup(
            deviceId: deviceId,
            endpoint: endpoint,
            p256dh: p256dh,
            auth: auth
        )
        registeredPushDeviceId = deviceId
        defaults.set(deviceId, forKey: Self.pushDeviceIdDefaultsKey)
    }

    func handleIncomingPushWakeup(rawPayload: Data) async throws(PushWakeupFailure) -> InboxNotificationPage {
        guard case .signedIn = phase, let clients = core else {
            throw .signedOut
        }
        let expectedOrg = channels.loadedOrganisation?.id ?? activeVaultOrganisationId
        let conversation = activeConversation
        return try await clients.pushWakeup.handleIncomingWakeup(
            rawPayload: rawPayload,
            expectedOrganisationId: expectedOrg
        ) { @Sendable in
            if let conversation {
                await conversation.refreshSync()
            }
        }
    }

    func isChannelConfidentialOrQuarantined(organisationId: String, channelId: String) -> Bool {
        confidentialBoundaryTracker.isProtected(organisationId: organisationId, channelId: channelId)
            || confidentialBoundaryTracker.quarantineReason(organisationId: organisationId, channelId: channelId) != nil
    }

    func confidentialOrQuarantinedChannelIds(in snapshot: WorkspaceSnapshot) -> Set<String> {
        let allChannels = snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels)
        var ids = Set<String>()
        for channel in allChannels where channel.isConfidential == true
            || isChannelConfidentialOrQuarantined(organisationId: snapshot.organisationId, channelId: channel.id) {
            ids.insert(channel.id)
        }
        return ids
    }

    private func cutOffVoiceCallForConfidentialChannel(
        organisationId: String,
        channelId: String,
        roomId: String? = nil
    ) {
        let matchesChannel = voiceCallSession.target?.organisationId == organisationId
            && voiceCallSession.target?.channelId == channelId
        let matchesRoom = roomId != nil
            && voiceCallSession.target?.roomId != nil
            && voiceCallSession.target?.roomId == roomId
        if matchesChannel || matchesRoom {
            voiceCallTask?.cancel()
            voiceCallTask = nil
        }
        Task { @MainActor [weak self] in
            await self?.voiceCallSession.handleChannelSecurityChanged(
                organisationId: organisationId,
                channelId: channelId,
                roomId: roomId,
                isConfidential: true
            )
        }
    }

    private func observeWorkspaceConfidentialBoundaries(_ snapshot: WorkspaceSnapshot) {
        let allChannels = snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels)
        for channel in allChannels {
            let boundary = confidentialBoundaryTracker.observeChannel(
                organisationId: snapshot.organisationId,
                channelId: channel.id,
                isConfidential: channel.isConfidential
            )
            if !boundary.permitsPlaintext {
                cutOffVoiceCallForConfidentialChannel(
                    organisationId: snapshot.organisationId,
                    channelId: channel.id
                )
            }
        }
    }

    /// Records an observed room encryption algorithm (e.g. `m.megolm.v1.aes-sha2` from Matrix sync
    /// or discovery metadata) into the sticky per-session boundary tracker.
    func observeConfidentialAlgorithm(
        _ algorithm: String,
        organisationId: String,
        channelId: String,
        isConfidential: Bool? = true
    ) {
        let boundary = confidentialBoundaryTracker.observeChannel(
            organisationId: organisationId,
            channelId: channelId,
            isConfidential: isConfidential,
            algorithm: algorithm,
            encrypted: true
        )
        cutOffVoiceCallForConfidentialChannel(organisationId: organisationId, channelId: channelId)
        let unsupported = confidentialBoundaryTracker.unsupportedReason(
            organisationId: organisationId,
            channelId: channelId
        ) ?? ConfidentialBoundaryTracker.unsupportedReason(forAlgorithm: algorithm)
        if let active = activeConversation,
           active.scope.organisationId == organisationId,
           active.scope.channelId == channelId {
            let scope = active.scope
            revokeAndClearPlaintextConversation()
            activateConfidentialConversation(scope: scope, boundary: boundary, unsupportedReason: unsupported)
        }
    }

    /// Clean D-G5 production refusal for Pages/Docs on confidential or quarantined channels.
    /// Returns `false` and presents `ConfidentialUnsupportedSheet(.confidentialPages)` when refused.
    @discardableResult
    func requestPages(for channel: WorkspaceChannel, organisationId: String) -> Bool {
        if channel.isConfidential == true
            || isChannelConfidentialOrQuarantined(organisationId: organisationId, channelId: channel.id) {
            confidentialUnsupportedPrompt = ConfidentialUnsupportedPrompt(
                reason: .confidentialPages,
                channelName: channel.name
            )
            if let confidential = activeConfidentialConversation,
               confidential.scope.organisationId == organisationId,
               confidential.scope.channelId == channel.id {
                confidential.requestPages()
            }
            return false
        }
        return true
    }

    /// Clean D-G5 production refusal for voice/video calls on confidential, quarantined, or unclassified channels.
    /// Requires explicit `isConfidential == false` (fail-closed on `.unknown`/`nil`).
    /// Returns `false` and presents `ConfidentialUnsupportedSheet(.confidentialCalls)` when refused.
    @discardableResult
    func requestCall(for channel: WorkspaceChannel, organisationId: String) -> Bool {
        let boundary = confidentialBoundaryTracker.observeChannel(
            organisationId: organisationId,
            channelId: channel.id,
            isConfidential: channel.isConfidential
        )
        let isExplicitlyOrdinary = channel.isConfidential == false && boundary.permitsPlaintext
            && !isChannelConfidentialOrQuarantined(organisationId: organisationId, channelId: channel.id)
        if !isExplicitlyOrdinary {
            confidentialUnsupportedPrompt = ConfidentialUnsupportedPrompt(
                reason: .confidentialCalls,
                channelName: channel.name
            )
            if let confidential = activeConfidentialConversation,
               confidential.scope.organisationId == organisationId,
               confidential.scope.channelId == channel.id {
                confidential.requestVoiceOrVideoCall()
            }
            return false
        }
        return true
    }

    /// Joins an ordinary voice channel (or opens the active voice sheet if already joined).
    /// Fails closed on confidential or unclassified channels (`D-G5`/`R2`). Survives channel & tab switches.
    func enterVoiceChannel(_ channel: WorkspaceChannel, organisationId: String) {
        guard !voiceCallTeardownUnresolved,
              !voiceCallSession.hasUnresolvedTeardownFailure,
              !isVoiceTeardownInFlight,
              pendingSpaceTransitions == 0 else { return }
        guard channel.kind == .audio, channel.lifecycle == .active else { return }
        guard case .signedIn = phase, !workspaceIsSignedOut(organisationId) else { return }
        // Resolve the authoritative channel from the current loaded workspace when present so a
        // stale row cannot bypass updated confidentiality metadata.
        let authoritativeChannel: WorkspaceChannel
        if case let .loaded(snapshot) = workspace,
           snapshot.organisationId == organisationId,
           let matched = (snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels))
            .first(where: { $0.id == channel.id }) {
            authoritativeChannel = matched
        } else {
            authoritativeChannel = channel
        }
        guard requestCall(for: authoritativeChannel, organisationId: organisationId) else { return }

        if voiceCallSession.isActive,
           voiceCallSession.target?.organisationId == organisationId,
           voiceCallSession.target?.channelId == channel.id {
            isPresentingVoiceCallSheet = true
            return
        }

        let target = VoiceCallTarget(
            organisationId: organisationId,
            channelId: channel.id,
            channelName: channel.name,
            roomId: nil,
            isConfidential: false
        )
        isPresentingVoiceCallSheet = true
        voiceCallTask?.cancel()
        voiceCallTask = Task { @MainActor [weak self] in
            guard !Task.isCancelled, let self else { return }
            await self.voiceCallSession.join(target)
            guard !Task.isCancelled else { return }
            if self.voiceCallSession.errorBanner == .confidentialVoiceUnavailable {
                self.isPresentingVoiceCallSheet = false
                self.confidentialUnsupportedPrompt = ConfidentialUnsupportedPrompt(
                    reason: .confidentialCalls,
                    channelName: channel.name
                )
            }
        }
    }

    func openActiveVoiceSheet() {
        guard voiceCallSession.isActive || voiceCallSession.target != nil else { return }
        isPresentingVoiceCallSheet = true
    }

    static func requestSystemCameraAccess() async -> Bool {
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            return true
        case .notDetermined:
            return await AVCaptureDevice.requestAccess(for: .video)
        case .denied, .restricted:
            return false
        @unknown default:
            return false
        }
    }

    func disconnectVoiceCallForAccountBoundary() {
        voiceCallTask?.cancel()
        voiceCallTask = nil
        isPresentingVoiceCallSheet = false
        guard voiceCallSession.isActive || voiceCallSession.target != nil else { return }
        Task { @MainActor [weak self] in
            await self?.voiceCallSession.disconnectForAccountBoundary()
        }
    }

    private func requestProductionVoiceGrant(for target: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant {
        guard !target.isConfidential,
              !isChannelConfidentialOrQuarantined(organisationId: target.organisationId, channelId: target.channelId) else {
            throw .confidentialVoiceUnavailable
        }
        // Fail-closed: require explicit ordinary (`isConfidential == false`) classification in the
        // loaded workspace snapshot before issuing any media token request.
        guard case let .loaded(snapshot) = workspace,
              snapshot.organisationId == target.organisationId,
              let currentChannel = (snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels))
                .first(where: { $0.id == target.channelId }),
              currentChannel.isConfidential == false,
              confidentialBoundaryTracker.observeChannel(
                  organisationId: target.organisationId,
                  channelId: target.channelId,
                  isConfidential: currentChannel.isConfidential
              ).permitsPlaintext else {
            throw .confidentialVoiceUnavailable
        }
        guard case .signedIn = phase, !signingOut, !requestingAccountDeletion,
              !workspaceIsSignedOut(target.organisationId) else {
            throw .unauthenticated
        }

        let transport: MatrixChannelConversationTransport?
        if let existing = workspaceMatrixTransport, channels.loadedOrganisation?.id == target.organisationId {
            transport = existing
        } else {
            let fence = activeSessionFence
            let homeserver: HomeserverSource
            if matrixSessionExchange.isEnabled {
                let organisationId = target.organisationId
                homeserver = .tenant({ [weak self] () async throws(MatrixClientFailure) -> String in
                    guard let self else { throw .signedOut }
                    return try await self.workspaceTenantSlug(organisationId: organisationId, fence: fence)
                })
            } else {
                homeserver = .organisation
            }
            transport = makeMatrixTransport(
                organisationId: target.organisationId,
                fence: fence,
                accountFence: signInFence,
                homeserver: homeserver
            )
        }

        guard let transport else {
            throw .unavailable
        }
        return try await transport.requestVoiceRoomGrant(
            organisationId: target.organisationId,
            channelId: target.channelId,
            knownRoomId: target.roomId,
            allowsInteractiveFallback: true
        )
    }

    private func revokeAndClearPlaintextConversation() {
        nativeCalls?.coordinator.revoke()
        nativeCalls?.stop()
        nativeCalls = nil
        resetReportSenderResolution()
        activeConversation?.clear()
        activeConversation = nil
        activeMatrixTransport = nil
        releaseConversationParent()
    }

    private func activateConfidentialConversation(
        scope: ChannelConversationScope,
        boundary: ConfidentialBoundaryState,
        unsupportedReason: ConfidentialUnsupportedReason?
    ) {
        activeConfidentialConversation?.wipeAndClose()
        activeConfidentialConversation = nil
        releaseConversationParent()

        let conversationFence = SessionFence()
        let controller = (confidentialFeatureGate.isEnabled && unsupportedReason == nil)
            ? confidentialConversationControllerFactory?(scope, conversationFence)
            : nil
        let sealer = confidentialAttachmentSealerFactory?(scope) ?? FailClosedConfidentialAttachmentSealer()
        let confidentialModel = ConfidentialConversationModel(
            scope: scope,
            fence: conversationFence,
            featureGate: confidentialFeatureGate,
            initialBoundary: boundary,
            unsupportedReason: unsupportedReason,
            controller: controller,
            attachmentSealer: sealer,
            initialForeground: isSceneVisible
        )
        let parentFenceToken = activeSessionFence.registerCancellation { [weak confidentialModel] in
            conversationFence.invalidate()
            Task { @MainActor in
                confidentialModel?.wipeAndClose()
            }
        }
        conversationParentRegistration = (activeSessionFence, parentFenceToken)
        activeConfidentialConversation = confidentialModel
        if let dmRoomId = scope.directRoomId {
            router.directMessageOpened(DirectMessageRef(organisationId: scope.organisationId, roomId: dmRoomId))
        } else {
            router.conversationOpened(ChannelRef(organisationId: scope.organisationId, channelId: scope.channelId))
        }
    }

    private func consumeMatrixEncryptionEvidence(
        scope: ChannelConversationScope,
        roomId: String,
        batch: MatrixSyncBatch
    ) {
        let timelineEvents = batch.roomDeltas[roomId]?.events ?? batch.roomEvents[roomId] ?? []
        let hasEncryptedTimelineEvent = timelineEvents.contains { event in
            event.type == "m.room.encrypted" || event.type == "m.room.encryption"
                || event.type == "io.kodera.room.confidential" || event.type == "io.kodera.room.security"
        }
        let algorithm = batch.roomEncryptionAlgorithms[roomId]
        let observedEncrypted = batch.encryptedRooms.contains(roomId) || algorithm != nil || hasEncryptedTimelineEvent
        guard observedEncrypted else { return }

        let boundaryKey = scope.directRoomId ?? scope.channelId
        if !scope.isDirectMessage {
            recordObservedChannelRoom(
                roomId: roomId,
                channelId: scope.channelId,
                organisationId: scope.organisationId,
                isConfidential: true
            )
        } else {
            pushCoordinator.syncNotificationSessionHints(owner: currentPushOwnerContext())
        }
        let boundary = confidentialBoundaryTracker.observeChannel(
            organisationId: scope.organisationId,
            channelId: boundaryKey,
            isConfidential: scope.isDirectMessage ? true : scope.isConfidential,
            algorithm: algorithm,
            encrypted: true
        )
        cutOffVoiceCallForConfidentialChannel(
            organisationId: scope.organisationId,
            channelId: scope.channelId,
            roomId: roomId
        )
        let unsupported = confidentialBoundaryTracker.unsupportedReason(
            organisationId: scope.organisationId,
            channelId: boundaryKey
        ) ?? ConfidentialBoundaryTracker.unsupportedReason(forAlgorithm: algorithm)
        if activeConversation?.scope == scope {
            workspaceSearchCache.evictRoom(organisationId: scope.organisationId, roomKey: boundaryKey)
            revokeAndClearPlaintextConversation()
            activateConfidentialConversation(scope: scope, boundary: boundary, unsupportedReason: unsupported)
        }
    }

    func openChannel(_ channel: WorkspaceChannel, organisationId: String, highlightEventId: String? = nil) {
        guard case .signedIn = phase, !workspaceIsSignedOut(organisationId),
              case .loaded = member,
              case let .loaded(snapshot) = workspace,
              snapshot.organisationId == organisationId,
              snapshot.setup.state == .ready,
              // A retained row can supply an ID, never the channel's current authority or metadata.
              let currentChannel = (snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels))
                .first(where: { $0.id == channel.id }),
              let scope = ChannelConversationScope(organisationId: organisationId, channel: currentChannel) else {
            return
        }
        let boundary = confidentialBoundaryTracker.observeChannel(
            organisationId: organisationId,
            channelId: currentChannel.id,
            isConfidential: currentChannel.isConfidential
        )
        let stickyUnsupported = confidentialBoundaryTracker.unsupportedReason(
            organisationId: organisationId,
            channelId: currentChannel.id
        )
        cancelPendingDirectOpen()
        revokeAndClearPlaintextConversation()
        activeConfidentialConversation?.wipeAndClose()
        activeConfidentialConversation = nil
        activeConversationHighlightEventId = highlightEventId
        pushCoordinator.requestAuthorizationAfterFirstChannelIfNeeded { [weak self] in
            self?.currentPushOwnerContext()
        }

        if !boundary.permitsPlaintext || stickyUnsupported != nil {
            workspaceSearchCache.evictRoom(organisationId: organisationId, roomKey: currentChannel.id)
            activateConfidentialConversation(
                scope: scope,
                boundary: boundary,
                unsupportedReason: stickyUnsupported
            )
            return
        }

        let conversationFence = SessionFence()
        let parentFenceToken = activeSessionFence.registerCancellation {
            conversationFence.invalidate()
        }
        conversationParentRegistration = (activeSessionFence, parentFenceToken)
        let transport: (any ChannelConversationTransport)?
        // The exchange's own notices and "Open messages", only while it is on: switched off, today's copy.
        var exchangeNoticeKey: ((MatrixClientFailure) -> String?)?
        if matrixSessionExchange.isEnabled {
            exchangeNoticeKey = { failure in Self.messagesNoticeKey(for: failure) }
        }
        if let customFactory = conversationTransportFactory {
            transport = customFactory(scope, core?.requester)
        } else {
            transport = makeProductionConversationTransport(scope: scope, fence: conversationFence,
                                                            accountFence: signInFence)
        }
        activeConversation = ChannelConversationModel(
            scope: scope,
            transport: transport,
            fence: conversationFence,
            initialForeground: isSceneVisible,
            failedSends: failedSends,
            blockedSenders: blockedMembersController.blockedSenders,
            onAuthenticatedSync: { [weak self] roomId, batch in
                guard !conversationFence.isInvalidated else { return }
                self?.recordObservedChannelRoom(
                    roomId: roomId,
                    channelId: scope.channelId,
                    organisationId: scope.organisationId,
                    isConfidential: scope.isConfidential == true
                )
                self?.nativeCalls?.coordinator.consumeAuthenticatedSync(batch, roomId: roomId)
                self?.consumeMatrixEncryptionEvidence(scope: scope, roomId: roomId, batch: batch)
            },
            onTransportFailure: { [weak self] failure in
                guard !conversationFence.isInvalidated else { return }
                if failure == .accessEnded {
                    self?.workspaceSearchCache.evictRoom(organisationId: scope.organisationId, roomKey: scope.channelId)
                    self?.resetReportSenderResolution()
                    self?.activeConfidentialConversation?.handleAccessEnded()
                }
                self?.nativeCalls?.coordinator.consumeTransportFailure(failure)
            },
            onSecurityBoundaryChanged: { [weak self] in
                guard !conversationFence.isInvalidated else { return }
                self?.nativeCalls?.coordinator.revoke()
                self?.cutOffVoiceCallForConfidentialChannel(
                    organisationId: scope.organisationId,
                    channelId: scope.channelId
                )
                if let current = self?.activeConversation,
                   current.scope == scope,
                   current.isConfidential == true {
                    let nextBoundary = self?.confidentialBoundaryTracker.observeChannel(
                        organisationId: scope.organisationId,
                        channelId: scope.channelId,
                        isConfidential: true
                    ) ?? .confidentialUnavailable
                    let reason = self?.confidentialBoundaryTracker.unsupportedReason(
                        organisationId: scope.organisationId,
                        channelId: scope.channelId
                    )
                    self?.revokeAndClearPlaintextConversation()
                    self?.activateConfidentialConversation(
                        scope: scope,
                        boundary: nextBoundary,
                        unsupportedReason: reason
                    )
                }
            },
            onMessagesChanged: { [weak self] in
                guard let self, !conversationFence.isInvalidated else { return }
                self.resolveActiveConversationReportSenders()
                if let current = self.activeConversation, current.scope == scope {
                    self.workspaceSearchCache.recordOrdinaryMessages(
                        organisationId: scope.organisationId,
                        roomKey: scope.channelId,
                        roomTitle: scope.channelName,
                        isDirect: false,
                        isConfidential: current.isConfidential,
                        boundary: self.confidentialBoundaryTracker,
                        messages: current.messages
                    )
                }
            },
            exchangeNoticeKey: exchangeNoticeKey
        )
        router.conversationOpened(ChannelRef(organisationId: organisationId, channelId: currentChannel.id))
    }

    static func workspaceAuthorityConfirmedLost(_ state: OrganisationChannelsLoader.State) -> Bool {
        state.member == .unavailable(.noOrganisationYet)
            || state.workspace == .unavailable(.forbidden)
            || state.workspace == .unavailable(.notFound)
            || state.workspace == .targetUnavailable
    }

    /// Rotates `workspaceOperationFence` (fencing all workspace-level Matrix requests & transport installs)
    /// and links the new fence as a child of `activeSessionFence`.
    @discardableResult
    private func rotateWorkspaceOperationFence() -> SessionFence {
        if let reg = workspaceOperationParentRegistration {
            reg.fence.unregisterCancellation(reg.token)
            workspaceOperationParentRegistration = nil
        }
        let retiring = workspaceOperationFence
        let next = SessionFence()
        let token = activeSessionFence.registerCancellation {
            next.invalidate()
        }
        workspaceOperationFence = next
        workspaceOperationParentRegistration = (activeSessionFence, token)
        retiring.invalidate()
        return retiring
    }

    /// Centralizes confirmed workspace authority loss retirement (transition-only):
    /// rotates `workspaceOperationFence` to cancel outstanding workspace Matrix work, clears
    /// Core-channel room bindings, DMs, search cache, workspace-scoped invitations, and capabilities,
    /// while ALWAYS preserving account-level `pendingIncomingInvite` and never firing twice across
    /// repeated reloads in the same lost state.
    private func retireWorkspaceParityOnConfirmedAuthorityLoss() {
        guard !lastConfirmedAuthorityLostState else { return }
        lastConfirmedAuthorityLostState = true
        rotateWorkspaceOperationFence()
        coreChannelRoomRegistry.clear()
        workspaceMatrixStart?.task.cancel()
        workspaceMatrixStart = nil
        workspaceMatrixTransport = nil
        resolvedTenantSlug = nil
        workspaceMessages = .idle
        // Incoming invitations belong to the signed-in account, not the lost workspace.
        resetParityControllers(clearPendingIncoming: false)
        resetBlockedMembers()
        searchInvalidationRevision &+= 1
    }

    static func conversationAuthorityLost(scope: ChannelConversationScope, state: OrganisationChannelsLoader.State) -> Bool {
        if state.member == .unavailable(.noOrganisationYet) { return true }
        if case let .loaded(snapshot) = state.workspace {
            if snapshot.organisationId != scope.organisationId { return true }
            // Direct messages are Matrix rooms, not Core channel UUIDs: workspace refresh must NEVER close an active DM.
            if scope.isDirectMessage { return false }
            let channels = snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels)
            return !channels.contains(where: { $0.id == scope.channelId && $0.lifecycle == .active })
        }
        // Reloading and transient failures preserve drafts; confirmed access loss clears them.
        return state.workspace == .unavailable(.forbidden) || state.workspace == .unavailable(.notFound) || state.workspace == .targetUnavailable
    }

    /// Provisioned adapters share the selected audio channel's authenticated timeline and session fence.
    func provisionNativeCalls(localPartyId: String, resolver: any NativeCallResolving,
                              media: any LiveKitWebRTCSession, tokens: any VoIPTokenRegistering) throws {
        guard case .signedIn = phase, case .loaded = member,
              activeConfidentialConversation == nil,
              let scope = activeConversation?.scope, scope.kind == .audio, activeConversation?.isConfidential == false,
              !isChannelConfidentialOrQuarantined(organisationId: scope.organisationId, channelId: scope.channelId),
              let transport = activeMatrixTransport else { throw KoderaMobileFfiError.authenticationFailed }
        nativeCalls?.stop()
        let coordinator = try NativeCallCoordinator(organisationId: scope.organisationId, localPartyId: localPartyId,
            resolver: resolver, media: media, conversation: transport)
        let runtime = NativeVoIPRuntime(coordinator: coordinator, tokens: tokens)
        nativeCalls = runtime; runtime.start()
    }

    func closeChannel() {
        cancelPendingDirectOpen()
        nativeCalls?.stop(); nativeCalls = nil
        resetReportSenderResolution()
        activeConversation?.clear()
        activeConversation = nil
        activeConversationHighlightEventId = nil
        activeConfidentialConversation?.wipeAndClose()
        activeConfidentialConversation = nil
        activeMatrixTransport = nil
        releaseConversationParent()
        router.conversationClosed()
    }

    private func releaseConversationParent() {
        if let registration = conversationParentRegistration {
            registration.fence.unregisterCancellation(registration.token)
        }
        conversationParentRegistration = nil
    }

    @discardableResult
    private func rotateSessionFence(preservingPendingDeepLink: Bool = false) -> SessionFence {
        resetReportSenderResolution()
        let retiring = activeSessionFence
        let isSignedIn: Bool
        if case .signedIn = phase { isSignedIn = true } else { isSignedIn = false }
        router.reset(clearPending: isSignedIn && !preservingPendingDeepLink)
        activeSessionFence = SessionFence()
        lastConfirmedAuthorityLostState = false
        rotateWorkspaceOperationFence()
        coreChannelRoomRegistry.clear()
        // The workspace start is fenced by the retiring session: it stops with it.
        workspaceMatrixStart = nil
        workspaceMatrixTransport = nil
        resolvedTenantSlug = nil
        workspaceMessages = .idle
        resetParityControllers(clearPendingIncoming: !preservingPendingDeepLink)
        resetBlockedMembers()
        searchInvalidationRevision &+= 1
        retiring.invalidate()
        replaceFailedSends()
        return retiring
    }

    private func cancelPendingDirectOpen() {
        pendingDirectOpenGeneration &+= 1
        pendingDirectOpenTask?.cancel()
        pendingDirectOpenTask = nil
    }

    /// Resets all mobile parity controllers (DMs, pending DM invites, search cache, invitations, capabilities)
    /// at every sign-out, workspace sign-out, account deletion, owner retirement, and authority boundary.
    func resetParityControllers(clearPendingIncoming: Bool = true) {
        cancelPendingDirectOpen()
        directRefreshBootstrapTask?.cancel()
        directRefreshBootstrapTask = nil
        capabilitiesRequestGeneration &+= 1
        directMessagesController.resetAll()
        workspaceSearchCache.clearAll()
        invitationsController.resetAll(clearPendingIncoming: clearPendingIncoming)
        activeMatrixCapabilities = .failClosed
    }

    // MARK: - B3 Live Capabilities, B6 Direct Messages, B7 Workspace Search & B14 Invitations

    /// Reads live per-channel `canInvite` from the latest `WorkspaceSnapshot` (fail-closed `false`).
    func liveCanInvite(organisationId: String, channelId: String) -> Bool {
        guard case let .loaded(snapshot) = workspace,
              snapshot.organisationId == organisationId else { return false }
        let channels = snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels)
        guard let channel = channels.first(where: { $0.id == channelId && $0.lifecycle == .active }) else {
            return false
        }
        return channel.effectiveCanInvite
    }

    /// Reads live workspace `canInvite` from the latest `WorkspaceSnapshot` (fail-closed `false`).
    func liveWorkspaceCanInvite(organisationId: String) -> Bool {
        guard case let .loaded(snapshot) = workspace,
              snapshot.organisationId == organisationId else { return false }
        return snapshot.effectiveCanInvite
    }

    /// Reads live workspace `canManageWorkspace` from the latest `WorkspaceSnapshot` (fail-closed `false`).
    func liveCanManageWorkspace(organisationId: String) -> Bool {
        guard case let .loaded(snapshot) = workspace,
              snapshot.organisationId == organisationId else { return false }
        return snapshot.effectiveCanManageWorkspace
    }

    func makeInvitationsClient() -> CoreInvitationsClient? {
        guard let requester = core?.requester else { return nil }
        return CoreInvitationsClient(requester: requester, loopback: AppConfiguration.loopback)
    }

    func receiveIncomingInvite(_ invite: PendingIncomingInvite) {
        guard case .signedIn = phase else { return }
        invitationsController.queueIncomingInvite(invite, client: makeInvitationsClient())
    }

    func confirmIncomingInvite() async {
        await invitationsController.confirmIncomingInvite(client: makeInvitationsClient()) { [weak self] organisationId in
            guard let self else { return }
            if self.requiresLeaveCallGuard,
               self.channels.loadedOrganisation?.id != organisationId {
                let label = self.knownSpaces.first(where: { $0.organisationId == organisationId })?.name
                    ?? NSLocalizedString("workspace.title", comment: "")
                self.pendingLeaveCallSwitch = .incomingInvite(organisationId: organisationId, label: label)
                return
            }
            self.selectOrganisation(id: organisationId)
        }
    }

    /// Reuses the single workspace Matrix transport (fenced by `workspaceOperationFence`) so workspace start,
    /// DM overview, DM conversation bootstrap, and directory search share one session/token transport and
    /// refresh-token rotations never race.
    func sharedDirectMessagesTransport(organisationId: String) -> MatrixChannelConversationTransport? {
        if let existing = workspaceMatrixTransport,
           !workspaceOperationFence.isInvalidated,
           channels.loadedOrganisation?.id == organisationId {
            return existing
        }
        // While `startWorkspaceMessages` is resolving and creating the single workspace transport,
        // return `nil` so async callers coalesce via `resolveSharedDirectMessagesTransport` instead of
        // spinning up a competing transport.
        if workspaceMatrixStart?.organisationId == organisationId {
            return nil
        }
        guard case .signedIn = phase, !workspaceIsSignedOut(organisationId),
              !workspaceOperationFence.isInvalidated,
              case .loaded = member,
              case let .loaded(snapshot) = workspace,
              snapshot.organisationId == organisationId else { return nil }
        let fence = workspaceOperationFence
        let homeserver: HomeserverSource
        if matrixSessionExchange.isEnabled {
            homeserver = .tenant { [weak self] () async throws(MatrixClientFailure) -> String in
                guard let self else { throw .signedOut }
                return try await self.workspaceTenantSlug(organisationId: organisationId, fence: fence)
            }
        } else {
            homeserver = .organisation
        }
        let created = makeMatrixTransport(
            organisationId: organisationId,
            fence: fence,
            accountFence: signInFence,
            homeserver: homeserver
        )
        if let created, !fence.isInvalidated {
            workspaceMatrixTransport = created
        }
        return created
    }

    /// Coalesces with an in-flight `startWorkspaceMessages` before reusing or creating the single
    /// workspace Matrix transport.
    func resolveSharedDirectMessagesTransport(organisationId: String) async -> MatrixChannelConversationTransport? {
        let fence = workspaceOperationFence
        var awaitedStartIds: Set<UUID> = []
        while !Task.isCancelled, !fence.isInvalidated {
            if let start = workspaceMatrixStart,
               start.organisationId == organisationId,
               awaitedStartIds.insert(start.id).inserted {
                _ = await Self.firstValue(of: start.task, fence: fence)
                continue
            }
            if let existing = workspaceMatrixTransport,
               channels.loadedOrganisation?.id == organisationId {
                return existing
            }
            break
        }
        guard !Task.isCancelled, !fence.isInvalidated else { return nil }
        return sharedDirectMessagesTransport(organisationId: organisationId)
    }

    /// Pure read-only lookup for whether a DM room is protected, quarantined, or uses unsupported encryption.
    /// DMs have no Core confidentiality marker, so NEVER call `observeChannel(..., isConfidential: false)` on a DM.
    func isDirectRoomProtected(organisationId: String, roomId: String) -> Bool {
        confidentialBoundaryTracker.isProtected(organisationId: organisationId, channelId: roomId)
            || confidentialBoundaryTracker.quarantineReason(organisationId: organisationId, channelId: roomId) != nil
            || confidentialBoundaryTracker.unsupportedReason(organisationId: organisationId, channelId: roomId) != nil
    }

    /// Records positive Matrix encryption/confidentiality evidence observed on a DM room and evicts search cache.
    func observeDirectEncryptedBoundary(
        organisationId: String,
        roomId: String,
        algorithm: String?
    ) {
        _ = confidentialBoundaryTracker.observeChannel(
            organisationId: organisationId,
            channelId: roomId,
            isConfidential: true,
            algorithm: algorithm,
            encrypted: true
        )
        workspaceSearchCache.evictRoom(organisationId: organisationId, roomKey: roomId)
    }

    func refreshDirectMessages(allowsSignInPrompt: Bool = false) {
        guard case .signedIn = phase, case .loaded = member,
              case let .loaded(snapshot) = workspace,
              snapshot.setup.state == .ready else { return }
        let orgId = snapshot.organisationId
        let fence = workspaceOperationFence
        directRefreshBootstrapTask?.cancel()
        if let transport = sharedDirectMessagesTransport(organisationId: orgId) {
            runDirectMessagesRefresh(
                organisationId: orgId,
                transport: transport,
                allowsSignInPrompt: allowsSignInPrompt,
                fence: fence
            )
            return
        }
        directRefreshBootstrapTask = Task { @MainActor [weak self] in
            guard let self else { return }
            guard let transport = await self.resolveSharedDirectMessagesTransport(organisationId: orgId),
                  !fence.isInvalidated, !Task.isCancelled else { return }
            self.runDirectMessagesRefresh(
                organisationId: orgId,
                transport: transport,
                allowsSignInPrompt: allowsSignInPrompt,
                fence: fence
            )
        }
    }

    private func runDirectMessagesRefresh(
        organisationId: String,
        transport: MatrixChannelConversationTransport,
        allowsSignInPrompt: Bool,
        fence: SessionFence
    ) {
        directMessagesController.refresh(
            organisationId: organisationId,
            transport: transport,
            allowsSignInPrompt: allowsSignInPrompt,
            onObserveEncryptedRoom: { [weak self] orgId, roomId, algorithm in
                self?.observeDirectEncryptedBoundary(
                    organisationId: orgId,
                    roomId: roomId,
                    algorithm: algorithm
                )
            },
            isRoomConfidential: { [weak self] orgId, roomId in
                guard let self else { return true }
                return self.isDirectRoomProtected(organisationId: orgId, roomId: roomId)
            },
            onDirectRoomsChanged: { [weak self] orgId, activeDirectRoomIds, leftRoomIds in
                guard let self else { return }
                for leftRoom in leftRoomIds {
                    self.workspaceSearchCache.evictRoom(organisationId: orgId, roomKey: leftRoom)
                }
                self.workspaceSearchCache.reconcileActiveRooms(
                    organisationId: orgId,
                    joinedDirectRoomIds: activeDirectRoomIds
                )
                self.pushCoordinator.syncNotificationSessionHints(owner: self.currentPushOwnerContext())
                self.consumePendingPushTap()
            }
        )
        capabilitiesRequestGeneration &+= 1
        let requestGen = capabilitiesRequestGeneration
        Task { @MainActor [weak self] in
            guard let self, !fence.isInvalidated, self.capabilitiesRequestGeneration == requestGen else { return }
            let caps = (try? await transport.fetchCapabilities()) ?? .failClosed
            guard !fence.isInvalidated, self.capabilitiesRequestGeneration == requestGen else { return }
            self.activeMatrixCapabilities = caps
        }
    }

    func openDirectMessage(
        roomId: String,
        title: String,
        organisationId: String,
        highlightEventId: String? = nil
    ) {
        guard case .signedIn = phase, !workspaceIsSignedOut(organisationId),
              case .loaded = member,
              case let .loaded(snapshot) = workspace,
              snapshot.organisationId == organisationId,
              snapshot.setup.state == .ready else { return }
        cancelPendingDirectOpen()

        let summaryConfidential = directMessagesController.summaries.first(where: { $0.roomId == roomId })?.isConfidential == true
        let initialProtected = summaryConfidential
            || isDirectRoomProtected(organisationId: organisationId, roomId: roomId)
        if !initialProtected, conversationTransportFactory == nil {
            let resolved = sharedDirectMessagesTransport(organisationId: organisationId)
            if resolved == nil, workspaceMatrixStart?.organisationId == organisationId {
                let sessionFence = activeSessionFence
                let wsFence = workspaceOperationFence
                pendingDirectOpenGeneration &+= 1
                let openGen = pendingDirectOpenGeneration
                pendingDirectOpenTask = Task { @MainActor [weak self] in
                    guard let self else { return }
                    let awaitedTransport = await self.resolveSharedDirectMessagesTransport(organisationId: organisationId)
                    guard !Task.isCancelled,
                          self.pendingDirectOpenGeneration == openGen,
                          !sessionFence.isInvalidated,
                          !wsFence.isInvalidated,
                          case .signedIn = self.phase,
                          !self.workspaceIsSignedOut(organisationId),
                          case .loaded = self.member,
                          case let .loaded(currentSnapshot) = self.workspace,
                          currentSnapshot.organisationId == organisationId,
                          currentSnapshot.setup.state == .ready else { return }
                    self.pendingDirectOpenTask = nil
                    self.installDirectConversation(
                        roomId: roomId,
                        title: title,
                        organisationId: organisationId,
                        highlightEventId: highlightEventId,
                        transport: awaitedTransport
                    )
                }
                return
            }
            installDirectConversation(
                roomId: roomId,
                title: title,
                organisationId: organisationId,
                highlightEventId: highlightEventId,
                transport: resolved
            )
            return
        }

        let transport: (any ChannelConversationTransport)?
        if let customFactory = conversationTransportFactory,
           let scope = ChannelConversationScope(
               organisationId: organisationId,
               directRoomId: roomId,
               title: title,
               isConfidential: initialProtected
           ) {
            transport = customFactory(scope, core?.requester)
        } else {
            transport = nil
        }
        installDirectConversation(
            roomId: roomId,
            title: title,
            organisationId: organisationId,
            highlightEventId: highlightEventId,
            transport: transport
        )
    }

    private func installDirectConversation(
        roomId: String,
        title: String,
        organisationId: String,
        highlightEventId: String?,
        transport: (any ChannelConversationTransport)?
    ) {
        let summaryConfidential = directMessagesController.summaries.first(where: { $0.roomId == roomId })?.isConfidential == true
        let boundary: ConfidentialBoundaryState
        if summaryConfidential {
            boundary = confidentialBoundaryTracker.observeChannel(
                organisationId: organisationId,
                channelId: roomId,
                isConfidential: true,
                encrypted: true
            )
        } else if let reason = confidentialBoundaryTracker.quarantineReason(organisationId: organisationId, channelId: roomId) {
            boundary = .quarantined(reason)
        } else if isDirectRoomProtected(organisationId: organisationId, roomId: roomId) {
            boundary = .confidentialUnavailable
        } else {
            boundary = .ordinary
        }
        guard let scope = ChannelConversationScope(
            organisationId: organisationId,
            directRoomId: roomId,
            title: title,
            isConfidential: boundary.permitsPlaintext ? false : true
        ) else { return }

        let stickyUnsupported = confidentialBoundaryTracker.unsupportedReason(
            organisationId: organisationId,
            channelId: roomId
        )
        revokeAndClearPlaintextConversation()
        activeConfidentialConversation?.wipeAndClose()
        activeConfidentialConversation = nil
        activeConversationHighlightEventId = highlightEventId
        pushCoordinator.requestAuthorizationAfterFirstChannelIfNeeded { [weak self] in
            self?.currentPushOwnerContext()
        }

        if !boundary.permitsPlaintext || stickyUnsupported != nil {
            workspaceSearchCache.evictRoom(organisationId: organisationId, roomKey: roomId)
            activateConfidentialConversation(
                scope: scope,
                boundary: boundary,
                unsupportedReason: stickyUnsupported
            )
            return
        }

        let conversationFence = SessionFence()
        let parentFenceToken = activeSessionFence.registerCancellation {
            conversationFence.invalidate()
        }
        conversationParentRegistration = (activeSessionFence, parentFenceToken)
        var exchangeNoticeKey: ((MatrixClientFailure) -> String?)?
        if matrixSessionExchange.isEnabled {
            exchangeNoticeKey = { failure in Self.messagesNoticeKey(for: failure) }
        }
        activeConversation = ChannelConversationModel(
            scope: scope,
            transport: transport,
            fence: conversationFence,
            initialForeground: isSceneVisible,
            failedSends: failedSends,
            blockedSenders: blockedMembersController.blockedSenders,
            onAuthenticatedSync: { [weak self] syncedRoomId, batch in
                guard !conversationFence.isInvalidated else { return }
                self?.consumeMatrixEncryptionEvidence(scope: scope, roomId: syncedRoomId, batch: batch)
            },
            onTransportFailure: { [weak self] failure in
                guard !conversationFence.isInvalidated else { return }
                if failure == .accessEnded {
                    self?.workspaceSearchCache.evictRoom(organisationId: organisationId, roomKey: roomId)
                    self?.resetReportSenderResolution()
                }
            },
            onSecurityBoundaryChanged: { [weak self] in
                guard let self, !conversationFence.isInvalidated else { return }
                self.workspaceSearchCache.evictRoom(organisationId: organisationId, roomKey: roomId)
            },
            onMessagesChanged: { [weak self] in
                guard let self, !conversationFence.isInvalidated else { return }
                if let current = self.activeConversation, current.scope == scope {
                    self.workspaceSearchCache.recordOrdinaryMessages(
                        organisationId: scope.organisationId,
                        roomKey: roomId,
                        roomTitle: scope.channelName,
                        isDirect: true,
                        isConfidential: current.isConfidential,
                        boundary: self.confidentialBoundaryTracker,
                        messages: current.messages
                    )
                }
            },
            exchangeNoticeKey: exchangeNoticeKey
        )
        router.directMessageOpened(DirectMessageRef(organisationId: organisationId, roomId: roomId))
    }

    func startDirectConversation(invitees: [String]) async -> Result<(roomId: String, title: String), MatrixClientFailure> {
        guard case let .loaded(snapshot) = workspace else { return .failure(.serviceUnavailable) }
        let orgId = snapshot.organisationId
        let transport = await resolveSharedDirectMessagesTransport(organisationId: orgId)
        let result = await directMessagesController.startDirectConversation(
            organisationId: orgId,
            invitees: invitees,
            transport: transport,
            isRoomConfidential: { [weak self] org, room in
                guard let self else { return true }
                return self.isDirectRoomProtected(organisationId: org, roomId: room)
            }
        )
        if case let .success((roomId, title)) = result {
            router.openDirectMessage(roomId: roomId, title: title, organisationId: orgId)
        }
        return result
    }

    func acceptDirectInvite(_ invite: PendingDirectInvite) async {
        guard case let .loaded(snapshot) = workspace else { return }
        let orgId = snapshot.organisationId
        let transport = await resolveSharedDirectMessagesTransport(organisationId: orgId)
        let result = await directMessagesController.acceptInvite(
            invite,
            organisationId: orgId,
            transport: transport,
            isRoomConfidential: { [weak self] org, room in
                guard let self else { return true }
                return self.isDirectRoomProtected(organisationId: org, roomId: room)
            }
        )
        if case let .success(roomId) = result {
            refreshDirectMessages(allowsSignInPrompt: false)
            router.openDirectMessage(
                roomId: roomId,
                title: invite.roomName ?? invite.inviterDisplayName,
                organisationId: orgId
            )
        }
    }

    func declineDirectInvite(_ invite: PendingDirectInvite) async {
        guard case let .loaded(snapshot) = workspace else { return }
        let orgId = snapshot.organisationId
        let transport = await resolveSharedDirectMessagesTransport(organisationId: orgId)
        await directMessagesController.declineInvite(
            invite,
            organisationId: orgId,
            transport: transport,
            isRoomConfidential: { [weak self] org, room in
                guard let self else { return true }
                return self.isDirectRoomProtected(organisationId: org, roomId: room)
            },
            onDirectRoomsChanged: { [weak self] org, activeDirectRoomIds, leftRoomIds in
                guard let self else { return }
                for leftRoom in leftRoomIds {
                    self.workspaceSearchCache.evictRoom(organisationId: org, roomKey: leftRoom)
                }
                self.workspaceSearchCache.reconcileActiveRooms(
                    organisationId: org,
                    joinedDirectRoomIds: activeDirectRoomIds
                )
            }
        )
    }

    func searchDirectDirectory(query: String) {
        guard case let .loaded(snapshot) = workspace else { return }
        let orgId = snapshot.organisationId
        if let transport = sharedDirectMessagesTransport(organisationId: orgId) {
            directMessagesController.searchDirectory(query: query, transport: transport)
            return
        }
        let fence = activeSessionFence
        Task { @MainActor [weak self] in
            guard let self else { return }
            guard let transport = await self.resolveSharedDirectMessagesTransport(organisationId: orgId),
                  !fence.isInvalidated else { return }
            self.directMessagesController.searchDirectory(query: query, transport: transport)
        }
    }

    func searchWorkspace(query: String) -> WorkspaceSearchResults {
        guard case let .loaded(snapshot) = workspace else { return .empty }
        let orgId = snapshot.organisationId
        let allChannels = snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels)
        let confidentialIds = confidentialOrQuarantinedChannelIds(in: snapshot)
        return workspaceSearchCache.search(
            organisationId: orgId,
            query: query,
            boundary: confidentialBoundaryTracker,
            channels: allChannels,
            directs: directMessagesController.summaries,
            confirmedJoinedDirectRoomIds: directMessagesController.activeDirectRoomIds,
            isChannelConfidential: { roomKey in
                confidentialIds.contains(roomKey)
                    || self.isDirectRoomProtected(organisationId: orgId, roomId: roomKey)
                    || self.directMessagesController.summaries.first(where: { $0.roomId == roomKey })?.isConfidential == true
            }
        )
    }

    func searchWorkspaceAsync(query: String) async -> WorkspaceSearchResults {
        guard case let .loaded(snapshot) = workspace else { return .empty }
        let orgId = snapshot.organisationId
        let allChannels = snapshot.uncategorisedChannels + snapshot.categories.flatMap(\.channels)
        let confidentialIds = confidentialOrQuarantinedChannelIds(in: snapshot)
        let fence = workspaceOperationFence
        let computed = await workspaceSearchCache.searchAsync(
            organisationId: orgId,
            query: query,
            boundary: confidentialBoundaryTracker,
            channels: allChannels,
            directs: directMessagesController.summaries,
            confirmedJoinedDirectRoomIds: directMessagesController.activeDirectRoomIds,
            isChannelConfidential: { roomKey in
                confidentialIds.contains(roomKey)
                    || self.isDirectRoomProtected(organisationId: orgId, roomId: roomKey)
                    || self.directMessagesController.summaries.first(where: { $0.roomId == roomKey })?.isConfidential == true
            }
        )
        guard !fence.isInvalidated, !Task.isCancelled else { return .empty }
        return computed
    }

    /// The sign-in ended or was replaced: account-wide work tied to it (a `403`'s cleanup, a recovery's logout
    /// decision) stops. Never rotated by an organisation switch.
    private func rotateSignInFence() {
        let retiring = signInFence
        signInFence = SessionFence()
        retiring.invalidate()
    }

    /// Releases the failed sends of the session that is ending and starts an empty store for the next one.
    private func replaceFailedSends() {
        failedSends.releaseAll()
        failedSends = FailedSendStore(fence: activeSessionFence)
    }

    /// An install that already ran (its first-launch marker set, perhaps by an earlier build that predates the
    /// installed-vault record) has its vault: a marker cleared later (a failed resume, a required OIDC wipe) is
    /// then never read as a reinstall, and the whole vault is never wiped for it.
    /// A reinstall's vault wipe still pending (interrupted, or failed) never lets the marker vouch for the vault.
    private static func markLaunchedInstall(_ defaults: UserDefaults) {
        guard !defaults.bool(forKey: reinstallVaultWipePendingKey) else { return }
        if defaults.bool(forKey: FirstLaunch.markerKey) { defaults.set(true, forKey: vaultInstalledDefaultsKey) }
    }

    /// The wiped issuer's held-back homeserver accounts could not be cleared from their record.
    private struct EndedAccountsNotCleared: Error {}

    private func retryVaultWipe() throws {
        let issuer = defaults.string(forKey: Self.wipeIssuerKey) ?? vaultIssuer
        let trustPending = defaults.bool(forKey: Self.trustStoreUnwipedDefaultsKey)
        if let issuer {
            try sessionVault.retireSessions(issuer: issuer, legacy: retirementLegacyBinding()) {}
            do {
                try confidentialTrustStoreWipe()
                defaults.removeObject(forKey: Self.trustStoreUnwipedDefaultsKey)
            } catch {
                defaults.set(true, forKey: Self.trustStoreUnwipedDefaultsKey)
                throw error
            }
            // The issuer stays saved until its accounts are cleared from the record too: a relaunch retries.
            guard matrixAccessEndedAccounts.vaultWiped(issuer: issuer) else { throw EndedAccountsNotCleared() }
            defaults.removeObject(forKey: Self.wipeIssuerKey)
            return
        }
        if trustPending {
            try confidentialTrustStoreWipe()
            defaults.removeObject(forKey: Self.trustStoreUnwipedDefaultsKey)
            return
        }
        // No issuer named and nothing left unwiped: nothing of this app's is in the vault to wipe, and the whole
        // vault would take every other issuer's sessions, keys and installation IDs with it.
        if !vaultUnwiped, !defaults.bool(forKey: Self.vaultUnwipedDefaultsKey) { return }
        throw SessionNotWiped()
    }

    @discardableResult
    private func wipeSessionVaultAndDeviceIds(invalidating retiringFence: SessionFence? = nil, legacy: SessionVaultBinding? = nil) -> Bool {
        defaults.removeObject(forKey: Self.pushDeviceIdDefaultsKey)
        registeredPushDeviceId = nil
        // Before any session is entered (a relaunch whose retried wipe failed), the issuer saved for that retry
        // is the one wiped: never the whole vault, which would take every other issuer's sessions with it.
        let targetIssuer = vaultIssuer ?? defaults.string(forKey: Self.wipeIssuerKey)
        let trustPending = defaults.bool(forKey: Self.trustStoreUnwipedDefaultsKey)
        // No issuer named and either nothing left unwiped or only a pending confidential trust-store wipe:
        // wipe the confidential trust store cleanly without touching other issuers' session vaults.
        if targetIssuer == nil, (trustPending || (!vaultUnwiped && !defaults.bool(forKey: Self.vaultUnwipedDefaultsKey))) {
            do {
                try confidentialTrustStoreWipe()
                defaults.removeObject(forKey: Self.trustStoreUnwipedDefaultsKey)
                vaultUnwiped = false
                defaults.removeObject(forKey: Self.vaultUnwipedDefaultsKey)
            } catch {
                defaults.set(true, forKey: Self.trustStoreUnwipedDefaultsKey)
                vaultUnwiped = true
                defaults.set(true, forKey: Self.vaultUnwipedDefaultsKey)
                sessionNotWiped(scopedToIssuer: targetIssuer)
                retiringFence?.invalidate()
                return false
            }
            retiringFence?.invalidate()
            return true
        }
        do {
            guard let targetIssuer else { throw SessionNotWiped() }
            try sessionVault.retireSessions(issuer: targetIssuer, legacy: legacy) {
                retiringFence?.invalidate()
            }
            do {
                try confidentialTrustStoreWipe()
                defaults.removeObject(forKey: Self.trustStoreUnwipedDefaultsKey)
            } catch {
                defaults.set(true, forKey: Self.trustStoreUnwipedDefaultsKey)
                throw error
            }
            guard matrixAccessEndedAccounts.vaultWiped(issuer: targetIssuer) else {
                // The vault is wiped, but the issuer's held-back accounts are still in their record: the wipe is
                // retried (and the record cleared) on the next launch or sign-in.
                defaults.set(targetIssuer, forKey: Self.wipeIssuerKey)
                vaultUnwiped = true
                defaults.set(true, forKey: Self.vaultUnwipedDefaultsKey)
                return true
            }
            defaults.removeObject(forKey: Self.wipeIssuerKey)
            vaultUnwiped = false
            defaults.removeObject(forKey: Self.vaultUnwipedDefaultsKey)
            defaults.set(true, forKey: Self.vaultInstalledDefaultsKey)
            return true
        } catch {
            // A saved issuer is never written over with "the whole vault".
            if let targetIssuer { defaults.set(targetIssuer, forKey: Self.wipeIssuerKey) }
            vaultUnwiped = true
            defaults.set(true, forKey: Self.vaultUnwipedDefaultsKey)
            sessionNotWiped(scopedToIssuer: targetIssuer)
            return false
        }
    }

    private func loadOrMintVaultDeviceId() -> String? {
        if let existing = defaults.string(forKey: Self.vaultDeviceIdDefaultsKey),
           Kdv1SessionVaultCodec.isValidVaultDeviceId(existing) {
            return existing
        }
        guard let minted = (try? UuidV7Identifier.mint())?.description else {
            return nil
        }
        defaults.set(minted, forKey: Self.vaultDeviceIdDefaultsKey)
        return minted
    }

    /// What a vault binding needs besides the homeserver's slug.
    private struct VaultBindingParts: Sendable {
        let issuer, subject, matrixDomain, organisationId, deviceId: String

        /// The account `@{sub}:{slug}.{matrix domain}`.
        func binding(slug: String) -> SessionVaultBinding? {
            let server = "\(slug.lowercased()).\(matrixDomain.lowercased())"
            guard let account = try? VaultAccount(serverName: server, userId: "@\(subject):\(server)") else { return nil }
            return SessionVaultBinding(issuer: issuer, account: account, organisationId: organisationId, deviceId: deviceId)
        }
    }

    private func vaultBindingParts() -> VaultBindingParts? {
        guard let issuer = core?.session.issuer, let subject = vaultSubject,
              let org = channels.loadedOrganisation, let origin = configuration.coreApiOrigin,
              let domain = MatrixRoomClient.deriveMatrixDomain(fromCoreApiOrigin: origin, loopback: AppConfiguration.loopback),
              let deviceId = loadOrMintVaultDeviceId() else { return nil }
        return VaultBindingParts(issuer: issuer, subject: subject, matrixDomain: domain, organisationId: org.id,
                                 deviceId: deviceId)
    }

    /// The active workspace's vault slot. Its homeserver is the organisation's slug while the exchange is off;
    /// with the exchange on, the resolved tenant's slug once Core gave it (the two can differ).
    func vaultBinding() -> SessionVaultBinding? {
        guard let parts = vaultBindingParts(), let org = channels.loadedOrganisation else { return nil }
        guard matrixSessionExchange.isEnabled else { return parts.binding(slug: org.slug) }
        // Never the organisation's slug as a stand-in: until Core named the tenant there is no slot.
        guard let resolved = resolvedTenantSlug, resolved.organisationId == org.id else { return nil }
        return parts.binding(slug: resolved.slug)
    }

    /// Plain copy for what the Matrix session exchange could not recover from. `nil` for the failures the
    /// conversation already explains. "Open messages" (`.interactionRequired`) is an action, not a notice.
    nonisolated static func messagesNoticeKey(for failure: MatrixClientFailure) -> String? {
        switch failure {
        case .accessEnded: "messages.access_ended"
        case .serviceUnavailable: "messages.not_available"
        case .rateLimited, .identityUnavailable: "messages.try_again_later"
        default: nil
        }
    }

    /// With the exchange on, the active workspace exchanges and syncs as soon as it loads, before any channel
    /// opens (SRV-ADR-0027 "At app start"). Never opens a sign-in sheet. Switched off, it does nothing: no
    /// tenant read, no ID token, no exchange.
    ///
    /// A start in flight or that succeeded is not repeated for the same organisation; one that failed is let go,
    /// so the next workspace load for that organisation tries again.
    private func startWorkspaceMessages(organisationId: String) {
        guard !requestingAccountDeletion, !signingOut,
              matrixSessionExchange.isEnabled, conversationTransportFactory == nil, !workspaceIsSignedOut(organisationId),
              workspaceMatrixStart?.organisationId != organisationId,
              let org = channels.loadedOrganisation, org.id == organisationId,
              let requester = core?.requester, service is any ExchangeIDTokenSource else { return }
        let fence = SessionFence()
        let parent = activeSessionFence
        let wsParent = workspaceOperationFence
        let accountFence = signInFence
        // Register on both the session fence and the workspace operation fence; release both on failure.
        let registration = parent.registerCancellation { fence.invalidate() }
        let wsRegistration = wsParent.registerCancellation { fence.invalidate() }
        let release = {
            parent.unregisterCancellation(registration)
            wsParent.unregisterCancellation(wsRegistration)
        }
        workspaceMessages = .connecting
        let id = UUID()
        let task = Task { @MainActor [weak self] () -> String? in
            let resolution = await CoreTenantClient(requester: requester).resolveTenant(organisationId: organisationId)
            guard let self, !fence.isInvalidated else { return nil }
            guard self.workspaceMatrixStart?.id == id else {
                fence.invalidate()
                release()
                return nil
            }
            guard case let .tenant(tenant) = resolution else {
                // Core could not say which homeserver: nothing is exchanged, nothing opens by itself.
                self.workspaceStartFailed(id: id, .serviceUnavailable, fence: fence, release: release)
                return nil
            }
            self.resolvedTenantSlug = (organisationId, tenant.slug)
            let transport: MatrixChannelConversationTransport
            if let existing = self.workspaceMatrixTransport, !parent.isInvalidated, !wsParent.isInvalidated {
                transport = existing
            } else if let created = self.makeMatrixTransport(organisationId: organisationId, fence: fence,
                                                             accountFence: accountFence, homeserver: .tenant({ () async throws(MatrixClientFailure) -> String in
                                                                 tenant.slug
                                                             })) {
                self.workspaceMatrixTransport = created
                transport = created
            } else {
                self.workspaceStartFailed(id: id, .serviceUnavailable, fence: fence, release: release)
                return tenant.slug
            }
            do throws(MatrixClientFailure) {
                let renew = self.renewalCheck(organisationId: organisationId, tenant: tenant)
                _ = try await transport.syncWorkspace(renew: renew)
                if !fence.isInvalidated, self.workspaceMatrixStart?.id == id { self.workspaceMessages = .synced }
            } catch {
                if !fence.isInvalidated { self.workspaceStartFailed(id: id, error, fence: fence, release: release) }
            }
            if self.isSceneVisible && !fence.isInvalidated && self.workspaceMatrixStart?.id == id { self.startForegroundMaintenance() }
            return tenant.slug
        }
        workspaceMatrixStart = (organisationId, id, task)
    }

    private func renewalCheck(organisationId: String, tenant: ResolvedTenant)
        -> (@Sendable (PersistedMatrixSession) throws(MatrixClientFailure) -> Bool)? {
        guard let parts = vaultBindingParts(), parts.organisationId == organisationId,
              let binding = parts.binding(slug: tenant.slug) else { return nil }
        let endpoint = MatrixSessionExchangeEndpoint.validate(tenant.exchangeURL, serverName: binding.account.serverName)
        let clock = matrixSessionExchange.wallClock
        let vault = sessionVault
        return { (session: PersistedMatrixSession) throws(MatrixClientFailure) -> Bool in
            guard MatrixSessionExchangeEndpoint.isExchangedDevice(session.deviceId) else { return false }
            guard endpoint?.origin == session.homeserverOrigin else { throw MatrixClientFailure.serviceUnavailable }
            do {
                guard let row = try vault.existingSession(binding) else { return false }
                return AppSessionModel.exchangeIsDue(row, now: clock())
            } catch { throw MatrixClientFailure.serviceUnavailable }
        }
    }

    /// The workspace start `id` failed: invalidates its transport fence, unregisters parent handlers,
    /// records the failure, and clears startup state so no retained transport can outlive authority loss.
    private func workspaceStartFailed(id: UUID, _ failure: MatrixClientFailure, fence: SessionFence, release: () -> Void) {
        fence.invalidate()
        release()
        if workspaceMatrixStart?.id == id {
            workspaceMessages = .failed(failure)
            workspaceMatrixStart = nil
            workspaceMatrixTransport = nil
        }
    }

    /// The homeserver slug a channel of the active workspace uses (exchange on): returns an already-resolved
    /// tenant slug immediately (avoiding self-deadlock when called while `startWorkspaceMessages` is syncing),
    /// otherwise waits for the in-flight workspace start or performs a fresh Core tenant read.
    private func workspaceTenantSlug(organisationId: String, fence: SessionFence) async throws(MatrixClientFailure) -> String {
        try fence.checkActive()
        if let resolved = resolvedTenantSlug, resolved.organisationId == organisationId { return resolved.slug }
        if let start = workspaceMatrixStart, start.organisationId == organisationId,
           let slug = await Self.firstValue(of: start.task, fence: fence) {
            return slug
        }
        try fence.checkActive()
        if let resolved = resolvedTenantSlug, resolved.organisationId == organisationId { return resolved.slug }
        guard let requester = core?.requester else { throw .serviceUnavailable }
        let resolution = await CoreTenantClient(requester: requester).resolveTenant(organisationId: organisationId)
        try fence.checkActive()
        guard case let .tenant(tenant) = resolution else { throw .serviceUnavailable }
        if channels.loadedOrganisation?.id == organisationId { resolvedTenantSlug = (organisationId, tenant.slug) }
        return tenant.slug
    }

    /// `task`'s value, or `nil` as soon as the caller is cancelled or `fence` invalidated. The task itself goes on.
    private nonisolated static func firstValue(of task: Task<String?, Never>, fence: SessionFence) async -> String? {
        let once = ResumeOnce()
        return await withTaskCancellationHandler {
            await withCheckedContinuation { (continuation: CheckedContinuation<String?, Never>) in
                once.install(continuation)
                let token = fence.registerCancellation { once.resume(nil) }
                Task {
                    once.resume(await task.value)
                    fence.unregisterCancellation(token)
                }
            }
        } onCancel: {
            once.resume(nil)
        }
    }

    /// The account key of `MatrixAccessEndedAccounts`: issuer, server name and user ID.
    private nonisolated static func accountKey(_ binding: SessionVaultBinding) -> String {
        MatrixAccessEndedAccounts.accountKey(issuer: binding.issuer, serverName: binding.account.serverName,
                                             userId: binding.account.userId)
    }

    /// The vault slot `binding` stores into, for `MatrixAccessEndedAccounts`: always `""`. `KeychainSessionVault`
    /// (KDV2) keys one physical row per `(issuer, account)`, whichever organisation stored it, so two
    /// organisations on the same homeserver account share that row: a sibling's replacement supersedes an
    /// unkept row of another organisation, and a removal it owes is always the whole account's. The record
    /// itself stays slot-generic, for transports whose vault keeps more than one row per account.
    nonisolated static func vaultSlotKey(_ binding: SessionVaultBinding) -> String { "" }

    /// Removes the stored session of an account whose access ended, for the removal that started at
    /// `generation`. `false` when the Keychain refused the removal, the session already ended, or that removal
    /// is no longer the account's current one (checked under the vault lock, right before anything is removed:
    /// a session stored after it is never deleted). The account then stays held back, and the removal is
    /// retried before anything else for it. Never `try?`: a failed removal must not read as a removed session.
    /// The account's one KDV2 row goes (`vaultSlotKey`), whichever organisation stored it.
    private nonisolated static func removeEndedSession(_ vault: KeychainSessionVault, binding: SessionVaultBinding,
                                                       fence: SessionFence,
                                                       endedAccounts: MatrixAccessEndedAccounts,
                                                       generation: UInt64) -> Bool {
        guard !fence.isInvalidated else { return false }
        let key = accountKey(binding)
        var refused = false
        let isActive = {
            let active = !fence.isInvalidated && endedAccounts.isPendingRemoval(key, generation: generation)
            if !active { refused = true }
            return active
        }
        do {
            _ = try vault.removeAccountSession(issuer: binding.issuer, account: binding.account, isActive: isActive)
            return !refused && !fence.isInvalidated
        } catch {
            return false
        }
    }

    /// Whether `binding`'s account may be restored, synced or exchanged now (`MatrixAccessEndedAccounts.admission`).
    /// A pending removal is retried first and removes the account's one KDV2 row, whichever organisation's
    /// transport retries it.
    nonisolated static func admitAccount(_ vault: KeychainSessionVault, binding: SessionVaultBinding,
                                         memberTapped: Bool, fence: SessionFence,
                                         endedAccounts: MatrixAccessEndedAccounts) -> MatrixAccountAdmission? {
        endedAccounts.admission(accountKey(binding), memberTapped: memberTapped) { generation, _ in
            removeEndedSession(vault, binding: binding, fence: fence, endedAccounts: endedAccounts, generation: generation)
        }
    }

    /// A transport heard a `403` for `binding`'s account: the account is held back (and persisted) before its
    /// stored session is removed, so a concurrent store cannot outlive it. Nothing at all while `fence` is
    /// retired, checked on entry and again under the record's lock before anything is recorded: a late `403`
    /// from a signed-out session never holds back, or removes, a replacement sign-in's session.
    nonisolated static func endAccess(_ vault: KeychainSessionVault, binding: SessionVaultBinding,
                                      fence: SessionFence, endedAccounts: MatrixAccessEndedAccounts) -> Bool {
        endAccessRecordingGeneration(vault, binding: binding, fence: fence, endedAccounts: endedAccounts).removed
    }

    /// `endAccess`, also returning the exact generation the `403` was recorded at, under the record's lock
    /// (`nil` when nothing was recorded). The cleanup of that `403` is scoped to it and never reads it again.
    nonisolated static func endAccessRecordingGeneration(
        _ vault: KeychainSessionVault, binding: SessionVaultBinding, fence: SessionFence,
        endedAccounts: MatrixAccessEndedAccounts
    ) -> (removed: Bool, generation: UInt64?) {
        guard !fence.isInvalidated else { return (false, nil) }
        return endedAccounts.endRecordingGeneration(accountKey(binding), shouldEnd: { !fence.isInvalidated }) { generation in
            // A `403` ends every session of the account: every row goes, whichever organisation stored it.
            removeEndedSession(vault, binding: binding, fence: fence, endedAccounts: endedAccounts,
                               generation: generation)
        }
    }

    /// Removes a row a store wrote under `admission` and then found unkept: while `binding`'s account is
    /// ended, or still clear at that admission's generation with the persisted record unconfirmed (another
    /// account's marker write failed), at that generation only. Under the vault lock it removes nothing once
    /// the account recovered (a sibling's own session), moved to a newer `403`, or the fence retired. A pending
    /// removal is left to that removal. A record a sibling repaired before this started (the account clear
    /// again at that same generation) makes the removal pending instead, persisted, for the next admission.
    /// `accessToken` is the unkept row's own: on a clear account nothing happens once a sibling stored its own
    /// row since (that row stays, and is never marked pending), whether that is seen before the removal or
    /// only once it was refused or failed.
    nonisolated static func removeStoredSessionOfUnkeptWrite(
        _ vault: KeychainSessionVault, binding: SessionVaultBinding, admission: MatrixAccountAdmission?,
        accessToken: String, fence: SessionFence, endedAccounts: MatrixAccessEndedAccounts
    ) -> Bool {
        let key = accountKey(binding), slot = vaultSlotKey(binding)
        guard !fence.isInvalidated,
              let generation = endedAccounts.claimUnkeptWriteRemoval(key, admission: admission, accessToken: accessToken,
                                                                     slot: slot, shouldRecord: { !fence.isInvalidated })
        else { return false }
        // Set when the vault lock found the removal no longer allowed, as opposed to finding no row to remove.
        var activeRefused = false
        do {
            let removed = try vault.removeSession(binding, isActive: {
                let active = !fence.isInvalidated
                    && endedAccounts.canRemoveUnkeptWrite(key, generation: generation, accessToken: accessToken,
                                                          slot: slot, admissionGeneration: admission?.generation)
                if !active { activeRefused = true }
                return active
            })
            if removed { endedAccounts.unkeptWriteRemoved(key, accessToken: accessToken, slot: slot) }
            if !removed, activeRefused {
                // A sibling repaired the persisted record while the row was read (the account is clear again at
                // this same generation): the unkept row is still there, and its removal becomes pending. A newer
                // generation (a recovery, a newer `403`) or a retired fence records nothing.
                _ = endedAccounts.recordUnkeptRemovalFailed(key, generation: generation, accessToken: accessToken,
                                                            slot: slot, shouldRecord: { !fence.isInvalidated })
            }
            return removed
        } catch {
            // The Keychain refused: the unkept row is still there. Its removal becomes pending (and persisted), so
            // no start restores it once the record recovers; the removal is retried before anything else.
            _ = endedAccounts.recordUnkeptRemovalFailed(key, generation: generation, accessToken: accessToken,
                                                        slot: slot, shouldRecord: { !fence.isInvalidated })
            return false
        }
    }

    /// A homeserver ended the member's access (exchange `403`): the transport that heard it dropped its session
    /// and removed it from the vault; the other copies of that account's session in memory go too. Another
    /// account's (an organisation switched to meanwhile, whose `403` this is not) are untouched, so its
    /// sign-out still logs it out.
    /// `endedGeneration` is the account's generation once that `403` was recorded: a tapped recovery committed
    /// before this cleanup runs (a newer generation) keeps its session, in memory and in the transports, so a
    /// sign-out still logs it out.
    func matrixAccessEnded(fence: SessionFence, account: VaultAccount, accountKey: String,
                           endedGeneration: UInt64) async {
        guard !fence.isInvalidated else { return }
        let generationCurrent = matrixAccessEndedAccounts.generation(accountKey) <= endedGeneration
        let matchesActiveMatrix = activeMatrixSession?.serverName == account.serverName
            && activeMatrixSession?.userId == account.userId
        let matchesActiveWorkspace = vaultBinding().map { $0.account == account } ?? true
        if matchesActiveMatrix, generationCurrent {
            let endedOrigin = activeMatrixSession?.homeserverOrigin
            let endedIssuer = canonicalIssuerKey(core?.session.issuer)
            let endedOrg = loadedOrganisationIdForMultiSpace
            let endedSubject = vaultSubject
            activeMatrixSession = nil
            resetReportSenderResolution()
            await pushCoordinator.retireMatrixOwnershipForWorkspace(
                issuer: endedIssuer,
                organisationId: endedOrg,
                homeserverOrigin: endedOrigin,
                subject: endedSubject
            )
        }
        if generationCurrent, (matchesActiveMatrix || matchesActiveWorkspace) {
            directRefreshBootstrapTask?.cancel()
            directRefreshBootstrapTask = nil
            capabilitiesRequestGeneration &+= 1
            directMessagesController.resetAll()
            workspaceSearchCache.clearAll()
            activeMatrixCapabilities = .failClosed
            if let confidential = activeConfidentialConversation {
                confidential.handleAccessEnded()
                activeConfidentialConversation = nil
                releaseConversationParent()
                router.conversationClosed()
            }
        }
        await workspaceMatrixTransport?.forgetCachedSession(matchingServerName: account.serverName,
                                                            userId: account.userId, generationAtMost: endedGeneration)
        await activeMatrixTransport?.forgetCachedSession(matchingServerName: account.serverName,
                                                         userId: account.userId, generationAtMost: endedGeneration)
    }

    /// The app's own check of a stored row, run by a strict vault open before anything is written.
    private nonisolated static func vaultRecordValidator(_ binding: SessionVaultBinding) -> (MatrixSessionRecord) -> Bool {
        { record in (try? persistedSession(record, binding: binding)) != nil }
    }

    private nonisolated static func persistedSession(_ record: MatrixSessionRecord?,
                                                     binding: SessionVaultBinding) throws -> PersistedMatrixSession? {
        guard let record else { return nil }
        guard record.role == .app else { throw MatrixClientFailure.protocolViolation }
        return try PersistedMatrixSession(homeserverOrigin: record.homeserverOrigin, serverName: binding.account.serverName,
            userId: binding.account.userId, deviceId: record.deviceId, accessToken: record.accessToken, refreshToken: record.refreshToken)
    }

    /// `fence` is the channel's (it retires when the channel closes or switches); `accountFence` is the sign-in's
    /// (`signInFence`), which account-wide outcomes (a `403`'s removal and record) are tied to.
    private func makeProductionConversationTransport(
        scope: ChannelConversationScope,
        fence: SessionFence,
        accountFence: SessionFence
    ) -> (any ChannelConversationTransport)? {
        guard let org = channels.loadedOrganisation, org.id == scope.organisationId else { return nil }
        let homeserver: HomeserverSource
        if matrixSessionExchange.isEnabled {
            let organisationId = org.id
            homeserver = .tenant({ [weak self] () async throws(MatrixClientFailure) -> String in
                guard let self else { throw .signedOut }
                return try await self.workspaceTenantSlug(organisationId: organisationId, fence: fence)
            })
        } else {
            homeserver = .organisation
        }
        guard let transport = makeMatrixTransport(organisationId: scope.organisationId, fence: fence,
                                                  accountFence: accountFence, homeserver: homeserver) else { return nil }
        activeMatrixTransport = transport
        return transport
    }

    /// How a Matrix transport names its homeserver.
    private enum HomeserverSource {
        /// The organisation's slug: the path while the exchange is switched off, unchanged.
        case organisation
        /// The workspace's newest tenant (exchange on), resolved before the first authenticated operation. It
        /// throws while Core cannot say; the transport then stays unresolved and asks again next time.
        case tenant(@Sendable () async throws(MatrixClientFailure) -> String)
    }

    private final class VaultBindingBox: @unchecked Sendable {
        private let lock = NSLock()
        private var stored: SessionVaultBinding?
        var binding: SessionVaultBinding? { lock.withLock { stored } }
        func set(_ value: SessionVaultBinding) { lock.withLock { stored = value } }
    }

    /// `fence` scopes this transport's own work (a channel, or the workspace start) and retires with it;
    /// `accountFence` is the sign-in's (`signInFence`). An account's `403` (its record, the removal of its stored
    /// session, the in-memory copies dropped) is the account's, not the channel's or the organisation's: it
    /// holds while the member stays signed in, even when the channel that heard it closed, or the member
    /// switched organisation, meanwhile.
    private func makeMatrixTransport(
        organisationId: String,
        fence: SessionFence,
        accountFence: SessionFence,
        homeserver: HomeserverSource,
        maintenanceBinding: SessionVaultBinding? = nil,
        maintenanceCore: CoreClients? = nil,
        maintenanceSubject: String? = nil
    ) -> MatrixChannelConversationTransport? {
        guard !requestingAccountDeletion, !signingOut,
              let clients = maintenanceCore ?? core,
              let service,
              let coreOrigin = configuration.coreApiOrigin,
              let matrixDomain = MatrixRoomClient.deriveMatrixDomain(
                  fromCoreApiOrigin: coreOrigin,
                  loopback: AppConfiguration.loopback
              ) else { return nil }
        let parts: VaultBindingParts
        let organisationSlug: String
        if let maintenanceBinding, let subject = maintenanceSubject {
            parts = VaultBindingParts(issuer: maintenanceBinding.issuer, subject: subject, matrixDomain: matrixDomain,
                                      organisationId: organisationId, deviceId: maintenanceBinding.deviceId)
            organisationSlug = maintenanceBinding.account.serverName.components(separatedBy: ".").first ?? ""
        } else {
            guard let org = channels.loadedOrganisation, org.id == organisationId, let active = vaultBindingParts()
            else { return nil }
            parts = active
            organisationSlug = org.slug
        }
        let vault = sessionVault
        let clock = matrixSessionExchange.wallClock
        let endedAccounts = matrixAccessEndedAccounts
        let box = VaultBindingBox()
        var resolveSlug: (@Sendable () async throws(MatrixClientFailure) -> String)?
        switch homeserver {
        case .organisation:
            guard let binding = parts.binding(slug: organisationSlug) else { return nil }
            box.set(binding)
            // Opening the slot migrates a KDV1 session. An account held back (a pending or unconfirmed removal,
            // an unreadable record) is not opened here: the transport's admission retries its removal first.
            if endedAccounts.isClear(Self.accountKey(binding)) {
                // Strict: an unreadable row fails the channel here, before anything (an installation ID) is written.
                do {
                    _ = try Self.persistedSession(vault.open(binding, allowUnreadableSession: false,
                                                            validateRecord: Self.vaultRecordValidator(binding)).session,
                                                 binding: binding)
                } catch { return nil }
            }
        case let .tenant(slug):
            resolveSlug = { () async throws(MatrixClientFailure) -> String in
                try fence.checkActive()
                let resolved = try await slug()
                try fence.checkActive()
                guard let binding = parts.binding(slug: resolved) else { throw .invalidInput }
                box.set(binding)
                // Opening the slot migrates a KDV1 session; a locked Keychain stops here, before any credential
                // moves. An account held back is not opened: the transport's admission retries its removal first.
                guard endedAccounts.isClear(Self.accountKey(binding)) else { return resolved }
                do {
                    // Strict: an unreadable row stops here, before anything (an installation ID) is written.
                    try vault.rememberWorkspace(binding, fence: fence)
                    _ = try Self.persistedSession(vault.open(binding, isActive: { !fence.isInvalidated },
                                                             allowUnreadableSession: false,
                                                             validateRecord: Self.vaultRecordValidator(binding)).session,
                                                  binding: binding)
                } catch {
                    throw fence.isInvalidated ? .signedOut : .serviceUnavailable
                }
                return resolved
            }
        }
        let ssoAuthorizer: MatrixSsoAuthorizer
        if let authorizerFactory = matrixSsoAuthorizerFactory {
            ssoAuthorizer = authorizerFactory(fence)
        } else {
            ssoAuthorizer = { _ throws(MatrixClientFailure) -> MatrixSsoTokenGrant in
                throw .identityUnavailable
            }
        }
        let roomClient = MatrixRoomClient(
            coreRequester: clients.requester,
            loopback: AppConfiguration.loopback,
            fence: fence,
            coreChannelRoomRegistry: coreChannelRoomRegistry,
            protocolClass: matrixProtocolClass
        )
        // Nil while the exchange is switched off, or without an ID token source: today's path, and no tenant read.
        // The homeserver and the member's user ID come with each request, from the resolved tenant.
        var exchanger: MatrixSessionExchanger?
        if let idTokens = service as? any ExchangeIDTokenSource {
            exchanger = matrixSessionExchange.makeExchanger(
                lookup: { [requester = clients.requester] serverName in
                    await CoreTenantClient(requester: requester).exchangeEndpoint(
                        organisationId: organisationId, serverName: serverName, matrixDomain: matrixDomain)
                },
                installationId: {
                    guard let binding = box.binding else { throw MatrixClientFailure.identityUnavailable }
                    // Strict: an unreadable row, or one the app refuses, is never read past to mint and write an
                    // installation ID. A storage failure is the device's: "Messages are not available".
                    do {
                        return try vault.open(binding, isActive: { !fence.isInvalidated }, allowUnreadableSession: false,
                                              validateRecord: Self.vaultRecordValidator(binding)).installationId
                    } catch {
                        throw fence.isInvalidated ? MatrixClientFailure.signedOut : MatrixClientFailure.serviceUnavailable
                    }
                },
                idTokens: idTokens,
                fence: fence,
                loopback: AppConfiguration.loopback,
                protocolClass: matrixProtocolClass, vault: vault, binding: { box.binding }
            )
        }
        // Switched off (no exchanger), the store keeps today's checks.
        let exchangeWired: Bool
        if case .some = exchanger { exchangeWired = true } else { exchangeWired = false }
        return MatrixChannelConversationTransport(
            roomClient: roomClient,
            organisationId: organisationId,
            organisationSlug: organisationSlug,
            matrixDomain: matrixDomain,
            vaultDeviceId: parts.deviceId,
            expectedSubjectProvider: { () async throws(MatrixClientFailure) -> String in
                try fence.checkActive()
                guard let sub = await service.authenticatedSubject(),
                      !sub.isEmpty else {
                    throw MatrixClientFailure.forbidden
                }
                try fence.checkActive()
                return sub
            },
            ssoAuthorizer: ssoAuthorizer,
            // A failed read is not an empty slot: it throws for the operation that met it, and only that one, so
            // no exchange or sign-in writes over a session that could not be read. `nil` means nothing is stored.
            loadVault: { _, _ throws(MatrixClientFailure) -> Data? in
                try fence.checkActive()
                guard let binding = box.binding else { return nil }
                let session: PersistedMatrixSession?
                do {
                    // A stored row that cannot be opened or decoded throws too: it is never taken for an empty
                    // slot, so no exchange or sign-in writes over it.
                    let slot = try vault.open(binding, isActive: { !fence.isInvalidated }, allowUnreadableSession: false,
                                              validateRecord: Self.vaultRecordValidator(binding))
                    session = try Self.persistedSession(slot.session, binding: binding)
                } catch {
                    throw fence.isInvalidated ? .signedOut : .serviceUnavailable
                }
                guard let session else { return nil }
                try fence.checkActive()
                do { return try session.encodeVaultData() } catch { throw .serviceUnavailable }
            },
            saveVault: { [exchangeWired] (_, _, plaintext: Data, admissionHolds: () -> Bool,
                                          onSaved: () -> Void) throws(MatrixClientFailure) -> Bool in
                guard let binding = box.binding else { return false }
                let stored: PersistedMatrixSession
                do { stored = try PersistedMatrixSession.decodeVaultData(plaintext) } catch { throw .protocolViolation }
                let key = Self.accountKey(binding)
                do {
                    // Checked under the vault lock, on entry and right before the write. With the exchange wired,
                    // a caller that gave up while waiting for the lock stores nothing, and neither does one whose
                    // account heard a `403` meanwhile: the transport logs the session out.
                    // `onSaved` runs under the same lock, right after the write: the transport's `recordStored`
                    // then tries a tapped try's recovery and records the device and token now stored, as one
                    // step of the record. A sibling's losing session on that device is then never logged out
                    // over it, `403` or not. Stored while the record is unconfirmed, or by an ended account's
                    // try whose recovery did not commit, that row is marked unkept in that same step: no
                    // reader restores it, whatever repairs the record afterwards.
                    // Nothing is stored onto a device whose logout is in flight (a sibling's losing session):
                    // that logout would end the stored session too.
                    return try vault.sealIfActive(plaintext, binding: binding, isActive: {
                        !fence.isInvalidated && !(exchangeWired && Task.isCancelled) && admissionHolds()
                            && !endedAccounts.hasActiveDeviceLogout(key, deviceId: stored.deviceId)
                    }, onSaved: onSaved, issuedAt: clock())
                } catch {
                    throw MatrixClientFailure.protocolViolation
                }
            },
            onSessionEstablished: { [weak self] established in
                Task { @MainActor in
                    guard let self, maintenanceBinding == nil, !fence.isInvalidated else { return }
                    self.activeMatrixSession = established
                    self.resolveActiveConversationReportSenders()
                    self.pushCoordinator.onActiveMatrixSessionEstablished { [weak self] in
                        self?.currentPushOwnerContext()
                    }
                }
            },
            fetchWorkspace: fetchWorkspace ?? { await clients.workspace.fetch(organisationId: $0) },
            sessionExchanger: exchanger,
            interactiveFallbackAvailable: matrixSessionExchange.interactiveFallbackAvailable,
            homeserverSlug: resolveSlug,
            forgetVault: { _, _ in
                guard let binding = box.binding else { return nil }
                // The generation assigned under the record's lock: never read again once that lock is released.
                return Self.endAccessRecordingGeneration(vault, binding: binding, fence: accountFence,
                                                         endedAccounts: endedAccounts).generation
            },
            admitAccount: { memberTapped in
                // Not resolved yet: no account to hold back, and nothing stored is read before resolution.
                guard let binding = box.binding else {
                    return MatrixAccountAdmission(generation: 0, memberTapped: memberTapped)
                }
                return Self.admitAccount(vault, binding: binding, memberTapped: memberTapped, fence: accountFence,
                                         endedAccounts: endedAccounts)
            },
            admissionCurrent: { admission in
                guard let binding = box.binding else { return true }
                return endedAccounts.isCurrent(Self.accountKey(binding), admission)
            },
            onAccessEnded: { [weak self] endedGeneration in
                // The account whose access ended, read now: the cleanup that runs later clears only its copies.
                // Nothing was recorded (the sign-in ended): nothing to clean up.
                guard let binding = box.binding, let endedGeneration else { return }
                let account = binding.account, accountKey = Self.accountKey(binding)
                // `endedGeneration` is the one recorded under the record's lock, not read again here: a sibling's
                // recovery committed since then is newer, and its session stays.
                Task { @MainActor in
                    await self?.matrixAccessEnded(fence: accountFence, account: account, accountKey: accountKey,
                                                  endedGeneration: endedGeneration)
                }
            },
            onAccountRecovered: { admission, deviceId in
                // Only a stored new session, from the member's own tap, ends the ended state, and only when no
                // `403` was recorded since that tap was admitted.
                guard let binding = box.binding else { return nil }
                return endedAccounts.recovered(Self.accountKey(binding), admission: admission, deviceId: deviceId)
            },
            forgetEndedVault: { _, _, admission, accessToken in
                guard let binding = box.binding else { return false }
                return Self.removeStoredSessionOfUnkeptWrite(vault, binding: binding, admission: admission,
                                                             accessToken: accessToken, fence: accountFence,
                                                             endedAccounts: endedAccounts)
            },
            recoverySuperseded: { admission, deviceId, accessToken in
                // After a sign-out the sibling's session is wiped too: the losing session is always logged out.
                guard !accountFence.isInvalidated, let binding = box.binding else { return false }
                return endedAccounts.wasSupersededByRecovery(Self.accountKey(binding), admission: admission,
                                                             deviceId: deviceId, accessToken: accessToken)
            },
            beginDeviceLogout: { admission, deviceId, accessToken in
                // After a sign-out the sibling's session is wiped too: the logout runs, with nothing to reserve.
                guard !accountFence.isInvalidated, let binding = box.binding else { return MatrixDeviceLogoutLease() }
                // Under the vault lock: a sibling's seal on that device either finished (and recorded its row,
                // seen here) or has not checked yet (and is refused while the lease is held).
                return vault.synchronized {
                    endedAccounts.beginDeviceLogout(Self.accountKey(binding), deviceId: deviceId, admission: admission,
                                                    accessToken: accessToken)
                }
            },
            canStoreOnDevice: { admission, deviceId in
                // Asked under the vault lock, inside the seal's own check: a session issued before a device
                // logout finished is never stored onto that device.
                guard let binding = box.binding else { return true }
                return endedAccounts.canStoreOnDevice(Self.accountKey(binding), deviceId: deviceId, admission: admission)
            },
            confirmStored: { admission, accessToken in
                guard let binding = box.binding else { return true }
                return endedAccounts.confirmStoredSession(Self.accountKey(binding), admission: admission,
                                                          accessToken: accessToken)
            },
            restoredSessionUnkept: { accessToken in
                guard let binding = box.binding else { return false }
                return endedAccounts.isUnkeptStoredSession(Self.accountKey(binding), accessToken: accessToken)
            },
            markUnkept: { accessToken in
                guard let binding = box.binding else { return }
                endedAccounts.markUnkeptStoredSession(Self.accountKey(binding), accessToken: accessToken)
            },
            recordStored: { _, _, deviceId, accessToken, recovering in
                // Under the vault lock, in the seal's `onSaved`: the recovery, the slot's record and the unkept
                // mark of a row whose ended account did not recover, as one step of the record.
                guard let binding = box.binding else { return nil }
                return endedAccounts.recoverAndStoreSession(Self.accountKey(binding), slot: Self.vaultSlotKey(binding),
                                                            deviceId: deviceId, accessToken: accessToken,
                                                            recovering: recovering)
            },
            beginPresentation: { admission, lease in
                guard let binding = box.binding else { return true }
                return endedAccounts.beginPresentation(Self.accountKey(binding), admission: admission, lease: lease)
            },
            sessionFence: fence,
            authorityEpoch: { [workspaceAuthority] in workspaceAuthority.current },
            prepareSession: { [pusher = matrixPusher] (session: PersistedMatrixSession) async throws(MatrixClientFailure) in
                try fence.checkActive()
                if let pusher { try await roomClient.setPusher(pusher, session: session) }
                try fence.checkActive()
            },
            revalidateRecovery: { [enabled = matrixSessionExchange.isEnabled] (session: PersistedMatrixSession) async throws(MatrixClientFailure) in
                guard enabled else { return true }
                let result = await CoreTenantClient(requester: clients.requester).resolveTenant(organisationId: organisationId)
                try fence.checkActive()
                guard case let .tenant(tenant) = result,
                      tenant.serverName(matrixDomain: matrixDomain) == session.serverName else {
                    throw MatrixClientFailure.serviceUnavailable
                }
                guard MatrixSessionExchangeEndpoint.isExchangedDevice(session.deviceId) else { return true }
                return MatrixSessionExchangeEndpoint.validate(tenant.exchangeURL,
                    serverName: session.serverName)?.origin == session.homeserverOrigin
            }
        )
    }

    var loadedOrganisationIdForMultiSpace: String? {
        channels.loadedOrganisation?.id
    }

    func setPendingOrganisationSelection(id: String?, slug: String?) {
        pendingOrganisationSelection = (id, slug)
    }

    func applyOrganisationSelection(id: String?, slug: String?) {
        pendingOrganisationSelection = (id, slug)
        channels.selectOrganisation(id: id, slug: slug)
    }

    func enterSession(_ session: Session, subject: String?) {
        enter(session, subject: subject)
    }

    /// Synchronously invalidates workspace child fences & clears ALL issuer-bound in-memory state
    /// BEFORE publishing a replacement owner.
    func clearIssuerBoundStateBeforeOwnerPublish(
        rotatingSignInFence: Bool,
        preservingPendingDeepLink: Bool = false
    ) {
        if rotatingSignInFence { rotateSignInFence() }
        _ = rotateSessionFence(preservingPendingDeepLink: preservingPendingDeepLink)
        workspaceMatrixStart?.task.cancel()
        workspaceMatrixStart = nil
        workspaceMatrixTransport = nil
        activeMatrixTransport = nil
        activeMatrixSession = nil
        resolvedTenantSlug = nil
        activeVaultOrganisationId = nil
        registeredPushDeviceId = nil
        loadedWorkspaceKey = nil
        coreChannelRoomRegistry.clear()
        observedChannelRoomIds.removeAll()
        reportMembershipId = nil
        resetReportSenderResolution()
        closeChannel()
        confidentialBoundaryTracker.clear()
        proximityRadioSession.statusNote = ""
        resetProximity()
        resetParityControllers(clearPendingIncoming: !preservingPendingDeepLink)
        router.reset(clearPending: !preservingPendingDeepLink)
    }

    private func enter(_ session: Session, subject: String?) {
        workspaceSignOutNotice = nil
        if defaults.string(forKey: Self.explicitRetirementKey) != nil {
            // The realm service has committed the replacement grant after taking ownership of the old one.
            realmOnlySignOutID = nil
            defaults.removeObject(forKey: Self.explicitRetirementKey)
            updateSignOutFinishing()
        }
        // This install's vault is in use from now on: a cleared first-launch marker is never a reinstall.
        defaults.set(true, forKey: Self.vaultInstalledDefaultsKey)
        rotateSignInFence()
        vaultIssuer = session.issuer
        vaultSubject = subject
        activeVaultOrganisationId = nil
        activeMatrixSession = nil
        coreChannelRoomRegistry.clear()
        sessionEpoch.advance()
        // A new session never starts with failed sends, whatever path ended the previous one, and nothing of the
        // previous one can write into it: its fence rotates, which releases the previous store for good and
        // invalidates every conversation opened under it.
        rotateSessionFence()
        let clients = coreClients(for: session)
        let rawSelection = pendingOrganisationSelection
        let selectionId = rawSelection.id.flatMap { isWorkspaceTombstoned($0, issuer: session.issuer) ? nil : $0 }
        let exclusionCheck: @MainActor (String) -> Bool = { [weak self] orgId in
            self?.isWorkspaceTombstoned(orgId, issuer: session.issuer) ?? false
        }
        core = clients
        if let clients {
            channels.enter(realm: session.realm,
                requester: clients.requester,
                preferredOrganisationId: selectionId,
                preferredSlug: selectionId == nil && rawSelection.id != nil ? nil : rawSelection.slug,
                fetchMember: { await clients.me.fetch() },
                fetchWorkspace: fetchWorkspace ?? { await clients.workspace.fetch(organisationId: $0) },
                isOrganisationExcluded: exclusionCheck)
        } else {
            channels.enter(realm: session.realm,
                requester: nil,
                preferredOrganisationId: selectionId,
                preferredSlug: selectionId == nil && rawSelection.id != nil ? nil : rawSelection.slug,
                isOrganisationExcluded: exclusionCheck)
        }
        phase = .signedIn(session)
        noticeKey = nil
        updateSignOutFinishing()
        if signOutFinishing { retrySignOut() }
        pushCoordinator.reconcileIfAuthorized { [weak self] in self?.currentPushOwnerContext() }
        consumePendingPushTap()
    }

    /// One requester per accepted session, reused by both readers. No latest-only MemberLoader filter upstream.
    /// Bound to the exact owner generation in multi-issuer mode so a queued old-space requester can
    /// never receive another issuer's token or end a fresh issuer's grant.
    private func coreClients(for session: Session) -> CoreClients? {
        guard let service, let origin = configuration.coreApiOrigin,
              let requester = try? requesterFactory(origin, AppConfiguration.loopback, service) else { return nil }
        if let owner = service.currentOwnerGenerationSnapshot() {
            requester.bindTokens(OwnerBoundAccessTokenProvider(service: service, owner: owner, issuer: session.issuer))
        }
        return CoreClients(session: session, requester: requester, me: CoreMeClient(requester: requester),
                           workspace: CoreWorkspaceClient(requester: requester),
                           pushWakeup: PushWakeupCoordinator(requester: requester))
    }

    /// The front-most view controller of the active window, for the browser sheet.
    private static func presentingViewController() -> UIViewController? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let active = scenes.filter { $0.activationState == .foregroundActive }
        let window = (active.isEmpty ? scenes : active).flatMap(\.windows).first(where: \.isKeyWindow)
        var top = window?.rootViewController
        while let presented = top?.presentedViewController { top = presented }
        return top
    }
}

/// A count of the App's signed-in sessions, shared with listeners that run off the main actor.
private final class SessionEpoch: @unchecked Sendable {
    private let lock = NSLock()
    private var value: UInt64 = 0

    var current: UInt64 {
        lock.lock()
        defer { lock.unlock() }
        return value
    }

    func advance() {
        lock.lock()
        defer { lock.unlock() }
        value &+= 1
    }
}

/// A continuation resumed once, by whichever of its callers comes first; a resume before the continuation is
/// installed is kept for it.
private final class ResumeOnce: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<String?, Never>?
    private var early: String??
    private var resumed = false

    func install(_ continuation: CheckedContinuation<String?, Never>) {
        let pending: String?? = lock.withLock {
            if let early { return early }
            self.continuation = continuation
            return nil
        }
        if let pending { continuation.resume(returning: pending) }
    }

    func resume(_ value: String?) {
        let target: CheckedContinuation<String?, Never>? = lock.withLock {
            guard !resumed else { return nil }
            resumed = true
            guard let continuation else { early = .some(value); return nil }
            self.continuation = nil
            return continuation
        }
        target?.resume(returning: value)
    }
}

/// Late-bound main-actor router allowing `AppSessionModel.voiceCallSession` to be initialized as a
/// non-optional `let` property while delegating production token grants to `[weak self]`.
@MainActor
private final class VoiceGrantRouter {
    var handler: (@MainActor (VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant)?

    func requestGrant(for target: VoiceCallTarget) async throws(RoomAccessProblem) -> RoomGrant {
        guard let handler else { throw .unavailable }
        return try await handler(target)
    }
}
