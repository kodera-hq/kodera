#if DEBUG
import KoderaClient
import KoderaDomain
import SwiftUI

/// Room device management and trust overview sheet (G-08 + G-09), strictly behind
/// `#if DEBUG` and `ConfidentialRelayFeatureGate.isEnabled`.
@MainActor
struct ConfidentialDevicesSheet: View {
    @ObservedObject var model: ConfidentialConversationModel

    @Environment(\.dismiss) private var dismiss
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme

    @State private var addDeviceInput: String = ""
    @State private var addDeviceValidationErrorKey: String?
    @State private var selectedDeviceForVerification: ConfidentialRoomDeviceTrust?
    @State private var pendingDestructiveAction: DestructiveAction?

    private enum DestructiveAction: Equatable, Identifiable {
        case removePeer(deviceId: String)
        case retirePeer(deviceId: String)
        case retireSelf(deviceId: String)
        case revokeSelf(deviceId: String)

        var id: String {
            switch self {
            case let .removePeer(deviceId): "remove:\(deviceId)"
            case let .retirePeer(deviceId): "retire:\(deviceId)"
            case let .retireSelf(deviceId): "retire-self:\(deviceId)"
            case let .revokeSelf(deviceId): "revoke-self:\(deviceId)"
            }
        }
    }

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    private var isRekeyRequired: Bool {
        if case let .ready(_, rekeyRequired) = model.surfaceState {
            return rekeyRequired
        }
        return model.trustSnapshot?.rekeyRequired ?? false
    }

    var body: some View {
        KSheetContainer(
            title: NSLocalizedString("confidential.devices_title", comment: ""),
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

                        if isRekeyRequired {
                            if model.canManageDevices {
                                KBanner(
                                    Text("confidential.rekey_banner"),
                                    tone: .warn,
                                    actionLabel: Text("confidential.rekey_action"),
                                    isActionEnabled: !model.isDeviceActionBusy
                                ) {
                                    model.launchDeviceActionTask {
                                        _ = await model.rekeyRoom()
                                    }
                                }
                            } else {
                                KBanner(Text("confidential.rekey_waiting_banner"), tone: .warn)
                            }
                        }

                        if model.hasTrustWarning {
                            KBanner(Text("confidential.trust_warning_banner"), tone: .error)
                        }

                        HStack(spacing: KoderaTokens.Space.s2) {
                            KButton(
                                Text("confidential.devices_refresh_action"),
                                variant: .secondary,
                                size: .sm,
                                leadingIcon: .refresh,
                                isEnabled: !model.isDeviceActionBusy
                            ) {
                                model.launchDeviceActionTask {
                                    _ = await model.refreshDevices()
                                }
                            }

                            if model.canManageDevices && !isRekeyRequired {
                                KButton(
                                    Text("confidential.rekey_action"),
                                    variant: .secondary,
                                    size: .sm,
                                    isEnabled: !model.isDeviceActionBusy
                                ) {
                                    model.launchDeviceActionTask {
                                        _ = await model.rekeyRoom()
                                    }
                                }
                            }
                        }

                        devicesListSection

                        if model.canManageDevices {
                            addDeviceSection
                        }

                        selfDeviceDangerSection
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
        }
        .task {
            guard model.featureGate.isEnabled else { return }
            _ = await model.refreshDevices()
        }
        .sheet(item: $selectedDeviceForVerification) { device in
            let currentDevice = model.trustSnapshot?.devices.first(where: { $0.deviceId == device.deviceId }) ?? device
            SecurityCodeVerificationSheet(
                model: model,
                device: currentDevice,
                ownSecurityCode: model.trustSnapshot?.ownSecurityCode
            )
            .kSheetChrome()
        }
        .confirmationDialog(
            confirmationTitle,
            isPresented: Binding(
                get: { pendingDestructiveAction != nil },
                set: { if !$0 { pendingDestructiveAction = nil } }
            ),
            titleVisibility: .visible
        ) {
            if let action = pendingDestructiveAction {
                Button(confirmationButtonLabel(for: action), role: .destructive) {
                    pendingDestructiveAction = nil
                    executeDestructiveAction(action)
                }
            }
            Button(NSLocalizedString("confidential.confirm_cancel", comment: ""), role: .cancel) {
                pendingDestructiveAction = nil
            }
        } message: {
            Text(LocalizedStringKey(confirmationMessageKey))
        }
    }

