package io.cratebackup.app.ui.components

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import io.cratebackup.app.ui.theme.CrateColors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 基于纯 Android Camera2 API 与 ZXing 的轻量级实时二维码扫描弹窗。
 *
 * 仅使用系统 `TextureView` + `ImageReader(YUV_420_888)` + 后台 `HandlerThread` 解码，
 * 无需额外引入 CameraX 依赖；识别成功后自动去重回调 [onQrDecoded] 并安全释放全部相机资源。
 * 若设备无可用摄像头或授权异常，优雅展示错误提示而不崩溃。
 *
 * @param onDismiss 关闭扫描弹窗回调。
 * @param onQrDecoded 成功识别二维码原始文本时的回调（在主线程或安全回调触发）。
 */
@Composable
fun QrCameraScannerDialog(
    onDismiss: () -> Unit,
    onQrDecoded: (String) -> Unit
) {
    val context = LocalContext.current
    var cameraError by remember { mutableStateOf<String?>(null) }
    val decodedOnce = remember { AtomicBoolean(false) }

    val scanAnim = rememberInfiniteTransition(label = "qrLaser")
    val laserPos by scanAnim.animateFloat(
        initialValue = 0.08f,
        targetValue = 0.92f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "qrLaserY"
    )

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            if (cameraError == null) {
                Camera2QrPreview(
                    context = context,
                    decodedOnce = decodedOnce,
                    onQrDecoded = onQrDecoded,
                    onError = { cameraError = it },
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = cameraError ?: "无法打开相机",
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White
                    )
                    CartoonButton(
                        text = "关闭",
                        containerColor = CrateColors.TapeAmber,
                        onClick = onDismiss
                    )
                }
            }

            // 顶部关闭按钮栏。
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "扫描配对二维码",
                    style = MaterialTheme.typography.titleLarge.copy(
                        color = Color.White,
                        fontWeight = FontWeight.Bold
                    )
                )
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "关闭扫码",
                        tint = Color.White
                    )
                }
            }

            // 中央取景框与动态激光扫描线。
            if (cameraError == null) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    val frameShape = RoundedCornerShape(22.dp)
                    Box(
                        modifier = Modifier
                            .size(240.dp)
                            .clip(frameShape)
                            .border(3.dp, CrateColors.TapeAmber, frameShape)
                            .drawWithContent {
                                drawContent()
                                val y = size.height * laserPos
                                drawLine(
                                    color = CrateColors.LaserCyan,
                                    start = Offset(16f, y),
                                    end = Offset(size.width - 16f, y),
                                    strokeWidth = 4f
                                )
                            }
                    )
                    Text(
                        text = "将另一台设备的配对二维码置于框内",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.92f)
                    )
                }
            }
        }
    }
}

/**
 * Camera2 预览与 YUV_420_888 帧实时 ZXing 解码视图组件。
 */
@SuppressLint("MissingPermission")
@Composable
private fun Camera2QrPreview(
    context: Context,
    decodedOnce: AtomicBoolean,
    onQrDecoded: (String) -> Unit,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val controller = remember { Camera2QrController(context, decodedOnce, onQrDecoded, onError) }

    DisposableEffect(Unit) {
        onDispose {
            controller.release()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            TextureView(ctx).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                        controller.start(surface)
                    }

                    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

                    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                        controller.release()
                        return true
                    }

                    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                }
            }
        }
    )
}

/**
 * Camera2 相机生命周期与后台线程 YUV 帧 ZXing 二维码解码控制器。
 */
private class Camera2QrController(
    private val context: Context,
    private val decodedOnce: AtomicBoolean,
    private val onQrDecoded: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private val reader = MultiFormatReader()
    private val mainHandler = Handler(context.mainLooper)

    /**
     * 启动后置（或首个可用）相机并开启 640×480 YUV 帧实时解码。
     */
    @SuppressLint("MissingPermission")
    fun start(surfaceTexture: SurfaceTexture) {
        runCatching {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = manager.cameraIdList.firstOrNull { id ->
                val facing = manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING)
                facing == CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull()

            if (cameraId == null) {
                mainHandler.post { onError("未检测到可用摄像头，请改用「从相册选择二维码」") }
                return
            }

            val thread = HandlerThread("CrateBackupQrCamera").apply { start() }
            val handler = Handler(thread.looper)
            bgThread = thread
            bgHandler = handler

            val imgReader = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ ir ->
                    val image = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        if (!decodedOnce.get()) {
                            decodeYuvPlane(image.planes[0].buffer, image.width, image.height)?.let { text ->
                                if (decodedOnce.compareAndSet(false, true)) {
                                    mainHandler.post { onQrDecoded(text) }
                                }
                            }
                        }
                    } finally {
                        image.close()
                    }
                }, handler)
            }
            imageReader = imgReader

            surfaceTexture.setDefaultBufferSize(640, 480)
            val previewSurface = Surface(surfaceTexture)

            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        cameraDevice = camera
                        runCatching {
                            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(previewSurface)
                                addTarget(imgReader.surface)
                            }
                            @Suppress("DEPRECATION")
                            camera.createCaptureSession(
                                listOf(previewSurface, imgReader.surface),
                                object : CameraCaptureSession.StateCallback() {
                                    override fun onConfigured(session: CameraCaptureSession) {
                                        captureSession = session
                                        runCatching {
                                            session.setRepeatingRequest(req.build(), null, handler)
                                        }
                                    }

                                    override fun onConfigureFailed(session: CameraCaptureSession) {
                                        mainHandler.post { onError("相机预览配置失败，请改用相册选图") }
                                    }
                                },
                                handler
                            )
                        }.onFailure {
                            mainHandler.post { onError("相机启动失败：${it.message ?: "未知错误"}") }
                        }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        mainHandler.post { onError("相机打开失败（错误码 $error），请改用相册选图") }
                    }
                },
                handler
            )
        }.onFailure { err ->
            mainHandler.post { onError("无法访问相机：${err.message ?: "请检查权限"}") }
        }
    }

    /**
     * 对 YUV 亮度平面执行 ZXing 二维码解码。
     */
    private fun decodeYuvPlane(yBuffer: java.nio.ByteBuffer, width: Int, height: Int): String? {
        return runCatching {
            val data = ByteArray(yBuffer.remaining())
            yBuffer.get(data)
            val source = PlanarYUVLuminanceSource(
                data,
                width,
                height,
                0,
                0,
                width,
                height,
                false
            )
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            reader.decodeWithState(bitmap).text
        }.getOrNull().also {
            reader.reset()
        }
    }

    /**
     * 安全关闭相机会话、设备、图像读取器与后台线程，避免资源泄漏。
     */
    fun release() {
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { bgThread?.quitSafely() }
        bgThread = null
        bgHandler = null
    }
}
