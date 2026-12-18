import CryptoKit
import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import XCTest
import KoderaDomain
@testable import KoderaClient

private final class ParityMockState: @unchecked Sendable {
    private let lock = NSLock()
    var handler: (@Sendable (URLRequest) throws -> (Int, [String: String], Data))?
    var recorded: [ParityMockURLProtocol.RequestRecord] = []

    func install(_ newHandler: @escaping @Sendable (URLRequest) throws -> (Int, [String: String], Data)) {
        lock.withLock {
            handler = newHandler
            recorded = []
        }
    }

    func recordAndGetHandler(_ record: ParityMockURLProtocol.RequestRecord) -> (@Sendable (URLRequest) throws -> (Int, [String: String], Data))? {
        lock.withLock {
            recorded.append(record)
            return handler
        }
    }

    func requests() -> [ParityMockURLProtocol.RequestRecord] {
        lock.withLock { recorded }
    }
}

private final class ParityMockURLProtocol: URLProtocol {
    struct RequestRecord: Sendable {
        let method: String
        let url: URL
        let headers: [String: String]
        let body: Data?
    }

    private static let state = ParityMockState()

    static func install(_ newHandler: @escaping @Sendable (URLRequest) throws -> (Int, [String: String], Data)) {
        state.install(newHandler)
    }

    static func requests() -> [RequestRecord] {
        state.requests()
    }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        let bodyData = Self.readBody(of: request)
        let record = RequestRecord(
            method: request.httpMethod ?? "GET",
            url: request.url!,
            headers: request.allHTTPHeaderFields ?? [:],
            body: bodyData
        )
        let currentHandler = Self.state.recordAndGetHandler(record)
        guard let currentHandler else {
            client?.urlProtocol(self, didFailWithError: URLError(.badServerResponse))
            return
        }
        var enrichedRequest = request
        if enrichedRequest.httpBody == nil, let bodyData {
            enrichedRequest.httpBody = bodyData
        }
        do {
            let (status, headers, data) = try currentHandler(enrichedRequest)
            let response = HTTPURLResponse(
                url: request.url!,
                statusCode: status,
                httpVersion: "HTTP/1.1",
                headerFields: headers
            )!
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: data)
            client?.urlProtocolDidFinishLoading(self)
        } catch {
            client?.urlProtocol(self, didFailWithError: error)
        }
    }

    override func stopLoading() {}

    private static func readBody(of request: URLRequest) -> Data? {
        if let body = request.httpBody { return body }
        guard let stream = request.httpBodyStream else { return nil }
        stream.open()
        defer { stream.close() }
        var data = Data()
        let bufferSize = 4096
        let buffer = UnsafeMutablePointer<UInt8>.allocate(capacity: bufferSize)
        defer { buffer.deallocate() }
        while stream.hasBytesAvailable {
            let count = stream.read(buffer, maxLength: bufferSize)
            if count > 0 {
                data.append(buffer, count: count)
            } else {
                break
            }
        }
        return data.isEmpty ? nil : data
    }
}

private struct ParityFakeTokens: AccessTokenProvider {
    func accessToken(forceRefresh: Bool) async throws(AccessTokenFailure) -> AccessToken {
        AccessToken(value: "core-token-parity", session: 1)
    }
    func signOut() async throws(SessionNotWiped) {}
    func endSessionLocally(servedBy session: UInt64) async throws(SessionNotWiped) {}
}

@MainActor
final class MobileParityClientTests: XCTestCase {
    private nonisolated static let orgId = "6f1d2e3c-8a4b-4c5d-9e6f-0a1b2c3d4e5f"
    private nonisolated static let channelId = "0192f3a4-5b6c-7d8e-9f01-23456789abcf"
    private nonisolated static let attachmentId = "0192f3a4-5b6c-7d8e-9f01-23456789abe1"
    private nonisolated static let inviteId = "0192f3a4-5b6c-7d8e-9f01-23456789abe2"
    private nonisolated static let hsOrigin = "https://atelier.kodera.test"
    private nonisolated static let matrixToken = "syt_parity_token_123"
    private nonisolated static let ownUserId = "@me:atelier.kodera.test"

    private var orgId: String { Self.orgId }
    private var channelId: String { Self.channelId }
    private var attachmentId: String { Self.attachmentId }
    private var inviteId: String { Self.inviteId }
    private var hsOrigin: String { Self.hsOrigin }
    private var matrixToken: String { Self.matrixToken }
    private var ownUserId: String { Self.ownUserId }

    private func makeRequester() throws -> CoreRequester {
        try CoreRequester(
            coreApiOrigin: "https://core.kodera.test",
            loopback: .refuse,
            tokens: ParityFakeTokens(),
            protocolClass: ParityMockURLProtocol.self,
            timeout: 5
        )
    }

    // MARK: - B3 Capabilities

