import SwiftUI

/// Tokenized detent presets for `KSheet`.
enum KSheetDetent: Equatable, Hashable, Sendable {
    case medium
    case large
    case fraction(CGFloat)

    var presentationDetent: PresentationDetent {
        switch self {
        case .medium: .medium
        case .large: .large
        case .fraction(let value): .fraction(min(max(value, 0.2), 1.0))
        }
    }
}

/// Standard modal sheet container bound to `palette.surface`, `KoderaTokens.Radius.xl`,
/// and `KoderaTokens.Space` with AX3-safe scrollable headers and a `>= 44 pt` close control.
struct KSheetContainer<Content: View>: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    let title: String?
    let subtitle: String?
    let onDismiss: (() -> Void)?
    let content: Content

    init(
        title: String? = nil,
        subtitle: String? = nil,
        onDismiss: (() -> Void)? = nil,
        @ViewBuilder content: () -> Content
    ) {
        self.title = title
        self.subtitle = subtitle
        self.onDismiss = onDismiss
        self.content = content()
    }

    nonisolated static var compactHeaderScrollThreshold: CGFloat { 280 }

    nonisolated static func scrollsHeader(
        at dynamicTypeSize: DynamicTypeSize,
        availableHeight: CGFloat = .greatestFiniteMagnitude
    ) -> Bool {
        dynamicTypeSize.isAccessibilitySize || availableHeight < compactHeaderScrollThreshold
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let cleanedTitle = title?.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanedSubtitle = subtitle?.trimmingCharacters(in: .whitespacesAndNewlines)
        let hasHeaderText = (cleanedTitle?.isEmpty == false) || (cleanedSubtitle?.isEmpty == false)

        GeometryReader { proxy in
            let scrollsHeader = Self.scrollsHeader(
                at: dynamicTypeSize,
                availableHeight: proxy.size.height
            )

            VStack(alignment: .leading, spacing: 0) {
                if scrollsHeader {
                    if let onDismiss {
                        HStack {
                            Spacer(minLength: 0)
                            KIconButton(
                                .close,
                                accessibilityLabel: Text("kit.sheet.close"),
                                action: onDismiss
                            )
                        }
                        .padding(.horizontal, KoderaTokens.Space.s4)
                        .padding(.vertical, KoderaTokens.Space.s2)

                        KListDivider(insetLeading: 0)
                    }
                } else if hasHeaderText || onDismiss != nil {
                    HStack(alignment: .center, spacing: KoderaTokens.Space.s3) {
                        if hasHeaderText {
                            headerText(title: cleanedTitle, subtitle: cleanedSubtitle, palette: palette)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        } else {
                            Spacer(minLength: 0)
                        }

                        if let onDismiss {
                            KIconButton(
                                .close,
                                accessibilityLabel: Text("kit.sheet.close"),
                                action: onDismiss
                            )
                        }
                    }
                    .padding(.horizontal, KoderaTokens.Space.s4)
                    .padding(.vertical, KoderaTokens.Space.s3)

                    KListDivider(insetLeading: 0)
                }

                ScrollView {
                    VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
                        if scrollsHeader && hasHeaderText {
                            headerText(title: cleanedTitle, subtitle: cleanedSubtitle, palette: palette)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        content
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(KoderaTokens.Space.s4)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        }
        .background(palette.surface.ignoresSafeArea())
    }

    @ViewBuilder
    private func headerText(
        title: String?,
        subtitle: String?,
        palette: KoderaTokens.Palette
    ) -> some View {
        VStack(alignment: .leading, spacing: KoderaTokens.Space.s1 / 2) {
            if let title, !title.isEmpty {
                Text(verbatim: title)
                    .koderaTextStyle(.headline)
                    .foregroundStyle(palette.ink)
                    .fixedSize(horizontal: false, vertical: true)
                    .multilineTextAlignment(.leading)
                    .accessibilityAddTraits(.isHeader)
            }

            if let subtitle, !subtitle.isEmpty {
                Text(verbatim: subtitle)
                    .koderaTextStyle(.footnote)
                    .foregroundStyle(palette.ink3)
                    .fixedSize(horizontal: false, vertical: true)
                    .multilineTextAlignment(.leading)
            }
        }
    }
}

/// Applies Kodera sheet detents, drag indicator, surface background, and `Radius.xl` corner radius
/// while remaining 100% compatible with the iOS 16.0 deployment target.
struct KSheetChromeModifier: ViewModifier {
    @AppStorage(ThemePreference.storageKey) private var themePreference: ThemePreference = .defaultPreference
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var systemColorScheme

    let detents: [KSheetDetent]
    let showsDragIndicator: Bool
    let previewPreference: ThemePreference?

    init(detents: [KSheetDetent], showsDragIndicator: Bool, previewPreference: ThemePreference?) {
        self.detents = detents.isEmpty ? [.medium] : detents
        self.showsDragIndicator = showsDragIndicator
        self.previewPreference = previewPreference
    }

    func body(content: Content) -> some View {
        let preference = previewPreference ?? themePreference
        let theme = KoderaTheme(
            theme: preference.resolveTheme(systemColorScheme: systemColorScheme),
            metrics: kodera.metrics
        )
        let resolvedDetents = Set(detents.map(\.presentationDetent))
        // On iOS 26, a sheet can retain a preferred color scheme after it is cleared.
        // The UIKit bridge lets the sheet inherit its window's appearance for System.
        let base = content
            .koderaTheme(theme)
            .background(ThemeInterfaceStyleBridge(style: preference.uiUserInterfaceStyle))
            .presentationDetents(resolvedDetents)
            .presentationDragIndicator(showsDragIndicator ? .visible : .hidden)

        if #available(iOS 16.4, *) {
            base
                .presentationCornerRadius(KoderaTokens.Radius.xl)
                .presentationBackground(theme.palette.surface)
        } else {
            base
        }
    }
}

extension View {
    func kSheetChrome(
        detents: [KSheetDetent] = [.medium, .large],
        showsDragIndicator: Bool = true,
        previewPreference: ThemePreference? = nil
    ) -> some View {
        modifier(KSheetChromeModifier(
            detents: detents,
            showsDragIndicator: showsDragIndicator,
            previewPreference: previewPreference
        ))
    }
}
