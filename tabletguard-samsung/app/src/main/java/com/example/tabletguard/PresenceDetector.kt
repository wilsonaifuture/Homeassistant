package com.example.tabletguard

import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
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
 * least one eye is open. Analyses ~2 frames per second (about 1 per 2 s while the screen is dark) to save battery.
 *
 * onResult(faces, looking) is called on the main thread.
 * onError(text) is called on the main thread if the camera cannot be started.
 */
class PresenceDetector(
    private val activity: ComponentActivity,
    private val onError: (String) -> Unit,
    private val onResult: (faces: Int, looking: Int) -> Unit,
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val detector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL) // eye-open probability
            .setMinFaceSize(0.15f) // ignore small faces far away (posters, photos)
            .build()
    )
    private var lastAnalyzed = 0L

    /** Minimum gap between analysed frames. The activity raises it while the screen is dimmed. */
    @Volatile var minIntervalMs = 500L

    // Set once stop() is called, so late camera frames are simply dropped.
    @Volatile private var stopped = false
    @Volatile private var provider: ProcessCameraProvider? = null
    @Volatile private var analysis: ImageAnalysis? = null

    fun start() {
        try {
            val future = ProcessCameraProvider.getInstance(activity)
            future.addListener({
                try {
                    if (stopped) return@addListener
                    val p = future.get()
                    // Small pictures are enough to find a face and keep the weak CPU cool.
                    val selector = ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                Size(640, 480), // 320x240 is too small to find a face across the room
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                            )
                        )
                        .build()
                    val a = ImageAnalysis.Builder()
                        .setResolutionSelector(selector)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    a.setAnalyzer(executor) { analyze(it) }
                    p.unbindAll()
                    // Bound to the activity lifecycle: camera stops automatically when the app is paused.
                    p.bindToLifecycle(activity, CameraSelector.DEFAULT_FRONT_CAMERA, a)
                    provider = p
                    analysis = a
                } catch (e: Exception) {
                    Log.w(TAG, "Camera setup failed: $e")
                    onError("Camera error (touch only)")
                }
            }, ContextCompat.getMainExecutor(activity))
        } catch (e: Exception) {
            Log.w(TAG, "Camera provider failed: $e")
            onError("Camera error (touch only)")
        }
    }

    @OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        if (stopped) { proxy.close(); return }
        val now = SystemClock.elapsedRealtime()
        val media = proxy.image
        if (media == null || now - lastAnalyzed < minIntervalMs) { proxy.close(); return }
        lastAnalyzed = now

        try {
            val input = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
            detector.process(input)
                .addOnSuccessListener { faces ->
                    if (stopped) return@addOnSuccessListener
                    val looking = faces.count { f ->
                        val facingScreen = abs(f.headEulerAngleY) < 25f && abs(f.headEulerAngleX) < 25f
                        val eyeOpen = (f.leftEyeOpenProbability ?: 1f) > 0.3f ||
                                      (f.rightEyeOpenProbability ?: 1f) > 0.3f
                        facingScreen && eyeOpen
                    }
                    onResult(faces.size, looking)
                }
                .addOnCompleteListener { proxy.close() }
        } catch (e: Exception) {
            Log.w(TAG, "Face detection failed: $e")
            proxy.close()
        }
    }

    /** Called on the main thread. Stops the camera first, then frees the detector. */
    fun stop() {
        stopped = true
        try {
            analysis?.let { provider?.unbind(it) }
            analysis?.clearAnalyzer()
        } catch (e: Exception) {
            Log.w(TAG, "Camera stop failed: $e")
        }
        detector.close()
        executor.shutdown()
    }

    companion object { private const val TAG = "PresenceDetector" }
}