    func testWorkspaceCapabilitiesPersistAllFlagsAndRejectNullBooleans() throws {
        let json = """
        {
          "organisation_id": "\(orgId)",
          "state": "initialised",
          "setup": {"state": "ready", "reason": null},
          "can_initialise": false,
          "id": "0192f3a4-5b6c-7d8e-9f01-23456789abcd",
          "display_name": "Atelier Studio",
          "logo_url": "https://cdn.kodera.test/logo.png",
          "default_ui_mode": "messages",
          "default_channel_id": "\(channelId)",
          "allow_member_channel_creation": true,
          "allow_member_invites": true,
          "allow_link_previews": false,
          "can_invite": true,
          "can_create_channel": false,
          "can_manage_workspace": true,
          "categories": [],
          "uncategorised_channels": [
            {
              "id": "\(channelId)",
              "kind": "text",
              "name": "general",
              "template_key": "general",
              "topic": "",
              "lifecycle": "active",
              "room_state": "ready",
              "is_confidential": false,
              "can_invite": true
            }
          ]
        }
        """
        let snapshot = try CoreWorkspaceClient.decode(Data(json.utf8), organisationId: orgId)
        XCTAssertEqual(snapshot.displayName, "Atelier Studio")
        XCTAssertEqual(snapshot.logoUrl, "https://cdn.kodera.test/logo.png")
        XCTAssertEqual(snapshot.defaultUiMode, "messages")
        XCTAssertEqual(snapshot.defaultChannelId, channelId)
        XCTAssertTrue(snapshot.allowMemberChannelCreation)
        XCTAssertTrue(snapshot.allowMemberInvites)
        XCTAssertFalse(snapshot.allowLinkPreviews)
        XCTAssertTrue(snapshot.effectiveCanInvite)
        XCTAssertFalse(snapshot.effectiveCanCreateChannel)
        XCTAssertTrue(snapshot.effectiveCanManageWorkspace)
        XCTAssertEqual(snapshot.uncategorisedChannels.first?.effectiveCanInvite, true)

        // JSON null for boolean capability flags must be rejected strictly.
        let badNullBool = json.replacingOccurrences(of: "\"allow_member_invites\": true", with: "\"allow_member_invites\": null")
        XCTAssertThrowsError(try CoreWorkspaceClient.decode(Data(badNullBool.utf8), organisationId: orgId))

        let badChannelNullBool = json.replacingOccurrences(of: "\"can_invite\": true", with: "\"can_invite\": null")
        XCTAssertThrowsError(try CoreWorkspaceClient.decode(Data(badChannelNullBool.utf8), organisationId: orgId))
    }

