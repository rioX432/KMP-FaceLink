#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT

asset=https://storage.googleapis.com/mediapipe-models/face_landmarker/face_landmarker/float16/1/face_landmarker.task
digest=64184e229b263107bc2b804c6625db1341ff2bb731874b0bcc2fe6544e0bc9ff
curl --fail --silent --show-error --location "$asset" -o "$scratch/face_landmarker.task"
(cd "$scratch" && printf '%s  face_landmarker.task\n' "$digest" | shasum -a 256 -c -)

if [[ $# -eq 0 ]]; then
    set -- \
        "$root/androidApp/src/main/assets/models/face_landmarker_v2_with_blendshapes.task" \
        "$root/captureApp/src/main/assets/models/face_landmarker_v2_with_blendshapes.task"
fi

for destination in "$@"; do
    mkdir -p "$(dirname "$destination")"
    cp "$scratch/face_landmarker.task" "$destination"
done
