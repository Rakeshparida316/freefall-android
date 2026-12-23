package run.freefall.android.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * Wire contract implementing protocol/freefall-protocol.v1.json from walidboulanouar/freefall.
 */
enum class AgentMode(val wire: String, val label: String, val description: String) {
    DRY_RUN("dry-run", "Dry-run", "Plans and previews actions on screen without touching anything."),
    GUIDE("guide", "Guide", "Explains and highlights targets; never taps or types."),
    BACKGROUND("background", "Background", "Acts only through Accessibility elements (#N), never raw coordinates."),
    DRIVE("drive", "Drive", "Full tap, swipe, and type control. Requires explicit consent.");

    companion object {
        fun fromWire(value: String?): AgentMode =
            entries.firstOrNull { it.wire == value } ?: DRY_RUN
    }
}

enum class EngineBackend(val id: String, val label: String) {
    STANDALONE("standalone", "On-Phone"),
    BRAIN_WS("brain_ws", "Brain WS");

    companion object {
        fun fromId(value: String?): EngineBackend =
            entries.firstOrNull { it.id == value } ?: STANDALONE
    }
}

enum class StandaloneProvider(
    val id: String,
    val label: String,
    val defaultModel: String,
    val requiresKey: Boolean,
    val disclosure: String
) {
    DEMO(
        "demo",
        "Demo (Offline)",
        "fake:demo",
        false,
        "Nothing leaves your phone. Scripted dry-run inspects your UI tree locally."
    ),
    GEMINI(
        "gemini",
        "Google Gemini",
        "gemini-2.5-flash",
        true,
        "Sends your request, redacted UI element list, and optional screenshot to generativelanguage.googleapis.com."
    ),
    OPENAI(
        "openai",
        "OpenAI",
        "gpt-4.1-mini",
        true,
        "Sends your request, redacted UI element list, and optional screenshot to api.openai.com."
    ),
    OPENROUTER(
        "openrouter",
        "OpenRouter",
        "google/gemini-2.5-flash",
        true,
        "Sends your request, redacted UI element list, and optional screenshot to openrouter.ai."
    );

    companion object {
        fun fromId(value: String?): StandaloneProvider =
            entries.firstOrNull { it.id == value } ?: DEMO
    }
}

enum class MediaKind(val code: Byte) {
    SCREEN_FRAME(1),
    AUDIO_IN(2),
    VOICE_OUT(3);

    companion object {
        fun fromCode(byte: Byte): MediaKind? = entries.firstOrNull { it.code == byte }
    }
}

data class MediaFrame(
    val kind: MediaKind,
    val timestampSec: Double,
    val seq: Long,
    val payload: ByteArray
)

/**
 * Binary media frame codec: `[1 byte kind][8 bytes float64 ts][4 bytes uint32 seq][payload]`
 * big-endian header (`>BdI`, 13 bytes), identical to Python/Swift/Rust implementations.
 */
object MediaCodec {
    const val HEADER_BYTES = 13

    fun encode(kind: MediaKind, timestampSec: Double, seq: Long, payload: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_BYTES + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.put(kind.code)
        buf.putDouble(timestampSec)
        buf.putInt((seq and 0xFFFF_FFFFL).toInt())
        buf.put(payload)
        return buf.array()
    }

