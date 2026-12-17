package io.github.zhzy0077.katadroid.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import io.github.zhzy0077.katadroid.MainActivity
import io.github.zhzy0077.katadroid.NpuProbe
import io.github.zhzy0077.katadroid.R
import io.github.zhzy0077.katadroid.engine.AnalysisController
import io.github.zhzy0077.katadroid.engine.AnalysisPosition
import io.github.zhzy0077.katadroid.engine.EnginePhase
import io.github.zhzy0077.katadroid.engine.EngineUiState
import io.github.zhzy0077.katadroid.engine.FileAnalysisStore
import io.github.zhzy0077.katadroid.engine.KataGoModel
import io.github.zhzy0077.katadroid.engine.KataGoSession
import io.github.zhzy0077.katadroid.engine.PositionAnalysis
import io.github.zhzy0077.katadroid.engine.openSelectedSession
import io.github.zhzy0077.katadroid.sgf.SgfCodec
import io.github.zhzy0077.katadroid.sgf.SgfNode
import io.github.zhzy0077.katadroid.sgf.pointSgf
import io.github.zhzy0077.katadroid.ui.AppPreferences
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class LocalAssistantStatus(@param:StringRes val labelRes: Int) {
    STOPPED(R.string.assistant_status_stopped),
    AUTO_LOCATING(R.string.assistant_status_auto_locating),
    WAITING_CALIBRATION(R.string.assistant_status_calibrating),
    RECOGNIZING(R.string.assistant_status_recognizing),
    REVIEW_BOARD(R.string.assistant_status_review),
    ANALYZING(R.string.assistant_status_analyzing),
    READY(R.string.assistant_status_ready),
    PAUSED(R.string.assistant_status_paused),
    ERROR(R.string.assistant_status_error),
}

internal data class MoveHistoryEntry(
    val moveNumber: Int,
    val player: Int,
    val delta: Float?,
    val move: Int? = null,
)

internal data class LocalAssistantUiState(
    val running: Boolean = false,
    val status: LocalAssistantStatus = LocalAssistantStatus.STOPPED,
    val blackStones: Int = 0,
    val whiteStones: Int = 0,
    val unknownStones: Int = 0,
    val visits: Int = 0,
    val boardSize: Int = 19,
    val error: String? = null,
    val moveHistory: List<MoveHistoryEntry> = emptyList(),
)

