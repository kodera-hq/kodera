import CryptoKit
import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import KoderaDomain
import XCTest
@testable import KoderaClient

@MainActor
final class ConfidentialRelayClientTests: XCTestCase {
    private let orgID = "01950000-0000-7000-8000-0000000000a1"
    private let memberID = "01950000-0000-7000-8000-0000000000a2"
    private let roomID = "01950000-0000-7000-8000-0000000000a3"
    private let deviceID = "01950000-0000-7000-8000-0000000000a4"
    private let targetID = "01950000-0000-7000-8000-0000000000a5"
    private let channelID = "01950000-0000-7000-8000-0000000000a6"
    private let opKey = "01950000-0000-4000-8000-0000000000b1"
    private let envID = "01950000-0000-7000-8000-0000000000c1"
    private let pkgID = "01950000-0000-7000-8000-0000000000d1"
    private let nilUUID = "00000000-0000-0000-0000-000000000000"

    private let enabledGate = ConfidentialRelayFeatureGate(
        buildChannel: .debug,
        environment: { $0 == "KODERA_E2EE_RELAY_ENABLED" ? "true" : nil }
    )

    private func makeClient(
        tokens: FakeTokens = FakeTokens(),
        gate: ConfidentialRelayFeatureGate? = nil
    ) throws -> ConfidentialRelayClient {
        let requester = try CoreRequester(
            coreApiOrigin: "https://core.test",
            loopback: .refuse,
            tokens: tokens,
            protocolClass: URLProtocolFixture.self,
            timeout: 2
        )
        return ConfidentialRelayClient(requester: requester, featureGate: gate ?? enabledGate)
    }

    private func jsonResponse(
        _ status: Int,
        _ body: String,
        headers: [String: String] = [:]
    ) -> URLProtocolFixture.Response {
        var all = ["Content-Type": "application/json", "Cache-Control": "no-store", "X-Request-Id": "req-12345678"]
        for (k, v) in headers { all[k] = v }
        return .body(status: status, headers: all, chunks: [Data(body.utf8)])
    }

    private func problemResponse(
        _ status: Int,
        type: String,
        headers: [String: String] = [:]
    ) -> URLProtocolFixture.Response {
        var all = ["Content-Type": "application/problem+json", "Cache-Control": "no-store", "X-Request-Id": "req-12345678"]
        for (k, v) in headers { all[k] = v }
        let body = "{\"type\":\"https://kodera.io/problems/\(type)\",\"title\":\"Refused\",\"status\":\(status),\"request_id\":\"req-12345678\"}"
        return .body(status: status, headers: all, chunks: [Data(body.utf8)])
    }

    private func readBody(_ request: URLRequest) throws -> Data {
        if let body = request.httpBody { return body }
        let stream = try XCTUnwrap(request.httpBodyStream)
        stream.open()
        defer { stream.close() }
        var out = Data()
        var buffer = [UInt8](repeating: 0, count: 16_384)
        while true {
            let count = stream.read(&buffer, maxLength: buffer.count)
            if count == 0 { break }
            XCTAssertGreaterThan(count, 0)
            out.append(contentsOf: buffer.prefix(count))
        }
        return out
    }

    func testFeatureGateFailsClosedInReleaseAndWhenNotStrictlyTrue() async throws {
        let tokens = FakeTokens()
        let cases: [ConfidentialRelayFeatureGate] = [
            ConfidentialRelayFeatureGate(buildChannel: .release, environment: { _ in "true" }),
            ConfidentialRelayFeatureGate(buildChannel: .debug, environment: { _ in nil }),
            ConfidentialRelayFeatureGate(buildChannel: .debug, environment: { _ in "false" }),
            ConfidentialRelayFeatureGate(buildChannel: .debug, environment: { _ in "TRUE" }),
            ConfidentialRelayFeatureGate(buildChannel: .staging, environment: { _ in "1" }),
        ]
        for gate in cases {
            XCTAssertFalse(gate.isEnabled)
            let client = try makeClient(tokens: tokens, gate: gate)
            do {
                _ = try await client.listEnvelopes(organisationId: orgID, roomId: roomID, deviceId: deviceID, after: 0)
                XCTFail("Expected relayDisabled")
            } catch let error {
                XCTAssertEqual(error, .relayDisabled)
            }
        }
        let requested = await tokens.requested
        XCTAssertEqual(requested, 0)
        #if DEBUG
        XCTAssertTrue(ConfidentialRelayFeatureGate(buildChannel: .staging, environment: { _ in "true" }).isEnabled)
        #else
        XCTAssertFalse(ConfidentialRelayFeatureGate(buildChannel: .debug, environment: { _ in "true" }).isEnabled)
        XCTAssertFalse(ConfidentialRelayFeatureGate(buildChannel: .staging, environment: { _ in "true" }).isEnabled)
        #endif
    }

