import CryptoKit
import Foundation
import KoderaDomain
import XCTest
@testable import KoderaClient

final class ConfidentialDiscoveryVerificationTests: XCTestCase {
    private let orgId = "01950000-0000-7000-8000-000000000001"
    private let roomId = "01950000-0000-7000-8000-000000000002"
    private let channelId = "01950000-0000-7000-8000-000000000003"
    private let ownMemberId = "01950000-0000-7000-8000-000000000010"
    private let peerMemberId = "01950000-0000-7000-8000-000000000011"
    private let ownDeviceId = "01950000-0000-7000-8000-000000000020"
    private let peerDeviceId = "01950000-0000-7000-8000-000000000021"
    private let foreignDeviceId = "01950000-0000-7000-8000-000000000022"
    private let commitDigest = String(repeating: "a", count: 64)

    private func makeBundle(
        deviceId: String,
        membershipId: String,
        revision: UInt64 = 1,
        masterSigner: CryptoKitEd25519RelaySigner = CryptoKitEd25519RelaySigner(),
        selfSigningSigner: CryptoKitEd25519RelaySigner = CryptoKitEd25519RelaySigner(),
        deviceSigner: CryptoKitEd25519RelaySigner = CryptoKitEd25519RelaySigner()
    ) throws -> (
        bundle: ConfidentialDiscoveredVerificationBundle,
        rosterEntry: ConfidentialRosterEntry,
        masterKeyBase64: String,
        expectedCode: [String]
    ) {
        let masterB64 = masterSigner.publicKey.base64EncodedString()
        let selfSigningB64 = selfSigningSigner.publicKey.base64EncodedString()
        let signingKeyB64 = deviceSigner.publicKey.base64EncodedString()

        let crossStmt = try ConfidentialRelayStatementBuilder.verificationStatement(
            organisationId: orgId,
            membershipId: membershipId,
            deviceId: deviceId,
            revision: revision,
            masterKeyBase64: masterB64,
            selfSigningKeyBase64: selfSigningB64,
            signingKeyBase64: signingKeyB64,
            purpose: "self-signing-key"
        )
        let deviceStmt = try ConfidentialRelayStatementBuilder.verificationStatement(
            organisationId: orgId,
            membershipId: membershipId,
            deviceId: deviceId,
            revision: revision,
            masterKeyBase64: masterB64,
            selfSigningKeyBase64: selfSigningB64,
            signingKeyBase64: signingKeyB64,
            purpose: "device-verification"
        )
        let crossSig = try masterSigner.sign(preimage: crossStmt)
        let deviceSig = try selfSigningSigner.sign(preimage: deviceStmt)
        let dummyRequestSig = try deviceSigner.sign(preimage: Data("bundle-request".utf8))

        let bundle = ConfidentialDiscoveredVerificationBundle(
            deviceId: deviceId,
            revision: revision,
            masterKeyBase64: masterB64,
            selfSigningKeyBase64: selfSigningB64,
            crossSigningSignatureBase64: crossSig.base64EncodedString(),
            deviceSignatureBase64: deviceSig.base64EncodedString(),
            signatureBase64: dummyRequestSig.base64EncodedString(),
            signingKeyBase64: signingKeyB64,
            membershipId: membershipId
        )
        let rosterEntry = ConfidentialRosterEntry(
            deviceId: deviceId,
            publicKey: deviceSigner.publicKey,
            signingKeyBase64: signingKeyB64
        )
        let code = try ConfidentialRelayStatementBuilder.crossSigningSecurityCode(
            organisationId: orgId,
            deviceId: deviceId,
            masterKey: masterSigner.publicKey
        )
        return (bundle, rosterEntry, masterB64, code)
    }

    private func makeDiscovery(
        deviceIds: [String],
        bundles: [ConfidentialDiscoveredVerificationBundle],
        epoch: UInt64 = 1,
        rekeyRequired: Bool = false
    ) -> ConfidentialRoomDiscovery {
        ConfidentialRoomDiscovery(
            roomId: roomId,
            channelId: channelId,
            epoch: epoch,
            algorithm: .openMLS,
            rekeyRequired: rekeyRequired,
            deviceIds: deviceIds,
            commitSequence: 1,
            commitDigest: commitDigest,
            acceptedAt: "2026-12-17T12:00:00Z",
            verificationBundles: bundles
        )
    }

