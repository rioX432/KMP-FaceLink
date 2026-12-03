// swift-tools-version: 5.9
import PackageDescription

let version = "0.3.202612031014"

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
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/826899533.zip",
            checksum: "c1a1d21f5297db9893c10e439e2b21e115cf4ed90ee3176713f1da175d6a62e0"
        ),
        .binaryTarget(
            name: "KMPFaceLinkAvatar",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/826899528.zip",
            checksum: "a51cf1a0d5eadc0614d08df8fc7d48a018de62404994980e2ebdc1ed921a71bd"
        ),
        .binaryTarget(
            name: "KMPFaceLinkActions",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/826899530.zip",
            checksum: "a3acb30a0293b78d8b069d563c92ce826d2be75c922878ddef900b4dc9efdc6b"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVoice",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/826899617.zip",
            checksum: "6477e305bcb6851b2f6bc6dccef277872e46e9a63b053861389b81e26228c8bc"
        ),
        .binaryTarget(
            name: "KMPFaceLinkLlm",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/826899590.zip",
            checksum: "5958e51d097c295b201a3ff2b91c1a26f089272a04228030565038c689923d2d"
        ),
        .binaryTarget(
            name: "KMPFaceLinkPipeline",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/826899608.zip",
            checksum: "e46fd86029e4fc261ee171ddb1828397129590ec5360215af6d7d5cfd1b37ff2"
        ),
        .binaryTarget(
            name: "KMPFaceLinkNetworking",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/826899600.zip",
            checksum: "b7440b12a82154db7209546a5b296d936c1340c2b03f012dfa2fd7bba77c57bd"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVMC",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/826899603.zip",
            checksum: "8a4fc76cfbec1885ffc9a4a55439f2816f791d471b242de39ce842910c676e07"
        ),
        .binaryTarget(
            name: "KMPFaceLinkIFM",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/826899519.zip",
            checksum: "e5ea4dc0c65a8a88a01e1bedd625e9a285d6cd186655d52e5497ce6b8636ee56"
        ),
        .binaryTarget(
            name: "KMPFaceLinkInteract",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/826899534.zip",
            checksum: "b0178f7fdd78eaadd3882871bdd690bbe9f1840cd671ec398b58b4de20968f0c"
        ),
    ]
)
