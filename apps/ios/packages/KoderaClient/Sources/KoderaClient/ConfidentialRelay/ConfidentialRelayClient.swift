import CryptoKit
import Foundation
import KoderaDomain

/// Pure Swift HTTP client for Core's `/api/v1/organisations/{orgId}/confidential/*` endpoints.
///
/// Enforces:
/// - Fail-closed debug/staging feature gate (`ConfidentialRelayFeatureGate`).
/// - Verbatim transmission of device-signed UTF-8 JSON bodies (never re-serialized after signing).
/// - Strict per-endpoint request caps (up to `787_456` B) and pre-parse response cap (`524_288` B).
/// - Strict canonical lowercase non-nil UUID validation and `Idempotency-Key` enforcement.
/// - Preservation of relay headers (`Retry-After`, `X-Request-Id`, `X-Kodera-Next-Verification-Revision`,
///   `X-Kodera-Next-Backup-Epoch`, `Idempotency-Replayed`) and `application/problem+json` bodies.
public struct ConfidentialRelayClient: Sendable {
    public static let maxResponseBytes = confidentialResponseByteLimit // 524_288 B
    public static let maxCommitRequestBytes = 786_432
    public static let maxReadOperationRequestBytes = 787_456
    public static let maxSendApplicationRequestBytes = 120_000
    public static let maxKeyBackupRequestBytes = 400_000
    public static let maxKeyPackageRequestBytes = 32_768
    public static let maxVerificationBundleRequestBytes = 8_192
    public static let maxSmallRequestBytes = 4_096

    private let requester: CoreRequester
    public let featureGate: ConfidentialRelayFeatureGate

    public init(
        requester: CoreRequester,
        featureGate: ConfidentialRelayFeatureGate = ConfidentialRelayFeatureGate()
    ) {
        self.requester = requester
        self.featureGate = featureGate
    }

    // MARK: - Device & Key Package Endpoints

