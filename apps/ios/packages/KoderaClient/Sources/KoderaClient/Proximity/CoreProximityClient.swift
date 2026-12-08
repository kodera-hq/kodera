import Foundation
import KoderaDomain

/// Volatile workspace-scoped radio material; never encoded for storage or logging.
public struct ProximityBootstrap: Sendable {
    public let workspaceId: String
    public let scopeTag: String
    public let epoch: UInt32
    public let epochMacKey: Data
    public let epochExpiresAtUnixSeconds: UInt64
}

public struct ProximityCheckInReceipt: Equatable, Sendable {
    public let workspaceId: String
    public let eventScope: String
    public let handle: String
    public let statusNote: String
    public let rollingPseudonym: String
    public let epoch: UInt32
    public let ttlSeconds: UInt64
    public let expiresAt: UInt64
    public let gpsPersisted: Bool
}

public struct ProximityBrokerPeer: Equatable, Sendable {
    public let handle: String
    public let statusNote: String
    public let rollingPseudonym: String
    public let transport: String
    public let distanceBand: String
    public let expiresInSeconds: UInt64
    public let expiresAt: UInt64

    public init(handle: String, statusNote: String, rollingPseudonym: String, transport: String,
                distanceBand: String, expiresInSeconds: UInt64, expiresAt: UInt64) {
        self.handle = handle
        self.statusNote = statusNote
        self.rollingPseudonym = rollingPseudonym
        self.transport = transport
        self.distanceBand = distanceBand
        self.expiresInSeconds = expiresInSeconds
        self.expiresAt = expiresAt
    }
}

public enum ProximityBootstrapFailure: Error, Equatable, Sendable {
    case unavailable, refused, malformed
}

