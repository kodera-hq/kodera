import Foundation
import KoderaDomain

public enum AccountDeletionStatus: String, Equatable, Sendable {
    case queued, running, retentionPending = "retention_pending", completed, failed
}

public struct AccountDeletionReceipt: Equatable, Sendable {
    public let id: UUID
    public let status: AccountDeletionStatus
}

public struct AbuseReportReceipt: Equatable, Sendable {
    public enum Status: String, Equatable, Sendable { case open, resolved, dismissed }
    public let id: UUID
    public let membershipId: UUID
    public let reason: String
    public let status: Status
}

public enum CoreSafetyError: Error, Equatable, Sendable {
    case invalidInput, protocolViolation, forbidden, conflict, rejected, notFound
    case signedOut, signedOutNotWiped, unavailable, identityUnavailable
    case transport(TransportFailure)

    public var isRetryable: Bool {
        switch self {
        case .unavailable, .identityUnavailable, .transport, .protocolViolation: true
        case .invalidInput, .forbidden, .conflict, .rejected, .notFound, .signedOut, .signedOutNotWiped: false
        }
    }
}

/// Safety mutations use the signed-in session's requester and its existing refresh and origin policy.
public struct CoreSafetyClient: Sendable {
    public static let maxResolveReportSendersBatchSize = 50
    private let requester: CoreRequester

    public init(requester: CoreRequester) { self.requester = requester }

    private struct ResolveReportSendersRequest: Encodable {
        let channelId: String
        let matrixUserIds: [String]
    }

    public func requestAccountDeletion(reason: String?, idempotencyKey: UUID) async
        -> Result<AccountDeletionReceipt, CoreSafetyError> {
        guard Self.valid(idempotencyKey) else { return .failure(.invalidInput) }
        var fields = ["confirmation": "delete"]
        if let reason {
            let trimmed = reason.trimmingCharacters(in: .whitespacesAndNewlines)
            guard Self.validReason(trimmed) else { return .failure(.invalidInput) }
            fields["reason"] = trimmed
        }
        guard let body = try? JSONEncoder().encode(fields) else { return .failure(.invalidInput) }
        return Self.deletion(await requester.post(path: "/api/v1/me/privacy/deletions", jsonBody: body,
            idempotencyKey: idempotencyKey.uuidString.lowercased()), statuses: [200, 202])
    }

    public func fetchAccountDeletion(requestId: UUID) async -> Result<AccountDeletionReceipt, CoreSafetyError> {
        guard Self.valid(requestId) else { return .failure(.invalidInput) }
        let result = Self.deletion(await requester.get(
            path: "/api/v1/me/privacy/deletions/\(requestId.uuidString.lowercased())"), statuses: [200])
        if case let .success(receipt) = result, receipt.id != requestId { return .failure(.protocolViolation) }
        return result
    }

    public func createAbuseReport(organisationId: UUID, membershipId: UUID, channelId: UUID?, eventId: String?,
                                  reason: String, idempotencyKey: UUID) async
        -> Result<AbuseReportReceipt, CoreSafetyError> {
        let trimmed = reason.trimmingCharacters(in: .whitespacesAndNewlines)
        guard Self.valid(organisationId), Self.valid(membershipId), Self.valid(idempotencyKey),
              channelId.map(Self.valid) ?? true, Self.validReason(trimmed),
              eventId.map({ !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                  && $0.unicodeScalars.count <= 512
                  && !$0.unicodeScalars.contains(where: CharacterSet.controlCharacters.contains) }) ?? true else {
            return .failure(.invalidInput)
        }
        var fields = ["membershipId": membershipId.uuidString.lowercased(), "reason": trimmed]
        fields["channelId"] = channelId?.uuidString.lowercased()
        fields["eventId"] = eventId?.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let body = try? JSONEncoder().encode(fields) else { return .failure(.invalidInput) }
        let reply = await requester.post(
            path: "/api/v1/organisations/\(organisationId.uuidString.lowercased())/workspace/reports",
            jsonBody: body, idempotencyKey: idempotencyKey.uuidString.lowercased())
        return Self.body(reply, statuses: [200, 201]).flatMap { data in
            guard let object = try? StrictJSON.parse(data).object,
                  let id = Self.uuid(object["id"]), let returnedMember = Self.uuid(object["membershipId"]),
                  returnedMember == membershipId, let returnedReason = object["reason"]?.string,
                  returnedReason == trimmed, Self.validReason(returnedReason),
                  let rawStatus = object["status"]?.string,
                  let status = AbuseReportReceipt.Status(rawValue: rawStatus) else {
                return .failure(.protocolViolation)
            }
            return .success(AbuseReportReceipt(id: id, membershipId: returnedMember, reason: returnedReason, status: status))
        }
    }

