import SwiftUI

/// Tokenized circular avatar sizes bound to `KoderaTokens.Mobile.Avatar`.
enum KAvatarSize: String, CaseIterable, Identifiable, Sendable {
    case xs
    case sm
    case md
    case lg
    case xl

    var id: String { rawValue }

    var side: CGFloat {
        switch self {
        case .xs: KoderaTokens.Mobile.Avatar.xs
        case .sm: KoderaTokens.Mobile.Avatar.sm
        case .md: KoderaTokens.Mobile.Avatar.md
        case .lg: KoderaTokens.Mobile.Avatar.lg
        case .xl: KoderaTokens.Mobile.Avatar.xl
        }
    }

    var textStyle: KoderaTextStyle {
        switch self {
        case .xs, .sm: .caption
        case .md: .footnote
        case .lg: .callout
        case .xl: .title
        }
    }

    var anonymousIconSize: KIconSize {
        switch self {
        case .xs, .sm: .sm
        case .md, .lg: .md
        case .xl: .xl
        }
    }
}

/// Visual role of an avatar.
enum KAvatarVariant: String, CaseIterable, Identifiable, Sendable {
    case member
    case admin
    case pending

    var id: String { rawValue }
}

/// Stable 6-tone palette pairing (`t1..t6`) matching Web `apps/web/src/ui/Avatar/Avatar.tsx`.
enum KMemberTone: Int, CaseIterable, Identifiable, Sendable {
    case t1 = 0
    case t2 = 1
    case t3 = 2
    case t4 = 3
    case t5 = 4
    case t6 = 5

    var id: Int { rawValue }

    func background(in palette: KoderaTokens.Palette) -> Color {
        switch self {
        case .t1: palette.t1Bg
        case .t2: palette.t2Bg
        case .t3: palette.t3Bg
        case .t4: palette.t4Bg
        case .t5: palette.t5Bg
        case .t6: palette.t6Bg
        }
    }

    func foreground(in palette: KoderaTokens.Palette) -> Color {
        switch self {
        case .t1: palette.t1Fg
        case .t2: palette.t2Fg
        case .t3: palette.t3Fg
        case .t4: palette.t4Fg
        case .t5: palette.t5Fg
        case .t6: palette.t6Fg
        }
    }

    /// Exact port of Web `memberTone(identity)` using Unicode scalar values and unsigned 32-bit wrapping arithmetic.
    static func tone(for identity: String) -> KMemberTone {
        var hash: UInt32 = 0
        for scalar in identity.unicodeScalars {
            hash = hash &* 31 &+ scalar.value
        }
        return allCases[Int(hash % UInt32(allCases.count))]
    }

    /// Extracts up to two uppercase initials (first word + last word) matching Web `initialsOf(name)`.
    static func initials(for name: String) -> String {
        let words = name.split(whereSeparator: \.isWhitespace)
        guard let firstWord = words.first, let firstChar = firstWord.first else { return "" }
        if words.count > 1, let lastChar = words.last?.first {
            return String([firstChar, lastChar]).uppercased()
        }
        return String(firstChar).uppercased()
    }
}

/// Presence indicator status.
enum KPresenceStatus: String, CaseIterable, Identifiable, Sendable {
    case online
    case idle
    case doNotDisturb
    case offline

    var id: String { rawValue }

    var usesHollowRing: Bool { self == .offline }

    func color(in palette: KoderaTokens.Palette) -> Color {
        switch self {
        case .online: palette.ok
        case .idle: palette.warn
        case .doNotDisturb: palette.bad
        case .offline: palette.ink4
        }
    }
}

/// Tokenized presence dot sizes bound to `KoderaTokens.Mobile.Presence`.
enum KPresenceDotSize: String, CaseIterable, Identifiable, Sendable {
    case sm
    case lg

    var id: String { rawValue }

    var side: CGFloat {
        switch self {
        case .sm: KoderaTokens.Mobile.Presence.dotSm
        case .lg: KoderaTokens.Mobile.Presence.dotLg
        }
    }
}

