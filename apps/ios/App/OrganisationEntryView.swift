import SwiftUI
import UIKit
import KoderaAuth
import KoderaClient

@MainActor
struct OrganisationEntryView: View {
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

    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @ObservedObject var session: AppSessionModel
    @StateObject private var model: OrganisationEntryModel
    @FocusState private var isOrganisationFocused: Bool
    @State private var heroVisible = false
    @State private var isOtherWorkspaceExpanded = false
    @State private var quickEntryIntent: QuickEntryIntent?

    init(session: AppSessionModel) {
        self.session = session
        _model = StateObject(wrappedValue: OrganisationEntryModel(configuration: session.configuration))
    }

    private var palette: KoderaTokens.Palette {
        KoderaTokens.activePalette(for: colorScheme)
    }

    /// The hero's entrance; none at all when the member asked for reduced motion.
    static func entranceAnimation(reduceMotion: Bool) -> Animation? {
        guard !reduceMotion else { return nil }
        return .spring(
            response: KoderaTokens.Motion.gentle.response,
            dampingFraction: KoderaTokens.Motion.gentle.dampingRatio
        )
    }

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
            ScrollView {
                contents
            }
            .scrollDismissesKeyboard(.interactively)
            .background(palette.page.ignoresSafeArea())
            .tint(palette.action)
            .toolbar(.hidden, for: .navigationBar)
        }
        .onAppear {
            model.activate()
            revealHero()
        }
        .onDisappear { model.deactivate() }
        .onChange(of: scenePhase) { phase in
            if phase == .background { model.deactivate() }
            else if phase == .active { model.activate() }
        }
        .onChange(of: model.state) { _ in
            UIAccessibility.post(notification: .announcement,
                argument: NSLocalizedString(model.messageKey, comment: "Discovery status"))
        }
        .onChange(of: model.quickEntryErrorKey) { key in
            guard let key else { return }
            UIAccessibility.post(notification: .announcement,
                argument: NSLocalizedString(key, comment: "Community entry status"))
        }
        .onChange(of: model.quickEntryBusy) { busy in
            if !busy && session.phase != .signingIn { quickEntryIntent = nil }
        }
        .onChange(of: session.phase) { phase in
            if phase != .signingIn && !model.quickEntryBusy { quickEntryIntent = nil }
        }
    }

    private var contents: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s8) {
            hero
            communityCard
            otherWorkspaceSection
            sessionNotice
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
    private var canStartQuickEntry: Bool { session.canSignIn && !model.quickEntryBusy && !isSigningIn }

    private var communityCard: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
            HStack(alignment: .top, spacing: KoderaTokens.Space.s3) {
                Image(systemName: "person.3.sequence")
                    .font(NativeTypography.heading)
                    .foregroundStyle(palette.accentInk)
                    .frame(width: KoderaTokens.Space.s10, height: KoderaTokens.Space.s10)
                    .background(palette.accentSoft, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                    Text("welcome.community_title")
                        .font(NativeTypography.heading)
                        .accessibilityAddTraits(.isHeader)
                    Text("welcome.community_subtitle")
                        .font(NativeTypography.caption)
                        .foregroundStyle(palette.ink2)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            quickEntryButton(.enter)
            quickEntryButton(.create)
            if let key = model.quickEntryErrorKey {
                Label(LocalizedStringKey(key), systemImage: "exclamationmark.triangle")
                    .font(NativeTypography.caption)
                    .foregroundStyle(palette.warnInk)
                    .fixedSize(horizontal: false, vertical: true)
            }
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
        let inFlight = quickEntryIntent == intent && (model.quickEntryBusy || isSigningIn)
        let title: LocalizedStringKey = intent == .enter ? "welcome.community_enter" : "welcome.community_create"
        let hint: LocalizedStringKey = intent == .enter ? "welcome.community_enter_hint" : "welcome.community_create_hint"
        let button = Button {
            startQuickEntry(intent)
        } label: {
            HStack(spacing: KoderaTokens.Space.s2) {
                if inFlight {
                    ProgressView()
                        .tint(intent == .enter ? palette.onInverse : palette.accentInk)
                        .accessibilityHidden(true)
                    Text("welcome.community_connecting")
                } else {
                    Image(systemName: intent == .enter ? "arrow.right.circle" : "person.crop.circle.badge.plus")
                        .accessibilityHidden(true)
                    Text(title)
                }
            }
            .font(NativeTypography.emphasis)
            .foregroundStyle(intent == .enter ? palette.onInverse : palette.accentInk)
            .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s12)
            .contentShape(Rectangle())
        }
        .disabled(!canStartQuickEntry)
        .accessibilityLabel(Text(inFlight ? "welcome.community_connecting" : title))
        .accessibilityHint(Text(hint))
        if intent == .enter {
            button.buttonStyle(.borderedProminent)
        } else {
            button.buttonStyle(.bordered)
        }
    }

    private func startQuickEntry(_ intent: QuickEntryIntent) {
        isOrganisationFocused = false
        quickEntryIntent = intent
        let session = session
        model.startCommunityAccess(prompt: intent.prompt) { organisation, prompt in
            session.signIn(
                issuer: organisation.issuer,
                organisationId: organisation.organisationId,
                organisationSlug: organisation.organisationSlug,
                prompt: prompt
            )
        }
    }

    // MARK: Another workspace

    private var otherWorkspaceSection: some View {
        DisclosureGroup(isExpanded: $isOtherWorkspaceExpanded) {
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
                        model.lookup()
                    }
                    .padding(KoderaTokens.Space.s3)
                    .frame(minHeight: KoderaTokens.Space.s12)
                    .background(palette.sunken, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
                    .overlay(
                        RoundedRectangle(cornerRadius: KoderaTokens.Radius.md)
                            .strokeBorder(isOrganisationFocused ? palette.action : palette.borderInput)
                    )
                    .accessibilityLabel(Text("organisation.label"))
                    .accessibilityHint(Text("organisation.hint"))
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
            HStack(spacing: KoderaTokens.Space.s2) {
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
                        model.lookup()
                    } label: {
                        Label("discovery.action", systemImage: "magnifyingglass")
                            .font(NativeTypography.emphasis)
                            .foregroundStyle(palette.accentInk)
                            .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s12)
                            .contentShape(Rectangle())
                    }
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
                        .frame(width: KoderaTokens.Space.s12, height: KoderaTokens.Space.s12)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.bordered)
                .disabled(model.organisationSlug.isEmpty)
                .accessibilityLabel(Text("input.clear"))
            }
        }
    }

    private var availability: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
                Label(LocalizedStringKey(model.titleKey), systemImage: "info.circle")
                    .font(NativeTypography.emphasis)
                Text(LocalizedStringKey(model.messageKey))
                    .font(NativeTypography.caption)
                    .foregroundStyle(palette.ink2)
            }
            .accessibilityElement(children: .combine)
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
                .accessibilityHint(Text("discovery.choose_hint"))
            }
        } else if let organisation = model.selected {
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
        if session.canSignIn && !isSigningIn {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
                if let organisation = model.selected {
                    signInButton("signin.action", hint: "signin.hint") {
                        session.signIn(
                            issuer: organisation.issuer,
                            organisationId: organisation.organisationId,
                            organisationSlug: organisation.organisationSlug
                        )
                    }
                }
                #if DEBUG
                if let issuer = session.configuration.developmentIssuer {
                    signInButton("signin.development", hint: "signin.development_hint") {
                        session.signIn(issuer: issuer)
                    }
                }
                #endif
            }
        }
    }

    // MARK: Session status

    @ViewBuilder
    private var sessionNotice: some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s3) {
            if isSigningIn {
                ProgressView("signin.in_progress")
                    .font(NativeTypography.body)
                    .accessibilityLabel(Text("signin.in_progress"))
            }
            if let notice = session.noticeKey {
                Text(LocalizedStringKey(notice))
                    .foregroundStyle(palette.ink2)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .onChange(of: session.noticeKey) { notice in
            guard let notice else { return }
            UIAccessibility.post(notification: .announcement,
                argument: NSLocalizedString(notice, comment: "Sign-in status"))
        }
    }

    private func signInButton(_ title: LocalizedStringKey, hint: LocalizedStringKey,
                              action: @escaping () -> Void) -> some View {
        Button {
            isOrganisationFocused = false
            action()
        } label: {
            Text(title)
                .font(NativeTypography.emphasis)
                .foregroundStyle(palette.onInverse)
                .frame(maxWidth: .infinity, minHeight: KoderaTokens.Space.s12)
                .contentShape(Rectangle())
        }
        .buttonStyle(.borderedProminent)
        .accessibilityLabel(Text(title))
        .accessibilityHint(Text(hint))
    }
}
