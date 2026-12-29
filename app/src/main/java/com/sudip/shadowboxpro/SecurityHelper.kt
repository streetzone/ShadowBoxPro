package com.sudip.shadowboxpro

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class SecurityHelper(private val context: Context) {

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var prevLuma: IntArray? = null
    private val captureLock = Any()

    fun hasCameraPermission(): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    fun setTorch(enabled: Boolean): Boolean {
        return try {
            val id = findCameraId("back") ?: return false
            val chars = cameraManager.getCameraCharacteristics(id)
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            if (!hasFlash) return false
            cameraManager.setTorchMode(id, enabled)
            true
        } catch (_: Exception) {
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

    @SuppressLint("MissingPermission")
    fun captureSnapshot(lens: String = "back"): Pair<ByteArray?, Int> {
        if (!hasCameraPermission()) return Pair(null, 0)
        synchronized(captureLock) {
            val camId = findCameraId(lens) ?: return Pair(null, 0)
            val ht = HandlerThread("HomeDockCam").apply { start() }
            val handler = Handler(ht.looper)
            val latch = CountDownLatch(1)
            var resultBytes: ByteArray? = null
            var camDevice: CameraDevice? = null
            var reader: ImageReader? = null

            try {
                reader = ImageReader.newInstance(640, 480, ImageFormat.JPEG, 2)
                reader.setOnImageAvailableListener({ ir ->
                    val img = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val buf = img.planes[0].buffer
                        val bytes = ByteArray(buf.remaining())
                        buf.get(bytes)
                        resultBytes = bytes
                    } finally {
                        img.close()
                        latch.countDown()
                    }
                }, handler)

                val openedLatch = CountDownLatch(1)
                cameraManager.openCamera(camId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        camDevice = camera
                        openedLatch.countDown()
                    }
                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        openedLatch.countDown()
                        latch.countDown()
                    }
                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        openedLatch.countDown()
                        latch.countDown()
                    }
                }, handler)

                openedLatch.await(4, TimeUnit.SECONDS)
                val device = camDevice ?: return Pair(null, 0)
                val surface = reader.surface

                @Suppress("DEPRECATION")
                device.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        try {
                            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                addTarget(surface)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                set(CaptureRequest.JPEG_QUALITY, 72.toByte())
                            }
                            session.capture(req.build(), null, handler)
                        } catch (_: Exception) {
                            latch.countDown()
                        }
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        latch.countDown()
                    }
                }, handler)

                latch.await(5, TimeUnit.SECONDS)
            } catch (_: Exception) {
            } finally {
                try { camDevice?.close() } catch (_: Exception) {}
                try { reader?.close() } catch (_: Exception) {}
                try { ht.quitSafely() } catch (_: Exception) {}
            }

            val bytes = resultBytes
            val score = if (bytes != null) computeMotionScore(bytes) else 0
            return Pair(bytes, score)
        }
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
            for (i in cur.indices) {
                diffSum += abs(cur[i] - prev[i])
            }
            val avg = diffSum.toDouble() / cur.size.toDouble()
            (avg * 2.5).toInt().coerceIn(0, 100)
        } catch (_: Exception) {
            0
        }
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
        val totalDataLen = pcm.size + 36
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(totalDataLen)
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
