import CryptoKit
import Foundation
#if canImport(Darwin)
import Darwin
#else
import Glibc
#endif

private func require(_ condition: Bool) throws {
    guard condition else { throw KoderaMobileFfiError.invalidInput }
}

private func visible(_ value: String, limit: Int, token: Bool = false) -> Bool {
    (1...limit).contains(value.utf8.count) && value.utf8.allSatisfy {
        (33...126).contains($0) && (token || ($0 != 34 && $0 != 92))
    }
}

private func validAuthority(_ authority: Substring) -> Bool {
    let port: Substring
    if authority.first == "[" {
        guard let end = authority.firstIndex(of: "]") else { return false }
        let literal = authority[authority.index(after: authority.startIndex)..<end]
        // Darwin's inet_pton accepts overlong hex groups and leading zeros in dotted
        // octets. Rust's Ipv6Addr rejects both spellings.
        for group in literal.split(separator: ":") {
            if group.contains(".") {
                guard group.split(separator: ".", omittingEmptySubsequences: false).allSatisfy({
                    (1...3).contains($0.utf8.count) && ($0.first != "0" || $0 == "0")
                }) else { return false }
            } else if group.utf8.count > 4 { return false }
        }
        var addr = in6_addr()
        guard literal.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) || $0 == 58 || $0 == 46 }),
              inet_pton(AF_INET6, String(literal), &addr) == 1 else { return false }
        port = authority[authority.index(after: end)...]
    } else {
        let host = authority.prefix { $0 != ":" }
        guard !host.isEmpty, host.split(separator: ".", omittingEmptySubsequences: false).allSatisfy({ label in
            (1...63).contains(label.utf8.count) && label.first != "-" && label.last != "-" &&
                label.utf8.allSatisfy { (97...122).contains($0) || (48...57).contains($0) || $0 == 45 }
        }) else { return false }
        port = authority.dropFirst(host.count)
    }
    guard !port.isEmpty else { return true }
    let digits = port.dropFirst()
    return port.first == ":" && digits.first != "0" && digits.utf8.allSatisfy { (48...57).contains($0) }
        && UInt16(digits) != nil
}

private func validURL(_ value: String, pathAllowed: Bool) -> Bool {
    guard visible(value, limit: 512), !value.contains("?"), !value.contains("#"), !value.hasSuffix("/") else { return false }
    let secure = value.hasPrefix("https://")
    guard secure || value.hasPrefix("http://") else { return false }
    let rest = value.dropFirst(secure ? 8 : 7)
    let authority = rest.prefix { $0 != "/" }
    return validAuthority(authority) && (pathAllowed || authority == rest)
        && (secure || authority.hasPrefix("localhost:") || authority.hasPrefix("127.0.0.1:"))
}

public struct VaultAccount: Hashable, Sendable {
    public let serverName: String
    public let userId: String

    public init(serverName: String, userId: String) throws {
        try require(serverName.utf8.count <= 255 && validAuthority(serverName[...]))
        try require(userId.utf8.count <= 255 && userId.first == "@")
        let parts = userId.dropFirst().split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false)
        try require(parts.count == 2 &&
            parts[1] == serverName && !parts[0].isEmpty && parts[0].utf8.allSatisfy {
                (97...122).contains($0) || (48...57).contains($0) || "._=-/+".utf8.contains($0)
            })
        self.serverName = serverName
        self.userId = userId
    }
}

public struct MatrixSessionRecord: Codable, Sendable {
    public enum Role: String, Codable, Sendable { case app, notifications }
    public let role: Role
    public let homeserverOrigin, deviceId, accessToken: String
    public let refreshToken: String?
    public let issuedAtMs: UInt64
    public let pusherIds: [String]

    private enum CodingKeys: String, CodingKey {
        case role, homeserverOrigin = "homeserver_origin", deviceId = "device_id", accessToken = "access_token",
             refreshToken = "refresh_token", issuedAtMs = "issued_at_ms", pusherIds = "pusher_ids"
    }

