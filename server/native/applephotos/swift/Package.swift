// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "Applephotos",
    platforms: [.macOS(.v13)],
    products: [.library(name: "Applephotos", type: .dynamic, targets: ["Applephotos"])],
    dependencies: [],
    targets: [
        .target(
            name: "Applephotos",
            linkerSettings: [
                .linkedFramework("Photos"),
                .linkedFramework("ImageIO"),
                .linkedFramework("AVFoundation"),
                .linkedFramework("CoreMedia"),
                .linkedFramework("CoreLocation"),
                .linkedFramework("UniformTypeIdentifiers"),
            ]
        ),
        .testTarget(
            name: "ApplephotosTests",
            dependencies: ["Applephotos"]
        ),
    ],
    swiftLanguageModes: [.v5]
)
