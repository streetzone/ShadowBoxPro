package com.sudip.shadowboxpro

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class LocalHubServer(
    private val context: Context,
    private val port: Int = 8080,
    private val onStateChanged: (JSONObject) -> Unit,
    private val onActionEvent: (JSONObject) -> Unit,
    private val security: SecurityHelper? = null
) {
    private val prefs = context.getSharedPreferences("homedock_hub", Context.MODE_PRIVATE)
    private val dropDir = File(context.filesDir, "homedock_drop").apply { mkdirs() }
    private val audioDir = File(context.filesDir, "homedock_audio").apply { mkdirs() }
    private val executor = Executors.newCachedThreadPool()
    private val rng = SecureRandom()

    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null

    @Volatile
    var pairingPin: String = loadOrCreatePin()
        private set

    private val validTokens = mutableSetOf<String>()
    private var pinFailures = 0
    private var pinLockedUntilMs = 0L
    @Volatile private var lastReplyId: Long = 0L
    @Volatile private var lastReplyB64: String = ""
    @Volatile private var lastReplyMime: String = "audio/webm"

    fun queueStationReply(b64: String, mime: String) {
        lastReplyB64 = b64
        lastReplyMime = mime.ifBlank { "audio/webm" }
        lastReplyId = System.currentTimeMillis()
    }

    init {
        val savedTokens = prefs.getStringSet("tokens", emptySet()) ?: emptySet()
        validTokens.addAll(savedTokens)
    }

    private fun loadOrCreatePin(): String {
        val existing = prefs.getString("pin", null)
        if (!existing.isNullOrBlank() && existing.length == 6) return existing
        return regeneratePinInternal(clearTokens = false)
    }

    @Synchronized
    fun regeneratePin(): String {
        return regeneratePinInternal(clearTokens = true)
    }

    private fun regeneratePinInternal(clearTokens: Boolean): String {
        val pin = (100000 + rng.nextInt(900000)).toString()
        val editor = prefs.edit().putString("pin", pin)
        if (clearTokens) {
            validTokens.clear()
            editor.putStringSet("tokens", emptySet())
        }
        editor.apply()
        pairingPin = pin
        return pin
    }

    fun isRunning(): Boolean = running

    fun getPort(): Int = port

    fun start() {
        if (running) return
        running = true
        thread(name = "HomeDock-Server") {
            try {
                val ss = ServerSocket(port)
                ss.reuseAddress = true
                serverSocket = ss
                while (running) {
                    val client = ss.accept()
                    executor.execute { handleClient(client) }
                }
            } catch (_: Exception) {
                // Socket closed on stop()
            } finally {
                running = false
            }
        }
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }

    fun getLocalIpAddress(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "Offline"
            var fallback = "Offline"
            while (interfaces.hasMoreElements()) {
                val intf = interfaces.nextElement()
                if (!intf.isUp || intf.isLoopback) continue
                val addrs = intf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        if (intf.name.startsWith("wlan") || intf.name.startsWith("ap") || intf.name.startsWith("swlan")) {
                            return ip
                        }
                        if (fallback == "Offline") fallback = ip
                    }
                }
            }
            fallback
        } catch (_: Exception) {
            "Offline"
        }
    }

    fun getTailscaleIpAddress(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return ""
            while (interfaces.hasMoreElements()) {
                val intf = interfaces.nextElement()
                if (!intf.isUp || intf.isLoopback) continue
                val addrs = intf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        val parts = ip.split(".")
                        val second = parts.getOrNull(1)?.toIntOrNull() ?: -1
                        if (parts.firstOrNull() == "100" && second in 64..127) {
                            return ip
                        }
                    }
                }
            }
            ""
        } catch (_: Exception) { "" }
    }

    fun getBatteryInfo(): JSONObject {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else 0
        val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val tempC = Math.round(tempTenths / 10.0 * 10.0) / 10.0
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL ||
            plugged > 0
        return JSONObject().apply {
            put("level", pct)
            put("tempC", tempC)
            put("charging", charging)
            put("plugged", plugged > 0)
        }
    }

    @Synchronized
    fun getStationState(): JSONObject {
        val raw = prefs.getString("station_state", null)
        if (!raw.isNullOrBlank()) {
            return try {
                JSONObject(raw)
            } catch (_: Exception) {
                defaultState()
            }
        }
        return defaultState()
    }

    private fun defaultState(): JSONObject {
        return JSONObject().apply {
            put("theme", "cyan")
            put("fontStyle", "bold")
            put("clockFace", "ring")
            put("fxMode", "auto")
            put("is24h", false)
            put("showSeconds", true)
            put("nightMode", false)
            put("nightDim", 0)
            put("keepScreenOn", true)
            put("fullscreenClock", false)
            put("message", "")
            put("sound", "off")
            put("volume", 55)
            put("batteryWarnPct", 85)
            put("batteryWarnTemp", 40)
            put("alarms", JSONArray())
            put("timerDurationSec", 1500)
            put("timerRemainingSec", 1500)
            put("timerRunning", false)
            put("timerEndEpochMs", 0L)
            put("alarmTone", "chime")
            put("ambientTrack", "")
            put("youtubeUrl", "")
            put("nightSchedEnabled", false)
            put("nightStart", "23:00")
            put("nightEnd", "06:30")
            put("nightPreset", "p19")
            put("dayPreset", "p01")
            put("flashAlertEnabled", false)
            put("pulseAlertEnabled", true)
            put("voiceBattAlert", true)
            put("weatherEnabled", true)
            put("motionAlertEnabled", false)
            put("motionThreshold", 28)
            put("activeLens", "back")
            put("lastMotionAt", 0L)
            put("stationViewMode", "clock")
            put("bikeStyle", "ev_horizon")
            put("bikeNeedleColor", "#22D3EE")
            put("bikeSpeedLimit", 80)
            put("bikeRedlineGlow", true)
            put("bikeContrast", false)
            put("bikeDest", "")
            put("nightVision", false)
            put("pttBoost", true)
            put("sirenActive", false)
            put("lastNotification", "")
            put("updatedAt", System.currentTimeMillis())
        }
    }

    @Synchronized
    fun saveStationState(state: JSONObject) {
        state.put("updatedAt", System.currentTimeMillis())
        prefs.edit().putString("station_state", state.toString()).apply()
    }

    @Synchronized
    fun applyCommand(cmd: JSONObject): JSONObject {
        val state = getStationState()
        val copyKeys = listOf(
            "theme", "fontStyle", "clockFace", "fxMode", "is24h", "showSeconds", "nightMode", "nightDim",
            "keepScreenOn", "fullscreenClock", "message", "sound", "volume",
            "batteryWarnPct", "batteryWarnTemp", "alarmTone", "ambientTrack", "youtubeUrl", "nightSchedEnabled", "nightStart", "nightEnd", "nightPreset", "dayPreset", "flashAlertEnabled", "pulseAlertEnabled", "voiceBattAlert", "weatherEnabled", "motionAlertEnabled", "motionThreshold", "activeLens", "lastMotionAt", "stationViewMode", "bikeStyle", "bikeNeedleColor", "bikeSpeedLimit", "bikeRedlineGlow", "bikeContrast", "bikeDest", "nightVision", "pttBoost", "sirenActive", "lastNotification", "timerDurationSec",
            "timerRemainingSec", "timerRunning", "timerEndEpochMs"
        )
        for (k in copyKeys) {
            if (cmd.has(k)) {
                state.put(k, cmd.get(k))
            }
        }

        if (cmd.has("alarms")) {
            state.put("alarms", cmd.getJSONArray("alarms"))
        }

        if (cmd.has("alarmAdd")) {
            val a = cmd.getJSONObject("alarmAdd")
            val alarms = state.optJSONArray("alarms") ?: JSONArray()
            if (!a.has("id") || a.optString("id").isBlank()) {
                a.put("id", "alm_" + System.currentTimeMillis())
            }
            if (!a.has("enabled")) a.put("enabled", true)
            alarms.put(a)
            state.put("alarms", alarms)
        }

        if (cmd.has("alarmDelete")) {
            val id = cmd.optString("alarmDelete")
            val alarms = state.optJSONArray("alarms") ?: JSONArray()
            val next = JSONArray()
            for (i in 0 until alarms.length()) {
                val item = alarms.getJSONObject(i)
                if (item.optString("id") != id) next.put(item)
            }
            state.put("alarms", next)
        }

        if (cmd.has("alarmToggle")) {
            val id = cmd.optString("alarmToggle")
            val alarms = state.optJSONArray("alarms") ?: JSONArray()
            for (i in 0 until alarms.length()) {
                val item = alarms.getJSONObject(i)
                if (item.optString("id") == id) {
                    item.put("enabled", !item.optBoolean("enabled", true))
                }
            }
            state.put("alarms", alarms)
        }

        if (cmd.has("timerAction")) {
            val action = cmd.optString("timerAction")
            val now = System.currentTimeMillis()
            when (action) {
                "start" -> {
                    val rem = state.optInt("timerRemainingSec", 1500).coerceAtLeast(1)
                    state.put("timerRunning", true)
                    state.put("timerEndEpochMs", now + rem * 1000L)
                }
                "pause" -> {
                    if (state.optBoolean("timerRunning", false)) {
                        val end = state.optLong("timerEndEpochMs", now)
                        val rem = ((end - now) / 1000L).toInt().coerceAtLeast(0)
                        state.put("timerRemainingSec", rem)
                    }
                    state.put("timerRunning", false)
                    state.put("timerEndEpochMs", 0L)
                }
                "reset" -> {
                    val dur = cmd.optInt("durationSec", state.optInt("timerDurationSec", 1500)).coerceAtLeast(10)
                    state.put("timerDurationSec", dur)
                    state.put("timerRemainingSec", dur)
                    state.put("timerRunning", false)
                    state.put("timerEndEpochMs", 0L)
                }
            }
        }

        saveStationState(state)
        onStateChanged(state)

        if (cmd.has("nightVision")) {
            security?.setNightVision(cmd.optBoolean("nightVision", false))
        }
        if (cmd.has("sirenActive")) {
            if (cmd.optBoolean("sirenActive", false)) security?.startSiren() else security?.stopSiren()
        }
        if (cmd.optBoolean("ping", false) || cmd.optBoolean("dismissAlarm", false)) {
            onActionEvent(cmd)
        }
        return state
    }

    fun listFilesJson(): JSONArray {
        val arr = JSONArray()
        val files = dropDir.listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
        for (f in files) {
            if (f.isFile) {
                arr.put(JSONObject().apply {
                    put("name", f.name)
                    put("size", f.length())
                    put("modified", f.lastModified())
                })
            }
        }
        return arr
    }

    fun deleteDropFile(name: String): Boolean {
        val safe = sanitizeName(name)
        val f = File(dropDir, safe)
        return f.exists() && f.isFile && f.delete()
    }

    fun getDropFile(name: String): File? {
        val safe = sanitizeName(name)
        val f = File(dropDir, safe)
        return if (f.exists() && f.isFile) f else null
    }

    fun saveDropFile(name: String, bytes: ByteArray): File {
        val safe = sanitizeName(name)
        val f = File(dropDir, safe)
        FileOutputStream(f).use { it.write(bytes) }
        return f
    }

    fun listAudioJson(): JSONArray {
        val arr = JSONArray()
        val files = audioDir.listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()
        for (f in files) {
            if (f.isFile) {
                arr.put(JSONObject().apply {
                    put("name", f.name)
                    put("size", f.length())
                    put("modified", f.lastModified())
                })
            }
        }
        return arr
    }

    fun getAudioFile(name: String): File? {
        val safe = sanitizeName(name)
        val f = File(audioDir, safe)
        return if (f.exists() && f.isFile) f else null
    }

    fun saveAudioFile(name: String, bytes: ByteArray): File {
        val safe = sanitizeName(name)
        val f = File(audioDir, safe)
        FileOutputStream(f).use { it.write(bytes) }
        return f
    }

    fun deleteAudioFile(name: String): Boolean {
        val safe = sanitizeName(name)
        val f = File(audioDir, safe)
        return f.exists() && f.isFile && f.delete()
    }

    private fun sanitizeName(name: String): String {
        val base = File(name).name.replace(Regex("[^a-zA-Z0-9._\\- ]"), "_").trim()
        return if (base.isBlank()) "file_${System.currentTimeMillis()}" else base
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 15000
                val input = BufferedInputStream(s.getInputStream())
                val output = s.getOutputStream()

                val headerBytes = ByteArrayOutputStream()
                var prev = -1
                var match = 0
                while (true) {
                    val b = input.read()
                    if (b == -1) return
                    headerBytes.write(b)
                    if (headerBytes.size() > 32768) return
                    if ((match == 0 && b == '\r'.code) ||
                        (match == 1 && b == '\n'.code) ||
                        (match == 2 && b == '\r'.code) ||
                        (match == 3 && b == '\n'.code)
                    ) {
                        match++
                        if (match == 4) break
                    } else {
                        match = if (b == '\r'.code) 1 else 0
                    }
                    prev = b
                }

                val headerText = headerBytes.toString("UTF-8")
                val lines = headerText.split("\r\n")
                if (lines.isEmpty()) return

                val requestParts = lines[0].split(" ")
                if (requestParts.size < 2) return
                val method = requestParts[0].uppercase()
                val rawTarget = requestParts[1]

                val qIdx = rawTarget.indexOf('?')
                val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
                val queryStr = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""
                val query = parseQuery(queryStr)

                val headers = mutableMapOf<String, String>()
                for (i in 1 until lines.size) {
                    val line = lines[i]
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                    }
                }

                if (method == "OPTIONS") {
                    sendResponse(output, 204, "No Content", "text/plain", ByteArray(0))
                    return
                }

                val contentLength = headers["content-length"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                val maxBody = 35 * 1024 * 1024 // 35 MB cap
                if (contentLength > maxBody) {
                    sendJson(output, 413, JSONObject().put("ok", false).put("error", "File too large (max 35MB)"))
                    return
                }

                val body = if (contentLength > 0) {
                    val buf = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(buf, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    if (read < contentLength) buf.copyOf(read) else buf
                } else {
                    ByteArray(0)
                }

                val token = headers["x-homedock-token"] ?: query["token"] ?: ""

                when {
                    method == "GET" && path == "/" -> {
                        sendResponse(output, 200, "OK", "text/html; charset=utf-8", buildWebDropPage().toByteArray(Charsets.UTF_8))
                    }
                    method == "GET" && path == "/api/ping" -> {
                        sendJson(output, 200, JSONObject().apply {
                            put("ok", true)
                            put("name", "HomeDock")
                            put("mode", "station")
                            put("ip", getLocalIpAddress())
            put("tailscaleIp", getTailscaleIpAddress())
                            put("port", port)
                        })
                    }
                    method == "POST" && path == "/api/pair" -> {
                        val json = safeJson(body)
                        val pin = json.optString("pin", "").trim()
                        val result = checkPin(pin)
                        if (result == 429) {
                            sendJson(output, 429, JSONObject().put("ok", false).put("error", "Too many wrong PINs. Wait 60 seconds."))
                        } else if (result == 200) {
                            val newToken = UUID.randomUUID().toString()
                            synchronized(this) {
                                validTokens.add(newToken)
                                prefs.edit().putStringSet("tokens", validTokens.toSet()).apply()
                            }
                            sendJson(output, 200, buildStatusPayload().apply {
                                put("ok", true)
                                put("token", newToken)
                            })
                        } else {
                            sendJson(output, 403, JSONObject().put("ok", false).put("error", "Invalid 6-digit PIN"))
                        }
                    }
                    path.startsWith("/api/") -> {
                        if (!isAuthorized(token)) {
                            sendJson(output, 401, JSONObject().put("ok", false).put("error", "Pairing required"))
                            return
                        }
                        when {
                            method == "GET" && path == "/api/status" -> {
                                sendJson(output, 200, buildStatusPayload())
                            }
                            method == "POST" && path == "/api/command" -> {
                                val cmd = safeJson(body)
                                applyCommand(cmd)
                                sendJson(output, 200, buildStatusPayload())
                            }
                            method == "GET" && path == "/api/files" -> {
                                sendJson(output, 200, JSONObject().put("ok", true).put("files", listFilesJson()))
                            }
                            method == "POST" && path == "/api/upload" -> {
                                val ctype = headers["content-type"] ?: ""
                                val savedFile = if (ctype.contains("application/json")) {
                                    val json = safeJson(body)
                                    val fname = json.optString("name", "upload_${System.currentTimeMillis()}")
                                    val b64 = json.optString("data", "")
                                    val cleanB64 = if (b64.contains(",")) b64.substringAfter(",") else b64
                                    saveDropFile(fname, Base64.decode(cleanB64, Base64.DEFAULT))
                                } else {
                                    val fname = query["name"] ?: "upload_${System.currentTimeMillis()}"
                                    saveDropFile(fname, body)
                                }
                                onActionEvent(JSONObject().put("fileReceived", savedFile.name))
                                sendJson(output, 200, JSONObject().apply {
                                    put("ok", true)
                                    put("name", savedFile.name)
                                    put("size", savedFile.length())
                                    put("files", listFilesJson())
                                })
                            }
                            method == "GET" && path == "/api/download" -> {
                                val name = query["name"] ?: ""
                                val file = getDropFile(name)
                                if (file == null) {
                                    sendJson(output, 404, JSONObject().put("ok", false).put("error", "File not found"))
                                } else {
                                    val bytes = FileInputStream(file).use { it.readBytes() }
                                    val encodedName = URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")
                                    sendResponse(
                                        output, 200, "OK", guessMime(file.name), bytes,
                                        mapOf("Content-Disposition" to "attachment; filename=\"${file.name}\"; filename*=UTF-8''$encodedName")
                                    )
                                }
                            }
                            method == "GET" && path == "/api/audio" -> {
                                sendJson(output, 200, JSONObject().put("ok", true).put("audio", listAudioJson()))
                            }
                            method == "POST" && path == "/api/audio/upload" -> {
                                val ctype = headers["content-type"] ?: ""
                                val savedFile = if (ctype.contains("application/json")) {
                                    val json = safeJson(body)
                                    val fname = json.optString("name", "track_${System.currentTimeMillis()}.mp3")
                                    val b64 = json.optString("data", "")
                                    val cleanB64 = if (b64.contains(",")) b64.substringAfter(",") else b64
                                    saveAudioFile(fname, Base64.decode(cleanB64, Base64.DEFAULT))
                                } else {
                                    val fname = query["name"] ?: "track_${System.currentTimeMillis()}.mp3"
                                    saveAudioFile(fname, body)
                                }
                                onActionEvent(JSONObject().put("audioReceived", savedFile.name))
                                sendJson(output, 200, JSONObject().put("ok", true).put("name", savedFile.name).put("audio", listAudioJson()))
                            }
                            method == "GET" && path == "/api/audio/play" -> {
                                val name = query["name"] ?: ""
                                val file = getAudioFile(name)
                                if (file == null) sendJson(output, 404, JSONObject().put("ok", false).put("error", "Audio not found"))
                                else {
                                    val bytes = FileInputStream(file).use { it.readBytes() }
                                    sendResponse(output, 200, "OK", guessMime(file.name), bytes)
                                }
                            }
                            method == "DELETE" && path == "/api/audio" -> {
                                val name = query["name"] ?: ""
                                val ok = deleteAudioFile(name)
                                sendJson(output, if (ok) 200 else 404, JSONObject().put("ok", ok).put("audio", listAudioJson()))
                            }
                            method == "GET" && path == "/api/cam/stream" -> {
                                val lens = query["lens"] ?: getStationState().optString("activeLens", "back")
                                val sec = security
                                if (sec == null || !sec.hasCameraPermission()) {
                                    sendJson(output, 403, JSONObject().put("ok", false).put("error", "Camera permission missing"))
                                } else if (!sec.ensureStreamStarted(lens)) {
                                    sendJson(output, 500, JSONObject().put("ok", false).put("error", sec.lastError.ifBlank { "Could not start live stream" }))
                                } else {
                                    val boundary = "homedockframe"
                                    val hdr = "HTTP/1.1 200 OK\r\n" +
                                        "Content-Type: multipart/x-mixed-replace; boundary=$boundary\r\n" +
                                        "Access-Control-Allow-Origin: *\r\n" +
                                        "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                                        "Connection: close\r\n\r\n"
                                    output.write(hdr.toByteArray(Charsets.UTF_8))
                                    output.flush()
                                    var lastSeq = -1L
                                    var errCount = 0
                                    while (running && sec.streaming && errCount < 3) {
                                        val seq = sec.latestFrameSeq
                                        val frame = sec.latestFrame
                                        if (frame != null && seq != lastSeq) {
                                            lastSeq = seq
                                            try {
                                                val part = "--$boundary\r\nContent-Type: image/jpeg\r\nContent-Length: ${frame.size}\r\nX-Motion: ${sec.latestMotionScore}\r\n\r\n"
                                                output.write(part.toByteArray(Charsets.UTF_8))
                                                output.write(frame)
                                                output.write("\r\n".toByteArray(Charsets.UTF_8))
                                                output.flush()
                                                errCount = 0
                                            } catch (_: Exception) {
                                                errCount = 99
                                            }
                                        } else {
                                            try { Thread.sleep(65) } catch (_: Exception) { errCount++ }
                                        }
                                    }
                                }
                            }
                            method == "POST" && path == "/api/cam/stop" -> {
                                security?.stopStream()
                                sendJson(output, 200, JSONObject().put("ok", true))
                            }
                            method == "GET" && path == "/api/intercom/reply" -> {
                                val since = query["since"]?.toLongOrNull() ?: 0L
                                if (lastReplyId > since && lastReplyB64.isNotBlank()) {
                                    sendJson(output, 200, JSONObject().put("ok", true).put("hasReply", true).put("id", lastReplyId).put("data", lastReplyB64).put("mime", lastReplyMime))
                                } else {
                                    sendJson(output, 200, JSONObject().put("ok", true).put("hasReply", false).put("id", lastReplyId))
                                }
                            }
                                                        method == "GET" && path == "/api/cam/snapshot" -> {
                                val lens = query["lens"] ?: getStationState().optString("activeLens", "back")
                                val sec = security
                                if (sec == null || !sec.hasCameraPermission()) {
                                    sendJson(output, 403, JSONObject().put("ok", false).put("error", "Camera permission not granted on Station"))
                                } else {
                                    val (jpeg, motion) = sec.captureSnapshot(lens)
                                    if (jpeg == null) {
                                        sendJson(output, 500, JSONObject().put("ok", false).put("error", "Camera capture failed"))
                                    } else {
                                        val st = getStationState()
                                        if (st.optBoolean("motionAlertEnabled", false) && motion >= st.optInt("motionThreshold", 28)) {
                                            st.put("lastMotionAt", System.currentTimeMillis())
                                            saveStationState(st)
                                            onActionEvent(JSONObject().put("motionAlert", motion))
                                        }
                                        sendResponse(
                                            output, 200, "OK", "image/jpeg", jpeg,
                                            mapOf("X-HomeDock-Motion" to motion.toString(), "X-HomeDock-Lens" to lens)
                                        )
                                    }
                                }
                            }
                            method == "GET" && path == "/api/mic/clip" -> {
                                val sec = security
                                val dur = query["sec"]?.toIntOrNull()?.coerceIn(1, 8) ?: 3
                                if (sec == null || !sec.hasAudioPermission()) {
                                    sendJson(output, 403, JSONObject().put("ok", false).put("error", "Mic permission not granted on Station"))
                                } else {
                                    val wav = sec.recordAudioClipWav(dur)
                                    if (wav == null) sendJson(output, 500, JSONObject().put("ok", false).put("error", "Audio capture failed"))
                                    else sendResponse(output, 200, "OK", "audio/wav", wav)
                                }
                            }
                            method == "POST" && path == "/api/intercom" -> {
                                val json = safeJson(body)
                                val b64 = json.optString("data", "")
                                val mime = json.optString("mime", "audio/webm")
                                if (b64.isNotBlank()) {
                                    val boost = getStationState().optBoolean("pttBoost", true)
                                    val played = security?.playBase64Audio(b64, mime, boost) ?: false
                                    onActionEvent(JSONObject().put("intercomAudio", b64).put("intercomMime", mime).put("playedNative", played))
                                    sendJson(output, 200, JSONObject().put("ok", true).put("playedNative", played))
                                } else {
                                    sendJson(output, 400, JSONObject().put("ok", false).put("error", "Empty audio"))
                                }
                            }
                            method == "GET" && path == "/api/cam/error" -> {
                                sendJson(output, 200, JSONObject().put("ok", true).put("error", security?.lastError ?: ""))
                            }
                            method == "GET" && path == "/api/motion/history" -> {
                                sendJson(output, 200, JSONObject().put("ok", true).put("items", security?.listMotionHistoryJson() ?: JSONArray()))
                            }
                            method == "GET" && path == "/api/motion/image" -> {
                                val name = query["name"] ?: ""
                                val file = security?.getMotionSnapshotFile(name)
                                if (file == null) sendJson(output, 404, JSONObject().put("ok", false).put("error", "Not found"))
                                else sendResponse(output, 200, "OK", "image/jpeg", FileInputStream(file).use { it.readBytes() })
                            }
                            method == "POST" && path == "/api/nightvision" -> {
                                val json = safeJson(body)
                                val on = json.optBoolean("on", false)
                                val ok = security?.setNightVision(on) ?: false
                                val st = getStationState().apply { put("nightVision", on) }
                                saveStationState(st)
                                sendJson(output, 200, JSONObject().put("ok", ok).put("on", on))
                            }
                            method == "POST" && path == "/api/siren" -> {
                                val json = safeJson(body)
                                val on = json.optBoolean("on", false)
                                if (on) security?.startSiren() else security?.stopSiren()
                                val st = getStationState().apply { put("sirenActive", on) }
                                saveStationState(st)
                                onStateChanged(st)
                                sendJson(output, 200, JSONObject().put("ok", true).put("on", on))
                            }
                            method == "POST" && path == "/api/notify" -> {
                                val json = safeJson(body)
                                val nObj = JSONObject().apply {
                                    put("app", json.optString("app", "Phone"))
                                    put("title", json.optString("title", "Notification"))
                                    put("body", json.optString("body", ""))
                                    put("ts", System.currentTimeMillis())
                                }
                                val st = getStationState().apply { put("lastNotification", nObj.toString()) }
                                saveStationState(st)
                                onStateChanged(st)
                                onActionEvent(JSONObject().put("notification", nObj))
                                sendJson(output, 200, JSONObject().put("ok", true))
                            }
                            method == "POST" && path == "/api/flash" -> {
                                val json = safeJson(body)
                                val on = json.optBoolean("on", false)
                                val ok = security?.setTorch(on) ?: false
                                sendJson(output, 200, JSONObject().put("ok", ok).put("on", on))
                            }
                                                        method == "DELETE" && path == "/api/files" -> {
                                val name = query["name"] ?: ""
                                val ok = deleteDropFile(name)
                                sendJson(output, if (ok) 200 else 404, JSONObject().apply {
                                    put("ok", ok)
                                    put("files", listFilesJson())
                                })
                            }
                            else -> sendJson(output, 404, JSONObject().put("ok", false).put("error", "Unknown endpoint"))
                        }
                    }
                    else -> sendJson(output, 404, JSONObject().put("ok", false).put("error", "Not found"))
                }
            } catch (_: Exception) {
            }
        }
    }

    @Synchronized
    private fun checkPin(pin: String): Int {
        val now = System.currentTimeMillis()
        if (now < pinLockedUntilMs) return 429
        if (pin == pairingPin) {
            pinFailures = 0
            return 200
        }
        pinFailures++
        if (pinFailures >= 5) {
            pinFailures = 0
            pinLockedUntilMs = now + 60_000L
        }
        return 403
    }

    @Synchronized
    private fun isAuthorized(token: String): Boolean {
        return token.isNotBlank() && validTokens.contains(token)
    }

    private fun buildStatusPayload(): JSONObject {
        val state = getStationState()
        return JSONObject().apply {
            put("ok", true)
            put("name", "HomeDock")
            put("ip", getLocalIpAddress())
            put("port", port)
            put("battery", getBatteryInfo())
            put("state", state)
            put("files", listFilesJson())
            put("lastCamError", security?.lastError ?: "")
            put("motionHistory", security?.listMotionHistoryJson() ?: JSONArray())
            put("serverTimeMs", System.currentTimeMillis())
        }
    }

    private fun safeJson(bytes: ByteArray): JSONObject {
        return try {
            val s = bytes.toString(Charsets.UTF_8)
            if (s.isBlank()) JSONObject() else JSONObject(s)
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun parseQuery(qs: String): Map<String, String> {
        if (qs.isBlank()) return emptyMap()
        val map = mutableMapOf<String, String>()
        for (pair in qs.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun guessMime(name: String): String {
        val lower = name.lowercase()
        return when {
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".pdf") -> "application/pdf"
            lower.endsWith(".txt") -> "text/plain; charset=utf-8"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".zip") -> "application/zip"
            lower.endsWith(".mp3") -> "audio/mpeg"
            lower.endsWith(".m4a") -> "audio/mp4"
            lower.endsWith(".wav") -> "audio/wav"
            lower.endsWith(".ogg") -> "audio/ogg"
            lower.endsWith(".mp4") -> "video/mp4"
            else -> "application/octet-stream"
        }
    }

    private fun sendJson(out: OutputStream, code: Int, json: JSONObject) {
        val msg = when (code) {
            200 -> "OK"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            413 -> "Payload Too Large"
            else -> "Error"
        }
        sendResponse(out, code, msg, "application/json; charset=utf-8", json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun sendResponse(
        out: OutputStream,
        code: Int,
        status: String,
        contentType: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $code $status\r\n")
        sb.append("Content-Type: $contentType\r\n")
        sb.append("Content-Length: ${body.size}\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Access-Control-Allow-Headers: Content-Type, X-HomeDock-Token\r\n")
        sb.append("Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in extraHeaders) sb.append("$k: $v\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun buildWebDropPage(): String {
        return """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>HomeDock Local File Drop</title>
<style>
  body{margin:0;background:#070B12;color:#E2E8F0;font-family:-apple-system,BlinkMacSystemFont,Segoe UI,Roboto,sans-serif;padding:24px;display:flex;justify-content:center}
  .card{max-width:460px;width:100%;background:#0F1623;border:1px solid #1E293B;border-radius:20px;padding:22px}
  h1{margin:0 0 6px;font-size:22px;color:#22D3EE}
  p{margin:0 0 18px;font-size:13px;color:#94A3B8}
  input,button{width:100%;box-sizing:border-box;padding:12px;border-radius:12px;border:1px solid #334155;background:#0B1220;color:#fff;font-size:14px;margin-bottom:10px}
  button{background:#0891B2;border:none;font-weight:600;cursor:pointer}
  button:hover{background:#06B6D4}
  .row{display:flex;justify-content:space-between;align-items:center;padding:10px;border:1px solid #1E293B;border-radius:10px;margin-top:8px;font-size:13px}
  .row a{color:#22D3EE;text-decoration:none}
  .hide{display:none}
</style>
</head>
<body>
<div class="card">
  <h1>HomeDock File Drop</h1>
  <p>Local Wi-Fi transfer — zero internet or cloud required.</p>
  <div id="pairBox">
    <input id="pin" maxlength="6" placeholder="Enter 6-digit Station PIN" />
    <button onclick="pair()">Connect to Station</button>
    <div id="err" style="color:#F43F5E;font-size:12px"></div>
  </div>
  <div id="mainBox" class="hide">
    <input id="fileInput" type="file" />
    <button onclick="upload()">Upload File to Station</button>
    <div id="msg" style="color:#10B981;font-size:12px;margin-bottom:10px"></div>
    <div id="files"></div>
  </div>
</div>
<script>
let tok = localStorage.getItem('hd_web_tok') || '';
if (tok) loadFiles();
async function pair(){
  const pin = document.getElementById('pin').value.trim();
  const r = await fetch('/api/pair',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({pin})});
  const d = await r.json();
  if(!d.ok){document.getElementById('err').textContent=d.error||'Failed';return;}
  tok = d.token; localStorage.setItem('hd_web_tok', tok); loadFiles();
}
async function loadFiles(){
  const r = await fetch('/api/files',{headers:{'X-HomeDock-Token':tok}});
  if(r.status===401){localStorage.removeItem('hd_web_tok');document.getElementById('pairBox').classList.remove('hide');document.getElementById('mainBox').classList.add('hide');return;}
  const d = await r.json();
  document.getElementById('pairBox').classList.add('hide');
  document.getElementById('mainBox').classList.remove('hide');
  document.getElementById('files').innerHTML = (d.files||[]).map(f=>'<div class="row"><span>'+f.name+'</span><a href="/api/download?name='+encodeURIComponent(f.name)+'&token='+encodeURIComponent(tok)+'">Download</a></div>').join('') || '<p>No files yet.</p>';
}
async function upload(){
  const inp = document.getElementById('fileInput');
  if(!inp.files.length) return;
  const file = inp.files[0];
  document.getElementById('msg').textContent = 'Uploading...';
  const r = await fetch('/api/upload?name='+encodeURIComponent(file.name),{method:'POST',headers:{'X-HomeDock-Token':tok},body:file});
  const d = await r.json();
  document.getElementById('msg').textContent = d.ok ? 'Uploaded: '+d.name : 'Upload failed';
  inp.value=''; loadFiles();
}
</script>
</body>
</html>
        """.trimIndent()
    }
}
