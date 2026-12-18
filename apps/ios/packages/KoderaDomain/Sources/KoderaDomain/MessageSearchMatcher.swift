import Foundation

/// Minimal message projection required for pure client-side message search.
public struct SearchableMessage: Equatable, Hashable, Identifiable, Sendable {
    public let id: String
    public let eventId: String?
    public let body: String
    public let senderDisplayName: String
    public let attachmentFilenames: [String]
    public let originServerTs: Int64
    public let isRedacted: Bool

    public init(
        id: String,
        eventId: String?,
        body: String,
        senderDisplayName: String,
        attachmentFilenames: [String] = [],
        originServerTs: Int64 = 0,
        isRedacted: Bool = false
    ) {
        self.id = id
        self.eventId = eventId
        self.body = body
        self.senderDisplayName = senderDisplayName
        self.attachmentFilenames = attachmentFilenames
        self.originServerTs = originServerTs
        self.isRedacted = isRedacted
    }
}

/// Output of a local message search, ordered newest-first.
public struct MessageSearchResult: Equatable, Sendable {
    public let matches: [SearchableMessage]
    /// True when more messages matched than the requested `limit`.
    public let hasMore: Bool

    public init(matches: [SearchableMessage], hasMore: Bool) {
        self.matches = matches
        self.hasMore = hasMore
    }
}

/// Pure client-side message search matching `apps/web/src/features/espace/searchMatching.ts`.
///
/// Uses NFD diacritic stripping, locale-safe French lowercasing, Unicode whitespace collapsing,
/// multi-term AND matching across body, sender display name, and attachment filenames,
/// redacted message exclusion, newest-first ordering, and word-boundary excerpts.
public enum MessageSearchMatcher {
    /// A query shorter than this finds nothing.
    public static let minQueryLength = 2
    /// Maximum number of results returned by default, newest first.
    public static let maxResults = 50
    /// Default maximum character length of a list excerpt.
    public static let defaultExcerptLength = 140

    private static let frenchLocale = Locale(identifier: "fr")

    /// Text as search compares it: NFD-decomposed with combining marks removed, lowercased,
    /// and Unicode whitespace runs collapsed to a single space.
    public static func foldForSearch(_ text: String) -> String {
        let decomposed = text.decomposedStringWithCanonicalMapping
        var stripped = String.UnicodeScalarView()
        stripped.reserveCapacity(decomposed.unicodeScalars.count)
        for scalar in decomposed.unicodeScalars {
            switch scalar.properties.generalCategory {
            case .nonspacingMark, .spacingMark, .enclosingMark:
                continue
            default:
                stripped.append(scalar)
            }
        }
        let lowered = String(stripped).lowercased(with: frenchLocale)
        return collapseUnicodeWhitespace(lowered)
    }

    /// The query's folded terms, or empty when the folded trimmed query is shorter than `minQueryLength`.
    public static func queryTerms(_ query: String) -> [String] {
        let folded = foldForSearch(query).trimmingCharacters(in: CharacterSet(charactersIn: " "))
        guard folded.count >= minQueryLength else { return [] }
        return folded.split(separator: " ", omittingEmptySubsequences: true).map(String.init)
    }

    /// Searches loaded messages newest-first for all query terms. Redacted messages never match.
    public static func searchMessages(
        _ timeline: [SearchableMessage],
        query: String,
        limit: Int = maxResults
    ) -> MessageSearchResult {
        let terms = queryTerms(query)
        guard !terms.isEmpty, limit > 0 else {
            return MessageSearchResult(matches: [], hasMore: false)
        }
        var matches: [SearchableMessage] = []
        matches.reserveCapacity(min(limit, timeline.count))
        for message in timeline.reversed() {
            if message.isRedacted { continue }
            var parts = [message.body, message.senderDisplayName]
            if !message.attachmentFilenames.isEmpty {
                parts.append(contentsOf: message.attachmentFilenames)
            }
            let haystack = foldForSearch(parts.joined(separator: "\n"))
            guard terms.allSatisfy({ haystack.contains($0) }) else { continue }
            if matches.count == limit {
                return MessageSearchResult(matches: matches, hasMore: true)
            }
            matches.append(message)
        }
        return MessageSearchResult(matches: matches, hasMore: false)
    }

    /// Cuts a message body to a single line for list presentation, breaking on a word boundary when possible.
    public static func excerptOf(_ body: String, maxLength: Int = defaultExcerptLength) -> String {
        guard maxLength > 0 else { return "" }
        let line = collapseUnicodeWhitespace(body).trimmingCharacters(in: CharacterSet(charactersIn: " "))
        guard line.count > maxLength else { return line }
        let prefix = String(line.prefix(maxLength))
        if let lastSpace = prefix.lastIndex(of: " ") {
            let offset = prefix.distance(from: prefix.startIndex, to: lastSpace)
            if offset > maxLength / 2 {
                return String(prefix[..<lastSpace]) + "…"
            }
        }
        return prefix + "…"
    }

    private static func collapseUnicodeWhitespace(_ text: String) -> String {
        var out = ""
        out.reserveCapacity(text.count)
        var inSpace = false
        for scalar in text.unicodeScalars {
            if scalar.properties.isWhitespace {
                if !inSpace {
                    out.append(" ")
                    inSpace = true
                }
            } else {
                out.unicodeScalars.append(scalar)
                inSpace = false
            }
        }
        return out
    }
}
