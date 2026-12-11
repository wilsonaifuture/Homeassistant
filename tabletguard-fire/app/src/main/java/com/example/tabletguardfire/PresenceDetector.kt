package com.example.tabletguardfire

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Uses the FRONT camera + ML Kit to decide whether someone is LOOKING at the
 * tablet: a face is found, it is turned toward the screen (head angle), and at
 * least one eye is open. Analyses ~1 frame per second (Fire HD 8 has a slower CPU) to save battery.
 *
 * onResult(faces, looking) is called on the main thread.
 */
class PresenceDetector(
    private val activity: ComponentActivity,
    private val onResult: (faces: Int, looking: Int) -> Unit,
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val detector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL) // eye-open probability
            .setMinFaceSize(0.12f)
            .build()
    )
    private var lastAnalyzed = 0L

    fun start() {
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            val provider = future.get()
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(executor) { analyze(it) }
            provider.unbindAll()
            // Bound to the activity lifecycle: camera stops automatically when the app is paused.
            provider.bindToLifecycle(activity, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
        }, ContextCompat.getMainExecutor(activity))
    }

    @OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        val media = proxy.image
        if (media == null || now - lastAnalyzed < 800) { proxy.close(); return }
        lastAnalyzed = now

        val input = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
        detector.process(input)
            .addOnSuccessListener { faces ->
                val looking = faces.count { f ->
                    val facingScreen = abs(f.headEulerAngleY) < 25f && abs(f.headEulerAngleX) < 25f
                    val eyeOpen = (f.leftEyeOpenProbability ?: 1f) > 0.3f ||
                                  (f.rightEyeOpenProbability ?: 1f) > 0.3f
                    facingScreen && eyeOpen
                }
                onResult(faces.size, looking)
            }
            .addOnCompleteListener { proxy.close() }
    }

    fun stop() {
        detector.close()
        executor.shutdown()
    }
}
