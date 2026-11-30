# Browser face-tracking sample

From the repository root with Node.js, npm, Python 3, and the repository's Gradle prerequisites installed:

```sh
bash scripts/setup-web-sample-assets.sh
./gradlew :webApp:stageBrowserSample
python3 -m http.server 8080 --bind 127.0.0.1 --directory webApp/build/browser
```

Open `http://127.0.0.1:8080` in a browser with WebAssembly GC support. Select **Start camera**
and allow camera access. Select **Stop** to release the camera and clear the last observation.
If permission is denied or a camera disconnects, restore access and select **Start camera** again.

The setup script fetches MediaPipe Tasks Vision 0.10.35 and checks the pinned Face Landmarker
asset's SHA-256. The page serves the JavaScript, Wasm, and model from the same origin and uses
the CPU delegate. It processes camera frames in the page without storing or uploading them.
Camera access requires localhost or a secure HTTPS origin.

For a static bundle, serve `webApp/build/browser` from a secure origin. Review the upstream
[MediaPipe license](https://github.com/google-ai-edge/mediapipe/blob/master/LICENSE) and
[Face Landmarker model documentation](https://developers.google.com/edge/mediapipe/solutions/vision/face_landmarker#models)
before redistributing those assets.

To integrate into another host, set `globalThis.__faceLinkVision` to the Tasks Vision module
or a Promise resolving to it. Set `globalThis.__faceLinkVisionWasmRoot` to the base URL of the
matching Tasks Vision Wasm directory. Pass the model URL as `FaceTrackerConfig.modelAssetPath`.
For Web, `FaceTrackingData.timestampMs` is the browser's monotonic inference-submission time in
milliseconds. Use it for frame intervals within the page. Sensor-to-render timing requires
separate capture and presentation timestamps.