/** MediaProjection and all recognition stay in this process; no frames are persisted or sent elsewhere. */
internal class LocalAssistantService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var captureThread: HandlerThread
    private lateinit var captureHandler: Handler
    private lateinit var controller: AnalysisController
    private lateinit var windowManager: WindowManager
    private lateinit var overlayView: AssistantOverlayView
    private lateinit var overlayParams: WindowManager.LayoutParams
    private lateinit var controlView: LinearLayout
    private lateinit var controlParams: WindowManager.LayoutParams
    private lateinit var statusView: TextView
    private lateinit var previewView: AssistantBoardPreviewView
    private lateinit var calibrateButton: Button
    private lateinit var minimizeButton: Button
    private lateinit var turnAutoButton: Button
    private lateinit var turnBlackButton: Button
    private lateinit var turnWhiteButton: Button
    private lateinit var exportButton: Button
    private lateinit var resizeHandle: Button
    private lateinit var moveListPanel: LinearLayout
    private lateinit var moveListHeader: TextView
    private lateinit var moveListScroll: ScrollView
    private lateinit var moveListContainer: LinearLayout

    /** One detected move and the win-rate swing attributed to it, from the mover's perspective. */
    private data class MoveRecord(
        val moveNumber: Int,
        val player: Int,
        val move: Int?,
        val beforeWinRate: Float?,
        var afterWinRate: Float?,
    )

    private val moveHistory = mutableListOf<MoveRecord>()
    private var moveNumberCounter = 0
    private var lastMoveTrackBoard: RecognizedBoard? = null
    private var lastCompletedBlackWinRate: Float? = null
    @Volatile private var panelMinimized = false
    @Volatile private var panelScale = AssistantPreferences.DEFAULT_PANEL_SCALE
    // Which side is to move. AUTO alternates from the stone counts; BLACK/WHITE let the user anchor
    // the turn once and advance automatically as moves are detected, so it stays right to the end.
    @Volatile private var sideToMove = NextPlayerMode.AUTO
    private var renderedMoveHistory: List<MoveHistoryEntry> = emptyList()

    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: android.hardware.display.VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var displayWidth = 0
    private var displayHeight = 0
    @Volatile private var running = false
    @Volatile private var appForeground = true
    @Volatile private var calibrating = false
    @Volatile private var calibrated = false
    @Volatile private var calibration: BoardCalibration? = null
    @Volatile private var refinedCalibration: BoardCalibration? = null
    @Volatile private var refineAttemptsLeft = 0
    @Volatile private var displayedCandidates: Set<Int> = emptySet()
    @Volatile private var hintMode = AssistantHintMode.FULL
    @Volatile private var quarterTurns = 0
    private var lastCaptureAt = 0L
    private var lastCleanCaptureAt = 0L
    private var lastAutoLocateAt = 0L
    @Volatile private var needsAutoLocate = false
    @Volatile private var manualCalibrationRequested = false
    private var autoLocateFailures = 0
    private var lowSupportStreak = 0
    private var lastRealignAt = 0L
    // Only a frame confirmed in this session (auto-detected or finished by hand) may be used as a
    // fallback; a rectangle saved by an older session belongs to a board we cannot vouch for.
    @Volatile private var calibratedThisSession = false
    // The opaque control panel is captured with the board, so crossings underneath it must keep
    // their last verified value instead of reading the panel's cream background as white stones.
    @Volatile private var panelBounds: RectF? = null
    @Volatile private var captureInFlight = false
    @Volatile private var captureInFlightSince = 0L
    @Volatile private var scanIntervalMs = AssistantPreferences.DEFAULT_SCAN_INTERVAL_MS.toLong()
    @Volatile private var panelRecapture = true
    private var emptyFrameStreak = 0
    @Volatile private var recognitionGeneration = 0L
    @Volatile private var pendingBoard: RecognizedBoard? = null
    @Volatile private var currentPosition: AnalysisPosition? = null
    private var currentAnalysis: PositionAnalysis? = null
    private var terminalError: String? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        KataGoModel.refresh(this)
        windowManager = getSystemService(WindowManager::class.java)
        val bounds = windowManager.maximumWindowMetrics.bounds
        displayWidth = bounds.width()
        displayHeight = bounds.height()
        // Recognition shares the CPU with the search. A display-level priority keeps frames from
        // waiting behind the engine's worker thread so the preview tracks the real board.
        captureThread = HandlerThread("katadroid-screen-recognition", Process.THREAD_PRIORITY_DISPLAY)
        captureThread.start()
        captureHandler = Handler(captureThread.looper)
        controller = AnalysisController(
            factory = { config ->
                openSelectedSession(config, NpuProbe.hasRuntimeLibraries(this)) { accelerator ->
                    KataGoSession.open(this, accelerator, config.model)
                }
            },
            store = FileAnalysisStore(File(filesDir, "assistant-analysis-cache.json")),
        )
        scope.launch { controller.state.collect { renderEngine(it) } }
        scope.launch { mutableUiState.collect { renderControls(it) } }
        scanIntervalMs = AssistantPreferences.scanIntervalMs(this).toLong()
        panelRecapture = AssistantPreferences.panelRecapture(this)
        hintMode = AssistantPreferences.hintMode(this)
        panelScale = AssistantPreferences.panelScale(this)
        sideToMove = AssistantPreferences.nextPlayer(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_START -> if (!running) startAssistant(intent)
        }
        return START_NOT_STICKY
    }

    private fun startAssistant(intent: Intent) {
        if (!Settings.canDrawOverlays(this)) {
            fail(getString(R.string.assistant_overlay_required))
            return
        }
        val resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        if (resultData == null) {
            fail(getString(R.string.assistant_capture_required))
            return
        }
        try {
            createNotificationChannel()
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            running = true
            calibrated = AssistantPreferences.calibrated(this)
            quarterTurns = AssistantPreferences.quarterTurns(this)
            calibration = AssistantPreferences.loadCalibration(this, displayWidth, displayHeight)
            resetRefinement()
            createOverlays()
            val manager = getSystemService(MediaProjectionManager::class.java)
            projection = manager.getMediaProjection(resultCode, resultData)
            val callback = object : MediaProjection.Callback() {
                override fun onStop() { mainHandler.post { if (running) stopSelf() } }
            }
            projectionCallback = callback
            projection?.registerCallback(callback, mainHandler)
            val reader = ImageReader.newInstance(displayWidth, displayHeight, PixelFormat.RGBA_8888, 2)
            imageReader = reader
            reader.setOnImageAvailableListener({ onFrameAvailable(it) }, captureHandler)
            virtualDisplay = projection?.createVirtualDisplay(
                "KataDroid local assistant", displayWidth, displayHeight, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, captureHandler,
            )
            publishState {
                it.copy(running = true, boardSize = AssistantPreferences.boardSize(applicationContext),
                    status = LocalAssistantStatus.AUTO_LOCATING)
            }
            // Always verify the saved frame against the screen we are about to watch. Switching
            // games/apps keeps the old rectangle, which is exactly how recognition used to break.
            needsAutoLocate = true
            lastAutoLocateAt = 0L
        } catch (error: Exception) {
            Log.e("KataDroidAssistant", "Unable to start local assistant", error)
            fail(error.message ?: getString(R.string.assistant_start_failed))
        }
    }

    private fun createOverlays() {
        overlayView = AssistantOverlayView(this)
        // No FLAG_SECURE here: a protected full-screen window becomes an opaque black rectangle in
        // MediaProjection frames, which hides the board from recognition entirely.
        overlayParams = WindowManager.LayoutParams(
            displayWidth, displayHeight, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        overlayView.onCalibrationChanged = { value ->
            calibration = value
            resetRefinement()
            AssistantPreferences.saveCalibration(this, value, complete = false)
        }
        windowManager.addView(overlayView, overlayParams)

        controlView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(10), dp(4), dp(4), dp(8))
            background = GradientDrawable().apply {
                setColor(0xF2F7F5F0.toInt())
                cornerRadius = dp(18).toFloat()
            }
            elevation = dp(8).toFloat()
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusView = TextView(this).apply {
            setTextColor(0xFF24352B.toInt())
            textSize = 12f
            maxWidth = dp(150)
            setPadding(dp(4), 0, dp(6), 0)
        }
        buttons.addView(statusView)
        calibrateButton = Button(this).apply {
            setText(R.string.assistant_calibrate)
            setOnClickListener { if (calibrating) finishCalibration() else startCalibration() }
        }
        buttons.addView(calibrateButton)
        buttons.addView(Button(this).apply {
            setText(R.string.assistant_stop)
            setOnClickListener { stopSelf() }
        })
        minimizeButton = Button(this).apply {
            setText(R.string.assistant_minimize)
            setOnClickListener {
                panelMinimized = !panelMinimized
                applyPanelLayout()
            }
        }
        buttons.addView(minimizeButton)
        controlView.addView(buttons)
        controlView.addView(createOptionsRow())
        previewView = AssistantBoardPreviewView(this)
        previewView.update(null, null, boardSize = effectiveCalibration().boardSize)
        previewView.setScaleFactor(panelScale)
        controlView.addView(previewView)
        moveListHeader = TextView(this).apply {
            setText(R.string.assistant_move_list_title)
            setTextColor(0xFF6B6B6B.toInt())
            textSize = 10f
            setPadding(dp(6), dp(4), dp(6), dp(1))
        }
        moveListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        moveListScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(moveListContainer)
        }
        moveListPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(moveListHeader)
            addView(moveListScroll)
            visibility = View.GONE
        }
        controlView.addView(moveListPanel)
        controlParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = dp(8)
        }
        installPanelDragging()
        windowManager.addView(controlView, controlParams)
        overlayView.update(effectiveCalibration(), quarterTurns, null, null, true)
        updateOverlayVisibility()
        applyPanelLayout()
    }

    /** Turn anchor, game-record export and the resize handle share one compact row. */
    private fun createOptionsRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, 0)
        }
        turnAutoButton = compactButton(R.string.mode_auto) { selectSideToMove(NextPlayerMode.AUTO) }
        turnBlackButton = compactButton(R.string.black) { selectSideToMove(NextPlayerMode.BLACK) }
        turnWhiteButton = compactButton(R.string.white) { selectSideToMove(NextPlayerMode.WHITE) }
        row.addView(turnAutoButton)
        row.addView(turnBlackButton)
        row.addView(turnWhiteButton)
        exportButton = compactButton(R.string.assistant_export_sgf) { exportGameRecord() }
        row.addView(exportButton)
        resizeHandle = compactButton(R.string.assistant_resize) {}
        installResizeHandle()
        row.addView(resizeHandle)
        styleSideToMoveButtons()
        return row
    }

    private fun compactButton(@StringRes textRes: Int, onClick: () -> Unit): Button = Button(this).apply {
        setText(textRes)
        textSize = 11f
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        setPadding(dp(6), dp(2), dp(6), dp(2))
        setOnClickListener { onClick() }
    }

    /** Anchors the side to move; in manual mode it then advances with each detected move. */
    private fun selectSideToMove(mode: NextPlayerMode) {
        sideToMove = mode
        AssistantPreferences.setNextPlayer(this, mode)
        styleSideToMoveButtons()
        val settings = AppPreferences.load(this)
        currentPosition = pendingBoard?.toPosition(mode, settings.rules, settings.komi)
        currentAnalysis = null
        updateAnalysisTarget()
    }

    private fun styleSideToMoveButtons() {
        if (!::turnAutoButton.isInitialized) return
        fun style(button: Button, active: Boolean) {
            button.alpha = if (active) 1f else 0.45f
            button.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        }
        style(turnAutoButton, sideToMove == NextPlayerMode.AUTO)
        style(turnBlackButton, sideToMove == NextPlayerMode.BLACK)
        style(turnWhiteButton, sideToMove == NextPlayerMode.WHITE)
    }

    private fun installResizeHandle() {
        var startX = 0f
        var startScale = panelScale
        var dragging = false
        resizeHandle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startScale = panelScale
                    dragging = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (dragging) {
                        // Drag right to grow, left to shrink; ~220 dp of travel doubles the panel.
                        applyPanelScale(startScale * (1f + (event.rawX - startX) / dp(220)))
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        AssistantPreferences.setPanelScale(this, panelScale)
                        lastCleanCaptureAt = 0L
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun applyPanelScale(value: Float) {
        panelScale = value.coerceIn(AssistantPreferences.MIN_PANEL_SCALE, AssistantPreferences.MAX_PANEL_SCALE)
        if (::previewView.isInitialized) previewView.setScaleFactor(panelScale)
        if (::controlView.isInitialized) windowManager.updateViewLayout(controlView, controlParams)
    }

    /** Advance a manually anchored turn so the choice stays correct for the whole game. */
    private fun advanceSideToMove(detected: DetectedMove) {
        if (detected.move == null) return
        val next = when (sideToMove) {
            NextPlayerMode.BLACK -> NextPlayerMode.WHITE
            NextPlayerMode.WHITE -> NextPlayerMode.BLACK
            NextPlayerMode.AUTO -> return
        }
        sideToMove = next
        AssistantPreferences.setNextPlayer(this, next)
        styleSideToMoveButtons()
    }

    private fun exportGameRecord() {
        if (effectiveCalibration().boardSize != 19) {
            toast(getString(R.string.assistant_export_unsupported))
            return
        }
        val moves = moveHistory.filter { it.move != null }
        if (moves.isEmpty()) {
            toast(getString(R.string.assistant_export_empty))
            return
        }
        val name = "KataDroid-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.sgf"
        val result = runCatching { saveGameRecord(name, buildSgf(moves)) }
        toast(result.fold(
            onSuccess = { location -> getString(R.string.assistant_export_saved, location) },
            onFailure = { getString(R.string.assistant_export_failed) },
        ))
    }

    private fun buildSgf(moves: List<MoveRecord>): String {
        val settings = AppPreferences.load(this)
        val root = SgfNode(linkedMapOf(
            "FF" to listOf("4"), "GM" to listOf("1"), "SZ" to listOf("19"),
            "CA" to listOf("UTF-8"), "AP" to listOf("KataDroid:1.0"),
            "RU" to listOf(settings.rules.id), "KM" to listOf(settings.komi.toString()),
        ))
        var node = root
        for (record in moves) {
            val point = record.move ?: continue
            if (point !in 0 until 361) continue
            val child = SgfNode(linkedMapOf((if (record.player == 1) "B" else "W") to listOf(pointSgf(point))))
            node.children += child
            node = child
        }
        return SgfCodec.encode(root)
    }

    /** Saves to the shared Downloads collection, falling back to app storage when unavailable. */
    private fun saveGameRecord(name: String, content: String): String {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/x-go-sgf")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = runCatching { contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }
            .getOrNull()
        if (uri != null) {
            try {
                contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
                    ?: throw java.io.IOException("No output stream")
                val ready = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                contentResolver.update(uri, ready, null, null)
                return getString(R.string.assistant_export_downloads, name)
            } catch (error: Exception) {
                runCatching { contentResolver.delete(uri, null, null) }
                throw error
            }
        }
        val directory = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
        val file = File(directory, name)
        file.writeBytes(bytes)
        return file.absolutePath
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun installPanelDragging() {
        var startX = 0
        var startY = 0
        var startRawX = 0f
        var startRawY = 0f
        val listener = View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = controlParams.x; startY = controlParams.y
                    startRawX = event.rawX; startRawY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    controlParams.x = startX + (event.rawX - startRawX).roundToInt()
                    controlParams.y = startY + (event.rawY - startRawY).roundToInt()
                    windowManager.updateViewLayout(controlView, controlParams)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    // Crossings under the panel just changed; take one clean frame soon.
                    lastCleanCaptureAt = 0L
                    false
                }
                else -> false
            }
        }
        statusView.setOnTouchListener(listener)
        previewView.setOnTouchListener(listener)
    }

    private fun startCalibration() {
        if (!running || appForeground) return
        // Try automatic grid detection first; manual handles remain the fallback.
        manualCalibrationRequested = true
        autoLocateFailures = 0
        needsAutoLocate = true
        lastAutoLocateAt = 0L
        publishState { it.copy(status = LocalAssistantStatus.AUTO_LOCATING) }
    }

    private fun enterManualCalibration() {
        if (!running || appForeground) return
        manualCalibrationRequested = false
        needsAutoLocate = false
        calibrating = true
        resetRefinement()
        resetRecognition()
        overlayView.setCalibrating(true)
        overlayParams.flags = overlayParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        windowManager.updateViewLayout(overlayView, overlayParams)
        calibrateButton.setText(R.string.assistant_finish)
        publishState { it.copy(status = LocalAssistantStatus.WAITING_CALIBRATION, visits = 0) }
    }

    private fun finishCalibration() {
        if (!calibrating) return
        AssistantPreferences.saveCalibration(this, checkNotNull(calibration), complete = true)
        calibrated = true
        calibratedThisSession = true
        calibrating = false
        overlayView.setCalibrating(false)
        overlayParams.flags = overlayParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        windowManager.updateViewLayout(overlayView, overlayParams)
        calibrateButton.setText(R.string.assistant_calibrate)
        resetRefinement()
        resetRecognition()
        publishState { it.copy(status = LocalAssistantStatus.RECOGNIZING) }
    }

    private fun onFrameAvailable(reader: ImageReader) {
        if (!running || appForeground) {
            drain(reader)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (captureInFlight) {
            // The panel-hiding and auto-locate captures resume through the main thread. If that hop
            // is ever lost the gate would stay closed and recognition would freeze for good, so
            // reopen it: a capture that finally runs is discarded by its generation check anyway.
            if (now - captureInFlightSince < CAPTURE_STALL_TIMEOUT_MS) {
                drain(reader)
                return
            }
            captureInFlight = false
            Log.w("KataDroidAssistant", "Reopened a board capture that never returned")
            mainHandler.post { if (::controlView.isInitialized) controlView.visibility = View.VISIBLE }
        }
        if (needsAutoLocate) {
            val interval = if (autoLocateFailures >= AUTO_LOCATE_SLOW_AFTER) {
                AUTO_LOCATE_SLOW_INTERVAL_MS
            } else {
                AUTO_LOCATE_INTERVAL_MS
            }
            if (now - lastAutoLocateAt < interval) {
                drain(reader)
                return
            }
            lastAutoLocateAt = now
            captureInFlight = true
            captureInFlightSince = now
            if (autoLocateFailures < AUTO_LOCATE_HIDE_ATTEMPTS) {
                // The opaque panel hides part of the board; hide it for the locating frame. The
                // capture stays inside this main-thread hop so the frame is read only after the
                // panel is gone; if the hop itself is delayed the stall timeout reopens the gate.
                mainHandler.post {
                    if (::controlView.isInitialized) controlView.visibility = View.INVISIBLE
                    captureHandler.postDelayed({
                        captureFrame(
                            reader, protectCandidates = false, protectPanel = false,
                            restoreOverlay = true, autoLocate = true,
                        )
                    }, OVERLAY_HIDE_MS)
                }
            } else {
                captureFrame(
                    reader, protectCandidates = false, protectPanel = false,
                    restoreOverlay = false, autoLocate = true,
                )
            }
            return
        }
        if (calibrating) {
            drain(reader)
            return
        }
        val candidatesShown = displayedCandidates.isNotEmpty()
        // Only the opaque panel can hide crossings — candidate markers are compensated through
        // protectCandidates. Hiding the panel just because markers exist made it blink visibly.
        val cleanDue = panelRecapture && now - lastCleanCaptureAt >= CLEAN_CAPTURE_INTERVAL_MS &&
            panelOverlapsBoard(effectiveCalibration())
        if (!cleanDue && now - lastCaptureAt < scanIntervalMs) {
            drain(reader)
            return
        }
        lastCaptureAt = now
        captureInFlight = true
        captureInFlightSince = now
        if (cleanDue) {
            // Crossings under the panel cannot be read while it is visible. Hide it for one frame;
            // candidate markers stay on screen and keep their previous value instead. The capture
            // stays inside this main-thread hop so the frame is read only after the panel is gone;
            // if the hop itself is delayed the stall timeout reopens the gate.
            lastCleanCaptureAt = now
            mainHandler.post {
                if (::controlView.isInitialized) controlView.visibility = View.INVISIBLE
                captureHandler.postDelayed({
                    captureFrame(
                        reader, protectCandidates = candidatesShown, protectPanel = false,
                        restoreOverlay = true,
                    )
                }, OVERLAY_HIDE_MS)
            }
        } else {
            captureFrame(
                reader, protectCandidates = candidatesShown, protectPanel = true,
                restoreOverlay = false,
            )
        }
    }

    private fun captureFrame(
        reader: ImageReader,
        protectCandidates: Boolean,
        protectPanel: Boolean,
        restoreOverlay: Boolean,
        autoLocate: Boolean = false,
    ) {
        val generation = recognitionGeneration
        var bitmap: Bitmap? = null
        var image: Image? = null
        try {
            image = reader.acquireLatestImage() ?: return
            bitmap = bitmap(image)
            if (autoLocate) {
                val located = BoardAutoLocator.locateBest(bitmap, effectiveCalibration().boardSize)
                mainHandler.post {
                    if (generation != recognitionGeneration || !running || appForeground) return@post
                    applyAutoCalibration(located)
                }
                return
            }
            val calibrationNow = effectiveCalibration()
            val support = BoardGridLocator.support(
                bitmap.width, bitmap.height, calibrationNow,
            ) { x, y -> bitmap.getPixel(x, y) }
            if (support < MIN_GRID_SUPPORT) {
                lowSupportStreak++
                // Stones hide the grid lines they sit on, so weak evidence is normal on a full
                // board. Nudge the frame instead of dropping frames: dropping them stalled
                // recognition exactly when the board was busiest and forced a manual calibration.
                if (lowSupportStreak >= SUPPORT_FAILURES) {
                    lowSupportStreak = 0
                    realignGrid(bitmap, calibrationNow)
                }
            } else {
                lowSupportStreak = 0
            }
            val refined = refineGridOnce(bitmap)
            val recognized = BoardRecognizer.recognize(bitmap, refined, quarterTurns)
            mainHandler.post {
                if (generation == recognitionGeneration && running && !appForeground && !calibrating && calibrated) {
                    processBoard(recognized, protectCandidates, protectPanel)
                }
            }
        } catch (error: Exception) {
            Log.e("KataDroidAssistant", "Unable to recognize the current board", error)
            mainHandler.post {
                if (generation == recognitionGeneration && running && !calibrating) {
                    fail(error.message ?: getString(R.string.assistant_recognition_failed))
                }
            }
        } finally {
            bitmap?.recycle()
            image?.close()
            if (restoreOverlay) mainHandler.post { updateOverlayVisibility() }
            captureInFlight = false
        }
    }

    private fun applyAutoCalibration(located: BoardCalibration?) {
        if (located != null) {
            if (located.boardSize != AssistantPreferences.boardSize(this)) {
                AssistantPreferences.setBoardSize(this, located.boardSize)
            }
            calibration = located
            refinedCalibration = located
            refineAttemptsLeft = 0
            autoLocateFailures = 0
            lowSupportStreak = 0
            calibrated = true
            calibratedThisSession = true
            needsAutoLocate = false
            manualCalibrationRequested = false
            AssistantPreferences.saveCalibration(this, located, complete = true)
            resetRecognition()
            updatePanelBounds()
            publishState {
                it.copy(status = LocalAssistantStatus.RECOGNIZING, boardSize = located.boardSize,
                    visits = 0, error = null)
            }
            return
        }
        autoLocateFailures++
        if (manualCalibrationRequested && autoLocateFailures >= AUTO_CALIBRATE_ATTEMPTS) {
            manualCalibrationRequested = false
            enterManualCalibration()
            return
        }
        if (calibratedThisSession && autoLocateFailures >= AUTO_LOCATE_GIVE_UP) {
            // Extremely low-contrast lines can never be auto-detected. Keep the frame that was
            // verified earlier this session instead of leaving the assistant permanently blind.
            needsAutoLocate = false
            lowSupportStreak = 0
            publishState { it.copy(status = LocalAssistantStatus.RECOGNIZING) }
            return
        }
        // Keep retrying while the board is hidden by a dialog, animation, or transition.
        publishState { it.copy(status = LocalAssistantStatus.AUTO_LOCATING) }
    }

    private fun drain(reader: ImageReader) {
        reader.acquireLatestImage()?.close()
    }

    /**
     * Refines the manual frame once per calibration. The result is cached and never written back to
     * the saved calibration, so recognition cannot drift and manual handles always win.
     */
    private fun refineGridOnce(bitmap: Bitmap): BoardCalibration {
        val manual = checkNotNull(calibration)
        refinedCalibration?.let { return it }
        if (refineAttemptsLeft <= 0) return manual
        refineAttemptsLeft--
        val located = BoardGridLocator.locate(bitmap.width, bitmap.height, manual) { x, y ->
            bitmap.getPixel(x, y)
        }
        if (located != null) refinedCalibration = located
        return refinedCalibration ?: manual
    }

    private fun effectiveCalibration(): BoardCalibration = refinedCalibration ?: checkNotNull(calibration)

    /**
     * One throttled nudge attempt when the grid evidence is weak. Recognition keeps running with
     * the current frame meanwhile, so a busy board cannot block updates.
     */
    private fun realignGrid(bitmap: Bitmap, current: BoardCalibration) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRealignAt < REALIGN_INTERVAL_MS) return
        lastRealignAt = now
        val located = BoardGridLocator.locate(bitmap.width, bitmap.height, current) { x, y ->
            bitmap.getPixel(x, y)
        } ?: return
        refinedCalibration = located
        // Keep the accepted nudge; the one-shot refinement pass would otherwise move it back.
        refineAttemptsLeft = 0
    }

    private fun resetRefinement() {
        refinedCalibration = null
        refineAttemptsLeft = REFINE_ATTEMPTS
        lastRealignAt = 0L
    }

    private fun processBoard(
        recognized: RecognizedBoard,
        protectCandidates: Boolean,
        protectPanel: Boolean,
    ) {
        updatePanelBounds()
        val previous = pendingBoard
        val protected = HashSet<Int>()
        if (protectCandidates) protected.addAll(displayedCandidates)
        // Our guidance is captured together with the board. The area-mode mist tints a whole cluster
        // of crossings, so reading them back flipped a crossing, reset the analysis, cleared the
        // mist and looped "waiting → analyzing → annotate". Keep the crossings the overlay painted,
        // but only where the tint was misread: a crossing that still reads as a solid stone is a
        // real move played under the translucent hint and must not be masked.
        if (::overlayView.isInitialized) {
            for (move in overlayView.drawnMoves()) {
                if (move in recognized.colors.indices && recognized.colors[move] !in 1..2) {
                    protected.add(move)
                }
            }
        }
        if (protectPanel) protected.addAll(occludedMoves(effectiveCalibration()))
        val board = if (protected.isEmpty()) recognized else recognized.keepProtected(previous, protected)
        if (board.isEmptyBoard() && previous?.isEmptyBoard() == false) {
            // A single empty frame is usually a black capture frame or a transition, not a cleared board.
            emptyFrameStreak++
            if (emptyFrameStreak < 2) return
        } else {
            emptyFrameStreak = 0
        }
        val unchanged = previous?.colors == board.colors
        // Unknown (3) and empty (0) are both analysed as empty, so a crossing flickering between
        // them must not throw away the running analysis and restart "waiting → analysing".
        val positionStable = !board.changesAnalysedPosition(previous)
        pendingBoard = board
        trackMoveHistory(board, unchanged)
        val result = currentAnalysis?.takeIf { positionStable && it.position == currentPosition }
        val safeResult = result?.let { board.filterUnsafeCandidates(it) }
        val showCandidates = AppPreferences.load(this).candidates
        // Only the full mode paints move markers; the area ring and "off" do not cover crossings.
        displayedCandidates = if (showCandidates && hintMode == AssistantHintMode.FULL && safeResult != null) {
            safeResult.candidates.map { it.move }.filter { it in board.colors.indices }.toSet()
        } else {
            emptySet()
        }
        overlayView.update(effectiveCalibration(), quarterTurns, board, result, showCandidates, hintMode)
        previewView.update(board, result, quarterTurns)
        if (!positionStable) {
            currentPosition = null
            updateAnalysisTarget()
            publishState {
                it.copy(status = LocalAssistantStatus.RECOGNIZING,
                    blackStones = board.blackCount, whiteStones = board.whiteCount,
                    unknownStones = board.unknownCount, visits = 0, error = null)
            }
            return
        }
        publishState {
            it.copy(blackStones = board.blackCount, whiteStones = board.whiteCount,
                unknownStones = board.unknownCount)
        }
        val settings = AppPreferences.load(this)
        val position = board.toPosition(sideToMove, settings.rules, settings.komi)
        publishState {
            it.copy(blackStones = board.blackCount, whiteStones = board.whiteCount,
                unknownStones = board.unknownCount)
        }
        if (position != currentPosition) {
            currentPosition = position
            updateAnalysisTarget()
        }
    }

    /** Screen bounds of the opaque control panel, refreshed from its real window position. */
    private fun updatePanelBounds() {
        if (!::controlView.isInitialized || !controlView.isLaidOut || controlView.width <= 0 ||
            controlView.height <= 0
        ) {
            panelBounds = null
            return
        }
        val location = IntArray(2)
        controlView.getLocationOnScreen(location)
        panelBounds = RectF(
            location[0].toFloat(),
            location[1].toFloat(),
            (location[0] + controlView.width).toFloat(),
            (location[1] + controlView.height).toFloat(),
        )
    }

    /** Crossings hidden by the panel (or by a candidate marker) must not be re-read from the frame. */
    private fun occludedMoves(calibration: BoardCalibration): Set<Int> {
        val bounds = panelBounds ?: return emptySet()
        val intervals = calibration.boardSize - 1
        val spacing = min(
            (calibration.right - calibration.left) * displayWidth / intervals,
            (calibration.bottom - calibration.top) * displayHeight / intervals,
        )
        val expanded = RectF(bounds)
        expanded.inset(-spacing * 0.5f, -spacing * 0.5f)
        val moves = HashSet<Int>()
        for (move in 0 until calibration.boardSize * calibration.boardSize) {
            val point = calibration.point(move, displayWidth, displayHeight, quarterTurns)
            if (expanded.contains(point.x, point.y)) moves.add(move)
        }
        return moves
    }

    private fun panelOverlapsBoard(calibration: BoardCalibration): Boolean {
        val bounds = panelBounds ?: return false
        val board = RectF(
            calibration.left * displayWidth,
            calibration.top * displayHeight,
            calibration.right * displayWidth,
            calibration.bottom * displayHeight,
        )
        return RectF.intersects(bounds, board)
    }

    private fun bitmap(image: Image): Bitmap {
        val plane = image.planes.first()
        check(plane.pixelStride == 4) { "Unsupported screen capture pixel layout" }
        val rowWidth = plane.rowStride / plane.pixelStride
        val padded = Bitmap.createBitmap(rowWidth, image.height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(plane.buffer)
        if (rowWidth == image.width) return padded
        return Bitmap.createBitmap(padded, 0, 0, image.width, image.height).also { padded.recycle() }
    }

    private fun updateAnalysisTarget() {
        val settings = AppPreferences.load(this)
        controller.setTarget(
            currentPosition, enabled = true,
            visible = running && !appForeground && !calibrating && currentPosition != null,
            maxVisits = settings.maxVisits, config = settings.engineConfig,
        )
    }

    private fun renderEngine(state: EngineUiState) {
        if (!::overlayView.isInitialized) return
        val position = currentPosition
        val mode = hintMode
        val result = position?.let { target ->
            if (mode == AssistantHintMode.AREA) {
                // Wait for a finished analysis so the ring appears once, on a settled best move,
                // instead of popping up and wandering while the search is still streaming.
                state.completedAnalysis?.takeIf { it.position == target }
            } else {
                state.liveAnalysis?.takeIf { it.position == target }
                    ?: state.completedAnalysis?.takeIf { it.position == target }
                    ?: state.analyses[target.key]
            }
        }
        // Win-rate history uses the finished analysis only: a settled value per position, not the
        // fluctuating live estimate, so each move's delta is stable once analysis finishes.
        position?.let { target ->
            state.completedAnalysis?.takeIf { it.position == target }?.let { completed ->
                recordCompletedWinrate(completed.blackWinRate)
            }
        }
        val showCandidates = AppPreferences.load(this).candidates
        currentAnalysis = result
        val safeResult = result?.let { analysis ->
            pendingBoard?.filterUnsafeCandidates(analysis) ?: analysis
        }
        displayedCandidates = if (showCandidates && mode == AssistantHintMode.FULL && safeResult != null) {
            safeResult.candidates.map { it.move }.filter { it in 0 until (position?.pass ?: 0) }.toSet()
        } else {
            emptySet()
        }
        overlayView.update(effectiveCalibration(), quarterTurns, pendingBoard, result, showCandidates, mode)
        previewView.update(pendingBoard, result, quarterTurns)
        when {
            appForeground -> publishState { it.copy(status = LocalAssistantStatus.PAUSED) }
            calibrating -> publishState { it.copy(status = LocalAssistantStatus.WAITING_CALIBRATION) }
            !calibrated -> publishState { it.copy(status = LocalAssistantStatus.AUTO_LOCATING) }
            state.phase == EnginePhase.ERROR -> publishState {
                it.copy(status = LocalAssistantStatus.ERROR, error = state.error)
            }
            result != null -> publishState {
                it.copy(status = if ((pendingBoard?.unknownCount ?: 0) > 0) LocalAssistantStatus.REVIEW_BOARD
                    else LocalAssistantStatus.READY, visits = result.visits, error = null)
            }
            position != null && state.phase in listOf(EnginePhase.STARTING, EnginePhase.ANALYZING) -> publishState {
                it.copy(status = LocalAssistantStatus.ANALYZING, visits = 0)
            }
        }
    }

    private fun renderControls(state: LocalAssistantUiState) {
        if (!::statusView.isInitialized) return
        val status = getString(state.status.labelRes)
        statusView.text = if (state.status == LocalAssistantStatus.ERROR && state.error != null)
            getString(R.string.assistant_error_format, status, state.error.take(80))
        else getString(R.string.assistant_status_format, status, state.blackStones, state.whiteStones,
            state.unknownStones, state.visits)
        if (state.moveHistory !== renderedMoveHistory) {
            renderedMoveHistory = state.moveHistory
            renderMoveList(state.moveHistory)
        }
    }

    private fun publishMoveHistory() {
        val entries = moveHistory.map { record ->
            MoveHistoryEntry(record.moveNumber, record.player,
                winrateDelta(record.player, record.beforeWinRate, record.afterWinRate), record.move)
        }
        publishState { it.copy(moveHistory = entries) }
    }

    /**
     * A move is only recorded once the new board has stayed identical for two frames, so a single
     * glitchy frame cannot insert a phantom move. [stable] is true when this frame matches the
     * previous one.
     */
    private fun trackMoveHistory(board: RecognizedBoard, stable: Boolean) {
        if (!stable) return
        val last = lastMoveTrackBoard
        if (last == null) {
            moveNumberCounter = board.blackCount + board.whiteCount
            lastMoveTrackBoard = board
            return
        }
        if (last.colors == board.colors) return
        lastMoveTrackBoard = board
        val detected = detectMove(last, board)
        if (detected == null) {
            // Not a recognisable single move — usually a board reset or a recognition correction.
            // Re-seed the numbering; an empty board also wipes stale history from a previous game.
            moveNumberCounter = board.blackCount + board.whiteCount
            if (board.isEmptyBoard()) {
                moveHistory.clear()
                lastCompletedBlackWinRate = null
                publishMoveHistory()
            }
            return
        }
        moveNumberCounter += 1
        moveHistory += MoveRecord(
            moveNumber = moveNumberCounter,
            player = detected.player,
            move = detected.move,
            beforeWinRate = lastCompletedBlackWinRate,
            afterWinRate = null,
        )
        advanceSideToMove(detected)
        if (moveHistory.size > MOVE_HISTORY_LIMIT) moveHistory.removeAt(0)
        publishMoveHistory()
    }

    private fun recordCompletedWinrate(blackWinRate: Float) {
        lastCompletedBlackWinRate = blackWinRate
        val latest = moveHistory.lastOrNull() ?: return
        if (latest.afterWinRate == null) {
            latest.afterWinRate = blackWinRate
            publishMoveHistory()
        }
    }

    private fun renderMoveList(entries: List<MoveHistoryEntry>) {
        if (!::moveListContainer.isInitialized) return
        moveListPanel.visibility = if (!panelMinimized && entries.isNotEmpty()) View.VISIBLE else View.GONE
        moveListContainer.removeAllViews()
        for (entry in entries.takeLast(MOVE_HISTORY_DISPLAY)) {
            moveListContainer.addView(buildMoveRow(entry))
        }
        if (entries.isNotEmpty()) {
            moveListScroll.post { moveListScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun buildMoveRow(entry: MoveHistoryEntry): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(1), dp(6), dp(1))
        }
        val dotSize = dp(10)
        val dot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply { marginEnd = dp(6) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (entry.player == 1) 0xFF000000.toInt() else 0xFFFAFAFA.toInt())
                setStroke(dp(1), 0xFF3A3A3A.toInt())
            }
        }
        row.addView(dot)
        val label = if (entry.player == 1) getString(R.string.assistant_color_black)
            else getString(R.string.assistant_color_white)
        val deltaText = entry.delta?.let { formatDelta(it) } ?: "—"
        val coordinate = entry.move?.takeIf { it in 0 until 361 }?.let { " ${humanCoordinate(it)}" } ?: ""
        val text = TextView(this).apply {
            textSize = 11f
            text = "$label ${entry.moveNumber}$coordinate  $deltaText"
        }
        val delta = entry.delta
        text.setTextColor(when {
            delta == null -> 0xFF24352B.toInt()
            delta > 0.05f -> 0xFF1E8E4A.toInt()
            delta < -0.05f -> 0xFFC0392B.toInt()
            else -> 0xFF555555.toInt()
        })
        row.addView(text)
        return row
    }

    private fun formatDelta(value: Float): String {
        val tenths = (value * 10f).roundToInt()
        val sign = if (tenths >= 0) "+" else "−"
        val absTenths = if (tenths < 0) -tenths else tenths
        return "$sign${absTenths / 10}.${absTenths % 10}"
    }

    /** Board coordinates as Go apps show them: A–T skipping I across, 1 at the top row. */
    private fun humanCoordinate(point: Int): String =
        "${COLUMN_LETTERS[point % 19]}${point / 19 + 1}"

    private fun applyPanelLayout() {
        if (!::controlView.isInitialized) return
        previewView.visibility = if (panelMinimized) View.GONE else View.VISIBLE
        previewView.setScaleFactor(panelScale)
        minimizeButton.setText(if (panelMinimized) R.string.assistant_restore else R.string.assistant_minimize)
        if (::moveListPanel.isInitialized) renderMoveList(renderedMoveHistory)
        windowManager.updateViewLayout(controlView, controlParams)
    }

    private fun resetRecognition() {
        recognitionGeneration++
        emptyFrameStreak = 0
        pendingBoard = null
        lastCaptureAt = 0L
        lastCleanCaptureAt = 0L
        // A capture from the previous generation is discarded, so nothing is waiting for it: reopen
        // the frame gate instead of leaving recognition paused until the stale capture returns.
        captureInFlight = false
        captureInFlightSince = 0L
        currentPosition = null
        currentAnalysis = null
        displayedCandidates = emptySet()
        moveHistory.clear()
        moveNumberCounter = 0
        lastMoveTrackBoard = null
        lastCompletedBlackWinRate = null
        renderedMoveHistory = emptyList()
        if (::overlayView.isInitialized) {
            overlayView.update(effectiveCalibration(), quarterTurns, null, null, true)
            previewView.update(null, null, boardSize = effectiveCalibration().boardSize)
        }
        updateAnalysisTarget()
        publishMoveHistory()
        publishState { it.copy(unknownStones = 0, visits = 0, error = null) }
    }

    private fun updateOverlayVisibility() {
        if (!::overlayView.isInitialized) return
        val visibility = if (appForeground) View.GONE else View.VISIBLE
        overlayView.visibility = visibility
        controlView.visibility = visibility
    }

    private fun publishState(transform: (LocalAssistantUiState) -> LocalAssistantUiState) {
        mutableUiState.value = transform(mutableUiState.value).copy(running = running)
    }

    private fun fail(message: String) {
        terminalError = message
        publishState { it.copy(status = LocalAssistantStatus.ERROR, error = message) }
        stopSelf()
    }

    private fun setApplicationForeground(value: Boolean) {
        if (!running || appForeground == value) return
        appForeground = value
        if (value && calibrating) {
            calibrating = false
            overlayView.setCalibrating(false)
            overlayParams.flags = overlayParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            windowManager.updateViewLayout(overlayView, overlayParams)
            calibrateButton.setText(R.string.assistant_calibrate)
        }
        updateOverlayVisibility()
        if (value) {
            updateAnalysisTarget()
            publishState { it.copy(status = LocalAssistantStatus.PAUSED) }
        } else {
            quarterTurns = AssistantPreferences.quarterTurns(this)
            calibrated = AssistantPreferences.calibrated(this)
            calibration = AssistantPreferences.loadCalibration(this, displayWidth, displayHeight)
            scanIntervalMs = AssistantPreferences.scanIntervalMs(this).toLong()
            panelRecapture = AssistantPreferences.panelRecapture(this)
            hintMode = AssistantPreferences.hintMode(this)
            sideToMove = AssistantPreferences.nextPlayer(this)
            panelScale = AssistantPreferences.panelScale(this)
            resetRefinement()
            resetRecognition()
            // The user switched games/apps; the previous rectangle belongs to the old board.
            // Verify the grid again before trusting any stones.
            needsAutoLocate = true
            autoLocateFailures = 0
            lastAutoLocateAt = 0L
            publishState { it.copy(status = LocalAssistantStatus.AUTO_LOCATING) }
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, getString(R.string.assistant_notification_channel), NotificationManager.IMPORTANCE_LOW))
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, LocalAssistantService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(getString(R.string.assistant_notification_title))
            .setContentText(getString(R.string.assistant_notification_text))
            .setContentIntent(open)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, getString(R.string.assistant_stop), stop).build())
            .build()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (running) stopSelf()
    }

    override fun onDestroy() {
        running = false
        if (instance == this) instance = null
        imageReader?.close()
        virtualDisplay?.release()
        projectionCallback?.let { projection?.unregisterCallback(it) }
        projection?.stop()
        projection = null
        if (::overlayView.isInitialized) runCatching { windowManager.removeView(overlayView) }
        if (::controlView.isInitialized) runCatching { windowManager.removeView(controlView) }
        controller.close()
        captureThread.quitSafely()
        scope.cancel()
        val error = terminalError
        mutableUiState.value = LocalAssistantUiState(
            running = false,
            status = if (error == null) LocalAssistantStatus.STOPPED else LocalAssistantStatus.ERROR,
            error = error,
        )
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "local_assistant"
        private const val NOTIFICATION_ID = 42
        private const val CLEAN_CAPTURE_INTERVAL_MS = 1500L
        private const val OVERLAY_HIDE_MS = 100L
        // A frame capture is a few dozen milliseconds; anything older than this was lost, not slow.
        private const val CAPTURE_STALL_TIMEOUT_MS = 3000L
        private const val AUTO_LOCATE_INTERVAL_MS = 900L
        private const val AUTO_LOCATE_SLOW_AFTER = 4
        private const val AUTO_LOCATE_SLOW_INTERVAL_MS = 2500L
        private const val AUTO_LOCATE_HIDE_ATTEMPTS = 4
        private const val AUTO_LOCATE_GIVE_UP = 8
        // A correctly aligned grid scores far higher; a rectangle that no longer matches the
        // board drops to nearly zero because its samples sit between grid lines.
        private const val MIN_GRID_SUPPORT = 0.06f
        private const val SUPPORT_FAILURES = 3
        private const val REALIGN_INTERVAL_MS = 2000L
        private const val AUTO_CALIBRATE_ATTEMPTS = 3
        private const val REFINE_ATTEMPTS = 3
        // Move/win-rate history kept in memory; the panel only shows the most recent entries.
        private const val MOVE_HISTORY_LIMIT = 80
        private const val MOVE_HISTORY_DISPLAY = 10
        // Go coordinates skip the letter I.
        private const val COLUMN_LETTERS = "ABCDEFGHJKLMNOPQRST"
        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"
        private const val ACTION_START = "io.github.zhzy0077.katadroid.assistant.START"
        private const val ACTION_STOP = "io.github.zhzy0077.katadroid.assistant.STOP"

        private val mutableUiState = MutableStateFlow(LocalAssistantUiState())
        val uiState: StateFlow<LocalAssistantUiState> = mutableUiState.asStateFlow()
        @Volatile private var instance: LocalAssistantService? = null

        fun startIntent(context: Context, resultCode: Int, resultData: Intent): Intent =
            Intent(context, LocalAssistantService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode).putExtra(EXTRA_RESULT_DATA, resultData)

        fun stop(context: Context) {
            context.startService(Intent(context, LocalAssistantService::class.java).setAction(ACTION_STOP))
        }

        fun setAppForeground(foreground: Boolean) {
            instance?.setApplicationForeground(foreground)
        }
    }
}
