package com.sudip.shadowboxpro

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.Image
import android.media.ImageReader
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.RingtoneManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.Size
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs

class SecurityHelper(private val context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val motionDir = File(context.filesDir, "homedock_motion").apply { mkdirs() }
    private var prevLuma: IntArray? = null
    private val streamLock = Any()

    // Persistent live stream state (YUV_420_888 -> JPEG for universal Android compatibility)
    private var streamDevice: CameraDevice? = null
    private var streamSession: CameraCaptureSession? = null
    private var streamReader: ImageReader? = null
    private var streamThread: HandlerThread? = null
    private var streamLens: String = "back"
    private var streamFormat: Int = ImageFormat.YUV_420_888
    private var nightVisionEnabled: Boolean = false
    private var torchEnabled: Boolean = false
    private var lastMotionSavedMs: Long = 0L

    @Volatile var streaming: Boolean = false
        private set
    @Volatile var latestFrame: ByteArray? = null
        private set
    @Volatile var latestMotionScore: Int = 0
        private set
    @Volatile var latestFrameSeq: Long = 0L
        private set
    @Volatile var lastError: String = ""
        private set

    // Native PTT recording state
    private val pttLock = Any()
    private var pttRecorder: AudioRecord? = null
    private var pttOut: ByteArrayOutputStream? = null
    @Volatile private var pttRecording: Boolean = false
    private var pttThread: Thread? = null

    // Native audio playback / siren state
    private var activePlayer: MediaPlayer? = null
    private var sirenPlayer: MediaPlayer? = null
    @Volatile private var sirenActive: Boolean = false
    private var sirenThread: Thread? = null

    fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun hasLocationPermission(): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun setNightVision(enabled: Boolean): Boolean {
        nightVisionEnabled = enabled
        return synchronized(streamLock) {
            applyRepeatingRequestLocked()
        }
    }

    fun setTorch(enabled: Boolean): Boolean {
        torchEnabled = enabled
        return try {
            val id = findCameraId("back") ?: run {
                lastError = "Back camera not found"
                return false
            }
            val chars = cameraManager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) != true) {
                lastError = "Flash not available on this device"
                return false
            }
            synchronized(streamLock) {
                if (streaming && streamLens == "back" && streamSession != null) {
                    return applyRepeatingRequestLocked()
                }
            }
            cameraManager.setTorchMode(id, enabled)
            true
        } catch (e: Exception) {
            lastError = "Torch error: ${e.message ?: "unknown"}"
            false
        }
    }

    private fun applyRepeatingRequestLocked(): Boolean {
        val dev = streamDevice ?: return false
        val session = streamSession ?: return false
        val surf = streamReader?.surface ?: return false
        val ht = streamThread ?: return false
        val camId = findCameraId(streamLens) ?: return false
        return try {
            val chars = cameraManager.getCameraCharacteristics(camId)
            val req = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surf)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                if (nightVisionEnabled) {
                    val range = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                    if (range != null && range.upper > 0) {
                        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, range.upper)
                    }
                } else {
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 0)
                }
                if (streamLens == "back" && chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) {
                    set(
                        CaptureRequest.FLASH_MODE,
                        if (torchEnabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                    )
                }
                if (streamFormat == ImageFormat.JPEG) {
                    set(CaptureRequest.JPEG_QUALITY, 68.toByte())
                }
            }
            session.setRepeatingRequest(req.build(), null, Handler(ht.looper))
            true
        } catch (e: Exception) {
            lastError = "Capture request error: ${e.message ?: "unknown"}"
            false
        }
    }

    private fun findCameraId(lens: String): String? {
        val want = if (lens.equals("front", ignoreCase = true)) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        return try {
            for (id in cameraManager.cameraIdList) {
                val facing = cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING)
                if (facing == want) return id
            }
            cameraManager.cameraIdList.firstOrNull()
        } catch (_: Exception) {
            null
        }
    }

    private fun pickPreviewSize(camId: String, format: Int, targetW: Int = 480, targetH: Int = 360): Size {
        return try {
            val map = cameraManager.getCameraCharacteristics(camId)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(format)
            if (sizes.isNullOrEmpty()) return Size(targetW, targetH)
            sizes.filter { it.width in 240..960 && it.height in 180..720 }
                .minByOrNull { abs(it.width - targetW) + abs(it.height - targetH) }
                ?: sizes.minByOrNull { abs(it.width - targetW) + abs(it.height - targetH) }
                ?: Size(targetW, targetH)
        } catch (_: Exception) {
            Size(targetW, targetH)
        }
    }

    @SuppressLint("MissingPermission")
    fun ensureStreamStarted(lens: String = "back"): Boolean {
        if (!hasCameraPermission()) {
            lastError = "Camera permission missing on Station"
            return false
        }
        val normLens = if (lens.equals("front", ignoreCase = true)) "front" else "back"
        synchronized(streamLock) {
            if (streaming && streamLens == normLens && streamDevice != null) {
                return true
            }
            stopStreamLocked()
            lastError = ""

            val camId = findCameraId(normLens) ?: run {
                lastError = "No camera found for $normLens"
                return false
            }

            // Prefer YUV_420_888 for TEMPLATE_PREVIEW (works across almost all Android HALs)
            val map = try {
                cameraManager.getCameraCharacteristics(camId)
                    .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            } catch (_: Exception) { null }
            val hasYuv = !map?.getOutputSizes(ImageFormat.YUV_420_888).isNullOrEmpty()
            streamFormat = if (hasYuv) ImageFormat.YUV_420_888 else ImageFormat.JPEG
            val chosen = pickPreviewSize(camId, streamFormat, 480, 360)

            val ht = HandlerThread("HomeDockStream").apply { start() }
            val handler = Handler(ht.looper)
            streamThread = ht
            streamLens = normLens

            val reader = ImageReader.newInstance(chosen.width, chosen.height, streamFormat, 2)
            var frameCounter = 0
            reader.setOnImageAvailableListener({ ir ->
                val img = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val jpeg = if (streamFormat == ImageFormat.JPEG) {
                        val buf = img.planes[0].buffer
                        ByteArray(buf.remaining()).also { buf.get(it) }
                    } else {
                        yuv420ToJpeg(img, if (nightVisionEnabled) 76 else 62)
                    }
                    if (jpeg != null && jpeg.isNotEmpty()) {
                        latestFrame = jpeg
                        latestFrameSeq++
                        frameCounter++
                        if (frameCounter % 6 == 0) {
                            val score = computeMotionScore(jpeg)
                            latestMotionScore = score
                            if (score >= 30) {
                                maybeSaveMotionSnapshot(jpeg)
                            }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    img.close()
                }
            }, handler)
            streamReader = reader

            val openedLatch = CountDownLatch(1)
            var openedDev: CameraDevice? = null
            try {
                cameraManager.openCamera(camId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        openedDev = camera
                        streamDevice = camera
                        openedLatch.countDown()
                    }
                    override fun onDisconnected(camera: CameraDevice) {
                        lastError = "Camera disconnected"
                        camera.close()
                        openedLatch.countDown()
                        streaming = false
                    }
                    override fun onError(camera: CameraDevice, error: Int) {
                        lastError = "Camera error code $error"
                        camera.close()
                        openedLatch.countDown()
                        streaming = false
                    }
                }, handler)
                openedLatch.await(4, TimeUnit.SECONDS)
                val device = openedDev ?: run {
                    if (lastError.isBlank()) lastError = "Camera open timeout (busy?)"
                    stopStreamLocked()
                    return false
                }

                val surface = reader.surface
                val cfgLatch = CountDownLatch(1)
                @Suppress("DEPRECATION")
                device.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        streamSession = session
                        if (applyRepeatingRequestLocked()) {
                            streaming = true
                        } else {
                            streaming = false
                        }
                        cfgLatch.countDown()
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        lastError = "Camera session configure failed (${chosen.width}x${chosen.height})"
                        streaming = false
                        cfgLatch.countDown()
                    }
                }, handler)
                cfgLatch.await(4, TimeUnit.SECONDS)
            } catch (e: Exception) {
                lastError = "Camera exception: ${e.message ?: "unknown"}"
                stopStreamLocked()
                return false
            }
            return streaming
        }
    }

    private fun yuv420ToJpeg(image: Image, quality: Int): ByteArray? {
        return try {
            val width = image.width
            val height = image.height
            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]

            val yBuffer = yPlane.buffer
            val uBuffer = uPlane.buffer
            val vBuffer = vPlane.buffer

            val nv21 = ByteArray(width * height + (width * height) / 2)
            var pos = 0

            val yRowStride = yPlane.rowStride
            val yPixelStride = yPlane.pixelStride
            if (yPixelStride == 1 && yRowStride == width) {
                yBuffer.get(nv21, 0, width * height)
                pos = width * height
            } else {
                val rowData = ByteArray(yRowStride)
                for (row in 0 until height) {
                    val rem = yBuffer.remaining()
                    val len = minOf(yRowStride, rem)
                    yBuffer.position(row * yRowStride)
                    yBuffer.get(rowData, 0, len)
                    for (col in 0 until width) {
                        nv21[pos++] = rowData[col * yPixelStride]
                    }
                }
            }

            val chromaHeight = height / 2
            val chromaWidth = width / 2
            val vRowStride = vPlane.rowStride
            val vPixelStride = vPlane.pixelStride
            val uRowStride = uPlane.rowStride
            val uPixelStride = uPlane.pixelStride

            for (row in 0 until chromaHeight) {
                for (col in 0 until chromaWidth) {
                    val vIndex = row * vRowStride + col * vPixelStride
                    val uIndex = row * uRowStride + col * uPixelStride
                    if (vIndex < vBuffer.limit() && uIndex < uBuffer.limit()) {
                        nv21[pos++] = vBuffer.get(vIndex)
                        nv21[pos++] = uBuffer.get(uIndex)
                    }
                }
            }

            val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
            val out = ByteArrayOutputStream()
            yuv.compressToJpeg(Rect(0, 0, width, height), quality, out)
            out.toByteArray()
        } catch (_: Exception) {
            null
        }
    }

    private fun maybeSaveMotionSnapshot(jpeg: ByteArray) {
        val now = System.currentTimeMillis()
        if (now - lastMotionSavedMs < 8000L) return
        lastMotionSavedMs = now
        try {
            val f = File(motionDir, "motion_$now.jpg")
            FileOutputStream(f).use { it.write(jpeg) }
            val files = motionDir.listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
            if (files.size > 5) {
                files.drop(5).forEach { try { it.delete() } catch (_: Exception) {} }
            }
        } catch (_: Exception) {}
    }

    fun listMotionHistoryJson(): JSONArray {
        val arr = JSONArray()
        val files = motionDir.listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
        for (f in files.take(5)) {
            if (f.isFile) {
                arr.put(JSONObject().apply {
                    put("name", f.name)
                    put("ts", f.lastModified())
                    put("size", f.length())
                })
            }
        }
        return arr
    }

    fun getMotionSnapshotFile(name: String): File? {
        val safe = File(name).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val f = File(motionDir, safe)
        return if (f.exists() && f.isFile) f else null
    }

    fun stopStream() {
        synchronized(streamLock) { stopStreamLocked() }
    }

    private fun stopStreamLocked() {
        streaming = false
        try { streamSession?.close() } catch (_: Exception) {}
        try { streamDevice?.close() } catch (_: Exception) {}
        try { streamReader?.close() } catch (_: Exception) {}
        try { streamThread?.quitSafely() } catch (_: Exception) {}
        streamSession = null
        streamDevice = null
        streamReader = null
        streamThread = null
    }

    fun captureSnapshot(lens: String = "back"): Pair<ByteArray?, Int> {
        if (!hasCameraPermission()) {
            lastError = "Camera permission missing on Station"
            return Pair(null, 0)
        }
        val normLens = if (lens.equals("front", ignoreCase = true)) "front" else "back"
        if (streaming && streamLens == normLens && latestFrame != null) {
            return Pair(latestFrame, latestMotionScore)
        }
        val started = ensureStreamStarted(normLens)
        if (!started) return Pair(null, 0)
        val deadline = System.currentTimeMillis() + 2800L
        while (latestFrame == null && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(60) } catch (_: Exception) {}
        }
        val f = latestFrame
        if (f == null) {
            lastError = "Camera started but no frame arrived"
            return Pair(null, 0)
        }
        val score = computeMotionScore(f)
        latestMotionScore = score
        return Pair(f, score)
    }

    private fun computeMotionScore(jpeg: ByteArray): Int {
        return try {
            val opts = BitmapFactory.Options().apply { inSampleSize = 16 }
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return 0
            val w = bmp.width
            val h = bmp.height
            val cur = IntArray(w * h)
            var idx = 0
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val c = bmp.getPixel(x, y)
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    cur[idx++] = (r * 3 + g * 6 + b) / 10
                }
            }
            bmp.recycle()
            val prev = prevLuma
            prevLuma = cur
            if (prev == null || prev.size != cur.size) return 0
            var diffSum = 0L
            for (i in cur.indices) diffSum += abs(cur[i] - prev[i])
            ((diffSum.toDouble() / cur.size.toDouble()) * 2.5).toInt().coerceIn(0, 100)
        } catch (_: Exception) {
            0
        }
    }

    // ==================== NATIVE WALKIE-TALKIE PTT (NO WebView getUserMedia NEEDED!) ====================
    @SuppressLint("MissingPermission")
    fun startPttRecording(): Boolean {
        if (!hasAudioPermission()) {
            lastError = "Mic permission missing"
            return false
        }
        synchronized(pttLock) {
            if (pttRecording) return true
            val sampleRate = 8000 // Compact crisp voice for fast Wi-Fi & Cloud MQTT delivery
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding).coerceAtLeast(2048)
            val rec = try {
                AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, channelConfig, encoding, minBuf * 2)
            } catch (e: Exception) {
                lastError = "Mic open failed: ${e.message ?: "unknown"}"
                return false
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                try { rec.release() } catch (_: Exception) {}
                lastError = "Mic failed to initialize"
                return false
            }
            val out = ByteArrayOutputStream()
            pttRecorder = rec
            pttOut = out
            pttRecording = true
            try {
                rec.startRecording()
            } catch (e: Exception) {
                pttRecording = false
                try { rec.release() } catch (_: Exception) {}
                pttRecorder = null
                lastError = "Mic start failed: ${e.message ?: "unknown"}"
                return false
            }
            pttThread = thread(name = "HomeDock-PTT") {
                val buf = ByteArray(minBuf)
                val maxBytes = sampleRate * 2 * 15 // Max 15s clip
                while (pttRecording && out.size() < maxBytes) {
                    val n = try { rec.read(buf, 0, buf.size) } catch (_: Exception) { -1 }
                    if (n > 0) {
                        synchronized(out) { out.write(buf, 0, n) }
                    } else if (n < 0) {
                        break
                    }
                }
            }
            return true
        }
    }

    fun stopPttRecordingBase64Wav(): String {
        val pcm: ByteArray
        synchronized(pttLock) {
            if (!pttRecording) return ""
            pttRecording = false
            val rec = pttRecorder
            val t = pttThread
            val out = pttOut
            pttRecorder = null
            pttThread = null
            pttOut = null
            try { t?.join(400) } catch (_: Exception) {}
            try { rec?.stop() } catch (_: Exception) {}
            try { rec?.release() } catch (_: Exception) {}
            pcm = if (out != null) synchronized(out) { out.toByteArray() } else ByteArray(0)
        }
        if (pcm.size < 800) return "" // Ignore tiny accidental taps
        val wav = wrapPcmAsWav(pcm, 8000, 1, 16)
        return Base64.encodeToString(wav, Base64.NO_WRAP)
    }

    fun playBase64Audio(b64: String, mime: String = "audio/wav", boost: Boolean = true): Boolean {
        return try {
            val clean = if (b64.contains(",")) b64.substringAfter(",") else b64
            val bytes = Base64.decode(clean, Base64.DEFAULT)
            if (bytes.isEmpty()) return false
            val ext = when {
                mime.contains("wav", true) -> ".wav"
                mime.contains("mp4", true) || mime.contains("m4a", true) -> ".m4a"
                mime.contains("ogg", true) -> ".ogg"
                mime.contains("mpeg", true) || mime.contains("mp3", true) -> ".mp3"
                else -> ".webm"
            }
            val tmp = File(context.cacheDir, "ptt_in_${System.currentTimeMillis()}$ext")
            FileOutputStream(tmp).use { it.write(bytes) }

            if (boost) {
                try {
                    val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, 0)
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = true
                } catch (_: Exception) {}
            }

            try { activePlayer?.release() } catch (_: Exception) {}
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(tmp.absolutePath)
                setVolume(1.0f, 1.0f)
                setOnCompletionListener {
                    try { it.release() } catch (_: Exception) {}
                    try { tmp.delete() } catch (_: Exception) {}
                }
                setOnErrorListener { player, _, _ ->
                    try { player.release() } catch (_: Exception) {}
                    try { tmp.delete() } catch (_: Exception) {}
                    true
                }
                prepare()
                start()
            }
            activePlayer = mp
            true
        } catch (e: Exception) {
            lastError = "Audio play error: ${e.message ?: "unknown"}"
            false
        }
    }

    fun setSpeakerVolumePct(pct: Int) {
        try {
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val target = ((pct.coerceIn(0, 100) / 100.0) * max).toInt().coerceIn(0, max)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        } catch (_: Exception) {}
    }

    fun startSiren() {
        if (sirenActive) return
        sirenActive = true
        try {
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, max, 0)
            val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(context, alarmUri)
                isLooping = true
                prepare()
                start()
            }
            sirenPlayer = mp
        } catch (_: Exception) {}
        sirenThread = thread(name = "HomeDock-SirenFlash") {
            var on = false
            while (sirenActive) {
                on = !on
                setTorch(on)
                try { Thread.sleep(260) } catch (_: Exception) {}
            }
            setTorch(false)
        }
    }

    fun stopSiren() {
        sirenActive = false
        try { sirenPlayer?.stop() } catch (_: Exception) {}
        try { sirenPlayer?.release() } catch (_: Exception) {}
        sirenPlayer = null
        setTorch(false)
    }

    @SuppressLint("MissingPermission")
    fun recordAudioClipWav(durationSec: Int = 3): ByteArray? {
        if (!hasAudioPermission()) return null
        val sec = durationSec.coerceIn(1, 8)
        val sampleRate = 16000
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding).coerceAtLeast(2048)
        val recorder = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, channelConfig, encoding, minBuf * 2)
        } catch (_: Exception) {
            return null
        }

        val pcmOut = ByteArrayOutputStream()
        return try {
            recorder.startRecording()
            val buf = ByteArray(minBuf)
            val targetBytes = sampleRate * 2 * sec
            var total = 0
            val deadline = System.currentTimeMillis() + (sec + 1) * 1000L
            while (total < targetBytes && System.currentTimeMillis() < deadline) {
                val n = recorder.read(buf, 0, buf.size)
                if (n > 0) {
                    pcmOut.write(buf, 0, n)
                    total += n
                }
            }
            recorder.stop()
            wrapPcmAsWav(pcmOut.toByteArray(), sampleRate, 1, 16)
        } catch (_: Exception) {
            null
        } finally {
            try { recorder.release() } catch (_: Exception) {}
        }
    }

    private fun wrapPcmAsWav(pcm: ByteArray, sampleRate: Int, channels: Int, bitsPerSample: Int): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(pcm.size + 36)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)
        header.putShort(1.toShort())
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort((channels * bitsPerSample / 8).toShort())
        header.putShort(bitsPerSample.toShort())
        header.put("data".toByteArray())
        header.putInt(pcm.size)
        val out = ByteArrayOutputStream(44 + pcm.size)
        out.write(header.array())
        out.write(pcm)
        return out.toByteArray()
    }
}
