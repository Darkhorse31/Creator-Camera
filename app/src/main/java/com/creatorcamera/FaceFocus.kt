package com.creatorcamera

import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.os.SystemClock
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Preview
import java.util.concurrent.Executor

/** Use sensor coordinates throughout, independent of screen rotation and preview scaling. */
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
internal class FaceFocus(
    private val main: Executor,
    private val report: (String, MeteringRectangle?) -> Unit,
) : CameraCaptureSession.CaptureCallback() {
    private var lastReport = 0L
    private var faceDetection = false
    private var canMeter = false

    fun configure(builder: Preview.Builder, info: Camera2CameraInfo) {
        val interop = Camera2Interop.Extender(builder)
        val modes = info.getCameraCharacteristic(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
        val mode = modes?.firstOrNull { it == CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE }
            ?: modes?.firstOrNull { it == CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL }
        if (mode != null) {
            faceDetection = true
            interop.setCaptureRequestOption(CaptureRequest.STATISTICS_FACE_DETECT_MODE, mode)
        }
        canMeter = (info.getCameraCharacteristic(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0
        interop.setSessionCaptureCallback(this)
    }

    override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastReport < 180) return
        lastReport = now
        val face = result.get(CaptureResult.STATISTICS_FACES)?.maxByOrNull {
            it.bounds.width() * it.bounds.height()
        }
        val crop = result.get(CaptureResult.SCALER_CROP_REGION)
        val bounds = face?.let { Rect(it.bounds) }
        val region = if (canMeter && bounds != null && crop != null && bounds.intersect(crop) && !bounds.isEmpty)
            MeteringRectangle(bounds, 900) else null
        val focus = when (result.get(CaptureResult.CONTROL_AF_STATE)) {
            CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN, CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> "Focusing"
            CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED, CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED -> "Focused"
            CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED, CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED -> "Check focus"
            else -> "Auto focus"
        }
        val label = when {
            face != null -> "Face · $focus"
            faceDetection -> "No face · $focus"
            else -> focus
        }
        main.execute { report(label, region) }
    }
}
