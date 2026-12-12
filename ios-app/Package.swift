// swift-tools-version: 5.9
import Foundation
import PackageDescription

let packageDir = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
let frameworksDir = packageDir.appendingPathComponent("Frameworks")
let hasSherpaXCFramework = FileManager.default.fileExists(
    atPath: frameworksDir.appendingPathComponent("sherpa-onnx.xcframework").path
)
let hasOrtXCFramework = FileManager.default.fileExists(
    atPath: frameworksDir.appendingPathComponent("onnxruntime.xcframework").path
)

var engineDependencies: [Target.Dependency] = ["PlumeCore"]
var extraTargets: [Target] = []

if hasSherpaXCFramework {
    extraTargets.append(
        .binaryTarget(
            name: "sherpa_onnx",
            path: "Frameworks/sherpa-onnx.xcframework"
        )
    )
    engineDependencies.append(.target(name: "sherpa_onnx", condition: .when(platforms: [.iOS])))
}

if hasOrtXCFramework {
    extraTargets.append(
        .binaryTarget(
            name: "onnxruntime",
            path: "Frameworks/onnxruntime.xcframework"
        )
    )
    engineDependencies.append(.target(name: "onnxruntime", condition: .when(platforms: [.iOS])))
}

let package = Package(
    name: "PlumeYubi",
    defaultLocalization: "zh-Hans",
    platforms: [
        .iOS(.v16),
        .macOS(.v13),
    ],
    products: [
        .library(name: "PlumeCore", targets: ["PlumeCore"]),
        .library(name: "PlumeEngine", targets: ["PlumeEngine"]),
        .library(name: "PlumeUI", targets: ["PlumeUI"]),
    ],
    targets: [
        .target(name: "PlumeCore"),
        .target(
            name: "PlumeEngine",
            dependencies: engineDependencies
        ),
        .target(
            name: "PlumeUI",
            dependencies: ["PlumeCore", "PlumeEngine"]
        ),
        .testTarget(
            name: "PlumeCoreTests",
            dependencies: ["PlumeCore"]
        ),
        .testTarget(
            name: "PlumeEngineTests",
            dependencies: ["PlumeEngine", "PlumeCore"]
        ),
    ] + extraTargets
)