    #if DEBUG

    func testDeviceKeyPackageAndRoomEndpointsSendVerbatimBodyAndHeaders() async throws {
        let signer = CryptoKitEd25519RelaySigner()
        let keyB64 = signer.publicKey.base64EncodedString()
        let client = try makeClient()

        // 1. POST devices (register-device, 201)
        let regReq = try ConfidentialRelayStatementBuilder.sign(
            statement: .registerDevice(signingKey: signer.publicKey),
            organisationId: orgID, membershipId: memberID, signer: signer
        )
        URLProtocolFixture.install(jsonResponse(
            201,
            "{\"deviceId\":\"\(deviceID)\",\"signingKey\":\"\(keyB64)\"}",
            headers: ["Idempotency-Replayed": "true"]
        ))
        let registered = try await client.registerDevice(organisationId: orgID, signedBody: regReq.body, idempotencyKey: opKey)
        XCTAssertEqual(registered.deviceId, deviceID)
        XCTAssertEqual(registered.signingKey, signer.publicKey)
        XCTAssertTrue(registered.idempotencyReplayed)
        let req1 = try XCTUnwrap(URLProtocolFixture.requests.first)
        XCTAssertEqual(req1.httpMethod, "POST")
        XCTAssertEqual(req1.url?.path, "/api/v1/organisations/\(orgID)/confidential/devices")
        XCTAssertEqual(req1.value(forHTTPHeaderField: "Idempotency-Key"), opKey)
        XCTAssertEqual(req1.value(forHTTPHeaderField: "Cache-Control"), "no-store")
        XCTAssertEqual(try readBody(req1), regReq.body)

        // Missing Content-Type on 2xx MUST fail closed with protocolViolation
        URLProtocolFixture.install(.body(status: 201, headers: ["Cache-Control": "no-store"], chunks: [Data("{\"deviceId\":\"\(deviceID)\",\"signingKey\":\"\(keyB64)\"}".utf8)]))
        do {
            _ = try await client.registerDevice(organisationId: orgID, signedBody: regReq.body, idempotencyKey: opKey)
            XCTFail("Expected protocolViolation when Content-Type is missing")
        } catch let error {
            XCTAssertEqual(error, .protocolViolation)
        }

        // 2. POST devices/revoke (200)
        let revokeReq = try ConfidentialRelayStatementBuilder.sign(
            statement: .revokeDevice(deviceId: deviceID, targetDeviceId: targetID),
            organisationId: orgID, membershipId: memberID, signer: signer
        )
        URLProtocolFixture.install(jsonResponse(200, "{\"deviceId\":\"\(targetID)\",\"revoked\":true}"))
        let revoked = try await client.revokeDevice(organisationId: orgID, signedBody: revokeReq.body, idempotencyKey: opKey)
        XCTAssertEqual(revoked.deviceId, targetID)
        XCTAssertTrue(revoked.revoked)

        // 3. POST key-packages (201)
        let pkgReq = try ConfidentialRelayStatementBuilder.sign(
            statement: .publishKeyPackage(deviceId: deviceID, keyPackage: Data(repeating: 0x42, count: 32)),
            organisationId: orgID, membershipId: memberID, signer: signer
        )
        let refB64 = Data(repeating: 0x99, count: 32).base64EncodedString()
        URLProtocolFixture.install(jsonResponse(201, "{\"keyPackageId\":\"\(pkgID)\",\"reference\":\"\(refB64)\",\"expiresAt\":\"2026-12-24T00:00:00Z\"}"))
        let publishedPkg = try await client.publishKeyPackage(organisationId: orgID, signedBody: pkgReq.body, idempotencyKey: opKey)
        XCTAssertEqual(publishedPkg.keyPackageId, pkgID)
        XCTAssertEqual(publishedPkg.reference.count, 32)

        // 4. POST rooms (create-room, 201)
        let roomReq = try ConfidentialRelayStatementBuilder.sign(
            statement: .createRoom(deviceId: deviceID, channelId: channelID, algorithm: .openMLS),
            organisationId: orgID, membershipId: memberID, signer: signer
        )
        URLProtocolFixture.install(jsonResponse(201, "{\"roomId\":\"\(roomID)\",\"algorithm\":\"io.kodera.mls.v1\",\"epoch\":0,\"deviceIds\":[\"\(deviceID)\"]}"))
        let created = try await client.createRoom(organisationId: orgID, signedBody: roomReq.body, idempotencyKey: opKey)
        XCTAssertEqual(created.roomId, roomID)
        XCTAssertEqual(created.epoch, 0)
        XCTAssertEqual(created.deviceIds, [deviceID])

        // 5. POST participants/retire (200)
        let retireReq = try ConfidentialRelayStatementBuilder.sign(
            statement: .retireRoomDevice(roomId: roomID, deviceId: deviceID, targetDeviceId: targetID, epoch: 1),
            organisationId: orgID, membershipId: memberID, signer: signer
        )
        URLProtocolFixture.install(jsonResponse(200, "{\"epoch\":1,\"rekeyRequired\":true}"))
        let retired = try await client.retireRoomDevice(organisationId: orgID, roomId: roomID, signedBody: retireReq.body, idempotencyKey: opKey)
        XCTAssertEqual(retired.epoch, 1)
        XCTAssertTrue(retired.rekeyRequired)

        // 6. POST envelopes (send-application, 201)
        let sendReq = try ConfidentialRelayStatementBuilder.sign(
            statement: .sendApplication(roomId: roomID, deviceId: deviceID, epoch: 1, ciphertext: Data(repeating: 0xAB, count: 24)),
            organisationId: orgID, membershipId: memberID, signer: signer
        )
        URLProtocolFixture.install(jsonResponse(201, "{\"envelopeId\":\"\(envID)\",\"sequence\":5,\"epoch\":1}"))
        let sent = try await client.sendApplication(organisationId: orgID, roomId: roomID, signedBody: sendReq.body, idempotencyKey: opKey)
        XCTAssertEqual(sent.envelopeId, envID)
        XCTAssertEqual(sent.sequence, 5)
    }