    func testValidEd25519BundleVerifiesAndProduces8x4SecurityCode() throws {
        let peer = try makeBundle(deviceId: peerDeviceId, membershipId: peerMemberId)
        let discovery = makeDiscovery(deviceIds: [peerDeviceId], bundles: [peer.bundle])

        let verified = ConfidentialDiscoveryVerifier.verifyDiscoveredDevices(
            organisationId: orgId,
            discovery: discovery,
            roster: [peer.rosterEntry]
        )

        XCTAssertEqual(verified.count, 1)
        XCTAssertEqual(verified[0].deviceId, peerDeviceId)
        XCTAssertEqual(verified[0].status, .signed(securityCode: peer.expectedCode))
        XCTAssertEqual(verified[0].securityCode?.count, 8)
        XCTAssertTrue(verified[0].securityCode?.allSatisfy { $0.count == 4 && $0.allSatisfy(\.isNumber) } == true)
        XCTAssertEqual(verified[0].masterKeyBase64, peer.masterKeyBase64)
        XCTAssertEqual(verified[0].signingKeyBase64, peer.rosterEntry.signingKeyBase64)
    }

    func testRejectsMasterKeyEqualToSelfSigningKeyEvenWithValidSignatures() throws {
        let sameKey = CryptoKitEd25519RelaySigner()
        let deviceSigner = CryptoKitEd25519RelaySigner()
        let bad = try makeBundle(
            deviceId: peerDeviceId,
            membershipId: peerMemberId,
            masterSigner: sameKey,
            selfSigningSigner: sameKey,
            deviceSigner: deviceSigner
        )
        let discovery = makeDiscovery(deviceIds: [peerDeviceId], bundles: [bad.bundle])

        let verified = ConfidentialDiscoveryVerifier.verifyDiscoveredDevices(
            organisationId: orgId,
            discovery: discovery,
            roster: [bad.rosterEntry]
        )

        XCTAssertEqual(verified.count, 1)
        XCTAssertEqual(verified[0].status, .invalid)
        XCTAssertNil(verified[0].masterKeyBase64)
        XCTAssertNil(verified[0].securityCode)
    }

    func testRejectsBundleSigningKeyMismatchAgainstRoster() throws {
        let peer = try makeBundle(deviceId: peerDeviceId, membershipId: peerMemberId)
        let otherDeviceSigner = CryptoKitEd25519RelaySigner()
        let mismatchedRoster = ConfidentialRosterEntry(
            deviceId: peerDeviceId,
            publicKey: otherDeviceSigner.publicKey,
            signingKeyBase64: otherDeviceSigner.publicKey.base64EncodedString()
        )
        let discovery = makeDiscovery(deviceIds: [peerDeviceId], bundles: [peer.bundle])

        let verified = ConfidentialDiscoveryVerifier.verifyDiscoveredDevices(
            organisationId: orgId,
            discovery: discovery,
            roster: [mismatchedRoster]
        )

        XCTAssertEqual(verified[0].status, .invalid)
        XCTAssertNil(verified[0].masterKeyBase64)
    }

