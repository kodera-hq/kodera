import SwiftUI
import KoderaAuth
import KoderaClient

@MainActor
final class OrganisationEntryModel: ObservableObject {
    /// Which one-tap Community action is in flight, so only that button shows progress.
    enum QuickEntryIntent: Equatable {
        case enter
        case create

        var prompt: AuthPrompt? {
            switch self {
            case .enter: nil
            case .create: .create
            }
        }
    }

    /// Every button that starts a sign-in attempt. A workspace attempt keeps the organisation it signs in to,
    /// so its busy button and Cancel never depend on what the form shows.
    enum StartButton: Equatable {
        case community(QuickEntryIntent)
        case organisation(AnonymousOrganisationMetadata)
        case development

        /// Started from inside "Join another workspace".
        var isInOtherWorkspace: Bool {
            switch self {
            case .community: false
            case .organisation, .development: true
            }
        }
    }

    @Published private(set) var organisationSlug = ""
    @Published private(set) var state: AnonymousDiscoveryState = .editing
    /// The one-tap Community entry runs beside the manual form: its progress and failure never
    /// overwrite what the member typed under "Join another workspace".
    @Published private(set) var quickEntryBusy = false
    @Published private(set) var quickEntryErrorKey: String? = nil
    /// The attempt this screen started, from the tap until it has fully returned (a cancelled one included).
    /// While it is set, the form is locked: no search, no edit, no selection, and the disclosure holding a
    /// workspace attempt stays open, so its busy button and Cancel stay visible and reachable.
    @Published private(set) var attempt: StartButton?
    @Published private(set) var isOtherWorkspaceExpanded = false
    /// The canonical slug of the public Community organisation. A slug, not an origin: discovery
    /// still resolves its realm and issuer, and admits that issuer against the configured origins.
    static let communitySlug = "community"
    private let configuration: AppConfiguration
    private var stateMachine = DiscoveryState()
    private var client: CoreDiscoveryClient?
    /// The manual search in flight. Readable by tests, which wait for its whole run.
    private(set) var lookupTask: Task<Void, Never>?
    private var currentTicket: DiscoveryTicket?
    private var closeTask: Task<Void, Never>?
    /// The Community lookup in flight. Readable by tests, which wait for its whole run.
    private(set) var quickEntryTask: Task<Void, Never>?
    private var isActive = false
    typealias CommunityLookup = @Sendable (String) async -> AnonymousDiscoveryOutcome
    typealias SearchLookup = @Sendable (DiscoveryQuery) async -> AnonymousDiscoveryOutcome
    /// Tests replace the Community lookup; production asks the discovery client.
    private let communityLookup: CommunityLookup?
    /// Tests replace the manual search; production asks the discovery client.
    private let searchLookup: SearchLookup?

    init(configuration: AppConfiguration, communityLookup: CommunityLookup? = nil,
         searchLookup: SearchLookup? = nil) {
        self.configuration = configuration
        self.communityLookup = communityLookup
        self.searchLookup = searchLookup
        if configuration.discoveryConfiguration == nil { present(.notConfigured) }
    }

    deinit {
        lookupTask?.cancel()
        quickEntryTask?.cancel()
    }

