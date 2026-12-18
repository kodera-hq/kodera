import ImageIO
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
/// - Decides preview/export MIME strictly from server-confirmed `resolution.contentType`.
/// - Inspects pixel dimensions via `ImageIO` before decoding and bounds raster previews to
///   `2048` px max dimension (`CGImageSourceCreateThumbnailAtIndex`) to defeat decompression bombs.
/// - Cancels any in-flight download or decode task immediately on sheet dismiss.
@MainActor
struct AttachmentPreviewSheet: View {
    nonisolated static let maxPreviewPixelDimension: Int = 2_048
    nonisolated static let maxSourcePixelDimension: Int = 16_384
    nonisolated static let maxSourcePixelArea: Int64 = 64_000_000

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

    private nonisolated static let safeRasterMimes: Set<AttachmentMimeType> = [.png, .jpeg, .gif, .webp]

    nonisolated static func shouldPreviewAsRaster(serverContentType: AttachmentMimeType) -> Bool {
        safeRasterMimes.contains(serverContentType)
    }

    private var displayedContentType: AttachmentMimeType {
        if case let .ready(resolution, _, _) = phase {
            return resolution.contentType
        }
        return attachment.contentType
    }

    private var displayedSizeBytes: Int {
        if case let .ready(resolution, _, _) = phase {
            return resolution.sizeBytes
        }
        return attachment.sizeBytes
    }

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
                    Text(verbatim: Self.formattedSize(displayedSizeBytes))
                        .koderaTextStyle(.caption)
                        .foregroundStyle(palette.ink2)
                        .padding(.horizontal, KoderaTokens.Space.s2)
                        .padding(.vertical, KoderaTokens.Space.s1)
                        .background(palette.muted, in: Capsule())
                    Text(verbatim: Self.friendlyFileType(for: displayedContentType))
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
        downloadTask = Task { @MainActor in
            do {
                let resolution = try await resolve()
                try Task.checkCancellation()
                let verifiedBytes = try await download(resolution)
                try Task.checkCancellation()
                let decodedImage: UIImage?
                // Trust server-confirmed `resolution.contentType`, never the untrusted message-claimed MIME type.
                if Self.shouldPreviewAsRaster(serverContentType: resolution.contentType) {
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

    /// Inspects image pixel bounds via `ImageIO` and decodes a bounded `<= 2048 px` thumbnail off the main actor.
    /// Rejects excessive pixel dimensions / decompression bombs, returning `nil` so the sheet falls back to export-only.
    nonisolated static func decodeBoundedImageOffMainActor(
        _ data: Data,
        maxSourceDimension: Int = maxSourcePixelDimension,
        maxSourceArea: Int64 = maxSourcePixelArea,
        maxPreviewDimension: Int = maxPreviewPixelDimension
    ) async -> UIImage? {
        let decodeTask = Task.detached(priority: .userInitiated) { () -> UIImage? in
            guard !Task.isCancelled,
                  !data.isEmpty,
                  data.count <= AttachmentMetadataRef.maxSizeBytes else {
                return nil
            }
            let sourceOptions: [CFString: Any] = [
                kCGImageSourceShouldCache: false,
            ]
            guard let source = CGImageSourceCreateWithData(data as CFData, sourceOptions as CFDictionary),
                  CGImageSourceGetCount(source) > 0,
                  let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
                  let width = (properties[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue,
                  let height = (properties[kCGImagePropertyPixelHeight] as? NSNumber)?.intValue,
                  width > 0, height > 0,
                  width <= maxSourceDimension,
                  height <= maxSourceDimension,
                  Int64(width) * Int64(height) <= maxSourceArea else {
                return nil
            }
            guard !Task.isCancelled else { return nil }
            let targetDimension = max(1, min(maxPreviewDimension, max(width, height)))
            let thumbnailOptions: [CFString: Any] = [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceThumbnailMaxPixelSize: targetDimension,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceShouldCacheImmediately: true,
            ]
            guard let cgImage = CGImageSourceCreateThumbnailAtIndex(source, 0, thumbnailOptions as CFDictionary),
                  !Task.isCancelled else {
                return nil
            }
            return UIImage(cgImage: cgImage)
        }
        return await withTaskCancellationHandler {
            await decodeTask.value
        } onCancel: {
            decodeTask.cancel()
        }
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