    public init(role: Role, homeserverOrigin: String, deviceId: String, accessToken: String, refreshToken: String?,
                issuedAtMs: UInt64, pusherIds: Set<String>) throws {
        self.role = role
        self.homeserverOrigin = homeserverOrigin
        self.deviceId = deviceId
        self.accessToken = accessToken
        self.refreshToken = refreshToken
        self.issuedAtMs = issuedAtMs
        self.pusherIds = pusherIds.sorted()
        try validate()
    }

    private func validate() throws {
        try require(validURL(homeserverOrigin, pathAllowed: false) && visible(deviceId, limit: 255) &&
            visible(accessToken, limit: 4096, token: true) && refreshToken.map { visible($0, limit: 4096, token: true) } != false &&
            issuedAtMs < (1 << 48) && pusherIds.count <= 16 && pusherIds.allSatisfy { visible($0, limit: 512) } &&
            pusherIds == Set(pusherIds).sorted())
    }

    public func encoded() throws -> Data {
        try validate()
        // Validation restricts every string to visible ASCII. Only tokens admit quotes or backslashes.
        func escapedToken(_ token: String) -> String {
            token.replacingOccurrences(of: "\\", with: "\\\\").replacingOccurrences(of: "\"", with: "\\\"")
        }
        let pushers = pusherIds.map { "\"\($0)\"" }.joined(separator: ",")
        var json = #"{"access_token":"\#(escapedToken(accessToken))","device_id":"\#(deviceId)""#
        json += #","homeserver_origin":"\#(homeserverOrigin)","issued_at_ms":\#(issuedAtMs),"pusher_ids":[\#(pushers)]"#
        if let refreshToken { json += #","refresh_token":"\#(escapedToken(refreshToken))""# }
        json += #","role":"\#(role.rawValue)"}"#
        return Data(json.utf8)
    }

    public static func decode(_ data: Data) throws -> Self {
        try require(data.count <= Kdv1SessionVaultCodec.maxPlaintextByteCount)
        let record = try JSONDecoder().decode(Self.self, from: data)
        try require(try record.encoded() == data)
        return record
    }

    public static func fromPersistedSession(_ data: Data, account: VaultAccount, issuedAtMs: UInt64) throws -> Self {
        let map = try StrictFfiJson.parseObject(data, byteLimit: Kdv1SessionVaultCodec.maxPlaintextByteCount)
        let allowed = ["version", "server_name", "user_id", "homeserver_origin", "device_id", "access_token", "refresh_token"]
        guard map.keys.allSatisfy(allowed.contains), map["version"]?.uint64Value == 1,
              map["server_name"]?.stringValue == account.serverName, map["user_id"]?.stringValue == account.userId,
              let origin = map["homeserver_origin"]?.stringValue, let device = map["device_id"]?.stringValue,
              Kdv1SessionVaultCodec.isValidVaultDeviceId(device), let token = map["access_token"]?.stringValue
        else { throw KoderaMobileFfiError.invalidInput }
        let refresh = map["refresh_token"]
        try require(refresh == nil || refresh == .null || refresh?.stringValue != nil)
        return try Self(role: .app, homeserverOrigin: origin, deviceId: device, accessToken: token,
                          refreshToken: refresh?.stringValue, issuedAtMs: issuedAtMs, pusherIds: [])
    }
}

public enum Kdv2SessionVaultCodec {
    private static let magic = Data("KDV2".utf8)
    public enum Version { case v1, v2 }
    public enum FrameError: Error { case truncated, unknownVersion, versionMismatch }

    public static func version(of sealed: Data) throws -> Version {
        guard sealed.count >= 4 else { throw FrameError.truncated }
        if sealed.starts(with: magic) { return .v2 }
        if sealed.starts(with: Kdv1SessionVaultCodec.magic) { return .v1 }
        throw FrameError.unknownVersion
    }