/// Accesses foreground presence only through the accepted session's bounded Core requester.
public actor CoreProximityClient {
    private let requester: CoreRequester
    private let clock: @Sendable () -> UInt64
    public init(requester: CoreRequester, clock: @escaping @Sendable () -> UInt64 = { ProximityBounds.currentUnixSeconds() }) {
        self.requester = requester
        self.clock = clock
    }

    public func bootstrap(workspaceId: String) async throws -> ProximityBootstrap {
        guard TrustPolicy.canonicalNonNilUUID(workspaceId) else { throw ProximityBootstrapFailure.malformed }
        let body = try JSONSerialization.data(withJSONObject: ["workspace_id": workspaceId, "event_scope": "default"])
        switch await requester.post(path: "/api/v1/proximity/bootstrap", jsonBody: body) {
        case let .answered(status, body) where status == 200:
            return try Self.decode(body, workspaceId: workspaceId, nowUnixSeconds: clock())
        case .forbidden, .signedOut, .signedOutNotWiped:
            throw ProximityBootstrapFailure.refused
        default:
            throw ProximityBootstrapFailure.unavailable
        }
    }

    public func checkIn(workspaceId: String, beaconTokenHex: String, ttlSeconds: UInt64,
                        statusNote: String, handle: String?, transport: String = "hybrid",
                        distanceBand: String = "near") async throws -> ProximityCheckInReceipt {
        guard TrustPolicy.canonicalNonNilUUID(workspaceId), Self.isHex(beaconTokenHex, count: 64),
              (60...7200).contains(ttlSeconds), Self.validNote(statusNote),
              handle.map(Self.validHandle) ?? true, Self.validTransport(transport),
              ProximityRadioDistanceBand(rawValue: distanceBand) != nil else { throw ProximityBootstrapFailure.malformed }
        var fields: [String: Any] = ["workspace_id": workspaceId, "event_scope": "default",
            "beacon_token": beaconTokenHex, "ttl_seconds": ttlSeconds, "status_note": statusNote,
            "transport": transport, "distance_band": distanceBand]
        if let handle { fields["handle"] = handle }
        let body = try JSONSerialization.data(withJSONObject: fields)
        let data = try Self.answer(await requester.post(path: "/api/v1/proximity/checkin", jsonBody: body), status: 201)
        guard let result = try StrictJSON.parse(data).object,
              Set(result.keys) == ["workspace_id", "event_scope", "handle", "status_note", "rolling_pseudonym",
                                   "epoch", "ttl_seconds", "expires_at", "gps_persisted"],
              result["workspace_id"]?.string == workspaceId, result["event_scope"]?.string == "default",
              let name = result["handle"]?.string, Self.validHandle(name),
              let note = result["status_note"]?.string, Self.validNote(note),
              let pseudonym = result["rolling_pseudonym"]?.string, Self.isHex(pseudonym, count: 16),
              let epoch = result["epoch"]?.integer, let epochUInt32 = UInt32(exactly: epoch),
              let ttl = result["ttl_seconds"]?.integer, let ttlUInt64 = UInt64(exactly: ttl), ttlUInt64 == ttlSeconds,
              let expires = result["expires_at"]?.integer, let expiresUInt64 = UInt64(exactly: expires),
              case .boolean(false) = result["gps_persisted"] else { throw ProximityBootstrapFailure.malformed }
        return ProximityCheckInReceipt(workspaceId: workspaceId, eventScope: "default", handle: name,
            statusNote: note, rollingPseudonym: pseudonym, epoch: epochUInt32, ttlSeconds: ttlUInt64,
            expiresAt: expiresUInt64, gpsPersisted: false)
    }

    public func resolve(workspaceId: String,
                        observedTokens: [(beaconTokenHex: String, distanceBand: String?, transport: String?)]) async throws -> [ProximityBrokerPeer] {
        guard TrustPolicy.canonicalNonNilUUID(workspaceId), observedTokens.count <= 32 else { throw ProximityBootstrapFailure.malformed }
        let observations: [[String: String]] = try observedTokens.map { token, band, transport in
            guard Self.isHex(token, count: 64), band.map({ ProximityRadioDistanceBand(rawValue: $0) != nil }) ?? true,
                  transport.map(Self.validTransport) ?? true else { throw ProximityBootstrapFailure.malformed }
            var fields = ["beacon_token": token]
            fields["distance_band"] = band
            fields["transport"] = transport
            return fields
        }
        let body = try JSONSerialization.data(withJSONObject: ["workspace_id": workspaceId,
            "event_scope": "default", "observed_tokens": observations])
        return try Self.decodePeers(Self.answer(await requester.post(path: "/api/v1/proximity/resolve", jsonBody: body), status: 200),
                                    workspaceId: workspaceId, includesSelf: false)
    }

    public func nearby(workspaceId: String) async throws -> [ProximityBrokerPeer] {
        guard TrustPolicy.canonicalNonNilUUID(workspaceId) else { throw ProximityBootstrapFailure.malformed }
        return try Self.decodePeers(Self.answer(await requester.get(path: "/api/v1/proximity/nearby",
            query: [("workspace_id", workspaceId), ("event_scope", "default")]), status: 200),
            workspaceId: workspaceId, includesSelf: true)
    }

    public func departPresence(workspaceId: String) async {
        guard TrustPolicy.canonicalNonNilUUID(workspaceId),
              let body = try? JSONSerialization.data(withJSONObject: ["workspace_id": workspaceId, "event_scope": "default"]) else { return }
        await withTaskGroup(of: Void.self) { group in
            group.addTask { [requester] in
                _ = await requester.post(path: "/api/v1/proximity/checkout", jsonBody: body)
            }
            group.addTask { try? await Task.sleep(nanoseconds: 3_000_000_000) }
            _ = await group.next()
            group.cancelAll()
        }
    }

    private static func answer(_ reply: CoreReply, status: Int) throws -> Data {
        switch reply {
        case let .answered(code, data) where code == status: return data
        case .forbidden, .signedOut, .signedOutNotWiped: throw ProximityBootstrapFailure.refused
        default: throw ProximityBootstrapFailure.unavailable
        }
    }

    private static func isHex(_ value: String, count: Int) -> Bool {
        value.utf8.count == count && value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    private static func validHandle(_ value: String) -> Bool {
        (2...32).contains(value.utf8.count) && value.utf8.first.map { (97...122).contains($0) || (48...57).contains($0) } == true &&
            value.utf8.allSatisfy { (97...122).contains($0) || (48...57).contains($0) || $0 == 95 || $0 == 45 }
    }

    private static func validNote(_ value: String) -> Bool {
        value.unicodeScalars.count <= 80 && !value.unicodeScalars.contains { scalar in
            switch scalar.properties.generalCategory {
            case .control, .format, .surrogate, .privateUse, .unassigned:
                return true
            default:
                return false
            }
        }
    }

    private static func validTransport(_ value: String) -> Bool {
        ["ble", "mdns_quic", "hybrid"].contains(value)
    }

    static func decodePeers(_ data: Data, workspaceId: String, includesSelf: Bool) throws -> [ProximityBrokerPeer] {
        let keys: Set<String> = includesSelf ? ["workspace_id", "event_scope", "self", "peers"] : ["workspace_id", "event_scope", "peers"]
        guard let fields = try StrictJSON.parse(data).object, Set(fields.keys) == keys,
              fields["workspace_id"]?.string == workspaceId, fields["event_scope"]?.string == "default",
              let peers = fields["peers"]?.array, peers.count <= 512 else { throw ProximityBootstrapFailure.malformed }
        if includesSelf {
            guard let own = fields["self"]?.object, Set(own.keys) == ["handle", "status_note", "expires_in_seconds", "expires_at"],
                  let handle = own["handle"]?.string, validHandle(handle), let note = own["status_note"]?.string, validNote(note),
                  let ttl = own["expires_in_seconds"]?.integer, let ttlUInt64 = UInt64(exactly: ttl), (1...7200).contains(ttlUInt64),
                  let expires = own["expires_at"]?.integer, UInt64(exactly: expires) != nil else { throw ProximityBootstrapFailure.malformed }
        }
        var seen: Set<String> = []
        return try peers.map { value in
            guard let peer = value.object,
                  Set(peer.keys) == ["handle", "status_note", "rolling_pseudonym", "transport", "distance_band", "expires_in_seconds", "expires_at"],
                  let handle = peer["handle"]?.string, validHandle(handle),
                  let note = peer["status_note"]?.string, validNote(note),
                  let pseudonym = peer["rolling_pseudonym"]?.string, isHex(pseudonym, count: 16), seen.insert(pseudonym).inserted,
                  let transport = peer["transport"]?.string, validTransport(transport),
                  let band = peer["distance_band"]?.string, ProximityRadioDistanceBand(rawValue: band) != nil,
                  let ttl = peer["expires_in_seconds"]?.integer, let ttlUInt64 = UInt64(exactly: ttl), (1...7200).contains(ttlUInt64),
                  let expires = peer["expires_at"]?.integer, let expiresUInt64 = UInt64(exactly: expires) else { throw ProximityBootstrapFailure.malformed }
            return ProximityBrokerPeer(handle: handle, statusNote: note, rollingPseudonym: pseudonym,
                transport: transport, distanceBand: band, expiresInSeconds: ttlUInt64, expiresAt: expiresUInt64)
        }
    }

    static func decode(_ data: Data, workspaceId: String, nowUnixSeconds: UInt64 = ProximityBounds.currentUnixSeconds()) throws -> ProximityBootstrap {
        guard let fields = try StrictJSON.parse(data).object,
              Set(fields.keys) == ["workspace_id", "event_scope", "epoch_mac_key", "epoch", "epoch_expires_at", "epoch_rotation_seconds"],
              fields["workspace_id"]?.string == workspaceId,
              TrustPolicy.canonicalNonNilUUID(workspaceId),
              fields["event_scope"]?.string == "default",
              let hex = fields["epoch_mac_key"]?.string,
              hex.utf8.count == 64, hex.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }),
              fields["epoch_rotation_seconds"]?.integer == 900,
              let epoch = fields["epoch"]?.integer, epoch >= 0, epoch <= Int64(UInt32.max),
              UInt64(epoch) == nowUnixSeconds / 900,
              let expires = fields["epoch_expires_at"]?.integer,
              expires == (epoch + 1) * 900, UInt64(expires) > nowUnixSeconds else {
            throw ProximityBootstrapFailure.malformed
        }
        var key = Data(capacity: 32)
        let bytes = Array(hex.utf8)
        for index in stride(from: 0, to: bytes.count, by: 2) {
            guard let byte = UInt8(String(decoding: bytes[index..<(index + 2)], as: UTF8.self), radix: 16) else {
                throw ProximityBootstrapFailure.malformed
            }
            key.append(byte)
        }
        guard key.contains(where: { $0 != 0 }) else { throw ProximityBootstrapFailure.malformed }
        return ProximityBootstrap(workspaceId: workspaceId, scopeTag: "default", epoch: UInt32(epoch),
                                  epochMacKey: key, epochExpiresAtUnixSeconds: UInt64(expires))
    }
}
