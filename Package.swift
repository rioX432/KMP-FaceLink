// swift-tools-version: 5.9
import PackageDescription

let version = "0.3.202612131127"

let package = Package(
    name: "KMPFaceLink",
    platforms: [
        .iOS(.v17),
    ],
    products: [
        .library(name: "KMPFaceLink", targets: ["KMPFaceLink"]),
        .library(name: "KMPFaceLinkAvatar", targets: ["KMPFaceLinkAvatar"]),
        .library(name: "KMPFaceLinkActions", targets: ["KMPFaceLinkActions"]),
        .library(name: "KMPFaceLinkVoice", targets: ["KMPFaceLinkVoice"]),
        .library(name: "KMPFaceLinkLlm", targets: ["KMPFaceLinkLlm"]),
        .library(name: "KMPFaceLinkPipeline", targets: ["KMPFaceLinkPipeline"]),
        .library(name: "KMPFaceLinkNetworking", targets: ["KMPFaceLinkNetworking"]),
        .library(name: "KMPFaceLinkVMC", targets: ["KMPFaceLinkVMC"]),
        .library(name: "KMPFaceLinkIFM", targets: ["KMPFaceLinkIFM"]),
        .library(name: "KMPFaceLinkInteract", targets: ["KMPFaceLinkInteract"]),
    ],
    targets: [
        .binaryTarget(
            name: "KMPFaceLink",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874456596.zip",
            checksum: "d92914e67a2b96b28a2fca02eb2d212107d13581d3180933965d230d57c50a4d"
        ),
        .binaryTarget(
            name: "KMPFaceLinkAvatar",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874456595.zip",
            checksum: "43e957cd3eb4b9c62ceb42b22ee6c8e5be05229c514be152a734a913991ef4d8"
        ),
        .binaryTarget(
            name: "KMPFaceLinkActions",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874456597.zip",
            checksum: "04734c86a9045f33aaf84017307a6f228485c786b381f862c268cf5707393a84"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVoice",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874456659.zip",
            checksum: "beee1b503a9b985dbbb49c2e23dfb83f8ecb03b46f7a39cab4917d424ba3b192"
        ),
        .binaryTarget(
            name: "KMPFaceLinkLlm",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874456621.zip",
            checksum: "b2bed860125a5d64917c6d7511fe91a614895111648142a60ace0a384051686b"
        ),
        .binaryTarget(
            name: "KMPFaceLinkPipeline",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874456636.zip",
            checksum: "1eb1888cad4232df6beba81fe8495745e148c1a8fa60151dc4109322d9c85377"
        ),
        .binaryTarget(
            name: "KMPFaceLinkNetworking",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874456631.zip",
            checksum: "e7c09cf5eaa5d8f948948eeca26bbb3b755ccdbda75c35bf9a57c7efa92a616d"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVMC",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874456642.zip",
            checksum: "f9a71c2abb1a2e2e9017f5693e305e0902b6168168705aa732031f592e4a6811"
        ),
        .binaryTarget(
            name: "KMPFaceLinkIFM",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874456594.zip",
            checksum: "55e4f7a3c0d192d5af4fcea585a8c1590d59c17c1e90d5ce2dc47397d75441d7"
        ),
        .binaryTarget(
            name: "KMPFaceLinkInteract",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874456593.zip",
            checksum: "07846d9f7ee8c65463d9c73371ccb72f667e7d4cd187f22f83d9b03c78be0ed9"
        ),
    ]
)
