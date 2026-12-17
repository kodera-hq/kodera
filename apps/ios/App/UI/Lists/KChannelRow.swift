import SwiftUI

/// Semantic channel kind mapping to its leading `KIconName`.
enum KChannelKind: String, CaseIterable, Identifiable, Sendable {
    case text
    case privateText
    case confidential
    case readOnly
    case voice
    case aroundMe

    var id: String { rawValue }

    var icon: KIconName {
        switch self {
        case .text: .hash
        case .privateText, .confidential, .readOnly: .lock
        case .voice: .speaker
        case .aroundMe: .aroundMe
        }
    }

    var accessibilityKey: String? {
        switch self {
        case .text, .aroundMe: nil
        case .privateText: "kit.channel.private"
        case .confidential: "kit.channel.confidential"
        case .readOnly: "kit.channel.read_only"
        case .voice: "kit.channel.voice"
        }
    }
}

/// Ordered semantic components announced by VoiceOver for a `KChannelRow`.
enum KChannelAccessibilityPart: Equatable, Sendable {
    case kindKey(String)
    case mentionOne
    case mentions(Int)
    case mentionsOverflow
    case unread
    case muted

    func localizedString() -> String {
        switch self {
        case .kindKey(let key):
            NSLocalizedString(key, comment: "")
        case .mentionOne:
            NSLocalizedString("kit.channel.mention_one", comment: "")
        case .mentions(let count):
            String.localizedStringWithFormat(
                NSLocalizedString("kit.channel.mentions_many", comment: ""),
                count
            )
        case .mentionsOverflow:
            NSLocalizedString("kit.channel.mentions_overflow", comment: "")
        case .unread:
            NSLocalizedString("kit.channel.unread", comment: "")
        case .muted:
            NSLocalizedString("kit.channel.muted", comment: "")
        }
    }
}

/// Pure helpers for `KChannelRow` indicator resolution and VoiceOver state formatting.
enum KChannelRowAccessibility {
    static func showsTrailingPill(
        trailingBadgeText: String?,
        colors: KChannelRowColors
    ) -> Bool {
        guard !colors.showsMentionBadge, !colors.showsUnreadDot else { return false }
        guard let trimmed = trailingBadgeText?.trimmingCharacters(in: .whitespacesAndNewlines) else {
            return false
        }
        return !trimmed.isEmpty
    }

    static func stateParts(
        kind: KChannelKind,
        isUnread: Bool,
        mentionCount: Int,
        isMuted: Bool,
        isVoiceSoon: Bool,
        colors: KChannelRowColors
    ) -> [KChannelAccessibilityPart] {
        var parts: [KChannelAccessibilityPart] = []

        if let kindKey = kind.accessibilityKey {
            parts.append(.kindKey(kindKey))
        }

        if colors.showsMentionBadge {
            if mentionCount > KBadgeFormatting.maxDisplayedCount {
                parts.append(.mentionsOverflow)
            } else if mentionCount == 1 {
                parts.append(.mentionOne)
            } else {
                parts.append(.mentions(mentionCount))
            }
        }

        if isUnread && !isVoiceSoon {
            parts.append(.unread)
        }

        if isMuted {
            parts.append(.muted)
        }

        return parts
    }
}

/// Resolved token colors and indicator flags for `KChannelRow`.
struct KChannelRowColors: Equatable, Sendable {
    let background: Color
    let selectionIndicator: Color?
    let title: Color
    let icon: Color
    let subtitle: Color
    let badgeBackground: Color
    let badgeForeground: Color
    let usesEmphasizedWeight: Bool
    let showsUnreadDot: Bool
    let showsMentionBadge: Bool

    var titleStyle: KoderaTextStyle { usesEmphasizedWeight ? .author : .bodyCompact }