    static func aad(issuer: String, account: VaultAccount) throws -> Data {
        try require(validURL(issuer, pathAllowed: true))
        var bytes = Data("kodera-mobile-session-vault-kdv2\0".utf8)
        for field in [issuer, account.serverName, account.userId] {
            var count = UInt32(field.utf8.count).bigEndian
            withUnsafeBytes(of: &count) { bytes.append(contentsOf: $0) }
            bytes.append(contentsOf: field.utf8)
        }
        return bytes
    }

    fileprivate static func checkFrame(_ sealed: Data) throws {
        guard try version(of: sealed) == .v2 else { throw FrameError.versionMismatch }
        guard sealed.count >= 33 else { throw FrameError.truncated }
        guard sealed.count <= 32 + Kdv1SessionVaultCodec.maxPlaintextByteCount else { throw KoderaMobileFfiError.capacityExceeded }
    }

    public static func seal(_ data: Data, issuer: String, account: VaultAccount, key: Data) throws -> Data {
        try seal(data, issuer: issuer, account: account, key: key, nonce: nil)
    }

    static func seal(_ data: Data, issuer: String, account: VaultAccount, key: Data, nonce: Data?) throws -> Data {
        try require(key.count == 32 && (1...Kdv1SessionVaultCodec.maxPlaintextByteCount).contains(data.count))
        try require(nonce == nil || nonce?.count == 12)
        let box = try AES.GCM.seal(data, using: SymmetricKey(data: key), nonce: try nonce.map(AES.GCM.Nonce.init(data:)),
                                   authenticating: aad(issuer: issuer, account: account))
        guard let combined = box.combined else { throw KoderaMobileFfiError.authenticationFailed }
        return magic + combined
    }

    public static func open(_ sealed: Data, issuer: String, account: VaultAccount, key: Data) throws -> Data {
        try checkFrame(sealed)
        try require(key.count == 32)
        let binding = try aad(issuer: issuer, account: account)
        do {
            return try AES.GCM.open(AES.GCM.SealedBox(combined: sealed.dropFirst(4)), using: SymmetricKey(data: key),
                                    authenticating: binding)
        } catch { throw KoderaMobileFfiError.authenticationFailed }
    }

    /// A timestamp selects typed migration. Without one the legacy plaintext is preserved byte for byte.
    static func migrate(_ sealed: Data, organisationId: String, deviceId: String, legacyKey: Data,
                        issuer: String, account: VaultAccount, key: Data, issuedAtMs: UInt64? = nil,
                        nonce: Data? = nil) throws -> Data {
        guard try version(of: sealed) == .v1 else { throw FrameError.versionMismatch }
        var data = try Kdv1SessionVaultCodec.open(organisationId: organisationId, deviceId: deviceId, keyData: legacyKey, sealed: Data(sealed))
        defer { data.resetBytes(in: data.indices) }
        if let issuedAtMs {
            let record = try MatrixSessionRecord.fromPersistedSession(data, account: account, issuedAtMs: issuedAtMs)
            return try seal(record.encoded(), issuer: issuer, account: account, key: key, nonce: nonce)
        }
        return try seal(data, issuer: issuer, account: account, key: key, nonce: nonce)
    }

    public static func migrateRaw(_ sealed: Data, organisationId: String, deviceId: String, legacyKey: Data,
                                  issuer: String, account: VaultAccount, key: Data) throws -> Data {
        try migrate(sealed, organisationId: organisationId, deviceId: deviceId, legacyKey: legacyKey,
                    issuer: issuer, account: account, key: key)
    }