    @ViewBuilder
    private var devicesListSection: some View {
        let devices = model.trustSnapshot?.devices ?? []
        if devices.isEmpty {
            Text("confidential.devices_empty")
                .koderaTextStyle(.footnote)
                .foregroundStyle(palette.ink3)
        } else {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
                ForEach(devices) { device in
                    deviceRow(device)
                }
            }
        }
    }

    private func deviceRow(_ device: ConfidentialRoomDeviceTrust) -> some View {
        KCard {
            HStack(alignment: .center, spacing: KoderaTokens.Space.s2) {
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
                    Text(LocalizedStringKey(device.isOwnDevice ? "confidential.device_this_device" : "confidential.device_other_device"))
                        .koderaTextStyle(.headline)
                        .foregroundStyle(palette.ink)
                    Text(verbatim: device.deviceId)
                        .koderaTextStyle(.monoCaption)
                        .foregroundStyle(palette.ink3)
                        .lineLimit(1)
                        .truncationMode(.middle)
                }
                .frame(maxWidth: .infinity, alignment: .leading)

                trustBadge(for: device.status)
            }

            HStack(spacing: KoderaTokens.Space.s2) {
                KButton(
                    Text("confidential.devices_verify_action"),
                    variant: .secondary,
                    size: .sm,
                    isEnabled: !model.isDeviceActionBusy
                ) {
                    selectedDeviceForVerification = device
                }

                if device.isOwnDevice && (device.status == .missing || device.status == .invalid) {
                    KButton(
                        Text("confidential.devices_publish_bundle_action"),
                        variant: .primary,
                        size: .sm,
                        isEnabled: !model.isDeviceActionBusy
                    ) {
                        model.launchDeviceActionTask {
                            _ = await model.publishOwnVerificationBundle()
                        }
                    }
                }

                if !device.isOwnDevice && model.canManageDevices {
                    KButton(
                        Text("confidential.devices_retire_action"),
                        variant: .secondary,
                        size: .sm,
                        isEnabled: !model.isDeviceActionBusy
                    ) {
                        pendingDestructiveAction = .retirePeer(deviceId: device.deviceId)
                    }

                    KButton(
                        Text("confidential.devices_remove_action"),
                        variant: .destructive,
                        size: .sm,
                        isEnabled: !model.isDeviceActionBusy
                    ) {
                        pendingDestructiveAction = .removePeer(deviceId: device.deviceId)
                    }
                }
            }
        }
    }

    private var addDeviceSection: some View {
        KCard {
            Text("confidential.devices_add_section")
                .koderaTextStyle(.headline)
                .foregroundStyle(palette.ink)

            KTextField(
                text: $addDeviceInput,
                label: Text("confidential.devices_add_placeholder"),
                prompt: Text("confidential.devices_add_placeholder"),
                errorMessage: addDeviceValidationErrorKey.map { Text(LocalizedStringKey($0)) },
                isDisabled: model.isDeviceActionBusy,
                submitLabel: .done,
                onSubmit: { submitAddDevice() }
            )
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()

            KButton(
                Text("confidential.devices_add_action"),
                variant: .primary,
                size: .md,
                isEnabled: !model.isDeviceActionBusy && !addDeviceInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                fullWidth: true
            ) {
                submitAddDevice()
            }
        }
    }

    @ViewBuilder
    private var selfDeviceDangerSection: some View {
        if let ownId = model.ownDeviceId ?? model.trustSnapshot?.ownDeviceId,
           TrustPolicy.canonicalNonNilUUID(ownId) {
            KCard {
                VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
                    KButton(
                        Text("confidential.devices_retire_self_action"),
                        variant: .secondary,
                        size: .md,
                        isEnabled: !model.isDeviceActionBusy,
                        fullWidth: true
                    ) {
                        pendingDestructiveAction = .retireSelf(deviceId: ownId)
                    }

                    KButton(
                        Text("confidential.devices_revoke_self_action"),
                        variant: .destructive,
                        size: .md,
                        isEnabled: !model.isDeviceActionBusy,
                        fullWidth: true
                    ) {
                        pendingDestructiveAction = .revokeSelf(deviceId: ownId)
                    }
                }
            }
        }
    }

    private func submitAddDevice() {
        let normalized = addDeviceInput.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard TrustPolicy.canonicalNonNilUUID(normalized) else {
            addDeviceValidationErrorKey = "confidential.devices_add_invalid_id"
            return
        }
        addDeviceValidationErrorKey = nil
        model.launchDeviceActionTask {
            let outcome = await model.addDevice(targetDeviceId: normalized)
            if case .succeeded = outcome {
                addDeviceInput = ""
            }
        }
    }

    private func executeDestructiveAction(_ action: DestructiveAction) {
        model.launchDeviceActionTask {
            switch action {
            case let .removePeer(deviceId):
                _ = await model.removeDevice(targetDeviceId: deviceId)
            case let .retirePeer(deviceId):
                _ = await model.retireParticipant(targetDeviceId: deviceId)
            case let .retireSelf(deviceId):
                _ = await model.retireParticipant(targetDeviceId: deviceId)
            case let .revokeSelf(deviceId):
                let result = await model.revokeDevice(targetDeviceId: deviceId)
                switch result {
                case .selfRevoked, .selfRevokedWithWipeFailure:
                    dismiss()
                default:
                    break
                }
            }
        }
    }

    private func trustBadge(for status: ConfidentialDeviceTrustStatus) -> some View {
        let style = Self.badgeStyle(for: status, palette: palette)
        return Text(LocalizedStringKey(Self.badgeKey(for: status)))
            .koderaTextStyle(.caption)
            .foregroundStyle(style.foreground)
            .padding(.horizontal, KoderaTokens.Space.s2)
            .padding(.vertical, KoderaTokens.Space.s1)
            .background(style.background, in: Capsule())
    }

    static func badgeKey(for status: ConfidentialDeviceTrustStatus) -> String {
        switch status {
        case .verified: "confidential.trust_badge_verified"
        case .unverifiedSigned: "confidential.trust_badge_unverified"
        case .keyChanged: "confidential.trust_badge_key_changed"
        case .invalid: "confidential.trust_badge_invalid"
        case .missing: "confidential.trust_badge_missing"
        }
    }

    private static func badgeStyle(
        for status: ConfidentialDeviceTrustStatus,
        palette: KoderaTokens.Palette
    ) -> (background: Color, foreground: Color) {
        switch status {
        case .verified:
            (palette.okSoft, palette.okInk)
        case .unverifiedSigned, .missing:
            (palette.warnSoft, palette.warnInk)
        case .keyChanged, .invalid:
            (palette.badSoft, palette.badInk)
        }
    }

    private var confirmationTitle: String {
        switch pendingDestructiveAction {
        case .removePeer:
            NSLocalizedString("confidential.confirm_remove_title", comment: "")
        case .retirePeer:
            NSLocalizedString("confidential.confirm_retire_title", comment: "")
        case .retireSelf:
            NSLocalizedString("confidential.confirm_retire_self_title", comment: "")
        case .revokeSelf:
            NSLocalizedString("confidential.confirm_revoke_self_title", comment: "")
        case nil:
            ""
        }
    }

    private var confirmationMessageKey: String {
        switch pendingDestructiveAction {
        case .removePeer: "confidential.confirm_remove_message"
        case .retirePeer: "confidential.confirm_retire_message"
        case .retireSelf: "confidential.confirm_retire_self_message"
        case .revokeSelf: "confidential.confirm_revoke_self_message"
        case nil: "confidential.confirm_cancel"
        }
    }

    private func confirmationButtonLabel(for action: DestructiveAction) -> String {
        switch action {
        case .removePeer:
            NSLocalizedString("confidential.devices_remove_action", comment: "")
        case .retirePeer:
            NSLocalizedString("confidential.devices_retire_action", comment: "")
        case .retireSelf:
            NSLocalizedString("confidential.devices_retire_self_action", comment: "")
        case .revokeSelf:
            NSLocalizedString("confidential.devices_revoke_self_action", comment: "")
        }
    }
}
#endif
