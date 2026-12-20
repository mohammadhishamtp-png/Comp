package com.adhdcompanion.focus.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CameraFront
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.adhdcompanion.focus.di.AppContainer
import com.adhdcompanion.focus.jarvis.FaceAuthResult
import com.adhdcompanion.focus.ui.theme.AmoledBlack
import com.adhdcompanion.focus.ui.theme.AmoledOutlineSubtle
import com.adhdcompanion.focus.ui.theme.AmoledSurface
import com.adhdcompanion.focus.ui.theme.FocusCoral
import com.adhdcompanion.focus.ui.theme.FocusEmerald
import com.adhdcompanion.focus.ui.theme.OnAmoled
import com.adhdcompanion.focus.ui.theme.OnAmoledMuted
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated front-camera Face-ID enrollment screen for Hisham.
 * Uses CameraX PreviewView (ImplementationMode.COMPATIBLE, fixed 360.dp height,
 * DEFAULT_FRONT_CAMERA, unbindAll before binding) + ML Kit face crop + MobileFaceNet TFLite.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FaceEnrollScreen(
    container: AppContainer,
    onBack: () -> Unit,
    onEnrolled: () -> Unit
) {
    BackHandler { onBack() }

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val faceAuthManager = container.faceAuthManager
    val modelAvailable = remember { faceAuthManager.isModelAvailable() }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var cameraError by remember { mutableStateOf<String?>(null) }
    var statusMessage by remember {
        mutableStateOf(
            if (modelAvailable) {
                "Center your face in the frame, Hisham, then tap Capture."
            } else {
                "Missing app/src/main/assets/mobilefacenet.tflite — rebuild via GitHub Actions."
            }
        )
    }
    var isCapturing by remember { mutableStateOf(false) }
    var isEnrolledDone by remember { mutableStateOf(false) }

    val latestFrameRef = remember { AtomicReference<Bitmap?>(null) }
    val analysisExecutor = remember {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "Kairos-FaceEnroll").apply { isDaemon = true }
        }
    }
    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    var cameraProviderRef by remember { mutableStateOf<ProcessCameraProvider?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        if (!granted) {
            cameraError = "Camera permission is required to enroll your face, Hisham."
        } else {
            cameraError = null
        }
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    DisposableEffect(hasCameraPermission, modelAvailable, lifecycleOwner) {
        if (!hasCameraPermission || !modelAvailable) {
            onDispose { }
        } else {
            val mainExecutor = ContextCompat.getMainExecutor(context)
            val providerFuture = ProcessCameraProvider.getInstance(context)
            providerFuture.addListener({
                try {
                    val provider = providerFuture.get()
                    cameraProviderRef = provider

                    val preview = Preview.Builder().build().also {
                        it.setSurfaceProvider(previewView.surfaceProvider)
                    }
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                        .also { imageAnalysis ->
                            imageAnalysis.setAnalyzer(analysisExecutor) { proxy ->
                                try {
                                    val bmp = faceAuthManager.imageProxyToBitmap(proxy)
                                    if (bmp != null) {
                                        val prev = latestFrameRef.getAndSet(bmp)
                                        prev?.recycle()
                                    }
                                } finally {
                                    proxy.close()
                                }
                            }
                        }

                    provider.unbindAll()
                    provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_FRONT_CAMERA,
                        preview,
                        analysis
                    )
                    cameraError = null
                } catch (t: Throwable) {
                    cameraError = "CameraX error: ${t.javaClass.simpleName}: ${t.message ?: "unknown error"}"
                }
            }, mainExecutor)

            onDispose {
                runCatching { cameraProviderRef?.unbindAll() }
                latestFrameRef.getAndSet(null)?.recycle()
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            latestFrameRef.getAndSet(null)?.recycle()
            analysisExecutor.shutdownNow()
        }
    }

    Scaffold(
        containerColor = AmoledBlack,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "Enroll Face-ID",
                        color = OnAmoled,
                        fontWeight = FontWeight.Bold
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = AmoledBlack,
                    titleContentColor = OnAmoled,
                    navigationIconContentColor = OnAmoled
                ),
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("face_enroll_back_button")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 560.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(360.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(AmoledSurface)
                        .border(
                            width = 1.dp,
                            color = if (isEnrolledDone) FocusEmerald else AmoledOutlineSubtle,
                            shape = RoundedCornerShape(20.dp)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (hasCameraPermission && modelAvailable && cameraError == null) {
                        AndroidView(
                            factory = { previewView },
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("face_enroll_preview")
                        )
                    } else {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = Icons.Filled.CameraFront,
                                contentDescription = "Front camera",
                                tint = if (cameraError != null || !modelAvailable) FocusCoral else OnAmoledMuted,
                                modifier = Modifier.size(48.dp)
                            )
                            Spacer(Modifier.height(12.dp))
                            Text(
                                text = cameraError ?: statusMessage,
                                color = if (cameraError != null || !modelAvailable) FocusCoral else OnAmoledMuted,
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = AmoledSurface,
                    border = BorderStroke(0.75.dp, AmoledOutlineSubtle),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = cameraError ?: statusMessage,
                        color = when {
                            isEnrolledDone -> FocusEmerald
                            cameraError != null || !modelAvailable -> FocusCoral
                            else -> OnAmoled
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp)
                            .testTag("face_enroll_status_text")
                    )
                }

                Spacer(Modifier.height(18.dp))

                if (!hasCameraPermission) {
                    Button(
                        onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("face_enroll_grant_camera_button")
                    ) {
                        Text("Allow Camera Access")
                    }
                } else {
                    Button(
                        onClick = {
                            if (!modelAvailable) {
                                Toast.makeText(
                                    context,
                                    "Missing app/src/main/assets/mobilefacenet.tflite — rebuild via GitHub Actions.",
                                    Toast.LENGTH_LONG
                                ).show()
                                return@Button
                            }
                            val frame = latestFrameRef.getAndSet(null)
                            if (frame == null) {
                                statusMessage = "Waiting for camera frame, Hisham. Try again in a moment."
                                return@Button
                            }
                            scope.launch {
                                isCapturing = true
                                statusMessage = "Analyzing your face on-device, Hisham…"
                                val result = try {
                                    faceAuthManager.enrollOwnerFace(frame)
                                } finally {
                                    frame.recycle()
                                }
                                isCapturing = false
                                when (result) {
                                    is FaceAuthResult.Match -> {
                                        isEnrolledDone = true
                                        statusMessage = "Face enrolled, Hisham."
                                        container.speechManager.speakNativeOnly("Face enrolled, Hisham.")
                                        Toast.makeText(context, "Face enrolled, Hisham.", Toast.LENGTH_SHORT).show()
                                        onEnrolled()
                                    }
                                    is FaceAuthResult.NoFaceDetected -> {
                                        statusMessage = "No clear face detected. Move closer with good lighting, Hisham."
                                    }
                                    is FaceAuthResult.ModelMissing -> {
                                        statusMessage = "Missing app/src/main/assets/mobilefacenet.tflite — rebuild via GitHub Actions."
                                    }
                                    is FaceAuthResult.Error -> {
                                        statusMessage = result.message
                                    }
                                    else -> {
                                        statusMessage = "Couldn't enroll face right now, Hisham."
                                    }
                                }
                            }
                        },
                        enabled = !isCapturing && modelAvailable && cameraError == null,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = FocusEmerald,
                            contentColor = AmoledBlack
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("face_enroll_capture_button")
                    ) {
                        if (isCapturing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = AmoledBlack
                            )
                        } else {
                            Icon(
                                if (isEnrolledDone) Icons.Filled.CheckCircle else Icons.Filled.CameraFront,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(
                            when {
                                isCapturing -> "Enrolling…"
                                isEnrolledDone -> "Enrolled"
                                else -> "Capture & Enroll Face"
                            },
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                OutlinedButton(
                    onClick = onBack,
                    border = BorderStroke(0.75.dp, AmoledOutlineSubtle),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("face_enroll_cancel_button")
                ) {
                    Text("Back to Settings", color = OnAmoled)
                }
            }
        }
    }
}
