import SwiftUI

/// Semantic icon registry shared across mobile surfaces.
///
/// Every case maps to an iOS 16-compatible SF Symbol so screens never scatter
/// raw symbol strings or hardcoded icon sizes.
enum KIconName: String, CaseIterable, Identifiable, Sendable {
    // Navigation & chrome
    case back
    case close
    case chevronRight
    case chevronDown
    case more
    case settings
    case search
    case info
    case refresh

    // Channels & spaces
    case hash
    case lock
    case speaker
    case aroundMe
    case chat
    case person
    case personPlus

    // Messaging & composer
    case add
    case send
    case reply
    case react
    case copy
    case share
    case edit
    case trash

    // Voice & status
    case mic
    case micOff
    case headphones
    case phoneEnd
    case check
    case warning

    static let voice = Self.speaker

    var id: String { rawValue }

    var systemName: String {
        switch self {
        case .back: "chevron.backward"
        case .close: "xmark"
        case .chevronRight: "chevron.forward"
        case .chevronDown: "chevron.down"
        case .more: "ellipsis"
        case .settings: "gearshape"
        case .search: "magnifyingglass"
        case .info: "info.circle"
        case .refresh: "arrow.clockwise"
        case .hash: "number"
        case .lock: "lock"
        case .speaker: "speaker.wave.2"
        case .aroundMe: "dot.radiowaves.left.and.right"
        case .chat: "bubble.left.and.bubble.right"
        case .person: "person"
        case .personPlus: "person.badge.plus"
        case .add: "plus"
        case .send: "arrow.up"
        case .reply: "arrowshape.turn.up.left"
        case .react: "face.smiling"
        case .copy: "doc.on.doc"
        case .share: "square.and.arrow.up"
        case .edit: "pencil"
        case .trash: "trash"
        case .mic: "mic"
        case .micOff: "mic.slash"
        case .headphones: "headphones"
        case .phoneEnd: "phone.down.fill"
        case .check: "checkmark"
        case .warning: "exclamationmark.triangle"
        }
    }
}

/// Tokenized icon sizes bound directly to `KoderaTokens.Mobile.Icon`.
enum KIconSize: CaseIterable, Sendable {
    case sm
    case md
    case lg
    case xl

    var points: CGFloat {
        switch self {
        case .sm: KoderaTokens.Mobile.Icon.sm
        case .md: KoderaTokens.Mobile.Icon.md
        case .lg: KoderaTokens.Mobile.Icon.lg
        case .xl: KoderaTokens.Mobile.Icon.xl
        }
    }
}

/// Renders a semantic icon from `KIconName` at a tokenized `KIconSize`.
///
/// Decorative by default (`accessibilityLabel == nil`). Provide a localized label
/// when the icon conveys standalone meaning outside a labelled button.
struct KIcon: View {
    let name: KIconName
    let size: KIconSize
    let accessibilityLabel: LocalizedStringKey?

    init(_ name: KIconName, size: KIconSize = .md, accessibilityLabel: LocalizedStringKey? = nil) {
        self.name = name
        self.size = size
        self.accessibilityLabel = accessibilityLabel
    }

    var body: some View {
        let image = Image(systemName: name.systemName)
            .resizable()
            .aspectRatio(contentMode: .fit)
            .frame(width: size.points, height: size.points)

        if let accessibilityLabel {
            image.accessibilityLabel(Text(accessibilityLabel))
        } else {
            image.accessibilityHidden(true)
        }
    }
}

/// Enforces at least the minimum iOS touch target (`KoderaTokens.Mobile.HitTarget.minimum`, 44 pt)
/// without expanding the visual control geometry.
struct KHitTargetModifier: ViewModifier {
    let minimumSize: CGFloat

    init(minimumSize: CGFloat = KoderaTokens.Mobile.HitTarget.minimum) {
        self.minimumSize = max(minimumSize, KoderaTokens.Mobile.HitTarget.minimum)
    }

    func body(content: Content) -> some View {
        content
            .frame(minWidth: minimumSize, minHeight: minimumSize)
            .contentShape(Rectangle())
    }
}

extension View {
    func kHitTarget(minimumSize: CGFloat = KoderaTokens.Mobile.HitTarget.minimum) -> some View {
        modifier(KHitTargetModifier(minimumSize: minimumSize))
    }
}
