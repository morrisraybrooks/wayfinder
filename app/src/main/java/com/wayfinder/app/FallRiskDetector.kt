package com.wayfinder.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import androidx.camera.core.ImageProxy
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Wayfinder's own fall-risk detector (YOLO11n trained on stairs, curbs, holes, floor clutter...).
 * Model: assets/fallrisk.tflite, labels: assets/fallrisk_labels.txt (see training/ in the repo).
 *
 * Input  [1, 3, 640, 640] float32 RGB 0..1 (this export is channels-first; [1,640,640,3] also handled)
 * Output [1, 4 + classes, 8400]: cx, cy, w, h (0..1 of the input) then one score per class.
 */
class FallRiskDetector(context: Context, private val minScore: Float = 0.35f) : AutoCloseable {

    /** One thing found. [box] is in 0..1 of the upright camera picture. */
    data class Detection(val label: String, val score: Float, val box: RectF) {
        val isFallRisk get() = label in FALL_RISKS
        /** Rough guess from how much of the picture it fills, not a measurement. */
        val nearness get() = (box.width() * box.height()).let { a -> if (a > 0.25f) "close" else if (a > 0.08f) "medium" else "far" }
        val side get() = box.centerX().let { x -> if (x < 0.33f) "on your left" else if (x > 0.67f) "on your right" else "ahead" }
    }

    companion object {
        /** Things you can trip on or fall down; announced first, with a buzz. */
        val FALL_RISKS = setOf("stairs", "curb", "hole", "manhole", "cone", "bag", "ball", "skateboard", "plant pot", "trash can")
        private const val SIZE = 640
        private const val IOU = 0.5f
    }

    val labels: List<String> = context.assets.open("fallrisk_labels.txt").bufferedReader().readLines().filter { it.isNotBlank() }
    private val interpreter: Interpreter
    private val input = ByteBuffer.allocateDirect(4 * SIZE * SIZE * 3).order(ByteOrder.nativeOrder())
    private val pixels = IntArray(SIZE * SIZE)
    private val output: Array<Array<FloatArray>>
    private val channelsFirst: Boolean

    init {
        val fd = context.assets.openFd("fallrisk.tflite")
        val model = FileInputStream(fd.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        interpreter = Interpreter(model, Interpreter.Options().setNumThreads(4))
        channelsFirst = interpreter.getInputTensor(0).shape()[1] == 3
        val shape = interpreter.getOutputTensor(0).shape()   // [1, 4+nc, 8400]
        output = Array(1) { Array(shape[1]) { FloatArray(shape[2]) } }
    }

    /** Runs on a CameraX frame (call from the analyzer thread). Does not close the frame. */
    fun detect(image: ImageProxy): List<Detection> {
        val raw = image.toBitmap()
        val rot = image.imageInfo.rotationDegrees
        val upright = if (rot == 0) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(rot.toFloat()) }, true)
        return detect(upright)
    }

    fun detect(bitmap: Bitmap): List<Detection> {
        val scaled = Bitmap.createScaledBitmap(bitmap, SIZE, SIZE, true)
        scaled.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        input.rewind()
        val fb = input.asFloatBuffer()
        val plane = SIZE * SIZE
        if (channelsFirst) {   // [1,3,640,640]: all red, then all green, then all blue
            for (k in 0 until plane) {
                val p = pixels[k]
                fb.put(k, ((p shr 16) and 0xFF) / 255f)
                fb.put(plane + k, ((p shr 8) and 0xFF) / 255f)
                fb.put(2 * plane + k, (p and 0xFF) / 255f)
            }
        } else {               // [1,640,640,3]
            for (k in 0 until plane) {
                val p = pixels[k]
                fb.put(3 * k, ((p shr 16) and 0xFF) / 255f)
                fb.put(3 * k + 1, ((p shr 8) and 0xFF) / 255f)
                fb.put(3 * k + 2, (p and 0xFF) / 255f)
            }
        }
        input.rewind()
        interpreter.run(input, output)

        val o = output[0]
        val n = o[0].size
        val found = ArrayList<Detection>()
        for (i in 0 until n) {
            var best = -1; var bestScore = minScore
            for (c in labels.indices) if (o[4 + c][i] > bestScore) { bestScore = o[4 + c][i]; best = c }
            if (best < 0) continue
            var cx = o[0][i]; var cy = o[1][i]; var w = o[2][i]; var h = o[3][i]
            if (cx > 1.5f || cy > 1.5f) { cx /= SIZE; cy /= SIZE; w /= SIZE; h /= SIZE }   // some exports give pixels
            found += Detection(labels[best], bestScore,
                RectF((cx - w / 2).coerceIn(0f, 1f), (cy - h / 2).coerceIn(0f, 1f), (cx + w / 2).coerceIn(0f, 1f), (cy + h / 2).coerceIn(0f, 1f)))
        }
        return nms(found)
    }

    private fun nms(dets: List<Detection>): List<Detection> {
        val keep = ArrayList<Detection>()
        for (d in dets.sortedByDescending { it.score }) {
            if (keep.none { it.label == d.label && iou(it.box, d.box) > IOU }) keep += d
        }
        return keep
    }

    private fun iou(a: RectF, b: RectF): Float {
        val ix = maxOf(0f, minOf(a.right, b.right) - maxOf(a.left, b.left))
        val iy = maxOf(0f, minOf(a.bottom, b.bottom) - maxOf(a.top, b.top))
        val inter = ix * iy
        val union = a.width() * a.height() + b.width() * b.height() - inter
        return if (union <= 0f) 0f else inter / union
    }

    override fun close() = interpreter.close()
}
