// swift-tools-version: 5.9
import PackageDescription

let version = "0.3.202612120831"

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
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869396800.zip",
            checksum: "3166d3e598504bbb3cba097da7af638b347903fab0707b0bed1afc9c6d9384fd"
        ),
        .binaryTarget(
            name: "KMPFaceLinkAvatar",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869396799.zip",
            checksum: "f5a3179771a98713218cf73cbc40ec0ef5d9623ee4240084f80cfdd4f77c1d95"
        ),
        .binaryTarget(
            name: "KMPFaceLinkActions",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869396791.zip",
            checksum: "4ab95a6bb1f26edc12877edbc6de89dbe441bcdc6c3f9a55bff2865715abc4de"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVoice",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869396881.zip",
            checksum: "6e2c3f99792d0a6e9461ecd9a53f31571a4f0424e877cc0503c1b8cdc91c2b19"
        ),
        .binaryTarget(
            name: "KMPFaceLinkLlm",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869396863.zip",
            checksum: "f374c4c55d6acc033d048b9937760d99183c98df9c3029a607eb064be5b67e46"
        ),
        .binaryTarget(
            name: "KMPFaceLinkPipeline",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869396866.zip",
            checksum: "846e1506930581ffa35596ae8a015387a02eb28169a9e59fda0d2d5661d04ca4"
        ),
        .binaryTarget(
            name: "KMPFaceLinkNetworking",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869396864.zip",
            checksum: "6607493c48f2a4fcbcb29c74f31bb5083b2b9bcefa11a3dea3b45e898261990d"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVMC",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869396874.zip",
            checksum: "6b4f8c94e1bc54bca1f8fa7c58d5d0c8dc42e77e81b2d68ccc8939171bbd822e"
        ),
        .binaryTarget(
            name: "KMPFaceLinkIFM",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869396797.zip",
            checksum: "769f4e05760a8f95b83f5c6e109c1e95a9954fb4e7fc80926ae98df4921b8a87"
        ),
        .binaryTarget(
            name: "KMPFaceLinkInteract",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869396793.zip",
            checksum: "ed7109da4ad32af345faa9e9316b44e9915e74da82dc2031e88965b95b892c9e"
        ),
    ]
)
