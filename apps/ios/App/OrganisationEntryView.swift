import SwiftUI
import UIKit
import KoderaAuth
import KoderaClient

@MainActor
struct OrganisationEntryView: View {
    typealias QuickEntryIntent = OrganisationEntryModel.QuickEntryIntent
    typealias StartButton = OrganisationEntryModel.StartButton

    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.kodera) private var kodera
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @ObservedObject var session: AppSessionModel
    @ObservedObject private var router: AppRouter
    @StateObject private var model: OrganisationEntryModel
    @FocusState private var isOrganisationFocused: Bool
    @State private var heroVisible = false

    /// Scroll targets: the field and its Search action are kept above the keyboard together.
    private enum ScrollTarget: Hashable {
        case searchActions
    }

    init(session: AppSessionModel) {
        self.session = session
        self.router = session.router
        _model = StateObject(wrappedValue: OrganisationEntryModel(configuration: session.configuration))
    }

    private func prefillJoinLink() {
        guard !model.isLocked, let slug = router.consumePendingJoinSlug() else { return }
        model.otherWorkspaceExpandedInput = true
        model.slugInput = slug
    }

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    /// The hero's entrance; none at all when the member asked for reduced motion.
    static func entranceAnimation(reduceMotion: Bool) -> Animation? {
        guard !reduceMotion else { return nil }
        return .spring(
            response: KoderaTokens.Motion.gentle.response,
            dampingFraction: KoderaTokens.Motion.gentle.dampingRatio
        )
    }

    /// At the accessibility text sizes a button's label gets the full width: its icon sits above it, and
    /// Search and Clear stack, so no word is ever cut in two.
    static func stacksControls(at size: DynamicTypeSize) -> Bool { size.isAccessibilitySize }

    private var controlsStacked: Bool { Self.stacksControls(at: dynamicTypeSize) }

    /// Expanding "Join another workspace"; none at all when the member asked for reduced motion.
    static func disclosureAnimation(reduceMotion: Bool) -> Animation? {
        guard !reduceMotion else { return nil }
        return .spring(
            response: KoderaTokens.Motion.snappy.response,
            dampingFraction: KoderaTokens.Motion.snappy.dampingRatio
        )
    }

    var body: some View {
        NavigationStack {
            ScrollViewReader { proxy in
                ScrollView {
                    contents
                }
                .scrollDismissesKeyboard(.interactively)
                .onChange(of: isOrganisationFocused) { focused in
                    if focused { keepSearchVisible(proxy) }
                }
                .onChange(of: model.organisationSlug) { _ in
                    if isOrganisationFocused { keepSearchVisible(proxy) }
                }
                .onReceive(NotificationCenter.default.publisher(for: UIResponder.keyboardDidShowNotification)) { _ in
                    if isOrganisationFocused { keepSearchVisible(proxy) }
                }
            }
            .safeAreaInset(edge: .top) {
                VStack(spacing: KoderaTokens.Space.s2) {
                    SignOutFinishingBanner(session: session)
                    if let key = router.deepLinkNoticeKey {
                        KBanner(NSLocalizedString(key, comment: ""), tone: .info,
                                actionLabel: Text("kit.sheet.close"),
                                announcesOnAppear: true,
                                onAction: router.dismissDeepLinkNotice)
                    }
                }
            }
            .background(palette.page.ignoresSafeArea())
            .tint(palette.action)
            .toolbar(.hidden, for: .navigationBar)
        }
        .onAppear {
            model.activate()
            prefillJoinLink()
            revealHero()
        }
        .onChange(of: router.pendingDeepLink) { _ in prefillJoinLink() }
        .onDisappear { model.deactivate() }
        .onChange(of: scenePhase) { phase in
            if phase == .background { model.deactivate() }
            else if phase == .active { model.activate() }
        }
        .onChange(of: model.state) { _ in
            // Announced once per result; typing back to the empty form says nothing.
            guard model.presentation != .ready else { return }
            UIAccessibility.post(notification: .announcement,
                argument: NSLocalizedString(model.messageKey, comment: "Discovery status"))
        }
        .onChange(of: model.quickEntryErrorKey) { key in
            guard let key else { return }
            UIAccessibility.post(notification: .announcement,
                argument: NSLocalizedString(key, comment: "Community entry status"))
        }
        .onChange(of: session.noticeKey) { notice in
            guard let notice else { return }
            UIAccessibility.post(notification: .announcement,
                argument: NSLocalizedString(notice, comment: "Sign-in status"))
        }
        // The attempt is over once the lookup, the sign-in and a cancelled attempt's return have all ended.
        .onChange(of: model.quickEntryBusy) { _ in endAttemptIfReturned() }
        .onChange(of: session.phase) { _ in endAttemptIfReturned() }
        .onChange(of: session.isCancelledSignInReturning) { _ in endAttemptIfReturned() }
        .onChange(of: model.isOtherWorkspaceExpanded) { expanded in
            guard expanded, !model.isLocked else { return }
            // The field exists once the disclosure has laid it out; focusing it brings up the keyboard,
            // and the scroll above keeps the field and Search over it.
            Task { @MainActor in
                try? await Task.sleep(for: .milliseconds(350))
                if model.isOtherWorkspaceExpanded && !model.isLocked { isOrganisationFocused = true }
            }
        }
    }

    /// Scrolls the field's Search action, and so the field above it, over the keyboard.
    private func keepSearchVisible(_ proxy: ScrollViewProxy) {
        let animation = Self.disclosureAnimation(reduceMotion: reduceMotion)
        withAnimation(animation) { proxy.scrollTo(ScrollTarget.searchActions, anchor: .bottom) }
    }

    private var contents: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s8) {
            hero
            communityCard
            otherWorkspaceSection
        }
        .font(NativeTypography.body)
        .foregroundStyle(palette.ink)
        .frame(maxWidth: KoderaTokens.Space.shellDocumentMinWidth)
        .padding(.horizontal, KoderaTokens.Space.s6)
        .padding(.vertical, KoderaTokens.Space.s8)
        .frame(maxWidth: .infinity)
    }

    // MARK: Hero

    private var hero: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
            emblem
            Text("brand.name")
                .font(NativeTypography.wordmark)
                .foregroundStyle(palette.action)
                .accessibilityAddTraits(.isHeader)
            Text("welcome.title")
                .font(NativeTypography.title)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader)
            Text("welcome.description")
                .foregroundStyle(palette.ink2)
                .fixedSize(horizontal: false, vertical: true)
        }
        .opacity(heroVisible || reduceMotion ? 1 : 0)
        .offset(y: heroVisible || reduceMotion ? 0 : KoderaTokens.Space.s4)
    }

    private var emblem: some View {
        KoderaMonogram()
            .fill(palette.ink)
            .padding(KoderaTokens.Space.s4)
            .frame(width: KoderaTokens.Space.s12 + KoderaTokens.Space.s4,
                   height: KoderaTokens.Space.s12 + KoderaTokens.Space.s4)
            .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg))
            .overlay(
                RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg)
                    .strokeBorder(palette.border)
            )
            .scaleEffect(heroVisible || reduceMotion ? 1 : 0.86)
            .accessibilityHidden(true)
    }

    private func revealHero() {
        guard !heroVisible else { return }
        if let animation = Self.entranceAnimation(reduceMotion: reduceMotion) {
            withAnimation(animation) { heroVisible = true }
        } else {
            heroVisible = true
        }
    }

    // MARK: One-tap Community

    private var isSigningIn: Bool { session.phase == .signingIn }
    /// An attempt runs: the Community lookup, then the service's sign-in.
    private var isAttemptRunning: Bool { model.quickEntryBusy || isSigningIn }
    /// Start buttons are disabled, never hidden, while an attempt runs or a cancelled one returns.
    private var canStartAttempt: Bool { session.canSignIn && !isAttemptRunning }

    private func isBusy(_ button: StartButton) -> Bool { model.attempt == button && isAttemptRunning }

    private func endAttemptIfReturned() {
        guard model.attempt != nil, !isAttemptRunning, !session.isCancelledSignInReturning else { return }
        model.endAttempt()
    }

    private var communityIconTile: some View {
        Image(systemName: "person.3.sequence")
            .font(NativeTypography.heading)
            .dynamicTypeSize(...DynamicTypeSize.large)
            .foregroundStyle(palette.accentInk)
            .frame(width: KoderaTokens.Space.s10, height: KoderaTokens.Space.s10)
            .background(palette.accentSoft, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
            .accessibilityHidden(true)
    }

    private var communityTitleBlock: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
            Text("welcome.community_title")
                .font(NativeTypography.heading)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader)
            Text("welcome.community_subtitle")
                .font(NativeTypography.caption)
                .foregroundStyle(palette.ink2)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    private var communityCard: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
            if controlsStacked {
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
                    communityIconTile
                    communityTitleBlock
                }
            } else {
                HStack(alignment: .top, spacing: KoderaTokens.Space.s3) {
                    communityIconTile
                    communityTitleBlock
                }
            }
            quickEntryButton(.enter)
            if isBusy(.community(.enter)) { cancelSignInButton }
            quickEntryButton(.create)
            if isBusy(.community(.create)) { cancelSignInButton }
            noticeArea
            if session.configuration.signIn == nil {
                Text("login.unavailable")
                    .font(NativeTypography.caption)
                    .foregroundStyle(palette.ink3)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .padding(KoderaTokens.Space.s5)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg))
        .overlay(
            RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg)
                .strokeBorder(palette.borderSoft)
        )
    }

    @ViewBuilder
    private func quickEntryButton(_ intent: QuickEntryIntent) -> some View {
        let inFlight = isBusy(.community(intent))
        let title: LocalizedStringKey = intent == .enter ? "welcome.community_enter" : "welcome.community_create"
        let hint: LocalizedStringKey = intent == .enter ? "welcome.community_enter_hint" : "welcome.community_create_hint"
        Button {
            startQuickEntry(intent)
        } label: {
            startButtonLabel(inFlight: inFlight, title: title,
                             systemImage: intent == .enter ? "arrow.right.circle" : "person.crop.circle.badge.plus")
        }
        .buttonStyle(StartButtonStyle(kind: intent == .enter ? .prominent : .secondary,
                                      phase: startPhase(inFlight: inFlight), palette: palette))
        .disabled(!canStartAttempt)
        .accessibilityLabel(Text(inFlight ? "signin.in_progress" : title))
        .accessibilityHint(inFlight ? Text(verbatim: "") : Text(hint))
    }

    private func startPhase(inFlight: Bool) -> StartButtonStyle.Phase {
        inFlight ? .busy : (canStartAttempt ? .ready : .waiting)
    }

    /// A start button's content: while busy, the attempt's one progress indicator (silent, the label says it)
    /// and "Signing in…". Its colours come from `StartButtonStyle`.
    private func startButtonLabel(inFlight: Bool, title: LocalizedStringKey, systemImage: String?) -> some View {
        let layout = controlsStacked
            ? AnyLayout(VStackLayout(spacing: KoderaTokens.Space.s2))
            : AnyLayout(HStackLayout(spacing: KoderaTokens.Space.s2))
        return layout {
            if inFlight {
                ProgressView()
                    .progressViewStyle(.circular)
                    .accessibilityHidden(true)
                Text("signin.in_progress")
            } else {
                if let systemImage {
                    Image(systemName: systemImage).accessibilityHidden(true)
                }
                Text(title)
            }
        }
        .font(NativeTypography.emphasis)
        .multilineTextAlignment(.center)
        .fixedSize(horizontal: false, vertical: true)
        .padding(.vertical, KoderaTokens.Space.s2)
        .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s12)
        .contentShape(Rectangle())
    }

    /// Under the busy button. During the Community lookup it stops the lookup, which never reached sign-in;
    /// afterwards it asks the sign-in service, and stays disabled until the service answers.
    private var cancelSignInButton: some View {
        Button(action: cancelAttempt) {
            Text("signin.cancel")
                .font(NativeTypography.emphasis)
                .foregroundStyle(palette.ink2)
                .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s12)
                .contentShape(Rectangle())
        }
        .buttonStyle(.borderless)
        .disabled(isSigningIn && !session.canCancelSignIn)
        .accessibilityLabel(Text("signin.cancel"))
        .accessibilityHint(Text("signin.cancel_hint"))
    }

    private func cancelAttempt() {
        if model.quickEntryBusy {
            model.cancelQuickEntry()
            model.endAttempt()
            session.noteLookupCancelled()
        } else {
            session.cancelSignIn()
        }
    }

    /// The screen's one notice, directly under the start buttons. Errors use the error style; a cancel and
    /// an ended session are neutral.
    @ViewBuilder
    private var noticeArea: some View {
        if let key = model.quickEntryErrorKey ?? session.noticeKey {
            if Self.isNeutralNotice(key) {
                Text(LocalizedStringKey(key))
                    .font(NativeTypography.caption)
                    .foregroundStyle(palette.ink2)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .fixedSize(horizontal: false, vertical: true)
            } else {
                errorText(key)
            }
        }
    }

    static func isNeutralNotice(_ key: String) -> Bool {
        key == "signin.cancelled" || key == "session.ended"
    }

    private func errorText(_ key: String) -> some View {
        Label(LocalizedStringKey(key), systemImage: "exclamationmark.triangle")
            .font(NativeTypography.caption)
            .foregroundStyle(palette.badInk)
            .padding(KoderaTokens.Space.s3)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(palette.badSoft, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
            .fixedSize(horizontal: false, vertical: true)
    }

    /// Any new attempt starts with no notice from the last one, and stops a manual search still running.
    /// "Signing in…" is announced only once the attempt has actually started; one that failed at once
    /// announces its notice instead.
    private func runAttempt(_ button: StartButton, _ start: () -> Void) {
        isOrganisationFocused = false
        session.clearNotice()
        model.beginAttempt(button)
        start()
        if isAttemptRunning {
            UIAccessibility.post(notification: .announcement,
                argument: NSLocalizedString("signin.in_progress", comment: "Sign-in status"))
        } else {
            model.endAttempt()
        }
    }

    private func startQuickEntry(_ intent: QuickEntryIntent) {
        let session = session
        runAttempt(.community(intent)) {
            model.startCommunityAccess(prompt: intent.prompt) { organisation, prompt in
                session.signIn(
                    issuer: organisation.issuer,
                    organisationId: organisation.organisationId,
                    organisationSlug: organisation.organisationSlug,
                    prompt: prompt
                )
            }
        }
    }

    // MARK: Another workspace

    private var otherWorkspaceSection: some View {
        DisclosureGroup(isExpanded: $model.otherWorkspaceExpandedInput) {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s5) {
                organisationForm
                availability
                selectedSignIn
            }
            .padding(.top, KoderaTokens.Space.s4)
        } label: {
            Label("welcome.other_workspace", systemImage: "building.2")
                .font(NativeTypography.emphasis)
                .foregroundStyle(palette.ink)
        }
        .accessibilityHint(Text("welcome.other_workspace_hint"))
        .transaction { transaction in
            if reduceMotion { transaction.animation = nil }
        }
        .padding(KoderaTokens.Space.s5)
        .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg))
        .overlay(
            RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg)
                .strokeBorder(palette.borderSoft)
        )
    }

    private var organisationForm: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
                Text("organisation.label")
                    .font(NativeTypography.emphasis)
                TextField("organisation.placeholder", text: $model.slugInput)
                    .font(NativeTypography.body)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .keyboardType(.emailAddress)
                    .submitLabel(.search)
                    .focused($isOrganisationFocused)
                    .onSubmit {
                        if model.canLookup { isOrganisationFocused = false }
                        search()
                    }
                    .padding(KoderaTokens.Space.s3)
                    .frame(minHeight: KoderaTokens.Space.s12)
                    .background(palette.sunken, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
                    .overlay(
                        RoundedRectangle(cornerRadius: KoderaTokens.Radius.md)
                            .strokeBorder(isOrganisationFocused ? palette.action : palette.borderInput)
                    )
                    .disabled(model.isLocked)
                    .accessibilityLabel(Text("organisation.label"))
                    .accessibilityHint(Text("organisation.hint"))
                searchResult
                Text("organisation.hint")
                    .font(NativeTypography.caption)
                    .foregroundStyle(palette.ink3)
                    .fixedSize(horizontal: false, vertical: true)
                if let resolved = model.resolvedSlugPreview {
                    HStack(spacing: KoderaTokens.Space.s1) {
                        Text("organisation.resolved_label")
                        Text(verbatim: resolved).font(NativeTypography.monoCaption)
                    }
                    .font(NativeTypography.caption)
                    .foregroundStyle(palette.accentInk)
                    .accessibilityElement(children: .combine)
                }
            }
            searchActionsLayout {
                if model.isLoading {
                    Button(action: model.cancelLookup) {
                        HStack(spacing: KoderaTokens.Space.s2) {
                            ProgressView().accessibilityHidden(true)
                            // accentInk, not the action tint: action on surface is under 4.5:1 in the dark palettes.
                            Text("discovery.cancel")
                                .font(NativeTypography.emphasis)
                                .foregroundStyle(palette.accentInk)
                        }
                        .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s12)
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.bordered)
                    .accessibilityLabel(Text("discovery.cancel"))
                    .accessibilityHint(Text("discovery.loading"))
                } else {
                    Button {
                        isOrganisationFocused = false
                        search()
                    } label: {
                        HStack(spacing: KoderaTokens.Space.s2) {
                            Image(systemName: "magnifyingglass").accessibilityHidden(true)
                            // One word on one line: it shrinks before it would ever be cut in two.
                            Text("discovery.action")
                                .lineLimit(1)
                                .minimumScaleFactor(0.5)
                        }
                        .font(NativeTypography.emphasis)
                        .foregroundStyle(palette.accentInk)
                        .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s12)
                        .contentShape(Rectangle())
                    }
                    .accessibilityLabel(Text("discovery.action"))
                    .buttonStyle(.bordered)
                    .disabled(!model.canLookup)
                    .accessibilityHint(Text(LocalizedStringKey(model.messageKey)))
                }
                Button {
                    model.reset()
                    isOrganisationFocused = true
                } label: {
                    Image(systemName: "xmark")
                        .font(NativeTypography.emphasis)
                        .foregroundStyle(palette.ink2)
                        .frame(minWidth: KoderaTokens.Space.s12, maxWidth: controlsStacked ? .infinity : nil,
                               minHeight: KoderaTokens.Space.s12)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.bordered)
                .disabled(model.organisationSlug.isEmpty || model.isLocked)
                .accessibilityLabel(Text("input.clear"))
            }
            .id(ScrollTarget.searchActions)
        }
    }

    /// Search and Clear side by side; stacked, each the full width, at the accessibility text sizes.
    private var searchActionsLayout: AnyLayout {
        controlsStacked
            ? AnyLayout(VStackLayout(spacing: KoderaTokens.Space.s2))
            : AnyLayout(HStackLayout(spacing: KoderaTokens.Space.s2))
    }

    /// A new manual search is a new attempt: the last notice goes. Never while a sign-in attempt runs.
    private func search() {
        guard !model.isLocked else { return }
        model.clearQuickEntryError()
        session.clearNotice()
        model.lookup()
    }

    /// The manual search's result, directly under the field and nowhere else: a failure in the error style,
    /// progress and a found organisation in the neutral one. Nothing while the form is untouched.
    @ViewBuilder
    private var searchResult: some View {
        if model.presentation != .ready {
            if model.isSearchFailure {
                errorText(model.messageKey)
            } else {
                Text(LocalizedStringKey(model.messageKey))
                    .font(NativeTypography.caption)
                    .foregroundStyle(palette.ink2)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    private var availability: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
            choices
        }
        .fixedSize(horizontal: false, vertical: true)
    }

    @ViewBuilder
    private var choices: some View {
        if !model.candidates.isEmpty {
            ForEach(model.candidates, id: \.organisationId) { organisation in
                Button {
                    isOrganisationFocused = false
                    model.select(organisationId: organisation.organisationId)
                } label: {
                    organisationRow(organisation, trailingSymbol: "chevron.right")
                }
                .buttonStyle(.plain)
                .disabled(model.isLocked)
                .accessibilityHint(Text("discovery.choose_hint"))
            }
        } else if let organisation = model.signInOrganisation {
            organisationRow(organisation, trailingSymbol: "checkmark.seal")
                .accessibilityElement(children: .combine)
        }
    }

    private func organisationRow(_ organisation: AnonymousOrganisationMetadata, trailingSymbol: String) -> some View {
        HStack(spacing: KoderaTokens.Space.s3) {
            Text(verbatim: String(organisation.displayName.prefix(1)).uppercased())
                .font(NativeTypography.emphasis)
                .foregroundStyle(palette.accentInk)
                .frame(width: KoderaTokens.Space.s10, height: KoderaTokens.Space.s10)
                .background(palette.accentSoft, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                Text(verbatim: organisation.displayName).font(NativeTypography.emphasis)
                Text(verbatim: organisation.organisationSlug)
                    .font(NativeTypography.monoCaption)
                    .foregroundStyle(palette.ink2)
            }
            Spacer(minLength: KoderaTokens.Space.s2)
            Image(systemName: trailingSymbol)
                .foregroundStyle(palette.accentInk)
                .accessibilityHidden(true)
        }
        .foregroundStyle(palette.ink)
        .padding(KoderaTokens.Space.s3)
        .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s12, alignment: .leading)
        .background(palette.sunken, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
        .contentShape(Rectangle())
    }

    @ViewBuilder
    private var selectedSignIn: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
            // The running attempt's organisation, not the form's selection: its busy button and Cancel stay
            // until it returns, whatever happens to the form meanwhile.
            if let organisation = model.signInOrganisation {
                signInButton(.organisation(organisation), title: "signin.action", hint: "signin.hint") {
                    session.signIn(
                        issuer: organisation.issuer,
                        organisationId: organisation.organisationId,
                        organisationSlug: organisation.organisationSlug
                    )
                }
                if isBusy(.organisation(organisation)) { cancelSignInButton }
            }
            #if DEBUG
            if let issuer = session.configuration.developmentIssuer {
                signInButton(.development, title: "signin.development", hint: "signin.development_hint") {
                    session.signIn(issuer: issuer)
                }
                if isBusy(.development) { cancelSignInButton }
            }
            #endif
        }
    }

    private func signInButton(_ button: StartButton, title: LocalizedStringKey, hint: LocalizedStringKey,
                              action: @escaping () -> Void) -> some View {
        let inFlight = isBusy(button)
        return Button {
            runAttempt(button, action)
        } label: {
            startButtonLabel(inFlight: inFlight, title: title, systemImage: nil)
        }
        .buttonStyle(StartButtonStyle(kind: .prominent, phase: startPhase(inFlight: inFlight), palette: palette))
        .disabled(!canStartAttempt)
        .accessibilityLabel(Text(inFlight ? "signin.in_progress" : title))
        .accessibilityHint(inFlight ? Text(verbatim: "") : Text(hint))
    }
}

