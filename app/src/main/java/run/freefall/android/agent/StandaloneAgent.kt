package run.freefall.android.agent

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import run.freefall.android.protocol.AXElement
import run.freefall.android.protocol.AgentMode
import run.freefall.android.protocol.InkShape
import run.freefall.android.protocol.StandaloneProvider
import run.freefall.android.protocol.WireCommand
import java.util.concurrent.TimeUnit

data class AgentPlan(
    val say: String,
    val commands: List<WireCommand>,
    val highlights: List<InkShape> = emptyList(),
    val providerUsed: String
)

/**
 * Standalone on-phone planner: supports offline Demo (`fake:demo`) plus direct
 * Gemini, OpenAI, and OpenRouter HTTPS API calls without requiring a PC brain.
 */
class StandaloneAgent {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    suspend fun plan(
        prompt: String,
        provider: StandaloneProvider,
        model: String,
        apiKey: String,
        mode: AgentMode,
        screenWidth: Int,
        screenHeight: Int,
        frontmostApp: String?,
        elements: List<AXElement>,
        screenshotJpeg: ByteArray?
    ): Result<AgentPlan> = withContext(Dispatchers.IO) {
        if (provider == StandaloneProvider.DEMO) {
            return@withContext Result.success(
                runDemo(prompt, mode, screenWidth, screenHeight, frontmostApp, elements)
            )
        }
        if (apiKey.isBlank()) {
            return@withContext Result.failure(
                IllegalStateException("Missing API key for ${provider.label}. Add it in Connect or switch to Demo.")
            )
        }

        val systemPrompt = buildSystemPrompt(mode, screenWidth, screenHeight)
        val userContext = buildUserContext(prompt, frontmostApp, elements)

        runCatching {
            val rawText = when (provider) {
                StandaloneProvider.GEMINI -> callGemini(model, apiKey, systemPrompt, userContext, screenshotJpeg)
                StandaloneProvider.OPENAI -> callOpenAiCompatible(
                    endpoint = "https://api.openai.com/v1/chat/completions",
                    model = model,
                    apiKey = apiKey,
                    systemPrompt = systemPrompt,
                    userContext = userContext,
                    screenshotJpeg = screenshotJpeg
                )
                StandaloneProvider.OPENROUTER -> callOpenAiCompatible(
                    endpoint = "https://openrouter.ai/api/v1/chat/completions",
                    model = model,
                    apiKey = apiKey,
                    systemPrompt = systemPrompt,
                    userContext = userContext,
                    screenshotJpeg = screenshotJpeg,
                    extraHeaders = mapOf("X-Title" to "Freefall Android")
                )
                StandaloneProvider.DEMO -> ""
            }
            parseModelPlan(rawText, mode, provider.id)
        }
    }

    private fun runDemo(
        prompt: String,
        mode: AgentMode,
        screenWidth: Int,
        screenHeight: Int,
        frontmostApp: String?,
        elements: List<AXElement>
    ): AgentPlan {
        val lower = prompt.lowercase().trim()
        val matchingElement = elements.firstOrNull { el ->
            !el.isPassword && listOfNotNull(el.title, el.label, el.placeholder)
                .any { it.lowercase().isNotBlank() && (lower.contains(it.lowercase()) || it.lowercase().contains(lower.take(12))) }
        } ?: elements.firstOrNull { !it.isPassword && it.enabled && it.role == "button" }

        val targetX = matchingElement?.centerX ?: (screenWidth / 2)
        val targetY = matchingElement?.centerY ?: (screenHeight / 2)

        val line = when {
            "scroll down" in lower -> "scroll $targetX $targetY 0 -500"
            "scroll up" in lower -> "scroll $targetX $targetY 0 500"
            lower == "back" || "go back" in lower -> "back"
            lower == "home" || "go home" in lower -> "home"
            lower.startsWith("open ") -> "open \"${prompt.drop(5).trim()}\""
            matchingElement != null && mode == AgentMode.BACKGROUND -> "press #${matchingElement.n}"
            else -> "click $targetX $targetY"
        }

        val label = matchingElement?.title ?: matchingElement?.label ?: "screen center"
        val appNote = frontmostApp?.let { " in $it" }.orEmpty()
        val say = "Demo (${mode.label}): planned `$line` targeting $label$appNote. No network used."

        val highlight = if (matchingElement != null) {
            InkShape(
                shape = "rect",
                x = matchingElement.x.toFloat(),
                y = matchingElement.y.toFloat(),
                w = matchingElement.w.toFloat(),
                h = matchingElement.h.toFloat(),
                text = "Demo target",
                colorHex = "#4285FF",
                ttlMs = 2800L
            )
        } else {
            InkShape(
                shape = "circle",
                x = targetX.toFloat(),
                y = targetY.toFloat(),
                radius = 48f,
                text = line,
                colorHex = "#4285FF",
                ttlMs = 2800L
            )
        }

        return AgentPlan(
            say = say,
            commands = listOf(WireCommand(cmdId = "demo_1", line = line, mode = mode, targetX = targetX, targetY = targetY, elementN = matchingElement?.n)),
            highlights = listOf(highlight),
            providerUsed = "fake:demo"
        )
    }

