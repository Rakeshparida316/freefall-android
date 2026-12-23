package run.freefall.android.agent

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import run.freefall.android.protocol.AXElement
import run.freefall.android.protocol.AgentMode
import run.freefall.android.protocol.BrainWebSocketClient
import run.freefall.android.protocol.CommandLineParser
import run.freefall.android.protocol.CommandResult
import run.freefall.android.protocol.ConfirmRequest
import run.freefall.android.protocol.EngineBackend
import run.freefall.android.protocol.InkShape
import run.freefall.android.protocol.ParsedCommand
import run.freefall.android.protocol.SafetyPolicy
import run.freefall.android.protocol.StandaloneProvider
import run.freefall.android.protocol.WireCommand
import run.freefall.android.services.FreefallAccessibilityService
import run.freefall.android.services.OverlayHudService
import run.freefall.android.services.ScreenCaptureService
import run.freefall.android.services.VoiceController
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ActivityEntry(
    val time: String,
    val tag: String,
    val message: String,
    val isError: Boolean = false
)

data class PendingConfirmation(
    val request: ConfirmRequest,
    val fromBrain: Boolean,
    val localCommand: WireCommand? = null
)

data class AgentUiState(
    val backend: EngineBackend = EngineBackend.STANDALONE,
    val provider: StandaloneProvider = StandaloneProvider.DEMO,
    val model: String = StandaloneProvider.DEMO.defaultModel,
    val mode: AgentMode = AgentMode.DRY_RUN,
    val brainUrl: String = "ws://192.168.1.100:8765/v1/session",
    val brainConnected: Boolean = false,
    val brainStatus: String = "Disconnected",
    val busy: Boolean = false,
    val listening: Boolean = false,
    val partialTranscript: String = "",
    val lastSay: String = "Ready. Try the offline Demo or speak a command.",
    val activeTask: String? = null,
    val pendingConfirm: PendingConfirmation? = null,
    val maxWidth: Int = 1080,
    val speakResponses: Boolean = true,
    val driveConsent: Boolean = false,
    val logs: List<ActivityEntry> = emptyList()
)

/**
 * Central state owner connecting Freefall's v1 Brain WebSocket client, Standalone on-phone
 * planner (Demo + Gemini/OpenAI/OpenRouter), Voice I/O, Accessibility executor, and Overlay HUD.
 */
