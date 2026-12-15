import SwiftUI

struct VoiceSoonSheet: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme

    let channelName: String

    var body: some View {
        let palette = kodera.resolvedPalette(for: colorScheme)
        KSheetContainer(title: NSLocalizedString("channel.voice_soon_title", comment: ""), onDismiss: { dismiss() }) {
            VStack(spacing: KoderaTokens.Space.s4) {
                KIcon(.voice, size: .xl)
                    .foregroundStyle(palette.accentInk)
                    .padding(KoderaTokens.Space.s4)
                    .background(palette.accentSoft, in: Circle())

                Text(verbatim: String.localizedStringWithFormat(
                    NSLocalizedString("channel.voice_soon_message", comment: ""),
                    channelName
                ))
                .koderaTextStyle(.body)
                .foregroundStyle(palette.ink2)
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)

                KButton(Text("kit.sheet.close"), variant: .primary, fullWidth: true) { dismiss() }
            }
            .frame(maxWidth: .infinity)
        }
        .kSheetChrome(detents: [.medium, .large])
    }
}