    private fun buildSystemPrompt(mode: AgentMode, width: Int, height: Int): String = """
        You are Freefall Android, a voice and screen agent on an Android phone (${width}x${height} px).
        Current mode: ${mode.wire}.
        Never attempt to read or type passwords unless explicitly asked by the user.
        Respond ONLY with valid JSON matching this schema:
        {
          "say": "Short, clear sentence for the user",
          "commands": ["press #3", "wait 300"],
          "highlights": [{"shape": "rect", "x": 100, "y": 200, "w": 180, "h": 64, "text": "Target"}]
        }
        Allowed command lines:
        - press #N (tap Accessibility element #N; preferred in background mode)
        - type #N "text" (set text on Accessibility input #N)
        - focus #N
        - click X Y (tap pixel coordinates)
        - double X Y
        - drag X1 Y1 X2 Y2 (swipe gesture)
        - scroll X Y DX DY (dy < 0 scrolls down, dy > 0 scrolls up)
        - type "text"
        - open "App name"
        - back | home | recents | notifications
        - wait MS
        Keep commands minimal and safe (1 to 4 steps). Never invent element numbers not in the list.
    """.trimIndent()

    private fun buildUserContext(prompt: String, frontmostApp: String?, elements: List<AXElement>): String {
        val sb = StringBuilder()
        sb.appendLine("User request: $prompt")
        sb.appendLine("Foreground app: ${frontmostApp ?: "unknown"}")
        sb.appendLine("Visible Accessibility elements (${elements.size}):")
        elements.take(80).forEach { sb.appendLine(it.summaryLine()) }
        return sb.toString()
    }

    private fun callGemini(
        model: String,
        apiKey: String,
        systemPrompt: String,
        userContext: String,
        screenshotJpeg: ByteArray?
    ): String {
        val parts = JSONArray().put(JSONObject().put("text", userContext))
        if (screenshotJpeg != null && screenshotJpeg.isNotEmpty()) {
            parts.put(JSONObject().put("inlineData", JSONObject().apply {
                put("mimeType", "image/jpeg")
                put("data", Base64.encodeToString(screenshotJpeg, Base64.NO_WRAP))
            }))
        }
        val body = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.2)
                put("responseMimeType", "application/json")
            })
        }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent"
        val req = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .post(body.toString().toRequestBody(jsonMedia))
            .build()
        http.newCall(req).execute().use { resp ->
            val payload = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("Gemini HTTP ${resp.code}: ${payload.take(240)}")
            }
            val json = JSONObject(payload)
            return json.getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")
        }
    }

    private fun callOpenAiCompatible(
        endpoint: String,
        model: String,
        apiKey: String,
        systemPrompt: String,
        userContext: String,
        screenshotJpeg: ByteArray?,
        extraHeaders: Map<String, String> = emptyMap()
    ): String {
        val userContent = JSONArray().put(JSONObject().put("type", "text").put("text", userContext))
        if (screenshotJpeg != null && screenshotJpeg.isNotEmpty()) {
            val b64 = Base64.encodeToString(screenshotJpeg, Base64.NO_WRAP)
            userContent.put(JSONObject().apply {
                put("type", "image_url")
                put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64"))
            })
        }
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt))
            .put(JSONObject().put("role", "user").put("content", userContent))

        val body = JSONObject().apply {
            put("model", model)
            put("temperature", 0.2)
            put("response_format", JSONObject().put("type", "json_object"))
            put("messages", messages)
        }
        val builder = Request.Builder()
            .url(endpoint)
            .addHeader("Authorization", "Bearer $apiKey")
            .post(body.toString().toRequestBody(jsonMedia))
        extraHeaders.forEach { (k, v) -> builder.addHeader(k, v) }

        http.newCall(builder.build()).execute().use { resp ->
            val payload = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("API HTTP ${resp.code}: ${payload.take(240)}")
            }
            val json = JSONObject(payload)
            return json.getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
        }
    }

    internal fun parseModelPlan(raw: String, mode: AgentMode, providerId: String): AgentPlan {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val obj = JSONObject(cleaned)
        val say = obj.optString("say", "Planned action.")
        val cmdsArr = obj.optJSONArray("commands") ?: JSONArray()
        val commands = (0 until cmdsArr.length()).mapNotNull { i ->
            val line = cmdsArr.optString(i).trim()
            if (line.isBlank()) null
            else WireCommand(cmdId = "sa_${i + 1}", line = line, mode = mode)
        }
        val hlArr = obj.optJSONArray("highlights") ?: JSONArray()
        val highlights = (0 until hlArr.length()).mapNotNull { i ->
            val h = hlArr.optJSONObject(i) ?: return@mapNotNull null
            InkShape(
                shape = h.optString("shape", "rect"),
                x = h.optDouble("x", 0.0).toFloat(),
                y = h.optDouble("y", 0.0).toFloat(),
                w = h.optDouble("w", 120.0).toFloat(),
                h = h.optDouble("h", 48.0).toFloat(),
                radius = h.optDouble("r", 42.0).toFloat(),
                text = h.optString("text", ""),
                colorHex = "#4285FF",
                ttlMs = 3000L
            )
        }
        return AgentPlan(say = say, commands = commands, highlights = highlights, providerUsed = providerId)
    }
}
