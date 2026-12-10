import Foundation
import KoderaClient
import KoderaDomain

/// One message whose send failed, kept so it can be shown again with Try again and Delete.
///
/// It holds an unsent body and, for attachments not uploaded yet, their bytes. It is a plain in-memory value: it
/// is not `Codable`, and neither its descriptions nor its reflection (`dump`, `Mirror`) show the body, so it
/// cannot end up in a file, a log or a crash report by accident.
struct FailedSend: CustomStringConvertible, CustomDebugStringConvertible, CustomReflectable {
    let transactionId: String
    /// The member who wrote it. A channel reopened before it loads shows it under this author; once loaded, an
    /// entry written by anyone but the loaded account is dropped, never shown or sent.
    let senderUserId: String
    /// The room it was written for. Try again sends it there or nowhere: if the channel now opens on another room
    /// (its address was given to another room, or the member left and joined another), it can only be deleted.
    let roomId: String?
    let body: String
    let replyToEventId: String?
    /// The attachments the row shows.
    let shownAttachments: [AttachmentMetadataRef]
    /// Attachments still to upload when it is tried again.
    let stagedPayloads: [AttachmentUploadPayload]
    /// Attachments already uploaded before the send failed.
    let uploadedRefs: [AttachmentMetadataRef]
    /// When the member wrote it: failed messages come back in this order.
    let writtenAtMs: Int64

    var description: String { "FailedSend(<redacted>)" }
    var debugDescription: String { description }
    var customMirror: Mirror { Mirror(self, children: [], displayStyle: .struct) }
}

/// Failed sends of the signed-in session, in memory only, keyed by organisation and channel.
///
/// `AppSessionModel` owns one store per session fence: a new session (sign-out, an ended session, another account
/// or organisation) releases this one and starts an empty one. Once its fence is invalidated, the store is empty
/// and refuses every write, so a conversation left over from the old session cannot add anything to it.
/// Nothing here touches the disk, the Keychain, `UserDefaults` or a saved state.
@MainActor
final class FailedSendStore {
    struct Key: Hashable {
        let organisationId: String
        let channelId: String
    }

    let fence: SessionFence
    private var sends: [Key: [FailedSend]] = [:]

    init(fence: SessionFence = SessionFence()) {
        self.fence = fence
    }

    /// Whether the store belongs to a session that has ended.
    var isReleased: Bool { fence.isInvalidated }

    /// How many failed sends the store holds, all channels together.
    var count: Int { isReleased ? 0 : sends.values.reduce(0) { $0 + $1.count } }

    /// The failed sends of one channel, in the order they were written.
    func sends(organisationId: String, channelId: String) -> [FailedSend] {
        guard !isReleased else { return [] }
        return sends[Key(organisationId: organisationId, channelId: channelId)] ?? []
    }

    /// Records a failed send, or updates it in place when it failed again.
    func record(_ send: FailedSend, organisationId: String, channelId: String) {
        guard !isReleased else { return }
        let key = Key(organisationId: organisationId, channelId: channelId)
        var channelSends = sends[key] ?? []
        if let index = channelSends.firstIndex(where: { $0.transactionId == send.transactionId }) {
            channelSends[index] = send
        } else {
            // Stable on equal times: messages written in the same millisecond keep their order.
            let index = channelSends.firstIndex(where: { $0.writtenAtMs > send.writtenAtMs }) ?? channelSends.endIndex
            channelSends.insert(send, at: index)
        }
        sends[key] = channelSends
    }

    /// Forgets a failed send: it was sent, or the member deleted it.
    func remove(transactionId: String, organisationId: String, channelId: String) {
        let key = Key(organisationId: organisationId, channelId: channelId)
        guard var channelSends = sends[key] else { return }
        channelSends.removeAll { $0.transactionId == transactionId }
        sends[key] = channelSends.isEmpty ? nil : channelSends
    }

    /// Drops every failed send. Called when the session that owns the store ends.
    func releaseAll() {
        sends.removeAll()
    }
}