    func testClaimCommitAndProblemHeaderPreservation() async throws {
        let signer = CryptoKitEd25519RelaySigner()
        let keyB64 = signer.publicKey.base64EncodedString()
        let client = try makeClient()

        let claimReq = try ConfidentialRelayStatementBuilder.sign(
            statement: .claimKeyPackage(roomId: roomID, deviceId: deviceID, targetDeviceId: targetID, epoch: 2),
            organisationId: orgID, membershipId: memberID, signer: signer
        )

        // 410 typed package-unavailable vs generic 410
        URLProtocolFixture.install(problemResponse(410, type: "package-unavailable"))
        do {
            _ = try await client.claimKeyPackage(organisationId: orgID, roomId: roomID, signedBody: claimReq.body, idempotencyKey: opKey)
            XCTFail("Expected problem")
        } catch let error {
            guard case let .problem(problem) = error else { return XCTFail("Expected typed problem, got \(error)") }
            XCTAssertEqual(problem.status, 410)
            XCTAssertEqual(problem.type, ConfidentialProblemType.packageUnavailable)
        }

        // Generic proxy 410 (HTML) MUST NOT decode as typed problem
        URLProtocolFixture.install(.body(status: 410, headers: ["Content-Type": "text/html"], chunks: [Data("Gone".utf8)]))
        do {
            _ = try await client.claimKeyPackage(organisationId: orgID, roomId: roomID, signedBody: claimReq.body, idempotencyKey: opKey)
            XCTFail("Expected httpStatus")
        } catch let error {
            XCTAssertEqual(error, .httpStatus(status: 410, retryAfterSeconds: nil, nextVerificationRevision: nil, nextBackupEpoch: nil))
        }

        // 429 operation-cap preserves Retry-After
        URLProtocolFixture.install(problemResponse(429, type: "operation-cap", headers: ["Retry-After": "12"]))
        do {
            _ = try await client.claimKeyPackage(organisationId: orgID, roomId: roomID, signedBody: claimReq.body, idempotencyKey: opKey)
            XCTFail("Expected 429")
        } catch let error {
            guard case let .problem(problem) = error else { return XCTFail("Expected problem") }
            XCTAssertEqual(problem.status, 429)
            XCTAssertEqual(problem.type, ConfidentialProblemType.operationCap)
            XCTAssertEqual(problem.retryAfterSeconds, 12)
        }

        // 403 preserves problem body & type
        URLProtocolFixture.install(problemResponse(403, type: "forbidden"))
        do {
            _ = try await client.claimKeyPackage(organisationId: orgID, roomId: roomID, signedBody: claimReq.body, idempotencyKey: opKey)
            XCTFail("Expected 403")
        } catch let error {
            guard case let .problem(problem) = error else { return XCTFail("Expected 403 problem") }
            XCTAssertEqual(problem.status, 403)
            XCTAssertEqual(problem.type, ConfidentialProblemType.forbidden)
        }

        // 200 claim success
        let kpB64 = Data(repeating: 0x33, count: 64).base64EncodedString()
        URLProtocolFixture.install(jsonResponse(
            200,
            "{\"keyPackageId\":\"\(pkgID)\",\"deviceId\":\"\(targetID)\",\"signingKey\":\"\(keyB64)\",\"keyPackage\":\"\(kpB64)\",\"epoch\":2}"
        ))
        let claim = try await client.claimKeyPackage(organisationId: orgID, roomId: roomID, signedBody: claimReq.body, idempotencyKey: opKey)
        XCTAssertEqual(claim.deviceId, targetID)
        XCTAssertEqual(claim.epoch, 2)
        XCTAssertEqual(claim.keyPackage.count, 64)
    }

