package dev.r1pilot.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import dev.r1pilot.app.data.SettingsStore
import dev.r1pilot.app.hardware.AudioReplyPlayer
import dev.r1pilot.app.hardware.CameraMotorController
import dev.r1pilot.app.hardware.PowerManagerHelper
import dev.r1pilot.app.hardware.VoiceRecorder
import dev.r1pilot.app.input.R1InputController
import dev.r1pilot.app.net.AgentSummary
import dev.r1pilot.app.net.BridgeClient
import dev.r1pilot.app.net.MediaAttachment
import dev.r1pilot.app.net.ProtocolParser
import dev.r1pilot.app.ui.AgentListAdapter
import dev.r1pilot.app.ui.TranscriptAdapter
import dev.r1pilot.app.ui.VuMeterView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Rabbit R1 Home Launcher & Agent Remote Control.
 *
 * Designed specifically for the 2.88" 480x640 screen, side PTT button, analog scroll wheel,
 * rotating MS35774 camera eye, mic, speaker, and 4G LTE Nano-SIM with all-day battery life.
 */
class MainActivity : AppCompatActivity() {

    private enum class ScreenMode { AGENTS, DETAIL, SETTINGS, CAMERA }
    private enum class CameraPurpose { QR_PAIR, ATTACH_PHOTO }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var store: SettingsStore
    private lateinit var bridge: BridgeClient
    private lateinit var inputController: R1InputController
    private lateinit var cameraController: CameraMotorController
    private lateinit var voiceRecorder: VoiceRecorder
    private lateinit var audioPlayer: AudioReplyPlayer
    private lateinit var powerHelper: PowerManagerHelper

    private lateinit var agentAdapter: AgentListAdapter
    private lateinit var transcriptAdapter: TranscriptAdapter

    // Views
    private lateinit var statusDot: View
    private lateinit var txtNetwork: TextView
    private lateinit var txtHeaderTitle: TextView
    private lateinit var txtBattery: TextView
    private lateinit var viewAgents: View
    private lateinit var viewDetail: View
    private lateinit var viewSettings: ScrollView
    private lateinit var viewCamera: View
    private lateinit var viewPttHud: View
    private lateinit var recyclerAgents: RecyclerView
    private lateinit var recyclerMessages: RecyclerView
    private lateinit var txtEmptyAgents: TextView
    private lateinit var cardApproval: View
    private lateinit var txtApprovalTitle: TextView
    private lateinit var txtApprovalDetail: TextView
    private lateinit var txtBridgeUrl: TextView
    private lateinit var btnPowerProfile: TextView
    private lateinit var btnTtsToggle: TextView
    private lateinit var txtBrightnessVal: TextView
    private lateinit var seekBrightness: SeekBar
    private lateinit var txtVolPct: TextView
    private lateinit var seekVolume: SeekBar
    private lateinit var txtTimeoutVal: TextView
    private lateinit var seekTimeout: SeekBar
    private lateinit var txtFontSizeVal: TextView
    private lateinit var seekFontSize: SeekBar
    private lateinit var btnCalibratePtt: TextView
    private lateinit var cameraTexture: TextureView
    private lateinit var txtCameraBanner: TextView
    private lateinit var vuMeter: VuMeterView
    private lateinit var txtPttTarget: TextView
    private lateinit var txtPttStatus: TextView
    private lateinit var txtPttSub: TextView
    private lateinit var btnAttachCam: TextView
    private lateinit var bannerRunning: View
    private lateinit var txtActivityIcon: TextView
    private lateinit var txtRunningCommand: TextView
    private lateinit var txtActivityChevron: TextView
    private lateinit var scrollActivityDrawer: ScrollView
    private lateinit var activityDrawerList: LinearLayout
    private lateinit var barAttachedPhoto: View
    private lateinit var imgAttachedThumb: ImageView
    private lateinit var viewMediaLightbox: View
    private lateinit var imgLightbox: ImageView
    private lateinit var videoLightbox: VideoView
    private lateinit var txtLightboxTitle: TextView
    private lateinit var viewCommandOutput: View
    private lateinit var scrollCmdOutput: ScrollView
    private lateinit var txtCmdOutputTitle: TextView
    private lateinit var txtCmdOutputMeta: TextView
    private lateinit var txtCmdOutputBody: TextView

