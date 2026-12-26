package io.cratebackup.app.ui.components

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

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
    val reducedMotion = rememberReducedMotionEnabled()
    var cameraError by remember { mutableStateOf<String?>(null) }
    val decodedOnce = remember { AtomicBoolean(false) }
    // 挂起即触发平滑淡入微缩放进场，减弱动效模式下首帧直接可见。
    var contentVisible by remember(reducedMotion) { mutableStateOf(reducedMotion) }
    LaunchedEffect(Unit) {
        contentVisible = true
    }

    val laserPos: Float
    val borderPulseAlpha: Float
    if (reducedMotion || cameraError != null) {
        laserPos = 0.5f
        borderPulseAlpha = 1f
    } else {
        val scanAnim = rememberInfiniteTransition(label = "qrLaser")
        val animatedLaserPos by scanAnim.animateFloat(
            initialValue = 0.08f,
            targetValue = 0.92f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1600, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "qrLaserY"
        )
        val animatedBorderPulse by scanAnim.animateFloat(
            initialValue = 0.72f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "qrFramePulse"
        )
        laserPos = animatedLaserPos
        borderPulseAlpha = animatedBorderPulse
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        AnimatedVisibility(
            visible = contentVisible,
            enter = MotionTokens.overlayFadeScaleEnter(reducedMotion),
            exit = MotionTokens.overlayFadeScaleExit(reducedMotion)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
            ) {
                AnimatedContent(
                    targetState = cameraError,
                    contentKey = { it == null },
                    transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                    modifier = Modifier.fillMaxSize(),
                    label = "qrScannerContent"
                ) { errorText ->
                    if (errorText == null) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            Camera2QrPreview(
                                context = context,
                                decodedOnce = decodedOnce,
                                onQrDecoded = onQrDecoded,
                                onError = { cameraError = it },
                                modifier = Modifier.fillMaxSize()
                            )

                            // 中央取景框、脉冲边框与动态激光扫描线。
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
                                        .border(
                                            width = 3.dp,
                                            color = CrateColors.TapeAmber.copy(alpha = borderPulseAlpha),
                                            shape = frameShape
                                        )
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
                    } else {
                        Box(modifier = Modifier.fillMaxSize()) {
                            Column(
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Text(
                                    text = errorText,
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
            }
        }
    }
}

/**
 * Camera2 预览与 YUV_420_888 帧实时 ZXing 解码视图组件。
 *
 * @param context Android 上下文。
 * @param decodedOnce 跨重组保持的一次性解码去重标记。
 * @param onQrDecoded 成功识别二维码原始文本时的回调。
 * @param onError 相机异常或权限受阻时的回调。
 * @param modifier 外部布局修饰符。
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
    // 使用 rememberUpdatedState 防止重组更新回调后控制器仍持有旧引用。
    val latestOnQrDecoded by rememberUpdatedState(onQrDecoded)
    val latestOnError by rememberUpdatedState(onError)
    val controller = remember(context, decodedOnce) {
        Camera2QrController(
            context = context,
            decodedOnce = decodedOnce,
            onQrDecoded = { latestOnQrDecoded(it) },
            onError = { latestOnError(it) }
        )
    }

    DisposableEffect(controller) {
        onDispose {
            controller.release()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            TextureView(ctx).apply {
                val previewView = this
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    /** 相机预览纹理可用后启动控制器，并按当前视图尺寸初始化方向变换。 */
                    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                        controller.start(surface, previewView)
                    }

                    /** 预览区域尺寸变化时重新计算居中裁切，避免画面旋转后横竖方向错置。 */
                    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                        controller.updateTransform(previewView)
                    }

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
 *
 * 所有跨线程共享的资源引用均通过 [stateLock] 串行保护，并在 [release] 后拒绝任何延迟到达的回调重建会话。
 *
 * @property context Android 上下文。
 * @property decodedOnce 识别去重原子标记。
 * @property onQrDecoded 解码成功回调（始终通过主线程派发）。
 * @property onError 错误反馈回调（始终通过主线程派发）。
 */