    func testReadOperationWrapsVerbatimWithoutIdempotencyKeyAndEnforcesExactFields() async throws {
        let signer = CryptoKitEd25519RelaySigner()
        let client = try makeClient()
        let commitReq = try ConfidentialRelayStatementBuilder.sign(
            statement: .commitEpoch(roomId: roomID, deviceId: deviceID, epoch: 3, deviceIds: [deviceID], ciphertext: Data(repeating: 0x11, count: 32), welcome: nil),
            organisationId: orgID, membershipId: memberID, signer: signer
        )

        // Uniform 404 -> .unknown, and NO Idempotency-Key header
        URLProtocolFixture.install(problemResponse(404, type: "not-found"))
        let unknown = try await client.readOperation(
            organisationId: orgID, roomId: roomID, operationId: opKey, operation: .commitEpoch, signedBody: commitReq.body
        )
        XCTAssertEqual(unknown, .unknown(operation: .commit, requestEpoch: 3))
        let req = try XCTUnwrap(URLProtocolFixture.requests.first)
        XCTAssertNil(req.value(forHTTPHeaderField: "Idempotency-Key"))
        let sentBody = try readBody(req)
        let expectedWrapped = Data("{\"operation\":\"commit-epoch\",\"request\":".utf8) + commitReq.body + Data("}".utf8)
        XCTAssertEqual(sentBody, expectedWrapped)

        // 200 accepted commit
        let digest = String(repeating: "a", count: 64)
        URLProtocolFixture.install(jsonResponse(
            200,
            "{\"idempotencyKey\":\"\(opKey)\",\"roomEpoch\":4,\"outcome\":\"accepted\",\"operation\":\"commit\",\"requestEpoch\":3,\"epoch\":4,\"commitSequence\":9,\"commitSha256\":\"\(digest)\"}"
        ))
        let accepted = try await client.readOperation(
            organisationId: orgID, roomId: roomID, operationId: opKey, operation: .commitEpoch, signedBody: commitReq.body
        )
        XCTAssertEqual(accepted, .acceptedCommit(requestEpoch: 3, roomEpoch: 4, epoch: 4, commitSequence: 9, commitSha256: digest))

        // Extraneous field (`status`) on accepted commit MUST fail closed
        URLProtocolFixture.install(jsonResponse(
            200,
            "{\"idempotencyKey\":\"\(opKey)\",\"roomEpoch\":4,\"outcome\":\"accepted\",\"operation\":\"commit\",\"requestEpoch\":3,\"epoch\":4,\"commitSequence\":9,\"commitSha256\":\"\(digest)\",\"status\":201}"
        ))
        do {
            _ = try await client.readOperation(
                organisationId: orgID, roomId: roomID, operationId: opKey, operation: .commitEpoch, signedBody: commitReq.body
            )
            XCTFail("Expected protocolViolation for extraneous status on accepted commit")
        } catch let error {
            XCTAssertEqual(error, .protocolViolation)
        }

        // 200 refused with 429 MUST be rejected as protocolViolation
        URLProtocolFixture.install(jsonResponse(
            200,
            "{\"idempotencyKey\":\"\(opKey)\",\"roomEpoch\":3,\"outcome\":\"refused\",\"operation\":\"commit\",\"requestEpoch\":3,\"reason\":\"refused\",\"status\":429}"
        ))
        do {
            _ = try await client.readOperation(
                organisationId: orgID, roomId: roomID, operationId: opKey, operation: .commitEpoch, signedBody: commitReq.body
            )
            XCTFail("Expected protocolViolation for status 429")
        } catch let error {
            XCTAssertEqual(error, .protocolViolation)
        }

        // 200 superseded with roomEpoch == requestEpoch MUST be rejected as protocolViolation
        URLProtocolFixture.install(jsonResponse(
            200,
            "{\"idempotencyKey\":\"\(opKey)\",\"roomEpoch\":3,\"outcome\":\"refused\",\"operation\":\"commit\",\"requestEpoch\":3,\"reason\":\"superseded\"}"
        ))
        do {
            _ = try await client.readOperation(
                organisationId: orgID, roomId: roomID, operationId: opKey, operation: .commitEpoch, signedBody: commitReq.body
            )
            XCTFail("Expected protocolViolation for superseded roomEpoch == requestEpoch")
        } catch let error {
            XCTAssertEqual(error, .protocolViolation)
        }
    }

