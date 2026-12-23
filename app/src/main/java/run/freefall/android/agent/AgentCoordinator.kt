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
import run.freefall.android.protocol.CommandLineParser
import run.freefall.android.protocol.ConfirmRequest
import run.freefall.android.protocol.InkShape
import run.freefall.android.protocol.ParsedCommand
import run.freefall.android.protocol.SafetyPolicy
import run.freefall.android.protocol.WireCommand
import run.freefall.android.services.FreefallAccessibilityService
import run.freefall.android.services.OverlayHudService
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
    val localCommand: WireCommand
)

data class AgentUiState(
    val mode: AgentMode = AgentMode.DRY_RUN,
    val listening: Boolean = false,
    val partialTranscript: String = "",
    val lastSay: String = "Offline Privacy Build ready. Zero network permissions, zero data leaves your phone.",
    val pendingConfirm: PendingConfirmation? = null,
    val speakResponses: Boolean = true,
    val driveConsent: Boolean = false,
    val logs: List<ActivityEntry> = emptyList()
)

/**
 * Hardened offline-only coordinator.
 * No network clients, no cloud APIs, no screen capture, no API keys.
 */
class AgentCoordinator(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val settings = LocalSettings(appContext)
    private val offlineAgent = OfflineAgent()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _state = MutableStateFlow(
        AgentUiState(
            mode = settings.mode,
            speakResponses = settings.speakResponses,
            driveConsent = settings.driveConsentAccepted
        )
    )
    val state: StateFlow<AgentUiState> = _state

    private var lastElements: Map<Int, AXElement> = emptyMap()

    val voiceController: VoiceController = VoiceController(
        context = appContext,
        onTranscriptFinal = { text ->
            val redacted = PrivacyGuard.redact(text)
            log("VOICE", "\"$redacted\"")
            submitPrompt(text)
        }
    )

    init {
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
                _state.update { it.copy(partialTranscript = PrivacyGuard.redact(txt)) }
            }
        }
    }

    fun setMode(mode: AgentMode) {
        settings.mode = mode
        _state.update { it.copy(mode = mode) }
        log("MODE", "Switched to ${mode.label}")
    }

    fun setSpeakResponses(enabled: Boolean) {
        settings.speakResponses = enabled
        _state.update { it.copy(speakResponses = enabled) }
    }

    fun setDriveConsent(accepted: Boolean) {
        settings.driveConsentAccepted = accepted
        _state.update { it.copy(driveConsent = accepted) }
    }

    fun toggleVoice() {
        if (_state.value.listening) {
            voiceController.stopListening()
        } else {
            voiceController.startSpeechRecognition()
        }
    }

    fun runOfflineDemo() {
        log("DEMO", "Running offline dry-run")
        submitPrompt("scroll down", forceMode = AgentMode.DRY_RUN)
    }

    fun submitPrompt(rawText: String, forceMode: AgentMode? = null) {
        val text = rawText.trim()
        if (text.isEmpty()) return
        val activeMode = forceMode ?: _state.value.mode
        val safeText = PrivacyGuard.redact(text)
        if (safeText != text) {
            log("SHIELD", "Redacted sensitive pattern from input before processing.")
        }
        log("YOU", safeText)

        scope.launch {
            val dm = appContext.resources.displayMetrics
            val a11y = FreefallAccessibilityService.instance.value
            val snapshot = a11y?.snapshotElements()
            val els = snapshot?.elements ?: emptyList()
            lastElements = snapshot?.byId ?: emptyMap()

            val plan = offlineAgent.plan(
                prompt = safeText,
                mode = activeMode,
                screenWidth = dm.widthPixels,
                screenHeight = dm.heightPixels,
                frontmostApp = a11y?.frontmostAppName(),
                elements = els,
                blockedAppReason = snapshot?.blockedReason
            )

            plan.highlights.forEach { OverlayHudService.showShape(it) }
            publishSay(plan.say)
            if (plan.commands.isNotEmpty()) {
                executeWireCommands(plan.commands, activeMode)
            }
            OverlayHudService.updateStatusText("Freefall Offline")
        }
    }

    fun answerConfirmation(approved: Boolean) {
        val pending = _state.value.pendingConfirm ?: return
        _state.update { it.copy(pendingConfirm = null) }
        log("CONFIRM", if (approved) "Approved: ${pending.request.summary}" else "Denied: ${pending.request.summary}")
        if (approved) {
            scope.launch {
                executeWireCommands(listOf(pending.localCommand.copy(confirmed = true)), _state.value.mode)
            }
        }
    }

    fun emergencyStop() {
        voiceController.stopListening()
        OverlayHudService.clearShapes()
        OverlayHudService.updateStatusText("Stopped")
        _state.update { it.copy(pendingConfirm = null, lastSay = "Stopped.") }
        log("STOP", "Emergency stop triggered.")
    }

    fun clearLogs() {
        _state.update { it.copy(logs = emptyList()) }
    }

    fun resetAllData() {
        settings.resetAll()
        lastElements = emptyMap()
        OverlayHudService.clearShapes()
        _state.update {
            AgentUiState(
                lastSay = "All local settings and logs cleared.",
                logs = emptyList()
            )
        }
    }

    private suspend fun executeWireCommands(commands: List<WireCommand>, mode: AgentMode) {
        val a11y = FreefallAccessibilityService.instance.value
        for (wc in commands) {
            val parsed = CommandLineParser.parse(wc.line)
            if (parsed.isFailure) {
                log("CMD", "Skipped `${wc.line}`: ${parsed.exceptionOrNull()?.message}", isError = true)
                continue
            }
            val cmd = parsed.getOrThrow()
            val targetLabel = wc.elementN?.let { lastElements[it]?.title ?: lastElements[it]?.label }
            val verdict = SafetyPolicy.evaluate(mode, cmd, wc.line, wc.confirmed, targetLabel)

            when (verdict) {
                SafetyPolicy.Verdict.DRY_RUN -> log("DRY-RUN", "Would run: ${wc.line}")
                SafetyPolicy.Verdict.REFUSE_GUIDE -> log("GUIDE", "Refused acting in Guide mode: ${wc.line}")
                SafetyPolicy.Verdict.REFUSE_BACKGROUND_COORDS ->
                    log("SAFE", "Background mode refused coordinate action: ${wc.line}")
                SafetyPolicy.Verdict.NEEDS_CONFIRM -> {
                    log("CONFIRM", "Waiting for approval: ${wc.line}")
                    _state.update {
                        it.copy(
                            pendingConfirm = PendingConfirmation(
                                request = ConfirmRequest("loc_${wc.cmdId}", wc.cmdId, "Run `${wc.line}`?"),
                                localCommand = wc
                            )
                        )
                    }
                    OverlayHudService.updateStatusText("Confirm action")
                    break
                }
                SafetyPolicy.Verdict.ALLOW -> {
                    val ok = performCommand(cmd, a11y)
                    log("ACT", "${if (ok) "OK" else "BLOCKED/FAILED"}: ${wc.line}", isError = !ok)
                }
            }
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
        is ParsedCommand.Scroll -> a11y?.swipe(cmd.x.toFloat(), cmd.y.toFloat(), (cmd.x + cmd.dx).toFloat(), (cmd.y + cmd.dy).toFloat(), 320L) ?: false
        is ParsedCommand.PressElement -> a11y?.pressElement(cmd.n) ?: false
        is ParsedCommand.TypeElement -> a11y?.typeIntoElement(cmd.n, cmd.text) ?: false
        is ParsedCommand.FocusElement -> a11y?.focusElement(cmd.n) ?: false
        is ParsedCommand.TypeText -> a11y?.typeIntoFocused(cmd.text) ?: false
        is ParsedCommand.OpenApp -> a11y?.openApp(cmd.target) ?: false
        is ParsedCommand.SystemAction -> a11y?.performSystemAction(cmd.action) ?: false
        is ParsedCommand.PressKeys -> false
    }

    private fun publishSay(text: String) {
        val safe = PrivacyGuard.redact(text)
        log("AGENT", safe)
        _state.update { it.copy(lastSay = safe) }
        if (_state.value.speakResponses) voiceController.speak(safe)
    }

    private fun log(tag: String, message: String, isError: Boolean = false) {
        val safe = PrivacyGuard.redact(message)
        val entry = ActivityEntry(timeFmt.format(Date()), tag, safe, isError)
        _state.update { it.copy(logs = (listOf(entry) + it.logs).take(100)) }
    }
}
