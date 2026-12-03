// swift-tools-version: 5.9
import PackageDescription

let version = "0.3.202612030605"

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
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/825960560.zip",
            checksum: "166529aa83fc75cbf0d9b83ef5e71283d05f60f4008b1fd40a119362bcb99677"
        ),
        .binaryTarget(
            name: "KMPFaceLinkAvatar",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/825960555.zip",
            checksum: "7dfa7428eaab5b15b7a5667965fc00ccfbca229e696e152ff0fce76e42f146eb"
        ),
        .binaryTarget(
            name: "KMPFaceLinkActions",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/825960557.zip",
            checksum: "6ed8aea4695d9d65609380ce8daa2ca4cc01fa32828c45248117943189115e8e"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVoice",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/825960758.zip",
            checksum: "a57e232beef195711befb93011b67951e017bc3019d09e0a81412e9c1c9f36d9"
        ),
        .binaryTarget(
            name: "KMPFaceLinkLlm",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/825960615.zip",
            checksum: "de6d8c93c1e6bd8980c34100716285efa22460d7651fcc5c410a6eced2687381"
        ),
        .binaryTarget(
            name: "KMPFaceLinkPipeline",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/825960678.zip",
            checksum: "f6826f2b02eec304210985f667d584db5d34043538ad3c27f8ea5451064f8153"
        ),
        .binaryTarget(
            name: "KMPFaceLinkNetworking",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/825960662.zip",
            checksum: "5f48478e7f8114c2734cbe77f8869aff6008bdb6852fe5f9a26346d63d0e5db8"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVMC",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/825960742.zip",
            checksum: "3074a6f85ce5baedcab1e07e18b642911212f82c97f88b9d85230077af2c8092"
        ),
        .binaryTarget(
            name: "KMPFaceLinkIFM",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/825960562.zip",
            checksum: "f839ac11676c3a5e1a356efa70cd67362419cf89677e94a0c8abe6bb71753143"
        ),
        .binaryTarget(
            name: "KMPFaceLinkInteract",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/825960556.zip",
            checksum: "79a70755ae58862c35f75ad0bdf773913771dac30268fd94dc4e1da3ba9b06a9"
        ),
    ]
)
