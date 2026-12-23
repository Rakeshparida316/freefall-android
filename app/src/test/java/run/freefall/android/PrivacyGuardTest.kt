package run.freefall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import run.freefall.android.agent.OfflineAgent
import run.freefall.android.agent.PrivacyGuard
import run.freefall.android.protocol.AgentMode

class PrivacyGuardTest {
    @Test
    fun blocksFinancialPaymentAndPasswordManagerApps() {
        val blocked = listOf(
            "com.google.android.apps.nbu.paisa.user",
            "com.phonepe.app",
            "net.one97.paytm",
            "in.org.npci.upiapp",
            "com.sbi.lotusintouch",
            "com.x8bit.bitwarden",
            "com.google.android.apps.authenticator2",
            "com.example.mybanking"
        )
        blocked.forEach { pkg ->
            assertTrue("Expected $pkg to be blocked", PrivacyGuard.isBlockedPackage(pkg))
        }
    }

    @Test
    fun allowsBenignNonSensitiveApps() {
        val allowed = listOf(
            "com.android.settings",
            "com.android.display",
            "org.mozilla.firefox",
            "com.google.android.calculator"
        )
        allowed.forEach { pkg ->
            assertFalse("Expected $pkg to be allowed", PrivacyGuard.isBlockedPackage(pkg))
        }
    }

    @Test
    fun redactsSensitiveFinancialAndIdentityPatterns() {
        val raw = "OTP: 482910 UPI rakesh@okhdfcbank Card 4111 1111 1111 1234 PAN ABCDE1234F Aadhaar 1234 5678 9012"
        val redacted = PrivacyGuard.redact(raw)
        assertFalse(redacted.contains("482910"))
        assertFalse(redacted.contains("rakesh@okhdfcbank"))
        assertFalse(redacted.contains("4111"))
        assertFalse(redacted.contains("ABCDE1234F"))
        assertFalse(redacted.contains("1234 5678 9012"))
        assertTrue(redacted.contains("[REDACTED_CODE]"))
        assertTrue(redacted.contains("[REDACTED_UPI]"))
        assertTrue(redacted.contains("[REDACTED_CARD]"))
        assertTrue(redacted.contains("[REDACTED_PAN]"))
        assertTrue(redacted.contains("[REDACTED_ID]"))
    }

    @Test
    fun offlineAgentRefusesBlockedAppContext() {
        val agent = OfflineAgent()
        val plan = agent.plan(
            prompt = "scroll down",
            mode = AgentMode.DRIVE,
            screenWidth = 1080,
            screenHeight = 2400,
            frontmostApp = "Protected app",
            elements = emptyList(),
            blockedAppReason = "Protected financial or password app is open"
        )
        assertTrue(plan.commands.isEmpty())
        assertTrue(plan.say.contains("Blocked by Privacy Shield"))
        assertEquals(0, plan.highlights.size)
    }
}