    func testRejectsTamperedCrossSigningOrDeviceSignature() throws {
        let peer = try makeBundle(deviceId: peerDeviceId, membershipId: peerMemberId)
        var badCrossBytes = Data(base64Encoded: peer.bundle.crossSigningSignatureBase64)!
        badCrossBytes[0] ^= 0xFF
        let tamperedCross = ConfidentialDiscoveredVerificationBundle(
            deviceId: peer.bundle.deviceId,
            revision: peer.bundle.revision,
            masterKeyBase64: peer.bundle.masterKeyBase64,
            selfSigningKeyBase64: peer.bundle.selfSigningKeyBase64,
            crossSigningSignatureBase64: badCrossBytes.base64EncodedString(),
            deviceSignatureBase64: peer.bundle.deviceSignatureBase64,
            signatureBase64: peer.bundle.signatureBase64,
            signingKeyBase64: peer.bundle.signingKeyBase64,
            membershipId: peer.bundle.membershipId
        )

        var badDeviceBytes = Data(base64Encoded: peer.bundle.deviceSignatureBase64)!
        badDeviceBytes[63] ^= 0x01
        let tamperedDevice = ConfidentialDiscoveredVerificationBundle(
            deviceId: peer.bundle.deviceId,
            revision: peer.bundle.revision,
            masterKeyBase64: peer.bundle.masterKeyBase64,
            selfSigningKeyBase64: peer.bundle.selfSigningKeyBase64,
            crossSigningSignatureBase64: peer.bundle.crossSigningSignatureBase64,
            deviceSignatureBase64: badDeviceBytes.base64EncodedString(),
            signatureBase64: peer.bundle.signatureBase64,
            signingKeyBase64: peer.bundle.signingKeyBase64,
            membershipId: peer.bundle.membershipId
        )

        let v1 = ConfidentialDiscoveryVerifier.verifyDiscoveredDevices(
            organisationId: orgId,
            discovery: makeDiscovery(deviceIds: [peerDeviceId], bundles: [tamperedCross]),
            roster: [peer.rosterEntry]
        )
        let v2 = ConfidentialDiscoveryVerifier.verifyDiscoveredDevices(
            organisationId: orgId,
            discovery: makeDiscovery(deviceIds: [peerDeviceId], bundles: [tamperedDevice]),
            roster: [peer.rosterEntry]
        )

        XCTAssertEqual(v1[0].status, .invalid)
        XCTAssertEqual(v2[0].status, .invalid)
    }

    func testRejectsDuplicateBundlesAndClassifiesMissing() throws {
        let own = try makeBundle(deviceId: ownDeviceId, membershipId: ownMemberId)
        let discovery = makeDiscovery(
            deviceIds: [ownDeviceId, peerDeviceId],
            bundles: [own.bundle, own.bundle]
        )

        let verified = ConfidentialDiscoveryVerifier.verifyDiscoveredDevices(
            organisationId: orgId,
            discovery: discovery,
            roster: [own.rosterEntry]
        )

        XCTAssertEqual(verified.count, 2)
        XCTAssertEqual(verified[0].deviceId, ownDeviceId)
        XCTAssertEqual(verified[0].status, .invalid, "Duplicate deviceId bundles must fail closed to .invalid")
        XCTAssertEqual(verified[1].deviceId, peerDeviceId)
        XCTAssertEqual(verified[1].status, .missing)
    }

    func testForeignBundleFailsClosedAcrossEntireDiscoveryAndInvalidOrgRejectsOwnCode() throws {
        let own = try makeBundle(deviceId: ownDeviceId, membershipId: ownMemberId)
        let peer = try makeBundle(deviceId: peerDeviceId, membershipId: peerMemberId)
        let foreign = try makeBundle(deviceId: foreignDeviceId, membershipId: peerMemberId)
        let discovery = makeDiscovery(
            deviceIds: [ownDeviceId, peerDeviceId],
            bundles: [own.bundle, peer.bundle, foreign.bundle]
        )

        let verified = ConfidentialDiscoveryVerifier.verifyDiscoveredDevices(
            organisationId: orgId,
            discovery: discovery,
            roster: [own.rosterEntry, peer.rosterEntry, foreign.rosterEntry]
        )

        XCTAssertEqual(verified.count, 2)
        XCTAssertEqual(verified[0].status, .invalid, "Foreign bundle in discovery must fail closed for all devices")
        XCTAssertEqual(verified[1].status, .invalid, "Foreign bundle in discovery must fail closed for all devices")

        XCTAssertNil(
            ConfidentialDiscoveryVerifier.ownSecurityCode(
                organisationId: "not-a-uuid",
                ownDeviceId: ownDeviceId,
                localMasterKeyBase64: own.masterKeyBase64
            )
        )
        XCTAssertNil(
            ConfidentialDiscoveryVerifier.ownSecurityCode(
                organisationId: orgId,
                ownDeviceId: "00000000-0000-0000-0000-000000000000",
                localMasterKeyBase64: own.masterKeyBase64
            )
        )
    }

