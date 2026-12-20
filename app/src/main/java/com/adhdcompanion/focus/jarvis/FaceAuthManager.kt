package com.adhdcompanion.focus.jarvis

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.util.Base64
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.tensorflow.lite.Interpreter
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.sqrt

sealed interface FaceAuthResult {
    data class Match(val similarity: Float) : FaceAuthResult
    data class Mismatch(val similarity: Float) : FaceAuthResult
    data object NoFaceDetected : FaceAuthResult
    data object ModelMissing : FaceAuthResult
    data object NotEnrolled : FaceAuthResult
    data object PermissionMissing : FaceAuthResult
    data class Error(val message: String) : FaceAuthResult
}

/**
 * On-device MobileFaceNet (112x112 RGB normalized to [-1, 1], L2-normalized embedding
 * of size 192 or 128 detected from the model output tensor, 2 threads, cosine >= 0.65f)
 * + ML Kit Face Detection + CameraX front camera verifier.
 *
 * Embeddings are stored as Base64-encoded little-endian IEEE 754 FloatArrays in
 * encrypted SharedPreferences via [SecurePrefsManager].
 */
class FaceAuthManager(
    context: Context,
    private val prefs: SecurePrefsManager
) {
    private val appContext = context.applicationContext
    private val cameraExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Kairos-FaceAuth").apply { isDaemon = true }
    }

    private val faceDetector by lazy {
        val opts = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setMinFaceSize(0.2f)
            .build()
        FaceDetection.getClient(opts)
    }

    fun isModelAvailable(): Boolean {
        return runCatching {
            appContext.assets.open(MODEL_ASSET_NAME).use { true }
        }.getOrDefault(false)
    }

    fun isModelAssetPresent(): Boolean = isModelAvailable()

    fun isFaceEnrolled(): Boolean = !prefs.enrolledFaceEmbedding.isNullOrBlank()

    fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Enrolls Hisham's face from a live CameraX Bitmap frame:
     * ML Kit crop -> 112x112 [-1, 1] -> MobileFaceNet (2 threads) -> L2 normalize -> Base64 FloatArray.
     */
    suspend fun enrollOwnerFace(bitmap: Bitmap): FaceAuthResult {
        if (!isModelAvailable()) return FaceAuthResult.ModelMissing
        return try {
            val embedding = extractNormalizedEmbedding(bitmap)
                ?: return FaceAuthResult.NoFaceDetected
            prefs.enrolledFaceEmbedding = encodeEmbeddingBase64(embedding)
            FaceAuthResult.Match(1.0f)
        } catch (t: Throwable) {
            Log.e(TAG, "Owner face enrollment failed", t)
            FaceAuthResult.Error(t.message ?: "Face enrollment failed.")
        }
    }

    /**
     * Verifies a live Bitmap frame against the enrolled Base64 FloatArray embedding.
     */
    suspend fun verifyOwnerFace(bitmap: Bitmap): FaceAuthResult {
        if (!isModelAvailable()) return FaceAuthResult.ModelMissing
        val enrolled = loadEnrolledEmbedding() ?: return FaceAuthResult.NotEnrolled
        return try {
            val live = extractNormalizedEmbedding(bitmap)
                ?: return FaceAuthResult.NoFaceDetected
            val score = cosineSimilarity(enrolled, live)
            if (score >= COSINE_THRESHOLD) {
                FaceAuthResult.Match(score)
            } else {
                FaceAuthResult.Mismatch(score)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Owner face verification failed", t)
            FaceAuthResult.Error(t.message ?: "Face verification failed.")
        }
    }

    suspend fun enrollFromLifecycle(lifecycleOwner: LifecycleOwner): FaceAuthResult {
        if (!hasCameraPermission()) return FaceAuthResult.PermissionMissing
        if (!isModelAvailable()) return FaceAuthResult.ModelMissing

        val bitmap = captureSingleFrontFrame(lifecycleOwner)
            ?: return FaceAuthResult.Error("Camera capture timed out.")
        return try {
            enrollOwnerFace(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    suspend fun verifyFromLifecycle(lifecycleOwner: LifecycleOwner): FaceAuthResult {
        if (!hasCameraPermission()) return FaceAuthResult.PermissionMissing
        if (!isModelAvailable()) return FaceAuthResult.ModelMissing

        if (!isFaceEnrolled()) return FaceAuthResult.NotEnrolled
        val bitmap = captureSingleFrontFrame(lifecycleOwner)
            ?: return FaceAuthResult.Error("Camera capture timed out.")
        return try {
            verifyOwnerFace(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    fun canAutoVerifyWithoutUi(): Boolean {
        return isModelAvailable() && isFaceEnrolled() && hasCameraPermission()
    }

    private fun encodeEmbeddingBase64(embedding: FloatArray): String {
        val buffer = ByteBuffer.allocate(embedding.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (value in embedding) {
            buffer.putFloat(value)
        }
        return Base64.encodeToString(buffer.array(), Base64.NO_WRAP)
    }

    private fun loadEnrolledEmbedding(): FloatArray? {
        val raw = prefs.enrolledFaceEmbedding?.trim().orEmpty()
        if (raw.isEmpty()) return null

        // Primary format: Base64-encoded little-endian FloatArray
        val base64Decoded = runCatching {
            val bytes = Base64.decode(raw, Base64.NO_WRAP)
            if (bytes.isEmpty() || bytes.size % 4 != 0) return@runCatching null
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val count = bytes.size / 4
            FloatArray(count) { buffer.getFloat() }
        }.getOrNull()
        if (base64Decoded != null && base64Decoded.isNotEmpty()) {
            return base64Decoded
        }

        // Legacy fallback for previously saved comma-separated floats
        return runCatching {
            val parts = raw.split(",")
            if (parts.size < 64) return@runCatching null
            FloatArray(parts.size) { i -> parts[i].toFloat() }
        }.getOrNull()
    }

    private suspend fun captureSingleFrontFrame(lifecycleOwner: LifecycleOwner): Bitmap? {
        return withTimeoutOrNull(8_000L) {
            val provider = getCameraProvider() ?: return@withTimeoutOrNull null
            suspendCancellableCoroutine<Bitmap?> { cont ->
                val mainExecutor = ContextCompat.getMainExecutor(appContext)
                val captured = AtomicBoolean(false)
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                mainExecutor.execute {
                    try {
                        analysis.setAnalyzer(cameraExecutor) { proxy ->
                            if (captured.compareAndSet(false, true)) {
                                val bmp = proxy.toRotatedBitmap()
                                proxy.close()
                                mainExecutor.execute {
                                    runCatching { provider.unbind(analysis) }
                                }
                                if (cont.isActive) cont.resume(bmp)
                                else bmp?.recycle()
                            } else {
                                proxy.close()
                            }
                        }
                        provider.unbindAll()
                        provider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_FRONT_CAMERA,
                            analysis
                        )
                    } catch (t: Throwable) {
                        Log.w(TAG, "CameraX bind failed", t)
                        runCatching { provider.unbind(analysis) }
                        if (cont.isActive) cont.resume(null)
                    }
                }

                cont.invokeOnCancellation {
                    mainExecutor.execute {
                        runCatching { provider.unbind(analysis) }
                    }
                }
            }
        }
    }

    private suspend fun getCameraProvider(): ProcessCameraProvider? {
        return suspendCancellableCoroutine { cont ->
            val future = ProcessCameraProvider.getInstance(appContext)
            future.addListener({
                val provider = runCatching { future.get() }.getOrNull()
                if (cont.isActive) cont.resume(provider)
            }, ContextCompat.getMainExecutor(appContext))
        }
    }

    private suspend fun extractNormalizedEmbedding(source: Bitmap): FloatArray? = withContext(Dispatchers.Default) {
        val faceBox = detectLargestFaceBox(source) ?: return@withContext null
        val crop = cropWithMargin(source, faceBox, marginFraction = 0.12f)
        val resized = Bitmap.createScaledBitmap(crop, INPUT_SIZE, INPUT_SIZE, true)
        var interpreter: Interpreter? = null
        try {
            val modelBuffer = loadModelFile(MODEL_ASSET_NAME)
            val options = Interpreter.Options().apply { setNumThreads(2) }
            interpreter = Interpreter(modelBuffer, options)

            val inputBuffer = bitmapToNormalizedBuffer(resized)
            val outputShape = interpreter.getOutputTensor(0).shape()
            val embeddingSize = if (outputShape.size >= 2 && outputShape[1] > 0) {
                outputShape[1]
            } else {
                DEFAULT_EMBEDDING_SIZE
            }
            val output = Array(1) { FloatArray(embeddingSize) }

            interpreter.run(inputBuffer, output)
            l2Normalize(output[0])
        } finally {
            interpreter?.close()
            if (resized !== crop) resized.recycle()
            if (crop !== source) crop.recycle()
        }
    }

    private suspend fun detectLargestFaceBox(bitmap: Bitmap): Rect? {
        return suspendCancellableCoroutine { cont ->
            val input = InputImage.fromBitmap(bitmap, 0)
            faceDetector.process(input)
                .addOnSuccessListener { faces ->
                    val largest = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
                    if (cont.isActive) cont.resume(largest?.boundingBox)
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume(null)
                }
        }
    }

    private fun cropWithMargin(source: Bitmap, box: Rect, marginFraction: Float): Bitmap {
        val padX = (box.width() * marginFraction).toInt()
        val padY = (box.height() * marginFraction).toInt()
        val left = (box.left - padX).coerceIn(0, source.width - 1)
        val top = (box.top - padY).coerceIn(0, source.height - 1)
        val right = (box.right + padX).coerceIn(left + 1, source.width)
        val bottom = (box.bottom + padY).coerceIn(top + 1, source.height)
        return Bitmap.createBitmap(source, left, top, right - left, bottom - top)
    }

    private fun bitmapToNormalizedBuffer(bitmap: Bitmap): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(1 * INPUT_SIZE * INPUT_SIZE * 3 * 4)
        buffer.order(ByteOrder.nativeOrder())
        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        bitmap.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        for (pixel in pixels) {
            val r = ((pixel shr 16) and 0xFF)
            val g = ((pixel shr 8) and 0xFF)
            val b = (pixel and 0xFF)
            buffer.putFloat((r - 127.5f) / 128.0f)
            buffer.putFloat((g - 127.5f) / 128.0f)
            buffer.putFloat((b - 127.5f) / 128.0f)
        }
        buffer.rewind()
        return buffer
    }

    private fun loadModelFile(assetName: String): MappedByteBuffer {
        appContext.assets.openFd(assetName).use { fd ->
            FileInputStream(fd.fileDescriptor).use { fis ->
                return fis.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
            }
        }
    }

    private fun l2Normalize(vec: FloatArray): FloatArray {
        var sumSq = 0.0
        for (v in vec) sumSq += (v * v).toDouble()
        val norm = sqrt(sumSq).toFloat().coerceAtLeast(1e-6f)
        return FloatArray(vec.size) { i -> vec[i] / norm }
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        val len = minOf(a.size, b.size)
        var dot = 0f
        var magA = 0f
        var magB = 0f
        for (i in 0 until len) {
            dot += a[i] * b[i]
            magA += a[i] * a[i]
            magB += b[i] * b[i]
        }
        val denom = sqrt((magA * magB).toDouble()).toFloat()
        return if (denom <= 1e-6f) 0f else dot / denom
    }

    fun imageProxyToBitmap(image: ImageProxy): Bitmap? = image.toRotatedBitmap()

    private fun ImageProxy.toRotatedBitmap(): Bitmap? {
        return try {
            val nv21 = yuv420888ToNv21(this)
            val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
            val out = ByteArrayOutputStream()
            yuv.compressToJpeg(Rect(0, 0, width, height), 85, out)
            val raw = BitmapFactory.decodeByteArray(out.toByteArray(), 0, out.size()) ?: return null
            val rotation = imageInfo.rotationDegrees
            if (rotation == 0) {
                raw
            } else {
                val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
                raw.recycle()
                rotated
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun yuv420888ToNv21(image: ImageProxy): ByteArray {
        val yBuffer = image.planes[0].buffer
        val uBuffer = image.planes[1].buffer
        val vBuffer = image.planes[2].buffer
        val ySize = yBuffer.remaining()
        val uSize = uBuffer.remaining()
        val vSize = vBuffer.remaining()
        val nv21 = ByteArray(ySize + uSize + vSize)
        yBuffer.get(nv21, 0, ySize)
        vBuffer.get(nv21, ySize, vSize)
        uBuffer.get(nv21, ySize + vSize, uSize)
        return nv21
    }

    fun release() {
        runCatching { faceDetector.close() }
        cameraExecutor.shutdownNow()
    }

    companion object {
        private const val TAG = "FaceAuthManager"
        const val MODEL_ASSET_NAME = "mobilefacenet.tflite"
        const val INPUT_SIZE = 112
        const val DEFAULT_EMBEDDING_SIZE = 192
        const val COSINE_THRESHOLD = 0.65f
    }
}