    var isLoading: Bool { if case .loading = state { true } else { false } }
    var canLookup: Bool {
        isActive && client != nil && !isLoading && !isLocked && normalizedQuery != nil
    }
    /// An attempt runs or a cancelled one returns: the form takes no input.
    var isLocked: Bool { attempt != nil }
    /// The organisation the workspace sign-in button is for: the running attempt's while one runs, whatever
    /// the form shows (backgrounding resets the form); otherwise the one the search selected.
    var signInOrganisation: AnonymousOrganisationMetadata? {
        if case let .organisation(organisation)? = attempt { return organisation }
        return selected
    }
    /// The disclosure binds through this key path, for the same reason as `slugInput`. It does not close while
    /// it holds the running attempt's busy button and Cancel.
    var otherWorkspaceExpandedInput: Bool {
        get { isOtherWorkspaceExpanded }
        set {
            if !newValue, attempt?.isInOtherWorkspace == true {
                objectWillChange.send()
                return
            }
            isOtherWorkspaceExpanded = newValue
        }
    }
    /// What the typed text resolves to: a pasted workspace address becomes its slug, an email stays an email.
    var normalizedQuery: DiscoveryQuery? { Self.normalizedQuery(from: organisationSlug) }
    /// The slug a pasted address resolves to, shown only when it differs from what was typed.
    var resolvedSlugPreview: String? {
        guard case let .slug(slug)? = normalizedQuery, slug != organisationSlug else { return nil }
        return slug
    }
    var candidates: [AnonymousOrganisationMetadata] {
        if case let .choosing(values) = state { values } else { [] }
    }
    var selected: AnonymousOrganisationMetadata? {
        if case let .selected(value) = state { value } else { nil }
    }
    /// The typed entry state: no organisation found, try again later, network error, several candidates.
    var presentation: DiscoveryPresentation { DiscoveryPresentation(state) }
    var titleKey: String {
        switch presentation {
        case .ready: "discovery.status_ready"
        case .searching: "discovery.status_loading"
        case .noOrganisation: "discovery.status_no_match"
        case .severalCandidates: "discovery.status_choose"
        case .found: "discovery.status_selected"
        case .cancelled: "discovery.status_cancelled"
        case .tryAgainLater: "discovery.status_try_later"
        case .networkError: "discovery.status_network"
        case .serviceUnavailable, .requestRefused, .invalidResponse, .invalidInput, .notConfigured:
            "discovery.status_unavailable"
        }
    }
    var messageKey: String { Self.messageKey(for: presentation) }
    /// The manual search ended without an organisation to sign in to: shown under the field, as an error.
    var isSearchFailure: Bool { Self.isFailure(presentation) }

    static func isFailure(_ presentation: DiscoveryPresentation) -> Bool {
        switch presentation {
        case .ready, .searching, .cancelled, .found, .severalCandidates: false
        case .noOrganisation, .tryAgainLater, .networkError, .serviceUnavailable, .requestRefused, .invalidResponse,
             .invalidInput, .notConfigured: true
        }
    }

    static func messageKey(for presentation: DiscoveryPresentation) -> String {
        switch presentation {
        case .ready: "discovery.ready"
        case .searching: "discovery.loading"
        case .noOrganisation: "discovery.no_match"
        case .severalCandidates: "discovery.choose"
        case .found: "discovery.selected_explanation"
        case .cancelled: "discovery.cancelled"
        // A quota answer is never retried by the app: the member searches again later.
        case .tryAgainLater: "discovery.rate_limited"
        case let .networkError(reason):
            switch reason {
            case .timeout: "discovery.timeout"
            case .offline: "discovery.offline"
            case .tls, .authenticationChallenge, .other: "discovery.connection_unavailable"
            }
        case .serviceUnavailable: "discovery.service_unavailable"
        case .requestRefused: "discovery.request_refused"
        case .invalidResponse: "discovery.invalid_response"
        case .invalidInput: "discovery.input_rules"
        case .notConfigured: "discovery.unavailable"
        }
    }

