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
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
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
import dev.r1pilot.app.net.MachineMenuItem
import dev.r1pilot.app.net.MediaAttachment
import dev.r1pilot.app.net.ProtocolParser
import dev.r1pilot.app.ui.AgentListAdapter
import dev.r1pilot.app.ui.MenuListAdapter
import dev.r1pilot.app.ui.MenuRow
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

    private enum class ScreenMode { MACHINES, PROVIDERS, AGENTS, DETAIL, COMPOSE, SETTINGS, CAMERA }
    private enum class CameraPurpose { QR_PAIR, ATTACH_PHOTO, LIVE_WEBCAM }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var store: SettingsStore
    private lateinit var bridge: BridgeClient
    private lateinit var inputController: R1InputController
    private lateinit var cameraController: CameraMotorController
    private lateinit var voiceRecorder: VoiceRecorder
    private lateinit var audioPlayer: AudioReplyPlayer
    private lateinit var powerHelper: PowerManagerHelper

    private lateinit var machineAdapter: MenuListAdapter
    private lateinit var providerAdapter: MenuListAdapter
    private lateinit var agentAdapter: AgentListAdapter
    private lateinit var transcriptAdapter: TranscriptAdapter

    // Views
    private lateinit var statusDot: View
    private lateinit var txtNetwork: TextView
    private lateinit var txtHeaderTitle: TextView
    private lateinit var txtBattery: TextView
    private lateinit var viewMachines: View
    private lateinit var recyclerMachines: RecyclerView
    private lateinit var txtEmptyMachines: TextView
    private lateinit var viewProviders: View
    private lateinit var txtProvidersHeader: TextView
    private lateinit var recyclerProviders: RecyclerView
    private lateinit var viewAgents: View
    private lateinit var txtSessionsHeader: TextView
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
    private lateinit var pairedMachinesList: LinearLayout
    private lateinit var btnOpenSettings: TextView
    private lateinit var btnTypePrompt: TextView
    private lateinit var btnQuickCam: TextView
    private lateinit var bottomBar: View
    private lateinit var bottomDivider: View
    private lateinit var txtDetailSessionTitle: TextView
    private lateinit var viewCompose: View
    private lateinit var editComposePrompt: EditText
    private lateinit var btnModePhoto: TextView
    private lateinit var btnModeWebcam: TextView
    private lateinit var btnModeQr: TextView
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

    private var screenMode = ScreenMode.MACHINES
    private var prevNonModalScreen = ScreenMode.MACHINES
    private var cameraReturnScreen = ScreenMode.MACHINES
    private var cameraPurpose = CameraPurpose.ATTACH_PHOTO
    private var allMachines: List<MachineMenuItem> = emptyList()
    private var allFleetAgents: List<AgentSummary> = emptyList()
    private var selectedMachineId: String? = null
    private var selectedMachineName: String? = null
    private var selectedProfileId: String? = null
    private var selectedProvider: String? = null
    private var activeAgent: AgentSummary? = null
    private var webcamUploading = false
    private var webcamFrameCount = 0
    private val webcamStreamRunnable = object : Runnable {
        override fun run() {
            if (isActivityForeground && screenMode == ScreenMode.CAMERA && cameraPurpose == CameraPurpose.LIVE_WEBCAM) {
                pushWebcamFrameNow()
                mainHandler.postDelayed(this, 1500L)
            }
        }
    }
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
                loadMessages(cur.id, cur.sourceProfileId, autoScroll = false)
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
            showScreen(ScreenMode.MACHINES)
        }
    }

    private fun bindViews() {
        statusDot = findViewById(R.id.statusDot)
        txtNetwork = findViewById(R.id.txtNetwork)
        txtHeaderTitle = findViewById(R.id.txtHeaderTitle)
        txtBattery = findViewById(R.id.txtBattery)
        viewMachines = findViewById(R.id.viewMachines)
        recyclerMachines = findViewById(R.id.recyclerMachines)
        txtEmptyMachines = findViewById(R.id.txtEmptyMachines)
        viewProviders = findViewById(R.id.viewProviders)
        txtProvidersHeader = findViewById(R.id.txtProvidersHeader)
        recyclerProviders = findViewById(R.id.recyclerProviders)
        viewAgents = findViewById(R.id.viewAgents)
        txtSessionsHeader = findViewById(R.id.txtSessionsHeader)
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
        pairedMachinesList = findViewById(R.id.pairedMachinesList)
        btnOpenSettings = findViewById(R.id.btnOpenSettings)
        btnTypePrompt = findViewById(R.id.btnTypePrompt)
        btnQuickCam = findViewById(R.id.btnQuickCam)
        bottomBar = findViewById(R.id.bottomBar)
        bottomDivider = findViewById(R.id.bottomDivider)
        txtDetailSessionTitle = findViewById(R.id.txtDetailSessionTitle)
        viewCompose = findViewById(R.id.viewCompose)
        editComposePrompt = findViewById(R.id.editComposePrompt)
        btnModePhoto = findViewById(R.id.btnModePhoto)
        btnModeWebcam = findViewById(R.id.btnModeWebcam)
        btnModeQr = findViewById(R.id.btnModeQr)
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
        machineAdapter = MenuListAdapter { row, _ ->
            val m = allMachines.find { it.id == row.id }
            if (m != null) openMachineProviders(m)
        }
        recyclerMachines.layoutManager = LinearLayoutManager(this)
        recyclerMachines.itemAnimator = null
        recyclerMachines.adapter = machineAdapter

        providerAdapter = MenuListAdapter { row, _ ->
            openProviderSessions(row.id)
        }
        recyclerProviders.layoutManager = LinearLayoutManager(this)
        recyclerProviders.itemAnimator = null
        recyclerProviders.adapter = providerAdapter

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
        findViewById<View>(R.id.btnRefreshFleet).setOnClickListener {
            refreshAgents()
            Toast.makeText(this, "Syncing machines...", Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.btnBackToMachines).setOnClickListener {
            selectedProvider = null
            showScreen(ScreenMode.MACHINES)
        }
        findViewById<View>(R.id.btnBackToProviders).setOnClickListener {
            selectedProvider = null
            rebuildProviderList()
            showScreen(ScreenMode.PROVIDERS)
        }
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
        btnOpenSettings.setOnClickListener {
            hideKeyboard()
            if (screenMode == ScreenMode.CAMERA) {
                closeCamera()
                showScreen(ScreenMode.SETTINGS)
            } else if (screenMode == ScreenMode.SETTINGS) {
                showScreen(if (store.isPaired()) prevNonModalScreen else ScreenMode.MACHINES)
            } else {
                showScreen(ScreenMode.SETTINGS)
            }
        }
        btnTypePrompt.setOnClickListener {
            openComposeScreen()
        }
        findViewById<View>(R.id.btnComposeBack).setOnClickListener {
            hideKeyboard()
            showScreen(prevNonModalScreen)
        }
        findViewById<View>(R.id.btnComposeCam).setOnClickListener {
            hideKeyboard()
            openCamera(CameraPurpose.ATTACH_PHOTO)
        }
        findViewById<View>(R.id.btnComposeSend).setOnClickListener {
            submitTypedPrompt()
        }
        editComposePrompt.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitTypedPrompt()
                true
            } else {
                false
            }
        }
        btnQuickCam.setOnClickListener {
            hideKeyboard()
            if (screenMode == ScreenMode.CAMERA) {
                closeCamera()
            } else {
                val defaultMode = when {
                    !store.isPaired() -> CameraPurpose.QR_PAIR
                    screenMode == ScreenMode.DETAIL -> CameraPurpose.ATTACH_PHOTO
                    else -> CameraPurpose.LIVE_WEBCAM
                }
                openCamera(defaultMode)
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
            showScreen(if (store.isPaired()) ScreenMode.MACHINES else ScreenMode.SETTINGS)
            if (store.isPaired()) wakeNetworkAndSync()
        }

        // Camera overlay buttons + Photo / Live Webcam / QR mode switcher
        btnModePhoto.setOnClickListener { openCamera(CameraPurpose.ATTACH_PHOTO) }
        btnModeWebcam.setOnClickListener { openCamera(CameraPurpose.LIVE_WEBCAM) }
        btnModeQr.setOnClickListener { openCamera(CameraPurpose.QR_PAIR) }

        findViewById<View>(R.id.btnCamCancel).setOnClickListener { closeCamera() }
        findViewById<View>(R.id.btnCamFlip).setOnClickListener {
            cameraController.flipFrontRear()
            if (cameraPurpose == CameraPurpose.LIVE_WEBCAM) {
                mainHandler.postDelayed({ pushWebcamFrameNow() }, 350L)
            }
        }
        findViewById<View>(R.id.btnCamSnap).setOnClickListener {
            if (cameraPurpose == CameraPurpose.LIVE_WEBCAM) {
                pushWebcamFrameNow(forceToast = true)
            } else {
                val jpeg = cameraController.captureSnapshotJpeg(cameraTexture)
                if (jpeg != null) {
                    setPendingPhoto(jpeg)
                    Toast.makeText(this, "Photo attached · Hold side PTT or tap SEND", Toast.LENGTH_SHORT).show()
                }
                closeCamera()
            }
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
        mainHandler.removeCallbacks(webcamStreamRunnable)
        closeMediaLightbox()
        if (screenMode == ScreenMode.CAMERA) closeCamera()
        else cameraController.stopPreview(stowCamera = true)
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
        val step = if (delta > 0) 1 else -1
        when (screenMode) {
            ScreenMode.MACHINES -> {
                val pos = machineAdapter.moveFocus(step)
                if (pos >= 0) recyclerMachines.scrollToPosition(pos)
            }
            ScreenMode.PROVIDERS -> {
                val pos = providerAdapter.moveFocus(step)
                if (pos >= 0) recyclerProviders.scrollToPosition(pos)
            }
            ScreenMode.AGENTS -> {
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

    private fun connectLiveSocket(profileId: String? = selectedProfileId) {
        mainHandler.removeCallbacks(wsReconnectRunnable)
        bridge.connectWebSocket(
            profileId = profileId,
            onEvent = { raw ->
                if (raw.contains("webcam_capture")) {
                    mainHandler.post {
                        if (screenMode == ScreenMode.CAMERA && cameraPurpose == CameraPurpose.LIVE_WEBCAM) {
                            pushWebcamFrameNow()
                        }
                    }
                    return@connectWebSocket
                }
                if (raw.contains("tts_ready") && store.ttsEnabled) {
                    runCatching {
                        val obj = org.json.JSONObject(raw)
                        val p = obj.optJSONObject("payload")
                        val audioUrl = p?.optString("audio_url", "")?.ifBlank { null }
                        if (audioUrl != null) {
                            scope.launch {
                                runCatching {
                                    val bytes = bridge.downloadAudio(audioUrl, profileId)
                                    audioPlayer.playBytes(bytes)
                                }
                            }
                        }
                    }
                }
                mainHandler.post {
                    refreshAgents()
                    activeAgent?.let { loadMessages(it.id, it.sourceProfileId, autoScroll = false) }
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
        if (mode != ScreenMode.SETTINGS && mode != ScreenMode.CAMERA && mode != ScreenMode.COMPOSE) {
            prevNonModalScreen = mode
        }
        screenMode = mode
        viewMachines.visibility = if (mode == ScreenMode.MACHINES) View.VISIBLE else View.GONE
        viewProviders.visibility = if (mode == ScreenMode.PROVIDERS) View.VISIBLE else View.GONE
        viewAgents.visibility = if (mode == ScreenMode.AGENTS) View.VISIBLE else View.GONE
        viewDetail.visibility = if (mode == ScreenMode.DETAIL) View.VISIBLE else View.GONE
        viewCompose.visibility = if (mode == ScreenMode.COMPOSE) View.VISIBLE else View.GONE
        viewSettings.visibility = if (mode == ScreenMode.SETTINGS) View.VISIBLE else View.GONE
        viewCamera.visibility = if (mode == ScreenMode.CAMERA) View.VISIBLE else View.GONE

        // Hide bottom bar on full-screen Type Prompt screen so prompt box + keyboard own the whole screen
        val showBottom = mode != ScreenMode.COMPOSE
        bottomBar.visibility = if (showBottom) View.VISIBLE else View.GONE
        bottomDivider.visibility = if (showBottom) View.VISIBLE else View.GONE

        btnOpenSettings.setBackgroundResource(
            if (mode == ScreenMode.SETTINGS) R.drawable.bg_pill_orange else R.drawable.bg_pill_dark
        )
        btnQuickCam.setBackgroundResource(
            if (mode == ScreenMode.CAMERA) R.drawable.bg_pill_dark else R.drawable.bg_pill_orange
        )
        btnQuickCam.text = if (mode == ScreenMode.CAMERA) "✕  CLOSE CAM" else "◉  CAMERA"

        txtHeaderTitle.text = when (mode) {
            ScreenMode.MACHINES -> "R1 PILOT"
            ScreenMode.PROVIDERS -> (selectedMachineName ?: "MACHINE").uppercase()
            ScreenMode.AGENTS -> providerLabel(selectedProvider)
            ScreenMode.DETAIL -> "" // Session title now lives on the second bar next to BACK
            ScreenMode.COMPOSE -> "PROMPT"
            ScreenMode.SETTINGS -> "CONFIG"
            ScreenMode.CAMERA -> when (cameraPurpose) {
                CameraPurpose.QR_PAIR -> "PAIR QR"
                CameraPurpose.LIVE_WEBCAM -> "WEBCAM"
                CameraPurpose.ATTACH_PHOTO -> "CAMERA"
            }
        }
        if (mode == ScreenMode.DETAIL) {
            val a = activeAgent
            txtDetailSessionTitle.text = if (a != null) "${providerLabel(a.provider)} · ${a.name}" else "Session"
        }
        if (mode == ScreenMode.SETTINGS) refreshSettingsLabels()
    }

    private fun openComposeScreen() {
        val target = activeAgent ?: agentAdapter.focusedAgent()
        if (target == null) {
            Toast.makeText(this, "Open or select a session first", Toast.LENGTH_SHORT).show()
            return
        }
        val hintSuffix = if (pendingPhotoJpeg != null) " (photo attached)" else ""
        editComposePrompt.hint = "Message ${target.name}$hintSuffix..."
        showScreen(ScreenMode.COMPOSE)
        editComposePrompt.requestFocus()
        editComposePrompt.postDelayed({
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(editComposePrompt, InputMethodManager.SHOW_IMPLICIT)
        }, 120L)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        currentFocus?.let { imm?.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    private fun submitTypedPrompt() {
        val text = editComposePrompt.text.toString().trim()
        val photo = pendingPhotoJpeg
        if (text.isBlank() && photo == null) {
            Toast.makeText(this, "Type a prompt first", Toast.LENGTH_SHORT).show()
            return
        }
        val target = activeAgent ?: agentAdapter.focusedAgent() ?: return
        hideKeyboard()
        editComposePrompt.setText("")
        setPendingPhoto(null)

        vuMeter.setLoading(true)
        txtPttTarget.text = "${providerLabel(target.provider)} · ${target.name.uppercase()}"
        txtPttStatus.text = "SENDING PROMPT..."
        txtPttSub.text = "Delivering over ${powerHelper.transportLabel()}..."
        viewPttHud.visibility = View.VISIBLE

        scope.launch {
            try {
                val resp = bridge.sendTextPrompt(
                    agentId = target.id,
                    text = text,
                    profileId = target.sourceProfileId,
                    imageJpeg = photo,
                    speakReply = store.ttsEnabled,
                )
                vuMeter.setLoading(false)
                viewPttHud.visibility = View.GONE
                val list = runCatching { bridge.fetchAgents(target.sourceProfileId) }.getOrNull()
                val nextTarget = list?.find { it.id == resp.agentId } ?: target
                refreshAgents()
                openAgentDetail(nextTarget)
                if (store.ttsEnabled && resp.audioUrl != null) {
                    val bytes = bridge.downloadAudio(resp.audioUrl, target.sourceProfileId)
                    audioPlayer.playBytes(bytes)
                }
            } catch (e: Exception) {
                vuMeter.setLoading(false)
                viewPttHud.visibility = View.GONE
                Toast.makeText(this@MainActivity, e.message ?: "Send failed", Toast.LENGTH_LONG).show()
            }
        }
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
        machineAdapter.setFontScale(scale)
        providerAdapter.setFontScale(scale)
        agentAdapter.setFontScale(scale)
        transcriptAdapter.setFontScale(scale)
        txtCmdOutputBody.textSize = 9.5f * scale
        txtRunningCommand.textSize = 10.0f * scale
        editComposePrompt.textSize = 12.5f * scale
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
        val machines = store.getMachines()
        txtBridgeUrl.text = if (machines.isEmpty()) {
            "No machines paired yet"
        } else {
            "${machines.size} paired · tap + PAIR QR to add Mac or Linux"
        }
        pairedMachinesList.removeAllViews()
        for (m in machines) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_card)
                setPadding(10, 7, 8, 7)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 5 }
            }
            val info = TextView(this).apply {
                text = "${m.name}\n${m.primaryUrl}"
                textSize = 9.5f
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.r1_text_primary))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val delBtn = TextView(this).apply {
                text = "✕"
                textSize = 11f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.r1_status_error))
                setPadding(12, 4, 8, 4)
                setOnClickListener {
                    store.removeMachine(m.id)
                    refreshSettingsLabels()
                    refreshAgents()
                }
            }
            row.addView(info)
            row.addView(delBtn)
            pairedMachinesList.addView(row)
        }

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
        if (!store.isPaired()) {
            allMachines = emptyList()
            allFleetAgents = emptyList()
            machineAdapter.submit(emptyList())
            txtEmptyMachines.visibility = View.VISIBLE
            return
        }
        scope.launch {
            try {
                val fleet = bridge.fetchFleetSnapshot()
                allMachines = fleet.machines
                allFleetAgents = fleet.agents

                // 1. Update Level 1 (Machines) list
                val machineRows = fleet.machines.map { m ->
                    val provBadges = m.providers.joinToString(" · ") { providerLabel(it) }
                    val dot = when {
                        !m.online -> ContextCompat.getColor(this@MainActivity, R.color.r1_status_error)
                        m.runningCount > 0 -> ContextCompat.getColor(this@MainActivity, R.color.r1_orange)
                        else -> ContextCompat.getColor(this@MainActivity, R.color.r1_status_idle)
                    }
                    MenuRow(
                        id = m.id,
                        badge = if (m.online) "ONLINE" else "OFFLINE",
                        badgeColor = dot,
                        title = m.name,
                        subtitle = m.subtitle,
                        preview = if (provBadges.isNotBlank()) provBadges else if (m.online) "No active sessions" else "Check bridge / 4G tunnel",
                        countLabel = if (m.runningCount > 0) "${m.runningCount} RUN" else "${m.totalSessions}",
                        dotColor = dot,
                    )
                }
                machineAdapter.submit(machineRows)
                txtEmptyMachines.visibility = if (machineRows.isEmpty()) View.VISIBLE else View.GONE

                // 2. Keep Level 2 (Providers) and Level 3 (Sessions) fresh
                if (selectedMachineId != null) {
                    rebuildProviderList()
                }
                if (selectedMachineId != null && selectedProvider != null) {
                    rebuildSessionsList()
                }

                // 3. Keep active agent approval & running banner fresh
                activeAgent?.let { cur ->
                    fleet.agents.find { it.id == cur.id && it.sourceProfileId == cur.sourceProfileId }?.let { updated ->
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

    private fun openMachineProviders(machine: MachineMenuItem) {
        selectedMachineId = machine.id
        selectedMachineName = machine.name
        selectedProfileId = machine.profileId
        store.activeMachineId = machine.profileId
        txtProvidersHeader.text = machine.name.uppercase()
        rebuildProviderList()
        showScreen(ScreenMode.PROVIDERS)
        connectLiveSocket(machine.profileId)
    }

    private fun rebuildProviderList() {
        val mId = selectedMachineId ?: return
        val mAgents = allFleetAgents.filter { it.machineId == mId }
        val grouped = mAgents.groupBy { it.provider }

        val order = listOf("antigravity", "claude_code", "generic_cli", "webhook")
        val providerKeys = (order.filter { grouped.containsKey(it) } + grouped.keys.filterNot { it in order }).distinct()

        val rows = providerKeys.map { prov ->
            val list = grouped[prov].orEmpty()
            val runCnt = list.count { it.status == "running" }
            val (displayName, accent) = when (prov) {
                "antigravity" -> "Antigravity" to 0xFF38BDF8.toInt()
                "claude_code" -> "Claude Code" to 0xFFE07A5F.toInt()
                "generic_cli" -> "CLI Agents" to 0xFFA78BFA.toInt()
                "webhook" -> "Webhooks" to 0xFFF59E0B.toInt()
                else -> prov.uppercase() to 0xFF8E95A8.toInt()
            }
            val latest = list.firstOrNull()
            val dot = if (runCnt > 0) 0xFFFE5000.toInt() else accent
            MenuRow(
                id = prov,
                badge = providerLabel(prov),
                badgeColor = accent,
                title = displayName,
                subtitle = if (runCnt > 0) "$runCnt running · ${list.size} total" else "${list.size} sessions",
                preview = latest?.let { it.activeCommand?.let { c -> "▶ $c" } ?: it.name }.orEmpty(),
                countLabel = "${list.size}",
                dotColor = dot,
            )
        }
        providerAdapter.submit(rows)
    }

    private fun openProviderSessions(provider: String) {
        selectedProvider = provider
        txtSessionsHeader.text = "${providerLabel(provider)} · ${(selectedMachineName ?: "").uppercase()}"
        rebuildSessionsList()
        showScreen(ScreenMode.AGENTS)
    }

    private fun rebuildSessionsList() {
        val mId = selectedMachineId
        val prov = selectedProvider
        val filtered = allFleetAgents.filter { a ->
            (mId == null || a.machineId == mId) && (prov == null || a.provider == prov)
        }
        agentAdapter.submit(filtered)
        txtEmptyAgents.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun openAgentDetail(agent: AgentSummary) {
        val switched = activeAgent?.id != agent.id || activeAgent?.sourceProfileId != agent.sourceProfileId
        activeAgent = agent
        if (agent.sourceProfileId.isNotBlank()) {
            selectedProfileId = agent.sourceProfileId
            store.activeMachineId = agent.sourceProfileId
        }
        if (switched) {
            activityExpanded = false
            scrollActivityDrawer.visibility = View.GONE
            txtActivityChevron.text = "▾"
        }
        bindApprovalCard(agent)
        bindRunningBanner(agent)
        showScreen(ScreenMode.DETAIL)
        loadMessages(agent.id, agent.sourceProfileId, autoScroll = true)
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

    private fun loadMessages(agentId: String, profileId: String? = activeAgent?.sourceProfileId, autoScroll: Boolean = true) {
        val wasAtBottom = autoScroll || isTranscriptAtBottom()
        scope.launch {
            try {
                val msgs = bridge.fetchMessages(agentId, profileId)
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
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            if (bmp != null) imgAttachedThumb.setImageBitmap(bmp)
            barAttachedPhoto.visibility = View.VISIBLE
        } else {
            barAttachedPhoto.visibility = View.GONE
        }
    }

    private fun sendPendingPhotoDirectly() {
        val photo = pendingPhotoJpeg ?: return
        val target = activeAgent ?: agentAdapter.focusedAgent() ?: return
        setPendingPhoto(null)
        vuMeter.setLoading(true)
        txtPttTarget.text = "${providerLabel(target.provider)} · ${target.name.uppercase()}"
        txtPttStatus.text = "SENDING PHOTO..."
        txtPttSub.text = "Uploading over ${powerHelper.transportLabel()}..."
        viewPttHud.visibility = View.VISIBLE
        scope.launch {
            try {
                val resp = bridge.sendTextPrompt(
                    agentId = target.id,
                    text = "",
                    profileId = target.sourceProfileId,
                    speakReply = store.ttsEnabled,
                    imageJpeg = photo,
                )
                vuMeter.setLoading(false)
                viewPttHud.visibility = View.GONE
                val list = runCatching { bridge.fetchAgents(target.sourceProfileId) }.getOrNull()
                val nextTarget = list?.find { it.id == resp.agentId } ?: target
                refreshAgents()
                openAgentDetail(nextTarget)
                if (store.ttsEnabled && resp.audioUrl != null) {
                    val bytes = bridge.downloadAudio(resp.audioUrl, target.sourceProfileId)
                    audioPlayer.playBytes(bytes)
                }
            } catch (e: Exception) {
                vuMeter.setLoading(false)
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
                    profileId = target.sourceProfileId,
                    imageJpeg = attachedPhoto,
                    speakReply = store.ttsEnabled,
                )
                mainHandler.removeCallbacks(pttStageRunnable)
                vuMeter.setLoading(false)
                viewPttHud.visibility = View.GONE
                val list = runCatching { bridge.fetchAgents(target.sourceProfileId) }.getOrNull()
                val nextTarget = list?.find { it.id == resp.agentId } ?: target
                refreshAgents()
                openAgentDetail(nextTarget)
                if (store.ttsEnabled && resp.audioUrl != null) {
                    val bytes = bridge.downloadAudio(resp.audioUrl, target.sourceProfileId)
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

    private fun updateCameraModeButtons() {
        val activeBg = R.drawable.bg_pill_orange
        val idleBg = R.drawable.bg_pill_dark
        val primaryCol = ContextCompat.getColor(this, R.color.r1_text_primary)
        val mutedCol = ContextCompat.getColor(this, R.color.r1_text_secondary)

        btnModePhoto.setBackgroundResource(if (cameraPurpose == CameraPurpose.ATTACH_PHOTO) activeBg else idleBg)
        btnModePhoto.setTextColor(if (cameraPurpose == CameraPurpose.ATTACH_PHOTO) primaryCol else mutedCol)

        btnModeWebcam.setBackgroundResource(if (cameraPurpose == CameraPurpose.LIVE_WEBCAM) activeBg else idleBg)
        btnModeWebcam.setTextColor(if (cameraPurpose == CameraPurpose.LIVE_WEBCAM) primaryCol else mutedCol)

        btnModeQr.setBackgroundResource(if (cameraPurpose == CameraPurpose.QR_PAIR) activeBg else idleBg)
        btnModeQr.setTextColor(if (cameraPurpose == CameraPurpose.QR_PAIR) primaryCol else mutedCol)
    }

    private fun pushWebcamFrameNow(forceToast: Boolean = false) {
        if (webcamUploading) return
        if (!store.isPaired()) return
        val jpeg = cameraController.captureSnapshotJpeg(cameraTexture) ?: return
        val angle = cameraController.getAngle()
        val profileId = selectedProfileId ?: store.getActiveMachine()?.id
        webcamUploading = true
        scope.launch {
            try {
                val cnt = bridge.uploadWebcamFrame(jpeg, angle, 640, 480, profileId)
                webcamFrameCount = cnt
                if (screenMode == ScreenMode.CAMERA && cameraPurpose == CameraPurpose.LIVE_WEBCAM) {
                    txtCameraBanner.text = "● LIVE WEBCAM · #$cnt · ${angle}° · ${powerHelper.transportLabel()}"
                }
                if (forceToast) {
                    Toast.makeText(this@MainActivity, "Pushed frame #$cnt to bridge", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                if (screenMode == ScreenMode.CAMERA && cameraPurpose == CameraPurpose.LIVE_WEBCAM) {
                    txtCameraBanner.text = "WEBCAM RETRYING · ${e.message?.take(28) ?: "offline"}"
                }
            } finally {
                webcamUploading = false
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
        mainHandler.removeCallbacks(webcamStreamRunnable)
        if (screenMode != ScreenMode.CAMERA) cameraReturnScreen = screenMode
        cameraPurpose = purpose
        updateCameraModeButtons()

        val snapBtn = findViewById<TextView>(R.id.btnCamSnap)
        when (purpose) {
            CameraPurpose.QR_PAIR -> {
                txtCameraBanner.text = "POINT AT PAIRING QR CODE"
                snapBtn.visibility = View.GONE
            }
            CameraPurpose.ATTACH_PHOTO -> {
                txtCameraBanner.text = "SNAP PHOTO FOR AGENT"
                snapBtn.text = "SNAP"
                snapBtn.visibility = View.VISIBLE
            }
            CameraPurpose.LIVE_WEBCAM -> {
                webcamFrameCount = 0
                txtCameraBanner.text = "● STARTING LIVE WEBCAM..."
                snapBtn.text = "PUSH NOW"
                snapBtn.visibility = View.VISIBLE
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                connectLiveSocket(selectedProfileId)
                // Inform active agent that R1 entered Webcam Mode so it can pull frames whenever it wants!
                val notifyTarget = activeAgent ?: agentAdapter.focusedAgent()
                val profileId = notifyTarget?.sourceProfileId?.ifBlank { null } ?: selectedProfileId
                scope.launch {
                    val notified = runCatching {
                        bridge.setWebcamMode(
                            active = true,
                            agentId = notifyTarget?.id,
                            profileId = profileId,
                            notifyAgent = notifyTarget != null,
                        )
                    }.getOrDefault(false)
                    if (notified && screenMode == ScreenMode.CAMERA && cameraPurpose == CameraPurpose.LIVE_WEBCAM) {
                        txtCameraBanner.text = "● LIVE WEBCAM · AGENT NOTIFIED"
                    }
                }
            }
        }
        showScreen(ScreenMode.CAMERA)

        var hintTicks = 0
        val qrHandler: ((String) -> Boolean)? = if (purpose == CameraPurpose.QR_PAIR) {
            { decoded ->
                val payload = ProtocolParser.parsePairing(decoded)
                if (payload == null) {
                    hintTicks = 5
                    txtCameraBanner.text = "USE THE QR FROM R1 PILOT"
                    false
                } else {
                    if (payload.version == 2) {
                        txtCameraBanner.text = "VERIFYING ENCRYPTED HANDSHAKE..."
                        scope.launch {
                            try {
                                val claimed = bridge.claimSecurePairing(payload)
                                val profile = store.upsertMachine(
                                    name = claimed.bridgeName,
                                    primaryUrl = payload.url,
                                    fallbackUrl = payload.fallbackUrl.orEmpty(),
                                    authToken = claimed.token,
                                    deviceId = claimed.deviceId,
                                )
                                store.zeroKeyMode = claimed.zeroKeyMode
                                store.saveProviderKeys(claimed.apiKeys)
                                selectedProfileId = profile.id
                                val modeMsg = if (claimed.zeroKeyMode) "Zero-Key Mode" else "${claimed.apiKeys.size} keys vaulted"
                                Toast.makeText(
                                    this@MainActivity,
                                    "Paired ${claimed.bridgeName} ($modeMsg)",
                                    Toast.LENGTH_LONG
                                ).show()
                                closeCamera()
                                showScreen(ScreenMode.MACHINES)
                                wakeNetworkAndSync()
                            } catch (e: Exception) {
                                closeCamera()
                                dialogShowing = true
                                AlertDialog.Builder(this@MainActivity)
                                    .setTitle("Pairing Failed")
                                    .setMessage(e.message ?: "Could not reach bridge")
                                    .setPositiveButton("Retry QR") { _, _ -> openCamera(CameraPurpose.QR_PAIR) }
                                    .setNegativeButton("Close", null)
                                    .setOnDismissListener { dialogShowing = false }
                                    .show()
                            }
                        }
                    } else {
                        val profile = store.upsertMachine(
                            name = payload.name,
                            primaryUrl = payload.url,
                            fallbackUrl = payload.fallbackUrl.orEmpty(),
                            authToken = payload.token.orEmpty(),
                        )
                        selectedProfileId = profile.id
                        Toast.makeText(this, "Paired ${payload.name}", Toast.LENGTH_SHORT).show()
                        closeCamera()
                        showScreen(ScreenMode.MACHINES)
                        wakeNetworkAndSync()
                    }
                    true
                }
            }
        } else null

        var scanTick = 0
        val onScanTick: (() -> Unit)? = if (purpose == CameraPurpose.QR_PAIR) {
            {
                scanTick++
                val dots = ".".repeat((scanTick % 3) + 1)
                if (hintTicks > 0) {
                    hintTicks--
                } else if (screenMode == ScreenMode.CAMERA && cameraPurpose == CameraPurpose.QR_PAIR) {
                    txtCameraBanner.text = "SCANNING QR$dots"
                }
            }
        } else null

        cameraController.startPreview(
            textureView = cameraTexture,
            angle = CameraMotorController.ANGLE_REAR,
            qrCallback = qrHandler,
            onScanTick = onScanTick,
        )

        if (purpose == CameraPurpose.LIVE_WEBCAM) {
            mainHandler.postDelayed(webcamStreamRunnable, 900L)
        }
    }

    private fun closeCamera() {
        val wasWebcam = cameraPurpose == CameraPurpose.LIVE_WEBCAM
        mainHandler.removeCallbacks(webcamStreamRunnable)
        applyScreenTimeout(store.screenTimeoutIndex) // restore normal timeout after Webcam Mode
        cameraController.stopPreview(stowCamera = true)
        if (wasWebcam) {
            val profileId = activeAgent?.sourceProfileId?.ifBlank { null } ?: selectedProfileId
            scope.launch {
                runCatching { bridge.setWebcamMode(active = false, agentId = activeAgent?.id, profileId = profileId, notifyAgent = false) }
            }
        }
        showScreen(cameraReturnScreen)
    }

    private fun showManualPairDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 8)
        }
        val nameInput = EditText(this).apply {
            hint = "Machine name (e.g. Linux, MacBook)"
        }
        val urlInput = EditText(this).apply {
            hint = "https://...trycloudflare.com or http://192.168.x.x:8765"
        }
        val tokenInput = EditText(this).apply {
            hint = "Bearer token (from config.yaml)"
        }
        layout.addView(nameInput)
        layout.addView(urlInput)
        layout.addView(tokenInput)

        dialogShowing = true
        AlertDialog.Builder(this)
            .setTitle("Add Machine Manually")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                val url = urlInput.text.toString().trim()
                val tok = tokenInput.text.toString().trim()
                if (url.isNotBlank() && tok.isNotBlank()) {
                    val profile = store.upsertMachine(
                        name = nameInput.text.toString().trim().ifBlank { "Remote" },
                        primaryUrl = url,
                        fallbackUrl = "",
                        authToken = tok,
                    )
                    selectedProfileId = profile.id
                    refreshSettingsLabels()
                    showScreen(ScreenMode.MACHINES)
                    wakeNetworkAndSync()
                }
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { dialogShowing = false }
            .show()
    }
}
