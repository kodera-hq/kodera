struct ConversationJumpState: Equatable, Sendable {
    var isAtBottom = true
    var unreadBelowCount = 0

    var shouldShowJumpButton: Bool { !isAtBottom }

    /// Counts only newly appended messages after `previousLastKey`, immune to 250-item eviction and backfill prepends.
    static func appendedTailCount(previousLastKey: String?, messageKeys: [String]) -> Int {
        guard let previousLastKey, !messageKeys.isEmpty else { return 0 }
        if messageKeys.last == previousLastKey { return 0 }
        if let index = messageKeys.lastIndex(of: previousLastKey) {
            return messageKeys.count - 1 - index
        }
        return messageKeys.count
    }

    static func reduce(
        current: Self, isNowAtBottom: Bool, newAppendedCount: Int, isOwnMessage: Bool
    ) -> Self {
        if isOwnMessage || isNowAtBottom { return Self() }
        return Self(isAtBottom: false, unreadBelowCount: current.unreadBelowCount + max(0, newAppendedCount))
    }
}
