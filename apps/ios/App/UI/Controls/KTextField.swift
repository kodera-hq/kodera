import SwiftUI

/// Pure styling rules for `KTextField` borders across idle, focused, error, and disabled states.
enum KTextFieldStyleMetrics {
    static let activeBorderWidth: CGFloat = 2.0

    static func borderColor(
        isFocused: Bool,
        hasError: Bool,
        isDisabled: Bool,
        palette: KoderaTokens.Palette
    ) -> Color {
        if isDisabled { return palette.borderSoft }
        if hasError { return palette.bad }
        if isFocused { return palette.action }
        return palette.borderInput
    }

    static func borderWidth(
        isFocused: Bool,
        hasError: Bool,
        isDisabled: Bool,
        displayScale: CGFloat
    ) -> CGFloat {
        if !isDisabled && (isFocused || hasError) {
            return activeBorderWidth
        }
        return KoderaTokens.Mobile.Border.hairline(displayScale: displayScale)
    }
}

/// Tokenized single-line text input with accessible label, focus/error border, and optional clear button.
struct KTextField: View {
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.displayScale) private var displayScale
    @Environment(\.isEnabled) private var environmentIsEnabled
    @FocusState private var isFocused: Bool
    @State private var didAutoFocus = false

    @Binding var text: String
    let visibleLabel: Text?
    let fieldAccessibilityLabel: Text
    let prompt: Text?
    let errorMessage: Text?
    let clearLabel: Text?
    let onClear: (() -> Void)?
    let isDisabled: Bool
    let submitLabel: SubmitLabel
    let onSubmit: (() -> Void)?
    let focusOnAppear: Bool

    /// Creates a field with a visible label that also serves as the editable field's accessible name.
    init(
        text: Binding<String>,
        label: Text,
        prompt: Text? = nil,
        errorMessage: Text? = nil,
        clearLabel: Text? = nil,
        onClear: (() -> Void)? = nil,
        isDisabled: Bool = false,
        submitLabel: SubmitLabel = .done,
        onSubmit: (() -> Void)? = nil,
        focusOnAppear: Bool = false
    ) {
        self._text = text
        self.visibleLabel = label
        self.fieldAccessibilityLabel = label
        self.prompt = prompt
        self.errorMessage = errorMessage
        self.clearLabel = clearLabel
        self.onClear = onClear
        self.isDisabled = isDisabled
        self.submitLabel = submitLabel
        self.onSubmit = onSubmit
        self.focusOnAppear = focusOnAppear
    }

    /// Creates a field without a visible label; requires an explicit accessible name for VoiceOver.
    init(
        text: Binding<String>,
        accessibilityLabel: Text,
        prompt: Text? = nil,
        errorMessage: Text? = nil,
        clearLabel: Text? = nil,
        onClear: (() -> Void)? = nil,
        isDisabled: Bool = false,
        submitLabel: SubmitLabel = .done,
        onSubmit: (() -> Void)? = nil,
        focusOnAppear: Bool = false
    ) {
        self._text = text
        self.visibleLabel = nil
        self.fieldAccessibilityLabel = accessibilityLabel
        self.prompt = prompt
        self.errorMessage = errorMessage
        self.clearLabel = clearLabel
        self.onClear = onClear
        self.isDisabled = isDisabled
        self.submitLabel = submitLabel
        self.onSubmit = onSubmit
        self.focusOnAppear = focusOnAppear
    }

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        let effectiveDisabled = isDisabled || !environmentIsEnabled
        let hasError = errorMessage != nil
        let showsClearButton = !text.isEmpty && !effectiveDisabled && onClear != nil && clearLabel != nil
        let shape = RoundedRectangle(cornerRadius: KoderaTokens.Radius.md, style: .continuous)
        let borderColor = KTextFieldStyleMetrics.borderColor(
            isFocused: isFocused,
            hasError: hasError,
            isDisabled: effectiveDisabled,
            palette: palette
        )
        let borderWidth = KTextFieldStyleMetrics.borderWidth(
            isFocused: isFocused,
            hasError: hasError,
            isDisabled: effectiveDisabled,
            displayScale: displayScale
        )

        VStack(alignment: .leading, spacing: KoderaTokens.Space.s1) {
            if let visibleLabel {
                visibleLabel
                    .koderaTextStyle(.footnote)
                    .foregroundStyle(effectiveDisabled ? palette.onDisabled : palette.ink2)
                    .accessibilityHidden(true)
            }

            HStack(spacing: KoderaTokens.Space.s2) {
                TextField(
                    "",
                    text: $text,
                    prompt: prompt?.foregroundColor(palette.placeholder)
                )
                .koderaTextStyle(.body)
                .foregroundStyle(effectiveDisabled ? palette.onDisabled : palette.ink)
                .tint(palette.action)
                .focused($isFocused)
                .onAppear {
                    guard focusOnAppear, !effectiveDisabled, !didAutoFocus else { return }
                    didAutoFocus = true
                    isFocused = true
                }
                .disabled(effectiveDisabled)
                .submitLabel(submitLabel)
                .onSubmit { onSubmit?() }
                .accessibilityLabel(fieldAccessibilityLabel)
                .accessibilityHint(errorMessage ?? Text(verbatim: ""))
                .padding(.leading, KoderaTokens.Space.s3)
                .padding(.trailing, showsClearButton ? 0 : KoderaTokens.Space.s3)

                if showsClearButton, let clearLabel, let onClear {
                    KIconButton(
                        .close,
                        accessibilityLabel: clearLabel,
                        isEnabled: !effectiveDisabled,
                        action: onClear
                    )
                }
            }
            .frame(minHeight: KoderaTokens.Mobile.Row.member)
            .background(effectiveDisabled ? palette.disabled : palette.sunken, in: shape)
            .overlay {
                shape.strokeBorder(borderColor, lineWidth: borderWidth)
            }

            if let errorMessage {
                errorMessage
                    .koderaTextStyle(.footnote)
                    .foregroundStyle(palette.badInk)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }
}
