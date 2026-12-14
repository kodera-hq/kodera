import CryptoKit
import Foundation
import KoderaClient
import KoderaDomain

/// The identity of one local homeserver session. The API origin and the Matrix server name can differ.
public struct MatrixSignOutTarget: Codable, Equatable, Sendable {
    public let issuer, subject, homeserverOrigin, serverName: String
}

public struct MatrixSignOutIntent: Codable, Equatable, Sendable {
    public let id: UUID
    public let target: MatrixSignOutTarget
    public var organisationId: String?
    var installationId: String?
    var accessToken: String?
    var directLogout = false
    var retryAfter: Date?

    public var needsRealmGrant: Bool { installationId != nil && accessToken == nil }
}

struct ExchangeAdmission: Codable {
    let id: UUID
    let target: MatrixSignOutTarget
    let organisationId: String
    let installationId: String
    var issuedToken: String?
}

/// The journal and its key use a separate Keychain namespace so retiring the session vault cannot
/// delete an outstanding sign-out. The vault gate serializes these short storage transactions.
struct SignOutIntentStore: Sendable {
    static let service = "io.kodera.app.session.retirement"
    private static let aad = Data(service.utf8)

    struct Workspace: Codable, Equatable {
        let issuer, userId, serverName, organisationId, deviceId: String

        init(_ binding: SessionVaultBinding) {
            issuer = binding.issuer
            userId = binding.account.userId
            serverName = binding.account.serverName
            organisationId = binding.organisationId
            deviceId = binding.deviceId
        }

        var binding: SessionVaultBinding? {
            guard let account = try? VaultAccount(serverName: serverName, userId: userId) else { return nil }
            return SessionVaultBinding(issuer: issuer, account: account, organisationId: organisationId, deviceId: deviceId)
        }
    }

    struct Journal: Codable {
        var intents: [MatrixSignOutIntent] = []
        var admissions: [ExchangeAdmission] = []
        var workspaces: [Workspace] = []
        var workspaceWipes: [Workspace] = []
        var closedWorkspaces: [Workspace] = []

        func refuses(_ binding: SessionVaultBinding) -> Bool {
            (workspaceWipes + closedWorkspaces).contains {
                $0.issuer == binding.issuer && $0.organisationId == binding.organisationId
                    && $0.serverName == binding.account.serverName && $0.userId == binding.account.userId
            }
        }

        mutating func keep(_ intent: MatrixSignOutIntent) {
            if let index = intents.firstIndex(where: {
                $0.id == intent.id || (intent.accessToken != nil && $0.target == intent.target
                    && $0.installationId == intent.installationId && $0.accessToken == intent.accessToken)
            }) {
                if intents[index].organisationId == nil { intents[index].organisationId = intent.organisationId }
            } else {
                intents.append(intent)
            }
        }
    }

    let key: any TokenStore
    let sealed: any TokenStore
    let scopeID: UUID

    init(key: any TokenStore = KeychainTokenStore(service: Self.service, account: "key"),
         sealed: any TokenStore = KeychainTokenStore(service: Self.service, account: "journal"),
         scopeID: UUID = UUID()) {
        self.key = key
        self.sealed = sealed
        self.scopeID = scopeID
    }

    func read() throws -> Journal {
        guard let data = try sealed.load() else { return Journal() }
        guard let keyData = try key.load(), keyData.count == 32 else {
            throw KoderaMobileFfiError.authenticationFailed
        }
        let plain = try AES.GCM.open(AES.GCM.SealedBox(combined: data), using: SymmetricKey(data: keyData),
                                     authenticating: Self.aad)
        return try JSONDecoder().decode(Journal.self, from: plain)
    }

    func save(_ journal: Journal) throws {
        let keyData: Data
        if let existing = try key.load() {
            guard existing.count == 32 else { throw KoderaMobileFfiError.authenticationFailed }
            keyData = existing
        } else {
            keyData = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
            try key.save(keyData)
        }
        let box = try AES.GCM.seal(JSONEncoder().encode(journal), using: SymmetricKey(data: keyData),
                                   authenticating: Self.aad)
        guard let data = box.combined else { throw KoderaMobileFfiError.invalidInput }
        try sealed.save(data)
    }
}

/// One replay holds a claim on its intent while doing I/O. Other intents, including another issuer's,
/// can progress independently. Each storage update compares the claimed snapshot before writing.
public struct MatrixSignOutReplay: Sendable {
    public typealias Lookup = @Sendable (MatrixSignOutIntent) async -> TenantExchangeLookup
    public typealias Token = @Sendable (MatrixSignOutTarget) async throws(AccessTokenFailure) -> String

