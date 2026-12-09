package dev.r1pilot.app.input

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import dev.r1pilot.app.data.SettingsStore

/**
 * Hardware input controller for Rabbit R1:
 * - Analog scroll wheel (`och1970_holl_key`: KEYCODE_DPAD_UP / KEYCODE_DPAD_DOWN, or rotary axis)
 * - Side PTT button (remapped from KEY_POWER -> KEYCODE_F1 WAKE via /data/system/devices/keylayout):
 *     * Hold (>220ms): Push-to-Talk voice dictation (no Android power modal!)
 *     * Single quick tap: Sleep screen cleanly (next press wakes via WAKE flag)
 *     * Double quick tap: Open rotating Camera Eye (180°)
 */
class R1InputController(
    private val store: SettingsStore,
    private val onScroll: (delta: Int) -> Unit,
    private val onPttDown: () -> Unit,
    private val onPttUp: () -> Unit,
    private val onSingleTapPtt: () -> Unit,
    private val onDoubleTapPtt: () -> Unit,
    private val onKeyCalibrated: (keyCode: Int) -> Unit,
) {
    companion object {
        private const val HOLD_THRESHOLD_MS = 220L
        private const val DOUBLE_TAP_WINDOW_MS = 320L
    }

    var calibrationMode: Boolean = false

    private val handler = Handler(Looper.getMainLooper())
    private var pttDown = false
    private var pttRecordingActive = false
    private var pttDownTimeMs = 0L
    private var lastShortTapUpMs = 0L
    private var lastScrollTimeMs = 0L

    private fun dispatchWheel(direction: Int) {
        val now = SystemClock.elapsedRealtime()
        val dt = now - lastScrollTimeMs
        lastScrollTimeMs = now
        // Rapid spin acceleration for high-sensitivity Rabbit R1 analog wheel
        val boost = when {
            dt < 90L -> 3
            dt < 180L -> 2
            else -> 1
        }
        onScroll(direction * boost)
    }

    private val startHoldRunnable = Runnable {
        if (pttDown && !pttRecordingActive) {
            pttRecordingActive = true
            onPttDown()
        }
    }

    private val singleTapRunnable = Runnable {
        if (!pttDown) {
            onSingleTapPtt()
        }
    }

    private fun isPttKey(keyCode: Int): Boolean {
        val custom = store.customPttKeyCode
        if (custom > 0 && keyCode == custom) return true
        return when (keyCode) {
            KeyEvent.KEYCODE_F1,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_ASSIST,
            KeyEvent.KEYCODE_VOICE_ASSIST,
            KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_CAMERA,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_BUTTON_A,
            260, 261, 262, 263, 264, 265 -> true
            else -> false
        }
    }

    fun handleKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (calibrationMode) {
            if (event.repeatCount == 0 && keyCode != KeyEvent.KEYCODE_BACK) {
                store.customPttKeyCode = keyCode
                calibrationMode = false
                onKeyCalibrated(keyCode)
                return true
            }
            return false
        }

        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                dispatchWheel(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                dispatchWheel(1)
                return true
            }
        }

        if (isPttKey(keyCode)) {
            if (!pttDown && event.repeatCount == 0) {
                pttDown = true
                pttRecordingActive = false
                pttDownTimeMs = SystemClock.elapsedRealtime()
                handler.removeCallbacks(singleTapRunnable)
                handler.postDelayed(startHoldRunnable, HOLD_THRESHOLD_MS)
            }
            return true
        }
        return false
    }

    fun handleKeyUp(keyCode: Int, @Suppress("UNUSED_PARAMETER") event: KeyEvent): Boolean {
        if (isPttKey(keyCode) && pttDown) {
            pttDown = false
            handler.removeCallbacks(startHoldRunnable)

            if (pttRecordingActive) {
                pttRecordingActive = false
                onPttUp()
                return true
            }

            val now = SystemClock.elapsedRealtime()
            val heldDuration = now - pttDownTimeMs
            if (heldDuration < HOLD_THRESHOLD_MS) {
                if ((now - lastShortTapUpMs) < DOUBLE_TAP_WINDOW_MS) {
                    lastShortTapUpMs = 0L
                    handler.removeCallbacks(singleTapRunnable)
                    onDoubleTapPtt()
                } else {
                    lastShortTapUpMs = now
                    handler.postDelayed(singleTapRunnable, DOUBLE_TAP_WINDOW_MS)
                }
            }
            return true
        }
        return false
    }

    fun handleGenericMotion(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL) {
            val isRotary = event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)
            val axis = if (isRotary) MotionEvent.AXIS_SCROLL else MotionEvent.AXIS_VSCROLL
            val delta = event.getAxisValue(axis)
            if (delta != 0f) {
                onScroll(if (delta > 0f) -1 else 1)
                return true
            }
        }
        return false
    }
}
