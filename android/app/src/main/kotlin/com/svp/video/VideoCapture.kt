package com.svp.video

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.WindowManager
import com.svp.network.VideoFlags
import java.util.concurrent.Executor
import kotlin.concurrent.thread
import kotlin.math.abs

private const val TAG = "VideoCapture"

/**
 * Captures frames via Camera2 directly into a hardware H.264 [MediaCodec] input surface
 * (zero-copy GPU path) and emits Annex-B H.264 access units.
 */
class VideoCapture(
    private val context: Context,
    private val requestedWidth: Int = 1280,
    private val requestedHeight: Int = 720,
    private val requestedFps: Int = 30,
    private val bitrateBps: Int = 3_000_000,
    private val useFrontCamera: Boolean = false,
    /** Explicit clockwise rotation in degrees (0, 90, 180, 270), or -1 for automatic sensor orientation. */
    private val rotationOverrideDegrees: Int = -1,
    initialTorchEnabled: Boolean = false,
) {
    @Volatile private var running = false
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var spsPps: ByteArray? = null
    @Volatile private var torchEnabled = initialTorchEnabled
    @Volatile private var flashAvailable = false
    @Volatile private var afAvailable = false
    @Volatile private var preferredAfMode = CaptureRequest.CONTROL_AF_MODE_OFF

    private var activeArraySize: Rect? = null
    private var maxAfRegions: Int = 0
    private var manualFocusPending: Boolean = false
    private var lastLoggedAfState: Int = -1

    private var inputSurface: Surface? = null
    private var activeFpsRange: Range<Int>? = null
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var drainThread: Thread? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null

    var activeWidth: Int = requestedWidth
        private set
    var activeHeight: Int = requestedHeight
        private set
    var rotationQuarters: Int = 0
        private set

    val isFlashAvailable: Boolean
        get() = flashAvailable

    @SuppressLint("MissingPermission")
    fun start(onEncodedFrame: (nalData: ByteArray, flags: Int, rotationQuarters: Int) -> Unit) {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = selectCameraId(manager, useFrontCamera)
            ?: throw IllegalStateException("No camera available on this device")

        val chars = manager.getCameraCharacteristics(cameraId)
        val chosenSize = selectSize(chars, requestedWidth, requestedHeight)
        activeWidth = chosenSize.width
        activeHeight = chosenSize.height

        val fpsRange = selectFpsRange(chars, requestedFps)
        activeFpsRange = fpsRange
        rotationQuarters = computeRotationQuarters(chars)
        flashAvailable = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        if (!flashAvailable) {
            torchEnabled = false
        }

        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toSet().orEmpty()
        preferredAfMode = selectContinuousAfMode(afModes)
        afAvailable = preferredAfMode != CaptureRequest.CONTROL_AF_MODE_OFF
        activeArraySize = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        lastLoggedAfState = -1
        manualFocusPending = false

        Log.i(
            TAG,
            "Starting camera=$cameraId (${if (useFrontCamera) "front" else "back"}) " +
                "${activeWidth}x${activeHeight} fps=$fpsRange bitrate=${bitrateBps / 1000}kbps " +
                "rot=${rotationQuarters * 90}° flash=$flashAvailable torch=$torchEnabled " +
                "afMode=$preferredAfMode afRegions=$maxAfRegions",
        )

        val encoder = createEncoder(activeWidth, activeHeight, fpsRange.upper, bitrateBps)
        val surface = encoder.createInputSurface()
        encoder.start()

        codec = encoder
        inputSurface = surface
        running = true

        // Drain encoded H.264 packets on a dedicated daemon thread.
        drainThread = thread(isDaemon = true, name = "svp-video-drain") {
            drainLoop(encoder, onEncodedFrame)
        }

        val ht = HandlerThread("svp-camera").also { it.start() }
        val handler = Handler(ht.looper)
        cameraThread = ht
        cameraHandler = handler

        manager.openCamera(
            cameraId,
            object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!running) {
                        camera.close()
                        return
                    }
                    cameraDevice = camera
                    startCaptureSession(camera, surface, handler)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    Log.w(TAG, "Camera disconnected")
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    Log.e(TAG, "Camera error: $error")
                    camera.close()
                    cameraDevice = null
                }
            },
            handler,
        )
    }

    /** Toggle the LED torch live without restarting the camera session. */
    fun setTorch(enabled: Boolean) {
        if (!flashAvailable) return
        torchEnabled = enabled
        cameraHandler?.post {
            applyRepeatingRequest()
        }
    }

    /** Trigger an immediate center autofocus scan, then resume continuous autofocus. */
    fun triggerFocus() {
        if (!afAvailable) return
        val handler = cameraHandler ?: return
        handler.post {
            val camera = cameraDevice ?: return@post
            val session = captureSession ?: return@post
            val surface = inputSurface ?: return@post
            if (!running) return@post

            try {
                // 1. Cancel any previous AF lock
                val cancelReq = createBaseRequestBuilder(camera, surface, CaptureRequest.CONTROL_AF_MODE_AUTO).apply {
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                }.build()
                session.capture(cancelReq, null, handler)

                // 2. Start a one-shot center AF scan in AUTO mode
                val focusRegion = buildCenterAfRegion()
                val triggerBuilder = createBaseRequestBuilder(camera, surface, CaptureRequest.CONTROL_AF_MODE_AUTO).apply {
                    if (focusRegion != null) {
                        set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(focusRegion))
                    }
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                }
                // Keep repeating in AUTO (IDLE) briefly while scan runs so HAL completes focus.
                val holdBuilder = createBaseRequestBuilder(camera, surface, CaptureRequest.CONTROL_AF_MODE_AUTO).apply {
                    if (focusRegion != null) {
                        set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(focusRegion))
                    }
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                }
                manualFocusPending = true
                session.setRepeatingRequest(holdBuilder.build(), captureCallback, handler)
                session.capture(triggerBuilder.build(), captureCallback, handler)
                Log.i(TAG, "Triggered manual center autofocus scan")

                // Safety fallback: resume continuous AF after 1.8 s even if HAL doesn't lock.
                handler.postDelayed({
                    if (running && manualFocusPending) {
                        manualFocusPending = false
                        resumeContinuousAf()
                    }
                }, 1800L)
            } catch (e: Exception) {
                Log.w(TAG, "triggerFocus failed: ${e.message}")
                manualFocusPending = false
                applyRepeatingRequest()
            }
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            val afState = result.get(CaptureResult.CONTROL_AF_STATE) ?: return
            if (afState != lastLoggedAfState) {
                val dist = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
                Log.d(TAG, "AF state=$afState focusDist=$dist")
                lastLoggedAfState = afState
            }
            if (manualFocusPending && (
                    afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                )
            ) {
                manualFocusPending = false
                resumeContinuousAf()
            }
        }
    }

    /** Must be called on [cameraHandler]. */
    private fun resumeContinuousAf() {
        if (!running) return
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val surface = inputSurface ?: return
        val handler = cameraHandler ?: return
        try {
            val cancelReq = createBaseRequestBuilder(camera, surface, preferredAfMode).apply {
                set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
            }.build()
            session.capture(cancelReq, null, handler)
        } catch (_: Exception) {}
        applyRepeatingRequest()
    }

    private fun startCaptureSession(
        camera: CameraDevice,
        surface: Surface,
        handler: Handler,
    ) {
        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (!running) {
                    session.close()
                    return
                }
                captureSession = session
                applyRepeatingRequest()
                // Kick off an initial focus sweep so the lens locks sharply right on start.
                if (afAvailable) {
                    handler.postDelayed({ if (running) triggerFocus() }, 250L)
                }
                requestKeyFrame()
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                Log.e(TAG, "Camera capture session configuration failed")
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val executor = Executor { command -> handler.post(command) }
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(surface)),
                    executor,
                    stateCallback,
                )
                camera.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(listOf(surface), stateCallback, handler)
            }
        } catch (e: Exception) {
            Log.e(TAG, "createCaptureSession failed: ${e.message}")
        }
    }

    private fun createBaseRequestBuilder(
        camera: CameraDevice,
        surface: Surface,
        afMode: Int,
    ): CaptureRequest.Builder {
        // TEMPLATE_PREVIEW gives responsive continuous PDAF/AE/AWB on MediaTek/Qualcomm HALs
        // (unlike TEMPLATE_RECORD which heavily damps AF).
        return camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(surface)
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            set(CaptureRequest.CONTROL_AF_MODE, afMode)
            set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            activeFpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            if (flashAvailable) {
                set(
                    CaptureRequest.FLASH_MODE,
                    if (torchEnabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF,
                )
            }
        }
    }

    /** Must be called on [cameraHandler]. */
    private fun applyRepeatingRequest() {
        if (!running) return
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val surface = inputSurface ?: return
        val handler = cameraHandler ?: return

        try {
            val builder = createBaseRequestBuilder(camera, surface, preferredAfMode)
            session.setRepeatingRequest(builder.build(), captureCallback, handler)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update repeating capture request: ${e.message}")
        }
    }

    private fun buildCenterAfRegion(): MeteringRectangle? {
        if (maxAfRegions <= 0) return null
        val rect = activeArraySize ?: return null
        val cx = rect.centerX()
        val cy = rect.centerY()
        val halfW = rect.width() / 4
        val halfH = rect.height() / 4
        return MeteringRectangle(
            Rect(cx - halfW, cy - halfH, cx + halfW, cy + halfH),
            MeteringRectangle.METERING_WEIGHT_MAX,
        )
    }

    private fun selectContinuousAfMode(available: Set<Int>): Int = when {
        // CONTINUOUS_PICTURE uses fast continuous PDAF and refocuses quickly on near/far changes.
        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in available ->
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO in available ->
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
        CaptureRequest.CONTROL_AF_MODE_AUTO in available ->
            CaptureRequest.CONTROL_AF_MODE_AUTO
        else -> CaptureRequest.CONTROL_AF_MODE_OFF
    }

    private fun drainLoop(
        encoder: MediaCodec,
        onEncodedFrame: (nalData: ByteArray, flags: Int, rotationQuarters: Int) -> Unit,
    ) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val outIndex = try {
                encoder.dequeueOutputBuffer(info, 25_000L)
            } catch (e: IllegalStateException) {
                if (running) Log.w(TAG, "Encoder dequeue interrupted: ${e.message}")
                break
            }

            if (outIndex < 0) continue

            try {
                val outBuf = encoder.getOutputBuffer(outIndex) ?: continue
                if (info.size <= 0) continue

                outBuf.position(info.offset)
                outBuf.limit(info.offset + info.size)
                val raw = ByteArray(info.size)
                outBuf.get(raw)

                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                val isKeyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                if (isConfig) {
                    spsPps = raw.copyOf()
                    onEncodedFrame(raw, VideoFlags.CONFIG, rotationQuarters)
                } else if (isKeyFrame) {
                    val cfg = spsPps
                    val payload = if (cfg != null && !containsSpsNal(raw)) {
                        ByteArray(cfg.size + raw.size).also { combined ->
                            System.arraycopy(cfg, 0, combined, 0, cfg.size)
                            System.arraycopy(raw, 0, combined, cfg.size, raw.size)
                        }
                    } else {
                        raw
                    }
                    val flags = VideoFlags.KEYFRAME or (if (cfg != null) VideoFlags.CONFIG else 0)
                    onEncodedFrame(payload, flags, rotationQuarters)
                } else {
                    onEncodedFrame(raw, VideoFlags.NONE, rotationQuarters)
                }
            } finally {
                runCatching { encoder.releaseOutputBuffer(outIndex, false) }
            }
        }
    }

    /** Ask the hardware encoder to emit an IDR keyframe as soon as possible. */
    fun requestKeyFrame() {
        val enc = codec ?: return
        if (!running) return
        runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            enc.setParameters(params)
        }
    }

    fun stop() {
        running = false
        manualFocusPending = false
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null

        runCatching { cameraDevice?.close() }
        cameraDevice = null

        val enc = codec
        codec = null
        runCatching { enc?.signalEndOfInputStream() }
        drainThread?.join(500)
        drainThread = null

        runCatching { enc?.stop() }
        runCatching { enc?.release() }

        runCatching { inputSurface?.release() }
        inputSurface = null

        cameraThread?.quitSafely()
        runCatching { cameraThread?.join(500) }
        cameraThread = null
        cameraHandler = null
        spsPps = null
    }

    private fun createEncoder(width: Int, height: Int, fps: Int, bitrate: Int): MediaCodec {
        val primary = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LATENCY, 1)
            }
        }

        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            enc.configure(primary, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            return enc
        } catch (e: Exception) {
            Log.w(TAG, "Primary H.264 config rejected (${e.message}), falling back to minimal config")
            enc.release()
        }

        val fallback = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(fallback, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
    }

    private fun selectCameraId(manager: CameraManager, front: Boolean): String? {
        val targetFacing = if (front) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val ids = manager.cameraIdList
        // Prefer a camera with autofocus when multiple cameras share the same facing.
        var fallback: String? = null
        for (id in ids) {
            val chars = manager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) != targetFacing) continue
            val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
            if (afModes.any { it != CaptureRequest.CONTROL_AF_MODE_OFF }) {
                return id
            }
            if (fallback == null) fallback = id
        }
        return fallback ?: ids.firstOrNull()
    }

    private fun selectSize(chars: CameraCharacteristics, targetW: Int, targetH: Int): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(MediaCodec::class.java)?.toList().orEmpty()
        if (sizes.isEmpty()) return Size(targetW, targetH)

        val aligned = sizes.filter { it.width % 16 == 0 && it.height % 16 == 0 }
        val pool = aligned.ifEmpty { sizes }

        return pool.minBy { s ->
            val dw = abs(s.width - targetW)
            val dh = abs(s.height - targetH)
            dw + dh
        }
    }

    private fun selectFpsRange(chars: CameraCharacteristics, targetFps: Int): Range<Int> {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.toList()
            .orEmpty()
        if (ranges.isEmpty()) return Range(targetFps, targetFps)

        // Prefer a flexible range peaking at targetFps (e.g. [15, 30]) so AE/AF work better in
        // indoor lighting while still reaching full targetFps in good light.
        ranges.filter { it.upper == targetFps && it.lower < targetFps }
            .maxByOrNull { it.lower }
            ?.let { return it }
        ranges.firstOrNull { it.lower == targetFps && it.upper == targetFps }?.let { return it }
        return ranges.minBy { abs(it.upper - targetFps) }
    }

    private fun computeRotationQuarters(chars: CameraCharacteristics): Int {
        if (rotationOverrideDegrees >= 0) {
            return ((rotationOverrideDegrees / 90) % 4 + 4) % 4
        }
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val facing = chars.get(CameraCharacteristics.LENS_FACING)
        val displayRotation = currentDisplayRotationDegrees()
        val cwDegrees = if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensorOrientation + displayRotation) % 360
        } else {
            (sensorOrientation - displayRotation + 360) % 360
        }
        return ((cwDegrees / 90) % 4 + 4) % 4
    }

    @Suppress("DEPRECATION")
    private fun currentDisplayRotationDegrees(): Int {
        val rotation = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.display?.rotation
            } else {
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm.defaultDisplay.rotation
            }
        } catch (_: Exception) {
            null
        } ?: Surface.ROTATION_0

        return when (rotation) {
            Surface.ROTATION_90  -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else                 -> 0
        }
    }

    /** Checks if Annex-B byte array already starts with an SPS NAL unit (type 7). */
    private fun containsSpsNal(data: ByteArray): Boolean {
        if (data.size < 5) return false
        val nalHeader = when {
            data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 0.toByte() && data[3] == 1.toByte() ->
                data[4].toInt() and 0x1F
            data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 1.toByte() ->
                data[3].toInt() and 0x1F
            else -> return false
        }
        return nalHeader == 7
    }
}