/// Circular member avatar supporting deterministic `memberTone`, admin/pending variants, and anonymous fallback.
struct KAvatar: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme

    let name: String
    let identity: String?
    let size: KAvatarSize
    let variant: KAvatarVariant
    let isAnonymous: Bool
    let isDecorative: Bool
    let accessibilityLabel: Text?

    init(
        name: String,
        identity: String? = nil,
        size: KAvatarSize = .md,
        variant: KAvatarVariant = .member,
        isAnonymous: Bool = false,
        isDecorative: Bool = false,
        accessibilityLabel: Text? = nil
    ) {
        self.name = name
        self.identity = identity
        self.size = size
        self.variant = variant
        self.isAnonymous = isAnonymous
        self.isDecorative = isDecorative
        self.accessibilityLabel = accessibilityLabel
    }

    nonisolated static func effectiveAccessibilityLabel(
        name: String,
        isDecorative: Bool,
        isAnonymous: Bool = false,
        explicitLabel: Text?
    ) -> Text? {
        guard !isDecorative else { return nil }
        if let explicitLabel { return explicitLabel }
        guard !isAnonymous else { return nil }
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? nil : Text(verbatim: trimmed)
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let colors = resolvedColors(in: palette)
        let initials = KMemberTone.initials(for: name)

        let avatar = ZStack {
            Circle().fill(colors.background)
            if isAnonymous || initials.isEmpty {
                KIcon(.person, size: size.anonymousIconSize)
                    .foregroundStyle(colors.foreground)
            } else {
                Text(verbatim: initials)
                    .koderaTextStyle(size.textStyle)
                    .fontWeight(.semibold)
                    .dynamicTypeSize(.large)
                    .foregroundStyle(colors.foreground)
                    .lineLimit(1)
                    .minimumScaleFactor(0.5)
                    .padding(.horizontal, KoderaTokens.Space.s1 / 2)
            }
        }
        .frame(width: size.side, height: size.side)
        .clipShape(Circle())
        .overlay {
            if variant == .pending && !isAnonymous {
                Circle().strokeBorder(
                    palette.borderStrong,
                    style: StrokeStyle(lineWidth: 1.5, dash: [3, 2])
                )
            }
        }

        if let resolvedLabel = Self.effectiveAccessibilityLabel(
            name: name,
            isDecorative: isDecorative,
            isAnonymous: isAnonymous,
            explicitLabel: accessibilityLabel
        ) {
            avatar
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(resolvedLabel)
        } else {
            avatar.accessibilityHidden(true)
        }
    }

    private func resolvedColors(in palette: KoderaTokens.Palette) -> (background: Color, foreground: Color) {
        if isAnonymous {
            return (palette.muted, palette.ink3)
        }
        switch variant {
        case .admin:
            return (palette.inverse, palette.onInverse)
        case .pending:
            return (palette.surface, palette.ink3)
        case .member:
            if let identity {
                let tone = KMemberTone.tone(for: identity)
                return (tone.background(in: palette), tone.foreground(in: palette))
            }
            return (palette.accentSoft, palette.accentInk)
        }
    }
}

/// Presence dot with a tokenized 2 pt cutout ring matching the surrounding ground color.
struct KPresenceDot: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme

    let status: KPresenceStatus
    let ringColor: Color
    let size: KPresenceDotSize
    let accessibilityLabel: Text?

    init(
        status: KPresenceStatus,
        ringColor: Color,
        size: KPresenceDotSize = .sm,
        accessibilityLabel: Text? = nil
    ) {
        self.status = status
        self.ringColor = ringColor
        self.size = size
        self.accessibilityLabel = accessibilityLabel
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let ringWidth = KoderaTokens.Mobile.Presence.ringWidth
        let totalSide = size.side + ringWidth * 2
        let statusColor = status.color(in: palette)

        let dot = ZStack {
            Circle().fill(ringColor)
            Group {
                if status.usesHollowRing {
                    Circle().strokeBorder(statusColor, lineWidth: ringWidth)
                } else {
                    Circle().fill(statusColor)
                }
            }
            .frame(width: size.side, height: size.side)
            if status == .doNotDisturb {
                Capsule()
                    .fill(palette.onInverse)
                    .frame(width: size.side * 0.55, height: max(1.5, size.side * 0.18))
            }
        }
        .frame(width: totalSide, height: totalSide)

        if let accessibilityLabel {
            dot
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(accessibilityLabel)
        } else {
            dot.accessibilityHidden(true)
        }
    }
}
