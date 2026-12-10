import Foundation
import SnapshotTesting
import SwiftUI
import UIKit
import XCTest

/// The one entry point for snapshot assertions in `KoderaAppTests`.
///
/// - Precision is fixed (0.99 per pixel, 0.98 perceptual). Never loosen it to
///   make an unpinned device pass: CI pins the simulator instead.
/// - Recording happens only when the test runner's environment has
///   `SNAPSHOT_RECORD=1` (pass `TEST_RUNNER_SNAPSHOT_RECORD=1` to `xcodebuild`).
///   Otherwise the mode is `.never`: a missing reference is a failure and
///   nothing is written, in CI or locally.
/// - Every recorded PNG goes through `SnapshotPNG.strippingForbiddenChunks`, so
///   a reference never carries text, EXIF, provenance or signature chunks.
@MainActor
enum KoderaSnapshot {
    static let precision: Float = 0.99
    static let perceptualPrecision: Float = 0.98
    /// iPhone 17 Pro renders at 3x; pinning it keeps references device-free.
    static let displayScale: CGFloat = 3

    static var recordMode: SnapshotTestingConfiguration.Record {
        ProcessInfo.processInfo.environment["SNAPSHOT_RECORD"] == "1" ? .all : .never
    }

    static func assert<V: View>(
        _ view: V,
        canvas: CGSize,
        style: UIUserInterfaceStyle,
        contentSize: UIContentSizeCategory,
        named name: String,
        fileID: StaticString = #fileID,
        file filePath: StaticString = #filePath,
        testName: String = #function,
        line: UInt = #line,
        column: UInt = #column
    ) {
        let traits = UITraitCollection(traitsFrom: [
            UITraitCollection(userInterfaceStyle: style),
            UITraitCollection(preferredContentSizeCategory: contentSize),
            UITraitCollection(displayScale: displayScale),
        ])
        let strategy = Snapshotting<V, UIImage>.image(
            precision: precision,
            perceptualPrecision: perceptualPrecision,
            layout: .fixed(width: canvas.width, height: canvas.height),
            traits: traits
        )
        assertSnapshot(
            of: view,
            as: strippingMetadata(strategy),
            named: name,
            record: recordMode,
            fileID: fileID,
            file: filePath,
            testName: testName,
            line: line,
            column: column
        )
    }

    /// The same strategy, whose written PNG has every forbidden chunk removed.
    static func strippingMetadata<Value>(_ base: Snapshotting<Value, UIImage>) -> Snapshotting<Value, UIImage> {
        var diffing = base.diffing
        let encode = base.diffing.toData
        diffing.toData = { SnapshotPNG.strippingForbiddenChunks(encode($0)) }
        return Snapshotting(pathExtension: base.pathExtension, diffing: diffing, asyncSnapshot: base.snapshot)
    }
}

/// PNG chunk surgery for recorded references. The forbidden list is the one
/// `.github/scripts/check-vendor-attribution.py` refuses (`FORBIDDEN_CHUNKS`)
/// and `scripts/ci/check-app-resources.py` refuses in `__Snapshots__/`.
enum SnapshotPNG {
    static let forbiddenChunkTypes: Set<String> = ["tEXt", "iTXt", "zTXt", "eXIf", "caBX", "dSIG"]
    private static let signature = Data([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A])

    /// Chunk types in file order; empty when the data is not a well-formed PNG.
    static func chunkTypes(in data: Data) -> [String] {
        chunks(in: data)?.map(\.type) ?? []
    }

    /// The PNG without its forbidden chunks. Data that is not a well-formed PNG
    /// is returned unchanged, so the comparison still reports it.
    static func strippingForbiddenChunks(_ data: Data) -> Data {
        guard let chunks = chunks(in: data) else { return data }
        var output = signature
        for chunk in chunks where !forbiddenChunkTypes.contains(chunk.type) {
            output.append(chunk.bytes)
        }
        return output
    }

    /// One encoded chunk: length, type, payload and CRC.
    static func chunk(type: String, payload: Data) -> Data {
        let typeBytes = Data(type.utf8)
        var output = Data()
        withUnsafeBytes(of: UInt32(payload.count).bigEndian) { output.append(contentsOf: $0) }
        output.append(typeBytes)
        output.append(payload)
        withUnsafeBytes(of: crc32(typeBytes + payload).bigEndian) { output.append(contentsOf: $0) }
        return output
    }

    /// CRC-32 (ISO 3309), as PNG computes it over a chunk's type and payload.
    private static func crc32(_ data: Data) -> UInt32 {
        var crc: UInt32 = 0xFFFF_FFFF
        for byte in data {
            crc ^= UInt32(byte)
            for _ in 0..<8 {
                crc = crc & 1 == 1 ? (crc >> 1) ^ 0xEDB8_8320 : crc >> 1
            }
        }
        return ~crc
    }

    private static func chunks(in data: Data) -> [(type: String, bytes: Data)]? {
        let bytes = [UInt8](data)
        guard bytes.count >= 8, Data(bytes[0..<8]) == signature else { return nil }
        var result: [(type: String, bytes: Data)] = []
        var position = 8
        while position + 12 <= bytes.count {
            let length = bytes[position..<position + 4].reduce(0) { $0 << 8 | Int($1) }
            let end = position + 12 + length
            guard end <= bytes.count,
                  let type = String(bytes: bytes[position + 4..<position + 8], encoding: .ascii)
            else { return nil }
            result.append((type, Data(bytes[position..<end])))
            position = end
            if type == "IEND" { return position == bytes.count ? result : nil }
        }
        return nil
    }
}
