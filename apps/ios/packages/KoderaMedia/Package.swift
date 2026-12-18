// swift-tools-version: 6.0
import PackageDescription

// Apple platforms only: LiveKit WebRTC XCFrameworks require Apple platforms, so the Linux job does not build this package.
let package = Package(
    name: "KoderaMedia",
    platforms: [.iOS(.v16), .macOS(.v13)],
    products: [.library(name: "KoderaMedia", targets: ["KoderaMedia"])],
    dependencies: [
        .package(url: "https://github.com/livekit/client-sdk-swift.git", exact: "2.21.0"),
        .package(path: "../KoderaDomain"),
        .package(path: "../KoderaClient"),
    ],
    targets: [
        .target(
            name: "KoderaMedia",
            dependencies: [
                .product(name: "LiveKit", package: "client-sdk-swift"),
                "KoderaDomain",
                "KoderaClient",
            ],
            swiftSettings: [.unsafeFlags(["-Osize"], .when(configuration: .release))]
        ),
        .testTarget(name: "KoderaMediaTests", dependencies: ["KoderaMedia", "KoderaClient", "KoderaDomain"]),
    ]
)