    func testMatrixFetchCapabilitiesFailsClosedOnMissingFields() async throws {
        ParityMockURLProtocol.install { _ in
            (200, ["Content-Type": "application/json"], Data(#"{"capabilities":{"m.room_versions":{"default":"11","available":{"11":"stable"}}}}"#.utf8))
        }
        let client = MatrixRoomClient(
            coreRequester: try makeRequester(),
            loopback: .refuse,
            protocolClass: ParityMockURLProtocol.self
        )
        let caps = try await client.fetchCapabilities(homeserverOrigin: hsOrigin, matrixAccessToken: matrixToken)
        XCTAssertFalse(caps.canChangePassword)
        XCTAssertEqual(caps.defaultRoomVersion, "11")
        XCTAssertEqual(caps.availableRoomVersions["11"], "stable")
    }

    // MARK: - B5 Attachments Download, Integrity, Cancel & DM roomId

    func testAttachmentResolveDownloadVerifiesSizeAndSha256WithoutCredentials() async throws {
        let payload = Data("hello-ordinary-attachment".utf8)
        let digest = SHA256.hash(data: payload).map { String(format: "%02x", $0) }.joined()
        let downloadURLString = "https://storage.kodera.test/bucket/item?sig=abc"

        ParityMockURLProtocol.install { req in
            if req.url?.host == "core.kodera.test" {
                let json = """
                {
                  "id": "\(Self.attachmentId)",
                  "filename": "notes.txt",
                  "contentType": "text/plain",
                  "sizeBytes": \(payload.count),
                  "sha256": "\(digest)",
                  "downloadUrl": "\(downloadURLString)",
                  "expiresAt": "2027-01-01T00:00:00Z",
                  "disposition": "attachment"
                }
                """
                return (200, ["Content-Type": "application/json"], Data(json.utf8))
            }
            // Storage request must carry zero Authorization header.
            XCTAssertNil(req.value(forHTTPHeaderField: "Authorization"))
            return (200, ["Content-Type": "text/plain"], payload)
        }

        let client = MatrixRoomClient(
            coreRequester: try makeRequester(),
            loopback: .refuse,
            protocolClass: ParityMockURLProtocol.self
        )
        let resolved = try await client.resolveAttachmentDownload(organisationId: orgId, attachmentId: attachmentId)
        XCTAssertEqual(resolved.sizeBytes, payload.count)
        XCTAssertEqual(resolved.sha256, digest)

        let bytes = try await client.downloadAttachmentBytes(
            resolution: resolved,
            expectedSha256: digest,
            expectedSizeBytes: payload.count
        )
        XCTAssertEqual(bytes, payload)

        // Tampered bytes must fail SHA-256 verification before returning.
        ParityMockURLProtocol.install { _ in
            (200, ["Content-Type": "text/plain"], Data("hello-TAMPERED-attachment".utf8))
        }
        do {
            _ = try await client.downloadAttachmentBytes(resolution: resolved, expectedSha256: digest, expectedSizeBytes: payload.count)
            XCTFail("Expected protocolViolation on SHA-256 mismatch")
        } catch let failure {
            XCTAssertEqual(failure, .protocolViolation)
        }
    }

    func testAttachmentResolveRejectsNonHttpsOrCredentialsInDownloadUrl() async throws {
        let digest = String(repeating: "a", count: 64)
        for badURL in [
            "http://storage.kodera.test/file",
            "https://user:pass@storage.kodera.test/file",
            "https://storage.kodera.test/file#frag",
        ] {
            ParityMockURLProtocol.install { _ in
                let json = """
                {
                  "id": "\(Self.attachmentId)",
                  "filename": "notes.txt",
                  "contentType": "text/plain",
                  "sizeBytes": 12,
                  "sha256": "\(digest)",
                  "downloadUrl": "\(badURL)",
                  "expiresAt": "2027-01-01T00:00:00Z",
                  "disposition": "attachment"
                }
                """
                return (200, ["Content-Type": "application/json"], Data(json.utf8))
            }
            let client = MatrixRoomClient(
                coreRequester: try makeRequester(),
                loopback: .refuse,
                protocolClass: ParityMockURLProtocol.self
            )
            do {
                _ = try await client.resolveAttachmentDownload(organisationId: orgId, attachmentId: attachmentId)
                XCTFail("Expected rejection for \(badURL)")
            } catch let failure {
                XCTAssertEqual(failure, .protocolViolation)
            }
        }
    }

    func testCancelAttachmentUploadSendsDeleteAndDmUploadFailsClosedWithoutVerifiedOrigin() async throws {
        ParityMockURLProtocol.install { req in
            XCTAssertEqual(req.httpMethod, "DELETE")
            XCTAssertEqual(req.url?.path, "/api/v1/organisations/\(Self.orgId)/workspace/attachments/\(Self.attachmentId)")
            return (204, [:], Data())
        }
        let client = MatrixRoomClient(
            coreRequester: try makeRequester(),
            loopback: .refuse,
            protocolClass: ParityMockURLProtocol.self
        )
        try await client.cancelAttachmentUpload(organisationId: orgId, attachmentId: attachmentId)

        let payload = try AttachmentUploadPayload(filename: "doc.txt", contentType: .plainText, data: Data("hi".utf8))
        do {
            _ = try await client.uploadAttachment(
                organisationId: orgId,
                channelId: nil,
                roomId: "!dm1:atelier.kodera.test",
                homeserverOrigin: nil,
                payload: payload
            )
            XCTFail("Expected fail-closed plaintextForbidden when origin is uncached")
        } catch let failure {
            XCTAssertEqual(failure, .plaintextForbidden)
        }
    }

    // MARK: - B6 Direct Messages

    func testCreateDirectRoomMatchesSynapsePolicyAndSetsHistoryVisibility() async throws {
        let roomId = "!dmCreated:atelier.kodera.test"
        ParityMockURLProtocol.install { req in
            if req.url?.path == "/_matrix/client/v3/createRoom" {
                let obj = try XCTUnwrap(JSONSerialization.jsonObject(with: req.httpBody ?? Data()) as? [String: Any])
                XCTAssertEqual(obj["is_direct"] as? Bool, true)
                XCTAssertEqual(obj["preset"] as? String, "private_chat")
                XCTAssertEqual(obj["visibility"] as? String, "private")
                XCTAssertNil(obj["initial_state"], "kodera_synapse_policy forbids initial_state on member DM createRoom")
                XCTAssertEqual(obj["invite"] as? [String], ["@bob:atelier.kodera.test"])
                return (200, ["Content-Type": "application/json"], Data(#"{"room_id":"!dmCreated:atelier.kodera.test"}"#.utf8))
            }
            if req.url?.absoluteString.hasSuffix("/state/m.room.history_visibility/") == true {
                let obj = try XCTUnwrap(JSONSerialization.jsonObject(with: req.httpBody ?? Data()) as? [String: Any])
                XCTAssertEqual(obj["history_visibility"] as? String, "invited")
                return (200, ["Content-Type": "application/json"], Data(#"{"event_id":"$hv1"}"#.utf8))
            }
            return (404, [:], Data())
        }

        let client = MatrixRoomClient(
            coreRequester: try makeRequester(),
            loopback: .refuse,
            protocolClass: ParityMockURLProtocol.self
        )
        let created = try await client.createDirectRoom(
            homeserverOrigin: hsOrigin,
            matrixAccessToken: matrixToken,
            ownUserId: ownUserId,
            invitees: ["@bob:atelier.kodera.test"]
        )
        XCTAssertEqual(created, roomId)
        try await client.setRoomHistoryVisibility(
            homeserverOrigin: hsOrigin,
            matrixAccessToken: matrixToken,
            roomId: created,
            visibility: "invited"
        )
        let urls = ParityMockURLProtocol.requests().map(\.url.absoluteString)
        XCTAssertEqual(urls.count, 2)
        XCTAssertTrue(urls[0].hasSuffix("/_matrix/client/v3/createRoom"))
        XCTAssertTrue(urls[1].hasSuffix("/state/m.room.history_visibility/"))
    }

    func testOpenOrCreateDirectRoomNeverRepeatsCreateRoomOnAuthRetryAndRejectsEmptyKnownJoinedReuse() async throws {
        final class RetryCounter: @unchecked Sendable {
            private let lock = NSLock()
            var createCalls = 0
            var historyVisibilityCalls = 0
            var refreshCalls = 0
            func incCreate() -> Int { lock.withLock { createCalls += 1; return createCalls } }
            func incHistory() -> Int { lock.withLock { historyVisibilityCalls += 1; return historyVisibilityCalls } }
            func incRefresh() -> Int { lock.withLock { refreshCalls += 1; return refreshCalls } }
            func snapshot() -> (Int, Int, Int) { lock.withLock { (createCalls, historyVisibilityCalls, refreshCalls) } }
        }
        let counter = RetryCounter()
        let existingUnjoinedRoom = "!staleUnjoined:atelier.kodera.test"
        let newlyCreatedRoom = "!freshDm:atelier.kodera.test"

        ParityMockURLProtocol.install { req in
            let path = req.url?.path ?? ""
            let auth = req.value(forHTTPHeaderField: "Authorization")
            if path == "/.well-known/matrix/client" {
                return (404, [:], Data())
            }
            if path.hasSuffix("/account_data/m.direct") && req.httpMethod == "GET" {
                // `m.direct` lists a stale room that is NOT in `knownJoinedRoomIds` -> MUST NOT be reused when knownJoinedRoomIds is empty!
                let body = #"{"@bob:atelier.kodera.test":["\#(existingUnjoinedRoom)"]}"#
                return (200, ["Content-Type": "application/json"], Data(body.utf8))
            }
            if path == "/_matrix/client/v3/createRoom" {
                _ = counter.incCreate()
                return (200, ["Content-Type": "application/json"], Data(#"{"room_id":"\#(newlyCreatedRoom)"}"#.utf8))
            }
            if req.url?.absoluteString.hasSuffix("/state/m.room.history_visibility/") == true {
                let attempt = counter.incHistory()
                if attempt == 1 {
                    XCTAssertEqual(auth, "Bearer tok_old")
                    return (401, ["Content-Type": "application/json"], Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8))
                }
                XCTAssertEqual(auth, "Bearer tok_new")
                return (200, ["Content-Type": "application/json"], Data(#"{"event_id":"$hv2"}"#.utf8))
            }
            if path == "/_matrix/client/v3/refresh" {
                _ = counter.incRefresh()
                return (200, ["Content-Type": "application/json"], Data(#"{"access_token":"tok_new","refresh_token":"ref_new"}"#.utf8))
            }
            if path.hasSuffix("/account_data/m.direct") && req.httpMethod == "PUT" {
                XCTAssertEqual(auth, "Bearer tok_new")
                return (200, ["Content-Type": "application/json"], Data("{}".utf8))
            }
            return (404, [:], Data())
        }

        let initialSession = try PersistedMatrixSession(
            homeserverOrigin: hsOrigin,
            serverName: "atelier.kodera.test",
            userId: ownUserId,
            deviceId: "DEV01",
            accessToken: "tok_old",
            refreshToken: "ref_old"
        )
        let vaultData = try initialSession.encodeVaultData()
        let roomClient = MatrixRoomClient(
            coreRequester: try makeRequester(),
            loopback: .refuse,
            protocolClass: ParityMockURLProtocol.self
        )
        let transport = MatrixChannelConversationTransport(
            roomClient: roomClient,
            organisationId: orgId,
            organisationSlug: "atelier",
            matrixDomain: "kodera.test",
            vaultDeviceId: "DEV01",
            initialExpectedSubject: "me",
            expectedSubjectProvider: { "me" },
            ssoAuthorizer: { _ throws(MatrixClientFailure) in throw .interactionRequired },
            loadVault: { _, _ in vaultData },
            saveVault: { _, _, _, _, _ in true }
        )

        // Fire two concurrent creation attempts for the same participant set -> must coalesce to ONE createRoom!
        async let r1 = transport.openOrCreateDirectRoom(invitees: ["@bob:atelier.kodera.test"], knownJoinedRoomIds: [])
        async let r2 = transport.openOrCreateDirectRoom(invitees: ["@bob:atelier.kodera.test"], knownJoinedRoomIds: [])
        let (room1, room2) = try await (r1, r2)

        XCTAssertEqual(room1, newlyCreatedRoom)
        XCTAssertEqual(room2, newlyCreatedRoom)
        let (creates, histories, refreshes) = counter.snapshot()
        XCTAssertEqual(creates, 1, "Auth retry on history_visibility and concurrent calls MUST NEVER call createRoom twice")
        XCTAssertEqual(histories, 2)
        XCTAssertEqual(refreshes, 1)
    }

    func testBindDirectRoomSecurityRefusesCoreChannelAndPreservesExistingState() async throws {
        let client = MatrixRoomClient(
            coreRequester: try makeRequester(),
            loopback: .refuse,
            protocolClass: ParityMockURLProtocol.self
        )
        let coreChannelRoom = "!coreChan:atelier.kodera.test"
        await client.bindChannelSecurity(
            organisationId: orgId,
            channelId: channelId,
            origin: hsOrigin,
            roomId: coreChannelRoom,
            isConfidential: true
        )
        do {
            try await client.bindDirectRoomSecurity(origin: hsOrigin, roomId: coreChannelRoom)
            XCTFail("Expected invalidInput when attempting to bind a Core channel room as a DM")
        } catch let failure {
            XCTAssertEqual(failure, .invalidInput)
        }
        let stillBlocked = await client.isRoomEncryptionBlocked(origin: hsOrigin, roomId: coreChannelRoom)
        XCTAssertTrue(stillBlocked)
    }

    func testSharedCoreChannelRoomRegistryRefusesChannelRoomAcrossSeparateClients() async throws {
        let registry = CoreChannelRoomRegistry()
        let channelClient = MatrixRoomClient(
            coreRequester: try makeRequester(),
            loopback: .refuse,
            coreChannelRoomRegistry: registry,
            protocolClass: ParityMockURLProtocol.self
        )
        let dmClient = MatrixRoomClient(
            coreRequester: try makeRequester(),
            loopback: .refuse,
            coreChannelRoomRegistry: registry,
            protocolClass: ParityMockURLProtocol.self
        )
        let coreChannelRoom = "!crossTransportChan:atelier.kodera.test"
        await channelClient.bindChannelSecurity(
            organisationId: orgId,
            channelId: channelId,
            origin: hsOrigin,
            roomId: coreChannelRoom,
            isConfidential: false
        )
        do {
            try await dmClient.bindDirectRoomSecurity(origin: hsOrigin, roomId: coreChannelRoom)
            XCTFail("Separate DM client sharing CoreChannelRoomRegistry must refuse Core channel room")
        } catch let failure {
            XCTAssertEqual(failure, .invalidInput)
        }
    }

    func testOpenOrCreateDirectRoomReusesPendingRoomAfterNonAuthPartialFailure() async throws {
        final class PartialFailCounter: @unchecked Sendable {
            private let lock = NSLock()
            var createCalls = 0
            var historyCalls = 0
            func incCreate() -> Int { lock.withLock { createCalls += 1; return createCalls } }
            func incHistory() -> Int { lock.withLock { historyCalls += 1; return historyCalls } }
            func snapshot() -> (Int, Int) { lock.withLock { (createCalls, historyCalls) } }
        }
        let counter = PartialFailCounter()
        let createdRoom = "!pendingReuse:atelier.kodera.test"

        ParityMockURLProtocol.install { req in
            let path = req.url?.path ?? ""
            if path == "/.well-known/matrix/client" { return (404, [:], Data()) }
            if path.hasSuffix("/account_data/m.direct") && req.httpMethod == "GET" {
                return (404, ["Content-Type": "application/json"], Data(#"{"errcode":"M_NOT_FOUND"}"#.utf8))
            }
            if path == "/_matrix/client/v3/createRoom" {
                _ = counter.incCreate()
                return (200, ["Content-Type": "application/json"], Data(#"{"room_id":"\#(createdRoom)"}"#.utf8))
            }
            if req.url?.absoluteString.hasSuffix("/state/m.room.history_visibility/") == true {
                if counter.incHistory() == 1 {
                    return (503, ["Content-Type": "application/json"], Data(#"{"errcode":"M_UNKNOWN"}"#.utf8))
                }
                return (200, ["Content-Type": "application/json"], Data(#"{"event_id":"$hvOk"}"#.utf8))
            }
            if path.hasSuffix("/account_data/m.direct") && req.httpMethod == "PUT" {
                return (200, ["Content-Type": "application/json"], Data("{}".utf8))
            }
            return (404, [:], Data())
        }

        let roomClient = MatrixRoomClient(
            coreRequester: try makeRequester(),
            loopback: .refuse,
            protocolClass: ParityMockURLProtocol.self
        )
        let transport = MatrixChannelConversationTransport(
            ownUserId: ownUserId,
            roomClient: roomClient,
            organisationSlug: "atelier",
            matrixDomain: "kodera.test",
            matrixServerName: "atelier.kodera.test",
            matrixAccessToken: matrixToken
        )

        // First attempt creates room then fails with 503 on history_visibility.
        do {
            _ = try await transport.openOrCreateDirectRoom(invitees: ["@carol:atelier.kodera.test"], knownJoinedRoomIds: [])
            XCTFail("Expected 503 failure on first attempt")
        } catch let failure {
            XCTAssertEqual(failure, .serviceUnavailable)
        }

        // Second attempt must reuse pending room and NEVER call POST /createRoom a second time!
        let finalRoomId = try await transport.openOrCreateDirectRoom(invitees: ["@carol:atelier.kodera.test"], knownJoinedRoomIds: [])
        XCTAssertEqual(finalRoomId, createdRoom)
        let (creates, histories) = counter.snapshot()
        XCTAssertEqual(creates, 1, "Retrying after partial failure must reuse pending room instead of creating a duplicate")
        XCTAssertEqual(histories, 2)
    }

    func testConcurrent401AuthRecoveryCoalescesAcrossDifferentPromptFlags() async throws {
        final class RefreshCounter: @unchecked Sendable {
            private let lock = NSLock()
            var refreshCalls = 0
            var initial401s = 0
            let gate = DispatchSemaphore(value: 0)
            func incRefresh() { lock.withLock { refreshCalls += 1 } }
            func inc401() -> Int { lock.withLock { initial401s += 1; return initial401s } }
            func refreshes() -> Int { lock.withLock { refreshCalls } }
        }
        let counter = RefreshCounter()

        ParityMockURLProtocol.install { req in
            let path = req.url?.path ?? ""
            let auth = req.value(forHTTPHeaderField: "Authorization")
            if path == "/.well-known/matrix/client" { return (404, [:], Data()) }
            if path == "/_matrix/client/v3/refresh" {
                counter.incRefresh()
                // Hold briefly so the second concurrent 401 joins the same in-flight recovery task.
                Thread.sleep(forTimeInterval: 0.05)
                return (200, ["Content-Type": "application/json"], Data(#"{"access_token":"tok_coalesced","refresh_token":"ref_2"}"#.utf8))
            }
            if auth == "Bearer tok_expired" {
                _ = counter.inc401()
                return (401, ["Content-Type": "application/json"], Data(#"{"errcode":"M_UNKNOWN_TOKEN"}"#.utf8))
            }
            if path.hasSuffix("/account_data/m.direct") {
                return (200, ["Content-Type": "application/json"], Data("{}".utf8))
            }
            if path == "/_matrix/client/v3/capabilities" {
                return (200, ["Content-Type": "application/json"], Data(#"{"capabilities":{}}"#.utf8))
            }
            return (404, [:], Data())
        }

        let initialSession = try PersistedMatrixSession(
            homeserverOrigin: hsOrigin,
            serverName: "atelier.kodera.test",
            userId: ownUserId,
            deviceId: "DEV02",
            accessToken: "tok_expired",
            refreshToken: "ref_1"
        )
        let vaultData = try initialSession.encodeVaultData()
        let roomClient = MatrixRoomClient(
            coreRequester: try makeRequester(),
            loopback: .refuse,
            protocolClass: ParityMockURLProtocol.self
        )
        let transport = MatrixChannelConversationTransport(
            roomClient: roomClient,
            organisationId: orgId,
            organisationSlug: "atelier",
            matrixDomain: "kodera.test",
            vaultDeviceId: "DEV02",
            initialExpectedSubject: "me",
            expectedSubjectProvider: { "me" },
            ssoAuthorizer: { _ throws(MatrixClientFailure) in throw .interactionRequired },
            loadVault: { _, _ in vaultData },
            saveVault: { _, _, _, _, _ in true }
        )

        // One call has `allowsSignInPrompt: false` (fetchCapabilities), one has `allowsSignInPrompt: true` (getDirectAccountData).
        async let caps = transport.fetchCapabilities()
        async let directMap = transport.getDirectAccountData(allowsSignInPrompt: true)
        _ = try await (caps, directMap)

        XCTAssertEqual(counter.refreshes(), 1, "Concurrent 401 recoveries for the same (account, homeserver, token) must coalesce across prompt flags")
    }

    func testDeclineOrLeaveDirectRoomPropagatesDirectMapCleanupFailure() async throws {
        ParityMockURLProtocol.install { req in
            let path = req.url?.path ?? ""
            if path == "/.well-known/matrix/client" { return (404, [:], Data()) }
            if path.hasSuffix("/leave") { return (200, ["Content-Type": "application/json"], Data("{}".utf8)) }
            if path.hasSuffix("/account_data/m.direct") && req.httpMethod == "GET" {
                return (503, ["Content-Type": "application/json"], Data(#"{"errcode":"M_UNKNOWN"}"#.utf8))
            }
            return (404, [:], Data())
        }
        let roomClient = MatrixRoomClient(
            coreRequester: try makeRequester(),
            loopback: .refuse,
            protocolClass: ParityMockURLProtocol.self
        )
        let transport = MatrixChannelConversationTransport(
            ownUserId: ownUserId,
            roomClient: roomClient,
            organisationSlug: "atelier",
            matrixDomain: "kodera.test",
            matrixServerName: "atelier.kodera.test",
            matrixAccessToken: matrixToken
        )
        do {
            try await transport.declineOrLeaveDirectRoom(roomId: "!dmLeave:atelier.kodera.test")
            XCTFail("Expected declineOrLeaveDirectRoom to propagate m.direct cleanup failure")
        } catch let failure {
            XCTAssertEqual(failure, .serviceUnavailable)
        }
    }

    func testDirectAccountDataAbortsWriteOnNon404GetErrorAndOnlyTreats404AsEmpty() async throws {
        ParityMockURLProtocol.install { req in
            if req.httpMethod == "GET" {
                return (503, ["Content-Type": "application/json"], Data(#"{"errcode":"M_UNKNOWN"}"#.utf8))
            }
            XCTFail("PUT must NEVER run when GET m.direct failed with non-404")
            return (200, ["Content-Type": "application/json"], Data("{}".utf8))
        }
        let client = MatrixRoomClient(
            coreRequester: try makeRequester(),
            loopback: .refuse,
            protocolClass: ParityMockURLProtocol.self
        )
        do {
            _ = try await client.updateDirectAccountData(
                homeserverOrigin: hsOrigin,
                matrixAccessToken: matrixToken,
                userId: ownUserId
            ) { map in
                DirectConversations.withDirect(map, roomId: "!dm1:atelier.kodera.test", people: ["@bob:atelier.kodera.test"])
            }
            XCTFail("Expected serviceUnavailable on 503 GET m.direct")
        } catch let failure {
            XCTAssertEqual(failure, .serviceUnavailable)
        }
        XCTAssertEqual(ParityMockURLProtocol.requests().map(\.method), ["GET"])

        // 404 IS treated as empty and proceeds to PUT.
        ParityMockURLProtocol.install { req in
            if req.httpMethod == "GET" {
                return (404, ["Content-Type": "application/json"], Data(#"{"errcode":"M_NOT_FOUND"}"#.utf8))
            }
            return (200, ["Content-Type": "application/json"], Data("{}".utf8))
        }
        let written = try await client.updateDirectAccountData(
            homeserverOrigin: hsOrigin,
            matrixAccessToken: matrixToken,
            userId: ownUserId
        ) { map in
            DirectConversations.withDirect(map, roomId: "!dm1:atelier.kodera.test", people: ["@bob:atelier.kodera.test"])
        }
        XCTAssertEqual(written, ["@bob:atelier.kodera.test": ["!dm1:atelier.kodera.test"]])
        XCTAssertEqual(ParityMockURLProtocol.requests().map(\.method), ["GET", "PUT"])
    }

    func testSearchUserDirectoryFiltersServiceAccountsAndSelf() async throws {
        let json = """
        {
          "results": [
            {"user_id": "@me:atelier.kodera.test", "display_name": "Me"},
            {"user_id": "@kodera-agent:atelier.kodera.test", "display_name": "Agent"},
            {"user_id": "@room-access:atelier.kodera.test", "display_name": "Access"},
            {"user_id": "@alice:atelier.kodera.test", "display_name": "Alice"},
            {"user_id": "invalid-id", "display_name": "Bad"}
          ]
        }
        """
        ParityMockURLProtocol.install { _ in
            (200, ["Content-Type": "application/json"], Data(json.utf8))
        }
        let client = MatrixRoomClient(
            coreRequester: try makeRequester(),
            loopback: .refuse,
            protocolClass: ParityMockURLProtocol.self
        )
        let results = try await client.searchUserDirectory(
            homeserverOrigin: hsOrigin,
            matrixAccessToken: matrixToken,
            ownUserId: ownUserId,
            query: "ali"
        )
        XCTAssertEqual(results.map(\.userId), ["@alice:atelier.kodera.test"])
        XCTAssertEqual(results.first?.displayName, "Alice")
    }

    func testSyncDirectInvitesAdmitsOnlyIsDirectTrueAndMasksConfidentialDmPreviews() async throws {
        let syncBody = """
        {
          "next_batch": "s_dm_1",
          "account_data": {
            "events": [
              {"type": "m.direct", "content": {"@alice:atelier.kodera.test": ["!dmSec:atelier.kodera.test"]}}
            ]
          },
          "rooms": {
            "join": {
              "!dmSec:atelier.kodera.test": {
                "state": {
                  "events": [
                    {"type": "m.room.encryption", "content": {"algorithm": "m.megolm.v1.aes-sha2"}},
                    {"type": "m.room.member", "state_key": "@alice:atelier.kodera.test", "content": {"displayname": "Alice"}}
                  ]
                },
                "timeline": {
                  "events": [
                    {"type": "m.room.message", "event_id": "$e1", "sender": "@alice:atelier.kodera.test", "origin_server_ts": 1000, "content": {"msgtype": "m.text", "body": "leaked?"}}
                  ]
                },
                "unread_notifications": {"notification_count": 3}
              }
            },
            "invite": {
              "!dmInvite:atelier.kodera.test": {
                "invite_state": {
                  "events": [
                    {"type": "m.room.member", "state_key": "@me:atelier.kodera.test", "sender": "@bob:atelier.kodera.test", "content": {"membership": "invite", "is_direct": true}},
                    {"type": "m.room.member", "state_key": "@bob:atelier.kodera.test", "sender": "@bob:atelier.kodera.test", "content": {"membership": "join", "displayname": "Bob"}}
                  ]
                }
              },
              "!channelInvite:atelier.kodera.test": {
                "invite_state": {
                  "events": [
                    {"type": "m.room.member", "state_key": "@me:atelier.kodera.test", "sender": "@bob:atelier.kodera.test", "content": {"membership": "invite", "is_direct": false}}
                  ]
                }
              }
            }
          }
        }
        """
        ParityMockURLProtocol.install { _ in
            (200, ["Content-Type": "application/json"], Data(syncBody.utf8))
        }
        let client = MatrixRoomClient(
            coreRequester: try makeRequester(),
            loopback: .refuse,
            protocolClass: ParityMockURLProtocol.self
        )
        let result = try await client.syncDirectRooms(
            homeserverOrigin: hsOrigin,
            matrixAccessToken: matrixToken,
            directRoomIds: ["!dmSec:atelier.kodera.test"],
            ownUserId: ownUserId
        )
        XCTAssertEqual(result.pendingInvites.map(\.roomId), ["!dmInvite:atelier.kodera.test"])
        XCTAssertEqual(result.pendingInvites.first?.inviterDisplayName, "Bob")
        let secRoom = try XCTUnwrap(result.joinedRooms["!dmSec:atelier.kodera.test"])
        XCTAssertTrue(secRoom.isConfidential)
        XCTAssertNil(secRoom.lastMessageBody)
    }

    // MARK: - B14 CoreInvitationsClient

    func testCoreInvitationsCreateNeverFabricatesShareUrlWhenAbsent() async throws {
        let createResp = """
        {
          "link": {
            "id": "\(inviteId)",
            "createdBy": {"membershipId": "\(channelId)", "displayName": "Alice"},
            "auto_role_ids": [],
            "expiresAt": "2027-01-01T00:00:00Z",
            "maxUses": 10,
            "usesCount": 0,
            "revokedAt": null,
            "channelId": "\(channelId)",
            "role": "org_member"
          },
          "code": "InviteCode_123456"
        }
        """
        ParityMockURLProtocol.install { req in
            XCTAssertEqual(req.httpMethod, "POST")
            XCTAssertEqual(req.url?.path, "/api/v1/organisations/\(Self.orgId)/workspace/invite-links")
            return (201, ["Content-Type": "application/json"], Data(createResp.utf8))
        }
        let client = CoreInvitationsClient(requester: try makeRequester())
        let created = try await client.createWorkspaceInviteLink(
            organisationId: orgId,
            expiresAt: Date(timeIntervalSince1970: 1_800_000_000),
            maxUses: 10,
            channelId: channelId,
            role: "org_member",
            idempotencyKey: inviteId
        ).get()
        XCTAssertEqual(created.code, "InviteCode_123456")
        XCTAssertNil(created.shareURL, "Client must NEVER fabricate a share URL when server returns only code")
    }

    func testCoreInvitationsAcceptsValidHttpsShareUrlAndPreviewsRedeems() async throws {
        let createResp = """
        {
          "link": {
            "id": "\(inviteId)",
            "createdBy": null,
            "auto_role_ids": [],
            "expiresAt": "2027-01-01T00:00:00Z",
            "maxUses": 5,
            "usesCount": 0,
            "revokedAt": null,
            "channelId": null,
            "role": "org_member"
          },
          "code": "InviteCode_654321",
          "shareUrl": "https://app.kodera.test/join#InviteCode_654321"
        }
        """
        ParityMockURLProtocol.install { req in
            switch req.url?.path {
            case "/api/v1/organisations/\(Self.orgId)/workspace/invite-links":
                return (201, ["Content-Type": "application/json"], Data(createResp.utf8))
            case "/api/v1/workspace-invites/preview":
                return (200, ["Content-Type": "application/json"], Data(#"{"organisationId":"\#(Self.orgId)","organisationName":"Atelier","role":"org_member","expiresAt":"2027-01-01T00:00:00Z"}"#.utf8))
            case "/api/v1/workspace-invites/redeem":
                return (200, ["Content-Type": "application/json"], Data(#"{"organisationId":"\#(Self.orgId)","membershipId":"\#(Self.channelId)"}"#.utf8))
            default:
                return (404, [:], Data())
            }
        }
        let client = CoreInvitationsClient(requester: try makeRequester())
        let created = try await client.createWorkspaceInviteLink(
            organisationId: orgId,
            expiresAt: Date(timeIntervalSince1970: 1_800_000_000),
            maxUses: 5,
            idempotencyKey: inviteId
        ).get()
        XCTAssertEqual(created.shareURL?.absoluteString, "https://app.kodera.test/join#InviteCode_654321")

        let preview = try await client.previewWorkspaceInvite(code: "InviteCode_654321", idempotencyKey: inviteId).get()
        XCTAssertEqual(preview.organisationName, "Atelier")

        let redeemed = try await client.redeemWorkspaceInvite(code: "InviteCode_654321", idempotencyKey: inviteId).get()
        XCTAssertEqual(redeemed.organisationId, orgId)
    }
}
