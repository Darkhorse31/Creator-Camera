package com.creatorcamera

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.CountDownTimer
import android.provider.MediaStore
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Rational
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.log10
import kotlin.math.roundToInt

@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
class MainActivity : ComponentActivity() {
    private val main by lazy { ContextCompat.getMainExecutor(this) }
    private val prefs by lazy { getSharedPreferences("capture_settings", MODE_PRIVATE) }
    private lateinit var preview: PreviewView
    private lateinit var guides: Guides
    private lateinit var displayStatus: TextView
    private lateinit var format: TextView
    private lateinit var time: TextView
    private lateinit var recordButton: TextView
    private lateinit var modeButton: TextView
    private lateinit var timerButton: TextView
    private lateinit var lockButton: TextView
    private lateinit var focusButton: TextView
    private lateinit var compareButton: TextView
    private lateinit var gridButton: TextView
    private lateinit var clipButton: TextView
    private lateinit var blurLabel: TextView
    private lateinit var blurSlider: SeekBar
    private lateinit var audioLabel: TextView
    private lateinit var audioMeter: ProgressBar
    private lateinit var countdownNumber: TextView
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var video: VideoCapture<Recorder>? = null
    private var finder: Preview? = null
    private var processor: BokehProcessor? = null
    private var recording: Recording? = null
    private var countdown: CountDownTimer? = null
    private var countdownTone: ToneGenerator? = null
    private var finishing = false
    private var ready = false
    private var maskReady = false
    private var lookLocked = false
    private var lookChangePending = false
    private var focusLocked = false
    private var timerSeconds = 3
    private var blur = 35
    private var bokeh = false
    private var supports4K = false
    private var prefer4K = false
    private var compatibilityMode = false
    private var previewRetry = false
    private var fallbackMessage: String? = null
    private var audioEnabled = true
    private var takeWithAudio = false
    private val hasProjectClips get() = projectClips.isNotEmpty()
    private var aeLockSupported = false
    private var awbLockSupported = false
    private var fpsRequested = false
    private var recordingAudio = false
    private lateinit var connection: TextView
    private val projects by lazy { Projects(this) }
    private lateinit var projectButton: TextView
    private lateinit var projectList: LinearLayout
    private lateinit var createVideo: TextView
    private lateinit var snapshot: TextView
    private lateinit var clipStrip: LinearLayout
    private lateinit var projectClips: List<Clip>
    private lateinit var resolutionButton: TextView
    private lateinit var formatDescription: String
    private lateinit var review: android.widget.VideoView
    private var reviewing = false
    private val libraryWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var libraryGeneration = 0
    private lateinit var monitorButton: TextView
    private lateinit var focusStatus: TextView
    private var monitor: TripodMonitor? = null
    private var faceRegion: MeteringRectangle? = null
    private var tappedPoint: Pair<Float, Float>? = null
    private var manualUntil = 0L
    private var lastSeen = 0L
    private var recordingStarted = false
    private var takeFile = ""
    private var takeMillis = 0L
    private var sampledAt = 0L

    private val previewWatchdog = Runnable {
        if (!ready && camera != null && recording == null &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            recoverCamera("Rear camera preview did not start.")
        }
    }

