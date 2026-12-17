import Foundation

/// Runtime feature gate for the confidential relay client and coordinator.
///
/// Unconditionally disabled in non-DEBUG (Release) builds regardless of initializer arguments
/// or environment variables. In DEBUG/staging builds, enabled only when
/// `KODERA_E2EE_RELAY_ENABLED` is strictly `"true"`.
public struct ConfidentialRelayFeatureGate: Equatable, Sendable {
    public static let environmentVariable = "KODERA_E2EE_RELAY_ENABLED"

    public enum BuildChannel: Equatable, Sendable {
        case debug
        case staging
        case release
    }

    public static var currentBuildChannel: BuildChannel {
        #if DEBUG
        return .debug
        #else
        return .release
        #endif
    }

    public let buildChannel: BuildChannel
    public let isEnabled: Bool

    public init(
        buildChannel: BuildChannel = currentBuildChannel,
        environment: (String) -> String? = { ProcessInfo.processInfo.environment[$0] }
    ) {
        #if DEBUG
        self.buildChannel = buildChannel
        switch buildChannel {
        case .release:
            self.isEnabled = false
        case .debug, .staging:
            self.isEnabled = environment(Self.environmentVariable) == "true"
        }
        #else
        // Release builds fail closed unconditionally regardless of caller arguments or environment.
        _ = buildChannel
        _ = environment
        self.buildChannel = .release
        self.isEnabled = false
        #endif
    }

    public static var current: ConfidentialRelayFeatureGate {
        ConfidentialRelayFeatureGate()
    }

    public static var disabled: ConfidentialRelayFeatureGate {
        ConfidentialRelayFeatureGate(buildChannel: .release, environment: { _ in nil })
    }

    public func requireEnabled() throws(ConfidentialRelayError) {
        guard isEnabled else { throw .relayDisabled }
    }
}
