#if DEBUG
import KoderaClient
import SwiftUI

/// Displays this device's locally derived 8×4 security code alongside a selected device's
/// verified 8×4 security code for out-of-band comparison and TOCTOU-guarded trust pinning.
///
/// Security invariants:
/// - Own 8×4 code comes EXCLUSIVELY from `ownSecurityCode` (derived locally from
///   `ownCrossSigningMasterKeyBase64`, NEVER from server discovery).
/// - Security codes are NEVER logged.
/// - "Mark verified" passes the displayed `expectedMasterKeyBase64` so a mid-flight key rotation
///   is rejected rather than silently pinned.
@MainActor
struct SecurityCodeVerificationSheet: View {
    @ObservedObject var model: ConfidentialConversationModel
    let device: ConfidentialRoomDeviceTrust
    let ownSecurityCode: [String]?

    @Environment(\.dismiss) private var dismiss
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    private var canMarkVerified: Bool {
        guard model.featureGate.isEnabled,
              !device.isOwnDevice,
              device.masterKeyBase64 != nil else {
            return false
        }
        return device.status == .unverifiedSigned || device.status == .keyChanged
    }

    private var canRemoveVerification: Bool {
        guard model.featureGate.isEnabled, !device.isOwnDevice else { return false }
        return device.status == .verified || device.status == .keyChanged
    }

    var body: some View {
        KSheetContainer(
            title: NSLocalizedString("confidential.security_code_title", comment: ""),
            onDismiss: { dismiss() }
        ) {
            if !model.featureGate.isEnabled {
                KEmptyState(
                    icon: .lock,
                    title: Text("confidential.release_disabled_title"),
                    message: Text("confidential.feature_disabled_message")
                )
            } else {
                ScrollView {
                    VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
                        if let failure = model.deviceActionFailure {
                            KBanner(
                                Text(LocalizedStringKey(ConfidentialConversationModel.failureMessageKey(for: failure))),
                                tone: .error
                            )
                        }

                        if device.status == .keyChanged {
                            KBanner(Text("confidential.security_code_key_changed_warning"), tone: .error)
                        } else if device.status == .invalid {
                            KBanner(Text("confidential.security_code_invalid_warning"), tone: .error)
                        }

                        ownCodeCard

                        if !device.isOwnDevice {
                            selectedDeviceCodeCard
                        }

                        Text("confidential.security_code_compare_hint")
                            .koderaTextStyle(.footnote)
                            .foregroundStyle(palette.ink2)
                            .fixedSize(horizontal: false, vertical: true)

                        actionButtons
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
        }
    }

    private var ownCodeCard: some View {
        KCard {
            Text("confidential.security_code_own_heading")
                .koderaTextStyle(.headline)
                .foregroundStyle(palette.ink)
                .accessibilityAddTraits(.isHeader)

            if let ownSecurityCode, ownSecurityCode.count == 8 {
                securityCodeGrid(groups: ownSecurityCode)
            } else {
                Text("confidential.security_code_own_unavailable")
                    .koderaTextStyle(.footnote)
                    .foregroundStyle(palette.ink2)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    private var selectedDeviceCodeCard: some View {
        KCard {
            Text("confidential.security_code_other_heading")
                .koderaTextStyle(.headline)
                .foregroundStyle(palette.ink)
                .accessibilityAddTraits(.isHeader)

            Text(verbatim: device.deviceId)
                .koderaTextStyle(.monoCaption)
                .foregroundStyle(palette.ink3)
                .lineLimit(1)
                .truncationMode(.middle)

            if let peerCode = device.securityCode, peerCode.count == 8,
               device.status != .invalid && device.status != .missing {
                securityCodeGrid(groups: peerCode)
            } else if device.status == .invalid {
                Text("confidential.security_code_invalid_warning")
                    .koderaTextStyle(.footnote)
                    .foregroundStyle(palette.badInk)
                    .fixedSize(horizontal: false, vertical: true)
            } else {
                Text("confidential.security_code_missing_notice")
                    .koderaTextStyle(.footnote)
                    .foregroundStyle(palette.ink2)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    /// Renders 8 four-digit groups in two tabular monospaced rows with clear VoiceOver grouping.
    private func securityCodeGrid(groups: [String]) -> some View {
        let firstRow = Array(groups.prefix(4)).joined(separator: "  ")
        let secondRow = Array(groups.dropFirst(4).prefix(4)).joined(separator: "  ")
        let spoken = Self.accessibilitySpokenCode(groups)

        return VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
            Text(verbatim: firstRow)
                .koderaTextStyle(.monoCaption)
                .monospacedDigit()
                .foregroundStyle(palette.ink)
            Text(verbatim: secondRow)
                .koderaTextStyle(.monoCaption)
                .monospacedDigit()
                .foregroundStyle(palette.ink)
        }
        .padding(KoderaTokens.Space.s3)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(palette.muted, in: RoundedRectangle(cornerRadius: KoderaTokens.Radius.md, style: .continuous))
        .privacySensitive()
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: spoken))
    }

    @ViewBuilder
    private var actionButtons: some View {
        if canMarkVerified, let expectedMasterKey = device.masterKeyBase64 {
            KButton(
                Text("confidential.security_code_mark_verified"),
                variant: .primary,
                size: .md,
                isEnabled: !model.isDeviceActionBusy,
                fullWidth: true
            ) {
                model.launchDeviceActionTask {
                    let result = await model.pinDevice(
                        targetDeviceId: device.deviceId,
                        expectedMasterKeyBase64: expectedMasterKey
                    )
                    if case .succeeded = result {
                        dismiss()
                    }
                }
            }
        }

        if canRemoveVerification {
            KButton(
                Text("confidential.security_code_remove_verified"),
                variant: .destructive,
                size: .md,
                isEnabled: !model.isDeviceActionBusy,
                fullWidth: true
            ) {
                model.launchDeviceActionTask {
                    let result = await model.unpinDevice(targetDeviceId: device.deviceId)
                    if case .succeeded = result {
                        dismiss()
                    }
                }
            }
        }
    }

    /// Formats 8×4 digit groups for unambiguous VoiceOver pronunciation (comma-separated groups).
    static func accessibilitySpokenCode(_ groups: [String]) -> String {
        groups.joined(separator: ", ")
    }
}
#endif