    public func resolveReportSenders(organisationId: UUID, channelId: UUID, matrixUserIds: [String]) async
        -> Result<[String: UUID], CoreSafetyError> {
        guard Self.valid(organisationId), Self.valid(channelId) else { return .failure(.invalidInput) }
        var seen: Set<String> = []
        var uniqueUserIds: [String] = []
        uniqueUserIds.reserveCapacity(min(matrixUserIds.count, Self.maxResolveReportSendersBatchSize))
        for userId in matrixUserIds {
            guard Self.isValidMatrixUserId(userId) else { return .failure(.invalidInput) }
            if seen.insert(userId).inserted {
                uniqueUserIds.append(userId)
                guard uniqueUserIds.count <= Self.maxResolveReportSendersBatchSize else {
                    return .failure(.invalidInput)
                }
            }
        }
        guard !uniqueUserIds.isEmpty else { return .failure(.invalidInput) }
        let payload = ResolveReportSendersRequest(
            channelId: channelId.uuidString.lowercased(),
            matrixUserIds: uniqueUserIds
        )
        guard let body = try? JSONEncoder().encode(payload) else { return .failure(.invalidInput) }
        let reply = await requester.post(
            path: "/api/v1/organisations/\(organisationId.uuidString.lowercased())/workspace/reports/resolve-senders",
            jsonBody: body
        )
        return Self.body(reply, statuses: [200]).flatMap { data in
            guard let object = try? StrictJSON.parse(data).object,
                  object.count == 2,
                  let returnedChannelId = Self.uuid(object["channelId"]),
                  returnedChannelId == channelId,
                  let membersObject = object["members"]?.object else {
                return .failure(.protocolViolation)
            }
            var resolved: [String: UUID] = [:]
            resolved.reserveCapacity(membersObject.count)
            for (sender, rawMembership) in membersObject {
                guard Self.isValidMatrixUserId(sender),
                      seen.contains(sender),
                      let membershipId = Self.uuid(rawMembership) else {
                    return .failure(.protocolViolation)
                }
                resolved[sender] = membershipId
            }
            return .success(resolved)
        }
    }

    public static func isValidMatrixUserId(_ value: String) -> Bool {
        let bytes = Array(value.utf8)
        guard (4...255).contains(bytes.count),
              bytes.first == 0x40,
              bytes.allSatisfy({ (0x21...0x7E).contains($0) }),
              let colonIndex = bytes.dropFirst().firstIndex(of: 0x3A) else {
            return false
        }
        return colonIndex > 1 && colonIndex + 1 < bytes.count
    }

    private static func valid(_ id: UUID) -> Bool { TrustPolicy.canonicalNonNilUUID(id.uuidString.lowercased()) }
    private static func validReason(_ reason: String) -> Bool {
        (1...500).contains(reason.unicodeScalars.count) && !reason.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }
    private static func uuid(_ value: StrictJSONValue?) -> UUID? {
        guard let text = value?.string, TrustPolicy.canonicalNonNilUUID(text) else { return nil }
        return UUID(uuidString: text)
    }

    private static func deletion(_ reply: CoreReply, statuses: Set<Int>) -> Result<AccountDeletionReceipt, CoreSafetyError> {
        body(reply, statuses: statuses).flatMap { data in
            guard let object = try? StrictJSON.parse(data).object,
                  let id = uuid(object["id"]), object["scope"]?.string == "account",
                  object["kind"]?.string == "deletion", let rawStatus = object["status"]?.string,
                  let status = AccountDeletionStatus(rawValue: rawStatus) else { return .failure(.protocolViolation) }
            return .success(AccountDeletionReceipt(id: id, status: status))
        }
    }

    private static func body(_ reply: CoreReply, statuses: Set<Int>) -> Result<Data, CoreSafetyError> {
        switch reply {
        case let .answered(status, body):
            if statuses.contains(status) { return .success(body) }
            switch status {
            case 404: return .failure(.notFound)
            case 409: return .failure(.conflict)
            case 400, 422: return .failure(.rejected)
            case 429, 500...599: return .failure(.unavailable)
            default: return .failure(.protocolViolation)
            }
        case .forbidden: return .failure(.forbidden)
        case .signedOut: return .failure(.signedOut)
        case .signedOutNotWiped: return .failure(.signedOutNotWiped)
        case .identityUnavailable: return .failure(.identityUnavailable)
        case let .transport(reason): return .failure(.transport(reason))
        case .redirected, .tooLarge, .pathRefused: return .failure(.protocolViolation)
        }
    }
}
