// swift-tools-version: 5.9
import PackageDescription

let version = "0.3.202612130914"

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
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874065851.zip",
            checksum: "966ae75174ae6cabfd0cff89b07cc491f4e34dbc84d344f120a95c762e28fa59"
        ),
        .binaryTarget(
            name: "KMPFaceLinkAvatar",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874065848.zip",
            checksum: "837e5b44b14a18cf2745633261806b52c8e54ec0c9cb6632cbf204d3d6a92b2e"
        ),
        .binaryTarget(
            name: "KMPFaceLinkActions",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874065854.zip",
            checksum: "6f756b77a34fae856a08b98f94d5d6d4f4ec34b372d2cd929818c2350314e1cb"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVoice",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874065914.zip",
            checksum: "ea501f7f8fec5df75c0d19d7feef518779ceae8730d5c1025cca99950fb48ac7"
        ),
        .binaryTarget(
            name: "KMPFaceLinkLlm",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874065890.zip",
            checksum: "465da2c6eba866b531fb121789a4c65cfc697232857be9edfd820ca750180b82"
        ),
        .binaryTarget(
            name: "KMPFaceLinkPipeline",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874065902.zip",
            checksum: "c4dd7d4a29a933a3c035bb02ab73a6fbbc8d3e8646e78a4f82494e74020d7f01"
        ),
        .binaryTarget(
            name: "KMPFaceLinkNetworking",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874065899.zip",
            checksum: "532660d3b45908d8270d86c9fe1e1e6dde61a3410ee0de601d54373db44049d0"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVMC",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874065908.zip",
            checksum: "7753dd07d051b12049a9e7a913fe8f4be2de89b7ae2d09b3d8f31342f6d38dae"
        ),
        .binaryTarget(
            name: "KMPFaceLinkIFM",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874065856.zip",
            checksum: "a7986cb470dd115e660d1e7f7b432e55b611aaeb33cfdd23e84a036a9492718c"
        ),
        .binaryTarget(
            name: "KMPFaceLinkInteract",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/874065849.zip",
            checksum: "19b468872f954e6684f9e26364981f250366ae8c84a29cc7e2f5d266ace9fc44"
        ),
    ]
)
