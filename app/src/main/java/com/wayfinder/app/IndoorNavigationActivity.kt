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
 * Activity that provides indoor navigation assistance.
 * Specifically identifies doorways, stairs, and elevators to help with indoor navigation.
 */
class IndoorNavigationActivity : BaseAccessibilityActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var indoorNavigationInstructions: TextView
    private lateinit var indoorNavigationStatusTextView: TextView
    private lateinit var toggleIndoorNavigationButton: Button
    private lateinit var backButton: Button
    
    private var cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var isNavigating = false
    
    private val CAMERA_PERMISSION_CODE = 100
    
    // Indoor feature detection
    private val indoorFeatures = mapOf(
        "door" to listOf("door", "doorway", "entrance", "exit"),
        "stairs" to listOf("stairs", "staircase", "stairwell", "steps"),
        "elevator" to listOf("elevator", "lift"),
        "hallway" to listOf("hallway", "corridor", "passage"),
        "room" to listOf("room", "office", "classroom", "bathroom", "restroom")
    )
    
    // Track the last announced features to avoid repetitive announcements
    private var lastAnnouncedFeature: String? = null
    private var lastAnnouncementTime = 0L
    private val ANNOUNCEMENT_INTERVAL = 5000L // 5 seconds between announcements
    
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_indoor_navigation)
        
        // Initialize views
        previewView = findViewById(R.id.previewView)
        indoorNavigationInstructions = findViewById(R.id.indoorNavigationInstructions)
        indoorNavigationStatusTextView = findViewById(R.id.indoorNavigationStatusTextView)
        toggleIndoorNavigationButton = findViewById(R.id.toggleIndoorNavigationButton)
        backButton = findViewById(R.id.backButton)
        
        // Set up button click listeners
        toggleIndoorNavigationButton.setOnClickListener {
            if (isNavigating) {
                stopIndoorNavigation()
            } else {
                checkPermissionAndStartCamera()
            }
        }
        
        backButton.setOnClickListener {
            finish()
        }
        
        // Set initial button text
        toggleIndoorNavigationButton.text = getString(R.string.start_indoor_navigation_button)
        toggleIndoorNavigationButton.contentDescription = getString(R.string.start_indoor_navigation_button)
    }
    
    override fun onTtsInitialized() {
        // Speak instructions when TTS is ready
        speak(getString(R.string.indoor_navigation_instructions))
    }
    
    private fun checkPermissionAndStartCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA),
                CAMERA_PERMISSION_CODE
            )
        } else {
            startIndoorNavigation()
        }
    }
    
    private fun startIndoorNavigation() {
        if (!isNavigating) {
            isNavigating = true
            
            // Update UI
            toggleIndoorNavigationButton.text = getString(R.string.stop_indoor_navigation_button)
            toggleIndoorNavigationButton.contentDescription = getString(R.string.stop_indoor_navigation_button)
            indoorNavigationStatusTextView.text = getString(R.string.looking_for_indoor_features)
            speak(getString(R.string.looking_for_indoor_features))
            
            // Reset the last announced feature
            lastAnnouncedFeature = null
            
            // Start camera and analysis
            startCamera()
            
            // Provide haptic feedback
            vibrate()
        }
    }
    
    private fun stopIndoorNavigation() {
        if (isNavigating) {
            isNavigating = false
            
            // Update UI
            toggleIndoorNavigationButton.text = getString(R.string.start_indoor_navigation_button)
            toggleIndoorNavigationButton.contentDescription = getString(R.string.start_indoor_navigation_button)
            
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
                    it.setAnalyzer(cameraExecutor, IndoorFeatureAnalyzer())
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
    
    /** Wayfinder's own detector (stairs, curbs, holes, floor clutter...). Made on the camera thread. */
    private var detector: FallRiskDetector? = null

    private inner class IndoorFeatureAnalyzer : ImageAnalysis.Analyzer {
        private var lastAnalysisTimestamp = 0L
        private val ANALYSIS_INTERVAL = 500L

        override fun analyze(imageProxy: ImageProxy) {
            val now = System.currentTimeMillis()
            try {
                if (!isNavigating || now - lastAnalysisTimestamp < ANALYSIS_INTERVAL) return
                lastAnalysisTimestamp = now
                val d = detector ?: FallRiskDetector(this@IndoorNavigationActivity).also { detector = it }
                val risks = d.detect(imageProxy).filter { it.isFallRisk || it.label == "chair" }
                if (risks.isNotEmpty()) runOnUiThread { processDetectedIndoorFeatures(risks) }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this@IndoorNavigationActivity, "Detection failed: ${e.message}", Toast.LENGTH_SHORT).show() }
            } finally {
                imageProxy.close()
            }
        }

        private fun processDetectedIndoorFeatures(risks: List<FallRiskDetector.Detection>) {
            // Stairs first, then whatever is closest (biggest in the picture)
            val sorted = risks.sortedWith(compareByDescending<FallRiskDetector.Detection> { it.label == "stairs" }
                .thenByDescending { it.box.width() * it.box.height() })
            indoorNavigationStatusTextView.text = getString(R.string.indoor_features_detected, sorted.map { it.label }.distinct().joinToString(", "))

            val top = sorted.first()
            val currentTime = System.currentTimeMillis()
            // Repeat the same warning only every 5 s; a new hazard is said right away
            if (top.label != lastAnnouncedFeature || currentTime - lastAnnouncementTime >= ANNOUNCEMENT_INTERVAL) {
                val announcement = if (top.label == "stairs") getString(R.string.stairs_detected, top.side, top.nearness)
                                   else getString(R.string.indoor_feature_detected, "${top.label} ${top.side}, ${top.nearness}")
                speak(announcement)
                vibrate(if (top.label == "stairs" || top.nearness == "close") 400 else 200)
                lastAnnouncedFeature = top.label
                lastAnnouncementTime = currentTime
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CAMERA_PERMISSION_CODE) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startIndoorNavigation()
            } else {
                Toast.makeText(this, "Camera permission is required for indoor navigation.", Toast.LENGTH_LONG).show()
                speak("Camera permission is required for indoor navigation.")
            }
        }
    }
    
    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.execute { detector?.close(); detector = null }
        cameraExecutor.shutdown()
    }
}
