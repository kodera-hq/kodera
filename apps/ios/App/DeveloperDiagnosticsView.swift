#if DEBUG
import SwiftUI
import KoderaAuth
import KoderaClient
import KoderaDomain

/// The cards that used to sit on the You tab, kept for development builds only. Each card receives
/// exactly the scope it received on the You tab; none of them is compiled into a Release build.
enum DeveloperDiagnosticsCard: CaseIterable, Hashable {
    case voiceCallDock
    case passkeyDeviceBinding
    case docsWorkspace
    case soundPreferences
    case channelPoll
    case workspacePreferences
}

/// Full-screen developer diagnostics, opened from the row below Sign out in DEBUG builds.
@MainActor
struct DeveloperDiagnosticsView: View {
    static let cards = DeveloperDiagnosticsCard.allCases

    let voiceScope: VoiceCallScope?
    let passkeyOrganisationId: String?
    let docsScope: DocsWorkspaceScope?
    var confidentialDocsChannelName: String? = nil
    let soundScope: SoundPreferencesScope?
    let pollScope: ChannelPollScope?
    let preferencesScope: WorkspacePreferencesScope?
    let onBack: () -> Void

    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.kodera) private var kodera

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s6) {
                    Text("diagnostics.notice")
                        .font(NativeTypography.caption)
                        .foregroundStyle(palette.ink2)
                        .fixedSize(horizontal: false, vertical: true)
                    NavigationLink {
                        KitGalleryView(initialTheme: kodera.theme)
                    } label: {
                        KListGroup {
                            KSettingsRow(
                                title: KitGalleryCopy.navigationTitle,
                                icon: .settings,
                                accessory: .chevron
                            )
                        }
                    }
                    .buttonStyle(.plain)
                    ForEach(Self.cards, id: \.self) { card in
                        cardView(card)
                    }
                }
                .font(NativeTypography.body)
                .foregroundStyle(palette.ink)
                .frame(maxWidth: KoderaTokens.Space.shellDocumentMaxWidth)
                .padding(.horizontal, KoderaTokens.Space.s5)
                .padding(.vertical, KoderaTokens.Space.s6)
                .frame(maxWidth: .infinity)
            }
            .background(palette.page.ignoresSafeArea())
            .tint(palette.action)
            .navigationTitle(Text("diagnostics.title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    Button(action: onBack) {
                        Label("diagnostics.back", systemImage: "chevron.backward")
                            .labelStyle(.titleAndIcon)
                            .foregroundStyle(palette.accentInk)
                    }
                    .accessibilityLabel(Text("diagnostics.back"))
                }
            }
        }
    }

    @ViewBuilder
    private func cardView(_ card: DeveloperDiagnosticsCard) -> some View {
        switch card {
        case .voiceCallDock: VoiceCallDockCard(scope: voiceScope)
        case .passkeyDeviceBinding: PasskeyDeviceBindingCard(organisationId: passkeyOrganisationId)
        case .docsWorkspace: DocsWorkspaceCard(scope: docsScope, confidentialChannelName: confidentialDocsChannelName)
        case .soundPreferences: SoundPreferencesCard(scope: soundScope)
        case .channelPoll: ChannelPollCard(scope: pollScope)
        case .workspacePreferences: WorkspacePreferencesCard(scope: preferencesScope)
        }
    }
}
#endif