    static func resolve(
        isUnread: Bool,
        mentionCount: Int,
        isSelected: Bool,
        isMuted: Bool,
        isArchived: Bool = false,
        isVoiceSoon: Bool,
        palette: KoderaTokens.Palette
    ) -> KChannelRowColors {
        let hasMentions = mentionCount > 0 && !isVoiceSoon
        let hasUnread = isUnread && !hasMentions && !isMuted && !isVoiceSoon
        let isEmphasized = hasUnread || hasMentions || isSelected

        let background: Color = isSelected ? palette.muted : .clear
        let selectionIndicator: Color? = isSelected ? palette.ink : nil

        let title: Color
        let icon: Color
        if isSelected {
            title = palette.ink
            icon = palette.ink
        } else if isVoiceSoon || isMuted || isArchived {
            title = palette.ink3
            icon = isVoiceSoon ? palette.ink3 : palette.ink4
        } else if isEmphasized {
            title = palette.ink
            icon = palette.ink2
        } else {
            title = palette.ink2
            icon = palette.ink3
        }

        return KChannelRowColors(
            background: background,
            selectionIndicator: selectionIndicator,
            title: title,
            icon: icon,
            subtitle: palette.ink3,
            badgeBackground: isSelected ? palette.surface : palette.muted,
            badgeForeground: palette.ink3,
            usesEmphasizedWeight: isEmphasized,
            showsUnreadDot: hasUnread,
            showsMentionBadge: hasMentions
        )
    }
}

private struct KChannelRowButtonStyle: ButtonStyle {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    let isSelected: Bool
    let selectionIndicator: Color?

    func makeBody(configuration: Configuration) -> some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let shape = RoundedRectangle(cornerRadius: KoderaTokens.Radius.md, style: .continuous)
        let backgroundColor: Color = if isSelected {
            palette.muted
        } else if configuration.isPressed {
            palette.muted.opacity(0.65)
        } else {
            .clear
        }

        configuration.label
            .frame(maxWidth: .infinity, minHeight: kodera.metrics.channelRowHeight, alignment: .leading)
            .background(backgroundColor, in: shape)
            .overlay(alignment: .leading) {
                if let selectionIndicator {
                    Capsule()
                        .fill(selectionIndicator)
                        .frame(width: KoderaTokens.Space.s1)
                        .padding(.vertical, KoderaTokens.Space.s2)
                        .accessibilityHidden(true)
                }
            }
            .frame(minHeight: kodera.metrics.hitTargetMinimum)
            .contentShape(Rectangle())
            .animation(
                KoderaMotion.timingCurve(duration: KoderaTokens.Duration.fast, reduceMotion: reduceMotion),
                value: configuration.isPressed
            )
    }
}