/// The entry screen's start buttons draw their fill and label from the tokens in every state. The system's
/// disabled look put a white label and spinner on light grey (under 1.5:1) while the busy button is disabled.
/// Each pair below meets WCAG AA (4.5:1) in the light and dark palettes; `OrganisationEntryModelTests` checks it.
struct StartButtonStyle: ButtonStyle {
    enum Kind { case prominent, secondary }
    /// `busy`: this button's attempt runs. `waiting`: another attempt runs or a cancelled one returns.
    enum Phase { case ready, busy, waiting }

    let kind: Kind
    let phase: Phase
    let palette: KoderaTokens.Palette

    static func colors(kind: Kind, phase: Phase, pressed: Bool,
                       palette: KoderaTokens.Palette) -> (fill: Color, label: Color) {
        switch (phase, kind) {
        case (.busy, _): (palette.muted2, palette.ink)
        case (.waiting, _): (palette.muted, palette.ink2)
        case (.ready, .prominent): (pressed ? palette.actionHover : palette.action, palette.onInverse)
        case (.ready, .secondary): (pressed ? palette.muted2 : palette.accentSoft, palette.accentInk)
        }
    }

    func makeBody(configuration: Configuration) -> some View {
        let colors = Self.colors(kind: kind, phase: phase, pressed: configuration.isPressed, palette: palette)
        configuration.label
            .foregroundStyle(colors.label)
            .tint(colors.label)
            .padding(.horizontal, KoderaTokens.Space.s4)
            .background(colors.fill,
                        in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.xl, style: .continuous))
    }
}


@MainActor
struct SignOutFinishingBanner: View {
    @ObservedObject var session: AppSessionModel
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.kodera) private var kodera

    var body: some View {
        if session.signOutFinishing {
            let palette = kodera.resolvedPalette(for: colorScheme)
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
                Text("session.sign_out_finishing")
                    .font(NativeTypography.body)
                    .foregroundStyle(palette.ink)
                Button("session.sign_out_retry", action: session.retrySignOut)
                    .buttonStyle(.bordered)
            }
            .padding(KoderaTokens.Space.s4)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(palette.surface)
        }
    }
}