    func testEnvelopePageStrictValidationEmptyNonTerminalRejectionAndQueryFencing() async throws {
        let client = try makeClient()
        let keyB64 = Data(repeating: 0x22, count: 32).base64EncodedString()
        let ctB64 = Data(repeating: 0xAA, count: 16).base64EncodedString()

        let validPage = """
        {"roomId":"\(roomID)","algorithm":"io.kodera.mls.v1","epoch":2,"rekeyRequired":false,"hasMore":false,"nextAfter":4,\
        "devices":[{"deviceId":"\(deviceID)","signingKey":"\(keyB64)"}],\
        "envelopes":[{"id":"\(envID)","kind":"commit","epoch":2,"sequence":4,"senderDeviceId":"\(deviceID)","ciphertext":"\(ctB64)","roster":[{"deviceId":"\(deviceID)","signingKey":"\(keyB64)"}]}]}
        """
        URLProtocolFixture.install(jsonResponse(200, validPage))
        let page = try await client.listEnvelopes(organisationId: orgID, roomId: roomID, deviceId: deviceID, after: 3)
        XCTAssertEqual(page.nextAfter, 4)
        XCTAssertEqual(page.envelopes.count, 1)
        let req = try XCTUnwrap(URLProtocolFixture.requests.first)
        XCTAssertEqual(req.url?.query, "deviceId=\(deviceID)&after=3")

        // Reject empty non-terminal page (`hasMore: true && envelopes.isEmpty`)
        let emptyHasMore = """
        {"roomId":"\(roomID)","algorithm":"io.kodera.mls.v1","epoch":2,"rekeyRequired":false,"hasMore":true,"nextAfter":3,\
        "devices":[{"deviceId":"\(deviceID)","signingKey":"\(keyB64)"}],"envelopes":[]}
        """
        URLProtocolFixture.install(jsonResponse(200, emptyHasMore))
        do {
            _ = try await client.listEnvelopes(organisationId: orgID, roomId: roomID, deviceId: deviceID, after: 3)
            XCTFail("Expected protocolViolation for empty non-terminal page")
        } catch let error {
            XCTAssertEqual(error, .protocolViolation)
        }

        // Reject roster on application envelope
        let rosterOnApp = validPage.replacingOccurrences(of: "\"kind\":\"commit\"", with: "\"kind\":\"application\"")
        URLProtocolFixture.install(jsonResponse(200, rosterOnApp))
        do {
            _ = try await client.listEnvelopes(organisationId: orgID, roomId: roomID, deviceId: deviceID, after: 3)
            XCTFail("Expected protocolViolation")
        } catch let error {
            XCTAssertEqual(error, .protocolViolation)
        }

        // Reject nextAfter gap (nextAfter=5 when last sequence is 4)
        let gapPage = validPage.replacingOccurrences(of: "\"nextAfter\":4", with: "\"nextAfter\":5")
        URLProtocolFixture.install(jsonResponse(200, gapPage))
        do {
            _ = try await client.listEnvelopes(organisationId: orgID, roomId: roomID, deviceId: deviceID, after: 3)
            XCTFail("Expected protocolViolation")
        } catch let error {
            XCTAssertEqual(error, .protocolViolation)
        }

        // Reject non-monotonic sequence (sequence == after)
        let staleSeqPage = validPage.replacingOccurrences(of: "\"sequence\":4", with: "\"sequence\":3")
            .replacingOccurrences(of: "\"nextAfter\":4", with: "\"nextAfter\":3")
        URLProtocolFixture.install(jsonResponse(200, staleSeqPage))
        do {
            _ = try await client.listEnvelopes(organisationId: orgID, roomId: roomID, deviceId: deviceID, after: 3)
            XCTFail("Expected protocolViolation")
        } catch let error {
            XCTAssertEqual(error, .protocolViolation)
        }

        // Reject roomId mismatch
        let wrongRoom = validPage.replacingOccurrences(of: "\"roomId\":\"\(roomID)\"", with: "\"roomId\":\"\(targetID)\"")
        URLProtocolFixture.install(jsonResponse(200, wrongRoom))
        do {
            _ = try await client.listEnvelopes(organisationId: orgID, roomId: roomID, deviceId: deviceID, after: 3)
            XCTFail("Expected protocolViolation")
        } catch let error {
            XCTAssertEqual(error, .protocolViolation)
        }

        // CoreRequester query allowlist & confidential path fencing tests
        let envPath = "/api/v1/organisations/\(orgID)/confidential/rooms/\(roomID)/envelopes"
        let discPath = "/api/v1/organisations/\(orgID)/confidential/rooms/\(roomID)/discovery"
        let devicesPath = "/api/v1/organisations/\(orgID)/confidential/devices"
        let backupPath = "/api/v1/organisations/\(orgID)/confidential/key-backup"
        XCTAssertNotNil(CoreRequester.encodeAdmittedQuery([("deviceId", deviceID), ("after", "0")], path: envPath))
        XCTAssertNotNil(CoreRequester.encodeAdmittedQuery([("deviceId", deviceID), ("after", "9007199254740991")], path: envPath))
        XCTAssertNil(CoreRequester.encodeAdmittedQuery([("deviceId", deviceID), ("after", "9007199254740992")], path: envPath))
        XCTAssertNil(CoreRequester.encodeAdmittedQuery([("deviceId", deviceID), ("after", "01")], path: envPath))
        XCTAssertNil(CoreRequester.encodeAdmittedQuery([("deviceId", deviceID), ("after", "-1")], path: envPath))
        XCTAssertNil(CoreRequester.encodeAdmittedQuery([("deviceId", deviceID), ("limit", "10")], path: envPath))
        XCTAssertNil(CoreRequester.encodeAdmittedQuery([("deviceId", deviceID), ("cursor", "abc")], path: envPath))
        XCTAssertNotNil(CoreRequester.encodeAdmittedQuery([("deviceId", deviceID)], path: discPath))
        XCTAssertNil(CoreRequester.encodeAdmittedQuery([("deviceId", deviceID), ("after", "0")], path: discPath))
        XCTAssertNil(CoreRequester.encodeAdmittedQuery([("deviceId", nilUUID)], path: discPath))
        // Non-query confidential routes MUST refuse cursor/limit/deviceId
        XCTAssertNil(CoreRequester.encodeAdmittedQuery([("cursor", "abc")], path: devicesPath))
        XCTAssertNil(CoreRequester.encodeAdmittedQuery([("limit", "10")], path: backupPath))
        XCTAssertNil(CoreRequester.encodeAdmittedQuery([("deviceId", deviceID)], path: devicesPath))
    }

