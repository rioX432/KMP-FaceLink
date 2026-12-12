// swift-tools-version: 5.9
import PackageDescription

let version = "0.3.202612120915"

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
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869791195.zip",
            checksum: "9ca05c352b88fabb6a4f5f56ed9eabaef13dd3d0b2caba1bb04620067e818179"
        ),
        .binaryTarget(
            name: "KMPFaceLinkAvatar",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869791189.zip",
            checksum: "603a511faf58c6399847ea72e00c7b8901fe29bf6a7f483ee39ea856d9ae3ceb"
        ),
        .binaryTarget(
            name: "KMPFaceLinkActions",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869791196.zip",
            checksum: "03e86a7c38168a7acdc495464d387e89fe759f343954d2e42097a02f1eb52f4c"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVoice",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869791276.zip",
            checksum: "c992bf0a51fc5fc0f22d6c9b07a841dd7c49d0f6603e1fbb7ce64b44d2e2d9b6"
        ),
        .binaryTarget(
            name: "KMPFaceLinkLlm",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869791237.zip",
            checksum: "e53f622a9b4c8c7247eceb0e8264ec641feea7ce64d1120baca02503519032cd"
        ),
        .binaryTarget(
            name: "KMPFaceLinkPipeline",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869791265.zip",
            checksum: "c8e9a0599e71e139b06434927ccab70ce877c0da415c9c62a0d0f3c1c805f5a8"
        ),
        .binaryTarget(
            name: "KMPFaceLinkNetworking",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869791258.zip",
            checksum: "bbba935873ede2f80faba4fbe2572ec8c6bb123e225613803cb3ff0201555f71"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVMC",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869791269.zip",
            checksum: "5ee0d1c7961f97e99a583107854387daa3653edec9b4c12526e0642c36799aaa"
        ),
        .binaryTarget(
            name: "KMPFaceLinkIFM",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869791198.zip",
            checksum: "ace4588df1600ae763f6fb38875363a6900a30f9b798f26b31d831f10c85d758"
        ),
        .binaryTarget(
            name: "KMPFaceLinkInteract",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869791197.zip",
            checksum: "7f4513b85568b0ff30fcb99c6e500e805c8f27e947e8e9d7895c068c33019d04"
        ),
    ]
)
