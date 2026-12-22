// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "RecapStudioIOS",
    platforms: [
        .iOS(.v17),
        .macOS(.v14),
    ],
    products: [
        .library(
            name: "RecapStudioCore",
            targets: ["RecapStudioCore"]
        ),
    ],
    targets: [
        .target(
            name: "RecapStudioCore"
        ),
        .testTarget(
            name: "RecapStudioCoreTests",
            dependencies: ["RecapStudioCore"]
        ),
    ]
)
