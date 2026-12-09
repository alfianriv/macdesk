// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "macdesk-agent",
    platforms: [.macOS(.v13)],
    targets: [
        // Private CGVirtualDisplay API declarations (same headers DeskPad/BetterDisplay rely on).
        .target(name: "CGVirtualDisplay", path: "Sources/CGVirtualDisplay"),
        .executableTarget(
            name: "macdesk-agent",
            dependencies: ["CGVirtualDisplay"],
            path: "Sources/Agent"
        ),
    ]
)
