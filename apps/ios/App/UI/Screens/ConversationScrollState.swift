import KoderaClient

struct ConversationJumpState: Equatable, Sendable {
    var isAtBottom = true
    var unreadBelowCount = 0

    var shouldShowJumpButton: Bool { !isAtBottom }

    static func acknowledgedKeys(in messages: [MatrixTimelineMessage]) -> [String] {
        messages.filter { $0.deliveryStatus != .failed }.map(\.key)
    }

    /// Counts non-failed rows after the previous tail, including when a full window evicts older rows.
    static func appendedAcknowledgedCount(previousLastKey: String?, acknowledgedKeys: [String]) -> Int {
        guard let previousLastKey, !acknowledgedKeys.isEmpty else { return 0 }
        if acknowledgedKeys.last == previousLastKey { return 0 }
        if let index = acknowledgedKeys.lastIndex(of: previousLastKey) {
            return acknowledgedKeys.count - 1 - index
        }
        return acknowledgedKeys.count
    }

    static func reduce(
        current: Self, isNowAtBottom: Bool, newAppendedCount: Int, isOwnMessage: Bool
    ) -> Self {
        if isOwnMessage || isNowAtBottom { return Self() }
        return Self(isAtBottom: false, unreadBelowCount: current.unreadBelowCount + max(0, newAppendedCount))
    }
}
