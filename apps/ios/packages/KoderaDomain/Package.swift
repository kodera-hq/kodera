// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "KoderaDomain",
    platforms: [.iOS(.v16), .macOS(.v13)],
    products: [
        .library(name: "KoderaDomain", targets: ["KoderaDomain"]),
        .library(name: "KoderaDomainCore", targets: ["KoderaDomainCore"]),
    ],
    targets: [
        .target(name: "KoderaDomainCore"),
        .target(name: "KoderaDomain", dependencies: ["KoderaDomainCore"]),
        .testTarget(name: "KoderaDomainTests", dependencies: ["KoderaDomain"]),
    ]
)