    func testDiscoveryVerificationBundleAndKeyBackupHeaders() async throws {
        let signer = CryptoKitEd25519RelaySigner()
        let master = CryptoKitEd25519RelaySigner()
        let selfKey = CryptoKitEd25519RelaySigner()
        let client = try makeClient()
        let keyB64 = signer.publicKey.base64EncodedString()
        let sigB64 = Data(repeating: 0x55, count: 64).base64EncodedString()
        let digest = String(repeating: "b", count: 64)

        // GET discovery
        let discoveryJSON = """
        {"roomId":"\(roomID)","channelId":"\(channelID)","epoch":1,"algorithm":"io.kodera.mls.v1",\
        "rekeyRequired":false,"deviceIds":["\(deviceID)"],"commitSequence":2,"commitDigest":"\(digest)",\
        "acceptedAt":"2026-12-17T12:00:00Z",\
        "verificationBundles":[{"deviceId":"\(deviceID)","revision":1,"masterKey":"\(keyB64)","selfSigningKey":"\(keyB64)",\
        "crossSigningSignature":"\(sigB64)","deviceSignature":"\(sigB64)","signature":"\(sigB64)","signingKey":"\(keyB64)","membershipId":"\(memberID)"}]}
        """
        URLProtocolFixture.install(jsonResponse(200, discoveryJSON))
        let discovery = try await client.discoverRoom(organisationId: orgID, roomId: roomID, deviceId: deviceID)
        XCTAssertEqual(discovery.roomId, roomID)
        XCTAssertEqual(discovery.verificationBundles.count, 1)

        // POST verification-bundles 409 captures X-Kodera-Next-Verification-Revision
        let bundleReq = try ConfidentialRelayStatementBuilder.prepareVerificationBundle(
            deviceId: deviceID,
            revision: 1,
            organisationId: orgID,
            membershipId: memberID,
            masterSigner: master,
            selfSigningSigner: selfKey,
            deviceSigner: signer
        )
        URLProtocolFixture.install(problemResponse(409, type: "conflict", headers: ["X-Kodera-Next-Verification-Revision": "3"]))
        do {
            _ = try await client.publishVerificationBundle(organisationId: orgID, signedBody: bundleReq.body, idempotencyKey: opKey)
            XCTFail("Expected 409")
        } catch let error {
            guard case let .problem(problem) = error else { return XCTFail("Expected problem") }
            XCTAssertEqual(problem.status, 409)
            XCTAssertEqual(problem.nextVerificationRevision, 3)
        }

        // POST key-backup 409 captures X-Kodera-Next-Backup-Epoch
        let capsule = Data(repeating: 0xCD, count: 64)
        let backupReq = try ConfidentialRelayStatementBuilder.sign(
            statement: .publishKeyBackup(deviceId: deviceID, backupEpoch: 1, capsule: capsule),
            organisationId: orgID, membershipId: memberID, signer: signer
        )
        URLProtocolFixture.install(problemResponse(409, type: "conflict", headers: ["X-Kodera-Next-Backup-Epoch": "4"]))
        do {
            _ = try await client.publishKeyBackup(organisationId: orgID, signedBody: backupReq.body, idempotencyKey: opKey)
            XCTFail("Expected 409")
        } catch let error {
            guard case let .problem(problem) = error else { return XCTFail("Expected problem") }
            XCTAssertEqual(problem.nextBackupEpoch, 4)
        }

        // GET key-backup verifies SHA256(capsule) == capsuleSha256
        let capSha = Kvkb1.capsuleSha256(capsule)
        URLProtocolFixture.install(jsonResponse(
            200,
            "{\"backupEpoch\":2,\"kdfKind\":\"recovery-key\",\"iterations\":0,\"capsuleSha256\":\"\(capSha)\",\"sourceDeviceId\":\"\(deviceID)\",\"publishedAt\":\"2026-12-17T12:00:00Z\",\"capsule\":\"\(capsule.base64EncodedString())\"}"
        ))
        let fetchedBackup = try await client.getKeyBackup(organisationId: orgID)
        XCTAssertEqual(fetchedBackup.capsule, capsule)
        XCTAssertEqual(fetchedBackup.metadata.backupEpoch, 2)

        // DELETE key-backup 204 captures X-Kodera-Next-Backup-Epoch
        URLProtocolFixture.install(.body(status: 204, headers: ["X-Kodera-Next-Backup-Epoch": "5"], chunks: []))
        let discarded = try await client.deleteKeyBackup(organisationId: orgID)
        XCTAssertEqual(discarded.nextBackupEpoch, 5)
    }