    public func registerDevice(
        organisationId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialRegisteredDevice {
        try featureGate.requireEnabled()
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(idempotencyKey) else { throw .invalidInput }
        _ = try validateSignedBody(signedBody, maxBytes: Self.maxSmallRequestBytes)
        let (data, headers) = try await perform(
            method: .post,
            path: "/api/v1/organisations/\(organisationId)/confidential/devices",
            jsonBody: signedBody,
            maxRequestBytes: Self.maxSmallRequestBytes,
            idempotencyKey: idempotencyKey,
            expectedStatus: 201
        )
        let obj = try parseObject(data, required: ["deviceId", "signingKey"])
        let deviceId = try requireUUID(obj["deviceId"])
        let (signingKey, signingKeyB64) = try requireBase64(obj["signingKey"], minBytes: 32, maxBytes: 32)
        return ConfidentialRegisteredDevice(
            deviceId: deviceId,
            signingKey: signingKey,
            signingKeyBase64: signingKeyB64,
            idempotencyReplayed: try parseIdempotencyReplayed(headers.idempotencyReplayed)
        )
    }

    public func revokeDevice(
        organisationId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialRevokedDevice {
        try featureGate.requireEnabled()
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(idempotencyKey) else { throw .invalidInput }
        _ = try validateSignedBody(signedBody, maxBytes: Self.maxSmallRequestBytes)
        let (data, headers) = try await perform(
            method: .post,
            path: "/api/v1/organisations/\(organisationId)/confidential/devices/revoke",
            jsonBody: signedBody,
            maxRequestBytes: Self.maxSmallRequestBytes,
            idempotencyKey: idempotencyKey,
            expectedStatus: 200
        )
        let obj = try parseObject(data, required: ["deviceId", "revoked"])
        let deviceId = try requireUUID(obj["deviceId"])
        let revoked = try requireBool(obj["revoked"])
        guard revoked else { throw .protocolViolation }
        return ConfidentialRevokedDevice(
            deviceId: deviceId,
            revoked: revoked,
            idempotencyReplayed: try parseIdempotencyReplayed(headers.idempotencyReplayed)
        )
    }

    public func publishKeyPackage(
        organisationId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialPublishedKeyPackage {
        try featureGate.requireEnabled()
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(idempotencyKey) else { throw .invalidInput }
        _ = try validateSignedBody(signedBody, maxBytes: Self.maxKeyPackageRequestBytes)
        let (data, headers) = try await perform(
            method: .post,
            path: "/api/v1/organisations/\(organisationId)/confidential/key-packages",
            jsonBody: signedBody,
            maxRequestBytes: Self.maxKeyPackageRequestBytes,
            idempotencyKey: idempotencyKey,
            expectedStatus: 201
        )
        let obj = try parseObject(data, required: ["keyPackageId", "reference", "expiresAt"])
        let keyPackageId = try requireUUID(obj["keyPackageId"])
        let (reference, _) = try requireBase64(obj["reference"], minBytes: 32, maxBytes: 32)
        let expiresAt = try requireTimestamp(obj["expiresAt"])
        return ConfidentialPublishedKeyPackage(
            keyPackageId: keyPackageId,
            reference: reference,
            expiresAt: expiresAt,
            idempotencyReplayed: try parseIdempotencyReplayed(headers.idempotencyReplayed)
        )
    }

    // MARK: - Room & Epoch Endpoints

    public func createRoom(
        organisationId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialRoomCreated {
        try featureGate.requireEnabled()
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(idempotencyKey) else { throw .invalidInput }
        _ = try validateSignedBody(signedBody, maxBytes: Self.maxSmallRequestBytes)
        let (data, headers) = try await perform(
            method: .post,
            path: "/api/v1/organisations/\(organisationId)/confidential/rooms",
            jsonBody: signedBody,
            maxRequestBytes: Self.maxSmallRequestBytes,
            idempotencyKey: idempotencyKey,
            expectedStatus: 201
        )
        let obj = try parseObject(data, required: ["roomId", "algorithm", "epoch", "deviceIds"])
        let roomId = try requireUUID(obj["roomId"])
        guard let rawAlgorithm = obj["algorithm"]?.string,
              let algorithm = ConfidentialRelayAlgorithm(rawValue: rawAlgorithm) else {
            throw .protocolViolation
        }
        let epoch = try requireSafeUInt(obj["epoch"])
        guard epoch == 0 else { throw .protocolViolation }
        let deviceIds = try requireUUIDList(obj["deviceIds"], minCount: 1, maxCount: 1)
        return ConfidentialRoomCreated(
            roomId: roomId,
            algorithm: algorithm,
            epoch: epoch,
            deviceIds: deviceIds,
            idempotencyReplayed: try parseIdempotencyReplayed(headers.idempotencyReplayed)
        )
    }

    public func claimKeyPackage(
        organisationId: String,
        roomId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialKeyPackageClaim {
        try featureGate.requireEnabled()
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(roomId),
              TrustPolicy.canonicalNonNilUUID(idempotencyKey) else { throw .invalidInput }
        _ = try validateSignedBody(signedBody, maxBytes: Self.maxSmallRequestBytes)
        let (data, _) = try await perform(
            method: .post,
            path: "/api/v1/organisations/\(organisationId)/confidential/rooms/\(roomId)/key-packages/claims",
            jsonBody: signedBody,
            maxRequestBytes: Self.maxSmallRequestBytes,
            idempotencyKey: idempotencyKey,
            expectedStatus: 200
        )
        let obj = try parseObject(data, required: ["keyPackageId", "deviceId", "signingKey", "keyPackage", "epoch"])
        let keyPackageId = try requireUUID(obj["keyPackageId"])
        let deviceId = try requireUUID(obj["deviceId"])
        let (publicKey, signingKeyB64) = try requireBase64(obj["signingKey"], minBytes: 32, maxBytes: 32)
        let (keyPackage, _) = try requireBase64(obj["keyPackage"], minBytes: 1, maxBytes: 16_384)
        let epoch = try requireSafeUInt(obj["epoch"])
        return ConfidentialKeyPackageClaim(
            keyPackageId: keyPackageId,
            deviceId: deviceId,
            publicKey: publicKey,
            signingKeyBase64: signingKeyB64,
            keyPackage: keyPackage,
            epoch: epoch
        )
    }

    public func commitEpoch(
        organisationId: String,
        roomId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialEpochCommitted {
        try featureGate.requireEnabled()
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(roomId),
              TrustPolicy.canonicalNonNilUUID(idempotencyKey) else { throw .invalidInput }
        _ = try validateSignedBody(signedBody, maxBytes: Self.maxCommitRequestBytes)
        let (data, _) = try await perform(
            method: .post,
            path: "/api/v1/organisations/\(organisationId)/confidential/rooms/\(roomId)/commits",
            jsonBody: signedBody,
            maxRequestBytes: Self.maxCommitRequestBytes,
            idempotencyKey: idempotencyKey,
            expectedStatus: 201
        )
        let obj = try parseObject(
            data,
            required: ["epoch", "commitEnvelopeId", "commitSequence", "headSequence", "commitSha256"],
            optional: ["deviceIds"]
        )
        let epoch = try requireSafeUInt(obj["epoch"], min: 1)
        let commitEnvelopeId = try requireUUID(obj["commitEnvelopeId"])
        let commitSequence = try requireSafeUInt(obj["commitSequence"], min: 1)
        let headSequence = try requireSafeUInt(obj["headSequence"], min: 1)
        guard headSequence >= commitSequence else { throw .protocolViolation }
        let commitSha256 = try requireSHA256Hex(obj["commitSha256"])
        let deviceIds: [String]?
        if let rawIds = obj["deviceIds"] {
            deviceIds = try requireUUIDList(rawIds, minCount: 1, maxCount: 128)
        } else {
            deviceIds = nil
        }
        return ConfidentialEpochCommitted(
            epoch: epoch,
            commitEnvelopeId: commitEnvelopeId,
            commitSequence: commitSequence,
            headSequence: headSequence,
            deviceIds: deviceIds,
            commitSha256: commitSha256
        )
    }

    public func retireRoomDevice(
        organisationId: String,
        roomId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialRetiredDevice {
        try featureGate.requireEnabled()
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(roomId),
              TrustPolicy.canonicalNonNilUUID(idempotencyKey) else { throw .invalidInput }
        _ = try validateSignedBody(signedBody, maxBytes: Self.maxSmallRequestBytes)
        let (data, headers) = try await perform(
            method: .post,
            path: "/api/v1/organisations/\(organisationId)/confidential/rooms/\(roomId)/participants/retire",
            jsonBody: signedBody,
            maxRequestBytes: Self.maxSmallRequestBytes,
            idempotencyKey: idempotencyKey,
            expectedStatus: 200
        )
        let obj = try parseObject(data, required: ["epoch", "rekeyRequired"], optional: ["deviceId", "roomId"])
        let epoch = try requireSafeUInt(obj["epoch"])
        let rekeyRequired = try requireBool(obj["rekeyRequired"])
        guard rekeyRequired else { throw .protocolViolation }
        let retiredDeviceId: String? = if let rawDeviceId = obj["deviceId"] {
            try requireUUID(rawDeviceId)
        } else {
            nil
        }
        let retiredRoomId: String? = if let rawRoomId = obj["roomId"] {
            try requireUUID(rawRoomId)
        } else {
            nil
        }
        if let retiredRoomId, retiredRoomId != roomId {
            throw .protocolViolation
        }
        return ConfidentialRetiredDevice(
            epoch: epoch,
            rekeyRequired: rekeyRequired,
            deviceId: retiredDeviceId,
            roomId: retiredRoomId,
            idempotencyReplayed: try parseIdempotencyReplayed(headers.idempotencyReplayed)
        )
    }

    public func sendApplication(
        organisationId: String,
        roomId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialEnvelopeAccepted {
        try featureGate.requireEnabled()
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(roomId),
              TrustPolicy.canonicalNonNilUUID(idempotencyKey) else { throw .invalidInput }
        _ = try validateSignedBody(signedBody, maxBytes: Self.maxSendApplicationRequestBytes)
        let (data, headers) = try await perform(
            method: .post,
            path: "/api/v1/organisations/\(organisationId)/confidential/rooms/\(roomId)/envelopes",
            jsonBody: signedBody,
            maxRequestBytes: Self.maxSendApplicationRequestBytes,
            idempotencyKey: idempotencyKey,
            expectedStatus: 201
        )
        let obj = try parseObject(data, required: ["envelopeId", "sequence", "epoch"])
        return ConfidentialEnvelopeAccepted(
            envelopeId: try requireUUID(obj["envelopeId"]),
            sequence: try requireSafeUInt(obj["sequence"], min: 1),
            epoch: try requireSafeUInt(obj["epoch"]),
            idempotencyReplayed: try parseIdempotencyReplayed(headers.idempotencyReplayed)
        )
    }

    public func listEnvelopes(
        organisationId: String,
        roomId: String,
        deviceId: String,
        after: UInt64
    ) async throws(ConfidentialRelayError) -> ConfidentialEnvelopePage {
        try featureGate.requireEnabled()
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(roomId),
              TrustPolicy.canonicalNonNilUUID(deviceId),
              after <= ConfidentialCanonicalJSON.maxSafeInteger else { throw .invalidInput }
        let (data, _) = try await perform(
            method: .get,
            path: "/api/v1/organisations/\(organisationId)/confidential/rooms/\(roomId)/envelopes",
            query: [("deviceId", deviceId), ("after", String(after))],
            expectedStatus: 200
        )
        return try Self.parseEnvelopePage(data, expectedRoomId: roomId, after: after)
    }

    /// Reads Core's durable answer for one signed `commit-epoch` or `claim-key-package` request.
    /// Wraps `signedBody` verbatim inside `{"operation":...,"request":<verbatim>}` and sends NO `Idempotency-Key`.
    public func readOperation(
        organisationId: String,
        roomId: String,
        operationId: String,
        operation: ConfidentialRecordedOperationName,
        signedBody: Data
    ) async throws(ConfidentialRelayError) -> ConfidentialOperationOutcome {
        try featureGate.requireEnabled()
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(roomId),
              TrustPolicy.canonicalNonNilUUID(operationId) else { throw .invalidInput }
        let parsedSigned = try validateSignedBody(signedBody, maxBytes: Self.maxCommitRequestBytes)
        let requestEpoch = try requireSafeUInt(parsedSigned["epoch"], invalidInputError: true)
        var wrapped = Data(capacity: signedBody.count + 48)
        wrapped.append(contentsOf: "{\"operation\":\"\(operation.rawValue)\",\"request\":".utf8)
        wrapped.append(signedBody)
        wrapped.append(UInt8(ascii: "}"))
        guard wrapped.count <= Self.maxReadOperationRequestBytes else { throw .payloadTooLarge }

        let reply = await requester.sendConfidential(
            method: .post,
            path: "/api/v1/organisations/\(organisationId)/confidential/rooms/\(roomId)/operations/\(operationId)",
            jsonBody: wrapped,
            maxRequestBytes: Self.maxReadOperationRequestBytes,
            idempotencyKey: nil
        )
        switch reply {
        case let .answered(status, body, headers):
            if status == 404 {
                return .unknown(operation: operation.kind, requestEpoch: requestEpoch)
            }
            guard status == 200 else {
                throw Self.decodeErrorResponse(status: status, body: body, headers: headers)
            }
            try Self.validateSuccessContentType(headers.contentType)
            return try Self.parseOperationOutcome(body, expectedOperationId: operationId)
        default:
            throw Self.mapNonResponse(reply)
        }
    }

    // MARK: - Discovery, Verification Bundles & Key Backup

    public func discoverRoom(
        organisationId: String,
        roomId: String,
        deviceId: String
    ) async throws(ConfidentialRelayError) -> ConfidentialRoomDiscovery {
        try featureGate.requireEnabled()
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(roomId),
              TrustPolicy.canonicalNonNilUUID(deviceId) else { throw .invalidInput }
        let (data, _) = try await perform(
            method: .get,
            path: "/api/v1/organisations/\(organisationId)/confidential/rooms/\(roomId)/discovery",
            query: [("deviceId", deviceId)],
            expectedStatus: 200
        )
        return try Self.parseRoomDiscovery(data)
    }

    public func publishVerificationBundle(
        organisationId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialPublishedVerificationBundle {
        try featureGate.requireEnabled()
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(idempotencyKey) else { throw .invalidInput }
        let parsedSigned = try validateSignedBody(signedBody, maxBytes: Self.maxVerificationBundleRequestBytes)
        let expectedDeviceId = try requireUUID(parsedSigned["deviceId"], invalidInputError: true)
        let expectedRevision = try requireSafeUInt(parsedSigned["revision"], min: 1, invalidInputError: true)
        let (data, headers) = try await perform(
            method: .post,
            path: "/api/v1/organisations/\(organisationId)/confidential/verification-bundles",
            jsonBody: signedBody,
            maxRequestBytes: Self.maxVerificationBundleRequestBytes,
            idempotencyKey: idempotencyKey,
            expectedStatus: 201
        )
        let obj = try parseObject(data, required: ["deviceId", "revision"])
        let deviceId = try requireUUID(obj["deviceId"])
        let revision = try requireSafeUInt(obj["revision"], min: 1)
        guard deviceId == expectedDeviceId, revision == expectedRevision else {
            throw .protocolViolation
        }
        return ConfidentialPublishedVerificationBundle(
            deviceId: deviceId,
            revision: revision,
            idempotencyReplayed: try parseIdempotencyReplayed(headers.idempotencyReplayed)
        )
    }

    public func getKeyBackup(
        organisationId: String
    ) async throws(ConfidentialRelayError) -> ConfidentialKeyBackup {
        try featureGate.requireEnabled()
        guard TrustPolicy.canonicalNonNilUUID(organisationId) else { throw .invalidInput }
        let (data, _) = try await perform(
            method: .get,
            path: "/api/v1/organisations/\(organisationId)/confidential/key-backup",
            expectedStatus: 200
        )
        let obj = try parseObject(
            data,
            required: ["backupEpoch", "kdfKind", "iterations", "capsuleSha256", "sourceDeviceId", "publishedAt", "capsule"]
        )
        let metadata = try parseKeyBackupMetadata(obj, replayed: false)
        let (capsule, _) = try requireBase64(obj["capsule"], minBytes: 42, maxBytes: Kvkb1.maxRelayCapsuleBytes)
        guard Kvkb1.capsuleSha256(capsule) == metadata.capsuleSha256 else {
            throw .protocolViolation
        }
        return ConfidentialKeyBackup(metadata: metadata, capsule: capsule)
    }

    public func publishKeyBackup(
        organisationId: String,
        signedBody: Data,
        idempotencyKey: String
    ) async throws(ConfidentialRelayError) -> ConfidentialKeyBackupMetadata {
        try featureGate.requireEnabled()
        guard TrustPolicy.canonicalNonNilUUID(organisationId),
              TrustPolicy.canonicalNonNilUUID(idempotencyKey) else { throw .invalidInput }
        _ = try validateSignedBody(signedBody, maxBytes: Self.maxKeyBackupRequestBytes)
        let (data, headers) = try await perform(
            method: .post,
            path: "/api/v1/organisations/\(organisationId)/confidential/key-backup",
            jsonBody: signedBody,
            maxRequestBytes: Self.maxKeyBackupRequestBytes,
            idempotencyKey: idempotencyKey,
            expectedStatus: 201
        )
        let obj = try parseObject(
            data,
            required: ["backupEpoch", "kdfKind", "iterations", "capsuleSha256", "sourceDeviceId", "publishedAt"]
        )
        let replayed = try parseIdempotencyReplayed(headers.idempotencyReplayed)
        return try parseKeyBackupMetadata(obj, replayed: replayed)
    }

    public func deleteKeyBackup(
        organisationId: String
    ) async throws(ConfidentialRelayError) -> ConfidentialDiscardedKeyBackup {
        try featureGate.requireEnabled()
        guard TrustPolicy.canonicalNonNilUUID(organisationId) else { throw .invalidInput }
        let reply = await requester.sendConfidential(
            method: .delete,
            path: "/api/v1/organisations/\(organisationId)/confidential/key-backup"
        )
        switch reply {
        case let .answered(status, body, headers):
            guard status == 204 else {
                throw Self.decodeErrorResponse(status: status, body: body, headers: headers)
            }
            guard body.isEmpty else { throw .protocolViolation }
            let nextEpoch = try Self.parseOptionalPositiveHeader(headers.nextBackupEpoch)
            return ConfidentialDiscardedKeyBackup(nextBackupEpoch: nextEpoch)
        default:
            throw Self.mapNonResponse(reply)
        }
    }

    // MARK: - Transport & Strict Parsers

    private func perform(
        method: ConfidentialHTTPMethod,
        path: String,
        query: [(String, String)] = [],
        jsonBody: Data? = nil,
        maxRequestBytes: Int = confidentialRequestByteLimit,
        idempotencyKey: String? = nil,
        expectedStatus: Int
    ) async throws(ConfidentialRelayError) -> (Data, CoreConfidentialHeaders) {
        let reply = await requester.sendConfidential(
            method: method,
            path: path,
            query: query,
            jsonBody: jsonBody,
            maxRequestBytes: maxRequestBytes,
            idempotencyKey: idempotencyKey
        )
        switch reply {
        case let .answered(status, body, headers):
            guard status == expectedStatus else {
                throw Self.decodeErrorResponse(status: status, body: body, headers: headers)
            }
            try Self.validateSuccessContentType(headers.contentType)
            return (body, headers)
        default:
            throw Self.mapNonResponse(reply)
        }
    }

    private static func mapNonResponse(_ reply: CoreConfidentialReply) -> ConfidentialRelayError {
        switch reply {
        case .answered: return .protocolViolation
        case .tooLarge: return .payloadTooLarge
        case .pathRefused: return .invalidInput
        case .signedOut: return .signedOut
        case .signedOutNotWiped: return .signedOutNotWiped
        case .identityUnavailable: return .identityUnavailable
        case .redirected: return .protocolViolation
        case let .transport(failure): return .transport(failure)
        }
    }

    private static func validateSuccessContentType(_ header: String?) throws(ConfidentialRelayError) {
        guard let header else { throw .protocolViolation }
        let mediaType = header.split(separator: ";", omittingEmptySubsequences: false)
            .first?.trimmingCharacters(in: .whitespaces).lowercased()
        guard mediaType == "application/json" else { throw .protocolViolation }
    }

    private static func decodeErrorResponse(
        status: Int,
        body: Data,
        headers: CoreConfidentialHeaders
    ) -> ConfidentialRelayError {
        let retryHeader = parseRetryAfterHeader(headers.retryAfter)
        let nextVerification = parsePositiveSafeHeader(headers.nextVerificationRevision)
        let nextBackup = parsePositiveSafeHeader(headers.nextBackupEpoch)
        let replayed = headers.idempotencyReplayed == "true"

        let mediaType = headers.contentType?
            .split(separator: ";", omittingEmptySubsequences: false)
            .first?.trimmingCharacters(in: .whitespaces).lowercased()

        if mediaType == "application/problem+json",
           let parsed = try? StrictJSON.parse(body, byteLimit: maxResponseBytes).object,
           let type = parsed["type"]?.string,
           type.hasPrefix(ConfidentialProblemType.prefix),
           let bodyStatus = parsed["status"]?.integer,
           bodyStatus == Int64(status) {
            let title = parsed["title"]?.string
            let detail = parsed["detail"]?.string
            let requestId = parsed["request_id"]?.string ?? headers.requestId
            let retryFromBody = parsed["retry_after_s"]?.integer.flatMap { $0 >= 0 ? $0 : nil }
            let retryAfter = retryHeader ?? retryFromBody
            return .problem(ConfidentialProblem(
                type: type,
                status: status,
                title: title,
                detail: detail,
                requestId: requestId,
                retryAfterSeconds: retryAfter,
                nextVerificationRevision: nextVerification,
                nextBackupEpoch: nextBackup,
                idempotencyReplayed: replayed
            ))
        }

        return .httpStatus(
            status: status,
            retryAfterSeconds: retryHeader,
            nextVerificationRevision: nextVerification,
            nextBackupEpoch: nextBackup
        )
    }

    private func validateSignedBody(
        _ body: Data,
        maxBytes: Int
    ) throws(ConfidentialRelayError) -> [String: StrictJSONValue] {
        guard body.count >= 2 else { throw .invalidInput }
        guard body.count <= maxBytes else { throw .payloadTooLarge }
        guard let value = try? StrictJSON.parse(body, byteLimit: maxBytes),
              let object = value.object else {
            throw .invalidInput
        }
        return object
    }

    static func parseEnvelopePage(
        _ data: Data,
        expectedRoomId: String,
        after: UInt64
    ) throws(ConfidentialRelayError) -> ConfidentialEnvelopePage {
        let obj = try parseObject(data, required: [
            "roomId", "algorithm", "epoch", "rekeyRequired", "hasMore", "nextAfter", "devices", "envelopes",
        ])
        let roomId = try requireUUID(obj["roomId"])
        guard roomId == expectedRoomId,
              obj["algorithm"]?.string == ConfidentialRelayAlgorithm.openMLS.rawValue else {
            throw .protocolViolation
        }
        let epoch = try requireSafeUInt(obj["epoch"])
        let rekeyRequired = try requireBool(obj["rekeyRequired"])
        let hasMore = try requireBool(obj["hasMore"])
        let devices = try parseRoster(obj["devices"])
        guard let rawEnvelopes = obj["envelopes"]?.array, rawEnvelopes.count <= 100 else {
            throw .protocolViolation
        }
        // A non-terminal page with zero envelopes makes no cursor progress; fail closed.
        guard !(hasMore && rawEnvelopes.isEmpty) else {
            throw .protocolViolation
        }
        var previous = after
        var envelopes: [ConfidentialRelayEnvelope] = []
        envelopes.reserveCapacity(rawEnvelopes.count)
        for item in rawEnvelopes {
            let e = try requireObject(
                item,
                required: ["id", "kind", "epoch", "sequence", "senderDeviceId", "ciphertext"],
                optional: ["roster"]
            )
            guard let rawKind = e["kind"]?.string,
                  let kind = ConfidentialEnvelopeKind(rawValue: rawKind) else {
                throw .protocolViolation
            }
            // Roster is admitted ONLY on commit or welcome envelopes.
            if e["roster"] != nil && kind == .application {
                throw .protocolViolation
            }
            let sequence = try requireSafeUInt(e["sequence"], min: 1)
            guard sequence > previous else { throw .protocolViolation }
            previous = sequence
            let (ciphertext, _) = try requireBase64(e["ciphertext"], minBytes: 16, maxBytes: 262_144)
            let roster: [ConfidentialRosterEntry]? = if let rawRoster = e["roster"] {
                try parseRoster(rawRoster)
            } else {
                nil
            }
            envelopes.append(ConfidentialRelayEnvelope(
                id: try requireUUID(e["id"]),
                kind: kind,
                epoch: try requireSafeUInt(e["epoch"]),
                sequence: sequence,
                senderDeviceId: try requireUUID(e["senderDeviceId"]),
                ciphertext: ciphertext,
                roster: roster
            ))
        }
        let nextAfter = try requireSafeUInt(obj["nextAfter"])
        guard nextAfter == previous else { throw .protocolViolation }
        return ConfidentialEnvelopePage(
            roomId: roomId,
            epoch: epoch,
            rekeyRequired: rekeyRequired,
            hasMore: hasMore,
            nextAfter: nextAfter,
            devices: devices,
            envelopes: envelopes
        )
    }

    static func parseOperationOutcome(
        _ data: Data,
        expectedOperationId: String
    ) throws(ConfidentialRelayError) -> ConfidentialOperationOutcome {
        let obj = try parseObject(
            data,
            required: ["idempotencyKey", "roomEpoch", "outcome", "operation", "requestEpoch"],
            optional: ["epoch", "commitSequence", "commitSha256", "targetDeviceId", "keyPackageId", "reason", "status"]
        )
        let idempotencyKey = try requireUUID(obj["idempotencyKey"])
        guard idempotencyKey == expectedOperationId else { throw .protocolViolation }
        guard let rawOp = obj["operation"]?.string,
              let operation = ConfidentialOperationKind(rawValue: rawOp),
              let outcome = obj["outcome"]?.string else {
            throw .protocolViolation
        }
        let requestEpoch = try requireSafeUInt(obj["requestEpoch"])
        let roomEpoch = try requireSafeUInt(obj["roomEpoch"])

        if outcome == "accepted" && operation == .commit {
            let expectedKeys: Set<String> = [
                "idempotencyKey", "roomEpoch", "outcome", "operation", "requestEpoch",
                "epoch", "commitSequence", "commitSha256",
            ]
            guard Set(obj.keys) == expectedKeys else { throw .protocolViolation }
            let epoch = try requireSafeUInt(obj["epoch"], min: 1)
            let commitSequence = try requireSafeUInt(obj["commitSequence"], min: 1)
            let commitSha256 = try requireSHA256Hex(obj["commitSha256"])
            return .acceptedCommit(
                requestEpoch: requestEpoch,
                roomEpoch: roomEpoch,
                epoch: epoch,
                commitSequence: commitSequence,
                commitSha256: commitSha256
            )
        }
        if outcome == "accepted" && operation == .claim {
            let expectedKeys: Set<String> = [
                "idempotencyKey", "roomEpoch", "outcome", "operation", "requestEpoch",
                "epoch", "targetDeviceId", "keyPackageId",
            ]
            guard Set(obj.keys) == expectedKeys else { throw .protocolViolation }
            let epoch = try requireSafeUInt(obj["epoch"])
            let targetDeviceId = try requireUUID(obj["targetDeviceId"])
            let keyPackageId = try requireUUID(obj["keyPackageId"])
            return .acceptedClaim(
                requestEpoch: requestEpoch,
                roomEpoch: roomEpoch,
                epoch: epoch,
                targetDeviceId: targetDeviceId,
                keyPackageId: keyPackageId
            )
        }
        if outcome == "refused", obj["reason"]?.string == "refused" {
            let expectedKeys: Set<String> = [
                "idempotencyKey", "roomEpoch", "outcome", "operation", "requestEpoch",
                "reason", "status",
            ]
            guard Set(obj.keys) == expectedKeys else { throw .protocolViolation }
            let status = try requireSafeUInt(obj["status"], min: 400)
            guard status <= 499, status != 429 else { throw .protocolViolation }
            return .refused(operation: operation, requestEpoch: requestEpoch, roomEpoch: roomEpoch, status: Int(status))
        }
        if outcome == "refused", obj["reason"]?.string == "superseded" {
            let expectedKeys: Set<String> = [
                "idempotencyKey", "roomEpoch", "outcome", "operation", "requestEpoch",
                "reason",
            ]
            guard Set(obj.keys) == expectedKeys, roomEpoch > requestEpoch else { throw .protocolViolation }
            return .superseded(operation: operation, requestEpoch: requestEpoch, roomEpoch: roomEpoch)
        }
        throw .protocolViolation
    }

    static func parseRoomDiscovery(_ data: Data) throws(ConfidentialRelayError) -> ConfidentialRoomDiscovery {
        let obj = try parseObject(data, required: [
            "roomId", "channelId", "epoch", "algorithm", "rekeyRequired",
            "deviceIds", "commitSequence", "commitDigest", "acceptedAt", "verificationBundles",
        ])
        guard obj["algorithm"]?.string == ConfidentialRelayAlgorithm.openMLS.rawValue else {
            throw .protocolViolation
        }
        let deviceIds = try requireUUIDList(obj["deviceIds"], minCount: 0, maxCount: 512)
        guard let rawBundles = obj["verificationBundles"]?.array,
              rawBundles.count <= deviceIds.count else { throw .protocolViolation }
        let deviceSet = Set(deviceIds)
        var seenBundles = Set<String>()
        var bundles: [ConfidentialDiscoveredVerificationBundle] = []
        bundles.reserveCapacity(rawBundles.count)
        for raw in rawBundles {
            let b = try requireObject(raw, required: [
                "deviceId", "revision", "masterKey", "selfSigningKey",
                "crossSigningSignature", "deviceSignature", "signature", "signingKey", "membershipId",
            ])
            let deviceId = try requireUUID(b["deviceId"])
            guard deviceSet.contains(deviceId), seenBundles.insert(deviceId).inserted else {
                throw .protocolViolation
            }
            let (_, masterB64) = try requireBase64(b["masterKey"], minBytes: 32, maxBytes: 32)
            let (_, selfSigningB64) = try requireBase64(b["selfSigningKey"], minBytes: 32, maxBytes: 32)
            let (_, crossSigB64) = try requireBase64(b["crossSigningSignature"], minBytes: 64, maxBytes: 64)
            let (_, deviceSigB64) = try requireBase64(b["deviceSignature"], minBytes: 64, maxBytes: 64)
            let (_, sigB64) = try requireBase64(b["signature"], minBytes: 64, maxBytes: 64)
            let (_, signingKeyB64) = try requireBase64(b["signingKey"], minBytes: 32, maxBytes: 32)
            bundles.append(ConfidentialDiscoveredVerificationBundle(
                deviceId: deviceId,
                revision: try requireSafeUInt(b["revision"], min: 1),
                masterKeyBase64: masterB64,
                selfSigningKeyBase64: selfSigningB64,
                crossSigningSignatureBase64: crossSigB64,
                deviceSignatureBase64: deviceSigB64,
                signatureBase64: sigB64,
                signingKeyBase64: signingKeyB64,
                membershipId: try requireUUID(b["membershipId"])
            ))
        }
        return ConfidentialRoomDiscovery(
            roomId: try requireUUID(obj["roomId"]),
            channelId: try requireUUID(obj["channelId"]),
            epoch: try requireSafeUInt(obj["epoch"]),
            algorithm: .openMLS,
            rekeyRequired: try requireBool(obj["rekeyRequired"]),
            deviceIds: deviceIds,
            commitSequence: try requireSafeUInt(obj["commitSequence"]),
            commitDigest: try requireSHA256Hex(obj["commitDigest"]),
            acceptedAt: try requireTimestamp(obj["acceptedAt"]),
            verificationBundles: bundles
        )
    }

    private func parseKeyBackupMetadata(
        _ obj: [String: StrictJSONValue],
        replayed: Bool
    ) throws(ConfidentialRelayError) -> ConfidentialKeyBackupMetadata {
        let backupEpoch = try requireSafeUInt(obj["backupEpoch"], min: 1)
        guard let kdfKind = obj["kdfKind"]?.string,
              kdfKind == "recovery-key" || kdfKind == "passphrase" else {
            throw .protocolViolation
        }
        let rawIterations = try requireSafeUInt(obj["iterations"])
        guard let iterations = UInt32(exactly: rawIterations) else { throw .protocolViolation }
        if kdfKind == "recovery-key" {
            guard iterations == 0 else { throw .protocolViolation }
        } else {
            guard (600_000...2_000_000).contains(iterations) else { throw .protocolViolation }
        }
        return ConfidentialKeyBackupMetadata(
            backupEpoch: backupEpoch,
            kdfKind: kdfKind,
            iterations: iterations,
            capsuleSha256: try requireSHA256Hex(obj["capsuleSha256"]),
            sourceDeviceId: try requireUUID(obj["sourceDeviceId"]),
            publishedAt: try requireTimestamp(obj["publishedAt"]),
            idempotencyReplayed: replayed
        )
    }

    // MARK: - Primitive Strict Validators

    private static func parseObject(
        _ data: Data,
        required: [String],
        optional: [String] = []
    ) throws(ConfidentialRelayError) -> [String: StrictJSONValue] {
        guard let parsed = try? StrictJSON.parse(data, byteLimit: maxResponseBytes) else {
            throw .protocolViolation
        }
        return try requireObject(parsed, required: required, optional: optional)
    }

    private func parseObject(
        _ data: Data,
        required: [String],
        optional: [String] = []
    ) throws(ConfidentialRelayError) -> [String: StrictJSONValue] {
        try Self.parseObject(data, required: required, optional: optional)
    }

    private static func requireObject(
        _ value: StrictJSONValue,
        required: [String],
        optional: [String] = []
    ) throws(ConfidentialRelayError) -> [String: StrictJSONValue] {
        guard let obj = value.object else { throw .protocolViolation }
        let allowed = Set(required).union(optional)
        guard obj.keys.allSatisfy({ allowed.contains($0) }),
              required.allSatisfy({ obj[$0] != nil }) else {
            throw .protocolViolation
        }
        return obj
    }

    private static func requireUUID(
        _ value: StrictJSONValue?,
        invalidInputError: Bool = false
    ) throws(ConfidentialRelayError) -> String {
        guard let text = value?.string, TrustPolicy.canonicalNonNilUUID(text) else {
            throw invalidInputError ? .invalidInput : .protocolViolation
        }
        return text
    }

    private func requireUUID(
        _ value: StrictJSONValue?,
        invalidInputError: Bool = false
    ) throws(ConfidentialRelayError) -> String {
        try Self.requireUUID(value, invalidInputError: invalidInputError)
    }

    private static func requireSafeUInt(
        _ value: StrictJSONValue?,
        min: UInt64 = 0,
        invalidInputError: Bool = false
    ) throws(ConfidentialRelayError) -> UInt64 {
        guard let raw = value?.integer, raw >= 0 else {
            throw invalidInputError ? .invalidInput : .protocolViolation
        }
        let number = UInt64(raw)
        guard number >= min, number <= ConfidentialCanonicalJSON.maxSafeInteger else {
            throw invalidInputError ? .invalidInput : .protocolViolation
        }
        return number
    }

    private func requireSafeUInt(
        _ value: StrictJSONValue?,
        min: UInt64 = 0,
        invalidInputError: Bool = false
    ) throws(ConfidentialRelayError) -> UInt64 {
        try Self.requireSafeUInt(value, min: min, invalidInputError: invalidInputError)
    }

    private static func requireBool(_ value: StrictJSONValue?) throws(ConfidentialRelayError) -> Bool {
        guard case let .boolean(flag)? = value else { throw .protocolViolation }
        return flag
    }

    private func requireBool(_ value: StrictJSONValue?) throws(ConfidentialRelayError) -> Bool {
        try Self.requireBool(value)
    }

    private static func requireBase64(
        _ value: StrictJSONValue?,
        minBytes: Int,
        maxBytes: Int
    ) throws(ConfidentialRelayError) -> (Data, String) {
        guard let text = value?.string,
              !text.isEmpty,
              text.utf8.count % 4 == 0,
              text.utf8.count <= 4 * ((maxBytes + 2) / 3),
              let decoded = Data(base64Encoded: text),
              (minBytes...maxBytes).contains(decoded.count),
              decoded.base64EncodedString() == text else {
            throw .protocolViolation
        }
        return (decoded, text)
    }

    private func requireBase64(
        _ value: StrictJSONValue?,
        minBytes: Int,
        maxBytes: Int
    ) throws(ConfidentialRelayError) -> (Data, String) {
        try Self.requireBase64(value, minBytes: minBytes, maxBytes: maxBytes)
    }

    private static func requireSHA256Hex(_ value: StrictJSONValue?) throws(ConfidentialRelayError) -> String {
        guard let text = value?.string,
              text.utf8.count == 64,
              text.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }) else {
            throw .protocolViolation
        }
        return text
    }

    private func requireSHA256Hex(_ value: StrictJSONValue?) throws(ConfidentialRelayError) -> String {
        try Self.requireSHA256Hex(value)
    }

    private static func requireTimestamp(_ value: StrictJSONValue?) throws(ConfidentialRelayError) -> String {
        guard let text = value?.string,
              !text.isEmpty,
              text.utf8.count <= 64,
              text.utf8.allSatisfy({ $0 >= 0x20 && $0 <= 0x7E }) else {
            throw .protocolViolation
        }
        return text
    }

    private func requireTimestamp(_ value: StrictJSONValue?) throws(ConfidentialRelayError) -> String {
        try Self.requireTimestamp(value)
    }

    private static func requireUUIDList(
        _ value: StrictJSONValue?,
        minCount: Int,
        maxCount: Int
    ) throws(ConfidentialRelayError) -> [String] {
        guard let items = value?.array,
              (minCount...maxCount).contains(items.count) else {
            throw .protocolViolation
        }
        var seen = Set<String>()
        var result: [String] = []
        result.reserveCapacity(items.count)
        for item in items {
            let uuid = try requireUUID(item)
            guard seen.insert(uuid).inserted else { throw .protocolViolation }
            result.append(uuid)
        }
        return result
    }

    private func requireUUIDList(
        _ value: StrictJSONValue?,
        minCount: Int,
        maxCount: Int
    ) throws(ConfidentialRelayError) -> [String] {
        try Self.requireUUIDList(value, minCount: minCount, maxCount: maxCount)
    }

    private static func parseRoster(_ value: StrictJSONValue?) throws(ConfidentialRelayError) -> [ConfidentialRosterEntry] {
        guard let items = value?.array, (1...128).contains(items.count) else {
            throw .protocolViolation
        }
        var seen = Set<String>()
        var entries: [ConfidentialRosterEntry] = []
        entries.reserveCapacity(items.count)
        for item in items {
            let obj = try requireObject(item, required: ["deviceId", "signingKey"])
            let deviceId = try requireUUID(obj["deviceId"])
            guard seen.insert(deviceId).inserted else { throw .protocolViolation }
            let (publicKey, signingKeyB64) = try requireBase64(obj["signingKey"], minBytes: 32, maxBytes: 32)
            entries.append(ConfidentialRosterEntry(
                deviceId: deviceId,
                publicKey: publicKey,
                signingKeyBase64: signingKeyB64
            ))
        }
        return entries
    }

    private func parseIdempotencyReplayed(_ header: String?) throws(ConfidentialRelayError) -> Bool {
        guard let header else { return false }
        guard header == "true" else { throw .protocolViolation }
        return true
    }

    private static func parseOptionalPositiveHeader(_ raw: String?) throws(ConfidentialRelayError) -> UInt64? {
        guard let raw else { return nil }
        guard let parsed = parsePositiveSafeHeader(raw) else { throw .protocolViolation }
        return parsed
    }

    static func parsePositiveSafeHeader(_ raw: String?) -> UInt64? {
        guard let raw else { return nil }
        let bytes = Array(raw.utf8)
        guard (1...16).contains(bytes.count),
              bytes[0] >= UInt8(ascii: "1") && bytes[0] <= UInt8(ascii: "9"),
              bytes.allSatisfy({ $0 >= UInt8(ascii: "0") && $0 <= UInt8(ascii: "9") }),
              let parsed = UInt64(raw),
              parsed >= 1,
              parsed <= ConfidentialCanonicalJSON.maxSafeInteger else {
            return nil
        }
        return parsed
    }

    static func parseRetryAfterHeader(_ raw: String?) -> Int64? {
        guard let raw else { return nil }
        let bytes = Array(raw.utf8)
        guard (1...10).contains(bytes.count),
              bytes.allSatisfy({ $0 >= UInt8(ascii: "0") && $0 <= UInt8(ascii: "9") }),
              let parsed = Int64(raw),
              parsed >= 0 else {
            return nil
        }
        return parsed
    }
}
