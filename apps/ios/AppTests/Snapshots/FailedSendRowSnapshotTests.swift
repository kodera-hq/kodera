import SnapshotTesting
import SwiftUI
import UIKit
import XCTest
import KoderaDomain
@testable import Kodera
@testable import KoderaClient

/// The failed-send row of a conversation (p0-conv): "Not sent", Try again and Delete, in the three variants every
/// UI pull request captures (dark, light, Accessibility Extra Large), plus the offline and blocked hints.
///
/// Each canvas is the row's own fitted size at the phone width, so a one-point layout change moves the whole row
/// and fails the comparison. References are recorded locally only (`SNAPSHOT_RECORD=1`, see `KoderaSnapshot`).
@MainActor
final class FailedSendRowSnapshotTests: XCTestCase {
    private static let variants: [(name: String, style: UIUserInterfaceStyle, size: UIContentSizeCategory)] = [
        ("dark", .dark, .large),
        ("light", .light, .large),
        ("large", .dark, .accessibilityExtraLarge),
    ]

    func testFailedRow() throws {
        for variant in Self.variants {
            assertRow(FailedRowFixture(canRetry: true, hint: nil), style: variant.style, size: variant.size,
                      named: variant.name)
        }
    }

    func testFailedRowOffline() throws {
        assertRow(FailedRowFixture(canRetry: false, hint: .offline), style: .dark, size: .large, named: "dark")
    }

    func testFailedRowBlocked() throws {
        assertRow(FailedRowFixture(canRetry: false, hint: .blocked), style: .dark, size: .large, named: "dark")
    }

    private func assertRow(_ fixture: FailedRowFixture, style: UIUserInterfaceStyle, size: UIContentSizeCategory,
                           named name: String, file: StaticString = #filePath, testName: String = #function,
                           line: UInt = #line) {
        KoderaSnapshot.assert(
            fixture,
            canvas: FailedRowFixture.canvas(for: fixture, style: style, contentSize: size),
            style: style,
            contentSize: size,
            named: name,
            file: file,
            testName: testName,
            line: line
        )
    }
}

/// One failed message on the conversation page, as the timeline draws it: tokens only, fixed content.
private struct FailedRowFixture: View {
    /// iPhone 17 Pro width, in points.
    static let width: CGFloat = 402

    let canRetry: Bool
    let hint: ChannelConversationModel.FailedSendHint?

    @Environment(\.colorScheme) private var colorScheme

    static let message: MatrixTimelineMessage = {
        let attachment = try? AttachmentMetadataRef(id: "0192f3a4-5b6c-7d8e-9f01-23456789ab01",
                                                    filename: "compte-rendu.png", contentType: .png, sizeBytes: 2_048)
        return MatrixTimelineMessage(
            key: "txn:0192f3a4-5b6c-7d8e-9f01-23456789ab02",
            eventId: nil,
            transactionId: "0192f3a4-5b6c-7d8e-9f01-23456789ab02",
            sender: "@camille:community.kodera.test",
            senderDisplayName: "camille",
            body: "Bonjour à toutes et à tous, voici le compte rendu de la réunion.",
            originServerTs: 1_700_000_000_000,
            deliveryStatus: .failed,
            attachments: attachment.map { [$0] } ?? []
        )
    }()

    var body: some View {
        let palette = KoderaTokens.activePalette(for: colorScheme)
        ConversationMessageRow(
            message: Self.message,
            channelName: "general",
            isReactionBarExpanded: false,
            canRetrySend: canRetry,
            failedSendHint: hint,
            canDeleteFailedSend: true,
            palette: palette,
            onReply: {},
            onToggleReactionBar: {},
            onSelectEmoji: { _ in },
            onRetrySend: { _ in },
            onDeleteFailedSend: { _ in }
        )
        .padding(KoderaTokens.Space.s4)
        .frame(width: Self.width)
        .background(palette.page)
    }

    /// The row's fitted size at the phone width for one content size and appearance.
    static func canvas(for fixture: FailedRowFixture, style: UIUserInterfaceStyle,
                       contentSize: UIContentSizeCategory) -> CGSize {
        let measured = fixture
            .environment(\.colorScheme, style == .dark ? .dark : .light)
            .environment(\.dynamicTypeSize, DynamicTypeSize(contentSize) ?? .large)
        let host = UIHostingController(rootView: measured)
        let fitted = host.sizeThatFits(in: CGSize(width: width, height: .greatestFiniteMagnitude))
        return CGSize(width: width, height: fitted.height.rounded(.up))
    }
}