    func testResponse512KiBCapRequest787456CapAndNoRedirects() async throws {
        let client = try makeClient()

        // 512 KiB + 1 B response is rejected pre-parse as .payloadTooLarge
        let oversizedResponse = Data(repeating: UInt8(ascii: " "), count: 524_289)
        URLProtocolFixture.install(.body(status: 200, headers: ["Content-Type": "application/json"], chunks: [oversizedResponse]))
        do {
            _ = try await client.listEnvelopes(organisationId: orgID, roomId: roomID, deviceId: deviceID, after: 0)
            XCTFail("Expected payloadTooLarge")
        } catch let error {
            XCTAssertEqual(error, .payloadTooLarge)
        }

        // Redirect refused
        URLProtocolFixture.install(.redirect(status: 302, location: "https://evil.example/steal"))
        do {
            _ = try await client.listEnvelopes(organisationId: orgID, roomId: roomID, deviceId: deviceID, after: 0)
            XCTFail("Expected protocolViolation on redirect")
        } catch let error {
            XCTAssertEqual(error, .protocolViolation)
        }

        // Large commit body (> 65_536 B, <= 786_432 B) succeeds on confidential path while standard post stays capped at 65_536 B
        let signer = CryptoKitEd25519RelaySigner()
        let bigHandshake = Data(repeating: 0x33, count: 200_000)
        let bigCommit = try ConfidentialRelayStatementBuilder.sign(
            statement: .commitEpoch(roomId: roomID, deviceId: deviceID, epoch: 1, deviceIds: [deviceID], ciphertext: bigHandshake, welcome: bigHandshake),
            organisationId: orgID, membershipId: memberID, signer: signer
        )
        XCTAssertGreaterThan(bigCommit.body.count, 500_000)
        XCTAssertLessThanOrEqual(bigCommit.body.count, 786_432)
        let digest = SHA256.hash(data: bigHandshake).map { String(format: "%02x", $0) }.joined()
        URLProtocolFixture.install(jsonResponse(
            201,
            "{\"epoch\":2,\"commitEnvelopeId\":\"\(envID)\",\"commitSequence\":10,\"headSequence\":10,\"commitSha256\":\"\(digest)\"}"
        ))
        let committed = try await client.commitEpoch(organisationId: orgID, roomId: roomID, signedBody: bigCommit.body, idempotencyKey: opKey)
        XCTAssertEqual(committed.epoch, 2)

        // Default CoreRequester.post still enforces 65_536 B cap
        let requester = try CoreRequester(
            coreApiOrigin: "https://core.test",
            loopback: .refuse,
            tokens: FakeTokens(),
            protocolClass: URLProtocolFixture.self,
            timeout: 2
        )
        let standardReply = await requester.post(path: "/api/v1/notifications/read", jsonBody: bigCommit.body, idempotencyKey: opKey)
        XCTAssertEqual(standardReply, .tooLarge)

        // Over 786_432 B commit body is rejected locally before network
        let overCommit = Data("{\"a\":\"".utf8) + Data(repeating: UInt8(ascii: "a"), count: 786_430) + Data("\"}".utf8)
        do {
            _ = try await client.commitEpoch(organisationId: orgID, roomId: roomID, signedBody: overCommit, idempotencyKey: opKey)
            XCTFail("Expected payloadTooLarge")
        } catch let error {
            XCTAssertEqual(error, .payloadTooLarge)
        }
    }
    #endif
}
