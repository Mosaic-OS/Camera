package app.grapheneos.camera.receive

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.util.Range
import androidx.camera.camera2.interop.applyCamera2InteropAsync
import androidx.camera.camera2.interop.cameraCharacteristics
import androidx.camera.core.Camera
import androidx.camera.core.CameraControl
import kotlin.math.pow
import kotlin.math.roundToInt

class ExposureController private constructor(
    private val control: CameraControl,
    private val isoRange: Range<Int>,
    private val exposureRange: Range<Long>,
    private val nominalFrameNanos: Long
) {

    private val phaseLock = PhaseLock(nominalFrameNanos)

    private var manual = false
    private var released = false

    private var aeExposure = 0L
    private var aeIso = 0
    private var aeConverged = false

    private var exposure = 0L
    private var iso = 0
    private var frameDuration = nominalFrameNanos
    private var targetLuma = 0f

    private var windowStart = 0L
    private var lumaSum = 0.0
    private var lumaFrames = 0
    private var framesWithCodes = 0
    private var lastCodesAt = 0L

    @Synchronized
    fun onCaptureResult(result: CaptureResult) {
        if (result.get(CaptureResult.CONTROL_AE_MODE) == CaptureResult.CONTROL_AE_MODE_OFF) return
        aeExposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
        aeIso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
        aeConverged = when (result.get(CaptureResult.CONTROL_AE_STATE)) {
            CaptureResult.CONTROL_AE_STATE_CONVERGED,
            CaptureResult.CONTROL_AE_STATE_LOCKED,
            CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED -> true
            null -> true
            else -> false
        }
    }

    @Synchronized
    fun onFrame(frame: FrameReport) {
        if (released) return
        val now = System.nanoTime()
        val codes = frame.centers.size / 2

        if (manual) {
            val wanted = phaseLock.onFrame(frame.timestampNanos, frame.centers)
            if (wanted != frameDuration) {
                frameDuration = wanted
                applyManual()
            }
        }

        if (windowStart == 0L) windowStart = now
        lumaSum += frame.meanLuma
        lumaFrames++
        if (codes > 0) {
            framesWithCodes++
            lastCodesAt = now
        }
        if (now - windowStart < WINDOW_NANOS) return

        val luma = (lumaSum / lumaFrames).toFloat()
        if (!manual) {
            val aimed = framesWithCodes >= MIN_FRAMES_WITH_CODES
            if (aimed && aeConverged && aeIso > 0 && aeExposure > TARGET_EXPOSURE_NANOS * 6 / 5) {
                enterManual(luma)
            }
        } else if (now - lastCodesAt > RELEASE_AFTER_NANOS) {
            leaveManual()
        } else {
            adjust(luma)
        }
        windowStart = now
        lumaSum = 0.0
        lumaFrames = 0
        framesWithCodes = 0
    }

    @Synchronized
    fun release() {
        released = true
        if (manual) {
            manual = false
            phaseLock.reset()
            restoreAuto()
        }
    }

    private fun enterManual(luma: Float) {

        val brightness = aeExposure.toDouble() * aeIso
        exposure = TARGET_EXPOSURE_NANOS.coerceIn(exposureRange.lower, exposureRange.upper)
        iso = (brightness / exposure).roundToInt().coerceIn(isoRange.lower, isoRange.upper)

        if (iso.toDouble() * exposure < brightness * 0.9) {
            exposure = (brightness / iso).toLong()
                .coerceIn(exposureRange.lower, minOf(exposureRange.upper, nominalFrameNanos))
        }
        targetLuma = luma
        frameDuration = nominalFrameNanos
        phaseLock.reset()
        manual = true
        applyManual()
    }

    private fun adjust(luma: Float) {
        if (luma < 1f || targetLuma < 1f) return
        val ratio = (targetLuma / luma).toDouble().coerceIn(0.5, 2.0)
        if (ratio in 0.93..1.07) return
        val next = (iso * ratio.pow(0.7)).roundToInt().coerceIn(isoRange.lower, isoRange.upper)
        if (next == iso) return
        iso = next
        applyManual()
    }

    private fun leaveManual() {
        manual = false
        phaseLock.reset()
        frameDuration = nominalFrameNanos
        restoreAuto()
    }

    private fun applyManual() {
        val exposureTime = exposure
        val sensitivity = iso
        val duration = frameDuration
        runCatching {
            control.applyCamera2InteropAsync {
                setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF
                )
                setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, exposureTime)
                setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, sensitivity)

                setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, duration)
            }
        }
    }

    private fun restoreAuto() {
        runCatching {
            control.applyCamera2InteropAsync {
                clearCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE)
                clearCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME)
                clearCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY)
                clearCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION)
            }
        }
    }

    companion object {

        const val TARGET_EXPOSURE_NANOS = 2_500_000L

        private const val WINDOW_NANOS = 500_000_000L
        private const val MIN_FRAMES_WITH_CODES = 5
        private const val RELEASE_AFTER_NANOS = 3_000_000_000L

        fun create(camera: Camera, frameRate: Range<Int>?): ExposureController? {
            val characteristics = camera.cameraInfo.cameraCharacteristics
            val capabilities =
                characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?: return null
            if (CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR !in capabilities)
                return null
            val isoRange = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                ?: return null
            val exposureRange =
                characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                ?: return null
            val fps = frameRate?.upper?.coerceAtLeast(1) ?: 30
            return ExposureController(
                camera.cameraControl, isoRange, exposureRange, 1_000_000_000L / fps
            )
        }
    }
}
