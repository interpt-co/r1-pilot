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
import android.view.Surface
import android.view.TextureView
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Controls the Rabbit R1's rotating camera eye (MS35774 stepper motor + Camera2 preview)
 * and provides offline ZXing QR scanning + JPEG photo capture with zero Google Play Services.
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
    private var activeTextureView: TextureView? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var qrRunning = false
    private val qrReader = MultiFormatReader()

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
                // Fallback via su if running on rooted minimal AOSP/LineageOS
                Runtime.getRuntime().exec(arrayOf("su", "-c", "echo $angle > $MOTOR_SYSFS"))
            } catch (_: Exception) {
                // Non-fatal on emulators or non-rooted generic devices
            }
        }.start()
    }

    private fun applyOrientationTransform(tv: TextureView?) {
        if (tv == null || tv.width <= 0 || tv.height <= 0) return
        val matrix = Matrix()
        val cx = tv.width / 2f
        val cy = tv.height / 2f
        if (currentAngle == ANGLE_FRONT) {
            // Single physical sensor flips 180° when motor swivels to front-facing (0°);
            // rotate 180° + mirror horizontally for upright natural selfie preview.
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

    @SuppressLint("MissingPermission")
    fun startPreview(
        textureView: TextureView,
        angle: Int = ANGLE_REAR,
        qrCallback: ((String) -> Unit)? = null,
    ) {
        stopPreview(stowCamera = false)
        activeTextureView = textureView
        rotateMotor(angle)
        textureView.post { applyOrientationTransform(textureView) }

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
                                beginPreviewSession(camera, textureView, qrCallback)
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
            openNow()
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
        qrCallback: ((String) -> Unit)?,
    ) {
        val surfaceTexture = textureView.surfaceTexture ?: return
        surfaceTexture.setDefaultBufferSize(640, 480)
        val surface = Surface(surfaceTexture)
        val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(surface)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
        try {
            camera.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        try {
                            session.setRepeatingRequest(reqBuilder.build(), null, bgHandler)
                            if (qrCallback != null) {
                                startQrLoop(textureView, qrCallback)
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

    private fun startQrLoop(textureView: TextureView, onDecoded: (String) -> Unit) {
        qrRunning = true
        val handler = bgHandler ?: return
        val task = object : Runnable {
            override fun run() {
                if (!qrRunning) return
                val bmp = textureView.bitmap
                if (bmp != null) {
                    val decoded = decodeQrFromBitmap(bmp)
                    bmp.recycle()
                    if (decoded != null) {
                        qrRunning = false
                        onDecoded(decoded)
                        return
                    }
                }
                handler.postDelayed(this, 450L)
            }
        }
        handler.postDelayed(task, 500L)
    }

    private fun decodeQrFromBitmap(bitmap: Bitmap): String? {
        return try {
            val w = bitmap.width
            val h = bitmap.height
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            val source = RGBLuminanceSource(w, h, pixels)
            val binary = BinaryBitmap(HybridBinarizer(source))
            qrReader.decode(binary).text
        } catch (_: Exception) {
            null
        }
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
        activeTextureView = null
        qrRunning = false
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
