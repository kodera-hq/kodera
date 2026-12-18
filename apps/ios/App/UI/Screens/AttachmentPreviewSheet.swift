import SwiftUI
import UIKit
import UniformTypeIdentifiers
import KoderaClient
import KoderaDomain

/// Read-only `FileDocument` exporting SHA-256-verified ordinary attachment bytes cleanly via `.fileExporter`.
struct VerifiedAttachmentDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.data] }
    let data: Data
    let contentType: UTType

    init(data: Data, mimeType: AttachmentMimeType) {
        self.data = data
        self.contentType = UTType(mimeType: mimeType.rawValue) ?? .data
    }

    init(configuration: ReadConfiguration) throws {
        self.data = configuration.file.regularFileContents ?? Data()
        self.contentType = .data
    }

    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: data)
    }
}

/// Native ordinary-attachment preview & export sheet (`B5`).
///
/// - Resolves short-lived download URL from Core and downloads bounded bytes (`<= 25 MiB`)
///   with exact byte-length + SHA-256 verification before rendering or exporting.
/// - Cancels any in-flight download task immediately on sheet dismiss.
/// - Decodes raster images off the main actor (`Task.detached`).
@MainActor
struct AttachmentPreviewSheet: View {
    let attachment: AttachmentMetadataRef
    let resolve: () async throws -> AttachmentDownloadResolution
    let download: (AttachmentDownloadResolution) async throws -> Data
    let onDismiss: () -> Void

    @Environment(\.kodera) private var kodera
    @Environment(\.colorScheme) private var colorScheme
    @State private var phase: Phase = .loading
    @State private var downloadTask: Task<Void, Never>?
    @State private var isExporting = false
    @State private var exportDocument: VerifiedAttachmentDocument?

    private enum Phase {
        case loading
        case ready(resolution: AttachmentDownloadResolution, data: Data, previewImage: UIImage?)
        case failed
    }

    private var palette: KoderaTokens.Palette {
        kodera.resolvedPalette(for: colorScheme)
    }

    private static let safeRasterMimes: Set<AttachmentMimeType> = [.png, .jpeg, .gif, .webp]

    var body: some View {
        KSheetContainer(
            title: attachment.filename,
            onDismiss: {
                cancelAndDismiss()
            }
        ) {
            metadataCard
            contentArea
        }
        .onAppear { startLoad() }
        .onDisappear {
            downloadTask?.cancel()
            downloadTask = nil
        }
        .fileExporter(
            isPresented: $isExporting,
            document: exportDocument,
            contentType: exportDocument?.contentType ?? .data,
            defaultFilename: attachment.filename
        ) { _ in }
    }

    private var metadataCard: some View {
        KCard {
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s2) {
                Text(verbatim: attachment.filename)
                    .koderaTextStyle(.headline)
                    .foregroundStyle(palette.ink)
                    .fixedSize(horizontal: false, vertical: true)
                HStack(spacing: KoderaTokens.Space.s2) {
                    Text(verbatim: Self.formattedSize(attachment.sizeBytes))
                        .koderaTextStyle(.caption)
                        .foregroundStyle(palette.ink2)
                        .padding(.horizontal, KoderaTokens.Space.s2)
                        .padding(.vertical, KoderaTokens.Space.s1)
                        .background(palette.muted, in: Capsule())
                    Text(verbatim: Self.friendlyFileType(for: attachment.contentType))
                        .koderaTextStyle(.caption)
                        .foregroundStyle(palette.ink2)
                        .padding(.horizontal, KoderaTokens.Space.s2)
                        .padding(.vertical, KoderaTokens.Space.s1)
                        .background(palette.muted, in: Capsule())
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    @ViewBuilder
    private var contentArea: some View {
        switch phase {
        case .loading:
            VStack(spacing: KoderaTokens.Space.s3) {
                ProgressView()
                    .tint(palette.action)
                Text("attachment.preview_loading")
                    .koderaTextStyle(.footnote)
                    .foregroundStyle(palette.ink2)
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, KoderaTokens.Space.s6)

        case let .ready(resolution, data, previewImage):
            VStack(alignment: .leading, spacing: KoderaTokens.Space.s4) {
                if let previewImage {
                    Image(uiImage: previewImage)
                        .resizable()
                        .aspectRatio(contentMode: .fit)
                        .frame(maxWidth: .infinity, maxHeight: 360)
                        .clipShape(RoundedRectangle(cornerRadius: KoderaTokens.Radius.md))
                        .accessibilityLabel(Text(verbatim: resolution.filename))
                } else {
                    KEmptyState(
                        icon: .info,
                        title: Text("attachment.preview_ready_title"),
                        message: Text("attachment.preview_ready_body")
                    )
                }

                KButton(
                    Text("attachment.export_action"),
                    variant: .primary,
                    leadingIcon: .share,
                    fullWidth: true
                ) {
                    exportDocument = VerifiedAttachmentDocument(data: data, mimeType: resolution.contentType)
                    isExporting = true
                }
            }

        case .failed:
            KEmptyState(
                icon: .warning,
                title: Text("attachment.preview_failed_title"),
                message: Text("attachment.preview_failed_body"),
                actionLabel: Text("session.retry"),
                onAction: { startLoad() }
            )
        }
    }

    private func startLoad() {
        downloadTask?.cancel()
        phase = .loading
        let mime = attachment.contentType
        downloadTask = Task { @MainActor in
            do {
                let resolution = try await resolve()
                try Task.checkCancellation()
                let verifiedBytes = try await download(resolution)
                try Task.checkCancellation()
                let decodedImage: UIImage?
                if Self.safeRasterMimes.contains(mime) {
                    decodedImage = await Self.decodeBoundedImageOffMainActor(verifiedBytes)
                } else {
                    decodedImage = nil
                }
                try Task.checkCancellation()
                phase = .ready(resolution: resolution, data: verifiedBytes, previewImage: decodedImage)
            } catch is CancellationError {
                return
            } catch {
                phase = .failed
            }
        }
    }

    private func cancelAndDismiss() {
        downloadTask?.cancel()
        downloadTask = nil
        onDismiss()
    }

    /// Decodes bounded raster image bytes off the main actor so large images never hitch scrolling/presentation.
    private nonisolated static func decodeBoundedImageOffMainActor(_ data: Data) async -> UIImage? {
        await Task.detached(priority: .userInitiated) {
            guard data.count <= AttachmentMetadataRef.maxSizeBytes,
                  let image = UIImage(data: data) else {
                return nil
            }
            return image.preparingForDisplay() ?? image
        }.value
    }

    static func formattedSize(_ sizeBytes: Int) -> String {
        let formatter = ByteCountFormatter()
        formatter.allowedUnits = [.useKB, .useMB]
        formatter.countStyle = .file
        return formatter.string(fromByteCount: Int64(max(0, sizeBytes)))
    }

    private static func friendlyFileType(for mime: AttachmentMimeType) -> String {
        switch mime {
        case .png: "PNG"
        case .jpeg: "JPEG"
        case .webp: "WebP"
        case .gif: "GIF"
        case .pdf: "PDF"
        case .plainText: "TXT"
        case .oggAudio, .webmAudio, .mp4Audio: "Audio"
        case .octetStream: "File"
        }
    }
}
