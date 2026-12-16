import SwiftUI
import UIKit
import KoderaClient

/// Workspace addresses and local recents resolve through Core before sign-in becomes available.
@MainActor
struct JoinWorkspaceView: View {
    typealias StartButton = OrganisationEntryModel.StartButton

    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.kodera) private var kodera
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @ObservedObject var session: AppSessionModel
    @ObservedObject var model: OrganisationEntryModel
    @ObservedObject private var router: AppRouter
    @FocusState private var isOrganisationFocused: Bool
    let runAttempt: @MainActor (StartButton, () -> Void) -> Void
    let cancelAttempt: @MainActor () -> Void

    private enum ScrollTarget: Hashable { case searchActions, searchResult }

    init(session: AppSessionModel, model: OrganisationEntryModel,
         runAttempt: @escaping @MainActor (StartButton, () -> Void) -> Void,
         cancelAttempt: @escaping @MainActor () -> Void) {
        self.session = session
        self.model = model
        self.router = session.router
        self.runAttempt = runAttempt
        self.cancelAttempt = cancelAttempt
    }

    private var palette: KoderaTokens.Palette { kodera.resolvedPalette(for: colorScheme) }
    private var controlsStacked: Bool { OrganisationEntryView.stacksControls(at: dynamicTypeSize) }
    private var isSigningIn: Bool { session.phase == .signingIn }
    private var isAttemptRunning: Bool { model.quickEntryBusy || isSigningIn }
    private var canStartAttempt: Bool { session.canSignIn && !isAttemptRunning && !model.isLocked }
    private func isBusy(_ button: StartButton) -> Bool { model.attempt == button && isAttemptRunning }
    private func startPhase(inFlight: Bool) -> StartButtonStyle.Phase {
        inFlight ? .busy : (canStartAttempt ? .ready : .waiting)
    }

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s6) {
                    VStack(alignment: .leading, spacing: KoderaTokens.Space.s5) {
                        organisationForm
                        availability
                        selectedSignIn
                        noticeArea
                        if session.configuration.signIn == nil {
                            Text("login.unavailable")
                                .font(NativeTypography.caption)
                                .foregroundStyle(palette.ink3)
                        }
                    }
                    .padding(KoderaTokens.Space.s5)
                    .background(palette.surface, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg))
                    .overlay(RoundedRectangle(cornerRadius: KoderaTokens.Radius.lg).strokeBorder(palette.borderSoft))
                    recentWorkspaces
                }
                .font(NativeTypography.body)
                .foregroundStyle(palette.ink)
                .frame(maxWidth: KoderaTokens.Space.shellDocumentMinWidth)
                .padding(.horizontal, KoderaTokens.Space.s6)
                .padding(.vertical, KoderaTokens.Space.s6)
                .frame(maxWidth: .infinity)
            }
            .scrollDismissesKeyboard(.interactively)
            .onChange(of: isOrganisationFocused) { focused in
                if focused { keepSearchVisible(proxy) }
            }
            .onChange(of: model.organisationSlug) { _ in
                if isOrganisationFocused { keepSearchVisible(proxy) }
            }
            .onChange(of: model.presentation) { _ in
                if model.isSearchFailure { keepSearchVisible(proxy) }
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
                            actionLabel: Text("kit.sheet.close"), announcesOnAppear: true,
                            onAction: router.dismissDeepLinkNotice)
                }
            }
        }
        .background(palette.page.ignoresSafeArea())
        .tint(palette.action)
        .navigationTitle(Text("welcome.other_workspace"))
        .navigationBarTitleDisplayMode(.large)
        .toolbar(.visible, for: .navigationBar)
        .navigationBarBackButtonHidden(model.attempt?.isInOtherWorkspace == true)
        .background(WorkspaceBackGesture(isPopLocked: model.attempt?.isInOtherWorkspace == true))
        .task {
            // Wait for the push to lay out. SwiftUI cancels this task when the destination disappears.
            do { try await Task.sleep(for: .milliseconds(350)) }
            catch { return }
            guard !Task.isCancelled, !model.isLocked, !model.isLoading,
                  model.signInOrganisation == nil else { return }
            isOrganisationFocused = true
        }
        .onDisappear {
            isOrganisationFocused = false
            if !model.isLocked && model.isLoading { model.cancelLookup() }
        }
    }

    private func keepSearchVisible(_ proxy: ScrollViewProxy) {
        withAnimation(OrganisationEntryView.disclosureAnimation(reduceMotion: reduceMotion)) {
            proxy.scrollTo(model.isSearchFailure ? ScrollTarget.searchResult : .searchActions, anchor: .bottom)
        }
    }

    private var organisationForm: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
                Text("organisation.label")
                    .font(NativeTypography.emphasis)
                HStack(spacing: KoderaTokens.Space.s1) {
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
                        .padding(.leading, KoderaTokens.Space.s3)
                        .padding(.vertical, KoderaTokens.Space.s3)
                        .disabled(model.isLocked)
                        .accessibilityLabel(Text("organisation.label"))
                        .accessibilityHint(Text("organisation.hint"))
                    if !model.organisationSlug.isEmpty && !model.isLocked {
                        Button {
                            model.reset()
                            isOrganisationFocused = true
                        } label: {
                            Image(systemName: "xmark")
                                .font(NativeTypography.emphasis)
                                .foregroundStyle(palette.ink2)
                                .frame(minWidth: KoderaTokens.Space.s12, minHeight: KoderaTokens.Space.s12)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel(Text("input.clear"))
                    }
                }
                .padding(.trailing, KoderaTokens.Space.s1)
                .frame(minHeight: KoderaTokens.Space.s12)
                .background(palette.sunken, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
                .overlay(RoundedRectangle(cornerRadius: KoderaTokens.Radius.md)
                    .strokeBorder(isOrganisationFocused ? palette.action : palette.borderInput))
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
                    .disabled(!model.canSubmitSearch)
                    .accessibilityHint(Text(LocalizedStringKey(model.messageKey)))
                }
            }
            .id(ScrollTarget.searchActions)
            // Keep longer guidance below the field and Search so both stay above the keyboard at AX sizes.
            if model.presentation == .ready {
                Text("organisation.hint")
                    .font(NativeTypography.caption)
                    .foregroundStyle(palette.ink3)
                    .fixedSize(horizontal: false, vertical: true)
            } else {
                searchResult
                    .id(ScrollTarget.searchResult)
            }
        }
    }

    /// Search controls reflow at the accessibility text sizes.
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

    /// The manual search's result, under its controls and nowhere else: a failure in the error style,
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
        workspaceRow(slug: organisation.organisationSlug, displayName: organisation.displayName,
                     trailingSymbol: trailingSymbol)
    }

    private func workspaceRow(slug: String, displayName: String, trailingSymbol: String) -> some View {
        let layout = controlsStacked
            ? AnyLayout(VStackLayout(alignment: .leading, spacing: KoderaTokens.Space.s3))
            : AnyLayout(HStackLayout(spacing: KoderaTokens.Space.s3))
        return layout {
            Text(verbatim: String(displayName.prefix(1)).uppercased())
                .font(NativeTypography.emphasis)
                .foregroundStyle(palette.accentInk)
                .frame(width: KoderaTokens.Space.s10, height: KoderaTokens.Space.s10)
                .background(palette.accentSoft, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                Text(verbatim: displayName)
                    .font(NativeTypography.emphasis)
                    .fixedSize(horizontal: false, vertical: true)
                Text(verbatim: slug)
                    .font(NativeTypography.monoCaption)
                    .foregroundStyle(palette.ink2)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if !controlsStacked { Spacer(minLength: KoderaTokens.Space.s2) }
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
    private var recentWorkspaces: some View {
        if !model.recentWorkspaces.isEmpty && !model.isLocked {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
                Text("welcome.recent_workspaces")
                    .font(NativeTypography.heading)
                    .accessibilityAddTraits(.isHeader)
                ForEach(model.recentWorkspaces, id: \.slug) { recent in
                    Button {
                        isOrganisationFocused = false
                        model.clearQuickEntryError()
                        session.clearNotice()
                        model.selectRecentWorkspace(recent)
                    } label: {
                        workspaceRow(slug: recent.slug, displayName: recent.displayName, trailingSymbol: "magnifyingglass")
                    }
                    .buttonStyle(.plain)
                    .accessibilityElement(children: .combine)
                    .accessibilityLabel(Text(verbatim: recent.displayName + ", " + recent.slug))
                    .accessibilityHint(Text("discovery.action"))
                }
                Button(action: model.clearRecentWorkspaces) {
                    Text("welcome.recent_clear")
                        .font(NativeTypography.emphasis)
                        .foregroundStyle(palette.accentInk)
                        .multilineTextAlignment(.center)
                        .fixedSize(horizontal: false, vertical: true)
                        .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s12)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel(Text("welcome.recent_clear"))
            }
        }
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
            isOrganisationFocused = false
            runAttempt(button, action)
        } label: {
            startButtonLabel(inFlight: inFlight, title: title, systemImage: nil)
        }
        .buttonStyle(StartButtonStyle(kind: .prominent, phase: startPhase(inFlight: inFlight), palette: palette))
        .disabled(!canStartAttempt)
        .accessibilityLabel(Text(inFlight ? "signin.in_progress" : title))
        .accessibilityHint(inFlight ? Text(verbatim: "") : Text(hint))
    }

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

    @ViewBuilder
    private var noticeArea: some View {
        if let key = session.noticeKey {
            if OrganisationEntryView.isNeutralNotice(key) {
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

    private func errorText(_ key: String) -> some View {
        Label(LocalizedStringKey(key), systemImage: "exclamationmark.triangle")
            .font(NativeTypography.caption)
            .foregroundStyle(palette.badInk)
            .padding(KoderaTokens.Space.s3)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(palette.badSoft, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
            .fixedSize(horizontal: false, vertical: true)
    }
}

/// Keep the native edge gesture from leaving the workspace that owns an active sign-in attempt.
private struct WorkspaceBackGesture: UIViewControllerRepresentable {
    let isPopLocked: Bool

    func makeUIViewController(context: Context) -> Controller {
        let controller = Controller()
        controller.isPopLocked = isPopLocked
        return controller
    }

    func updateUIViewController(_ controller: Controller, context: Context) {
        controller.isPopLocked = isPopLocked
        controller.applyPopLock()
    }

    static func dismantleUIViewController(_ controller: Controller, coordinator: ()) {
        controller.restoreGesture()
    }

    final class Controller: UIViewController, UIGestureRecognizerDelegate {
        var isPopLocked = false
        private weak var gesture: UIGestureRecognizer?
        private var previousDelegate: (any UIGestureRecognizerDelegate)?
        private var previousIsEnabled = true

        override func viewDidLoad() {
            super.viewDidLoad()
            view.backgroundColor = nil
            view.isUserInteractionEnabled = false
        }

        override func viewDidAppear(_ animated: Bool) {
            super.viewDidAppear(animated)
            applyPopLock()
        }

        override func viewWillDisappear(_ animated: Bool) {
            super.viewWillDisappear(animated)
            restoreGesture()
        }

        override func viewDidLayoutSubviews() {
            super.viewDidLayoutSubviews()
            applyPopLock()
        }

        func applyPopLock() {
            guard isPopLocked else { restoreGesture(); return }
            installGesture()
        }

        func installGesture() {
            guard isPopLocked else { restoreGesture(); return }
            guard let current = navigationController?.interactivePopGestureRecognizer else { return }
            if gesture !== current {
                restoreGesture()
                guard let currentDelegate = current.delegate, !(currentDelegate is Controller) else { return }
                gesture = current
                previousDelegate = currentDelegate
                previousIsEnabled = current.isEnabled
            }
            guard !(current.delegate is Controller) || current.delegate === self else { return }
            if current.delegate !== self { current.delegate = self }
            if current.isEnabled { current.isEnabled = false }
        }

        func restoreGesture() {
            if let gesture, gesture.delegate === self {
                if gesture.delegate !== previousDelegate { gesture.delegate = previousDelegate }
                if gesture.isEnabled != previousIsEnabled { gesture.isEnabled = previousIsEnabled }
            }
            gesture = nil
            previousDelegate = nil
        }

        func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
            guard !isPopLocked else { return false }
            return previousDelegate?.gestureRecognizerShouldBegin?(gestureRecognizer)
                ?? (navigationController.map { $0.viewControllers.count > 1 && $0.transitionCoordinator == nil } ?? false)
        }
    }
}