    func testParseRoomDiscoveryRejectsDuplicateAndForeignBundles() throws {
        let own = try makeBundle(deviceId: ownDeviceId, membershipId: ownMemberId)
        let foreign = try makeBundle(deviceId: foreignDeviceId, membershipId: peerMemberId)

        func encodeDiscovery(deviceIds: [String], bundles: [ConfidentialDiscoveredVerificationBundle]) throws -> Data {
            let bundleDicts: [[String: Any]] = bundles.map { b in
                [
                    "deviceId": b.deviceId,
                    "revision": b.revision,
                    "masterKey": b.masterKeyBase64,
                    "selfSigningKey": b.selfSigningKeyBase64,
                    "crossSigningSignature": b.crossSigningSignatureBase64,
                    "deviceSignature": b.deviceSignatureBase64,
                    "signature": b.signatureBase64,
                    "signingKey": b.signingKeyBase64,
                    "membershipId": b.membershipId,
                ]
            }
            let payload: [String: Any] = [
                "roomId": roomId,
                "channelId": channelId,
                "epoch": 1,
                "algorithm": ConfidentialRelayAlgorithm.openMLS.rawValue,
                "rekeyRequired": false,
                "deviceIds": deviceIds,
                "commitSequence": 1,
                "commitDigest": commitDigest,
                "acceptedAt": "2026-12-17T12:00:00Z",
                "verificationBundles": bundleDicts,
            ]
            return try JSONSerialization.data(withJSONObject: payload)
        }

        let dupData = try encodeDiscovery(deviceIds: [ownDeviceId, peerDeviceId], bundles: [own.bundle, own.bundle])
        XCTAssertThrowsError(try ConfidentialRelayClient.parseRoomDiscovery(dupData)) { error in
            XCTAssertEqual(error as? ConfidentialRelayError, .protocolViolation)
        }

        let foreignData = try encodeDiscovery(deviceIds: [ownDeviceId], bundles: [foreign.bundle])
        XCTAssertThrowsError(try ConfidentialRelayClient.parseRoomDiscovery(foreignData)) { error in
            XCTAssertEqual(error as? ConfidentialRelayError, .protocolViolation)
        }
    }

