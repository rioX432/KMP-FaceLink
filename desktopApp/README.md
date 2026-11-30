# Desktop face-tracking sample

Run from the repository root:

```sh
./scripts/setup-openseeface-models.sh
./gradlew :desktopApp:run --args=--camera
```

The JVM sample uses the default camera for a ten-second observation window and prints counts of
tracking observations with and without a face. Grant camera access to the terminal or JVM if
asked. Frames are processed locally and discarded. Run without arguments to see usage without
opening a camera.

The sample uses the experimental ONNX Runtime/OpenSeeFace estimator. A frame count from this sample
is a smoke test of camera and SDK integration. Device performance and expression quality require
separate qualification.
