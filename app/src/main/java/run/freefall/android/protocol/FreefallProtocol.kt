package run.freefall.android.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * Local subset of Freefall protocol v1 types (offline-only hardened build — no network transport).
 */
enum class AgentMode(val wire: String, val label: String, val description: String) {
    DRY_RUN("dry-run", "Dry-run", "Plans and highlights on screen without touching anything."),
    GUIDE("guide", "Guide", "Explains and highlights targets; never taps or types."),
    BACKGROUND("background", "Background", "Acts only through Accessibility elements (#N), never raw coordinates."),
    DRIVE("drive", "Drive", "Full tap, swipe, and type control on non-sensitive apps. Requires consent.");

    companion object {
        fun fromWire(value: String?): AgentMode =
            entries.firstOrNull { it.wire == value } ?: DRY_RUN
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
}

data class WireCommand(
    val cmdId: String,
    val line: String,
    val mode: AgentMode? = null,
    val targetX: Int? = null,
    val targetY: Int? = null,
    val elementN: Int? = null,
    val confirmed: Boolean = false
)

data class ConfirmRequest(
    val confirmId: String,
    val cmdId: String?,
    val summary: String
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
    }
}