private class Camera2QrController(
    private val context: Context,
    private val decodedOnce: AtomicBoolean,
    private val onQrDecoded: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    /** 串行保护相机设备、会话、Surface 与后台线程状态的轻量锁。 */
    private val stateLock = Any()

    /** 是否已进入销毁流程；置为 `true` 后所有迟到的回调都会直接关闭资源并返回。 */
    @Volatile
    private var released = false

    @Volatile
    private var bgThread: HandlerThread? = null

    @Volatile
    private var bgHandler: Handler? = null

    @Volatile
    private var cameraDevice: CameraDevice? = null

    @Volatile
    private var captureSession: CameraCaptureSession? = null

    @Volatile
    private var imageReader: ImageReader? = null

    /** 由 [SurfaceTexture] 构建的预览输出层，必须在 [release] 中显式释放防止内存泄漏。 */
    @Volatile
    private var previewSurface: Surface? = null

    /** YUV 分析缓冲区宽度；预览变换据此保持宽高比例。 */
    private var previewWidth = 640

    /** YUV 分析缓冲区高度；预览变换据此保持宽高比例。 */
    private var previewHeight = 480

    /** 当前镜头的传感器安装角度，用于补偿显示旋转。 */
    private var sensorOrientation = 0

    /** 当前镜头朝向，用于计算前后摄像头的相对旋转方向。 */
    private var lensFacing = CameraCharacteristics.LENS_FACING_BACK
    private val reader = MultiFormatReader()
    private val mainHandler = Handler(context.mainLooper)

    /**
     * 安全地将错误消息投递至主线程；控制器已释放时直接忽略避免触发已销毁 UI。
     *
     * @param message 面向用户的中文错误说明。
     */
    private fun postError(message: String) {
        if (released) return
        mainHandler.post {
            if (!released) onError(message)
        }
    }

    /**
     * 启动后置（或首个可用）相机、配置竖屏适配预览并开启 640×480 YUV 帧实时解码。
     * 相机访问与会话配置在专用后台线程执行，失败时通过主线程回调报告；销毁纹理时由 [release] 结束资源。
     *
     * @param surfaceTexture Camera2 输出预览帧的纹理。
     * @param textureView 显示预览并承载方向与等比缩放变换的视图。
     */
    @SuppressLint("MissingPermission")
    fun start(surfaceTexture: SurfaceTexture, textureView: TextureView) {
        if (released) return
        runCatching {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = manager.cameraIdList.firstOrNull { id ->
                val facing = manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING)
                facing == CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull()

            if (cameraId == null) {
                postError("未检测到可用摄像头，请改用「从相册选择二维码」")
                return
            }

            val characteristics = manager.getCameraCharacteristics(cameraId)
            sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            lensFacing = characteristics.get(CameraCharacteristics.LENS_FACING)
                ?: CameraCharacteristics.LENS_FACING_BACK
            updateTransform(textureView)

            val thread = HandlerThread("CrateBackupQrCamera").apply { start() }
            val handler = Handler(thread.looper)

            val imgReader = ImageReader.newInstance(previewWidth, previewHeight, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ ir ->
                    if (released) return@setOnImageAvailableListener
                    // 销毁竞态下 ImageReader 可能已关闭，需单独捕获 IllegalStateException 避免后台线程崩溃。
                    val image = try {
                        ir.acquireLatestImage()
                    } catch (_: IllegalStateException) {
                        return@setOnImageAvailableListener
                    } ?: return@setOnImageAvailableListener
                    try {
                        if (!released && !decodedOnce.get()) {
                            decodeYuvPlane(image.planes[0], image.width, image.height)?.let { text ->
                                if (!released && decodedOnce.compareAndSet(false, true)) {
                                    mainHandler.post {
                                        if (!released) onQrDecoded(text)
                                    }
                                }
                            }
                        }
                    } finally {
                        runCatching { image.close() }
                    }
                }, handler)
            }

            surfaceTexture.setDefaultBufferSize(previewWidth, previewHeight)
            val createdSurface = Surface(surfaceTexture)

            val aborted = synchronized(stateLock) {
                if (released) {
                    true
                } else {
                    bgThread = thread
                    bgHandler = handler
                    imageReader = imgReader
                    previewSurface = createdSurface
                    false
                }
            }
            if (aborted) {
                runCatching { imgReader.close() }
                runCatching { createdSurface.release() }
                runCatching { thread.quitSafely() }
                return
            }

            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        var targetSurface: Surface? = null
                        var targetReader: ImageReader? = null
                        var targetHandler: Handler? = null
                        val shouldAbort = synchronized(stateLock) {
                            if (released) {
                                true
                            } else {
                                cameraDevice = camera
                                targetSurface = previewSurface
                                targetReader = imageReader
                                targetHandler = bgHandler
                                targetSurface == null || targetReader == null || targetHandler == null
                            }
                        }
                        val surface = targetSurface
                        val readerRef = targetReader
                        if (shouldAbort || surface == null || readerRef == null) {
                            runCatching { camera.close() }
                            return
                        }

                        runCatching {
                            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(surface)
                                addTarget(readerRef.surface)
                            }
                            @Suppress("DEPRECATION")
                            camera.createCaptureSession(
                                listOf(surface, readerRef.surface),
                                object : CameraCaptureSession.StateCallback() {
                                    override fun onConfigured(session: CameraCaptureSession) {
                                        val abortSession = synchronized(stateLock) {
                                            if (released) {
                                                true
                                            } else {
                                                captureSession = session
                                                false
                                            }
                                        }
                                        if (abortSession) {
                                            runCatching { session.close() }
                                            return
                                        }
                                        runCatching {
                                            session.setRepeatingRequest(req.build(), null, targetHandler)
                                        }.onFailure {
                                            postError("相机预览启动失败，请改用相册选图")
                                        }
                                    }

                                    override fun onConfigureFailed(session: CameraCaptureSession) {
                                        postError("相机预览配置失败，请改用相册选图")
                                    }
                                },
                                targetHandler
                            )
                        }.onFailure {
                            postError("相机启动失败：${it.message ?: "未知错误"}")
                        }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        synchronized(stateLock) {
                            if (cameraDevice === camera) cameraDevice = null
                        }
                        runCatching { camera.close() }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        synchronized(stateLock) {
                            if (cameraDevice === camera) cameraDevice = null
                        }
                        runCatching { camera.close() }
                        postError("相机打开失败（错误码 $error），请改用相册选图")
                    }
                },
                handler
            )
        }.onFailure { err ->
            postError("无法访问相机：${err.message ?: "请检查权限"}")
        }
    }

    /**
     * 根据传感器安装角度、镜头朝向和显示旋转更新居中裁切（center-crop）预览矩阵，
     * 保证画面在竖屏、横屏与非标准安装角度传感器设备上均不变形且方向正确。
     *
     * @param textureView 当前 Camera2 预览视图。
     */
    fun updateTransform(textureView: TextureView) {
        val viewWidth = textureView.width.toFloat()
        val viewHeight = textureView.height.toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) return

        val displayRotation = textureView.display?.rotation ?: Surface.ROTATION_0
        val displayRotationDegrees = displayRotation * 90
        val sign = if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) 1 else -1
        val relativeRotation = (sensorOrientation - displayRotationDegrees * sign + 360) % 360
        val isRotatedRelative = relativeRotation == 90 || relativeRotation == 270
        val isSensorPortrait = sensorOrientation == 90 || sensorOrientation == 270

        val contentWidth = if (isRotatedRelative) previewHeight.toFloat() else previewWidth.toFloat()
        val contentHeight = if (isRotatedRelative) previewWidth.toFloat() else previewHeight.toFloat()
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewWidth, viewHeight)
        val centerX = viewRect.centerX()
        val centerY = viewRect.centerY()

        if (displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270) {
            // 横屏下 TextureView 仍以默认方向映射缓冲，需先将缓冲矩形居中贴合后再等比放大并反向旋转。
            val bufferW = if (isSensorPortrait) previewHeight.toFloat() else previewWidth.toFloat()
            val bufferH = if (isSensorPortrait) previewWidth.toFloat() else previewHeight.toFloat()
            val bufferRect = RectF(0f, 0f, bufferW, bufferH)
            bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
            val scale = max(viewHeight / contentHeight, viewWidth / contentWidth)
            matrix.postScale(scale, scale, centerX, centerY)
            matrix.postRotate((90 * (displayRotation - 2)).toFloat(), centerX, centerY)
        } else {
            // 竖屏/倒置下基于相对旋转后的内容宽高计算标准 center-crop 缩放，避免拉伸畸变。
            val scale = max(viewWidth / contentWidth, viewHeight / contentHeight)
            val scaleX = (contentWidth * scale) / viewWidth
            val scaleY = (contentHeight * scale) / viewHeight
            matrix.setScale(scaleX, scaleY, centerX, centerY)
            if (displayRotation == Surface.ROTATION_180) {
                matrix.postRotate(180f, centerX, centerY)
            }
        }
        textureView.setTransform(matrix)
    }

    /**
     * 按 `rowStride` 与 `pixelStride` 逐行提取紧致亮度字节数组并执行 ZXing 二维码解码，
     * 避免部分设备行尾存在对齐填充时画面错位导致扫码失败。
     *
     * @param plane YUV_420_888 图像亮度平面（`planes[0]`）。
     * @param width 图像有效宽度（像素）。
     * @param height 图像有效高度（像素）。
     * @return 识别出的二维码文本；未命中或缓冲无效时返回 `null`。
     */
    private fun decodeYuvPlane(plane: Image.Plane, width: Int, height: Int): String? {
        val luminance = extractLuminanceBytes(plane, width, height) ?: return null
        return try {
            val source = PlanarYUVLuminanceSource(
                luminance,
                width,
                height,
                0,
                0,
                width,
                height,
                false
            )
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            runCatching { reader.decodeWithState(bitmap).text }.getOrNull()
        } finally {
            reader.reset()
        }
    }

    /**
     * 将可能带行填充或像素步长的亮度平面拷贝为紧致的 `width * height` 数组。
     *
     * @param plane Y 亮度平面。
     * @param width 帧有效宽度。
     * @param height 帧有效高度。
     * @return 紧致排列的亮度字节数组；若参数异常或缓冲越界返回 `null`。
     */
    private fun extractLuminanceBytes(plane: Image.Plane, width: Int, height: Int): ByteArray? {
        if (width <= 0 || height <= 0) return null
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (rowStride <= 0 || pixelStride <= 0) return null

        val buffer: ByteBuffer = plane.buffer.duplicate()
        val output = ByteArray(width * height)
        if (pixelStride == 1 && rowStride == width) {
            if (buffer.remaining() < output.size) return null
            buffer.get(output)
            return output
        }

        // 最后一行在 Android ImageReader 中通常省略行尾填充，按有效跨度校验可避免误丢末行。
        val minRowSpan = (width - 1) * pixelStride + 1
        val rowBuffer = ByteArray(minRowSpan)
        val limit = buffer.limit()
        var outOffset = 0
        for (row in 0 until height) {
            val rowStart = row * rowStride
            if (rowStart < 0 || rowStart + minRowSpan > limit) return null
            buffer.position(rowStart)
            buffer.get(rowBuffer, 0, minRowSpan)
            if (pixelStride == 1) {
                System.arraycopy(rowBuffer, 0, output, outOffset, width)
            } else {
                for (col in 0 until width) {
                    output[outOffset + col] = rowBuffer[col * pixelStride]
                }
            }
            outOffset += width
        }
        return output
    }

    /**
     * 在锁外幂等释放相机会话、设备、图像读取器、预览 Surface 与后台线程，防止锁重入死锁和资源泄漏。
     */
    fun release() {
        val session: CameraCaptureSession?
        val camera: CameraDevice?
        val imgReader: ImageReader?
        val surface: Surface?
        val thread: HandlerThread?
        synchronized(stateLock) {
            if (released) return
            released = true
            session = captureSession
            camera = cameraDevice
            imgReader = imageReader
            surface = previewSurface
            thread = bgThread
            captureSession = null
            cameraDevice = null
            imageReader = null
            previewSurface = null
            bgThread = null
            bgHandler = null
        }

        mainHandler.removeCallbacksAndMessages(null)
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        runCatching { camera?.close() }
        runCatching { imgReader?.close() }
        runCatching { surface?.release() }
        runCatching { thread?.quitSafely() }
    }
}