    private val askForCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startCamera()
        else {
            displayStatus.text = "Camera permission is required. Tap Allow to retry."
            updateControls()
        }
    }
    private val askForMicrophone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        audioEnabled = granted
        prefs.edit().putBoolean("audio", granted).apply()
        updateControls()
        displayStatus.text = if (granted) "Microphone ready. Tap Record to start."
            else "Microphone off. Tap Record for a silent video."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        timerSeconds = prefs.getInt("timer", 3)
        blur = prefs.getInt("blur", 35).coerceIn(0, 100)
        audioEnabled = prefs.getBoolean("audio", true)
        buildScreen()
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        preview.previewStreamState.observe(this) { state ->
            if (state == PreviewView.StreamState.STREAMING && camera != null && !previewRetry) {
                preview.removeCallbacks(previewWatchdog)
                if (!ready) {
                    ready = true
                    if (recording == null && countdown == null) {
                        displayStatus.text = fallbackMessage ?: idleMessage()
                    }
                    fallbackMessage = null
                }
            } else {
                ready = false
                watchForPreview()
            }
            updateControls()
        }
        if (has(Manifest.permission.CAMERA)) startCamera()
        else askForCamera.launch(Manifest.permission.CAMERA)
    }

    private enum class Sheet { TOOLS, PROJECTS, CLIPS }
    private lateinit var overlay: FrameLayout
    private lateinit var toolsCard: View
    private lateinit var projectCard: View
    private lateinit var clipsCard: View
    private lateinit var projectTitle: TextView
    private lateinit var sceneAction: TextView
    private lateinit var sendButton: TextView
    private lateinit var syncLabel: TextView
    private lateinit var syncProgress: ProgressBar
    private lateinit var reviewStrip: LinearLayout
    private lateinit var clipImage: android.widget.ImageView
    private lateinit var dock: LinearLayout
    private lateinit var rail: LinearLayout
    private lateinit var header: LinearLayout
    private lateinit var status: LinearLayout
    private lateinit var quickBlur: TextView
    private lateinit var rate: TextView
    private val picks = linkedSetOf<Uri>()
    private var shown: Sheet? = null
    private var linked = false
    private var loadingClips = false
    private var scene = Scene(1, "Setup")
    private var nextTake = 1
    private var syncMessage = ""

    private fun place(parent: FrameLayout, view: View, width: Int, height: Int, anchor: Int,
                      side: Int = 0, vertical: Int = 0) {
        parent.addView(view, FrameLayout.LayoutParams(
            if (width < 0) width else dp(width), if (height < 0) height else dp(height), anchor
        ).apply {
            if (anchor and Gravity.HORIZONTAL_GRAVITY_MASK == Gravity.LEFT) leftMargin = dp(side)
            else if (anchor and Gravity.HORIZONTAL_GRAVITY_MASK == Gravity.RIGHT) rightMargin = dp(side)
            if (anchor and Gravity.VERTICAL_GRAVITY_MASK == Gravity.BOTTOM) bottomMargin = dp(vertical)
            else topMargin = dp(vertical)
        })
    }

    private fun stack() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun buildScreen() {
        val root = FrameLayout(this).apply { setBackgroundColor(BACKGROUND) }
        val compact = resources.configuration.screenHeightDp <= 360
        val wide = resources.configuration.screenWidthDp >= 800
        val margin = if (wide) 16 else 12
        val top = if (compact) 8 else 16
        val image = FrameLayout(this)
        root.addView(image, FrameLayout.LayoutParams(-1, -1))
        var downY = 0f
        preview = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            contentDescription = "Camera preview. Tap to set a focus point."
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> downY = event.y
                    MotionEvent.ACTION_UP -> {
                        view.performClick()
                        if (downY - event.y > dp(54)) toggleSheet(Sheet.CLIPS)
                        else {
                            tappedPoint = event.x to event.y
                            focusAt(event.x, event.y, focusLocked)
                        }
                    }
                }
                true
            }
        }
        image.addView(preview, FrameLayout.LayoutParams(-1, -1))
        guides = Guides().apply { grid = prefs.getBoolean("grid", true) }
        image.addView(guides, FrameLayout.LayoutParams(-1, -1))
        countdownNumber = label("", 72, ACCENT, true).apply {
            gravity = Gravity.CENTER
            visibility = View.GONE
            setShadowLayer(dp(6).toFloat(), 0f, 0f, Color.BLACK)
        }
        image.addView(countdownNumber, FrameLayout.LayoutParams(-1, -1))
        time = label("00:00", 12, Color.WHITE, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(5), dp(8), dp(5))
            visibility = View.GONE
        }
        connection = label("", 13, INK, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = tile(0xF01B222C.toInt())
            visibility = View.GONE
            setOnClickListener { visibility = View.GONE }
        }
        review = android.widget.VideoView(this).apply {
            visibility = View.GONE
            setZOrderMediaOverlay(true)
            setOnCompletionListener { closeReview() }
            setOnErrorListener { _, _, _ ->
                closeReview()
                displayStatus.text = "Could not play this clip."
                true
            }
        }
        image.addView(review, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        modeButton = button("Bokeh") { toggleBlur() }.apply {
            icon(R.drawable.ic_blur)
            textSize = if (wide) 13f else 11f
        }
        recordButton = button("Record") { recordAction() }
        snapshot = button("Snapshot") { saveSnapshot() }
        clipButton = button("") { if (reviewing) closeReview() else toggleSheet(Sheet.CLIPS) }.apply {
            setPadding(0, 0, 0, 0)
            setTextColor(Color.WHITE)
            setTextSize(11f)
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            setShadowLayer(5f, 0f, 1f, Color.BLACK)
        }
        projectButton = button("Create project") { toggleSheet(Sheet.PROJECTS) }.apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }
        monitorButton = button("PC monitor") { toggleMonitor() }.apply { icon(R.drawable.ic_monitor) }
        projectList = stack()
        createVideo = button("+ Create Project") { newProject() }.apply {
            background = controlBackground(ACCENT, ACCENT)
            setTextColor(Color.BLACK)
        }
        sceneAction = button("+ New Scene") { newScene() }
        projectTitle = button("Projects") { chooseProject() }
        clipStrip = row(Gravity.CENTER_VERTICAL)
        reviewStrip = row(Gravity.CENTER_VERTICAL)
        focusButton = button("Focus") {
            val tap = tappedPoint?.takeIf { SystemClock.elapsedRealtime() < manualUntil }
            focusAt(tap?.first ?: (preview.width / 2f), tap?.second ?: (preview.height / 2f), !focusLocked)
        }
        lockButton = button("Lock AE/WB") { toggleLookLock() }
        gridButton = button(if (guides.grid) "Grid on" else "Grid off") {
            guides.grid = !guides.grid
            prefs.edit().putBoolean("grid", guides.grid).apply()
            gridButton.text = if (guides.grid) "Grid on" else "Grid off"
            gridButton.selectedTile(guides.grid)
            guides.invalidate()
            updateControls()
        }
        timerButton = button("") {
            timerSeconds = when (timerSeconds) { 0 -> 3; 3 -> 10; else -> 0 }
            prefs.edit().putInt("timer", timerSeconds).apply()
            updateControls()
        }
        compareButton = button("Compare") {}
        blurLabel = label("Blur", 12, INK, true).apply { gravity = Gravity.CENTER }
        blurSlider = SeekBar(this).apply {
            max = 100
            progress = blur
            contentDescription = "Background blur strength"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    prefs.edit().putInt("blur", blur).apply()
                    if (blur > 0 && !bokeh && modeButton.isEnabled) toggleBlur()
                }
                override fun onProgressChanged(seekBar: SeekBar, value: Int, user: Boolean) {
                    if (!user) return
                    blur = value
                    prefs.edit().putInt("blur", blur).apply()
                    applyLook()
                }
            })
        }
        compareButton.setOnClickListener {
            processor?.let {
                it.compare = !it.compare
                compareButton.text = if (it.compare) "Show bokeh" else "Compare"
                compareButton.selectedTile(it.compare)
                updateControls()
            }
        }
        formatDescription = "SDR"
        format = button("SDR") {
            prefer4K = !prefer4K
            compatibilityMode = false
            bind(false)
        }.apply { background = null }
        focusStatus = label("Auto focus", 11, MUTED, true).apply {
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
        }
        displayStatus = label("Opening rear camera…", 12, MUTED).apply {
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener {
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setMessage(text)
                    .setPositiveButton("Close", null).show()
            }
        }
        audioLabel = button("Mic") {
            if (!audioEnabled && !has(Manifest.permission.RECORD_AUDIO)) {
                askForMicrophone.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                audioEnabled = !audioEnabled
                prefs.edit().putBoolean("audio", audioEnabled).apply()
                updateControls()
            }
        }.apply { icon(R.drawable.ic_mic) }
        audioMeter = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(PANEL)
            contentDescription = "Microphone peak"
            visibility = View.GONE
        }
        val overlayColor = 0xCA121214.toInt()
        header = row(Gravity.CENTER_VERTICAL)
        val captionSize = if (wide) 14f else 12f
        projectButton.textSize = captionSize
        monitorButton.textSize = captionSize
        projectButton.background = tile(overlayColor)
        projectButton.setPadding(dp(12), 0, dp(12), 0)
        header.addView(projectButton, LinearLayout.LayoutParams(dp(if (wide) 183 else 156), dp(36)))
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        monitorButton.background = tile(overlayColor)
        header.addView(monitorButton, headerAction(if (wide) 178 else 146))
        toolsIcon = button("") { toggleSheet(Sheet.TOOLS) }.apply {
            contentDescription = "Show camera tools"
            icon(R.drawable.ic_settings)
            compoundDrawablePadding = 0
            background = tile(overlayColor)
        }
        header.addView(toolsIcon, headerAction(40))
        place(root, header, -1, 44, Gravity.TOP or Gravity.LEFT, margin, top)
        header.setPadding(0, 0, dp(margin), 0)

        rail = stack().apply {
            background = tile(overlayColor)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        listOf(gridButton to R.drawable.ic_grid, focusButton to R.drawable.ic_focus,
            lockButton to R.drawable.ic_lock, timerButton to R.drawable.ic_timer).forEach { (source, glyph) ->
            val shortcut = button("") { source.performClick() }.apply {
                icon(glyph)
                setPadding(dp(11), 0, 0, 0)
                background = null
                contentDescription = source.text
            }
            rail.addView(shortcut, LinearLayout.LayoutParams(dp(38), dp(if (compact) 39 else 45)))
        }
        place(root, rail, -2, -2, Gravity.LEFT or Gravity.CENTER_VERTICAL, margin)
        dock = stack().apply { gravity = Gravity.CENTER }
        val small = if (compact) 36 else 40
        dock.addView(modeButton, LinearLayout.LayoutParams(-1, dp(small)))
        val diameter = dp(if (compact) 70 else 88)
        dock.addView(recordButton, LinearLayout.LayoutParams(diameter, diameter).apply {
            topMargin = dp(14)
            bottomMargin = dp(14)
        })
        val thumb = FrameLayout(this).apply {
            background = controlBackground(overlayColor)
            clipToOutline = true
        }
        clipImage = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER
            setImageResource(R.drawable.ic_clip)
        }
        thumb.addView(clipImage, FrameLayout.LayoutParams(-1, -1))
        thumb.addView(clipButton, FrameLayout.LayoutParams(-1, -1))
        dock.addView(thumb, LinearLayout.LayoutParams(dp(62), dp(54)))
        place(root, dock, 114, -2, Gravity.RIGHT or Gravity.CENTER_VERTICAL, margin)

        val detailSize = if (wide) 13f else 11f
        format.textSize = detailSize
        audioLabel.textSize = detailSize
        audioLabel.background = null
        val details = row(Gravity.CENTER_VERTICAL).apply {
            background = tile(overlayColor)
            setPadding(dp(3), 0, dp(9), 0)
        }
        details.addView(format, LinearLayout.LayoutParams(dp(62), -1))
        rate = label("Auto fps", 11, INK, true).apply { gravity = Gravity.CENTER }
        rate.textSize = detailSize
        details.addView(rate, LinearLayout.LayoutParams(dp(58), -1))
        details.addView(audioLabel, LinearLayout.LayoutParams(dp(90), -1))
        details.addView(audioMeter, LinearLayout.LayoutParams(dp(36), dp(4)))
        quickBlur = label("Clean Cam", 11, INK, true).apply {
            gravity = Gravity.CENTER
            setOnClickListener { toggleSheet(Sheet.TOOLS) }
        }
        quickBlur.textSize = detailSize
        details.addView(quickBlur, LinearLayout.LayoutParams(dp(80), -1))
        status = stack()
        status.addView(details, LinearLayout.LayoutParams(-2, dp(36)))
        displayStatus.setTextColor(INK)
        displayStatus.background = tile(overlayColor)
        displayStatus.setPadding(dp(10), 0, dp(10), 0)
        displayStatus.maxWidth = dp(350)
        displayStatus.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                displayStatus.visibility = if (s.toString() == idleMessage() || s.toString() == focusStatus.text.toString()) View.GONE else View.VISIBLE
            }
        })
        status.addView(displayStatus, 0, LinearLayout.LayoutParams(-2, dp(32)).apply { bottomMargin = dp(5) })
        status.setPadding(0, 0, dp(margin), 0)
        place(root, status, -2, -2, Gravity.BOTTOM or Gravity.LEFT, margin, top)

        overlay = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(0x20000000)
            setOnClickListener { showSheet(null) }
        }
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        val column = stack().apply {
            setPadding(dp(12), dp(6), dp(12), dp(8))
        }
        fun heading(title: String) {
            column.addView(label(title, 14, MUTED, false).apply { gravity = Gravity.CENTER_VERTICAL },
                LinearLayout.LayoutParams(-1, dp(if (compact) 24 else 32)))
        }
        fun pair(first: View, second: View) {
            val line = row(Gravity.CENTER_VERTICAL)
            line.addView(first, LinearLayout.LayoutParams(0, -1, 1f))
            line.addView(second, LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(6) })
            column.addView(line, LinearLayout.LayoutParams(-1, dp(if (compact) 36 else 42)).apply { bottomMargin = dp(4) })
        }
        val toolsHeader = row(Gravity.CENTER_VERTICAL)
        toolsHeader.addView(label("Camera Setup", 15, MUTED, true), LinearLayout.LayoutParams(0, -2, 1f))
        toolsHeader.addView(button("×") { showSheet(null) }.apply {
            contentDescription = "Hide camera tools"
            background = null
            textSize = 21f
        }, headerAction(44))
        column.addView(toolsHeader, LinearLayout.LayoutParams(-1, dp(40)))
        listOf(gridButton to R.drawable.ic_grid, focusButton to R.drawable.ic_focus,
            lockButton to R.drawable.ic_lock, timerButton to R.drawable.ic_timer).forEach { (source, glyph) ->
            source.icon(glyph)
            source.textSize = if (wide) 12f else 11f
        }
        pair(gridButton, focusButton)
        pair(lockButton, timerButton)
        heading("Capture Options")
        snapshot.icon(R.drawable.ic_snapshot)
        resolutionButton = button("16:9  ·  Auto") {
            if (format.isEnabled) format.performClick()
            else android.widget.Toast.makeText(this, formatDescription, android.widget.Toast.LENGTH_SHORT).show()
        }.apply { icon(R.drawable.ic_monitor) }
        pair(snapshot, resolutionButton)
        heading("Software Blur")
        compareButton.textSize = 11f
        blurSlider.progressTintList = ColorStateList.valueOf(ACCENT)
        blurSlider.thumbTintList = ColorStateList.valueOf(Color.WHITE)
        val sliderRow = row(Gravity.CENTER_VERTICAL)
        sliderRow.addView(blurLabel, LinearLayout.LayoutParams(dp(68), -1))
        sliderRow.addView(blurSlider, LinearLayout.LayoutParams(0, -1, 1f))
        column.addView(sliderRow, LinearLayout.LayoutParams(-1, dp(38)))
        val focusRow = row(Gravity.CENTER_VERTICAL)
        focusRow.addView(focusStatus, LinearLayout.LayoutParams(0, -1, 1f))
        focusRow.addView(compareButton, LinearLayout.LayoutParams(dp(106), -1))
        column.addView(focusRow, LinearLayout.LayoutParams(-1, dp(36)))
        toolsCard = android.widget.ScrollView(this).apply {
            background = tile(0xE5222328.toInt())
            isClickable = true
            addView(column)
        }
        place(overlay, toolsCard, if (wide) 324 else 284, -2, Gravity.LEFT or Gravity.TOP, margin, top)
        (toolsCard.layoutParams as FrameLayout.LayoutParams).bottomMargin = dp(top)
        val projectPanel = stack().apply {
            isClickable = true
            background = tile(0xEB202126.toInt())
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val projectActions = row(Gravity.CENTER_VERTICAL)
        sceneAction.textSize = 11f
        createVideo.textSize = 11f
        projectTitle.apply {
            background = null
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            textSize = 14f
        }
        projectActions.addView(projectTitle, LinearLayout.LayoutParams(0, -1, 1f))
        projectActions.addView(sceneAction, headerAction(100))
        projectActions.addView(createVideo, headerAction(124))
        projectPanel.addView(projectActions, LinearLayout.LayoutParams(-1, dp(38)))
        projectPanel.addView(android.widget.ScrollView(this).apply { addView(projectList) },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        projectCard = projectPanel
        place(overlay, projectCard, minOf(540, resources.configuration.screenWidthDp - 146), -2,
            Gravity.LEFT or Gravity.TOP, margin, top + 48)
        (projectCard.layoutParams as FrameLayout.LayoutParams).bottomMargin = dp(8)
        clipsCard = buildClips()
        overlay.addView(clipsCard, FrameLayout.LayoutParams(-1, -1))
        // Keep the active project pill and shutter reachable while tuning the shot.
        header.bringToFront()
        dock.bringToFront()
        root.addView(connection, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply {
            setMargins(dp(12), dp(54), dp(12), 0)
        })
        place(root, time, -2, -2, Gravity.CENTER_HORIZONTAL or Gravity.TOP, 0, top + 4)
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (reviewing) closeReview() else showSheet(null)
            }
        }.also { backHandler = it })
        setContentView(root)
        refreshProject()
        updateControls()
    }

    private fun chooseProject() {
        if (!projectButton.isEnabled) return
        val items = projects.list()
        android.app.AlertDialog.Builder(this)
            .setTitle("Video projects")
            .setItems(items.map { it.name }.toTypedArray()) { _, index ->
                if (!projectButton.isEnabled) return@setItems
                closeReview()
                projects.select(items[index])
                refreshProject()
                showSheet(null)
            }
            .setPositiveButton("New project") { _, _ -> newProject() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun newProject() {
        if (!projectButton.isEnabled) return
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(4))
            addView(label("Create project", 20, INK, true))
        }
        val caption = label("Project name", 13, MUTED)
        body.addView(caption.apply { setPadding(0, dp(12), 0, dp(5)) })
        val name = android.widget.EditText(this).apply {
            id = View.generateViewId()
            caption.labelFor = id
            hint = "e.g. Studio review"
            setTextColor(INK)
            setHintTextColor(MUTED)
            textSize = 16f
            background = controlBackground(Color.BLACK, ACCENT)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            minimumHeight = dp(48)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE or
                android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN or
                android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setSingleLine(true)
            filters = arrayOf(android.text.InputFilter.LengthFilter(48))
        }
        body.addView(name, -1, -2)
        val helper = label("Up to 48 characters", 12, MUTED)
        body.addView(helper.apply { setPadding(0, dp(5), 0, 0) })
        val dialog = android.app.AlertDialog.Builder(this)
            .setView(android.widget.ScrollView(this).apply { addView(body) })
            .setNegativeButton("Cancel", null).setPositiveButton("Create", null).create()
        dialog.setOnShowListener {
            dialog.window?.apply {
                setBackgroundDrawable(tile(Color.rgb(25, 29, 35)))
                setLayout(minOf(dp(400), resources.displayMetrics.widthPixels - dp(32)), -2)
                setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
            }
            val create = dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
            create.setTextColor(ACCENT)
            dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setTextColor(MUTED)
            name.requestFocus()
            name.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable) {
                    helper.text = "${s.length} / 48"
                    helper.setTextColor(MUTED)
                }
            })
            name.setOnEditorActionListener { _, action, event ->
                val enter = event?.keyCode == android.view.KeyEvent.KEYCODE_ENTER
                if (action == android.view.inputmethod.EditorInfo.IME_ACTION_DONE ||
                    (enter && event?.action == android.view.KeyEvent.ACTION_UP)) create.performClick()
                enter || action == android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            }
            create.setOnClickListener {
                val title = name.text.toString().trim()
                if (title.isEmpty()) {
                    helper.setTextColor(0xFFFFA99E.toInt())
                    helper.text = "Enter a project name"
                    name.requestFocus()
                    helper.announceForAccessibility(helper.text)
                    return@setOnClickListener
                }
                if (!projectButton.isEnabled) return@setOnClickListener
                closeReview()
                projects.create(title)
                refreshProject()
                showSheet(null)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private lateinit var backHandler: androidx.activity.OnBackPressedCallback
    private var queuedClips: List<Clip> = emptyList()
    private var sending = false
    private lateinit var toolsIcon: TextView

    private fun toggleBlur() {
        if (!bokeh && blur == 0) {
            blur = 35
            blurSlider.progress = blur
        }
        prefs.edit().putBoolean("bokeh", !bokeh).putInt("blur", blur).apply()
        bind(!bokeh)
    }

    private fun toggleSheet(sheet: Sheet) {
        showSheet(if (sheet == shown) null else sheet)
    }

    private fun showSheet(sheet: Sheet?) {
        if (reviewing) closeReview()
        if (sheet != null && sheet != Sheet.TOOLS && (recording != null || finishing || countdown != null)) return
        val changing = shown != sheet
        shown = sheet
        backHandler.isEnabled = sheet != null
        overlay.visibility = if (sheet == null) View.GONE else View.VISIBLE
        toolsCard.visibility = if (sheet == Sheet.TOOLS) View.VISIBLE else View.GONE
        projectCard.visibility = if (sheet == Sheet.PROJECTS) View.VISIBLE else View.GONE
        clipsCard.visibility = if (sheet == Sheet.CLIPS) View.VISIBLE else View.GONE
        dock.visibility = if (sheet == Sheet.CLIPS) View.GONE else View.VISIBLE
        header.visibility = if (sheet == Sheet.CLIPS) View.GONE else View.VISIBLE
        rail.visibility = if (sheet == null) View.VISIBLE else View.GONE
        status.visibility = if (sheet == null) View.VISIBLE else View.GONE
        toolsIcon.visibility = if (sheet == Sheet.TOOLS) View.INVISIBLE else View.VISIBLE
        projectButton.visibility = if (sheet == Sheet.TOOLS) View.INVISIBLE else View.VISIBLE
        projectButton.contentDescription = (if (sheet == Sheet.PROJECTS) "Hide" else "Show") +
            " video projects. " + projectButton.text
        if (changing && sheet != null) {
            val card = when (sheet) {
                Sheet.TOOLS -> toolsCard
                Sheet.PROJECTS -> projectCard
                Sheet.CLIPS -> clipsCard
            }
            card.animate().cancel()
            card.translationY = dp(when (sheet) {
                Sheet.PROJECTS -> -22
                Sheet.CLIPS -> 48
                Sheet.TOOLS -> 0
            }).toFloat()
            card.alpha = .65f
            card.animate().translationY(0f).alpha(1f).setDuration(165)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }
        if (sheet == Sheet.CLIPS) {
            updateSync()
            if (thumbnailViews.isEmpty() && projectClips.isNotEmpty()) renderClips()
            else clipStrip.post { if (!isDestroyed) loadThumbnails() }
        }
    }

    private fun newScene() {
        val project = projects.current() ?: return
        if (!projectButton.isEnabled) return
        val input = android.widget.EditText(this).apply {
            hint = "Scene name"
            setSingleLine()
            filters = arrayOf(android.text.InputFilter.LengthFilter(48))
        }
        val dialog = android.app.AlertDialog.Builder(this).setTitle("New scene").setView(input)
            .setPositiveButton("Create", null).setNegativeButton("Cancel", null).create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val title = input.text.toString().trim()
                if (title.isEmpty()) input.error = "Name this scene"
                else if (projectButton.isEnabled && project.id == projects.current()?.id) {
                    projects.addScene(project, title)
                    refreshProject()
                    showSheet(null)
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun refreshProject() {
        thumbnailViews.clear()
        syncMessage = ""
        syncProgress.progress = 0
        val project = projects.current()
        projectTitle.text = project?.let { it.name + "  ▾" } ?: "Choose project  ▾"
        projectList.removeAllViews()
        if (project == null) {
            projectList.addView(label("Create a project to group your takes, or choose a saved project.", 13, MUTED)
                .apply { setPadding(dp(12), dp(16), dp(12), dp(16)) })
        } else {
            scene = projects.activeScene(project)
            for (item in projects.scenes(project)) {
                val active = item.number == scene.number
                val entry = button(item.label + ": " + item.title + if (active) "   ·   Active" else "") {
                    if (projectButton.isEnabled) {
                        projects.selectScene(project, item)
                        refreshProject()
                        showSheet(null)
                    }
                }.apply {
                    gravity = Gravity.CENTER_VERTICAL or Gravity.START
                    background = tile(if (active) 0xAA875709.toInt() else 0x55121214)
                    textSize = 14f
                    setTextColor(INK)
                }
                projectList.addView(entry, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(2) })
            }
        }
        val generation = ++libraryGeneration
        thumbnailCache.evictAll()
        fetching.clear()
        picks.clear()
        projectClips = emptyList()
        loadingClips = project != null
        nextTake = 1
        clipImage.scaleType = android.widget.ImageView.ScaleType.CENTER
        clipImage.setImageResource(R.drawable.ic_clip)
        clipButton.text = ""
        clipStrip.removeAllViews()
        reviewStrip.removeAllViews()
        projectButton.text = if (project == null) "Create project  +" else "${scene.label}  ·  …"
        projectButton.contentDescription = (if (shown == Sheet.PROJECTS) "Hide" else "Show") +
            " video projects. " + projectButton.text
        updateControls()
        if (project == null) {
            clipStrip.addView(label("Create a project to group your takes.", 13, MUTED))
            return
        }
        libraryWorker.execute {
            val result = runCatching { projects.clips(project) }
            main.execute show@{
                if (isDestroyed || generation != libraryGeneration) return@show
                loadingClips = false
                val counts = mutableMapOf<Int, Int>()
                projectClips = result.getOrDefault(emptyList()).asReversed().map { clip ->
                    val take = clip.take ?: ((counts[clip.scene] ?: 0) + 1)
                    counts[clip.scene] = maxOf(counts[clip.scene] ?: 0, take)
                    clip.copy(take = take)
                }.asReversed()
                nextTake = (counts[scene.number] ?: 0) + 1
                projectButton.text = "${scene.label}  ·  Take $nextTake   ▾"
                projectButton.contentDescription = (if (shown == Sheet.PROJECTS) "Hide" else "Show") +
                    " video projects. ${projectButton.text}"
                val latest = projectClips.firstOrNull()
                if (latest == null) {
                    clipStrip.addView(label(if (result.isFailure) "Clips unavailable" else "No takes yet", 14, MUTED))
                } else {
                    clipImage.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                    picks.add(latest.uri)
                    clipButton.text = clipTime(latest)
                    if (shown == Sheet.CLIPS) renderClips()
                    else loadThumbnails()
                }
                updateControls()
            }
        }
    }

    private fun buildClips(): View {
        val page = stack().apply {
            isClickable = true
            background = tile(BACKGROUND)
            setPadding(dp(20), dp(6), dp(20), dp(8))
        }
        val title = row(Gravity.CENTER_VERTICAL)
        syncLabel = label("PC Monitor Sync", 14, INK, true).apply {
            icon(R.drawable.ic_monitor)
            gravity = Gravity.CENTER_VERTICAL
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        title.addView(syncLabel, LinearLayout.LayoutParams(0, -1, 1f))
        title.addView(button("×") { showSheet(null) }.apply {
            contentDescription = "Close clips"
            textSize = 22f
            background = null
        }, headerAction(44))
        page.addView(title, LinearLayout.LayoutParams(-1, dp(44)))
        syncProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(PANEL)
        }
        page.addView(syncProgress, LinearLayout.LayoutParams(-1, dp(4)))
        page.addView(label("Scene takes   ·   Tap to select", 12, MUTED, true).apply {
            gravity = Gravity.CENTER_VERTICAL
        }, LinearLayout.LayoutParams(-1, dp(29)))
        page.addView(scrollTray(clipStrip), LinearLayout.LayoutParams(-1, 0, 1f))
        val footer = row(Gravity.CENTER_VERTICAL)
        sendButton = button("Send Selected to PC") {
            when {
                queuedClips.isNotEmpty() -> {
                    queuedClips = emptyList()
                    syncMessage = "Transfer request cancelled"
                }
                !linked -> {
                    showSheet(null)
                    if (monitor == null) toggleMonitor()
                    else {
                        connection.text = "Connect in Creator Monitor on Windows and confirm the pairing code."
                        connection.visibility = View.VISIBLE
                    }
                }
                else -> {
                    queuedClips = projectClips.filter { it.uri in picks }
                    syncMessage = "Choose Copy selected on Windows and pick a folder"
                }
            }
            updateControls()
        }.apply {
            background = controlBackground(ACCENT, ACCENT)
            setTextColor(Color.BLACK)
        }
        footer.addView(sendButton, LinearLayout.LayoutParams(dp(180), dp(44)).apply { marginEnd = dp(16) })
        val reviewColumn = stack()
        reviewColumn.addView(label("Review Takes   ·   Tap to play", 11, MUTED, true),
            LinearLayout.LayoutParams(-1, dp(20)))
        reviewColumn.addView(scrollTray(reviewStrip), LinearLayout.LayoutParams(-1, dp(58)))
        footer.addView(reviewColumn, LinearLayout.LayoutParams(0, -2, 1f))
        page.addView(footer, LinearLayout.LayoutParams(-1, dp(88)))
        return page
    }

    private val thumbnailViews = mutableMapOf<Clip, List<android.widget.ImageView>>()
    private fun renderClips() {
        thumbnailViews.clear()
        val width = (resources.configuration.screenWidthDp * .245f).roundToInt().coerceIn(144, 245)
        val ordered = projectClips.sortedByDescending { it.scene == scene.number }
        for (clip in ordered) {
            val title = "Scene ${clip.scene.toString().padStart(2, '0')} · Take ${clip.take}"
            val card = FrameLayout(this).apply {
                contentDescription = title
                isFocusable = true
                setPadding(dp(3), dp(3), dp(3), dp(3))
            }
            fun mark() {
                val chosen = clip.uri in picks
                card.isSelected = chosen
                card.background = tile(if (chosen) ACCENT else BORDER)
            }
            mark()
            card.setOnClickListener {
                if (sending || queuedClips.isNotEmpty()) return@setOnClickListener
                if (!picks.add(clip.uri)) picks.remove(clip.uri)
                syncMessage = ""
                syncProgress.progress = 0
                mark()
                updateSync()
            }
            fun still() = android.widget.ImageView(this).apply {
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                background = tile(PANEL)
                clipToOutline = true
                setImageResource(R.drawable.ic_clip)
            }
            val photo = still()
            card.addView(photo, FrameLayout.LayoutParams(-1, -1))
            card.addView(label(title, 12, Color.WHITE, true).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = tile(0xB0101012.toInt())
                setPadding(dp(6), 0, dp(6), 0)
                setSingleLine()
            }, FrameLayout.LayoutParams(-1, dp(30), Gravity.BOTTOM))
            card.addView(label(clipTime(clip), 11, Color.WHITE, true).apply {
                background = tile(0xBC121214.toInt())
                setPadding(dp(5), dp(2), dp(5), dp(2))
            }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.RIGHT).apply {
                setMargins(0, dp(5), dp(5), 0)
            })
            clipStrip.addView(card, LinearLayout.LayoutParams(dp(width), -1).apply { marginEnd = dp(10) })
            val small = still().apply {
                contentDescription = "Play $title"
                setOnClickListener { playClip(clip.uri) }
            }
            reviewStrip.addView(small, LinearLayout.LayoutParams(dp(90), dp(52)).apply { marginEnd = dp(8) })
            thumbnailViews[clip] = listOf(photo, small)
        }
        clipStrip.post { if (!isDestroyed) loadThumbnails() }
    }

    // Only decode nearby takes. A long shoot must not queue hundreds of full
    // thumbnails ahead of a snapshot or the next project query.
    private val thumbnailCache = android.util.LruCache<Uri, android.graphics.Bitmap>(18)
    private val fetching = hashSetOf<Uri>()
    private fun loadThumbnails() {
        val generation = libraryGeneration
        fun load(clip: Clip, targets: List<android.widget.ImageView>) {
            val cached = thumbnailCache.get(clip.uri)
            if (cached != null) {
                targets.forEach { it.setImageBitmap(cached) }
                return
            }
            if (!fetching.add(clip.uri)) return
            libraryWorker.execute {
                val bitmap = runCatching {
                    contentResolver.loadThumbnail(clip.uri, android.util.Size(320, 180), null)
                }.getOrNull()
                main.execute applyThumbnail@{
                    if (isDestroyed || generation != libraryGeneration) return@applyThumbnail
                    fetching.remove(clip.uri)
                    if (bitmap != null) {
                        thumbnailCache.put(clip.uri, bitmap)
                        thumbnailViews[clip]?.forEach { it.setImageBitmap(bitmap) }
                        if (clip == projectClips.firstOrNull()) clipImage.setImageBitmap(bitmap)
                    }
                }
            }
        }
        val latest = projectClips.firstOrNull() ?: return
        load(latest, listOf(clipImage))
        if (shown != Sheet.CLIPS) return
        val width = resources.displayMetrics.widthPixels
        for ((clip, views) in thumbnailViews) {
            val visible = views.any { image ->
                val item = if (image.parent is FrameLayout) image.parent as View else image
                val tray = item.parent as View
                val left = item.left - (tray.parent as View).scrollX
                left < width && left + item.width >= 0
            }
            if (visible) load(clip, views)
            else views.forEach { it.setImageResource(R.drawable.ic_clip) }
        }
    }

    private fun updateSync() {
        syncLabel.text = "PC Monitor Sync   ·   " + when {
            syncMessage.isNotEmpty() -> syncMessage
            !linked -> "PC not linked"
            else -> "${picks.size} of ${projectClips.size} selected"
        }
        sendButton.text = when {
            sending -> "Sending…"
            queuedClips.isNotEmpty() -> "Cancel request"
            !linked -> "Link PC monitor"
            else -> "Send Selected to PC"
        }
        sendButton.isEnabled = !sending && (!linked || queuedClips.isNotEmpty() ||
            (picks.isNotEmpty() && projectButton.isEnabled))
        sendButton.alpha = if (sendButton.isEnabled) 1f else .45f
    }

    private fun clipTime(clip: Clip): String {
        val seconds = clip.duration / 1000
        return String.format(Locale.US, "%d:%02d", seconds / 60, seconds % 60)
    }

    private fun toggleMonitor() {
        if (monitor != null) {
            stopMonitor()
            return
        }
        val session = TripodMonitor(this, preview, { note ->
            connection.text = note
            connection.visibility = if (note.isEmpty()) View.GONE else View.VISIBLE
        }, { reviewing }, ::remoteControl, {
            projects.current()?.takeIf { recording == null && countdown == null && !finishing }
        }, projects, { queuedClips }, { percent, message ->
            sending = percent in 0..99
            syncProgress.progress = percent.coerceAtLeast(0)
            syncMessage = message
            if (!sending) {
                queuedClips = emptyList()
                updateControls()
            } else updateSync()
        }, {
            val state = when {
                reviewing -> "Reviewing clip"
                finishing -> "Saving"
                recordingStarted -> "REC ${time.text}"
                recording != null -> "Starting"
                countdown != null -> "Countdown ${countdownNumber.text}"
                else -> "Preview"
            }
            val mode = when {
                !bokeh || blur == 0 || processor?.compare == true -> "Clean"
                maskReady -> "Bokeh $blur"
                else -> "Clean · looking for person"
            }
            val projectName = projects.current()?.let { "${it.name} · ${scene.label} · Take $nextTake" }
                ?: "Choose a project on Android"
            val clock = if (recordingStarted && !finishing && recording != null) {
                val age = (SystemClock.elapsedRealtime() - sampledAt).coerceIn(0L, 500L)
                "   |   CC_TAKE $takeFile ${takeMillis + age}"
            } else ""
            "$state   |   $projectName   |   ${focusStatus.text}   |   $mode   |   $formatDescription   |   ${audioLabel.text}$clock"
        }) { message ->
            if (message == "Monitor unavailable" || message == "Enable hotspot or join Wi-Fi first" || message == "Monitor cancelled") {
                stopMonitor()
                displayStatus.text = message
            } else {
                linked = message.startsWith("PC live")
                if (!linked) clearSync()
                monitorButton.text = if (linked) "PC Monitor · Linked" else message
                monitorButton.selectedTile(true)
                updateSync()
            }
        }
        monitor = session
        session.start()
    }

    private fun remoteControl(action: Int, x: Float, y: Float): String = when (action) {
        1 -> when {
            queuedClips.isNotEmpty() || sending -> "Finish or cancel the selected copy on Android."
            loadingClips -> "Wait for the project to load."
            projects.current() == null -> "Create or select a project on Android first."
            reviewing || !ready || finishing || lookChangePending -> "Switch to the live camera and wait until it is ready."
            recording != null || countdown != null -> "A take is already active."
            audioEnabled && !has(Manifest.permission.RECORD_AUDIO) -> "Allow microphone access on Android or turn the mic off."
            else -> {
                arm()
                if (recording != null || countdown != null) "Recording requested" else displayStatus.text.toString()
            }
        }
        2 -> when {
            finishing -> "The current take is being saved."
            countdown != null -> { cancelCountdown(); displayStatus.text = idleMessage(); "Countdown cancelled" }
            recording != null -> { stopRecording(); "Saving take" }
            else -> "No active take."
        }
        3 -> if (ready && !reviewing && countdown == null && !finishing && !lookChangePending) {
            val px = x * preview.width
            val py = y * preview.height
            tappedPoint = px to py
            focusAt(px, py, focusLocked)
            "Focus requested"
        } else "The live camera is unavailable."
        4 -> if (recording != null || countdown != null || finishing || !hasProjectClips) {
            "Finish recording and select a project with clips."
        } else {
            if (!reviewing) openClip()
            "Opening latest clip on Android"
        }
        5 -> { closeReview(); "Live camera on Android" }
        else -> "Unsupported camera command."
    }

    private fun clearSync() {
        syncMessage = if (sending || queuedClips.isNotEmpty()) "Transfer interrupted. Reconnect and retry." else ""
        queuedClips = emptyList()
        sending = false
        syncProgress.progress = 0
        updateControls()
    }

    private fun stopMonitor() {
        linked = false
        clearSync()
        monitor?.stop()
        monitor = null
        monitorButton.text = "PC monitor"
        connection.visibility = View.GONE
        monitorButton.selectedTile(false)
    }

    private fun startCamera() {
        previewRetry = false
        ready = false
        displayStatus.text = "Opening rear camera…"
        updateControls()
        if (provider != null) {
            compatibilityMode = false
            prefer4K = false
            bind(prefs.getBoolean("bokeh", false))
            return
        }
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (isDestroyed || isFinishing) return@addListener
            try {
                provider = future.get()
                preview.post { if (!isDestroyed && !isFinishing) bind(prefs.getBoolean("bokeh", false)) }
            } catch (error: Exception) {
                Log.e(TAG, "Could not load CameraX", error)
                previewRetry = true
                displayStatus.text = "Camera unavailable. Tap Retry."
                updateControls()
            }
        }, main)
    }

    private fun bind(withEffect: Boolean) {
        val source = provider ?: return
        preview.removeCallbacks(previewWatchdog)
        ready = false
        previewRetry = false
        bokeh = withEffect
        camera?.let { Camera2CameraControl.from(it.cameraControl).clearCaptureRequestOptions() }
        camera = null
        val previous = listOfNotNull(finder, video)
        if (previous.isNotEmpty()) source.unbind(*previous.toTypedArray())
        tappedPoint = null
        manualUntil = 0L
        faceRegion = null
        focusStatus.text = "Auto focus"
        video = null
        finder = null
        lookLocked = false
        lookChangePending = false
        focusLocked = false
        maskReady = false
        processor?.close()
        processor = null
        displayStatus.text = if (withEffect) "Starting bokeh preview…" else "Opening rear camera…"
        updateControls()
        try {
            val rotation = preview.display.rotation
            val viewport = ViewPort.Builder(Rational(16, 9), rotation)
                .setScaleType(ViewPort.FILL_CENTER).build()
            val selector = CameraSelector.DEFAULT_BACK_CAMERA
            val selected = selector.filter(source.availableCameraInfos).first()
            val characteristics = Camera2CameraInfo.from(selected)
            fpsRequested = characteristics.getCameraCharacteristic(
                CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
            )?.contains(Range(30, 30)) == true
            aeLockSupported = characteristics.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true
            awbLockSupported = characteristics.getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true
            val previewBuilder = Preview.Builder().setTargetRotation(rotation)
            lateinit var finder: Preview
            if (!compatibilityMode) {
                FaceFocus(main) { label, region ->
                    if (this.finder === finder && ready && !isDestroyed) updateFaceFocus(label, region)
                }.configure(previewBuilder, characteristics)
            }
            finder = previewBuilder.build().also {
                it.setSurfaceProvider(preview.surfaceProvider)
            }
            val supported = Recorder.getVideoCapabilities(selected).getSupportedQualities(DynamicRange.SDR)
            supports4K = Quality.UHD in supported
            val preferred = when {
                compatibilityMode && Quality.HD in supported -> listOf(Quality.HD, Quality.SD)
                compatibilityMode && Quality.SD in supported -> listOf(Quality.SD)
                !withEffect && prefer4K && supports4K -> listOf(Quality.UHD, Quality.FHD, Quality.HD)
                else -> listOf(Quality.FHD, Quality.HD)
            }
            val recorder = Recorder.Builder().apply {
                if (!compatibilityMode) {
                    when (preferred.first()) {
                        Quality.UHD -> if (Quality.UHD in supported) setTargetVideoEncodingBitRate(50_000_000)
                        Quality.FHD -> if (Quality.FHD in supported) setTargetVideoEncodingBitRate(18_000_000)
                    }
                }
            }.setQualitySelector(
                QualitySelector.fromOrderedList(preferred,
                    FallbackStrategy.lowerQualityOrHigherThan(Quality.HD))
            ).build()
            val capture = VideoCapture.Builder(recorder)
                .setTargetRotation(rotation)
                .setDynamicRange(DynamicRange.SDR)
                .apply {
                    if (fpsRequested && !compatibilityMode) setTargetFrameRate(Range(30, 30))
                }.build()
            val group = UseCaseGroup.Builder().setViewPort(viewport).addUseCase(finder).addUseCase(capture)
            if (withEffect) {
                lateinit var effect: BokehProcessor
                effect = BokehProcessor(
                    onError = { error -> main.execute { if (processor === effect) effectFailed(error) } },
                    onMaskReady = { hasMask -> main.execute {
                        if (!isDestroyed && processor === effect) {
                            maskReady = hasMask
                            refreshBlurStatus()
                            if (recording != null && !finishing && bokeh && blur > 0) {
                                displayStatus.text = bokehRecordingMessage()
                            }
                            else if (ready && countdown == null && (displayStatus.text == MASK_WAIT || displayStatus.text == MASK_READY)) {
                                displayStatus.text = idleMessage()
                            }
                        }
                    } },
                )
                processor = effect
                effect.strength = blur / 100f
                group.addEffect(effect.effect)
            }
            camera = source.bindToLifecycle(this, selector, group.build())
            video = capture
            this.finder = finder
            val size = capture.resolutionInfo?.cropRect
            val resolution = size?.let { "${maxOf(it.width(), it.height())}×${minOf(it.width(), it.height())}" }
                ?: "Auto resolution"
            formatDescription = "$resolution · SDR"
            val height = size?.let { minOf(it.width(), it.height()) } ?: 0
            format.text = when {
                height >= 2100 -> "4K"
                height >= 1050 -> "1080p"
                height >= 700 -> "720p"
                height > 0 -> "${height}p"
                else -> "SDR"
            } + if (supports4K && !withEffect) " ▾" else ""
            resolutionButton.text = "16:9  ·  ${format.text}"
            watchForPreview()
        } catch (error: Exception) {
            Log.e(TAG, "Camera binding failed", error)
            recoverCamera("Could not open the rear camera.")
        }
    }

    private fun watchForPreview() {
        preview.removeCallbacks(previewWatchdog)
        if (!ready && camera != null && !previewRetry &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            preview.postDelayed(previewWatchdog, 8_000L)
        }
    }

    private fun recoverCamera(reason: String) {
        when {
            bokeh -> {
                fallbackMessage = "Bokeh could not start. Clean camera ready."
                bind(false)
            }
            prefer4K -> {
                fallbackMessage = "4K could not start. Standard resolution ready."
                prefer4K = false
                bind(false)
            }
            !compatibilityMode -> {
                fallbackMessage = "Camera ready in compatibility mode."
                compatibilityMode = true
                bind(false)
            }
            else -> {
                previewRetry = true
                ready = false
                displayStatus.text = "$reason Tap Retry."
                updateControls()
            }
        }
    }

    private fun effectFailed(error: Throwable) {
        if (isDestroyed || processor == null) return
        Log.e(TAG, "Bokeh pipeline failed", error)
        if (recording != null) {
            fallbackAfterRecording = true
            displayStatus.text = "Bokeh stopped. Saving this clip…"
            stopRecording()
        } else {
            cancelCountdown()
            recoverCamera("Bokeh stopped.")
        }
    }

    private var fallbackAfterRecording = false

    private fun updateFaceFocus(label: String, region: MeteringRectangle?) {
        val active = camera ?: return
        val now = SystemClock.elapsedRealtime()
        focusStatus.text = if (focusLocked) "Focus locked" else label
        if (focusLocked || now < manualUntil || lookChangePending) return
        if (region != null) lastSeen = now
        val old = faceRegion?.rect
        if (region == null && (old == null || now - lastSeen < 750)) return
        if (region != null && old != null) {
            val current = region.rect
            if (kotlin.math.abs(old.centerX() - current.centerX()) < old.width() / 6 &&
                kotlin.math.abs(old.centerY() - current.centerY()) < old.height() / 6 &&
                kotlin.math.abs(old.width() - current.width()) < old.width() / 3) return
        }
        faceRegion = region
        applyFaceRegion(active, region)
    }

    private fun applyFaceRegion(active: Camera, region: MeteringRectangle?) {
        val options = CaptureRequestOptions.Builder().apply {
            if (region != null) setCaptureRequestOption(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
            if (aeLockSupported) setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, lookLocked)
            if (awbLockSupported) setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, lookLocked)
        }.build()
        Camera2CameraControl.from(active.cameraControl).setCaptureRequestOptions(options)
    }

    private fun focusAt(x: Float, y: Float, lock: Boolean) {
        val activeCamera = camera ?: return
        if (!ready || countdown != null || finishing || lookChangePending) return
        manualUntil = SystemClock.elapsedRealtime() + 5000L
        if (faceRegion != null) {
            faceRegion = null
            applyFaceRegion(activeCamera, null)
        }
        if (focusLocked && !lock) {
            manualUntil = 0L
            activeCamera.cameraControl.cancelFocusAndMetering()
            focusLocked = false
            updateControls()
            displayStatus.text = "Focus released."
            return
        }
        val point = preview.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF).apply {
            if (lock) disableAutoCancel()
        }.build()
        if (!activeCamera.cameraInfo.isFocusMeteringSupported(action)) {
            displayStatus.text = "Tap focus is unavailable."
            return
        }
        guides.mark(x, y)
        val result = activeCamera.cameraControl.startFocusAndMetering(action)
        result.addListener({
            if (camera !== activeCamera || isDestroyed) return@addListener
            try {
                val focused = result.get().isFocusSuccessful
                focusLocked = lock && focused
                if (lock && !focused) activeCamera.cameraControl.cancelFocusAndMetering()
                if (recording == null && countdown == null) {
                    displayStatus.text = when {
                        !focused -> "Focus could not confirm."
                        focusLocked -> "Focus locked."
                        else -> "Focus set."
                    }
                }
                updateControls()
            } catch (_: Exception) {
                // A newer focus request or a camera lifecycle change canceled this request.
            }
        }, main)
    }

    private fun toggleLookLock() {
        val activeCamera = camera ?: return
        val locking = !lookLocked
        val options = CaptureRequestOptions.Builder().apply {
            if (aeLockSupported) setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, locking)
            if (awbLockSupported) setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, locking)
        }.build()
        lookChangePending = true
        updateControls()
        val future = Camera2CameraControl.from(activeCamera.cameraControl).addCaptureRequestOptions(options)
        future.addListener({
            if (isDestroyed) return@addListener
            lookChangePending = false
            if (camera !== activeCamera) {
                updateControls()
                return@addListener
            }
            try {
                future.get()
                lookLocked = locking
                displayStatus.text = if (locking) "Look locked." else "Look unlocked."
            } catch (_: Exception) {
                displayStatus.text = "Could not change camera locks."
            }
            updateControls()
        }, main)
    }

    private fun recordAction() {
        if ((loadingClips || queuedClips.isNotEmpty() || sending) && recording == null && countdown == null) return
        if (!has(Manifest.permission.CAMERA)) {
            askForCamera.launch(Manifest.permission.CAMERA)
            return
        }
        if (previewRetry && recording == null) {
            startCamera()
            return
        }
        if (countdown != null) {
            cancelCountdown()
            displayStatus.text = idleMessage()
            return
        }
        if (recording != null) {
            stopRecording()
            return
        }
        if (!ready || finishing || reviewing || lookChangePending) return
        if (projects.current() == null) {
            newProject()
            return
        }
        if (audioEnabled && !has(Manifest.permission.RECORD_AUDIO)) {
            askForMicrophone.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        arm()
    }

    private fun arm() {
        showSheet(null)
        processor?.compare = false
        refreshBlurStatus()
        if (timerSeconds == 0) {
            beginRecording()
            return
        }
        countdownTone = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 65) }.getOrNull()
        val timer = object : CountDownTimer(timerSeconds * 1000L, 100) {
            private var lastSecond = 0

            override fun onTick(remaining: Long) {
                val second = ((remaining + 999) / 1000).toInt()
                if (second == lastSecond) return
                lastSecond = second
                countdownNumber.text = second.toString()
                if (second in 1..3) countdownTone?.startTone(ToneGenerator.TONE_PROP_BEEP, 110)
            }

            override fun onFinish() {
                cancelCountdown()
                beginRecording()
            }
        }
        countdown = timer
        countdownNumber.text = timerSeconds.toString()
        countdownNumber.visibility = View.VISIBLE
        displayStatus.text = "Recording starts after the countdown."
        updateControls()
        timer.start()
    }

    private fun cancelCountdown() {
        countdown?.cancel()
        countdown = null
        countdownTone?.release()
        countdownTone = null
        countdownNumber.visibility = View.GONE
        updateControls()
    }

    @Suppress("MissingPermission")
    private fun beginRecording() {
        val recorder = video?.output ?: return
        if (!ready || !has(Manifest.permission.CAMERA)) {
            updateControls()
            return
        }
        val project = projects.current() ?: return
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val filename = "Scene_${scene.number}_Take_${nextTake}_${stamp}_${project.id}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, filename)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, project.folder)
        }
        val options = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values).build()
        try {
            time.text = "00:00"
            takeWithAudio = audioEnabled && has(Manifest.permission.RECORD_AUDIO)
            audioLabel.text = if (takeWithAudio) "Mic starting" else "Mic off"
            recordingAudio = false
            val pending = recorder.prepareRecording(this, options)
            takeFile = filename.removeSuffix(".mp4")
            recording = (if (takeWithAudio) pending.withAudioEnabled() else pending).start(main, ::recordEvent)
            displayStatus.text = "Starting take…"
        } catch (error: Exception) {
            Log.e(TAG, "Could not start recording", error)
            displayStatus.text = "Could not start recording."
        }
        updateControls()
    }

    private fun stopRecording() {
        if (finishing) return
        finishing = true
        recording?.stop()
        updateControls()
    }

    private fun recordEvent(event: VideoRecordEvent) {
        if (isDestroyed) return
        takeMillis = event.recordingStats.recordedDurationNanos / 1_000_000L
        sampledAt = SystemClock.elapsedRealtime()
        when (event) {
            is VideoRecordEvent.Start -> {
                recordingStarted = true
                displayStatus.text = if (bokeh && blur > 0) bokehRecordingMessage() else "Recording clean."
            }
            is VideoRecordEvent.Status -> {
                val stats = event.recordingStats
                val seconds = stats.recordedDurationNanos / 1_000_000_000L
                time.text = String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60)
                val audio = stats.audioStats
                if (audio.hasAudio()) {
                    recordingAudio = true
                    val peak = audio.audioAmplitude.coerceIn(0.0, 1.0)
                    val db = 20 * log10(peak.coerceAtLeast(0.001))
                    audioMeter.progress = ((db + 60) * 100 / 60).roundToInt().coerceIn(0, 100)
                    audioMeter.progressTintList = ColorStateList.valueOf(if (peak >= 0.98) RED else ACCENT)
                    audioLabel.text = if (peak >= 0.98) "Mic peak" else "${db.roundToInt()} dBFS"
                } else {
                    audioMeter.progress = 0
                    audioLabel.text = when {
                        !takeWithAudio -> "Mic off"
                        audio.hasError() -> "Audio error"
                        else -> "Mic starting"
                    }
                }
            }
            is VideoRecordEvent.Finalize -> {
                recordingStarted = false
                recording = null
                finishing = false
                val uri = event.outputResults.outputUri
                val playable = uri != Uri.EMPTY && (!event.hasError() || event.error in setOf(
                    VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE,
                    VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE,
                    VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED,
                ))
                val message = if (playable) {
                    if (event.hasError()) "Partial take saved. Review before using."
                    else if (!takeWithAudio) "Silent take saved to Movies/Creator Camera."
                    else if (!recordingAudio) "Take saved. Check audio before using."
                    else "Take saved to Movies/Creator Camera."
                } else {
                    Log.w(TAG, "Recording finalize error ${event.error}", event.cause)
                    when (event.error) {
                        VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE -> "Could not save. Free up storage and retry."
                        VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA -> "No video was captured. Wait for the preview and retry."
                        VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED -> "Video encoder failed. Try Clean at standard resolution."
                        else -> "Could not save this take."
                    }
                }
                audioMeter.progress = 0
                refreshProject()
                updateControls()
                if (fallbackAfterRecording) {
                    fallbackAfterRecording = false
                    fallbackMessage = "$message Clean camera ready."
                    bind(false)
                } else {
                    displayStatus.text = message
                }
            }
        }
    }

    private fun applyLook() {
        processor?.strength = if (bokeh) blur / 100f else 0f
        if (!bokeh || blur == 0) maskReady = false
        updateControls()
        if (ready) displayStatus.text = idleMessage()
    }

    private fun refreshBlurStatus() {
        quickBlur.text = when {
            processor == null || !bokeh || blur == 0 || processor?.compare == true -> "Clean Cam"
            maskReady -> "Bokeh $blur%"
            else -> "Tracking…"
        }
    }

    private fun idleMessage(): String = when {
        bokeh && blur > 0 && processor != null -> if (maskReady) MASK_READY else MASK_WAIT
        else -> "Clean camera ready."
    }

    private fun bokehRecordingMessage() = if (maskReady) "Recording with bokeh."
        else "Recording clean until a person is tracked."

    private fun updateControls() {
        projectButton.isEnabled = recording == null && countdown == null && !finishing && queuedClips.isEmpty() && !sending
        createVideo.isEnabled = projectButton.isEnabled
        sceneAction.isEnabled = projectButton.isEnabled && projects.current() != null
        projectTitle.isEnabled = projectButton.isEnabled
        val adjustable = !reviewing && ready && recording == null && countdown == null && !finishing
        snapshot.isEnabled = ready && !reviewing && !finishing && countdown == null
        val cameraBlur = processor != null && bokeh
        modeButton.text = if (cameraBlur) "Bokeh $blur%" else "Bokeh off"
        refreshBlurStatus()
        rate.text = if (fpsRequested && !compatibilityMode) "30 fps" else "Auto fps"
        modeButton.isEnabled = adjustable
        format.isEnabled = adjustable && !bokeh && supports4K
        format.contentDescription = if (format.isEnabled) "$formatDescription. Switch recording resolution." else formatDescription
        audioLabel.isEnabled = adjustable
        if (recording == null) {
            audioLabel.text = when {
                !audioEnabled -> "Mic off"
                has(Manifest.permission.RECORD_AUDIO) -> "Mic on"
                else -> "Mic permission"
            }
        }
        val shutter = when {
            !has(Manifest.permission.CAMERA) -> "Allow"
            finishing -> "Saving"
            previewRetry -> "Retry"
            countdown != null -> "Cancel"
            recording != null -> "Stop"
            else -> "Record"
        }
        recordButton.contentDescription = shutter
        recordButton.text = if (shutter == "Record" || shutter == "Stop") "" else shutter
        recordButton.setTextColor(Color.WHITE)
        val ring = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setStroke(dp(3), if (finishing) MUTED else INK)
        }
        val core = GradientDrawable().apply {
            shape = if (shutter == "Stop") GradientDrawable.RECTANGLE else GradientDrawable.OVAL
            cornerRadius = dp(6).toFloat()
            setColor(if (shutter == "Record" || shutter == "Stop") 0xFFFF202B.toInt() else PANEL)
        }
        val inset = dp(if (shutter == "Stop") 18 else 7)
        recordButton.background = android.graphics.drawable.LayerDrawable(arrayOf(ring, core)).apply {
            setLayerInset(1, inset, inset, inset, inset)
        }
        time.visibility = if (recording != null) View.VISIBLE else View.GONE
        time.background = tile(RED)
        audioMeter.visibility = if (recording != null && takeWithAudio) View.VISIBLE else View.GONE
        if (processor?.compare != true) {
            compareButton.text = "Compare"
            compareButton.selectedTile(false)
        }
        recordButton.isEnabled = !has(Manifest.permission.CAMERA) ||
            (!reviewing && !finishing && (recording != null || countdown != null || previewRetry ||
                (ready && !lookChangePending && !loadingClips && !sending && queuedClips.isEmpty())))
        focusButton.text = if (focusLocked) "Unlock" else "Lock focus"
        lockButton.text = if (lookLocked) "Look locked" else when {
            aeLockSupported && awbLockSupported -> "Lock AE/WB"
            aeLockSupported -> "Lock AE"
            awbLockSupported -> "Lock WB"
            else -> "AE/WB"
        }
        timerButton.text = if (timerSeconds == 0) "Timer off" else "Timer ${timerSeconds}s"
        focusButton.selectedTile(focusLocked)
        gridButton.selectedTile(guides.grid)
        timerButton.selectedTile(timerSeconds != 0)
        lockButton.selectedTile(lookLocked)
        modeButton.selectedTile(cameraBlur)
        modeButton.background = tile(0xD0121214.toInt())
        modeButton.setTextColor(INK)
        modeButton.compoundDrawableTintList = ColorStateList.valueOf(if (cameraBlur) ACCENT else MUTED)
        compareButton.visibility = if (cameraBlur) View.VISIBLE else View.GONE
        focusButton.isEnabled = !reviewing && ready && countdown == null && !finishing && !lookChangePending
        lockButton.isEnabled = adjustable && !lookChangePending && (aeLockSupported || awbLockSupported)
        timerButton.isEnabled = adjustable
        clipButton.isEnabled = countdown == null && recording == null && !finishing
        clipButton.contentDescription = if (reviewing) "Live camera" else "Show project clips"
        clipButton.background = if (reviewing) tile(PANEL) else tile(0x44000000)
        listOf(gridButton, focusButton, lockButton, timerButton).forEachIndexed { index, source ->
            val target = rail.getChildAt(index) as TextView
            target.isEnabled = source.isEnabled
            target.contentDescription = source.text
            target.compoundDrawableTintList = ColorStateList.valueOf(if (source.isSelected) ACCENT else Color.WHITE)
            target.alpha = if (source.isEnabled) 1f else .45f
        }
        updateSync()
        blurLabel.text = "Blur $blur%"
        blurSlider.isEnabled = adjustable
        compareButton.isEnabled = adjustable && cameraBlur && blur > 0
        listOf(modeButton, recordButton, focusButton, lockButton, timerButton, clipButton,
            blurSlider, compareButton).forEach { it.alpha = if (it.isEnabled) 1f else .45f }
    }

    private fun saveSnapshot() {
        val frame = runCatching { preview.bitmap }.getOrNull()
        if (frame == null || frame.width < 2 || frame.height < 2) {
            displayStatus.text = "Wait for the live preview."
            return
        }
        libraryWorker.execute {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "Snapshot_${System.currentTimeMillis()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Creator Camera/")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val result = runCatching {
                val uri = checkNotNull(contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
                try {
                    checkNotNull(contentResolver.openOutputStream(uri)).use {
                        check(frame.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it))
                    }
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    check(contentResolver.update(uri, values, null, null) == 1)
                } catch (error: Exception) {
                    contentResolver.delete(uri, null, null)
                    throw error
                }
            }
            frame.recycle()
            main.execute {
                if (!isDestroyed) android.widget.Toast.makeText(this,
                    if (result.isSuccess) "Snapshot saved to Pictures/Creator Camera" else "Snapshot failed",
                    android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openClip() {
        if (reviewing) {
            closeReview()
            return
        }
        val clip = projectClips.firstOrNull()
        if (clip == null) displayStatus.text = "No saved clips in this project."
        else playClip(clip.uri)
    }

    private fun playClip(uri: Uri) {
        if (recording != null || finishing || countdown != null) return
        showSheet(null)
        reviewing = true
        backHandler.isEnabled = true
        recordButton.visibility = View.INVISIBLE
        modeButton.visibility = View.INVISIBLE
        review.visibility = View.VISIBLE
        guides.visibility = View.GONE
        review.setVideoURI(uri)
        review.start()
        clipButton.text = "Live camera"
        updateControls()
    }

    private fun closeReview() {
        if (!reviewing) return
        reviewing = false
        backHandler.isEnabled = false
        recordButton.visibility = View.VISIBLE
        modeButton.visibility = View.VISIBLE
        review.stopPlayback()
        review.visibility = View.GONE
        guides.visibility = View.VISIBLE
        clipButton.text = projectClips.firstOrNull()?.let { clipTime(it) } ?: ""
        updateControls()
    }

    override fun onStart() {
        super.onStart()
        watchForPreview()
    }

    override fun onStop() {
        closeReview()
        stopMonitor()
        ready = false
        preview.removeCallbacks(previewWatchdog)
        focusLocked = false
        lookLocked = false
        faceRegion = null
        manualUntil = 0L
        camera?.let { active ->
            active.cameraControl.cancelFocusAndMetering()
            Camera2CameraControl.from(active.cameraControl).clearCaptureRequestOptions()
        }
        cancelCountdown()
        if (recording != null) stopRecording()
        super.onStop()
    }

    override fun onDestroy() {
        libraryWorker.shutdownNow()
        preview.removeCallbacks(previewWatchdog)
        val bound = listOfNotNull(finder, video)
        if (bound.isNotEmpty()) provider?.unbind(*bound.toTypedArray())
        processor?.close()
        recording?.close()
        super.onDestroy()
    }

    private fun has(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun row(rowGravity: Int) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = rowGravity
    }

    private fun label(value: String, size: Int, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        typeface = resources.getFont(if (bold) R.font.inter_semibold else R.font.inter_regular)
        includeFontPadding = false
    }

    private fun button(value: String, click: () -> Unit) = label(value, 12, INK, true).apply {
        background = controlBackground(PANEL)
        gravity = Gravity.CENTER
        setSingleLine(true)
        ellipsize = android.text.TextUtils.TruncateAt.END
        isFocusable = true
        setPadding(dp(8), 0, dp(8), 0)
        setOnClickListener { click() }
    }

    private fun TextView.selectedTile(active: Boolean) {
        background = controlBackground(if (active) SELECTED else PANEL, if (active) ACTIVE_EDGE else BORDER)
        val tint = if (active) ACCENT else INK
        setTextColor(tint)
        compoundDrawableTintList = ColorStateList.valueOf(tint)
        isSelected = active
    }

    private fun TextView.icon(resource: Int) {
        val glyph = ContextCompat.getDrawable(this@MainActivity, resource)?.mutate() ?: return
        glyph.setTint(currentTextColor)
        compoundDrawablePadding = dp(6)
        setCompoundDrawablesRelativeWithIntrinsicBounds(glyph, null, null, null)
    }

    private fun headerAction(width: Int) = LinearLayout.LayoutParams(dp(width), dp(44)).apply {
        marginStart = dp(5)
    }

    private fun scrollTray(content: View) = android.widget.HorizontalScrollView(this).apply {
        background = null
        isHorizontalScrollBarEnabled = false
        setOnScrollChangeListener { _, _, _, _, _ -> loadThumbnails() }
        addView(content, FrameLayout.LayoutParams(-2, -1))
    }

    private fun controlBackground(color: Int, edge: Int = BORDER) =
        android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x24FFFFFF), tile(color).apply {
            setStroke(dp(1), edge)
        }, null)

    private fun tile(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(10).toFloat()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private inner class Guides : View(this) {
        var grid = true
        private var point: Pair<Float, Float>? = null
        private val clearPoint = Runnable { point = null; invalidate() }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp(1).toFloat() }

        fun mark(x: Float, y: Float) {
            point = x to y
            removeCallbacks(clearPoint)
            postDelayed(clearPoint, 1700)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val frameWidth = width.toFloat()
            val frameHeight = height.toFloat()
            val left = (width - frameWidth) / 2f
            val top = (height - frameHeight) / 2f
            if (grid) {
                paint.color = 0x42FFFFFF
                for (i in 1..2) {
                    val x = left + frameWidth * i / 3f
                    val y = top + frameHeight * i / 3f
                    canvas.drawLine(x, top, x, top + frameHeight, paint)
                    canvas.drawLine(left, y, left + frameWidth, y, paint)
                }
            }
            point?.let { (x, y) ->
                paint.color = ACCENT
                paint.style = Paint.Style.STROKE
                val radius = dp(14).toFloat()
                canvas.drawRect(x - radius, y - radius, x + radius, y + radius, paint)
                paint.style = Paint.Style.FILL
            }
        }
    }

    companion object {
        private const val TAG = "CreatorCamera"
        private const val BACKGROUND = 0xFF121214.toInt()
        private const val SURFACE = 0xFF14161B.toInt()
        private const val PANEL = 0xFF202228.toInt()
        private const val BORDER = 0xFF34363C.toInt()
        private const val ACTIVE_EDGE = 0xFFF5B82E.toInt()
        private const val SELECTED = 0xFF382E1B.toInt()
        private const val INK = 0xFFF3F0E8.toInt()
        private const val MUTED = 0xFFB2B9B8.toInt()
        private const val ACCENT = 0xFFF5B82E.toInt()
        private const val RED = 0xFFBA363F.toInt()
        private const val MASK_READY = "Bokeh tracking"
        private const val MASK_WAIT = "Clean · move closer for bokeh"
    }
}
