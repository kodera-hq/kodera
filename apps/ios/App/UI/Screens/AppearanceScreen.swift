import SwiftUI

struct AppearanceScreen: View {
    @AppStorage(ThemePreference.storageKey) private var selection: ThemePreference = .defaultPreference
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        let theme = KoderaTheme(theme: selection.resolveTheme(systemColorScheme: colorScheme))
        KSheetContainer(
            title: NSLocalizedString("appearance.title", comment: "Appearance settings"),
            onDismiss: { dismiss() }
        ) {
            preview(palette: theme.palette)
            KListGroup {
                ForEach(ThemePreference.allCases) { option in
                    if option != ThemePreference.allCases.first {
                        KListDivider()
                    }
                    Self.optionRow(for: option, selection: $selection)
                }
            }
        }
        .preferredColorScheme(selection.preferredColorScheme)
        .background(ThemeInterfaceStyleBridge(style: selection.uiUserInterfaceStyle))
        .kSheetChrome(detents: [.medium, .large])
        .koderaTheme(theme)
    }

    private func preview(palette: KoderaTokens.Palette) -> some View {
        KCard {
            Text("appearance.preview")
                .koderaTextStyle(.caption)
                .foregroundStyle(palette.ink2)
                .accessibilityAddTraits(.isHeader)
            HStack(spacing: KoderaTokens.Space.s3) {
                KAvatar(name: "Alex Morgan", size: .md, isDecorative: true)
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                    Text("appearance.preview_channel")
                        .koderaTextStyle(.headline)
                        .foregroundStyle(palette.ink)
                    Text(verbatim: "Alex Morgan")
                        .koderaTextStyle(.footnote)
                        .foregroundStyle(palette.ink2)
                }
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
                KUnreadDot(accessibilityLabel: Text("kit.channel.unread"))
            }
            .accessibilityElement(children: .combine)
        }
    }

    static func optionRow(for option: ThemePreference, selection: Binding<ThemePreference>) -> KSettingsRow {
        KSettingsRow(
            title: NSLocalizedString(option.displayLabelKey, comment: "Theme name"),
            subtitle: option.detailKey.map { NSLocalizedString($0, comment: "Theme description") },
            accessory: selection.wrappedValue == option ? .checkmark : .none
        ) {
            selection.wrappedValue = option
        }
    }
}

extension ThemePreference {
    var displayLabelKey: String {
        switch self {
        case .dark: "appearance.dark"
        case .black: "appearance.black"
        case .light: "appearance.light"
        case .system: "appearance.system"
        }
    }

    fileprivate var detailKey: String? {
        switch self {
        case .dark, .light: nil
        case .black: "appearance.black_detail"
        case .system: "appearance.system_detail"
        }
    }
}
