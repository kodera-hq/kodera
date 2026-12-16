import Foundation
import KoderaClient

enum ConversationDayBucket: Equatable, Hashable, Sendable {
    case today
    case yesterday
    case date(Date)
}

enum ConversationTimelineItem: Identifiable, Equatable, Sendable {
    case daySeparator(id: String, bucket: ConversationDayBucket)
    case message(MatrixTimelineMessage, isGroupedContinuation: Bool)

    var id: String {
        switch self {
        case .daySeparator(let id, _): id
        case .message(let message, _): message.key
        }
    }
}

enum ConversationTimelineGrouping {
    static func buildItems(
        messages: [MatrixTimelineMessage], now: Date = Date(), calendar: Calendar = .current
    ) -> [ConversationTimelineItem] {
        let yesterday = calendar.date(byAdding: .day, value: -1, to: calendar.startOfDay(for: now))
        var previous: MatrixTimelineMessage?
        var previousDay: Date?
        var items: [ConversationTimelineItem] = []
        for message in messages {
            let timestamp = message.originServerTs
            let day = timestamp > 0 ? calendar.startOfDay(for: date(milliseconds: timestamp)) : nil
            if let day, day != previousDay {
                let bucket: ConversationDayBucket
                if calendar.isDate(day, inSameDayAs: now) {
                    bucket = .today
                } else if let yesterday, calendar.isDate(day, inSameDayAs: yesterday) {
                    bucket = .yesterday
                } else {
                    bucket = .date(day)
                }
                // A day can occur in multiple runs when timestamps arrive out of order.
                items.append(.daySeparator(id: "day:\(message.key)", bucket: bucket))
            }
            let groupWindowMs = Int64(KoderaTokens.Mobile.Message.groupWindow * 1000)
            let grouped = previous.map { prior in
                day != nil && day == previousDay && timestamp > 0 && prior.originServerTs > 0 &&
                    timestamp >= prior.originServerTs && timestamp - prior.originServerTs <= groupWindowMs &&
                    !message.sender.isEmpty && message.sender == prior.sender &&
                    message.deliveryStatus != .failed && prior.deliveryStatus != .failed &&
                    !message.isRedacted && !prior.isRedacted &&
                    message.replyToEventId == nil && message.replyPreview == nil
            } ?? false
            items.append(.message(message, isGroupedContinuation: grouped))
            previous = message
            previousDay = day
        }
        return items
    }

    static func formatDateHeader(
        _ bucket: ConversationDayBucket, locale: Locale, timeZone: TimeZone,
        now: Date, calendar: Calendar, todayLabel: String, yesterdayLabel: String
    ) -> String {
        switch bucket {
        case .today: return todayLabel
        case .yesterday: return yesterdayLabel
        case .date(let day):
            var localCalendar = calendar
            localCalendar.timeZone = timeZone
            var format = Date.FormatStyle(locale: locale, calendar: localCalendar, timeZone: timeZone)
                .month(.wide).day()
            if !localCalendar.isDate(day, equalTo: now, toGranularity: .year) {
                format = format.year()
            }
            return format.format(day)
        }
    }

    static func formatMessageTime(originServerTs: Int64, locale: Locale, timeZone: TimeZone) -> String? {
        guard originServerTs > 0 else { return nil }
        return Date.FormatStyle(time: .shortened, locale: locale, timeZone: timeZone)
            .format(date(milliseconds: originServerTs))
    }

    private static func date(milliseconds: Int64) -> Date {
        Date(timeIntervalSince1970: Double(milliseconds) / 1000)
    }
}
