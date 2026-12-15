import SwiftUI
import UIKit
import XCTest

struct Phase1RenderedView {
    let width: Int
    let height: Int
    private let pixels: [UInt8]

    @MainActor
    init(_ view: some View, scale: CGFloat = 1) throws {
        let renderer = ImageRenderer(content: view)
        renderer.scale = scale
        let image = try XCTUnwrap(renderer.cgImage)
        let width = image.width
        let height = image.height
        let colorSpace = try XCTUnwrap(CGColorSpace(name: CGColorSpace.sRGB))
        var pixels = [UInt8](repeating: 0, count: width * height * 4)
        try pixels.withUnsafeMutableBytes { bytes in
            let context = try XCTUnwrap(CGContext(
                data: bytes.baseAddress,
                width: width,
                height: height,
                bitsPerComponent: 8,
                bytesPerRow: width * 4,
                space: colorSpace,
                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue | CGBitmapInfo.byteOrder32Big.rawValue
            ))
            context.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
        }
        self.width = width
        self.height = height
        self.pixels = pixels
    }

    func pixel(x: Int, y: Int) -> ArraySlice<UInt8> {
        let offset = (y * width + x) * 4
        return pixels[offset..<(offset + 4)]
    }

    func changedColumns(comparedWith other: Self) -> ClosedRange<Int>? {
        guard width == other.width, height == other.height else { return nil }
        let changed = (0..<width).filter { x in
            (0..<height).contains { y in pixel(x: x, y: y) != other.pixel(x: x, y: y) }
        }
        guard let first = changed.first, let last = changed.last else { return nil }
        return first...last
    }
}

@MainActor
func withPhase1HostedView<Content: View>(
    _ content: Content,
    test: @MainActor (UIHostingController<Content>) async throws -> Void
) async throws {
    let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
    let previous = scene.windows.first(where: \.isKeyWindow)
    let host = UIHostingController(rootView: content)
    let window = UIWindow(windowScene: scene)
    defer {
        window.isHidden = true
        window.rootViewController = nil
        previous?.makeKeyAndVisible()
    }

    window.rootViewController = host
    window.makeKeyAndVisible()
    host.view.layoutIfNeeded()
    try await test(host)
}

func phase1ContrastRatio(between first: Color, and second: Color) throws -> Double {
    func relativeLuminance(_ color: Color) throws -> Double {
        let uiColor = UIColor(color)
        var red: CGFloat = 0
        var green: CGFloat = 0
        var blue: CGFloat = 0
        var alpha: CGFloat = 0
        guard uiColor.getRed(&red, green: &green, blue: &blue, alpha: &alpha) else {
            throw XCTSkip("Could not extract sRGB components")
        }
        func linearize(_ channel: CGFloat) -> Double {
            let value = Double(channel)
            return value <= 0.04045 ? value / 12.92 : pow((value + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * linearize(red) + 0.7152 * linearize(green) + 0.0722 * linearize(blue)
    }

    let l1 = try relativeLuminance(first)
    let l2 = try relativeLuminance(second)
    return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
}
