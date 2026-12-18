// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "KoderaNotificationSession",
    platforms: [.iOS(.v16), .macOS(.v14)],
    products: [.library(name: "KoderaNotificationSession", targets: ["KoderaNotificationSession"])],
    dependencies: [.package(path: "../KoderaDomain")],
    targets: [
        .target(
            name: "KoderaNotificationSession",
            dependencies: [.product(name: "KoderaDomainCore", package: "KoderaDomain")]
        ),
        .testTarget(
            name: "KoderaNotificationSessionTests",
            dependencies: [
                "KoderaNotificationSession",
                .product(name: "KoderaDomainCore", package: "KoderaDomain"),
            ]
        ),
    ]
)