    /// Normalises what a member types or pastes into one discovery query, locally and without parsing a URL:
    /// - text holding `@` is an email (trimmed); Core matches its domain against verified organisation domains;
    /// - anything else is lowercased, stripped of a scheme, path and port, and a workspace host
    ///   (`atelier.kodera.io`, `www.atelier.example`) is reduced to its first label.
    /// The result must still be a canonical slug or an approved-looking email, or there is nothing to send.
    static func normalizedQuery(from raw: String) -> DiscoveryQuery? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        // A scheme ends in ":" before its double slash; splitting on "/" drops both the scheme and any path.
        // Only treat the input as a pasted workspace URL/path when the first host segment carries a dot before "@".
        let components = trimmed.lowercased().split(separator: "/", omittingEmptySubsequences: true)
        if trimmed.contains("/"),
           let host = components.first(where: { !$0.hasSuffix(":") }),
           !host.contains("@") {
            let hostWithoutPort = host.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false).first ?? host
            var labels = hostWithoutPort.split(separator: ".", omittingEmptySubsequences: false)
            let isDnsLabel: (Substring) -> Bool = { label in
                !label.isEmpty && label.utf8.allSatisfy { (97...122).contains($0) || (48...57).contains($0) || $0 == 45 }
            }
            if labels.count >= 2, labels.allSatisfy(isDnsLabel) {
                if labels.first == "www" { labels.removeFirst() }
                guard let first = labels.first else { return nil }
                let slug = String(first)
                return canonicalSlug(slug) ? .slug(slug) : nil
            }
        }
        if trimmed.contains("@") {
            return plausibleEmail(trimmed) ? .email(trimmed) : nil
        }
        guard let host = components.first(where: { !$0.hasSuffix(":") }) else { return nil }
        let hostWithoutPort = host.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false).first ?? host
        var labels = hostWithoutPort.split(separator: ".", omittingEmptySubsequences: true)
        if labels.count > 1, labels.first == "www" { labels.removeFirst() }
        guard let first = labels.first else { return nil }
        let slug = String(first)
        return canonicalSlug(slug) ? .slug(slug) : nil
    }

    /// The bounds Core applies to `RealmDiscoveryRequest.slug`; the client re-checks before sending.
    static func canonicalSlug(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        let alphanumeric: (UInt8) -> Bool = { (48...57).contains($0) || (97...122).contains($0) }
        guard (5...20).contains(bytes.count), let first = bytes.first, let last = bytes.last,
              alphanumeric(first), alphanumeric(last) else { return false }
        return bytes.allSatisfy { alphanumeric($0) || $0 == 45 }
    }

    /// A cheap shape check so the Search button reflects what will be sent; the discovery client applies
    /// Core's exact email grammar and answers `invalidInput` for anything it refuses.
    private static func plausibleEmail(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        guard (3...254).contains(bytes.count), bytes.allSatisfy({ $0 > 32 && $0 < 127 }) else { return false }
        let parts = value.split(separator: "@", omittingEmptySubsequences: false)
        guard parts.count == 2, (1...64).contains(parts[0].utf8.count) else { return false }
        let domain = parts[1].split(separator: ".", omittingEmptySubsequences: false)
        return domain.count >= 2 && domain.allSatisfy { !$0.isEmpty }
    }

    func activate() {
        isActive = true
        guard configuration.discoveryConfiguration != nil else { present(.notConfigured); return }
        if closeTask == nil { prepareClient() }
    }

    func deactivate() {
        isActive = false
        cancelWork()
        cancelQuickEntry()
        stateMachine.reset()
        publish()
        guard closeTask == nil, let retired = client else { return }
        client = nil
        closeTask = Task { [weak self] in
            await retired.close()
            guard let self else { return }
            self.closeTask = nil
            if self.isActive { self.prepareClient() }
        }
    }

    /// The text field binds through this key path. A `Binding(get:set:)` closure would be
    /// converted to SwiftUI's `@isolated(any) @Sendable` setter, and Swift 6.3 (Xcode 26.6)
    /// crashes in IRGen on that thunk. Writing it is exactly `updateSlug`.
    var slugInput: String {
        get { organisationSlug }
        set { updateSlug(newValue) }
    }

    func updateSlug(_ value: String) {
        guard value != organisationSlug, !isLocked else { return }
        cancelWork()
        organisationSlug = value
        stateMachine.reset()
        publish()
        if configuration.discoveryConfiguration == nil { present(.notConfigured) }
    }

    func lookup() {
        guard isActive, let client else { present(.notConfigured); return }
        guard !isLoading, !isLocked else { return }
        guard let query = normalizedQuery else { present(.invalidInput); return }
        cancelWork()
        let ticket = stateMachine.begin()
        currentTicket = ticket
        publish()
        let search = searchLookup ?? { [client] query in await client.discover(query) }
        lookupTask = Task { [weak self] in
            let outcome = await search(query)
            guard let self, !Task.isCancelled, self.isActive, self.currentTicket == ticket else { return }
            self.currentTicket = nil
            self.stateMachine.receive(outcome, for: ticket)
            self.publish()
            self.lookupTask = nil
        }
    }

    /// One tap into the public Community organisation: discovers `community`, and hands the admitted
    /// organisation (with the requested prompt, `.create` for registration) to `onVerified` to start sign-in.
    /// A Community organisation already found by the form is used as is, without a second request.
    func startCommunityAccess(
        prompt: AuthPrompt? = nil,
        onVerified: @escaping @MainActor (AnonymousOrganisationMetadata, AuthPrompt?) -> Void
    ) {
        guard !quickEntryBusy else { return }
        quickEntryErrorKey = nil
        if let known = Self.communityOrganisation(in: state) {
            onVerified(known, prompt)
            return
        }
        guard isActive, let client else {
            quickEntryErrorKey = Self.messageKey(for: .notConfigured)
            return
        }
        quickEntryBusy = true
        let lookup = communityLookup ?? { [client] slug in await client.discover(slug: slug) }
        quickEntryTask = Task { [weak self] in
            let outcome = await lookup(Self.communitySlug)
            // A cancelled lookup's answer never reaches `onVerified`: the attempt never reached sign-in.
            guard let self, !Task.isCancelled, self.isActive else { return }
            self.quickEntryTask = nil
            self.quickEntryBusy = false
            switch Self.communityResolution(outcome) {
            case let .verified(organisation): onVerified(organisation, prompt)
            case let .failed(key): self.quickEntryErrorKey = key
            case .cancelled: break
            }
        }
    }

    /// A start button was tapped: the attempt is recorded, a manual search still running is stopped (search
    /// and sign-in never run together, so the screen shows one indicator and one Cancel), and the last
    /// Community failure goes.
    func beginAttempt(_ button: StartButton) {
        if isLoading { cancelLookup() }
        quickEntryErrorKey = nil
        if button.isInOtherWorkspace { isOtherWorkspaceExpanded = true }
        attempt = button
    }

    /// The attempt has fully returned, or never started: the form takes input again.
    func endAttempt() {
        attempt = nil
    }

    func cancelQuickEntry() {
        quickEntryTask?.cancel()
        quickEntryTask = nil
        quickEntryBusy = false
    }

    /// A new attempt starts elsewhere on the screen: the last Community failure goes.
    func clearQuickEntryError() {
        quickEntryErrorKey = nil
    }

    enum CommunityResolution: Equatable {
        case verified(AnonymousOrganisationMetadata)
        case failed(String)
        case cancelled
    }

    /// Only the organisation whose canonical slug is `community` is accepted: a lookup answering with
    /// another organisation, or none, is reported rather than signed into.
    static func communityResolution(_ outcome: AnonymousDiscoveryOutcome) -> CommunityResolution {
        switch outcome {
        case let .result(.single(organisation)):
            organisation.organisationSlug == communitySlug
                ? .verified(organisation) : .failed(messageKey(for: .noOrganisation))
        case let .result(.multiple(organisations)):
            organisations.first { $0.organisationSlug == communitySlug }
                .map(CommunityResolution.verified) ?? .failed(messageKey(for: .noOrganisation))
        case .result(.noMatch):
            .failed(messageKey(for: .noOrganisation))
        case let .failure(failure):
            .failed(messageKey(for: DiscoveryPresentation(.unavailable(failure))))
        case .cancelled:
            .cancelled
        }
    }

    private static func communityOrganisation(in state: AnonymousDiscoveryState) -> AnonymousOrganisationMetadata? {
        switch state {
        case let .selected(organisation) where organisation.organisationSlug == communitySlug: organisation
        case let .choosing(organisations): organisations.first { $0.organisationSlug == communitySlug }
        default: nil
        }
    }

    func cancelLookup() {
        cancelWork()
        stateMachine.cancel()
        publish()
    }

    func select(organisationId: String) {
        guard !isLocked else { return }
        do { try stateMachine.select(organisationId: organisationId); publish() }
        catch { present(.protocolViolation) }
    }

    func reset() {
        guard !isLocked else { return }
        cancelWork()
        organisationSlug = ""
        stateMachine.reset()
        publish()
        if configuration.discoveryConfiguration == nil { present(.notConfigured) }
    }

    private func prepareClient() {
        guard client == nil, let profile = configuration.discoveryConfiguration else { return }
        client = CoreDiscoveryClient(configuration: profile)
        // Publish readiness of this local form, never service reachability or identity.
        stateMachine.reset()
        publish()
    }
    private func cancelWork() {
        lookupTask?.cancel()
        lookupTask = nil
        currentTicket = nil
    }
    private func publish() { state = stateMachine.value }
    private func present(_ failure: DiscoveryFailure) {
        cancelWork()
        let ticket = stateMachine.begin()
        stateMachine.receive(.failure(failure), for: ticket)
        publish()
    }
}
