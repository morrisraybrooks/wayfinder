package com.wayfinder.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Activity that detects objects in the camera view.
 * Uses ML Kit's object detection to identify objects and provide audio feedback.
 */
class ObjectDetectionActivity : BaseAccessibilityActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var objectDetectionInstructions: TextView
    private lateinit var detectedObjectsTextView: TextView
    private lateinit var toggleDetectionButton: Button
    private lateinit var backButton: Button

    private var cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var isAnalyzing = false

    private val CAMERA_PERMISSION_CODE = 100

    // Track the last announced objects to avoid repetitive announcements
    private var lastAnnouncedObjects = mutableSetOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_object_detection)

        // Initialize views
        previewView = findViewById(R.id.previewView)
        objectDetectionInstructions = findViewById(R.id.objectDetectionInstructions)
        detectedObjectsTextView = findViewById(R.id.detectedObjectsTextView)
        toggleDetectionButton = findViewById(R.id.toggleDetectionButton)
        backButton = findViewById(R.id.backButton)

        // Set up button click listeners
        toggleDetectionButton.setOnClickListener {
            if (isAnalyzing) {
                stopObjectDetection()
            } else {
                checkPermissionAndStartCamera()
            }
        }

        backButton.setOnClickListener {
            finish()
        }

        // Set initial button text
        toggleDetectionButton.text = getString(R.string.start_detection_button)
        toggleDetectionButton.contentDescription = getString(R.string.start_detection_button)
    }

    override fun onTtsInitialized() {
        // Speak instructions when TTS is ready
        speak(getString(R.string.object_detection_instructions))
    }

    private fun checkPermissionAndStartCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA),
                CAMERA_PERMISSION_CODE
            )
        } else {
            startObjectDetection()
        }
    }

    private fun startObjectDetection() {
        if (!isAnalyzing) {
            isAnalyzing = true

            // Update UI
            toggleDetectionButton.text = getString(R.string.stop_detection_button)
            toggleDetectionButton.contentDescription = getString(R.string.stop_detection_button)
            detectedObjectsTextView.text = getString(R.string.looking_for_objects)
            speak(getString(R.string.looking_for_objects))

            // Clear the last announced objects
            lastAnnouncedObjects.clear()

            // Start camera and analysis
            startCamera()

            // Provide haptic feedback
            vibrate()
        }
    }

    private fun stopObjectDetection() {
        if (isAnalyzing) {
            isAnalyzing = false

            // Update UI
            toggleDetectionButton.text = getString(R.string.start_detection_button)
            toggleDetectionButton.contentDescription = getString(R.string.start_detection_button)

            // Provide haptic feedback
            vibrate()
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)

        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            // Set up the preview use case
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            // Set up the image analysis use case
            val imageAnalysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also {
                    it.setAnalyzer(cameraExecutor, ObjectAnalyzer())
                }

            // Select back camera
            val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

            try {
                // Unbind any bound use cases before rebinding
                cameraProvider.unbindAll()

                // Bind use cases to camera
                cameraProvider.bindToLifecycle(this, cameraSelector, preview, imageAnalysis)
            } catch (e: Exception) {
                Toast.makeText(this, "Camera initialization failed: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    // Data class for tracking objects across frames
    private data class TrackedObject(
        val label: String,
        var confidence: Float,
        var lastSeenTimestamp: Long,
        var consecutiveDetections: Int,
        var box: android.graphics.RectF,
        var announced: Boolean = false,
        var isPriority: Boolean = false
    )

    /** Wayfinder's own detector (stairs, curbs, holes, floor clutter...). Made on the camera thread. */
    private var detector: FallRiskDetector? = null

    private inner class ObjectAnalyzer : ImageAnalysis.Analyzer {
        private var lastAnalysisTimestamp = 0L
        private val ANALYSIS_INTERVAL = 500L // twice a second

        // Track objects across frames for more stable detection
        private val trackedObjects = mutableMapOf<String, TrackedObject>()

        // Announced right away: fall risks plus moving things
        private val priorityObjects = FallRiskDetector.FALL_RISKS + setOf("person", "vehicle", "bicycle", "animal")

        override fun analyze(imageProxy: ImageProxy) {
            val now = System.currentTimeMillis()
            try {
                if (!isAnalyzing || now - lastAnalysisTimestamp < ANALYSIS_INTERVAL) return
                lastAnalysisTimestamp = now
                val d = detector ?: FallRiskDetector(this@ObjectDetectionActivity).also { detector = it }
                val found = d.detect(imageProxy)
                runOnUiThread {
                    if (found.isEmpty()) detectedObjectsTextView.text = getString(R.string.no_objects_detected)
                    else processDetectedObjects(found)
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this@ObjectDetectionActivity, "Object detection failed: ${e.message}", Toast.LENGTH_SHORT).show() }
            } finally {
                imageProxy.close()
            }
        }

        private fun processDetectedObjects(detected: List<FallRiskDetector.Detection>) {
            val currentTime = System.currentTimeMillis()
            val objectLabels = mutableListOf<String>()
            val objectsToAnnounce = mutableListOf<TrackedObject>()

            // Forget objects not seen for 5 seconds
            trackedObjects.entries.removeAll { currentTime - it.value.lastSeenTimestamp > 5000 }

            for (det in detected) {
                val label = det.label
                val isPriority = label in priorityObjects
                val threshold = if (isPriority) 0.4f else 0.55f
                if (det.score <= threshold) continue
                objectLabels.add(label)

                val tracked = trackedObjects[label]
                if (tracked != null) {
                    tracked.confidence = det.score
                    tracked.lastSeenTimestamp = currentTime
                    tracked.consecutiveDetections++
                    tracked.box = det.box
                    if (tracked.consecutiveDetections >= 3 && !tracked.announced) {
                        tracked.announced = true
                        objectsToAnnounce.add(tracked)
                    }
                } else {
                    val newObject = TrackedObject(label, det.score, currentTime, 1, det.box, isPriority = isPriority)
                    trackedObjects[label] = newObject
                    if (isPriority) {
                        newObject.announced = true
                        objectsToAnnounce.add(newObject)
                    }
                }
            }

            if (objectLabels.isNotEmpty()) {
                detectedObjectsTextView.text = getString(R.string.objects_detected, objectLabels.distinct().joinToString(", "))
                if (objectsToAnnounce.isNotEmpty()) announceObjectsWithLocation(objectsToAnnounce)
            }
        }

        private fun announceObjectsWithLocation(objectsToAnnounce: List<TrackedObject>) {
            // Fall risks first, then other priority things, then by confidence; at most 3
            val top = objectsToAnnounce.sortedWith(
                compareByDescending<TrackedObject> { it.label in FallRiskDetector.FALL_RISKS }
                    .thenByDescending { it.isPriority }
                    .thenByDescending { it.confidence }).take(3)

            for (obj in top) {
                val det = FallRiskDetector.Detection(obj.label, obj.confidence, obj.box)
                val announcement = when (det.nearness) {
                    "close" -> getString(R.string.object_close, obj.label, det.side)
                    "medium" -> getString(R.string.object_medium, obj.label, det.side)
                    else -> getString(R.string.object_far, obj.label, det.side)
                }
                speak(announcement, TextToSpeech.QUEUE_ADD)
                if (det.isFallRisk || (det.nearness == "close" && obj.isPriority)) vibrate(300)
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CAMERA_PERMISSION_CODE) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startObjectDetection()
            } else {
                Toast.makeText(this, "Camera permission is required for object detection.", Toast.LENGTH_LONG).show()
                speak("Camera permission is required for object detection.")
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.execute { detector?.close(); detector = null }
        cameraExecutor.shutdown()
    }
}