    private var screenMode = ScreenMode.AGENTS
    private var cameraPurpose = CameraPurpose.QR_PAIR
    private var activeAgent: AgentSummary? = null
    private var activityExpanded = false
    private var isActivityForeground = false
    private var pendingPhotoJpeg: ByteArray? = null
    private var wsConnected = false
    private val wsReconnectRunnable = Runnable {
        if (isActivityForeground && store.isPaired() && !wsConnected) {
            connectLiveSocket()
        }
    }
    private var pttStartMs = 0L
    private var dialogShowing = false
    private val pttStageRunnable = Runnable {
        if (viewPttHud.visibility == View.VISIBLE && pttStartMs == 0L) {
            txtPttStatus.text = "SENDING TO AGENT..."
            txtPttSub.text = "Waiting for reply over ${powerHelper.transportLabel()}..."
        }
    }
    private val pttTimerRunnable = object : Runnable {
        override fun run() {
            if (viewPttHud.visibility == View.VISIBLE && pttStartMs > 0L) {
                val secs = ((System.currentTimeMillis() - pttStartMs) / 1000L).toInt()
                val mm = secs / 60
                val ss = secs % 60
                val blink = if ((secs % 2) == 0) "●" else "○"
                txtPttStatus.text = String.format("%s REC  %02d:%02d", blink, mm, ss)
                mainHandler.postDelayed(this, 350L)
            }
        }
    }
    private val sleepDisconnectRunnable = Runnable { bridge.disconnectWebSocket() }
    private val runningPollRunnable = object : Runnable {
        override fun run() {
            val cur = activeAgent
            if (isActivityForeground && screenMode == ScreenMode.DETAIL && cur != null) {
                refreshAgents()
                loadMessages(cur.id, autoScroll = false)
                val delayMs = if (cur.status == "running") 2000L else 4500L
                mainHandler.postDelayed(this, delayMs)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        enableImmersiveFullscreen()

        store = SettingsStore(this)
        bridge = BridgeClient(store)
        cameraController = CameraMotorController(this)
        voiceRecorder = VoiceRecorder()
        audioPlayer = AudioReplyPlayer(this)
        powerHelper = PowerManagerHelper(this)

        bindViews()
        setupLists()
        setupInputController()
        setupButtons()
        applyDisplayPreferences()
        applyDedicatedR1SystemTweaksOnce()
        requestRuntimePermissions()

        if (!store.isPaired()) {
            showScreen(ScreenMode.SETTINGS)
        } else {
            showScreen(ScreenMode.AGENTS)
        }
    }

    private fun bindViews() {
        statusDot = findViewById(R.id.statusDot)
        txtNetwork = findViewById(R.id.txtNetwork)
        txtHeaderTitle = findViewById(R.id.txtHeaderTitle)
        txtBattery = findViewById(R.id.txtBattery)
        viewAgents = findViewById(R.id.viewAgents)
        viewDetail = findViewById(R.id.viewDetail)
        viewSettings = findViewById(R.id.viewSettings)
        viewCamera = findViewById(R.id.viewCamera)
        viewPttHud = findViewById(R.id.viewPttHud)
        recyclerAgents = findViewById(R.id.recyclerAgents)
        recyclerMessages = findViewById(R.id.recyclerMessages)
        txtEmptyAgents = findViewById(R.id.txtEmptyAgents)
        cardApproval = findViewById(R.id.cardApproval)
        txtApprovalTitle = findViewById(R.id.txtApprovalTitle)
        txtApprovalDetail = findViewById(R.id.txtApprovalDetail)
        txtBridgeUrl = findViewById(R.id.txtBridgeUrl)
        btnPowerProfile = findViewById(R.id.btnPowerProfile)
        btnTtsToggle = findViewById(R.id.btnTtsToggle)
        txtBrightnessVal = findViewById(R.id.txtBrightnessVal)
        seekBrightness = findViewById(R.id.seekBrightness)
        txtVolPct = findViewById(R.id.txtVolPct)
        seekVolume = findViewById(R.id.seekVolume)
        txtTimeoutVal = findViewById(R.id.txtTimeoutVal)
        seekTimeout = findViewById(R.id.seekTimeout)
        txtFontSizeVal = findViewById(R.id.txtFontSizeVal)
        seekFontSize = findViewById(R.id.seekFontSize)
        btnCalibratePtt = findViewById(R.id.btnCalibratePtt)
        cameraTexture = findViewById(R.id.cameraTexture)
        txtCameraBanner = findViewById(R.id.txtCameraBanner)
        vuMeter = findViewById(R.id.vuMeter)
        txtPttTarget = findViewById(R.id.txtPttTarget)
        txtPttStatus = findViewById(R.id.txtPttStatus)
        txtPttSub = findViewById(R.id.txtPttSub)
        btnAttachCam = findViewById(R.id.btnAttachCam)
        bannerRunning = findViewById(R.id.bannerRunning)
        txtActivityIcon = findViewById(R.id.txtActivityIcon)
        txtRunningCommand = findViewById(R.id.txtRunningCommand)
        txtActivityChevron = findViewById(R.id.txtActivityChevron)
        scrollActivityDrawer = findViewById(R.id.scrollActivityDrawer)
        activityDrawerList = findViewById(R.id.activityDrawerList)
        barAttachedPhoto = findViewById(R.id.barAttachedPhoto)
        imgAttachedThumb = findViewById(R.id.imgAttachedThumb)
        viewMediaLightbox = findViewById(R.id.viewMediaLightbox)
        imgLightbox = findViewById(R.id.imgLightbox)
        videoLightbox = findViewById(R.id.videoLightbox)
        txtLightboxTitle = findViewById(R.id.txtLightboxTitle)
        viewCommandOutput = findViewById(R.id.viewCommandOutput)
        scrollCmdOutput = findViewById(R.id.scrollCmdOutput)
        txtCmdOutputTitle = findViewById(R.id.txtCmdOutputTitle)
        txtCmdOutputMeta = findViewById(R.id.txtCmdOutputMeta)
        txtCmdOutputBody = findViewById(R.id.txtCmdOutputBody)
    }

    private fun setupLists() {
        agentAdapter = AgentListAdapter { agent, _ -> openAgentDetail(agent) }
        recyclerAgents.layoutManager = LinearLayoutManager(this)
        recyclerAgents.itemAnimator = null // Zero animation overhead on Cortex-A53
        recyclerAgents.adapter = agentAdapter

        transcriptAdapter = TranscriptAdapter(
            bridge = bridge,
            scope = scope,
            onMediaTap = { att -> openMediaAttachment(att) },
            onCommandTap = { title, detail, output -> openCommandOutput(title, detail, output) },
        )
        recyclerMessages.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        recyclerMessages.itemAnimator = null
        recyclerMessages.adapter = transcriptAdapter
    }

    private fun setupInputController() {
        inputController = R1InputController(
            store = store,
            onScroll = { delta -> handleWheelScroll(delta) },
            onPttDown = { startPttCapture() },
            onPttUp = { finishPttCapture() },
            onSingleTapPtt = { sleepScreenCleanly() },
            onDoubleTapPtt = { openCamera(CameraPurpose.ATTACH_PHOTO) },
            onKeyCalibrated = { keyCode ->
                refreshSettingsLabels()
                Toast.makeText(this, "PTT bound to key $keyCode", Toast.LENGTH_SHORT).show()
            },
        )
    }

    private fun sleepScreenCleanly() {
        Thread {
            runCatching { Runtime.getRuntime().exec(arrayOf("su", "-c", "input keyevent 223")) }
        }.start()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupButtons() {
        findViewById<View>(R.id.btnBack).setOnClickListener {
            activeAgent = null
            activityExpanded = false
            viewCommandOutput.visibility = View.GONE
            mainHandler.removeCallbacks(runningPollRunnable)
            showScreen(ScreenMode.AGENTS)
        }
        findViewById<View>(R.id.btnCloseCmdOutput).setOnClickListener {
            viewCommandOutput.visibility = View.GONE
        }
        findViewById<View>(R.id.barActivityToggle).setOnClickListener {
            activityExpanded = !activityExpanded
            scrollActivityDrawer.visibility = if (activityExpanded) View.VISIBLE else View.GONE
            txtActivityChevron.text = if (activityExpanded) "▴" else "▾"
        }
        findViewById<View>(R.id.btnOpenSettings).setOnClickListener {
            showScreen(if (screenMode == ScreenMode.SETTINGS) ScreenMode.AGENTS else ScreenMode.SETTINGS)
        }
        findViewById<View>(R.id.btnQuickCam).setOnClickListener {
            openCamera(CameraPurpose.ATTACH_PHOTO)
        }
        btnAttachCam.setOnClickListener {
            openCamera(CameraPurpose.ATTACH_PHOTO)
        }
        findViewById<View>(R.id.btnStopAgent).setOnClickListener {
            val agent = activeAgent ?: return@setOnClickListener
            scope.launch {
                runCatching { bridge.cancelAgent(agent.id) }
                refreshAgents()
            }
        }
        findViewById<View>(R.id.btnApprove).setOnClickListener { resolveCurrentApproval(true) }
        findViewById<View>(R.id.btnDeny).setOnClickListener { resolveCurrentApproval(false) }

        findViewById<View>(R.id.btnScanQr).setOnClickListener { openCamera(CameraPurpose.QR_PAIR) }
        findViewById<View>(R.id.btnManualPair).setOnClickListener { showManualPairDialog() }
        btnPowerProfile.setOnClickListener {
            store.powerProfile = store.powerProfile.next()
            bridge.rebuildForPowerProfile()
            refreshSettingsLabels()
        }
        btnTtsToggle.setOnClickListener {
            store.ttsEnabled = !store.ttsEnabled
            refreshSettingsLabels()
        }
        setupHardwareSliders()
        findViewById<View>(R.id.btnCamFront).setOnClickListener {
            cameraController.rotateMotor(CameraMotorController.ANGLE_FRONT)
        }
        findViewById<View>(R.id.btnCamStow).setOnClickListener {
            cameraController.stow()
        }
        findViewById<View>(R.id.btnCamRear).setOnClickListener {
            cameraController.rotateMotor(CameraMotorController.ANGLE_REAR)
        }
        btnCalibratePtt.setOnClickListener {
            inputController.calibrationMode = true
            btnCalibratePtt.text = "PRESS R1 SIDE BUTTON..."
        }
        findViewById<View>(R.id.btnWifiSettings).setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
        }
        findViewById<View>(R.id.btnSimSettings).setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)) }
                .onFailure { runCatching { startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) } }
        }
        findViewById<View>(R.id.btnRebootR1).setOnClickListener {
            Thread { runCatching { Runtime.getRuntime().exec(arrayOf("su", "-c", "reboot")) } }.start()
        }
        findViewById<View>(R.id.btnPowerOffR1).setOnClickListener {
            Thread { runCatching { Runtime.getRuntime().exec(arrayOf("su", "-c", "reboot -p")) } }.start()
        }
        findViewById<View>(R.id.btnCloseSettings).setOnClickListener {
            inputController.calibrationMode = false
            showScreen(ScreenMode.AGENTS)
            if (store.isPaired()) wakeNetworkAndSync()
        }

        // Camera overlay buttons
        findViewById<View>(R.id.btnCamCancel).setOnClickListener { closeCamera() }
        findViewById<View>(R.id.btnCamFlip).setOnClickListener { cameraController.flipFrontRear() }
        findViewById<View>(R.id.btnCamSnap).setOnClickListener {
            val jpeg = cameraController.captureSnapshotJpeg(cameraTexture)
            if (jpeg != null) {
                setPendingPhoto(jpeg)
                Toast.makeText(this, "Photo attached · Hold PTT or tap SEND", Toast.LENGTH_SHORT).show()
            }
            closeCamera()
        }

        findViewById<View>(R.id.btnClearPhoto).setOnClickListener {
            setPendingPhoto(null)
        }
        findViewById<View>(R.id.btnSendPhotoNow).setOnClickListener {
            sendPendingPhotoDirectly()
        }
        findViewById<View>(R.id.btnCloseLightbox).setOnClickListener {
            closeMediaLightbox()
        }
        imgLightbox.setOnClickListener { closeMediaLightbox() }

        // On-screen touch PTT pad (mirrors the physical side PTT button)
        findViewById<View>(R.id.btnTouchPtt).setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startPttCapture()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    finishPttCapture()
                    true
                }
                else -> false
            }
        }
    }

    private fun requestRuntimePermissions() {
        val needed = arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
            .filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 101)
        }
    }

    override fun onStart() {
        super.onStart()
        isActivityForeground = true
        mainHandler.removeCallbacks(sleepDisconnectRunnable)
        updateHardwareStatusStrip()
        if (store.isPaired()) {
            wakeNetworkAndSync()
            if (screenMode == ScreenMode.DETAIL && activeAgent != null) {
                mainHandler.removeCallbacks(runningPollRunnable)
                mainHandler.postDelayed(runningPollRunnable, 2000L)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        isActivityForeground = false
        mainHandler.removeCallbacks(runningPollRunnable)
        mainHandler.removeCallbacks(wsReconnectRunnable)
        closeMediaLightbox()
        cameraController.stopPreview(stowCamera = true)
        // Let spoken TTS replies finish cleanly even if the TFT screen turns off to save battery!
        if (store.powerProfile.disconnectOnScreenOff) {
            mainHandler.postDelayed(sleepDisconnectRunnable, 15_000L)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        bridge.disconnectWebSocket()
        cameraController.stopPreview(stowCamera = true)
        audioPlayer.stop()
        scope.cancel()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (inputController.handleKeyDown(keyCode, event)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (inputController.handleKeyUp(keyCode, event)) return true
        return super.onKeyUp(keyCode, event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (inputController.handleGenericMotion(event)) return true
        return super.onGenericMotionEvent(event)
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val hideBars = {
            val ctrl = WindowInsetsControllerCompat(window, window.decorView)
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        hideBars()
        // Immediately re-hide system bars if a top swipe-down or bottom swipe-up tries to reveal them
        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { view, insets ->
            if (insets.isVisible(WindowInsetsCompat.Type.statusBars()) ||
                insets.isVisible(WindowInsetsCompat.Type.navigationBars())
            ) {
                view.post { hideBars() }
            }
            WindowInsetsCompat.CONSUMED
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.decorView.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (v.width > 0 && v.height > 0) {
                    val edge = (48 * resources.displayMetrics.density).toInt()
                    v.systemGestureExclusionRects = listOf(
                        Rect(0, 0, v.width, edge),
                        Rect(0, (v.height - edge).coerceAtLeast(0), v.width, v.height),
                    )
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            val ctrl = WindowInsetsControllerCompat(window, window.decorView)
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
        } else if (isActivityForeground && !dialogShowing) {
            // Immediately snap shut notification shade if an edge swipe momentarily pulled focus
            Thread {
                runCatching {
                    Runtime.getRuntime().exec(arrayOf("su", "-c", "cmd statusbar collapse"))
                }
            }.start()
        }
    }

    private fun applyDedicatedR1SystemTweaksOnce() {
        Thread {
            runCatching {
                val cmd = listOf(
                    "appops set me.phh.superuser TOAST_WINDOW deny",
                    "settings put global heads_up_notifications_enabled 0",
                    "settings put secure immersive_mode_confirmations confirmed",
                    "settings put global policy_control 'immersive.full=*'",
                    "cmd statusbar send-disable-flag statusbar-expansion notification-peek home recents search",
                ).joinToString("; ")
                Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            }
        }.start()
    }

    private fun providerLabel(provider: String?): String = when (provider) {
        "claude_code" -> "CLAUDE"
        "antigravity" -> "ANTIGRAVITY"
        "generic_cli" -> "CLI"
        "webhook" -> "HOOK"
        else -> (provider ?: "AGENT").uppercase()
    }

    private fun handleWheelScroll(delta: Int) {
        if (viewCommandOutput.visibility == View.VISIBLE) {
            scrollCmdOutput.smoothScrollBy(0, delta * 155)
            return
        }
        when (screenMode) {
            ScreenMode.AGENTS -> {
                val step = if (delta > 0) 1 else -1
                val pos = agentAdapter.moveFocus(step)
                if (pos >= 0) recyclerAgents.scrollToPosition(pos)
            }
            ScreenMode.DETAIL -> {
                recyclerMessages.scrollBy(0, delta * 165)
            }
            ScreenMode.SETTINGS -> {
                viewSettings.smoothScrollBy(0, delta * 165)
            }
            else -> Unit
        }
    }

    private fun wakeNetworkAndSync() {
        refreshAgents()
        connectLiveSocket()
    }

    private fun connectLiveSocket() {
        mainHandler.removeCallbacks(wsReconnectRunnable)
        bridge.connectWebSocket(
            onEvent = {
                mainHandler.post {
                    refreshAgents()
                    activeAgent?.let { loadMessages(it.id, autoScroll = false) }
                }
            },
            onStateChange = { connected ->
                wsConnected = connected
                mainHandler.post {
                    updateHardwareStatusStrip()
                    if (!connected && isActivityForeground && store.isPaired()) {
                        mainHandler.removeCallbacks(wsReconnectRunnable)
                        mainHandler.postDelayed(wsReconnectRunnable, 4000L)
                    }
                }
            }
        )
    }

    private fun updateHardwareStatusStrip() {
        val transport = powerHelper.transportLabel()
        val syncState = if (wsConnected) "SYNC" else (if (store.isPaired()) "IDLE" else "PAIR")
        txtNetwork.text = "$transport·$syncState"
        txtBattery.text = "${powerHelper.batteryPercent()}%"
        val dotColor = ContextCompat.getColor(
            this,
            if (wsConnected) R.color.r1_status_idle else R.color.r1_status_approval
        )
        (statusDot.background.mutate() as? GradientDrawable)?.setColor(dotColor)
    }

    private fun showScreen(mode: ScreenMode) {
        screenMode = mode
        viewAgents.visibility = if (mode == ScreenMode.AGENTS) View.VISIBLE else View.GONE
        viewDetail.visibility = if (mode == ScreenMode.DETAIL) View.VISIBLE else View.GONE
        viewSettings.visibility = if (mode == ScreenMode.SETTINGS) View.VISIBLE else View.GONE
        viewCamera.visibility = if (mode == ScreenMode.CAMERA) View.VISIBLE else View.GONE
        txtHeaderTitle.text = when (mode) {
            ScreenMode.AGENTS -> store.bridgeName.uppercase()
            ScreenMode.DETAIL -> {
                val a = activeAgent
                if (a != null) "${providerLabel(a.provider)} · ${a.name}" else "AGENT"
            }
            ScreenMode.SETTINGS -> "SETTINGS"
            ScreenMode.CAMERA -> if (cameraPurpose == CameraPurpose.QR_PAIR) "SCAN QR" else "R1 EYE"
        }
        if (mode == ScreenMode.SETTINGS) refreshSettingsLabels()
    }

    companion object {
        // Preset steps: 5s -> 10s -> 15s -> 20s -> 30s -> 1m -> 2m -> 5m -> ALWAYS ON
        private val TIMEOUT_LABELS = arrayOf("5s", "10s", "15s", "20s", "30s", "1m", "2m", "5m", "ALWAYS ON")
        private val TIMEOUT_MS = intArrayOf(5_000, 10_000, 15_000, 20_000, 30_000, 60_000, 120_000, 300_000, -1)
    }

    private fun setupHardwareSliders() {
        seekBrightness.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = (progress + 5).coerceIn(5, 100)
                txtBrightnessVal.text = "$pct%"
                if (fromUser) {
                    applyWindowBrightness(pct)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) {
                val pct = ((sb?.progress ?: 30) + 5).coerceIn(5, 100)
                store.brightnessPercent = pct
                applySystemBrightness(pct)
            }
        })

        seekVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                txtVolPct.text = "$progress%"
                if (fromUser) {
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    val target = ((progress * max) / 100f).toInt().coerceIn(0, max)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })

        seekTimeout.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val idx = progress.coerceIn(0, TIMEOUT_LABELS.lastIndex)
                txtTimeoutVal.text = TIMEOUT_LABELS[idx]
                if (fromUser) {
                    store.screenTimeoutIndex = idx
                    applyScreenTimeout(idx)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })

        seekFontSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = (75 + progress * 5).coerceIn(75, 150)
                txtFontSizeVal.text = "$pct%"
                if (fromUser) {
                    store.fontSizePercent = pct
                    applyFontScale(pct)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })
    }

    private fun applyDisplayPreferences() {
        applyWindowBrightness(store.brightnessPercent)
        applyScreenTimeout(store.screenTimeoutIndex)
        applyFontScale(store.fontSizePercent)
    }

    private fun applyFontScale(pct: Int) {
        val scale = (pct / 100f).coerceIn(0.75f, 1.50f)
        agentAdapter.setFontScale(scale)
        transcriptAdapter.setFontScale(scale)
        txtCmdOutputBody.textSize = 9.5f * scale
        txtRunningCommand.textSize = 10.0f * scale
    }

    private fun applyWindowBrightness(pct: Int) {
        val lp = window.attributes
        lp.screenBrightness = (pct / 100f).coerceIn(0.05f, 1.0f)
        window.attributes = lp
    }

    private fun applySystemBrightness(pct: Int) {
        val level = ((pct * 255) / 100).coerceIn(12, 255)
        Thread {
            runCatching {
                Runtime.getRuntime().exec(
                    arrayOf("su", "-c", "settings put system screen_brightness_mode 0; settings put system screen_brightness $level")
                )
            }
        }.start()
    }

    private fun applyScreenTimeout(idx: Int) {
        val ms = TIMEOUT_MS[idx.coerceIn(0, TIMEOUT_MS.lastIndex)]
        if (ms < 0) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            Thread {
                runCatching {
                    Runtime.getRuntime().exec(
                        arrayOf("su", "-c", "settings put system screen_off_timeout $ms")
                    )
                }
            }.start()
        }
    }

    private fun refreshSettingsLabels() {
        txtBridgeUrl.text = if (store.isPaired()) store.primaryUrl else "Not paired"
        btnPowerProfile.text = store.powerProfile.label
        btnTtsToggle.text = if (store.ttsEnabled) "SPEAKER TTS: ON" else "SPEAKER TTS: OFF"

        val bPct = store.brightnessPercent
        txtBrightnessVal.text = "$bPct%"
        seekBrightness.progress = (bPct - 5).coerceIn(0, 95)

        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val volPct = (am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100) / max
        txtVolPct.text = "$volPct%"
        seekVolume.progress = volPct.coerceIn(0, 100)

        val tIdx = store.screenTimeoutIndex
        txtTimeoutVal.text = TIMEOUT_LABELS[tIdx]
        seekTimeout.progress = tIdx

        val fPct = store.fontSizePercent
        txtFontSizeVal.text = "$fPct%"
        seekFontSize.progress = ((fPct - 75) / 5).coerceIn(0, 15)

        val ptt = store.customPttKeyCode
        btnCalibratePtt.text = if (ptt > 0) "BIND PTT KEY: #$ptt" else "BIND PTT KEY: AUTO"
    }

    private fun refreshAgents() {
        if (!store.isPaired()) return
        scope.launch {
            try {
                val list = bridge.fetchAgents()
                agentAdapter.submit(list)
                txtEmptyAgents.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                // Keep active agent approval and running command status in sync
                activeAgent?.let { cur ->
                    list.find { it.id == cur.id }?.let { updated ->
                        activeAgent = updated
                        bindApprovalCard(updated)
                        bindRunningBanner(updated)
                    }
                }
                updateHardwareStatusStrip()
            } catch (_: Exception) {
                updateHardwareStatusStrip()
            }
        }
    }

    private fun openAgentDetail(agent: AgentSummary) {
        val switched = activeAgent?.id != agent.id
        activeAgent = agent
        if (switched) {
            activityExpanded = false
            scrollActivityDrawer.visibility = View.GONE
            txtActivityChevron.text = "▾"
        }
        bindApprovalCard(agent)
        bindRunningBanner(agent)
        showScreen(ScreenMode.DETAIL)
        loadMessages(agent.id, autoScroll = true)
        mainHandler.removeCallbacks(runningPollRunnable)
        mainHandler.postDelayed(runningPollRunnable, 2000L)
    }

    private fun bindRunningBanner(agent: AgentSummary) {
        val isRunning = agent.status == "running"
        val tools = agent.recentTools
        if (!isRunning && tools.isEmpty()) {
            bannerRunning.visibility = View.GONE
            return
        }
        bannerRunning.visibility = View.VISIBLE
        bannerRunning.setBackgroundResource(if (isRunning) R.drawable.bg_card_focused else R.drawable.bg_card)
        txtActivityIcon.text = if (isRunning) "▶ " else "✓ "
        txtActivityIcon.setTextColor(
            ContextCompat.getColor(this, if (isRunning) R.color.r1_orange else R.color.r1_status_idle)
        )
        val countLabel = if (tools.isNotEmpty()) " (${tools.size})" else ""
        txtRunningCommand.text = if (isRunning) {
            (agent.activeCommand ?: "Running...") + countLabel
        } else {
            "Activity$countLabel · tap to inspect"
        }
        txtActivityChevron.text = if (activityExpanded) "▴" else "▾"
        scrollActivityDrawer.visibility = if (activityExpanded) View.VISIBLE else View.GONE

        activityDrawerList.removeAllViews()
        for (t in tools.asReversed()) {
            val row = TextView(this).apply {
                val mark = if (t.running) "▶" else "✓"
                val hasOut = t.output.isNotBlank()
                val suffix = if (hasOut) "  ›" else ""
                text = if (t.detail.isNotBlank()) "$mark ${t.title}: ${t.detail}$suffix" else "$mark ${t.title}$suffix"
                textSize = 9.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (t.running) R.color.r1_orange else R.color.r1_text_secondary
                    )
                )
                setPadding(6, 6, 6, 6)
                if (hasOut) {
                    setOnClickListener { openCommandOutput(t.title, t.detail, t.output) }
                }
            }
            activityDrawerList.addView(row)
        }
    }

    private fun openCommandOutput(title: String, detail: String, output: String) {
        txtCmdOutputTitle.text = title
        txtCmdOutputMeta.text = detail
        txtCmdOutputMeta.visibility = if (detail.isNotBlank()) View.VISIBLE else View.GONE
        txtCmdOutputBody.text = output.ifBlank { "(no output captured)" }
        viewCommandOutput.visibility = View.VISIBLE
        scrollCmdOutput.post { scrollCmdOutput.scrollTo(0, 0) }
    }

    private fun bindApprovalCard(agent: AgentSummary) {
        val apr = agent.pendingApproval
        if (apr == null) {
            cardApproval.visibility = View.GONE
        } else {
            cardApproval.visibility = View.VISIBLE
            txtApprovalTitle.text = apr.title
            txtApprovalDetail.text = apr.detail
        }
    }

    private var lastRenderedMsgCount = 0

    private fun isTranscriptAtBottom(): Boolean {
        val lm = recyclerMessages.layoutManager as? LinearLayoutManager ?: return true
        val total = transcriptAdapter.itemCount
        if (total == 0) return true
        return lm.findLastVisibleItemPosition() >= total - 2
    }

    private fun loadMessages(agentId: String, autoScroll: Boolean = true) {
        val wasAtBottom = autoScroll || isTranscriptAtBottom()
        scope.launch {
            try {
                val msgs = bridge.fetchMessages(agentId)
                val changed = transcriptAdapter.submit(msgs)
                val grew = msgs.size != lastRenderedMsgCount
                lastRenderedMsgCount = msgs.size
                if ((autoScroll || (wasAtBottom && (grew || changed))) && msgs.isNotEmpty()) {
                    recyclerMessages.scrollToPosition(msgs.lastIndex)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun setPendingPhoto(jpeg: ByteArray?) {
        pendingPhotoJpeg = jpeg
        if (jpeg != null) {
            btnAttachCam.text = "CAM✓"
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            if (bmp != null) imgAttachedThumb.setImageBitmap(bmp)
            barAttachedPhoto.visibility = View.VISIBLE
        } else {
            btnAttachCam.text = "CAM"
            barAttachedPhoto.visibility = View.GONE
        }
    }

    private fun sendPendingPhotoDirectly() {
        val photo = pendingPhotoJpeg ?: return
        val target = activeAgent ?: agentAdapter.focusedAgent() ?: return
        setPendingPhoto(null)
        txtPttTarget.text = "${providerLabel(target.provider)} · ${target.name.uppercase()}"
        txtPttStatus.text = "SENDING PHOTO..."
        txtPttSub.text = "Uploading over ${powerHelper.transportLabel()}..."
        viewPttHud.visibility = View.VISIBLE
        scope.launch {
            try {
                val resp = bridge.sendTextPrompt(
                    agentId = target.id,
                    text = "",
                    speakReply = store.ttsEnabled,
                    imageJpeg = photo,
                )
                viewPttHud.visibility = View.GONE
                val list = runCatching { bridge.fetchAgents() }.getOrNull()
                val nextTarget = list?.find { it.id == resp.agentId } ?: target
                if (list != null) agentAdapter.submit(list)
                openAgentDetail(nextTarget)
                if (store.ttsEnabled && resp.audioUrl != null) {
                    val bytes = bridge.downloadAudio(resp.audioUrl)
                    audioPlayer.playBytes(bytes)
                }
            } catch (e: Exception) {
                viewPttHud.visibility = View.GONE
                Toast.makeText(this@MainActivity, e.message ?: "Photo send failed", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openMediaAttachment(att: MediaAttachment) {
        when (att.kind) {
            "image" -> {
                txtLightboxTitle.text = att.name
                imgLightbox.setImageDrawable(null)
                imgLightbox.visibility = View.VISIBLE
                videoLightbox.visibility = View.GONE
                viewMediaLightbox.visibility = View.VISIBLE
                scope.launch {
                    val bmp = withContext(Dispatchers.IO) {
                        runCatching {
                            val bytes = bridge.downloadMedia(att.url)
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        }.getOrNull()
                    }
                    if (bmp != null) {
                        imgLightbox.setImageBitmap(bmp)
                    } else {
                        Toast.makeText(this@MainActivity, "Failed to load image", Toast.LENGTH_SHORT).show()
                        closeMediaLightbox()
                    }
                }
            }
            "audio" -> {
                Toast.makeText(this, "Playing ${att.name}...", Toast.LENGTH_SHORT).show()
                scope.launch {
                    runCatching {
                        val bytes = bridge.downloadMedia(att.url)
                        audioPlayer.playBytes(bytes)
                    }.onFailure {
                        Toast.makeText(this@MainActivity, "Audio playback failed", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            "video" -> {
                txtLightboxTitle.text = att.name
                imgLightbox.visibility = View.GONE
                videoLightbox.visibility = View.VISIBLE
                viewMediaLightbox.visibility = View.VISIBLE
                val url = bridge.authenticatedMediaUrl(att.url)
                videoLightbox.setVideoURI(Uri.parse(url))
                videoLightbox.setOnPreparedListener { mp ->
                    mp.isLooping = false
                    videoLightbox.start()
                }
                videoLightbox.setOnErrorListener { _, _, _ ->
                    Toast.makeText(this, "Video playback error", Toast.LENGTH_SHORT).show()
                    closeMediaLightbox()
                    true
                }
            }
            else -> {
                Toast.makeText(this, "${att.kind.uppercase()}: ${att.name}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun closeMediaLightbox() {
        runCatching { videoLightbox.stopPlayback() }
        viewMediaLightbox.visibility = View.GONE
    }

    private fun resolveCurrentApproval(approved: Boolean) {
        val apr = activeAgent?.pendingApproval ?: return
        scope.launch {
            runCatching { bridge.resolveApproval(apr.id, approved) }
            cardApproval.visibility = View.GONE
            refreshAgents()
        }
    }

    private fun startPttCapture() {
        if (!store.isPaired()) {
            showScreen(ScreenMode.SETTINGS)
            return
        }
        val target = activeAgent ?: agentAdapter.focusedAgent()
        if (target == null) {
            Toast.makeText(this, "No agent selected", Toast.LENGTH_SHORT).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestRuntimePermissions()
            return
        }
        audioPlayer.stop()
        mainHandler.removeCallbacks(pttStageRunnable)
        vuMeter.reset()
        txtPttTarget.text = "${providerLabel(target.provider)} · ${target.name.uppercase()}"
        pttStartMs = System.currentTimeMillis()
        txtPttStatus.text = "● REC  00:00"
        txtPttSub.text = if (pendingPhotoJpeg != null) "With camera photo · Release to send" else "Speak now · Release PTT to send"
        viewPttHud.visibility = View.VISIBLE
        mainHandler.removeCallbacks(pttTimerRunnable)
        mainHandler.postDelayed(pttTimerRunnable, 350L)
        voiceRecorder.start { level -> vuMeter.pushLevel(level) }
    }

    private fun finishPttCapture() {
        pttStartMs = 0L
        mainHandler.removeCallbacks(pttTimerRunnable)
        mainHandler.removeCallbacks(pttStageRunnable)
        val wav = voiceRecorder.stopAndBuildWav()
        if (wav == null) {
            vuMeter.setLoading(false)
            viewPttHud.visibility = View.GONE
            return
        }
        val target = activeAgent ?: agentAdapter.focusedAgent()
        if (target == null) {
            vuMeter.setLoading(false)
            viewPttHud.visibility = View.GONE
            return
        }

        val attachedPhoto = pendingPhotoJpeg
        setPendingPhoto(null)

        vuMeter.setLoading(true)
        txtPttStatus.text = "TRANSCRIBING..."
        txtPttSub.text = "Processing voice over ${powerHelper.transportLabel()}..."
        mainHandler.postDelayed(pttStageRunnable, 2200L)

        scope.launch {
            try {
                val resp = bridge.sendVoice(
                    agentId = target.id,
                    wavBytes = wav,
                    imageJpeg = attachedPhoto,
                    speakReply = store.ttsEnabled,
                )
                mainHandler.removeCallbacks(pttStageRunnable)
                vuMeter.setLoading(false)
                viewPttHud.visibility = View.GONE
                val list = runCatching { bridge.fetchAgents() }.getOrNull()
                val nextTarget = list?.find { it.id == resp.agentId } ?: target
                if (list != null) agentAdapter.submit(list)
                openAgentDetail(nextTarget)
                if (store.ttsEnabled && resp.audioUrl != null) {
                    val bytes = bridge.downloadAudio(resp.audioUrl)
                    audioPlayer.playBytes(bytes)
                }
            } catch (e: Exception) {
                mainHandler.removeCallbacks(pttStageRunnable)
                vuMeter.setLoading(false)
                viewPttHud.visibility = View.GONE
                Toast.makeText(
                    this@MainActivity,
                    e.message ?: "Voice send failed",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun openCamera(purpose: CameraPurpose) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestRuntimePermissions()
            return
        }
        cameraPurpose = purpose
        txtCameraBanner.text =
            if (purpose == CameraPurpose.QR_PAIR) "POINT AT PAIRING QR CODE" else "SNAP PHOTO FOR AGENT"
        findViewById<View>(R.id.btnCamSnap).visibility =
            if (purpose == CameraPurpose.ATTACH_PHOTO) View.VISIBLE else View.GONE
        showScreen(ScreenMode.CAMERA)

        val qrHandler: ((String) -> Unit)? = if (purpose == CameraPurpose.QR_PAIR) {
            { decoded ->
                val payload = ProtocolParser.parsePairing(decoded)
                if (payload != null) {
                    mainHandler.post {
                        if (payload.version == 2) {
                            txtCameraBanner.text = "VERIFYING ENCRYPTED HANDSHAKE..."
                            scope.launch {
                                try {
                                    val claimed = bridge.claimSecurePairing(payload)
                                    store.primaryUrl = payload.url
                                    store.fallbackUrl = payload.fallbackUrl.orEmpty()
                                    store.authToken = claimed.token
                                    store.deviceId = claimed.deviceId
                                    store.bridgeName = claimed.bridgeName
                                    store.zeroKeyMode = claimed.zeroKeyMode
                                    store.saveProviderKeys(claimed.apiKeys)
                                    val modeMsg = if (claimed.zeroKeyMode) "Zero-Key Mode" else "${claimed.apiKeys.size} keys vaulted"
                                    Toast.makeText(
                                        this@MainActivity,
                                        "Paired to ${claimed.bridgeName} ($modeMsg)",
                                        Toast.LENGTH_LONG
                                    ).show()
                                    closeCamera()
                                    showScreen(ScreenMode.AGENTS)
                                    wakeNetworkAndSync()
                                } catch (e: Exception) {
                                    Toast.makeText(
                                        this@MainActivity,
                                        "Pairing failed: ${e.message}",
                                        Toast.LENGTH_LONG
                                    ).show()
                                    closeCamera()
                                }
                            }
                        } else {
                            store.primaryUrl = payload.url
                            store.fallbackUrl = payload.fallbackUrl.orEmpty()
                            store.authToken = payload.token.orEmpty()
                            store.bridgeName = payload.name
                            Toast.makeText(this, "Paired to ${payload.name}", Toast.LENGTH_SHORT).show()
                            closeCamera()
                            showScreen(ScreenMode.AGENTS)
                            wakeNetworkAndSync()
                        }
                    }
                }
            }
        } else null

        cameraController.startPreview(
            textureView = cameraTexture,
            angle = CameraMotorController.ANGLE_REAR,
            qrCallback = qrHandler,
        )
    }

    private fun closeCamera() {
        cameraController.stopPreview(stowCamera = true)
        showScreen(if (activeAgent != null) ScreenMode.DETAIL else ScreenMode.AGENTS)
    }

    private fun showManualPairDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 8)
        }
        val urlInput = EditText(this).apply {
            hint = "https://... or http://192.168.x.x:8765"
            setText(store.primaryUrl)
        }
        val tokenInput = EditText(this).apply {
            hint = "Bearer token"
            setText(store.authToken)
        }
        layout.addView(urlInput)
        layout.addView(tokenInput)

        dialogShowing = true
        AlertDialog.Builder(this)
            .setTitle("Manual Bridge Pair")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                store.primaryUrl = urlInput.text.toString()
                store.authToken = tokenInput.text.toString()
                refreshSettingsLabels()
                if (store.isPaired()) {
                    showScreen(ScreenMode.AGENTS)
                    wakeNetworkAndSync()
                }
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { dialogShowing = false }
            .show()
    }
}
