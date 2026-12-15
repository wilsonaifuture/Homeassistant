package com.example.tabletguardfire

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
 * least one eye is open. Analyses ~1 frame per second (Fire HD 8 has a slower CPU) to save battery.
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
    /** Set true while the screen is dark: check faces ~3x a second so it wakes quickly. */
    @Volatile var fastMode = false
    /** A face must be at least this wide (fraction of the picture width) to count. Bigger = must stand closer. */
    @Volatile var minFaceFraction = 0.15f
    private var lastAnalyzed = 0L

    // Set once stop() is called, so late camera frames are simply dropped.
    @Volatile private var stopped = false
    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    // True while the camera is switched off on purpose (night mode). Main thread only.
    private var paused = false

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
                                Size(640, 480), // 320x240 was too small to find a face across the kitchen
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
                    provider = p
                    analysis = a
                    // Bound to the activity lifecycle: camera stops automatically when the app is paused.
                    // If pause() was called before the camera was ready, stay unbound.
                    if (!paused) p.bindToLifecycle(activity, CameraSelector.DEFAULT_FRONT_CAMERA, a)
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
        if (media == null || now - lastAnalyzed < (if (fastMode) 300L else 1000L)) { proxy.close(); return }
        lastAnalyzed = now

        try {
            val rotation = proxy.imageInfo.rotationDegrees
            val input = InputImage.fromMediaImage(media, rotation)
            // Face boxes are in the upright picture, so use the width after rotation.
            val picWidth = if (rotation == 90 || rotation == 270) proxy.height else proxy.width
            detector.process(input)
                .addOnSuccessListener { faces ->
                    if (stopped) return@addOnSuccessListener
                    // Ignore faces that are too small, i.e. too far away.
                    val near = faces.filter { it.boundingBox.width() >= picWidth * minFaceFraction }
                    val looking = near.count { f ->
                        val facingScreen = abs(f.headEulerAngleY) < 25f && abs(f.headEulerAngleX) < 25f
                        val eyeOpen = (f.leftEyeOpenProbability ?: 1f) > 0.3f ||
                                      (f.rightEyeOpenProbability ?: 1f) > 0.3f
                        facingScreen && eyeOpen
                    }
                    onResult(near.size, looking)
                }
                .addOnCompleteListener { proxy.close() }
        } catch (e: Exception) {
            Log.w(TAG, "Face detection failed: $e")
            proxy.close()
        }
    }

    /** Switches the camera off (night mode). Main thread. Safe to call before the camera is ready. */
    fun pause() {
        paused = true
        if (stopped) return
        try {
            val a = analysis ?: return
            val p = provider ?: return
            if (p.isBound(a)) p.unbind(a)
        } catch (e: Exception) {
            Log.w(TAG, "Camera pause failed: $e")
        }
    }

    /** Switches the camera back on after pause(). Main thread. Does nothing before the camera is ready. */
    fun resume() {
        paused = false
        if (stopped) return
        try {
            val a = analysis ?: return
            val p = provider ?: return
            if (!p.isBound(a)) p.bindToLifecycle(activity, CameraSelector.DEFAULT_FRONT_CAMERA, a)
        } catch (e: Exception) {
            Log.w(TAG, "Camera resume failed: $e")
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