/// Dense channel navigation row matching the web `ChannelRow` visual grammar.
///
/// Visual row height is bound to `KoderaTokens.Mobile.Row.channel` (`40 pt`) inside a
/// `44 pt` minimum touch target. Selected rows pair the `muted` fill with a high-contrast
/// leading `ink` selection bar (`>= 3:1` non-text contrast across all themes).
struct KChannelRow: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    let title: String
    let subtitle: String?
    let kind: KChannelKind
    let isConfidential: Bool
    let isUnread: Bool
    let mentionCount: Int
    let isSelected: Bool
    let isMuted: Bool
    let isArchived: Bool
    let isVoiceSoon: Bool
    let trailingBadgeText: String?
    let action: (() -> Void)?

    init(
        title: String,
        subtitle: String? = nil,
        kind: KChannelKind = .text,
        isConfidential: Bool = false,
        isUnread: Bool = false,
        mentionCount: Int = 0,
        isSelected: Bool = false,
        isMuted: Bool = false,
        isArchived: Bool = false,
        isVoiceSoon: Bool = false,
        trailingBadgeText: String? = nil,
        action: (() -> Void)?
    ) {
        self.title = title
        self.subtitle = subtitle
        self.kind = kind
        self.isConfidential = isConfidential
        self.isUnread = isUnread
        self.mentionCount = mentionCount
        self.isSelected = isSelected
        self.isMuted = isMuted
        self.isArchived = isArchived
        self.isVoiceSoon = isVoiceSoon
        self.trailingBadgeText = trailingBadgeText
        self.action = action
    }

    /// Plaintext excerpts are strictly suppressed on confidential or quarantined channel rows.
    static func effectiveSubtitle(
        subtitle: String?,
        isConfidential: Bool,
        kind: KChannelKind,
        isArchived: Bool
    ) -> String? {
        if (isConfidential || kind == .confidential) && !isArchived {
            return nil
        }
        guard let subtitle, !subtitle.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            return nil
        }
        return subtitle
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let colors = resolvedColors(in: palette)
        let cleanedBadge = trailingBadgeText?.trimmingCharacters(in: .whitespacesAndNewlines)
        let showsTrailingPill = KChannelRowAccessibility.showsTrailingPill(
            trailingBadgeText: trailingBadgeText,
            colors: colors
        )
        let stacksTrailingPill = dynamicTypeSize.isAccessibilitySize && showsTrailingPill
        let alignment: VerticalAlignment = dynamicTypeSize.isAccessibilitySize ? .top : .center
        let spacing = KoderaTokens.Space.s2
        let layout = showsTrailingPill && !stacksTrailingPill
            ? AnyLayout(KInlineRowLayout(spacing: spacing))
            : AnyLayout(HStackLayout(alignment: alignment, spacing: spacing))
        let accessibilityState = accessibilityParts(colors: colors)
            .map { $0.localizedString() }
            .joined(separator: ", ")

        let displayedSubtitle = Self.effectiveSubtitle(
            subtitle: subtitle,
            isConfidential: isConfidential,
            kind: kind,
            isArchived: isArchived
        )
        let leadingIconColor: Color = (kind == .confidential || isConfidential) && !isArchived && !isMuted && !isSelected
            ? palette.accentInk
            : colors.icon

        Button(action: { action?() }) {
            layout {
                HStack(alignment: alignment, spacing: spacing) {
                    KIcon(kind.icon, size: .md)
                        .foregroundStyle(leadingIconColor)
                        .padding(.top, dynamicTypeSize.isAccessibilitySize ? KoderaTokens.Space.s1 : 0)

                    VStack(alignment: .leading, spacing: KoderaTokens.Space.s1 / 2) {
                        Text(verbatim: title)
                            .koderaTextStyle(colors.titleStyle)
                            .foregroundStyle(colors.title)
                            .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
                            .fixedSize(horizontal: false, vertical: dynamicTypeSize.isAccessibilitySize)
                            .multilineTextAlignment(.leading)

                        if let displayedSubtitle {
                            Text(verbatim: displayedSubtitle)
                                .koderaTextStyle(.footnote)
                                .foregroundStyle(colors.subtitle)
                                .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
                                .fixedSize(horizontal: false, vertical: dynamicTypeSize.isAccessibilitySize)
                                .multilineTextAlignment(.leading)
                        }

                        if stacksTrailingPill, let pillText = cleanedBadge {
                            trailingPill(pillText, colors: colors)
                        }
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .layoutPriority(1)
                }

                if colors.showsMentionBadge {
                    KMentionBadge(count: mentionCount)
                        .accessibilityHidden(true)
                } else if colors.showsUnreadDot {
                    KUnreadDot()
                } else if !stacksTrailingPill, let pillText = cleanedBadge, showsTrailingPill {
                    trailingPill(pillText, colors: colors)
                }
            }
            .padding(.horizontal, KoderaTokens.Space.s3)
            .padding(.vertical, KoderaTokens.Space.s1)
        }
        .buttonStyle(
            KChannelRowButtonStyle(
                isSelected: isSelected,
                selectionIndicator: colors.selectionIndicator
            )
        )
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(isSelected ? [.isButton, .isSelected] : .isButton)
        .accessibilityValue(Text(verbatim: accessibilityState))
        .disabled(isArchived || action == nil)
    }

    func resolvedColors(in palette: KoderaTokens.Palette) -> KChannelRowColors {
        KChannelRowColors.resolve(
            isUnread: isUnread,
            mentionCount: mentionCount,
            isSelected: isSelected,
            isMuted: isMuted,
            isArchived: isArchived,
            isVoiceSoon: isVoiceSoon,
            palette: palette
        )
    }

    func accessibilityParts(colors: KChannelRowColors) -> [KChannelAccessibilityPart] {
        KChannelRowAccessibility.stateParts(
            kind: kind,
            isUnread: isUnread,
            mentionCount: mentionCount,
            isMuted: isMuted,
            isVoiceSoon: isVoiceSoon,
            colors: colors
        )
    }

    @ViewBuilder
    private func trailingPill(_ text: String, colors: KChannelRowColors) -> some View {
        let label = Text(verbatim: text)
            .koderaTextStyle(.caption)
            .foregroundStyle(colors.badgeForeground)
            .lineLimit(dynamicTypeSize.isAccessibilitySize ? nil : 1)
            .truncationMode(.tail)
            .fixedSize(horizontal: false, vertical: dynamicTypeSize.isAccessibilitySize)
            .multilineTextAlignment(.leading)
            .padding(.horizontal, KoderaTokens.Space.s2)
            .padding(.vertical, KoderaTokens.Space.s1 / 2)

        if dynamicTypeSize.isAccessibilitySize {
            label.background(
                colors.badgeBackground,
                in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.sm, style: .continuous)
            )
        } else {
            label.background(colors.badgeBackground, in: Capsule())
        }
    }
}
