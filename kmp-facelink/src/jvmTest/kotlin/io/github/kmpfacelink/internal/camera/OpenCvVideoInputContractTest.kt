package io.github.kmpfacelink.internal.camera

import org.bytedeco.javacv.OpenCVFrameGrabber
import org.bytedeco.opencv.opencv_videoio.VideoCapture
import kotlin.test.Test
import kotlin.test.assertFalse

class OpenCvVideoInputContractTest {
    @Test
    fun packagedNativeBindingsInitializeVideoCapture() {
        OpenCVFrameGrabber.tryLoad()
        VideoCapture().use { capture ->
            assertFalse(capture.isOpened)
        }
    }
}
