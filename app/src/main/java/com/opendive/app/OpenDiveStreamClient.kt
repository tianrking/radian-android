package com.opendive.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Manages the UDP control channel (port 8556), 2s keepalive heartbeat,
 * UDP MPEG-TS video stream reception (port 8555), and hardware playback.
 */
class OpenDiveStreamClient(
    context: Context,
    private val listener: Listener
) : com.opendive.app.clip.ClipSearchController.Link {
    enum class State {
        IDLE,
        CONNECTING,
        PLAYING,
        ERROR
    }

    data class Stats(
        val state: State,
        val fps: Float,
        val bitrateKbps: Int,
        val totalPackets: Long,
        val lostPackets: Long,
        val previewDrops: Long,
        val message: String
    )

    interface Listener {
        fun onStatsUpdated(stats: Stats)
        fun onVideoSizeChanged(width: Int, height: Int)
        fun onAiDetections(result: AiFrameResult)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val wifiBinder = WifiNetworkBinder(context.applicationContext)
    private val recorder = Mp4Recorder(1280, 720)
    private val player = H264HardwarePlayer(1280, 720, onKeyframeNeeded = ::requestIdrThrottled) { w, h ->
        recorder.updateVideoSize(w, h)
        mainHandler.post { listener.onVideoSizeChanged(w, h) }
    }

    private val running = AtomicBoolean(false)
    private val pendingAiOverlay = AtomicReference<AiFrameResult?>(null)
    private val showLatestAiOverlay = Runnable {
        val result = pendingAiOverlay.getAndSet(null)
        if (result != null && running.get()) listener.onAiDetections(result)
    }
    private var ctrlSocket: DatagramSocket? = null
    private var videoSocket: DatagramSocket? = null
    private var aiSocket: DatagramSocket? = null
    private var rxThread: Thread? = null
    private var hbThread: Thread? = null
    private var aiThread: Thread? = null
    private var stopThread: Thread? = null

    private var boardIp: String = "192.168.88.1"
    /** 8556 unless the address was entered as "ip:port" (a camera started on another port). */
    @Volatile
    private var ctrlPort = CameraEndpoint.DEFAULT_CONTROL_PORT
    private val videoPort = 8555
    private val aiPort = 8557

    private val rxBytes = AtomicLong(0)
    private val lastIdrReqMs = AtomicLong(0)
    private var lastAiLogMs = 0L
    @Volatile
    private var recStartMs = 0L
    private val recordedHighlights = CopyOnWriteArrayList<AiHighlight>()

    @Volatile
    private var currentState = State.IDLE
    @Volatile
    private var statusMessage = "Stopped"
    @Volatile
    private var capabilities: DeviceCapabilities? = null

    private val demuxer = TsDemuxer(
        onAccessUnit = { data, len, isKey, ptsUs ->
            player.feedAccessUnit(data, len, isKey, ptsUs)
            recorder.feedAccessUnit(data, len, isKey, ptsUs)
        },
        onPacketLoss = {
            player.notifyPacketLoss()
            recorder.notifyPacketLoss()
            requestIdrThrottled()
        }
    )

    fun isRecording(): Boolean = recorder.isRecording()

    fun startRecording(outputFile: File) {
        if (!running.get()) return
        recStartMs = System.currentTimeMillis()
        recordedHighlights.clear()
        if (supports("highlights")) sendCommandAsync(boardIp, "HIGHLIGHT_CLEAR")
        recorder.start(outputFile)
        requestIdr()
    }

    fun stopRecording(): File? {
        val file = recorder.stop()
        if (file != null && file.exists()) {
            val sidecar = File(file.parentFile, "${file.name}.highlights.json")
            val snapshot = ArrayList(recordedHighlights)
            if (snapshot.isNotEmpty()) {
                writeHighlightsSidecar(sidecar, snapshot)
            } else if (supports("highlights")) {
                // Fallback: query board-recorded HIGHLIGHTS and save sidecar
                val ip = boardIp
                val startT = recStartMs
                sendCommandAsync(ip, "HIGHLIGHTS") { reply ->
                    if (reply != null && reply.startsWith("{")) {
                        try {
                            val obj = JSONObject(reply)
                            val arr = obj.optJSONArray("items")
                            if (arr != null && arr.length() > 0) {
                                val list = ArrayList<AiHighlight>()
                                var firstTs = -1L
                                for (i in 0 until arr.length()) {
                                    val it = arr.getJSONObject(i)
                                    val ts = it.optLong("ts", 0L)
                                    if (firstTs < 0L) firstTs = ts
                                    val relSec = ((ts - firstTs) / 1000L).toInt().coerceAtLeast(0)
                                    list.add(
                                        AiHighlight(
                                            timestampSec = relSec,
                                            label = it.optString("label", "target"),
                                            confidence = it.optDouble("score", 0.5).toFloat()
                                        )
                                    )
                                }
                                writeHighlightsSidecar(sidecar, list)
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
        return file
    }

    private fun writeHighlightsSidecar(sidecar: File, list: List<AiHighlight>) {
        try {
            val arr = JSONArray()
            for (h in list) {
                val o = JSONObject()
                o.put("ts", h.timestampSec)
                o.put("label", h.label)
                o.put("score", h.confidence.toDouble())
                arr.put(o)
            }
            sidecar.writeText(arr.toString())
        } catch (_: Exception) {
        }
    }

    fun setSurface(surface: Surface?) {
        player.setSurface(surface)
    }

    fun isRunning(): Boolean = running.get()

    fun start(targetIp: String) {
        val endpoint = CameraEndpoint.parse(targetIp.trim().ifEmpty { "192.168.88.1" })
        if (endpoint == null) {
            currentState = State.ERROR
            statusMessage = "Invalid camera address"
            emitStats(0f, 0)
            return
        }
        if (running.getAndSet(true)) return
        capabilities = null
        boardIp = endpoint.host
        ctrlPort = endpoint.controlPort
        currentState = State.CONNECTING
        statusMessage = "Connecting to $boardIp…"
        demuxer.reset()
        player.reset()
        rxBytes.set(0)
        emitStats(0f, 0)

        val videoReady = CountDownLatch(1)
        val pendingStop = stopThread
        rxThread = Thread({ runVideoReceiver(videoReady) }, "LicheeVideoRx").apply { start() }
        hbThread = Thread({
            try {
                pendingStop?.join()
                if (videoReady.await(2, TimeUnit.SECONDS) && videoSocket != null && running.get()) {
                    runControlAndHeartbeat()
                }
            } catch (_: InterruptedException) {
            }
        }, "LicheeCtrlHb").apply { start() }
        aiThread = Thread({ runAiReceiver() }, "LicheeAiRx").apply { start() }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        currentState = State.IDLE
        statusMessage = "Stopped"

        try {
            videoSocket?.close()
        } catch (_: Exception) {
        }
        try {
            ctrlSocket?.close()
        } catch (_: Exception) {
        }
        try {
            aiSocket?.close()
        } catch (_: Exception) {
        }
        videoSocket = null
        ctrlSocket = null
        aiSocket = null

        rxThread?.interrupt()
        hbThread?.interrupt()
        aiThread?.interrupt()
        try { rxThread?.join(300) } catch (_: InterruptedException) {}
        try { hbThread?.join(300) } catch (_: InterruptedException) {}
        try { aiThread?.join(300) } catch (_: InterruptedException) {}
        rxThread = null
        hbThread = null
        aiThread = null
        pendingAiOverlay.set(null)
        mainHandler.removeCallbacks(showLatestAiOverlay)

        // Wait for the old control loop before sending STOP. A subsequent START
        // waits for this request so it cannot tear down the replacement session.
        val ip = boardIp
        val port = ctrlPort
        stopThread = Thread({
            sendControlCommand(ip, "STOP", port)
        }, "LicheeStopCmd").apply { start() }
        player.reset()
        recorder.stop()
        emitStats(0f, 0)
    }

    fun requestIdr() {
        if (!running.get() || !supports("idr")) return
        val ip = boardIp
        val port = ctrlPort
        Thread({
            if (running.get()) sendControlCommand(ip, "IDR", port)
        }, "LicheeIdrCmd").start()
    }

    fun setBitrate(kbps: Int) {
        if (!running.get() || !supports("bitrate")) return
        val ip = boardIp
        val port = ctrlPort
        Thread({
            if (running.get()) sendControlCommand(ip, "BITRATE $kbps", port)
        }, "LicheeBitrateCmd").start()
    }

    fun setEdgeAi(enabled: Boolean, mode: String? = null, onAck: ((String?) -> Unit)? = null) {
        if (!supportsAi("power")) {
            onAck?.invoke(null)
            return
        }
        val cmd = when {
            !enabled -> "AI OFF"
            supportsAi("mode") && (mode == "ai" || mode == "eco") -> "MODE $mode"
            else -> "AI ON"
        }
        if (enabled && supportsAi("subscribe")) {
            sendCommandAsync(boardIp, "AI SUB $aiPort") { reply ->
                if (reply?.startsWith("OK AI SUB") == true) sendCommandAsync(boardIp, cmd, onAck)
                else onAck?.invoke(reply)
            }
        } else sendCommandAsync(boardIp, cmd, onAck)
    }

    fun setAiModel(model: String, onAck: ((String?) -> Unit)? = null) {
        if (!DeviceCapabilities.modelId.matches(model) || !supportsAi("select") ||
            capabilities?.models?.containsKey(model) == false) {
            onAck?.invoke(null)
            return
        }
        sendCommandAsync(boardIp, "AI MODEL $model", onAck)
    }

    fun setClipFilter(filter: String, onAck: ((String?) -> Unit)? = null) {
        val arg = filter.trim().ifEmpty { "all" }
        sendCommandAsync(boardIp, "CLIP FILTER $arg", onAck)
    }

    fun reloadClipPrompts(onAck: ((String?) -> Unit)? = null) {
        sendCommandAsync(boardIp, "CLIP RELOAD", onAck)
    }

    fun queryClipPrompts(onResult: ((String?) -> Unit)) {
        sendCommandAsync(boardIp, "CLIP LIST", onResult)
    }

    // ---- ClipSearchController.Link: blocking request with retries, for idempotent commands ----

    override fun isConnected(): Boolean = running.get()

    override fun request(command: String, timeoutMs: Int, attempts: Int): String? {
        if (!running.get()) return null
        var sock: DatagramSocket? = null
        try {
            val addr = InetAddress.getByName(boardIp)
            sock = wifiBinder.openCameraSocket(addr).apply { soTimeout = timeoutMs }
            // Every attempt sends the same text on the same socket, so a late answer to an
            // earlier attempt is still the right answer.
            repeat(attempts.coerceAtLeast(1)) {
                if (!running.get()) return null
                sendAndRecv(sock, addr, command)?.let { return it }
            }
        } catch (_: Exception) {
        } finally {
            try { sock?.close() } catch (_: Exception) {}
        }
        return null
    }

    internal fun queryCapabilities(onResult: (DeviceCapabilities?, Boolean) -> Unit) {
        Thread({
            val reply = request("GET_CAPS", timeoutMs = 600, attempts = 2)
            val discovered = reply?.let { DeviceCapabilities.parse(it) }
            mainHandler.post { onResult(discovered, reply == "ERR UNKNOWN") }
        }, "RadianCapabilities").start()
    }

    internal fun useCapabilities(discovered: DeviceCapabilities) {
        capabilities = discovered
    }

    internal fun queryModelCatalog(onResult: (List<CatalogModel>?) -> Unit) {
        val discovered = capabilities ?: return onResult(null)
        if (!discovered.supportsAi("catalog") || discovered.minor < 3) return onResult(null)
        Thread({
            val reply = runCatching {
                val catalog = linkedMapOf<String, CatalogModel>()
                var offset: Int? = 0
                while (offset != null) {
                    require(offset < 256 && capabilities === discovered)
                    val raw = requireNotNull(request("GET_MODELS $offset", 600, 2))
                    val (page, next) = DeviceCapabilities.catalogPage(raw, offset)
                    for (entry in page) require(catalog.put(entry.model.id, entry) == null)
                    offset = next
                }
                require(catalog.filterValues { it.installed }.mapValues { it.value.model.task } ==
                    discovered.models.mapValues { it.value.task })
                catalog.values.toList()
            }.getOrNull()
            mainHandler.post { onResult(reply) }
        }, "RadianModelCatalog").start()
    }

    private fun supports(control: String): Boolean = capabilities?.supports(control) != false
    internal fun supportsAi(control: String): Boolean = capabilities?.supportsAi(control) != false
    internal fun hasModelCatalog(): Boolean = capabilities?.let {
        it.minor >= 3 && it.supportsAi("catalog")
    } == true

    fun queryAiModels(onResult: (List<String>?, String?) -> Unit) {
        sendCommandAsync(boardIp, "AI LIST") { reply ->
            val inventory = DeviceCapabilities.legacyInventory(reply)
            onResult(inventory?.first, inventory?.second)
        }
    }

    fun setAiThreshold(conf: Float, nms: Float = 0.45f, onAck: ((String?) -> Unit)? = null) {
        if (!supportsAi("threshold")) return
        val cmd = String.format(java.util.Locale.US, "AI THRESH %.2f %.2f", conf, nms)
        sendCommandAsync(boardIp, cmd, onAck)
    }

    fun setAiInterval(ms: Int, onAck: ((String?) -> Unit)? = null) {
        sendCommandAsync(boardIp, "AI INTERVAL $ms", onAck)
    }

    fun setBoardMode(mode: String, onAck: ((String?) -> Unit)? = null) {
        sendCommandAsync(boardIp, "MODE $mode", onAck)
    }

    fun getBoardConfig(onResult: (String?) -> Unit) {
        sendCommandAsync(boardIp, "GET_CONFIG", onResult)
    }

    fun sendPreset(preset: ScenePreset, onAck: ((String?) -> Unit)? = null) {
        if (!supports("scene_preset")) return
        sendCommandAsync(boardIp, "PRESET ${preset.code}", onAck)
    }

    fun sendIspPreset(preset: String, onAck: ((String?) -> Unit)? = null) {
        if (!supports("isp_preset")) return
        sendCommandAsync(boardIp, "ISP PRESET $preset", onAck)
    }

    fun sendIspParams(params: IspParams, onAck: ((String?) -> Unit)? = null) {
        if (!supports("isp")) return
        sendCommandAsync(
            boardIp,
            "ISP ${params.wbK} ${params.evX10} ${params.shutterUs} ${params.isoMax}",
            onAck
        )
    }

    fun sendEnhanceFlags(flags: EnhanceFlags, onAck: ((String?) -> Unit)? = null) {
        if (!supports("enhance")) return
        val a = if (flags.aquaColor) 1 else 0
        val d = if (flags.dehaze) 1 else 0
        val n = if (flags.dnr3d) 1 else 0
        val e = if (flags.eis) 1 else 0
        val h = if (flags.horizonLock) 1 else 0
        sendCommandAsync(boardIp, "ENHANCE $a $d $n $e $h", onAck)
    }

    fun queryDiveTelemetry(onResult: (DiveTelemetry?) -> Unit) {
        if (!supports("telemetry")) return
        sendCommandAsync(boardIp, "TELEM") { reply ->
            if (reply == null || !reply.startsWith("OK")) {
                onResult(null)
                return@sendCommandAsync
            }
            val map = HashMap<String, Float>()
            reply.removePrefix("OK").trim().split(" ").forEach { part ->
                val kv = part.split("=")
                if (kv.size == 2) {
                    kv[1].toFloatOrNull()?.let { map[kv[0]] = it }
                }
            }
            onResult(
                DiveTelemetry(
                    depthM = map["depth"] ?: 0f,
                    tempC = map["temp"] ?: 26.5f,
                    maxDepthM = map["max_depth"] ?: 0f,
                    diveSec = (map["dive_sec"] ?: 0f).toInt(),
                    vzMps = map["vz"] ?: 0f
                )
            )
        }
    }

    private fun sendCommandAsync(ip: String, cmd: String, onAck: ((String?) -> Unit)? = null) {
        val port = ctrlPort
        Thread({
            var tmpSock: DatagramSocket? = null
            var reply: String? = null
            try {
                val camera = InetAddress.getByName(ip)
                tmpSock = wifiBinder.openCameraSocket(camera).apply { soTimeout = 600 }
                reply = sendAndRecv(tmpSock, camera, cmd, port)
            } catch (_: Exception) {
            } finally {
                try { tmpSock?.close() } catch (_: Exception) {}
            }
            if (onAck != null) {
                mainHandler.post { onAck(reply) }
            }
        }, "LicheeAsyncCmd").start()
    }

    private fun requestIdrThrottled() {
        val now = System.currentTimeMillis()
        val prev = lastIdrReqMs.get()
        if (now - prev >= 600L && lastIdrReqMs.compareAndSet(prev, now)) {
            requestIdr()
        }
    }

    private fun runAiReceiver() {
        try {
            val camera = InetAddress.getByName(boardIp)
            val sock = wifiBinder.openCameraSocket(camera, aiPort).apply {
                soTimeout = 500
            }
            aiSocket = sock

            val buf = ByteArray(65536)
            val pkt = DatagramPacket(buf, buf.size)

            while (running.get()) {
                try {
                    pkt.length = buf.size
                    sock.receive(pkt)
                    if (pkt.address != camera || pkt.length <= 0) continue
                    val jsonStr = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8).trim()
                    if (!jsonStr.startsWith("{")) continue

                    val obj = JSONObject(jsonStr)
                    val model = obj.optString("model", "yolo11n")
                    val w = obj.optInt("w", 1280)
                    val h = obj.optInt("h", 720)
                    val inferMs = obj.optDouble("infer_ms", 0.0).toFloat()
                    val arr = obj.optJSONArray("dets")
                    val dets = ArrayList<AiDetection>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val d = arr.optJSONObject(i) ?: continue
                            val kpsArr = d.optJSONArray("kps")
                            val kps = if (kpsArr != null && kpsArr.length() > 0) {
                                ArrayList<AiKeypoint>(kpsArr.length()).apply {
                                    for (k in 0 until kpsArr.length()) {
                                        val kp = kpsArr.optJSONArray(k)
                                        if (kp != null && kp.length() >= 2) {
                                            add(
                                                AiKeypoint(
                                                    x = kp.optDouble(0, 0.0).toFloat(),
                                                    y = kp.optDouble(1, 0.0).toFloat(),
                                                    score = kp.optDouble(2, 1.0).toFloat()
                                                )
                                            )
                                        }
                                    }
                                }
                            } else {
                                emptyList()
                            }
                            dets.add(
                                AiDetection(
                                    cls = d.optInt("cls", 0),
                                    label = d.optString("label", "obj"),
                                    score = d.optDouble("score", 0.0).toFloat(),
                                    x1 = d.optDouble("x1", 0.0).toFloat(),
                                    y1 = d.optDouble("y1", 0.0).toFloat(),
                                    x2 = d.optDouble("x2", 0.0).toFloat(),
                                    y2 = d.optDouble("y2", 0.0).toFloat(),
                                    kps = kps,
                                    sim = d.optDouble("sim", -1.0).toFloat(),
                                    cells = AiCellMap.parse(d.optString("map", ""))
                                )
                            )
                        }
                    }

                    val segMask = parseSegMask(obj.optJSONObject("seg"))
                    val descriptor = capabilities?.models?.get(model) ?: DeviceModel.legacy(model)
                    val res = AiFrameResult(model, w, h, inferMs, dets, segMask,
                        descriptor.task, descriptor.label)
                    val now = System.currentTimeMillis()
                    if (recorder.isRecording() && dets.isNotEmpty()) {
                        val relSec = ((now - recStartMs) / 1000L).toInt().coerceAtLeast(0)
                        for (d in dets) {
                            if (d.score >= 0.45f && d.label.isNotBlank()) {
                                val recent = recordedHighlights.any {
                                    it.label == d.label && (relSec - it.timestampSec) < 6
                                }
                                if (!recent) {
                                    recordedHighlights.add(AiHighlight(relSec, d.label, d.score))
                                }
                            }
                        }
                    }
                    if (now - lastAiLogMs >= 1000L) {
                        lastAiLogMs = now
                        val segInfo = if (segMask != null) " seg=${segMask.width}x${segMask.height}" else ""
                        Log.i(TAG, "AI RX 8557: model=$model infer=${inferMs}ms dets=${dets.size}$segInfo")
                    }
                    if (pendingAiOverlay.getAndSet(res) == null) {
                        mainHandler.post(showLatestAiOverlay)
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.w(TAG, "AI receiver error: ${e.message}")
            }
        }
    }

    private fun parseSegMask(segObj: JSONObject?): AiSegMask? {
        if (segObj == null) return null
        val sw = segObj.optInt("w", 0)
        val sh = segObj.optInt("h", 0)
        val rle = segObj.optJSONArray("rle") ?: return null
        if (sw !in 1..640 || sh !in 1..480 || rle.length() < 2) return null

        val total = sw * sh
        val pixels = IntArray(total)
        var idx = 0
        val pairCount = rle.length() / 2
        for (p in 0 until pairCount) {
            val rawVal = rle.optInt(p * 2, 0)
            val cnt = rle.optInt(p * 2 + 1, 0)
            if (cnt <= 0) continue
            val remaining = total - idx
            if (remaining <= 0) break
            val fillCnt = if (cnt > remaining) remaining else cnt
            val v = if (rawVal <= 0) 0 else rawVal.coerceAtMost(255)
            if (v != 0) {
                for (k in idx until (idx + fillCnt)) {
                    pixels[k] = v
                }
            }
            idx += fillCnt
        }
        return if (idx > 0) AiSegMask(sw, sh, pixels) else null
    }

    private fun runVideoReceiver(videoReady: CountDownLatch) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        try {
            val camera = InetAddress.getByName(boardIp)
            val sock = wifiBinder.openCameraSocket(camera, videoPort).apply {
                receiveBufferSize = 512 * 1024
                soTimeout = 500
            }
            videoSocket = sock
            videoReady.countDown()

            val buf = ByteArray(2048)
            val pkt = DatagramPacket(buf, buf.size)

            while (running.get()) {
                try {
                    pkt.length = buf.size
                    sock.receive(pkt)
                    if (pkt.address != camera) continue
                    val len = pkt.length
                    if (len > 0) {
                        rxBytes.addAndGet(len.toLong())
                        demuxer.feedDatagram(buf, len)
                    }
                } catch (_: SocketTimeoutException) {
                    // Expected every 500ms if idle
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.e(TAG, "Video receiver error", e)
                currentState = State.ERROR
                statusMessage = "Receive error: ${e.message}"
                emitStats(0f, 0)
            }
        } finally {
            videoReady.countDown()
        }
    }

    private fun runControlAndHeartbeat() {
        try {
            val addr = InetAddress.getByName(boardIp)
            val csock = wifiBinder.openCameraSocket(addr).apply {
                soTimeout = 600
            }
            ctrlSocket = csock

            val reply = sendAndRecv(csock, addr, "GET_CAPS")
            val advertised = reply?.let(DeviceCapabilities::parse)
            if ((reply?.startsWith("{") == true && advertised == null) || advertised?.supportsUdpH264 == false) {
                currentState = State.ERROR
                statusMessage = if (advertised == null) "Incompatible camera protocol"
                    else "Camera does not offer H.264 UDP preview"
                emitStats(0f, 0)
                return
            }
            capabilities = advertised

            var started = false

            // Retry START up to 3 times on launch
            for (attempt in 1..3) {
                if (!running.get()) return
                if (startPreviewSession(csock, addr)) {
                    started = true
                    statusMessage = "Connected · waiting for video"
                    break
                }
                Thread.sleep(250)
            }

            if (!started && running.get()) {
                statusMessage = "Waiting for the camera to respond…"
            }

            var lastStatMs = SystemClock.elapsedRealtime()
            var lastFrames = player.decodedFrames
            var lastBytes = rxBytes.get()
            var lastPingMs = lastStatMs
            var staleTicks = 0
            var stalledDecoderTicks = 0

            while (running.get()) {
                Thread.sleep(500)
                val now = SystemClock.elapsedRealtime()

                val curBytesNow = rxBytes.get()
                if (curBytesNow == lastBytes) {
                    staleTicks++
                    if (staleTicks >= 6) {
                        // Stream stalled/disconnected: auto-reconnect in background
                        staleTicks = 0
                        currentState = State.CONNECTING
                        statusMessage = "Reconnecting to $boardIp…"
                        startPreviewSession(csock, addr)
                    }
                } else {
                    staleTicks = 0
                }

                if (now - lastPingMs >= 2000L) {
                    val pong = sendAndRecv(csock, addr, "PING $videoPort")
                    if (pong == "OK PONG 0") {
                        // Board restarted or timed out: re-send START
                        startPreviewSession(csock, addr)
                    }
                    lastPingMs = now
                }

                val dtMs = (now - lastStatMs).coerceAtLeast(1L)
                val curFrames = player.decodedFrames
                val curBytes = rxBytes.get()
                if (curFrames > lastFrames) {
                    currentState = State.PLAYING
                    stalledDecoderTicks = 0
                } else if (curBytes > lastBytes && ++stalledDecoderTicks >= 6) {
                    stalledDecoderTicks = 0
                    currentState = State.CONNECTING
                    statusMessage = "Waiting for a decodable keyframe…"
                    requestIdrThrottled()
                }
                val fps = ((curFrames - lastFrames) * 1000f) / dtMs
                val kbps = (((curBytes - lastBytes) * 8L * 1000L) / (dtMs * 1000L)).toInt()

                lastFrames = curFrames
                lastBytes = curBytes
                lastStatMs = now

                emitStats(fps, kbps)
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            if (running.get()) {
                Log.e(TAG, "Control loop error", e)
                currentState = State.ERROR
                statusMessage = "Control channel error: ${e.message}"
                emitStats(0f, 0)
            }
        }
    }

    private fun startPreviewSession(socket: DatagramSocket, camera: InetAddress): Boolean {
        val reply = sendAndRecv(socket, camera, "START $videoPort")
        if (reply?.startsWith("OK") != true) return false
        // Video and AI have separate subscribers. START may leave an old AI address in place.
        if (running.get() && capabilities?.supportsAi("subscribe") == true) {
            val subscription = sendAndRecv(socket, camera, "AI SUB $aiPort")
            if (subscription?.startsWith("OK AI SUB") != true) Log.w(TAG, "AI subscription was not acknowledged")
        }
        return true
    }

    private fun sendControlCommand(ip: String, cmd: String, port: Int = ctrlPort) {
        var tmpSock: DatagramSocket? = null
        try {
            val addr = InetAddress.getByName(ip)
            tmpSock = wifiBinder.openCameraSocket(addr).apply { soTimeout = 400 }
            sendAndRecv(tmpSock, addr, cmd, port)
        } catch (_: Exception) {
        } finally {
            try {
                tmpSock?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun sendAndRecv(
        sock: DatagramSocket, addr: InetAddress, msg: String, port: Int = ctrlPort
    ): String? {
        return try {
            if (!sock.isConnected) sock.connect(addr, port)
            val out = msg.toByteArray(Charsets.UTF_8)
            sock.send(DatagramPacket(out, out.size))
            val inBuf = ByteArray(16384)
            val resp = DatagramPacket(inBuf, inBuf.size)
            sock.receive(resp)
            String(resp.data, 0, resp.length, Charsets.UTF_8).trim()
        } catch (_: Exception) {
            null
        }
    }

    private fun emitStats(fps: Float, kbps: Int) {
        val state = currentState
        val stats = Stats(
            state = state,
            fps = fps,
            bitrateKbps = kbps,
            totalPackets = demuxer.totalPackets,
            lostPackets = demuxer.lostPackets,
            previewDrops = player.droppedForBackpressure,
            message = if (state == State.PLAYING) "Live over UDP" else statusMessage
        )
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "Preview state=${stats.state} fps=${stats.fps} kbps=${stats.bitrateKbps} " +
                "ts=${stats.totalPackets} lost=${stats.lostPackets} previewDrops=${stats.previewDrops}")
        }
        mainHandler.post {
            listener.onStatsUpdated(stats)
        }
    }

    companion object {
        private const val TAG = "OpenDiveStreamClient"
    }
}
