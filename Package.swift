// swift-tools-version: 5.9
import PackageDescription

let version = "0.3.202612131009"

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
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874321058.zip",
            checksum: "b94b2b4cfd0a7b87871318c4e13e231051e5679659e25ac4a1447df299f3b7b8"
        ),
        .binaryTarget(
            name: "KMPFaceLinkAvatar",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874321063.zip",
            checksum: "d272c5cb0cfef7629fe830d752a37a49c52499716f87832b56b650925ee3e46a"
        ),
        .binaryTarget(
            name: "KMPFaceLinkActions",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874321060.zip",
            checksum: "a0638c944361d90d09f0327f11b5d6cad6f563b7ab060408d56a255ea77d1a16"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVoice",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874321101.zip",
            checksum: "0b564b1990f48800e398bf76b91a1e40ae36660391172d0425700e76f391ff72"
        ),
        .binaryTarget(
            name: "KMPFaceLinkLlm",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874321089.zip",
            checksum: "07e2964630434aac73a54d5159f9d483c79751d82924a64d690c814660b5bff5"
        ),
        .binaryTarget(
            name: "KMPFaceLinkPipeline",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874321098.zip",
            checksum: "b579b8814ab8c71bfe3680f1bf9cce04cb6c4bbad0681005ad1e85867af92d45"
        ),
        .binaryTarget(
            name: "KMPFaceLinkNetworking",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874321097.zip",
            checksum: "ccf938d7f53402b5869745ef417ea7697e5cc39c252ccb8a1edb4928a12ce5b1"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVMC",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874321103.zip",
            checksum: "f140690d1c20a984450e24632cc4203264a00eb7e75edfcb00b4646e8bd22fed"
        ),
        .binaryTarget(
            name: "KMPFaceLinkIFM",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874321057.zip",
            checksum: "18eb55a446bb21c642ee8624cc86cfbc8a91b8c896e34752705b36f1d5d2b8aa"
        ),
        .binaryTarget(
            name: "KMPFaceLinkInteract",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874321061.zip",
            checksum: "7c8e18967ba2751e86eaa4bd7060adfea93cfb3146805bb5e8e768c1c4dc4c5b"
        ),
    ]
)
