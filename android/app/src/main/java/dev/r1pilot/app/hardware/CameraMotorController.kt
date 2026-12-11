package dev.r1pilot.app.hardware

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Controls the Rabbit R1's rotating camera eye (MS35774 stepper motor + Camera2 preview)
 * and provides high-reliability offline ZXing QR scanning + JPEG photo capture with zero GMS.
 */
class CameraMotorController(private val context: Context) {

    companion object {
        private const val MOTOR_SYSFS = "/sys/devices/platform/step_motor_ms35774/orientation"
        const val ANGLE_FRONT = 0
        const val ANGLE_STOWED = 90
        const val ANGLE_REAR = 180
    }

    private var currentAngle: Int = ANGLE_STOWED
    fun getAngle(): Int = currentAngle

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeTextureView: TextureView? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    @Volatile
    private var qrRunning = false
    @Volatile
    private var qrCallbackRef: ((String) -> Boolean)? = null
    @Volatile
    private var qrTickCallbackRef: (() -> Unit)? = null
    @Volatile
    private var qrBusy = false

    private val qrReader = QRCodeReader()
    private val qrHints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to java.lang.Boolean.TRUE,
        DecodeHintType.CHARACTER_SET to "UTF-8",
    )

    private val qrLoopRunnable = object : Runnable {
        override fun run() {
            if (!qrRunning) return
            val callback = qrCallbackRef ?: return
            val tv = activeTextureView ?: return
            if (!qrBusy && tv.isAvailable && tv.width > 0 && tv.height > 0) {
                // Capture TextureView bitmap safely on the UI thread, then decode on bgHandler
                val rawBmp = runCatching { tv.getBitmap(640, 640) }.getOrNull()
                if (rawBmp != null) {
                    qrBusy = true
                    qrTickCallbackRef?.invoke()
                    val handler = bgHandler
                    val queued = handler?.post {
                        val decoded = try {
                            decodeQrFromBitmap(rawBmp)
                        } finally {
                            rawBmp.recycle()
                            qrBusy = false
                        }
                        if (decoded != null) mainHandler.post {
                            if (qrRunning && qrCallbackRef === callback && callback(decoded)) {
                                qrRunning = false
                                mainHandler.removeCallbacks(this)
                            }
                        }
                    }
                    if (queued != true) {
                        rawBmp.recycle()
                        qrBusy = false
                    }
                }
            }
            if (qrRunning) {
                mainHandler.postDelayed(this, 320L)
            }
        }
    }

    fun rotateMotor(angle: Int) {
        currentAngle = angle
        activeTextureView?.post { applyOrientationTransform(activeTextureView) }
        Thread {
            try {
                val node = File(MOTOR_SYSFS)
                if (node.exists() && node.canWrite()) {
                    node.writeText(angle.toString())
                    return@Thread
                }
                Runtime.getRuntime().exec(arrayOf("su", "-c", "echo $angle > $MOTOR_SYSFS"))
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun applyOrientationTransform(tv: TextureView?) {
        if (tv == null || tv.width <= 0 || tv.height <= 0) return
        val matrix = Matrix()
        val cx = tv.width / 2f
        val cy = tv.height / 2f
        if (currentAngle == ANGLE_FRONT) {
            matrix.postRotate(180f, cx, cy)
            matrix.postScale(-1f, 1f, cx, cy)
        }
        tv.setTransform(matrix)
    }

    fun flipFrontRear(): Int {
        val next = if (currentAngle == ANGLE_REAR) ANGLE_FRONT else ANGLE_REAR
        rotateMotor(next)
        return next
    }

    fun stow() {
        if (currentAngle == ANGLE_STOWED) return
        rotateMotor(ANGLE_STOWED)
    }

    /** Switch QR scanning on/off without tearing down the live Camera2 session (prevents MTK HAL races). */
    fun setQrScanning(
        qrCallback: ((String) -> Boolean)?,
        onScanTick: (() -> Unit)? = null,
    ) {
        mainHandler.removeCallbacks(qrLoopRunnable)
        qrCallbackRef = qrCallback
        qrTickCallbackRef = onScanTick
        if (qrCallback != null) {
            qrRunning = true
            mainHandler.postDelayed(qrLoopRunnable, 350L)
        } else {
            qrRunning = false
        }
    }

    @SuppressLint("MissingPermission")
    fun startPreview(
        textureView: TextureView,
        angle: Int = ANGLE_REAR,
        qrCallback: ((String) -> Boolean)? = null,
        onScanTick: (() -> Unit)? = null,
    ) {
        activeTextureView = textureView
        if (currentAngle != angle) {
            rotateMotor(angle)
        } else {
            textureView.post { applyOrientationTransform(textureView) }
        }

        // Reuse already-open camera session seamlessly when switching PHOTO <-> WEBCAM <-> QR!
        if (cameraDevice != null && captureSession != null && textureView.isAvailable) {
            setQrScanning(qrCallback, onScanTick)
            return
        }

        stopPreview(stowCamera = false)
        activeTextureView = textureView
        qrCallbackRef = qrCallback
        qrTickCallbackRef = onScanTick

        bgThread = HandlerThread("R1CamThread").also { it.start() }
        bgHandler = Handler(bgThread!!.looper)

        val openNow = {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = manager.cameraIdList.firstOrNull()
            if (cameraId != null) {
                try {
                    manager.openCamera(
                        cameraId,
                        object : CameraDevice.StateCallback() {
                            override fun onOpened(camera: CameraDevice) {
                                cameraDevice = camera
                                beginPreviewSession(camera, textureView)
                            }

                            override fun onDisconnected(camera: CameraDevice) {
                                camera.close()
                                cameraDevice = null
                            }

                            override fun onError(camera: CameraDevice, error: Int) {
                                camera.close()
                                cameraDevice = null
                            }
                        },
                        bgHandler
                    )
                } catch (_: Exception) {
                }
            }
        }

        if (textureView.isAvailable) {
            // Brief 120ms guard if a previous close just ran on MTK HAL
            mainHandler.postDelayed({ openNow() }, 120L)
        } else {
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    openNow()
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun beginPreviewSession(
        camera: CameraDevice,
        textureView: TextureView,
    ) {
        val surfaceTexture = textureView.surfaceTexture ?: return
        surfaceTexture.setDefaultBufferSize(960, 720)
        val surface = Surface(surfaceTexture)
        val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(surface)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        }
        try {
            camera.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        try {
                            session.setRepeatingRequest(reqBuilder.build(), null, bgHandler)
                            if (qrCallbackRef != null) {
                                qrRunning = true
                                mainHandler.postDelayed(qrLoopRunnable, 350L)
                            }
                        } catch (_: Exception) {
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) = Unit
                },
                bgHandler
            )
        } catch (_: Exception) {
        }
    }

    private fun decodeQrFromBitmap(bitmap: Bitmap): String? {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return null
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val source = RGBLuminanceSource(w, h, pixels)

        // 1. Try HybridBinarizer (best for uneven lighting / screens)
        try {
            qrReader.reset()
            return qrReader.decode(BinaryBitmap(HybridBinarizer(source)), qrHints).text
        } catch (_: Exception) {
        }
        // 2. Fallback: GlobalHistogramBinarizer (often succeeds on high-contrast backlit displays)
        try {
            qrReader.reset()
            return qrReader.decode(BinaryBitmap(GlobalHistogramBinarizer(source)), qrHints).text
        } catch (_: Exception) {
        }
        return null
    }

    fun captureSnapshotJpeg(textureView: TextureView): ByteArray? {
        val rawBmp = textureView.bitmap ?: return null
        val finalBmp = if (currentAngle == ANGLE_FRONT) {
            val m = Matrix().apply { postRotate(180f) }
            Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, m, true).also {
                rawBmp.recycle()
            }
        } else {
            rawBmp
        }
        val out = ByteArrayOutputStream()
        finalBmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
        finalBmp.recycle()
        return out.toByteArray()
    }

    fun stopPreview(stowCamera: Boolean = true) {
        mainHandler.removeCallbacks(qrLoopRunnable)
        qrRunning = false
        qrCallbackRef = null
        qrTickCallbackRef = null
        activeTextureView = null
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null
        bgThread?.quitSafely()
        bgThread = null
        bgHandler = null
        if (stowCamera) {
            stow()
        }
    }
}
