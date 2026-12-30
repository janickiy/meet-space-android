package com.meetspace.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun DeviceQrScanner(onLink: (String) -> Unit, error: (String) -> Unit) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(context.checkSelfPermission(Manifest.permission.CAMERA) ==
        android.content.pm.PackageManager.PERMISSION_GRANTED) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        granted = allowed
        if (!allowed) error("Для сканирования разрешите доступ к камере или покажите свой QR-код.")
    }
    LaunchedEffect(Unit) { if (!granted) permission.launch(Manifest.permission.CAMERA) }
    if (!granted) return
    val currentLink by rememberUpdatedState(onLink)
    val currentError by rememberUpdatedState(error)
    var texture by remember { mutableStateOf<TextureView?>(null) }
    AndroidView(factory = { TextureView(it).also { view -> texture = view } },
        modifier = Modifier.fillMaxWidth().aspectRatio(1f).heightIn(max = 360.dp))
    texture?.let { view ->
        LifecycleResumeEffect(view) {
            val scanner = LocalScanner(view, { currentLink(it) }, {
                currentError("Камера недоступна. Закройте другие приложения с камерой или покажите свой код.")
            })
            scanner.start()
            onPauseOrDispose { scanner.stop() }
        }
    }
    Text("Поместите QR-код MeetSpace в кадр. Видео обрабатывается только на этом устройстве.",
        style = MaterialTheme.typography.bodyMedium)
}

/** A single local luminance plane is decoded on a background thread. No frames are saved or uploaded. */
private class LocalScanner(private val view: TextureView, val found: (String) -> Unit, val error: () -> Unit) :
    TextureView.SurfaceTextureListener {
    private val worker = HandlerThread("MeetSpaceQR").apply { start() }
    private val background = Handler(worker.looper)
    private val main = Handler(Looper.getMainLooper())
    private val stopped = AtomicBoolean()
    private val completed = AtomicBoolean()
    private var device: CameraDevice? = null
    private var preview: Surface? = null
    private var reader: ImageReader? = null
    private var previous = 0L
    private val decoder = QRCodeReader()
    fun start() {
        view.surfaceTextureListener = this
        view.surfaceTexture?.let { open(it) }
    }
    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        view.surfaceTextureListener = null
        background.post {
            device?.close()
            reader?.close()
            preview?.release()
            worker.quitSafely()
        }
    }
    private fun finish(result: String? = null) {
        if (!completed.compareAndSet(false, true)) return
        main.post {
            if (!stopped.get()) {
                stop()
                if (result != null) found(result) else error()
            }
        }
    }
    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = open(surface)
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean { stop(); return true }
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

    @SuppressLint("MissingPermission")
    private fun open(texture: SurfaceTexture) {
        val manager = view.context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        background.post {
            try {
                if (stopped.get()) return@post
                val id = manager.cameraIdList.firstOrNull {
                    manager.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_BACK
                } ?: manager.cameraIdList.first()
                val characteristics = manager.getCameraCharacteristics(id)
                val config = characteristics[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP] ?: return@post finish()
                val sizes = config.getOutputSizes(SurfaceTexture::class.java).toSet()
                val size = config.getOutputSizes(ImageFormat.YUV_420_888)
                    .filter { it in sizes && it.width <= 1920 && it.height <= 1440 }
                    .minByOrNull { kotlin.math.abs(1280 - it.width) } ?: return@post finish()
                texture.setDefaultBufferSize(size.width, size.height)
                val surface = Surface(texture).also { preview = it }
                val frames = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).also { reader = it }
                frames.setOnImageAvailableListener({ source ->
                    if (!stopped.get()) try { source.acquireLatestImage()?.use { scan(it) } }
                    catch (_: Exception) { finish() }
                }, background)
                manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (stopped.get()) { camera.close(); return }
                        device = camera
                        try {
                            val outputs = listOf(surface, frames.surface)
                            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                outputs.forEach { addTarget(it) }
                                if (characteristics[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]?.contains(
                                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true)
                                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            }.build()
                            @Suppress("DEPRECATION")
                            camera.createCaptureSession(outputs, object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    if (stopped.get()) { session.close(); return }
                                    try { session.setRepeatingRequest(request, null, background) }
                                    catch (_: Exception) { finish() }
                                }
                                override fun onConfigureFailed(session: CameraCaptureSession) = finish()
                            }, background)
                        } catch (_: Exception) { finish() }
                    }
                    override fun onDisconnected(camera: CameraDevice) { camera.close(); finish() }
                    override fun onError(camera: CameraDevice, code: Int) { camera.close(); finish() }
                }, background)
            } catch (_: Exception) { finish() }
        }
    }
    private fun scan(image: Image) {
        if (completed.get() || image.timestamp - previous < 180_000_000L) return
        previous = image.timestamp
        val plane = image.planes[0]
        if (plane.pixelStride != 1) return
        val data = ByteArray(plane.buffer.remaining()).also { plane.buffer.get(it) }
        try {
            val source = PlanarYUVLuminanceSource(data, plane.rowStride, image.height, 0, 0, image.width, image.height, false)
            val read = decoder.decode(BinaryBitmap(HybridBinarizer(source)))
            finish(read.text)
        } catch (_: ReaderException) { /* Continue with the next frame. */ }
        finally { decoder.reset(); data.fill(0) }
    }
}