class AgentCoordinator(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val settings = SecureSettings(appContext)
    private val standaloneAgent = StandaloneAgent()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _state = MutableStateFlow(
        AgentUiState(
            backend = settings.backend,
            provider = settings.provider,
            model = settings.model,
            mode = settings.mode,
            brainUrl = settings.brainUrl,
            maxWidth = settings.maxWidth,
            speakResponses = settings.speakResponses,
            driveConsent = settings.driveConsentAccepted
        )
    )
    val state: StateFlow<AgentUiState> = _state

    private var lastFrameSeq: Int = 0
    private var lastElements: Map<Int, AXElement> = emptyMap()

    private lateinit var brainClient: BrainWebSocketClient

    val voiceController: VoiceController = VoiceController(
        context = appContext,
        scope = scope,
        onTranscriptFinal = { text ->
            log("VOICE", "\"$text\"")
            submitPrompt(text, spoken = true)
        },
        onAudioChunk24k = { chunk ->
            if (::brainClient.isInitialized && brainClient.isConnected) brainClient.sendAudioChunk(chunk)
        },
        onAudioStreamEnded = {
            if (::brainClient.isInitialized && brainClient.isConnected) brainClient.sendAudioEnd()
        }
    )

    init {
        brainClient = BrainWebSocketClient(object : BrainWebSocketClient.Listener {
            override fun onConnected(sessionId: String, brain: String, provider: String?) {
                val status = "Connected ($brain • ${provider ?: "unknown"})"
                log("BRAIN", status)
                _state.update { it.copy(brainConnected = true, brainStatus = status) }
                OverlayHudService.updateStatusText("Freefall • Live")
                sendAccessibilitySnapshot()
            }

            override fun onDisconnected(reason: String) {
                log("BRAIN", "Disconnected: $reason")
                _state.update { it.copy(brainConnected = false, brainStatus = "Disconnected: $reason", busy = false) }
                OverlayHudService.updateStatusText("Freefall")
            }

            override fun onCommands(commands: List<WireCommand>, turn: String?, frameSeq: Int?) {
                scope.launch {
                    executeWireCommands(commands, fromBrain = true)
                }
            }

            override fun onSay(text: String) {
                publishSay(text)
            }

            override fun onConfirmRequest(req: ConfirmRequest) {
                log("CONFIRM", req.summary)
                _state.update { it.copy(pendingConfirm = PendingConfirmation(req, fromBrain = true)) }
                OverlayHudService.updateStatusText("Confirm action")
            }

            override fun onTaskUpdated(taskId: String, state: String, title: String) {
                log("TASK", "[$state] $title")
                _state.update { it.copy(activeTask = if (state == "active" || state == "queued") title else null) }
            }

            override fun onAxQuery(queryId: String, app: String?) {
                val a11y = FreefallAccessibilityService.instance.value
                val (els, byId) = a11y?.snapshotElements() ?: (emptyList<AXElement>() to emptyMap())
                lastElements = byId
                val dm = appContext.resources.displayMetrics
                brainClient.sendAxResult(queryId, a11y?.frontmostAppName() ?: app, dm.widthPixels, dm.heightPixels, els)
            }

            override fun onInkDraw(shape: InkShape) {
                OverlayHudService.showShape(shape)
            }

            override fun onVoiceOut(pcm16At24k: ByteArray) {
                voiceController.playVoiceOutPcm24k(pcm16At24k)
            }

            override fun onError(code: String, message: String) {
                log("ERROR", "$code: $message", isError = true)
                _state.update { it.copy(lastSay = "Error: $message", busy = false) }
            }
        })

        ScreenCaptureService.frameListener = { frame ->
            if (brainClient.isConnected && _state.value.backend == EngineBackend.BRAIN_WS) {
                lastFrameSeq = brainClient.sendScreenFrame(frame.jpeg, frame.width, frame.height).toInt()
            }
        }
        OverlayHudService.onTalkToggle = { toggleVoice() }
        OverlayHudService.onEmergencyStop = { emergencyStop() }

        scope.launch {
            voiceController.listening.collect { listening ->
                _state.update { it.copy(listening = listening) }
                if (listening) OverlayHudService.updateStatusText("Listening...")
            }
        }
        scope.launch {
            voiceController.partialText.collect { txt ->
                _state.update { it.copy(partialTranscript = txt) }
            }
        }
    }

    fun setBackend(backend: EngineBackend) {
        settings.backend = backend
        _state.update { it.copy(backend = backend) }
        log("CONFIG", "Engine set to ${backend.label}")
    }

    fun setProvider(provider: StandaloneProvider) {
        settings.provider = provider
        val model = provider.defaultModel
        settings.model = model
        _state.update { it.copy(provider = provider, model = model) }
        log("CONFIG", "Provider set to ${provider.label} ($model)")
    }

    fun setModel(model: String) {
        settings.model = model
        _state.update { it.copy(model = settings.model) }
    }

    fun setMode(mode: AgentMode) {
        settings.mode = mode
        _state.update { it.copy(mode = mode) }
        log("MODE", "Switched to ${mode.label}")
    }

    fun setBrainUrl(url: String) {
        settings.brainUrl = url
        _state.update { it.copy(brainUrl = settings.brainUrl) }
    }

    fun setMaxWidth(width: Int) {
        settings.maxWidth = width
        _state.update { it.copy(maxWidth = settings.maxWidth) }
    }

    fun setSpeakResponses(enabled: Boolean) {
        settings.speakResponses = enabled
        _state.update { it.copy(speakResponses = enabled) }
    }

    fun setDriveConsent(accepted: Boolean) {
        settings.driveConsentAccepted = accepted
        _state.update { it.copy(driveConsent = accepted) }
        if (brainClient.isConnected) {
            brainClient.sendClientState(
                frontmostApp = FreefallAccessibilityService.instance.value?.frontmostAppName(),
                driveConsent = accepted
            )
        }
    }

    fun connectBrain() {
        val url = _state.value.brainUrl
        val dm = appContext.resources.displayMetrics
        _state.update { it.copy(brainStatus = "Connecting to $url...") }
        log("BRAIN", "Connecting to $url")
        brainClient.connect(
            rawUrl = url,
            mode = _state.value.mode,
            displayWidthPx = dm.widthPixels,
            displayHeightPx = dm.heightPixels,
            density = dm.density,
            driveConsent = _state.value.driveConsent
        )
    }

    fun disconnectBrain() {
        brainClient.disconnect()
        _state.update { it.copy(brainConnected = false, brainStatus = "Disconnected") }
    }

    fun toggleVoice() {
        if (_state.value.listening) {
            voiceController.stopListening()
            return
        }
        if (_state.value.backend == EngineBackend.BRAIN_WS && brainClient.isConnected) {
            voiceController.startPcmStream24k()
        } else {
            voiceController.startSpeechRecognition()
        }
    }

    fun runOfflineDemo() {
        log("DEMO", "Running scripted offline dry-run")
        scope.launch {
            val dm = appContext.resources.displayMetrics
            val a11y = FreefallAccessibilityService.instance.value
            val (els, byId) = a11y?.snapshotElements() ?: (emptyList<AXElement>() to emptyMap())
            lastElements = byId
            val result = standaloneAgent.plan(
                prompt = "scroll down",
                provider = StandaloneProvider.DEMO,
                model = "fake:demo",
                apiKey = "",
                mode = AgentMode.DRY_RUN,
                screenWidth = dm.widthPixels,
                screenHeight = dm.heightPixels,
                frontmostApp = a11y?.frontmostAppName(),
                elements = els,
                screenshotJpeg = null
            )
            result.onSuccess { plan ->
                plan.highlights.forEach { OverlayHudService.showShape(it) }
                publishSay(plan.say)
                executeWireCommands(plan.commands, fromBrain = false)
            }
        }
    }

    fun submitPrompt(rawText: String, spoken: Boolean = false) {
        val text = rawText.trim()
        if (text.isEmpty()) return

        if (_state.value.backend == EngineBackend.BRAIN_WS) {
            if (!brainClient.isConnected) {
                log("BRAIN", "Not connected. Tap Connect in Brain tab.", isError = true)
                _state.update { it.copy(lastSay = "Brain not connected. Connect first or switch to On-Phone mode.") }
                return
            }
            sendAccessibilitySnapshot()
            log("YOU", text)
            _state.update { it.copy(busy = true, activeTask = text) }
            brainClient.sendTextPrompt(text, spoken = spoken)
            return
        }

        // Standalone On-Phone mode
        val provider = _state.value.provider
        val key = settings.getApiKey(provider)
        if (provider.requiresKey && key.isBlank()) {
            val msg = "Add your ${provider.label} API key in Connect, or switch to Demo (Offline)."
            log("CONFIG", msg, isError = true)
            _state.update { it.copy(lastSay = msg) }
            return
        }

        log("YOU", text)
        _state.update { it.copy(busy = true, activeTask = text) }
        OverlayHudService.updateStatusText("Thinking...")

        scope.launch {
            val dm = appContext.resources.displayMetrics
            val a11y = FreefallAccessibilityService.instance.value
            val (els, byId) = a11y?.snapshotElements() ?: (emptyList<AXElement>() to emptyMap())
            lastElements = byId
            val frame = ScreenCaptureService.latestFrame.value

            val result = standaloneAgent.plan(
                prompt = text,
                provider = provider,
                model = _state.value.model,
                apiKey = key,
                mode = _state.value.mode,
                screenWidth = dm.widthPixels,
                screenHeight = dm.heightPixels,
                frontmostApp = a11y?.frontmostAppName(),
                elements = els,
                screenshotJpeg = frame?.jpeg
            )

            result.onSuccess { plan ->
                plan.highlights.forEach { OverlayHudService.showShape(it) }
                publishSay(plan.say)
                executeWireCommands(plan.commands, fromBrain = false)
            }.onFailure { err ->
                log("ERROR", err.message ?: "Request failed", isError = true)
                _state.update { it.copy(lastSay = err.message ?: "Request failed") }
            }
            _state.update { it.copy(busy = false, activeTask = null) }
            OverlayHudService.updateStatusText("Freefall")
        }
    }

    fun answerConfirmation(approved: Boolean) {
        val pending = _state.value.pendingConfirm ?: return
        _state.update { it.copy(pendingConfirm = null) }
        log("CONFIRM", if (approved) "Approved: ${pending.request.summary}" else "Denied: ${pending.request.summary}")
        if (pending.fromBrain) {
            brainClient.sendConfirmReply(pending.request.confirmId, approved)
        } else if (approved && pending.localCommand != null) {
            scope.launch {
                executeWireCommands(listOf(pending.localCommand.copy(confirmed = true)), fromBrain = false)
            }
        }
    }

    fun emergencyStop() {
        voiceController.stopListening()
        OverlayHudService.clearShapes()
        OverlayHudService.updateStatusText("Stopped")
        if (brainClient.isConnected) {
            brainClient.sendInputNack(scope = "escape")
        }
        _state.update { it.copy(busy = false, activeTask = null, pendingConfirm = null, lastSay = "Stopped.") }
        log("STOP", "Emergency stop triggered (equivalent to Esc twice).")
    }

    fun clearLogs() {
        _state.update { it.copy(logs = emptyList()) }
    }

    private fun sendAccessibilitySnapshot() {
        val a11y = FreefallAccessibilityService.instance.value ?: return
        val (els, byId) = a11y.snapshotElements()
        lastElements = byId
        val dm = appContext.resources.displayMetrics
        brainClient.sendAxElements("t1", lastFrameSeq, dm.widthPixels, dm.heightPixels, els)
    }

    private suspend fun executeWireCommands(commands: List<WireCommand>, fromBrain: Boolean) {
        val mode = _state.value.mode
        val a11y = FreefallAccessibilityService.instance.value
        val results = mutableListOf<CommandResult>()

        for (wc in commands) {
            val nowSec = System.currentTimeMillis() / 1000.0
            val parsed = CommandLineParser.parse(wc.line)
            if (parsed.isFailure) {
                val err = parsed.exceptionOrNull()?.message ?: "parse error"
                log("CMD", "Skipped `${wc.line}`: $err", isError = true)
                results.add(CommandResult(wc.cmdId, ok = false, at = nowSec, error = err))
                continue
            }
            val cmd = parsed.getOrThrow()
            val targetLabel = wc.elementN?.let { lastElements[it]?.title ?: lastElements[it]?.label }
            val verdict = SafetyPolicy.evaluate(mode, cmd, wc.line, wc.confirmed, targetLabel)

            when (verdict) {
                SafetyPolicy.Verdict.DRY_RUN -> {
                    log("DRY-RUN", "Would run: ${wc.line}")
                    results.add(CommandResult(wc.cmdId, ok = true, at = nowSec, via = "dry-run", planned = listOf(wc.line)))
                }
                SafetyPolicy.Verdict.REFUSE_GUIDE -> {
                    log("GUIDE", "Refused acting in Guide mode: ${wc.line}")
                    results.add(CommandResult(wc.cmdId, ok = false, at = nowSec, error = "guide_mode_refused"))
                }
                SafetyPolicy.Verdict.REFUSE_BACKGROUND_COORDS -> {
                    log("SAFE", "Background mode refused coordinate action: ${wc.line}")
                    results.add(CommandResult(wc.cmdId, ok = false, at = nowSec, error = "background_coords_refused"))
                }
                SafetyPolicy.Verdict.NEEDS_CONFIRM -> {
                    log("CONFIRM", "Waiting for approval: ${wc.line}")
                    _state.update {
                        it.copy(
                            pendingConfirm = PendingConfirmation(
                                request = ConfirmRequest("loc_${wc.cmdId}", wc.cmdId, "Run `${wc.line}`?", 60.0),
                                fromBrain = false,
                                localCommand = wc
                            )
                        )
                    }
                    OverlayHudService.updateStatusText("Confirm action")
                    break
                }
                SafetyPolicy.Verdict.ALLOW -> {
                    val ok = performCommand(cmd, a11y)
                    log("ACT", "${if (ok) "OK" else "FAILED"}: ${wc.line}", isError = !ok)
                    results.add(
                        CommandResult(
                            cmdId = wc.cmdId,
                            ok = ok,
                            at = System.currentTimeMillis() / 1000.0,
                            error = if (ok) null else "accessibility_unavailable_or_failed",
                            via = if (cmd.isElementAction) "ax" else "gesture"
                        )
                    )
                }
            }
        }

        if (fromBrain && results.isNotEmpty()) {
            brainClient.sendCommandResults(results)
        }
    }

    private suspend fun performCommand(cmd: ParsedCommand, a11y: FreefallAccessibilityService?): Boolean = when (cmd) {
        is ParsedCommand.NoInput -> true
        is ParsedCommand.Wait -> {
            delay(cmd.ms)
            true
        }
        is ParsedCommand.Click -> a11y?.tap(cmd.x.toFloat(), cmd.y.toFloat()) ?: false
        is ParsedCommand.DoubleClick -> a11y?.doubleTap(cmd.x.toFloat(), cmd.y.toFloat()) ?: false
        is ParsedCommand.Move -> {
            OverlayHudService.showShape(InkShape("circle", x = cmd.x.toFloat(), y = cmd.y.toFloat(), radius = 24f, ttlMs = 1200L))
            true
        }
        is ParsedCommand.Drag -> a11y?.swipe(cmd.x1.toFloat(), cmd.y1.toFloat(), cmd.x2.toFloat(), cmd.y2.toFloat()) ?: false
        is ParsedCommand.Scroll -> {
            val endX = (cmd.x + cmd.dx).toFloat()
            val endY = (cmd.y + cmd.dy).toFloat()
            a11y?.swipe(cmd.x.toFloat(), cmd.y.toFloat(), endX, endY, 320L) ?: false
        }
        is ParsedCommand.PressElement -> a11y?.pressElement(cmd.n) ?: false
        is ParsedCommand.TypeElement -> a11y?.typeIntoElement(cmd.n, cmd.text) ?: false
        is ParsedCommand.FocusElement -> a11y?.focusElement(cmd.n) ?: false
        is ParsedCommand.TypeText -> a11y?.typeIntoFocused(cmd.text) ?: false
        is ParsedCommand.OpenApp -> a11y?.openApp(cmd.target) ?: false
        is ParsedCommand.SystemAction -> a11y?.performSystemAction(cmd.action) ?: false
        is ParsedCommand.PressKeys -> false
    }

    private fun publishSay(text: String) {
        log("AGENT", text)
        _state.update { it.copy(lastSay = text) }
        if (_state.value.speakResponses) voiceController.speak(text)
    }

    private fun log(tag: String, message: String, isError: Boolean = false) {
        val entry = ActivityEntry(timeFmt.format(Date()), tag, message, isError)
        _state.update { it.copy(logs = (listOf(entry) + it.logs).take(120)) }
    }
}
