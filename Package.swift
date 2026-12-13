// swift-tools-version: 5.9
import PackageDescription

let version = "0.3.202612131210"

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
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874656402.zip",
            checksum: "aafab3d05260f452e64fde2fd33826ce92237365e561485fbe50727dc54b8f15"
        ),
        .binaryTarget(
            name: "KMPFaceLinkAvatar",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874656405.zip",
            checksum: "f7638ca6381ec9411e90a191ac6809827a29b8ed710bcd0016f36a003573256a"
        ),
        .binaryTarget(
            name: "KMPFaceLinkActions",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874656404.zip",
            checksum: "55b0987a808e0c969c835b71d0854118263f1e25e7fb008e8b18595c7d3984ce"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVoice",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874656526.zip",
            checksum: "29873751d24bd4a4e99d2422b3362049ad7116788620f093ed7224c0cdcf1c85"
        ),
        .binaryTarget(
            name: "KMPFaceLinkLlm",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874656457.zip",
            checksum: "e29c2a8296a1d1a3addceb802ff5b7917dfb2c6dfca78ca79b5630a12e712944"
        ),
        .binaryTarget(
            name: "KMPFaceLinkPipeline",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874656497.zip",
            checksum: "f7e190a473e18209caa55ae32e44d7622c0208ab8a48ead23f1b86cb105a1604"
        ),
        .binaryTarget(
            name: "KMPFaceLinkNetworking",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874656488.zip",
            checksum: "c6df697b422fbb63fe0bbdf0e42eafe21131e54f09b6bd65f951cd848a84759b"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVMC",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874656499.zip",
            checksum: "f2641d643349cdda0829178efede1364ceb22be281b704c34aade1943d514942"
        ),
        .binaryTarget(
            name: "KMPFaceLinkIFM",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874656393.zip",
            checksum: "189c0f7ff25e3321e13fdff445ba5b6f90d19e99849bc47c8c71d65398d91f68"
        ),
        .binaryTarget(
            name: "KMPFaceLinkInteract",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874656398.zip",
            checksum: "876a5cefe9e3161fdec278c4c96debf975b0406b0b6f4a55c00fbc89241f0a9f"
        ),
    ]
)
