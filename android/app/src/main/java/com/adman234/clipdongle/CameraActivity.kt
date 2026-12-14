package com.adman234.clipdongle

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

/**
 * Camera fallback for PC -> phone: photograph the PC's screen, read the text
 * with on-device OCR, then copy it or send it to Claude. Works on any PC, even
 * one that blocks USB drives.
 */
class CameraActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { AppTheme { Surface(Modifier.fillMaxSize()) { CameraScreen(onDone = { finish() }) } } }
    }
}

@Composable
private fun CameraScreen(onDone: () -> Unit) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) ask.launch(Manifest.permission.CAMERA) }

    var text by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("Point at the text on the PC screen, then Capture.") }
    val controller = remember {
        LifecycleCameraController(ctx).apply { setEnabledUseCases(CameraController.IMAGE_CAPTURE) }
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val result = text
        if (result == null) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (granted) {
                    AndroidView(
                        factory = { c ->
                            PreviewView(c).also {
                                it.controller = controller
                                controller.bindToLifecycle(owner)
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text("Camera permission is needed for this.")
                }
            }
            Text(note)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = granted && !busy, onClick = {
                    busy = true
                    note = "Reading…"
                    controller.takePicture(
                        ContextCompat.getMainExecutor(ctx),
                        object : ImageCapture.OnImageCapturedCallback() {
                            override fun onCaptureSuccess(image: ImageProxy) {
                                val rotation = image.imageInfo.rotationDegrees
                                val bmp: Bitmap = image.toBitmap()
                                image.close()
                                scope.launch {
                                    val found = Converter.ocr(bmp, rotation)
                                    busy = false
                                    if (found.isNullOrBlank()) {
                                        note = "No text found. Get closer and hold steady."
                                    } else {
                                        // Camera off while the result shows; it comes back on Retake.
                                        controller.unbind()
                                        text = found
                                    }
                                }
                            }

                            override fun onError(exception: ImageCaptureException) {
                                busy = false
                                note = "Capture failed: ${exception.message}"
                            }
                        },
                    )
                }) { Text("Capture") }
                OutlinedButton(onClick = onDone) { Text("Cancel") }
            }
        } else {
            Text("Edit if needed, then copy it or send it on.")
            OutlinedTextField(
                value = result,
                onValueChange = { text = it },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val p = Prefs(ctx)
                    Clip.copy(ctx, "From PC screen", result, p.receivedSensitive, p.clearClipSeconds)
                    onDone()
                }) { Text("Copy") }
                if (Prefs(ctx).showClaude) {
                    OutlinedButton(onClick = {
                        Share.start(ctx, Share.toClaude(ctx, Share.text(result)))
                        onDone()
                    }) { Text("Send to Claude") }
                }
                OutlinedButton(onClick = { text = null; note = "Point at the text, then Capture." }) { Text("Retake") }
            }
        }
    }
}