    public static func migrateSession(_ sealed: Data, organisationId: String, deviceId: String, legacyKey: Data,
                                      issuer: String, account: VaultAccount, key: Data, issuedAtMs: UInt64) throws -> Data {
        try migrate(sealed, organisationId: organisationId, deviceId: deviceId, legacyKey: legacyKey,
                    issuer: issuer, account: account, key: key, issuedAtMs: issuedAtMs)
    }
}

public struct IssuerVaultEntry: Sendable {
    private struct Row: Codable {
        let sealed_hex, server_name, user_id: String
    }
    private struct Wire: Codable {
        let installation_id: String?
        let issuer: String
        let sessions: [Row]
        let v: Int
    }
    private static let limit = 4 * 1024 * 1024
    public let issuer: String
    public let installationId: String?
    public private(set) var sessions: [VaultAccount: Data] = [:]

    public static func base64url(_ data: Data) -> String {
        data.base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    public init(issuer: String, installationId: String?) throws {
        try require(validURL(issuer, pathAllowed: true))
        if let id = installationId {
            try require((22...43).contains(id.utf8.count))
            let base64 = id.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
            let padding = String(repeating: "=", count: (4 - base64.utf8.count % 4) % 4)
            guard let raw = Data(base64Encoded: base64 + padding), (16...32).contains(raw.count),
                  Self.base64url(raw) == id else { throw KoderaMobileFfiError.invalidInput }
        }
        self.issuer = issuer
        self.installationId = installationId
    }

    public mutating func insert(_ sealed: Data, for account: VaultAccount) throws {
        try Kdv2SessionVaultCodec.checkFrame(sealed)
        var next = self
        next.sessions[account] = sealed
        try next.checkSize()
        self = next
    }

    /// Drops one account's sealed session, with the pusher IDs it carries. Every other account of this issuer,
    /// and the installation ID, stay. Returns whether a session was there.
    @discardableResult
    public mutating func remove(_ account: VaultAccount) -> Bool {
        sessions.removeValue(forKey: account) != nil
    }

    public func withInstallationId(_ id: String) throws -> Self {
        var next = try Self(issuer: issuer, installationId: id)
        next.sessions = sessions
        try next.checkSize()
        return next
    }

    private func checkSize() throws {
        // Fixed JSON punctuation and field names, plus one comma between adjacent rows.
        let rowBytes = sessions.reduce(0) { len, pair in
            len + #"{"sealed_hex":"","server_name":"","user_id":""}"#.utf8.count + pair.key.serverName.utf8.count + pair.key.userId.utf8.count + 2 * pair.value.count
        }
        let size = #"{"issuer":"","sessions":[],"v":2}"#.utf8.count + issuer.utf8.count
            + (installationId.map { #""installation_id":"","#.utf8.count + $0.utf8.count } ?? 0)
            + rowBytes + max(0, sessions.count - 1)
        guard sessions.count <= 64 && size <= Self.limit else { throw KoderaMobileFfiError.capacityExceeded }
    }

    public func encoded() throws -> Data {
        let id = installationId.map { #""installation_id":"\#($0)","# } ?? ""
        var json = #"{\#(id)"issuer":"\#(issuer)","sessions":["#
        let ordered = sessions.sorted { ($0.key.serverName, $0.key.userId) < ($1.key.serverName, $1.key.userId) }
        for (index, pair) in ordered.enumerated() {
            if index > 0 { json += "," }
            json += #"{"sealed_hex":"\#(KoderaMobileFfiBridge.encodeHex(pair.value))""#
            json += #","server_name":"\#(pair.key.serverName)","user_id":"\#(pair.key.userId)"}"#
        }
        json += #"],"v":2}"#
        return Data(json.utf8)
    }

    public static func decode(_ data: Data) throws -> Self {
        try require(data.count <= limit)
        let wire = try JSONDecoder().decode(Wire.self, from: data)
        try require(wire.v == 2 && wire.sessions.count <= 64)
        var entry = try Self(issuer: wire.issuer, installationId: wire.installation_id)
        for row in wire.sessions {
            let account = try VaultAccount(serverName: row.server_name, userId: row.user_id)
            try entry.insert(KoderaMobileFfiBridge.decodeHex(row.sealed_hex), for: account)
        }
        try require(try entry.encoded() == data)
        return entry
    }
}
