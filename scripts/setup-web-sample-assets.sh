#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
vendor="$root/webApp/src/wasmJsMain/resources/vendor"
scratch="$(mktemp -d)"
trap 'rm -rf "$scratch"' EXIT

version=0.10.35
package="$(npm pack --silent --pack-destination "$scratch" "@mediapipe/tasks-vision@$version")"
tar -xzf "$scratch/$package" -C "$scratch"

bash "$root/scripts/setup-face-landmarker-model.sh" "$vendor/face_landmarker.task"
mkdir -p "$vendor"
cp "$scratch/package/vision_bundle.mjs" "$vendor/"
cp -R "$scratch/package/wasm" "$vendor/"
printf 'Prepared local MediaPipe Tasks Vision %s and the verified face model.\n' "$version"
