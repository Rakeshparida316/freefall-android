package run.freefall.android.protocol

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import run.freefall.android.BuildConfig
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * WebSocket client for Freefall's v1 brain protocol (`ws://<host>:8765/v1/session`).
 */
class BrainWebSocketClient(
    private val listener: Listener
) {
    interface Listener {
        fun onConnected(sessionId: String, brain: String, provider: String?)
        fun onDisconnected(reason: String)
        fun onCommands(commands: List<WireCommand>, turn: String?, frameSeq: Int?)
        fun onSay(text: String)
        fun onConfirmRequest(req: ConfirmRequest)
        fun onTaskUpdated(taskId: String, state: String, title: String)
        fun onAxQuery(queryId: String, app: String?)
        fun onInkDraw(shape: InkShape)
        fun onVoiceOut(pcm16At24k: ByteArray)
        fun onError(code: String, message: String)
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var socket: WebSocket? = null
    private var sessionId: String? = null
    private val mediaSeq = AtomicLong(1)
    private val isConnectedFlag = AtomicBoolean(false)

    val isConnected: Boolean get() = isConnectedFlag.get()

    fun connect(
        rawUrl: String,
        mode: AgentMode,
        displayWidthPx: Int,
        displayHeightPx: Int,
        density: Float,
        driveConsent: Boolean
    ) {
        disconnect()
        val url = normalizeUrl(rawUrl)
        val request = Request.Builder().url(url).build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val data = JSONObject().apply {
                    put("client", "FreefallAndroid/${BuildConfig.VERSION_NAME}")
                    put("platform", "linux")
                    put("mode", mode.wire)
                    put("modes", JSONArray(listOf("dry-run", "guide", "background", "drive")))
                    put("input_backend", if (mode == AgentMode.DRY_RUN) "dry-run" else "android-accessibility")
                    put("capture", "screen")
                    put("drive_consent", driveConsent)
                    put("confirmations", true)
                    put("capabilities", JSONArray(listOf("ax.query", "ax.elements", "voice.out", "draw")))
                    put("displays", JSONArray().put(JSONObject().apply {
                        put("id", 1)
                        put("width_pt", (displayWidthPx / density.coerceAtLeast(1f)).toInt())
                        put("height_pt", (displayHeightPx / density.coerceAtLeast(1f)).toInt())
                        put("scale", density.toDouble())
                        put("origin", JSONArray(listOf(0, 0)))
                    }))
                }
                sendEnvelope("session.create", data)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleTextFrame(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                runCatching {
                    val frame = MediaCodec.decode(bytes.toByteArray())
                    if (frame.kind == MediaKind.VOICE_OUT) {
                        listener.onVoiceOut(frame.payload)
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isConnectedFlag.set(false)
                sessionId = null
                listener.onDisconnected(reason.ifBlank { "Closed ($code)" })
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isConnectedFlag.set(false)
                sessionId = null
                listener.onDisconnected(t.message ?: "Connection failed")
            }
        })
    }

    fun disconnect() {
        isConnectedFlag.set(false)
        sessionId = null
        socket?.close(1000, "client closing")
        socket = null
    }

    fun sendTextPrompt(text: String, spoken: Boolean = false) {
        val data = JSONObject().apply {
            put("text", text)
            if (spoken) put("spoken", true)
        }
        sendEnvelope("input.text.append", data)
    }

    fun sendAudioEnd() {
        sendEnvelope("input.audio.end", JSONObject())
    }

    fun sendCommandResults(results: List<CommandResult>) {
        val arr = JSONArray()
        results.forEach { arr.put(it.toJson()) }
        sendEnvelope("computer.command.results", JSONObject().put("results", arr))
    }

    fun sendConfirmReply(confirmId: String, approved: Boolean) {
        val data = JSONObject().apply {
            put("confirm_id", confirmId)
            put("approved", approved)
        }
        sendEnvelope("confirm.reply", data)
    }

    fun sendInputNack(scope: String = "escape", cmdIds: List<String> = emptyList()) {
        val data = JSONObject().apply {
            put("scope", scope)
            put("cmd_ids", JSONArray(cmdIds))
            put("released", JSONArray())
        }
        sendEnvelope("computer.input.nack", data)
    }

    fun sendClientState(frontmostApp: String?, driveConsent: Boolean, pointerX: Int = 0, pointerY: Int = 0) {
        val data = JSONObject().apply {
            put("held", JSONArray())
            put("frontmost_app", frontmostApp ?: JSONObject.NULL)
            put("drive_consent", driveConsent)
            put("pointer", JSONObject().put("x", pointerX).put("y", pointerY))
        }
        sendEnvelope("client.state", data)
    }

    fun sendAxElements(table: String, frameSeq: Int, frameW: Int, frameH: Int, elements: List<AXElement>) {
        val arr = JSONArray()
        elements.forEach { arr.put(it.toJson()) }
        val data = JSONObject().apply {
            put("table", table)
            put("frame_seq", frameSeq)
            put("frame", JSONArray(listOf(frameW, frameH)))
            put("elements", arr)
        }
        sendEnvelope("ax.elements", data)
    }

    fun sendAxResult(queryId: String, app: String?, frameW: Int, frameH: Int, elements: List<AXElement>) {
        val arr = JSONArray()
        elements.forEach { arr.put(it.toJson()) }
        val data = JSONObject().apply {
            put("query_id", queryId)
            put("app", app ?: JSONObject.NULL)
            put("frame", JSONArray(listOf(frameW, frameH)))
            put("elements", arr)
        }
        sendEnvelope("ax.result", data)
    }

    fun sendScreenFrame(jpegBytes: ByteArray, width: Int, height: Int, displayId: Int = 1): Long {
        val seq = mediaSeq.getAndIncrement()
        val ts = System.currentTimeMillis() / 1000.0
        val meta = JSONObject().apply {
            put("seq", seq)
            put("ts", ts)
            put("display", displayId)
            put("width", width)
            put("height", height)
            put("format", "jpeg")
        }
        sendEnvelope("media.frame.meta", meta)
        val binary = MediaCodec.encode(MediaKind.SCREEN_FRAME, ts, seq, jpegBytes)
        socket?.send(binary.toByteString())
        return seq
    }

    fun sendAudioChunk(pcm16At24k: ByteArray): Long {
        val seq = mediaSeq.getAndIncrement()
        val ts = System.currentTimeMillis() / 1000.0
        val binary = MediaCodec.encode(MediaKind.AUDIO_IN, ts, seq, pcm16At24k)
        socket?.send(binary.toByteString())
        return seq
    }

    private fun sendEnvelope(type: String, data: JSONObject) {
        val env = Envelope.outgoing(type, sessionId, data)
        socket?.send(env.toJsonString())
    }

    private fun handleTextFrame(raw: String) {
        val env = runCatching { Envelope.parse(raw) }.getOrNull() ?: return
        when (env.type) {
            "session.created" -> {
                sessionId = env.data.optString("session", env.session ?: "s_android")
                isConnectedFlag.set(true)
                listener.onConnected(
                    sessionId = sessionId!!,
                    brain = env.data.optString("brain", "freefall"),
                    provider = if (env.data.isNull("provider")) null else env.data.optString("provider")
                )
            }
            "computer.commands" -> {
                val arr = env.data.optJSONArray("cmds") ?: JSONArray()
                val cmds = (0 until arr.length()).mapNotNull { i ->
                    runCatching { WireCommand.fromJson(arr.getJSONObject(i)) }.getOrNull()
                }
                val turn = if (env.data.has("turn") && !env.data.isNull("turn")) env.data.optString("turn") else null
                val frameSeq = if (env.data.has("frame_seq") && !env.data.isNull("frame_seq")) env.data.optInt("frame_seq") else null
                listener.onCommands(cmds, turn, frameSeq)
            }
            "say" -> {
                val text = env.data.optString("text")
                if (text.isNotBlank()) listener.onSay(text)
            }
            "confirm.request" -> {
                listener.onConfirmRequest(
                    ConfirmRequest(
                        confirmId = env.data.optString("confirm_id"),
                        cmdId = if (env.data.isNull("cmd_id")) null else env.data.optString("cmd_id"),
                        summary = env.data.optString("summary", "Confirm action"),
                        countdownSec = env.data.optDouble("countdown_s", 60.0)
                    )
                )
            }
            "task.updated" -> {
                listener.onTaskUpdated(
                    taskId = env.data.opt("task_id")?.toString() ?: "0",
                    state = env.data.optString("state", "active"),
                    title = env.data.optString("title", "")
                )
            }
            "ax.query" -> {
                val qid = env.data.optString("query_id")
                val app = if (env.data.isNull("app")) null else env.data.optString("app")
                if (qid.isNotBlank()) listener.onAxQuery(qid, app)
            }
            "ink.draw" -> {
                val shape = env.data.optString("shape", "clear")
                val p = env.data.optJSONObject("params") ?: JSONObject()
                listener.onInkDraw(
                    InkShape(
                        shape = shape,
                        x = p.optDouble("x", 0.0).toFloat(),
                        y = p.optDouble("y", 0.0).toFloat(),
                        w = p.optDouble("w", 0.0).toFloat(),
                        h = p.optDouble("h", 0.0).toFloat(),
                        x2 = p.optDouble("x2", 0.0).toFloat(),
                        y2 = p.optDouble("y2", 0.0).toFloat(),
                        radius = p.optDouble("r", p.optDouble("radius", 36.0)).toFloat(),
                        text = p.optString("text", ""),
                        colorHex = env.data.optString("color", "#4285FF"),
                        ttlMs = env.data.optLong("ttl_ms", 2200L)
                    )
                )
            }
            "error" -> {
                listener.onError(
                    code = env.data.optString("code", "error"),
                    message = env.data.optString("message", "Unknown brain error")
                )
            }
        }
    }

    companion object {
        fun normalizeUrl(raw: String): String {
            val trimmed = raw.trim().ifBlank { "ws://127.0.0.1:8765/v1/session" }
            val withScheme = if (trimmed.startsWith("ws://") || trimmed.startsWith("wss://")) {
                trimmed
            } else {
                "ws://$trimmed"
            }
            return if (withScheme.endsWith("/v1/session")) withScheme else "${withScheme.trimEnd('/')}/v1/session"
        }
    }
}
