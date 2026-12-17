package com.yoyostudios.clashcompanion.detection

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.yoyostudios.clashcompanion.BuildConfig
import com.yoyostudios.clashcompanion.api.RoboflowClient
import com.yoyostudios.clashcompanion.capture.ScreenCaptureService
import com.yoyostudios.clashcompanion.util.Coordinates
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream

/**
 * Background arena detection.
 *
 * With a Roboflow API key configured, polls the hosted inference API at
 * ~1-2 FPS. Without a key (the normal case), runs LocalArenaDetector
 * on-device instead: enemy troops are found by their red health bars,
 * no key and no network. Either way it maintains a cache of detected
 * enemy troops with positions.
 *
 * Used by:
 *  - CommandRouter.checkRules() — conditional rule triggers
 *  - CommandRouter.executeTargetingPath() — spell placement on detected troops
 *  - CommandRouter.buildArenaSection() — context for Smart Path / Autopilot
 */
object ArenaDetector {

    private const val TAG = "ClashCompanion"

    /** Polling interval between Roboflow API calls */
    private const val POLL_INTERVAL_MS = 800L

    /** Local vision interval (YOLO inference is the expensive part) */
    private const val LOCAL_POLL_INTERVAL_MS = 600L

    /** Maximum age of a detection before pruning (3 seconds) */
    private const val DETECTION_MAX_AGE_MS = 3000L

    /** JPEG compression quality for Roboflow upload (lower = faster) */
    private const val JPEG_QUALITY = 70

    // ── Data ──────────────────────────────────────────────────────────

    /** A detected troop/building on the arena */
    data class Detection(
        val className: String,
        val confidence: Float,
        val centerX: Int,
        val centerY: Int,
        val width: Int,
        val height: Int,
        val timestamp: Long = System.currentTimeMillis()
    )

    /** Current arena detections. Thread-safe via @Volatile + immutable list swap. */
    @Volatile
    var currentDetections: List<Detection> = emptyList()
        private set

    /** Whether arena polling is active */
    var isPolling = false
        private set

    private var pollJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    // ── Public API ────────────────────────────────────────────────────

    /**
     * Start background arena polling.
     *
     * @param onDetectionsChanged Callback when new detections arrive (called on Default dispatcher)
     */
    fun startPolling(onDetectionsChanged: ((List<Detection>) -> Unit)? = null) {
        if (pollJob?.isActive == true) {
            Log.w(TAG, "ARENA: Polling already active")
            return
        }

        isPolling = true
        val useLocal = BuildConfig.ROBOFLOW_API_KEY.isBlank()
        Log.i(
            TAG,
            if (useLocal) "ARENA: Starting local red-bar vision (no API key)"
            else "ARENA: Starting Roboflow polling at ~${1000 / POLL_INTERVAL_MS} FPS"
        )

        pollJob = scope.launch {
            var consecutiveErrors = 0

            while (isActive) {
                val frame = ScreenCaptureService.getLatestFrame()
                if (frame == null || frame.isRecycled) {
                    delay(POLL_INTERVAL_MS)
                    continue
                }

                // Safe copy to prevent bitmap recycling crash
                val safeCopy = try {
                    frame.copy(Bitmap.Config.ARGB_8888, false)
                } catch (e: Exception) {
                    delay(POLL_INTERVAL_MS)
                    continue
                }
                if (safeCopy == null) { delay(POLL_INTERVAL_MS); continue }

                try {
                    val newDetections = if (useLocal) {
                        // On-device: YOLO card identification when the model
                        // is ready, red health bars until then / on failure.
                        val found = YoloArenaDetector.detect(safeCopy)
                            ?: LocalArenaDetector.detect(safeCopy)
                        safeCopy.recycle()
                        found
                    } else {
                        // Crop arena region (exclude card hand at bottom and top UI bar)
                        val arenaCrop = cropArena(safeCopy)
                        safeCopy.recycle()

                        if (arenaCrop == null) {
                            delay(POLL_INTERVAL_MS)
                            continue
                        }

                        // Convert to base64 JPEG
                        val base64 = bitmapToBase64(arenaCrop)
                        arenaCrop.recycle()

                        // Call Roboflow API
                        val roboDetections = RoboflowClient.detect(base64)

                        // Convert to our Detection format with screen-space coordinates
                        // Roboflow returns coordinates relative to the cropped image.
                        // Add ARENA_CROP_TOP offset to map back to full-screen coordinates.
                        roboDetections.map { d ->
                            Detection(
                                className = d.className,
                                confidence = d.confidence,
                                centerX = d.centerX, // Already in crop coords, Roboflow uses original image size
                                centerY = d.centerY + Coordinates.ARENA_CROP_TOP,
                                width = d.width,
                                height = d.height
                            )
                        }
                    }

                    consecutiveErrors = 0

                    // Merge with previous detections: keep old ones that are still fresh
                    val now = System.currentTimeMillis()
                    val freshOld = currentDetections.filter {
                        now - it.timestamp < DETECTION_MAX_AGE_MS &&
                                newDetections.none { n ->
                                    n.className == it.className &&
                                            Math.abs(n.centerX - it.centerX) < 100 &&
                                            Math.abs(n.centerY - it.centerY) < 100
                                }
                    }

                    val merged = newDetections + freshOld
                    currentDetections = merged

                    if (newDetections.isNotEmpty()) {
                        val summary = newDetections.joinToString(", ") {
                            "${it.className}(${it.centerX},${it.centerY})"
                        }
                        Log.i(TAG, "ARENA: ${newDetections.size} detected: $summary")
                    }

                    onDetectionsChanged?.invoke(merged)
                } catch (t: Throwable) {
                    try { safeCopy.recycle() } catch (_: Throwable) {}
                    consecutiveErrors++
                    Log.w(TAG, "ARENA: Poll error ($consecutiveErrors): ${t.message}")

                    // Back off on repeated errors
                    if (consecutiveErrors > 5) {
                        Log.e(TAG, "ARENA: Too many errors, pausing 10s")
                        delay(10_000)
                        consecutiveErrors = 0
                    }
                }

                delay(if (useLocal) LOCAL_POLL_INTERVAL_MS else POLL_INTERVAL_MS)
            }
        }
    }

    /**
     * Stop arena polling.
     */
    fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
        isPolling = false
        currentDetections = emptyList()
        Log.i(TAG, "ARENA: Polling stopped")
    }

    /**
     * Clean up resources.
     */
    fun destroy() {
        stopPolling()
        scope.cancel()
    }

    // ── Internals ─────────────────────────────────────────────────────

    /**
     * Crop the arena region from a full-screen capture.
     * Excludes: top UI bar (king towers/elixir) and bottom card hand.
     */
    private fun cropArena(frame: Bitmap): Bitmap? {
        val top = Coordinates.ARENA_CROP_TOP
        val bottom = Coordinates.ARENA_CROP_BOTTOM
        val height = bottom - top

        if (top < 0 || height <= 0 || top + height > frame.height) {
            return null
        }

        return try {
            Bitmap.createBitmap(frame, 0, top, frame.width, height)
        } catch (e: Exception) {
            Log.w(TAG, "ARENA: Crop failed: ${e.message}")
            null
        }
    }

    /**
     * Convert a Bitmap to a base64-encoded JPEG string for Roboflow API.
     */
    private fun bitmapToBase64(bitmap: Bitmap): String {
        val stream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)
        return Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
    }
}