    func testOwnCodeInvariantLocalMasterKeyOnlyAndKeyChangedOnServerMismatch() throws {
        let own = try makeBundle(deviceId: ownDeviceId, membershipId: ownMemberId)
        let peer = try makeBundle(deviceId: peerDeviceId, membershipId: peerMemberId)
        let discovery = makeDiscovery(deviceIds: [ownDeviceId, peerDeviceId], bundles: [own.bundle, peer.bundle])
        let roster = [own.rosterEntry, peer.rosterEntry]

        // 1. Matching local master key + pinned peer -> both .verified, room .verified.
        let matching = ConfidentialDiscoveryVerifier.evaluateRoomTrust(
            organisationId: orgId,
            discovery: discovery,
            roster: roster,
            ownDeviceId: ownDeviceId,
            ownSigningKeyBase64: own.rosterEntry.signingKeyBase64,
            ownLocalMasterKeyBase64: own.masterKeyBase64,
            pinnedMasterKeys: [peerDeviceId: peer.masterKeyBase64],
            effectiveRekeyRequired: false
        )
        XCTAssertEqual(matching.ownSecurityCode, own.expectedCode)
        XCTAssertEqual(matching.devices[0].status, .verified)
        XCTAssertEqual(matching.devices[1].status, .verified)
        XCTAssertEqual(matching.verificationLevel, .verified)
        XCTAssertFalse(matching.hasTrustWarning)

        // 2. Server returns DIFFERENT signed master key for ownDeviceId -> .keyChanged (NEVER .verified!),
        //    and ownSecurityCode MUST still come exclusively from local key.
        let localMaster = CryptoKitEd25519RelaySigner()
        let localMasterB64 = localMaster.publicKey.base64EncodedString()
        let localExpectedCode = try ConfidentialRelayStatementBuilder.crossSigningSecurityCode(
            organisationId: orgId,
            deviceId: ownDeviceId,
            masterKey: localMaster.publicKey
        )
        let mismatchedOwn = ConfidentialDiscoveryVerifier.evaluateRoomTrust(
            organisationId: orgId,
            discovery: discovery,
            roster: roster,
            ownDeviceId: ownDeviceId,
            ownSigningKeyBase64: own.rosterEntry.signingKeyBase64,
            ownLocalMasterKeyBase64: localMasterB64,
            pinnedMasterKeys: [peerDeviceId: peer.masterKeyBase64],
            effectiveRekeyRequired: false
        )
        XCTAssertEqual(mismatchedOwn.ownSecurityCode, localExpectedCode)
        XCTAssertNotEqual(mismatchedOwn.ownSecurityCode, own.expectedCode)
        XCTAssertEqual(mismatchedOwn.devices[0].status, .keyChanged)
        XCTAssertEqual(mismatchedOwn.devices[0].securityCode, localExpectedCode)
        XCTAssertEqual(mismatchedOwn.verificationLevel, .unverified)
        XCTAssertTrue(mismatchedOwn.hasTrustWarning)

        // 3. Local master key unavailable (nil) -> .unverifiedSigned with ownSecurityCode == nil (NEVER server discovery!).
        let missingLocal = ConfidentialDiscoveryVerifier.evaluateRoomTrust(
            organisationId: orgId,
            discovery: discovery,
            roster: roster,
            ownDeviceId: ownDeviceId,
            ownSigningKeyBase64: own.rosterEntry.signingKeyBase64,
            ownLocalMasterKeyBase64: nil,
            pinnedMasterKeys: [peerDeviceId: peer.masterKeyBase64],
            effectiveRekeyRequired: false
        )
        XCTAssertNil(missingLocal.ownSecurityCode)
        XCTAssertEqual(missingLocal.devices[0].status, .unverifiedSigned)
        XCTAssertNil(missingLocal.devices[0].securityCode)
        XCTAssertEqual(missingLocal.verificationLevel, .unverified)
    }

    func testPeerKeyChangedSetsWarningAndRedactsCodesInDescriptions() throws {
        let own = try makeBundle(deviceId: ownDeviceId, membershipId: ownMemberId)
        let peer = try makeBundle(deviceId: peerDeviceId, membershipId: peerMemberId)
        let oldPeerPin = CryptoKitEd25519RelaySigner().publicKey.base64EncodedString()
        let discovery = makeDiscovery(deviceIds: [ownDeviceId, peerDeviceId], bundles: [own.bundle, peer.bundle])

        let snapshot = ConfidentialDiscoveryVerifier.evaluateRoomTrust(
            organisationId: orgId,
            discovery: discovery,
            roster: [own.rosterEntry, peer.rosterEntry],
            ownDeviceId: ownDeviceId,
            ownSigningKeyBase64: own.rosterEntry.signingKeyBase64,
            ownLocalMasterKeyBase64: own.masterKeyBase64,
            pinnedMasterKeys: [peerDeviceId: oldPeerPin],
            effectiveRekeyRequired: false
        )

        XCTAssertEqual(snapshot.devices[1].status, .keyChanged)
        XCTAssertTrue(snapshot.hasTrustWarning)
        XCTAssertEqual(snapshot.verificationLevel, .unverified)

        let desc = "\(snapshot) \(snapshot.devices[0]) \(snapshot.devices[1])"
        for group in own.expectedCode + peer.expectedCode {
            XCTAssertFalse(desc.contains(group), "Security code digits must never appear in log descriptions")
        }
    }

    func testConstantTimeEquals() {
        let a = Data(repeating: 0xAB, count: 32)
        var b = a
        XCTAssertTrue(ConfidentialConstantTime.equals(a, b))
        b[31] ^= 0x01
        XCTAssertFalse(ConfidentialConstantTime.equals(a, b))
        XCTAssertFalse(ConfidentialConstantTime.equals(a, Data(repeating: 0xAB, count: 31)))
    }
}
