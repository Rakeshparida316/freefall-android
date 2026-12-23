package run.freefall.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import run.freefall.android.protocol.AXElement
import run.freefall.android.protocol.BrainWebSocketClient
import run.freefall.android.protocol.MediaCodec
import run.freefall.android.protocol.MediaKind

class FreefallProtocolTest {
    @Test
    fun mediaFrameMatchesPythonStructPackLayout() {
        // Matches clients/core/src/media.rs: struct.pack(">BdI", 1, 0.5, 17)
        val payload = "jpeg".toByteArray(Charsets.UTF_8)
        val encoded = MediaCodec.encode(MediaKind.SCREEN_FRAME, 0.5, 17L, payload)
        val expectedHeader = byteArrayOf(
            1,
            0x3f, 0xe0.toByte(), 0, 0, 0, 0, 0, 0,
            0, 0, 0, 17
        )
        assertArrayEquals(expectedHeader, encoded.copyOfRange(0, 13))

        val decoded = MediaCodec.decode(encoded)
        assertEquals(MediaKind.SCREEN_FRAME, decoded.kind)
        assertEquals(0.5, decoded.timestampSec, 0.0)
        assertEquals(17L, decoded.seq)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test(expected = IllegalArgumentException::class)
    fun mediaDecodeRejectsShortFrame() {
        MediaCodec.decode(byteArrayOf(1, 2, 3, 4))
    }

    @Test
    fun passwordElementNeverSerializesSecretText() {
        val el = AXElement(
            n = 5,
            role = "field",
            title = "hunter2",
            label = "Password",
            value = "hunter2",
            x = 10,
            y = 20,
            w = 300,
            h = 48,
            isPassword = true
        )
        val json = el.toJson()
        assertEquals("password_field", json.getString("role"))
        assertFalse(json.has("title"))
        assertFalse(json.has("value"))
        assertNull(json.opt("label"))
    }

    @Test
    fun brainUrlNormalizationAppendsSessionPath() {
        assertEquals(
            "ws://192.168.1.42:8765/v1/session",
            BrainWebSocketClient.normalizeUrl("192.168.1.42:8765")
        )
        assertEquals(
            "wss://brain.example.com/v1/session",
            BrainWebSocketClient.normalizeUrl("wss://brain.example.com/v1/session")
        )
    }
}
