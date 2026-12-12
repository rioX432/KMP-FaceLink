// swift-tools-version: 5.9
import PackageDescription

let version = "0.3.202612120723"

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
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869268938.zip",
            checksum: "d28bcbd1a9432394ffb164e518674a0d66ad7fed6c2984370414aabc49d7cb14"
        ),
        .binaryTarget(
            name: "KMPFaceLinkAvatar",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869268942.zip",
            checksum: "a7557f5f79a2f574f4caf17ef8bd2f1f4ce39396be4ecb42a0053b2dc01aa7bc"
        ),
        .binaryTarget(
            name: "KMPFaceLinkActions",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869268943.zip",
            checksum: "ced0120efe9a19ba59c79c374717dfc9ab902bf552184af0ddc4a128e3a8541c"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVoice",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869269047.zip",
            checksum: "dcda610312292a83f0353335ac0eb3769e663d5e12fe1265a5b44863dfb2c811"
        ),
        .binaryTarget(
            name: "KMPFaceLinkLlm",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869269020.zip",
            checksum: "937a2469e6f25ebce612b3a9eafaddb6bfec5bcfbf34e31792a4ec935581abb9"
        ),
        .binaryTarget(
            name: "KMPFaceLinkPipeline",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869269045.zip",
            checksum: "cf68bf75b24e668917dd17b78c2b0155ed8446fb4ef945012573c7e7399d3a72"
        ),
        .binaryTarget(
            name: "KMPFaceLinkNetworking",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869269046.zip",
            checksum: "5ba050bb42bdbc1f28c828e71b3ce882dcc16fd95018b71e69b4932e37b9a800"
        ),
        .binaryTarget(
            name: "KMPFaceLinkVMC",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869269054.zip",
            checksum: "a292afe8b28ae22e00e0c459eb0586ef839158e0af268c08009d9185590c18d5"
        ),
        .binaryTarget(
            name: "KMPFaceLinkIFM",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869268945.zip",
            checksum: "0e37b618da2722b2a7c90005d47f210c00d473d03a3d5890f82b5bc874e5f3d6"
        ),
        .binaryTarget(
            name: "KMPFaceLinkInteract",
            url: "https://api.github.com/repos/rioX432/KMP-FaceLink/releases/assets/869268949.zip",
            checksum: "df8f088706d2345636cd3f77921a641edd541cdc7dcff04810cf2718b510dff7"
        ),
    ]
)