    fun decode(bytes: ByteArray): MediaFrame {
        require(bytes.size >= HEADER_BYTES) { "short media frame (${bytes.size} bytes)" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val kind = MediaKind.fromCode(buf.get()) ?: throw IllegalArgumentException("unknown media kind")
        val ts = buf.double
        require(ts.isFinite() && ts >= 0.0) { "invalid media timestamp: $ts" }
        val seq = buf.int.toLong() and 0xFFFF_FFFFL
        val payload = bytes.copyOfRange(HEADER_BYTES, bytes.size)
        return MediaFrame(kind, ts, seq, payload)
    }
}

data class AXElement(
    val n: Int,
    val role: String,
    val title: String? = null,
    val label: String? = null,
    val placeholder: String? = null,
    val id: String? = null,
    val value: String? = null,
    val enabled: Boolean = true,
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
    val isPassword: Boolean = false
) {
    val centerX: Int get() = x + w / 2
    val centerY: Int get() = y + h / 2

    fun toJson(): JSONObject = JSONObject().apply {
        put("n", n)
        put("role", if (isPassword) "password_field" else role)
        if (!isPassword) {
            if (!title.isNullOrBlank()) put("title", title)
            if (!label.isNullOrBlank()) put("label", label)
            if (!placeholder.isNullOrBlank()) put("placeholder", placeholder)
            if (!value.isNullOrBlank()) put("value", value)
        }
        if (!id.isNullOrBlank()) put("id", id)
        put("enabled", enabled)
        put("x", x)
        put("y", y)
        put("w", w)
        put("h", h)
    }

    fun summaryLine(): String {
        val desc = when {
            isPassword -> "(password hidden)"
            !title.isNullOrBlank() -> "\"${title.take(60)}\""
            !label.isNullOrBlank() -> "\"${label.take(60)}\""
            !placeholder.isNullOrBlank() -> "placeholder=\"${placeholder.take(40)}\""
            !value.isNullOrBlank() -> "value=\"${value.take(40)}\""
            !id.isNullOrBlank() -> "id=${id.substringAfterLast('/')}"
            else -> ""
        }
        val state = if (enabled) "" else " [disabled]"
        return "#$n ${if (isPassword) "password_field" else role} $desc @($x,$y,${w}x${h})$state".trim()
    }
}

data class WireCommand(
    val cmdId: String,
    val line: String,
    val seq: Int? = null,
    val frameSeq: Int? = null,
    val mode: AgentMode? = null,
    val targetX: Int? = null,
    val targetY: Int? = null,
    val elementTable: String? = null,
    val elementN: Int? = null,
    val confirmed: Boolean = false
) {
    companion object {
        fun fromJson(obj: JSONObject): WireCommand {
            val target = obj.optJSONObject("target")
            val element = obj.optJSONObject("element")
            return WireCommand(
                cmdId = obj.getString("cmd_id"),
                line = obj.getString("line"),
                seq = if (obj.has("seq") && !obj.isNull("seq")) obj.optInt("seq") else null,
                frameSeq = if (obj.has("frame_seq") && !obj.isNull("frame_seq")) obj.optInt("frame_seq") else null,
                mode = if (obj.has("mode") && !obj.isNull("mode")) AgentMode.fromWire(obj.optString("mode")) else null,
                targetX = target?.takeIf { it.has("x") }?.optInt("x"),
                targetY = target?.takeIf { it.has("y") }?.optInt("y"),
                elementTable = element?.optString("table")?.takeIf { it.isNotBlank() },
                elementN = element?.takeIf { it.has("n") }?.optInt("n"),
                confirmed = obj.optBoolean("confirmed", false)
            )
        }
    }
}

data class CommandResult(
    val cmdId: String,
    val ok: Boolean,
    val at: Double,
    val error: String? = null,
    val via: String? = null,
    val planned: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("cmd_id", cmdId)
        put("ok", ok)
        put("at", at)
        if (!error.isNullOrBlank()) put("error", error)
        if (via != null || planned.isNotEmpty()) {
            put("observed", JSONObject().apply {
                if (via != null) put("via", via)
                if (planned.isNotEmpty()) put("planned", JSONArray(planned))
            })
        }
    }
}

data class ConfirmRequest(
    val confirmId: String,
    val cmdId: String?,
    val summary: String,
    val countdownSec: Double
)

data class InkShape(
    val shape: String,
    val x: Float = 0f,
    val y: Float = 0f,
    val w: Float = 0f,
    val h: Float = 0f,
    val x2: Float = 0f,
    val y2: Float = 0f,
    val radius: Float = 0f,
    val text: String = "",
    val colorHex: String = "#4285FF",
    val ttlMs: Long = 2200L,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class Envelope(
    val type: String,
    val id: String? = null,
    val session: String? = null,
    val ts: Double? = null,
    val data: JSONObject = JSONObject()
) {
    fun toJsonString(): String = JSONObject().apply {
        put("type", type)
        if (id != null) put("id", id)
        if (session != null) put("session", session)
        if (ts != null) put("ts", ts)
        put("data", data)
    }.toString()

    companion object {
        fun outgoing(type: String, session: String?, data: JSONObject): Envelope = Envelope(
            type = type,
            id = UUID.randomUUID().toString().take(8),
            session = session,
            ts = System.currentTimeMillis() / 1000.0,
            data = data
        )

        fun parse(raw: String): Envelope {
            val obj = JSONObject(raw)
            return Envelope(
                type = obj.getString("type"),
                id = if (obj.has("id") && !obj.isNull("id")) obj.optString("id") else null,
                session = if (obj.has("session") && !obj.isNull("session")) obj.optString("session") else null,
                ts = if (obj.has("ts") && !obj.isNull("ts")) obj.optDouble("ts") else null,
                data = obj.optJSONObject("data") ?: JSONObject()
            )
        }
    }
}
