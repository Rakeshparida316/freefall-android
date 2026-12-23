package run.freefall.android

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import run.freefall.android.databinding.ActivityMainBinding
import run.freefall.android.protocol.AgentMode
import run.freefall.android.protocol.EngineBackend
import run.freefall.android.protocol.StandaloneProvider
import run.freefall.android.services.FreefallAccessibilityService
import run.freefall.android.services.OverlayHudService
import run.freefall.android.services.ScreenCaptureService
import run.freefall.android.ui.ActivityLogAdapter

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var logAdapter: ActivityLogAdapter
    private val coordinator get() = (application as FreefallApp).coordinator

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refreshReadiness() }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            val svc = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, res.resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, res.data)
                putExtra(ScreenCaptureService.EXTRA_MAX_WIDTH, coordinator.state.value.maxWidth)
            }
            ContextCompat.startForegroundService(this, svc)
        } else {
            Toast.makeText(this, "Screen capture cancelled", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupTabs()
        setupAgentControls()
        setupConnectControls()
        setupActivityTab()
        observeState()
    }

    override fun onResume() {
        super.onResume()
        refreshReadiness()
    }

    private fun setupTabs() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            binding.tabAgent.visibility = if (item.itemId == R.id.nav_agent) View.VISIBLE else View.GONE
            binding.tabConnect.visibility = if (item.itemId == R.id.nav_connect) View.VISIBLE else View.GONE
            binding.tabActivity.visibility = if (item.itemId == R.id.nav_activity) View.VISIBLE else View.GONE
            true
        }
    }

    private fun setupAgentControls() {
        binding.btnEmergencyStop.setOnClickListener { coordinator.emergencyStop() }

        binding.btnTalk.setOnClickListener {
            if (!hasMicPermission()) {
                requestMicAndNotifications()
                return@setOnClickListener
            }
            coordinator.toggleVoice()
        }

        binding.btnRunDemo.setOnClickListener { coordinator.runOfflineDemo() }

        binding.btnSendPrompt.setOnClickListener { submitTypedPrompt() }
        binding.edtPrompt.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitTypedPrompt()
                true
            } else false
        }

        binding.btnConfirmApprove.setOnClickListener { coordinator.answerConfirmation(true) }
        binding.btnConfirmDeny.setOnClickListener { coordinator.answerConfirmation(false) }

        binding.chipGroupMode.setOnCheckedStateChangeListener { _, checkedIds ->
            when (checkedIds.firstOrNull()) {
                R.id.chipDryRun -> coordinator.setMode(AgentMode.DRY_RUN)
                R.id.chipGuide -> coordinator.setMode(AgentMode.GUIDE)
                R.id.chipBackground -> coordinator.setMode(AgentMode.BACKGROUND)
                R.id.chipDrive -> {
                    if (coordinator.state.value.driveConsent) {
                        coordinator.setMode(AgentMode.DRIVE)
                    } else {
                        showDriveConsentDialog()
                    }
                }
            }
        }

        binding.btnPermAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnPermScreen.setOnClickListener {
            if (ScreenCaptureService.active.value) {
                ScreenCaptureService.stop(this)
            } else {
                val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                mediaProjectionLauncher.launch(mgr.createScreenCaptureIntent())
            }
        }

        binding.btnPermOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            } else if (OverlayHudService.active.value) {
                OverlayHudService.stop(this)
            } else {
                if (!hasMicPermission()) {
                    requestMicAndNotifications()
                    Toast.makeText(this, "Grant Microphone permission to launch HUD", Toast.LENGTH_SHORT).show()
                } else {
                    ContextCompat.startForegroundService(this, Intent(this, OverlayHudService::class.java))
                }
            }
        }

        binding.btnPermMic.setOnClickListener {
            requestMicAndNotifications()
        }
    }

    private fun setupConnectControls() {
        val initial = coordinator.state.value
        binding.edtModel.setText(initial.model)
        binding.edtBrainUrl.setText(initial.brainUrl)
        binding.sliderMaxWidth.value = initial.maxWidth.toFloat()
        binding.txtMaxWidthLabel.text = "Screenshot max width: ${initial.maxWidth} px"
        binding.switchSpeak.isChecked = initial.speakResponses
        syncProviderChip(initial.provider)
        syncBackendToggle(initial.backend)

        binding.toggleBackend.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val backend = if (checkedId == R.id.btnBackendBrain) EngineBackend.BRAIN_WS else EngineBackend.STANDALONE
            coordinator.setBackend(backend)
        }

        binding.chipGroupProvider.setOnCheckedStateChangeListener { _, checkedIds ->
            val provider = when (checkedIds.firstOrNull()) {
                R.id.chipProvGemini -> StandaloneProvider.GEMINI
                R.id.chipProvOpenAi -> StandaloneProvider.OPENAI
                R.id.chipProvOpenRouter -> StandaloneProvider.OPENROUTER
                else -> StandaloneProvider.DEMO
            }
            coordinator.setProvider(provider)
            binding.edtModel.setText(provider.defaultModel)
            binding.edtApiKey.setText(coordinator.settings.getApiKey(provider))
            binding.tilApiKey.visibility = if (provider.requiresKey) View.VISIBLE else View.GONE
            binding.txtProviderDisclosure.text = provider.disclosure
        }

        binding.btnSaveStandalone.setOnClickListener {
            val prov = coordinator.state.value.provider
            val model = binding.edtModel.text?.toString().orEmpty()
            val key = binding.edtApiKey.text?.toString().orEmpty()
            coordinator.setModel(model)
            if (prov.requiresKey && key.isNotBlank()) {
                coordinator.settings.setApiKey(prov, key)
                coordinator.settings.setPrivacyAcceptedFor(prov, true)
            }
            Toast.makeText(this, "Saved ${prov.label} settings", Toast.LENGTH_SHORT).show()
        }

        binding.btnBrainConnect.setOnClickListener {
            val url = binding.edtBrainUrl.text?.toString().orEmpty()
            coordinator.setBrainUrl(url)
            coordinator.setBackend(EngineBackend.BRAIN_WS)
            coordinator.connectBrain()
        }

        binding.btnBrainDisconnect.setOnClickListener {
            coordinator.disconnectBrain()
        }

        binding.switchSpeak.setOnCheckedChangeListener { _, isChecked ->
            coordinator.setSpeakResponses(isChecked)
        }

        binding.sliderMaxWidth.addOnChangeListener { _, value, fromUser ->
            val w = value.toInt()
            binding.txtMaxWidthLabel.text = "Screenshot max width: $w px"
            if (fromUser) coordinator.setMaxWidth(w)
        }
    }

    private fun setupActivityTab() {
        logAdapter = ActivityLogAdapter()
        binding.recyclerLogs.layoutManager = LinearLayoutManager(this)
        binding.recyclerLogs.adapter = logAdapter
        binding.btnClearLogs.setOnClickListener { coordinator.clearLogs() }
        binding.btnRevokeAll.setOnClickListener {
            coordinator.settings.clearAllKeysAndConsent()
            coordinator.setDriveConsent(false)
            coordinator.setMode(AgentMode.DRY_RUN)
            binding.edtApiKey.setText("")
            Toast.makeText(this, "Cleared all saved keys & consent", Toast.LENGTH_SHORT).show()
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            combine(
                coordinator.state,
                FreefallAccessibilityService.connected,
                ScreenCaptureService.active,
                OverlayHudService.active
            ) { s, a11yOk, screenOk, hudOk ->
                Triple(s, a11yOk to screenOk, hudOk)
            }.collect { (s, pair, hudOk) ->
                val (a11yOk, screenOk) = pair
                val backendLabel = if (s.backend == EngineBackend.BRAIN_WS) {
                    if (s.brainConnected) "Brain Live" else "Brain Off"
                } else {
                    s.provider.label
                }
                binding.txtHeaderSubtitle.text = "${s.backend.label} • $backendLabel • ${s.mode.label}"
                binding.txtAgentReply.text = s.lastSay
                binding.txtModeHint.text = s.mode.description
                binding.txtBrainStatus.text = s.brainStatus

                binding.btnTalk.text = if (s.listening) "Listening... Tap to Stop" else "Tap to Talk"
                binding.txtTranscript.visibility = if (s.partialTranscript.isNotBlank()) View.VISIBLE else View.GONE
                binding.txtTranscript.text = s.partialTranscript

                val confirm = s.pendingConfirm
                binding.cardConfirm.visibility = if (confirm != null) View.VISIBLE else View.GONE
                if (confirm != null) binding.txtConfirmSummary.text = confirm.request.summary

                binding.cardStandalone.visibility = if (s.backend == EngineBackend.STANDALONE) View.VISIBLE else View.GONE
                binding.cardBrainWs.visibility = if (s.backend == EngineBackend.BRAIN_WS) View.VISIBLE else View.GONE

                val targetModeChip = when (s.mode) {
                    AgentMode.DRY_RUN -> R.id.chipDryRun
                    AgentMode.GUIDE -> R.id.chipGuide
                    AgentMode.BACKGROUND -> R.id.chipBackground
                    AgentMode.DRIVE -> R.id.chipDrive
                }
                if (binding.chipGroupMode.checkedChipId != targetModeChip) {
                    binding.chipGroupMode.check(targetModeChip)
                }

                updatePermButton(binding.btnPermAccessibility, "Accessibility", a11yOk)
                updatePermButton(binding.btnPermScreen, "Screen Capture", screenOk)
                updatePermButton(binding.btnPermOverlay, "Floating HUD", hudOk)
                updatePermButton(binding.btnPermMic, "Microphone", hasMicPermission())

                logAdapter.submit(s.logs)
            }
        }
    }

    private fun refreshReadiness() {
        updatePermButton(binding.btnPermAccessibility, "Accessibility", FreefallAccessibilityService.connected.value)
        updatePermButton(binding.btnPermScreen, "Screen Capture", ScreenCaptureService.active.value)
        updatePermButton(binding.btnPermOverlay, "Floating HUD", OverlayHudService.active.value)
        updatePermButton(binding.btnPermMic, "Microphone", hasMicPermission())
    }

    private fun updatePermButton(btn: com.google.android.material.button.MaterialButton, name: String, ok: Boolean) {
        btn.text = "$name\n${if (ok) "Ready" else "Off"}"
        btn.strokeColor = ContextCompat.getColorStateList(this, if (ok) R.color.ff_ok else R.color.ff_border)
    }

    private fun submitTypedPrompt() {
        val text = binding.edtPrompt.text?.toString().orEmpty()
        if (text.isNotBlank()) {
            coordinator.submitPrompt(text)
            binding.edtPrompt.setText("")
        }
    }

    private fun showDriveConsentDialog() {
        AlertDialog.Builder(this)
            .setTitle("Enable Drive Mode?")
            .setMessage("Drive mode allows Freefall to tap, swipe, and type on your screen. Sensitive actions (send, delete, pay) still ask for confirmation. You can tap STOP anytime.")
            .setPositiveButton("Allow Drive") { _, _ ->
                coordinator.setDriveConsent(true)
                coordinator.setMode(AgentMode.DRIVE)
            }
            .setNegativeButton("Stay in Dry-run") { _, _ ->
                binding.chipGroupMode.check(R.id.chipDryRun)
            }
            .show()
    }

    private fun syncProviderChip(provider: StandaloneProvider) {
        val id = when (provider) {
            StandaloneProvider.DEMO -> R.id.chipProvDemo
            StandaloneProvider.GEMINI -> R.id.chipProvGemini
            StandaloneProvider.OPENAI -> R.id.chipProvOpenAi
            StandaloneProvider.OPENROUTER -> R.id.chipProvOpenRouter
        }
        binding.chipGroupProvider.check(id)
        binding.tilApiKey.visibility = if (provider.requiresKey) View.VISIBLE else View.GONE
        binding.edtApiKey.setText(coordinator.settings.getApiKey(provider))
        binding.txtProviderDisclosure.text = provider.disclosure
    }

    private fun syncBackendToggle(backend: EngineBackend) {
        val id = if (backend == EngineBackend.BRAIN_WS) R.id.btnBackendBrain else R.id.btnBackendStandalone
        binding.toggleBackend.check(id)
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestMicAndNotifications() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        micPermissionLauncher.launch(perms.toTypedArray())
    }
}
