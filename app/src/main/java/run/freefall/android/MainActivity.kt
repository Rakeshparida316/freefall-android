package run.freefall.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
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
import run.freefall.android.services.FreefallAccessibilityService
import run.freefall.android.services.OverlayHudService
import run.freefall.android.ui.ActivityLogAdapter

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var logAdapter: ActivityLogAdapter
    private val coordinator get() = (application as FreefallApp).coordinator

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refreshReadiness() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Prevent screenshots/screen recording of Freefall's own window
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupTabs()
        setupAgentControls()
        setupShieldControls()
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
            binding.tabShield.visibility = if (item.itemId == R.id.nav_shield) View.VISIBLE else View.GONE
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

    private fun setupShieldControls() {
        binding.switchSpeak.isChecked = coordinator.state.value.speakResponses
        binding.switchSpeak.setOnCheckedChangeListener { _, isChecked ->
            coordinator.setSpeakResponses(isChecked)
        }
        binding.btnRevokeAll.setOnClickListener {
            coordinator.resetAllData()
            Toast.makeText(this, "All local settings and logs cleared", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupActivityTab() {
        logAdapter = ActivityLogAdapter()
        binding.recyclerLogs.layoutManager = LinearLayoutManager(this)
        binding.recyclerLogs.adapter = logAdapter
        binding.btnClearLogs.setOnClickListener { coordinator.clearLogs() }
    }

    private fun observeState() {
        lifecycleScope.launch {
            combine(
                coordinator.state,
                FreefallAccessibilityService.connected,
                OverlayHudService.active
            ) { s, a11yOk, hudOk ->
                Triple(s, a11yOk, hudOk)
            }.collect { (s, a11yOk, hudOk) ->
                binding.txtHeaderSubtitle.text = "No Internet • Hardened • ${s.mode.label}"
                binding.txtAgentReply.text = s.lastSay
                binding.txtModeHint.text = s.mode.description

                binding.btnTalk.text = if (s.listening) "Listening... Stop" else "Offline Talk"
                binding.txtTranscript.visibility = if (s.partialTranscript.isNotBlank()) View.VISIBLE else View.GONE
                binding.txtTranscript.text = s.partialTranscript

                val confirm = s.pendingConfirm
                binding.cardConfirm.visibility = if (confirm != null) View.VISIBLE else View.GONE
                if (confirm != null) binding.txtConfirmSummary.text = confirm.request.summary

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
                updatePermButton(binding.btnPermOverlay, "Floating HUD", hudOk)
                val micOk = hasMicPermission()
                binding.btnPermMic.text = "Microphone (on-device voice only) — ${if (micOk) "Ready" else "Off"}"
                binding.btnPermMic.strokeColor = ContextCompat.getColorStateList(this@MainActivity, if (micOk) R.color.ff_ok else R.color.ff_border)

                logAdapter.submit(s.logs)
            }
        }
    }

    private fun refreshReadiness() {
        updatePermButton(binding.btnPermAccessibility, "Accessibility", FreefallAccessibilityService.connected.value)
        updatePermButton(binding.btnPermOverlay, "Floating HUD", OverlayHudService.active.value)
        val micOk = hasMicPermission()
        binding.btnPermMic.text = "Microphone (on-device voice only) — ${if (micOk) "Ready" else "Off"}"
        binding.btnPermMic.strokeColor = ContextCompat.getColorStateList(this, if (micOk) R.color.ff_ok else R.color.ff_border)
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
            .setMessage("Drive mode lets Freefall tap, swipe, and type inside non-sensitive apps only. Banking, UPI, wallet, and password-manager apps are always blocked, and sensitive actions still ask first.")
            .setPositiveButton("Allow Drive") { _, _ ->
                coordinator.setDriveConsent(true)
                coordinator.setMode(AgentMode.DRIVE)
            }
            .setNegativeButton("Stay in Dry-run") { _, _ ->
                binding.chipGroupMode.check(R.id.chipDryRun)
            }
            .show()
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
