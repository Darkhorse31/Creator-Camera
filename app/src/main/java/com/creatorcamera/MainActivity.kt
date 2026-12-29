package com.creatorcamera

import android.Manifest
import android.content.ContentValues
import android.content.Intent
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
import android.util.Log
import android.util.Range
import android.util.Rational
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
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
    private var blur = 45
    private var bokeh = true
    private var lastClip: Uri? = null
    private var aeLockSupported = false
    private var awbLockSupported = false
    private var fpsRequested = false
    private var recordingAudio = false

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (has(Manifest.permission.CAMERA)) startCamera()
        else {
            displayStatus.text = "Camera access is required. Tap Allow."
            recordButton.text = "Allow"
            recordButton.isEnabled = true
        }
    }
    private val askForMicrophone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && ready && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            audioLabel.text = "Mic ready"
            arm()
        } else {
            displayStatus.text = "Microphone access is required. Tap Record to retry."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        timerSeconds = prefs.getInt("timer", 3)
        blur = prefs.getInt("blur", 45).coerceIn(0, 100)
        bokeh = prefs.getBoolean("bokeh", true)
        lastClip = prefs.getString("last_clip", null)?.let(Uri::parse)
        buildScreen()
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        if (has(Manifest.permission.CAMERA)) startCamera() else requestAccess()
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BACKGROUND)
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        val header = row(Gravity.CENTER_VERTICAL)
        header.addView(label("Creator Camera", 19, INK, true), LinearLayout.LayoutParams(0, -2, 1f))
        format = label("Rear camera · SDR", 12, MUTED, true)
        header.addView(format)
        time = label("00:00", 15, INK, true).apply {
            minWidth = dp(70)
            gravity = Gravity.END
            typeface = Typeface.MONOSPACE
        }
        header.addView(time)
        root.addView(header, LinearLayout.LayoutParams(-1, dp(29)))

        val body = row(Gravity.CENTER_VERTICAL)
        val frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        preview = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
            contentDescription = "Camera preview. Tap to set a focus point."
            setOnTouchListener { view, event ->
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    view.performClick()
                    focusAt(event.x, event.y, focusLocked)
                }
                true
            }
        }
        val image = FrameLayout(this)
        frame.addView(image, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
        frame.addOnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
            val width = minOf(right - left, (bottom - top) * 16 / 9)
            val height = width * 9 / 16
            if (width > 0 && height > 0 && (image.layoutParams.width != width || image.layoutParams.height != height)) {
                image.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.CENTER)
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
        val rail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(10), 0, 0, 0)
        }
        modeButton = button("") {
            bokeh = !bokeh
            prefs.edit().putBoolean("bokeh", bokeh).apply()
            applyLook()
        }
        recordButton = button("Record") { recordAction() }
        clipButton = button("Last clip") { openClip() }
        rail.addView(modeButton, railParams())
        rail.addView(recordButton, railParams())
        rail.addView(clipButton, railParams())
        body.addView(frame, LinearLayout.LayoutParams(0, -1, 1f))
        body.addView(rail, LinearLayout.LayoutParams(dp(108), -1))
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))

        val controls = row(Gravity.CENTER_VERTICAL)
        focusButton = button("Focus") {
            focusAt(preview.width / 2f, preview.height / 2f, !focusLocked)
        }
        lockButton = button("Lock AE/WB") { toggleLookLock() }
        gridButton = button(if (guides.grid) "Grid on" else "Grid off") {
            guides.grid = !guides.grid
            prefs.edit().putBoolean("grid", guides.grid).apply()
            gridButton.text = if (guides.grid) "Grid on" else "Grid off"
            guides.invalidate()
        }
        timerButton = button("") {
            timerSeconds = when (timerSeconds) { 0 -> 3; 3 -> 10; else -> 0 }
            prefs.edit().putInt("timer", timerSeconds).apply()
            updateControls()
        }
        compareButton = button("Hold clean") {}
        compareButton.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> processor?.compare = true
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> processor?.compare = false
            }
            true
        }
        blurLabel = label("Blur", 12, INK, true).apply { gravity = Gravity.CENTER }
        blurSlider = SeekBar(this).apply {
            max = 100
            progress = blur
            contentDescription = "Background blur strength"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    prefs.edit().putInt("blur", blur).apply()
                }
                override fun onProgressChanged(seekBar: SeekBar, value: Int, user: Boolean) {
                    if (!user) return
                    blur = value
                    prefs.edit().putInt("blur", blur).apply()
                    applyLook()
                }
            })
        }
        listOf(focusButton, lockButton, gridButton, timerButton, compareButton).forEach { control ->
            controls.addView(control, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                marginEnd = dp(5)
            })
        }
        controls.addView(blurLabel, LinearLayout.LayoutParams(dp(58), -1))
        controls.addView(blurSlider, LinearLayout.LayoutParams(0, -1, 1.35f))
        root.addView(controls, LinearLayout.LayoutParams(-1, dp(45)).apply { topMargin = dp(4) })

        val status = row(Gravity.CENTER_VERTICAL)
        displayStatus = label("Opening rear camera…", 12, MUTED)
        status.addView(displayStatus, LinearLayout.LayoutParams(0, -2, 1f))
        audioLabel = label(if (has(Manifest.permission.RECORD_AUDIO)) "Mic ready" else "Mic permission needed",
            11, MUTED, true).apply { gravity = Gravity.END }
        status.addView(audioLabel)
        audioMeter = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(PANEL)
            contentDescription = "Microphone peak"
        }
        status.addView(audioMeter, LinearLayout.LayoutParams(dp(76), dp(5)).apply { marginStart = dp(8) })
        root.addView(status, LinearLayout.LayoutParams(-1, dp(22)))
        setContentView(root)
        updateControls()
    }

    private fun startCamera() {
        recordButton.isEnabled = false
        recordButton.text = "Record"
        displayStatus.text = "Opening rear camera…"
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (isDestroyed || isFinishing) return@addListener
            try {
                provider = future.get()
                preview.post { if (!isDestroyed) bind(true) }
            } catch (error: Exception) {
                Log.e(TAG, "Could not load CameraX", error)
                displayStatus.text = "Camera unavailable."
            }
        }, main)
    }

    private fun bind(withEffect: Boolean) {
        val source = provider ?: return
        ready = false
        camera = null
        video = null
        lookLocked = false
        focusLocked = false
        maskReady = false
        source.unbindAll()
        processor?.close()
        processor = null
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
            val finder = Preview.Builder().setTargetRotation(rotation).build().also {
                it.setSurfaceProvider(preview.surfaceProvider)
            }
            val recorder = Recorder.Builder().setQualitySelector(
                QualitySelector.fromOrderedList(listOf(Quality.FHD, Quality.HD),
                    FallbackStrategy.lowerQualityOrHigherThan(Quality.HD))
            ).build()
            val capture = VideoCapture.Builder(recorder)
                .setTargetRotation(rotation)
                .setDynamicRange(DynamicRange.SDR)
                .apply {
                    if (fpsRequested) setTargetFrameRate(Range(30, 30))
                }.build()
            val group = UseCaseGroup.Builder().setViewPort(viewport).addUseCase(finder).addUseCase(capture)
            if (withEffect) {
                lateinit var effect: BokehProcessor
                effect = BokehProcessor(
                    onError = { error -> main.execute { if (processor === effect) effectFailed(error) } },
                    onMaskReady = { hasMask -> main.execute {
                        if (!isDestroyed && processor === effect) {
                            maskReady = hasMask
                            if (recording != null && !finishing && bokeh && blur > 0) displayStatus.text = idleMessage()
                            else if (ready && countdown == null && (displayStatus.text == MASK_WAIT || displayStatus.text == MASK_READY)) {
                                displayStatus.text = idleMessage()
                            }
                        }
                    } },
                )
                processor = effect
                group.addEffect(effect.effect)
            }
            camera = source.bindToLifecycle(this, selector, group.build())
            video = capture
            ready = true
            val size = capture.resolutionInfo?.cropRect
            val resolution = size?.let { "${maxOf(it.width(), it.height())}×${minOf(it.width(), it.height())}" } ?: "HD"
            format.text = if (fpsRequested) "$resolution · 30 fps target · SDR" else "$resolution · Auto fps · SDR"
            applyLook()
            if (!withEffect) displayStatus.text = "Bokeh unavailable. Clean recording ready."
        } catch (error: Exception) {
            Log.e(TAG, "Camera binding failed", error)
            if (withEffect) bind(false) else {
                displayStatus.text = "Could not open the rear camera."
                updateControls()
            }
        }
    }

    private fun effectFailed(error: Throwable) {
        if (isDestroyed || processor == null) return
        Log.e(TAG, "Bokeh pipeline failed", error)
        if (recording != null) {
            displayStatus.text = "Camera effect failed. Finishing this clip…"
            stopRecording()
        } else {
            cancelCountdown()
            bind(false)
        }
        fallbackAfterRecording = finishing
    }

    private var fallbackAfterRecording = false

    private fun focusAt(x: Float, y: Float, lock: Boolean) {
        val activeCamera = camera ?: return
        if (!ready || countdown != null || finishing || recording != null) return
        if (focusLocked && !lock) {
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
        val future = Camera2CameraControl.from(activeCamera.cameraControl).setCaptureRequestOptions(options)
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

    private fun requestAccess() {
        permissions.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
    }

    private fun recordAction() {
        if (!has(Manifest.permission.CAMERA)) {
            requestAccess()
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
        if (!ready || finishing) return
        if (!has(Manifest.permission.RECORD_AUDIO)) {
            askForMicrophone.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        arm()
    }

    private fun arm() {
        processor?.compare = false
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
        if (!ready || !has(Manifest.permission.RECORD_AUDIO)) {
            updateControls()
            return
        }
        val filename = "Take_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, filename)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Creator Camera")
        }
        val options = MediaStoreOutputOptions.Builder(contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values).build()
        try {
            time.text = "00:00"
            audioLabel.text = "Mic starting"
            recordingAudio = false
            recording = recorder.prepareRecording(this, options).withAudioEnabled().start(main, ::recordEvent)
            displayStatus.text = "Starting take…"
        } catch (error: Exception) {
            Log.e(TAG, "Could not start recording", error)
            displayStatus.text = "Could not start recording."
            audioLabel.text = "Mic ready"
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
        when (event) {
            is VideoRecordEvent.Start -> {
                displayStatus.text = if (bokeh && processor != null && blur > 0) idleMessage() else "Recording clean."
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
                    audioLabel.text = if (audio.hasError()) "Audio error" else "Mic starting"
                }
            }
            is VideoRecordEvent.Finalize -> {
                recording = null
                finishing = false
                val uri = event.outputResults.outputUri
                val playable = uri != Uri.EMPTY && (!event.hasError() || event.error in setOf(
                    VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE,
                    VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE,
                    VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED,
                ))
                val message = if (playable) {
                    lastClip = uri
                    prefs.edit().putString("last_clip", uri.toString()).apply()
                    if (event.hasError()) "Partial take saved. Review before using."
                    else if (!recordingAudio) "Take saved. Check audio before using."
                    else "Take saved to Movies/Creator Camera."
                } else {
                    Log.w(TAG, "Recording finalize error ${event.error}", event.cause)
                    "Could not save this take."
                }
                audioMeter.progress = 0
                audioLabel.text = "Mic ready"
                updateControls()
                if (fallbackAfterRecording) {
                    fallbackAfterRecording = false
                    bind(false)
                }
                displayStatus.text = message
            }
        }
    }

    private fun applyLook() {
        processor?.strength = if (bokeh) blur / 100f else 0f
        if (!bokeh || blur == 0) maskReady = false
        updateControls()
        if (ready) displayStatus.text = idleMessage()
    }

    private fun idleMessage(): String = when {
        bokeh && blur > 0 && processor != null -> if (maskReady) MASK_READY else MASK_WAIT
        else -> "Clean camera ready."
    }

    private fun updateControls() {
        val adjustable = ready && recording == null && countdown == null && !finishing
        val cameraBlur = processor != null && bokeh
        modeButton.text = if (cameraBlur) "Bokeh" else "Clean"
        modeButton.isEnabled = adjustable && processor != null
        modeButton.background = tile(if (cameraBlur) SELECTED else PANEL)
        recordButton.text = when {
            !has(Manifest.permission.CAMERA) -> "Allow"
            finishing -> "Saving"
            countdown != null -> "Cancel"
            recording != null -> "Stop"
            else -> "Record"
        }
        recordButton.background = tile(if (recording != null) RED else ACCENT)
        recordButton.setTextColor(if (recording != null) Color.WHITE else BACKGROUND)
        recordButton.isEnabled = !has(Manifest.permission.CAMERA) || (ready && !finishing && !lookChangePending)
        focusButton.text = if (focusLocked) "Focus locked" else "Lock focus"
        lockButton.text = if (lookLocked) "Look locked" else when {
            aeLockSupported && awbLockSupported -> "Lock AE/WB"
            aeLockSupported -> "Lock AE"
            awbLockSupported -> "Lock WB"
            else -> "AE/WB"
        }
        timerButton.text = if (timerSeconds == 0) "Timer off" else "Timer ${timerSeconds}s"
        focusButton.isEnabled = adjustable
        lockButton.isEnabled = adjustable && !lookChangePending && (aeLockSupported || awbLockSupported)
        timerButton.isEnabled = adjustable
        clipButton.isEnabled = lastClip != null && countdown == null && recording == null && !finishing
        blurLabel.text = if (cameraBlur) "Blur $blur" else "Blur"
        blurSlider.isEnabled = adjustable && cameraBlur
        compareButton.isEnabled = adjustable && cameraBlur && blur > 0
        listOf(modeButton, recordButton, focusButton, lockButton, timerButton, clipButton,
            blurSlider, compareButton).forEach { it.alpha = if (it.isEnabled) 1f else .45f }
    }

    private fun openClip() {
        val clip = lastClip ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(clip, "video/mp4")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: Exception) {
            displayStatus.text = "Open the take from Movies/Creator Camera."
        }
    }

    override fun onStop() {
        cancelCountdown()
        if (recording != null) stopRecording()
        super.onStop()
    }

    override fun onDestroy() {
        provider?.unbindAll()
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
        if (bold) setTypeface(typeface, Typeface.BOLD)
        includeFontPadding = false
    }

    private fun button(value: String, click: () -> Unit) = label(value, 12, INK, true).apply {
        background = tile(PANEL)
        gravity = Gravity.CENTER
        maxLines = 2
        isFocusable = true
        setPadding(dp(3), dp(2), dp(3), dp(2))
        setOnClickListener { click() }
    }

    private fun railParams() = LinearLayout.LayoutParams(-1, dp(44)).apply {
        topMargin = dp(3)
        bottomMargin = dp(3)
    }

    private fun tile(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(7).toFloat()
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
            val frameWidth = minOf(width.toFloat(), height * 16f / 9f)
            val frameHeight = frameWidth * 9f / 16f
            val left = (width - frameWidth) / 2f
            val top = (height - frameHeight) / 2f
            if (grid) {
                paint.color = 0x55FFFFFF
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
        private const val BACKGROUND = 0xFF101315.toInt()
        private const val PANEL = 0xFF252B2D.toInt()
        private const val SELECTED = 0xFF4D3B2A.toInt()
        private const val INK = 0xFFF3F0E8.toInt()
        private const val MUTED = 0xFFB2B9B8.toInt()
        private const val ACCENT = 0xFFF0CA91.toInt()
        private const val RED = 0xFFBA363F.toInt()
        private const val MASK_READY = "Bokeh tracking"
        private const val MASK_WAIT = "Waiting for bokeh tracking…"
    }
}