    private let vault: KeychainSessionVault
    private let protocolClass: URLProtocol.Type?
    private let loopback: LoopbackPolicy
    private let sleep: @Sendable (Duration) async throws -> Void
    private let now: @Sendable () -> Date

    public init(vault: KeychainSessionVault, protocolClass: URLProtocol.Type? = nil, loopback: LoopbackPolicy,
                sleep: @escaping @Sendable (Duration) async throws -> Void = { try await Task.sleep(for: $0) },
                now: @escaping @Sendable () -> Date = { Date() }) {
        self.vault = vault
        self.protocolClass = protocolClass
        self.loopback = loopback
        self.sleep = sleep
        self.now = now
    }

    public func run(issuer: String? = nil, excludingIssuer: String? = nil, fence: SessionFence? = nil, lookup: Lookup,
                    hasGrant: @Sendable (MatrixSignOutTarget) async -> Bool = { _ in true },
                    token: Token) async throws {
        for snapshot in try vault.pendingSignOuts()
            where (issuer == nil || snapshot.target.issuer == issuer) && snapshot.target.issuer != excludingIssuer {
            guard !Task.isCancelled, fence?.isInvalidated != true else { return }
            guard vault.claimSignOut(snapshot) else { continue }
            defer { vault.releaseSignOut(snapshot) }
            try await replay(snapshot, fence: fence, lookup: lookup, hasGrant: hasGrant, token: token)
        }
    }

    private func replay(_ snapshot: MatrixSignOutIntent, fence: SessionFence?, lookup: Lookup,
                        hasGrant: @Sendable (MatrixSignOutTarget) async -> Bool, token: Token) async throws {
        var intent = snapshot
        if !intent.directLogout, let installationId = intent.installationId, await hasGrant(intent.target) {
            let endpoint = await lookup(intent)
            if case .unavailable = endpoint { return }
            if case let .advertised(advertised) = endpoint,
               advertised.serverName == intent.target.serverName, advertised.origin == intent.target.homeserverOrigin {
                while !Task.isCancelled, fence?.isInvalidated != true {
                    if let deadline = intent.retryAfter, deadline > now() { return }
                    let idToken: String
                    do { idToken = try await token(intent.target) } catch {
                        // An unavailable refresh (including being offline) cannot change this intent's route.
                        if error == .unavailable || intent.accessToken == nil { return }
                        break
                    }
                    guard Self.validSignOutToken(idToken), fence?.isInvalidated != true, !Task.isCancelled else { return }
                    guard let body = try? JSONEncoder().encode(["installation_id": installationId]) else { return }
                    let answer = await ExchangeHTTPTransport(protocolClass: protocolClass, fence: fence)
                        .post(advertised.signOutURL, bearer: idToken, body: body)
                    switch answer {
                    case .response(204, _, _):
                        try vault.changeSignOut(intent, to: nil, installationEnded: true)
                        return
                    case let .response(503, wait, _) where intent.retryAfter == nil:
                        let seconds = wait ?? 15
                        let prior = intent
                        intent.retryAfter = now().addingTimeInterval(Double(seconds))
                        guard try vault.changeSignOut(prior, to: intent) else { return }
                        guard seconds <= MatrixSessionExchangeBackoff.longestForegroundSleep else { return }
                        let sleeper = Task { try await sleep(.seconds(seconds)) }
                        let registration = fence?.registerCancellation { sleeper.cancel() }
                        defer { fence?.unregisterCancellation(registration) }
                        do {
                            try await withTaskCancellationHandler {
                                try await sleeper.value
                            } onCancel: { sleeper.cancel() }
                        } catch { return }
                        continue
                    case .response(503, _, _), .response(401, _, _), .response(404, _, _),
                         .response(405, _, _), .response(502, _, _), .response(504, _, _), .redirected:
                        break
                    default:
                        return
                    }
                    break
                }
            }
        }
        // A tokenless intent can only be discharged by the original subject and installation.
        guard let bearer = intent.accessToken, fence?.isInvalidated != true, !Task.isCancelled else { return }
        if !intent.directLogout {
            let prior = intent
            intent.directLogout = true
            guard try vault.changeSignOut(prior, to: intent) else { return }
        }
        if await MatrixRoomClient.logoutConfirmed(homeserverOrigin: intent.target.homeserverOrigin,
                                                  matrixAccessToken: bearer, loopback: loopback,
                                                  protocolClass: protocolClass, fence: fence) {
            try vault.changeSignOut(intent, to: nil)
        }
    }

    static func validSignOutToken(_ token: String) -> Bool {
        (1...8192).contains(token.utf8.count) && token.utf8.allSatisfy { $0 > 0x20 && $0 < 0x7f }
    }
}
