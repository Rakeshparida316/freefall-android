package run.freefall.android.agent

/**
 * Hardened on-device privacy shield:
 * 1. Blocks Accessibility reading and actions inside financial, banking, UPI/payment,
 *    crypto/wallet, authenticator, and password-manager apps.
 * 2. Redacts sensitive patterns (card numbers, CVV/PIN, OTPs, UPI IDs, Aadhaar, PAN,
 *    SSN, API keys/tokens) from any text before it enters the local planner or log.
 */
object PrivacyGuard {

    private val BLOCKED_PACKAGE_EXACT = setOf(
        // Payments / UPI / Wallets (India & global)
        "com.google.android.apps.nbu.paisa.user", // Google Pay (India)
        "com.google.android.apps.walletnfcrel",   // Google Wallet
        "com.phonepe.app",                        // PhonePe
        "net.one97.paytm",                        // Paytm
        "in.org.npci.upiapp",                     // BHIM
        "com.dreamplug.androidapp",               // CRED
        "com.mobikwik_new",                       // MobiKwik
        "com.freecharge.android",                 // Freecharge
        "com.paypal.android.p2pmobile",           // PayPal
        "com.venmo",                              // Venmo
        "com.squareup.cash",                      // Cash App
        "com.razorpay.payments.app",              // Razorpay
        "com.amazon.mShop.android.shopping",      // Amazon (payment/account)
        // Major banks & brokerages
        "com.snapwork.hdfc",
        "com.csam.icici.bank.imobile",
        "com.sbi.lotusintouch",
        "com.sbi.SBIFreedomPlus",
        "com.axis.mobile",
        "com.msf.kbank.mobile",
        "com.chase.sig.android",
        "com.infonow.bofa",
        "com.wf.wellsfargomobile",
        "com.citi.citimobile",
        "com.revolut.revolut",
        "com.wise.android",
        "com.zerodha.kite3",
        "com.nextbillion.groww",
        "in.upstox.app",
        // Password managers & authenticators
        "com.x8bit.bitwarden",
        "com.onepassword.android",
        "com.agilebits.onepassword",
        "com.lastpass.lpandroid",
        "com.dashlane",
        "keepass2android.keepass2android",
        "com.kunzisoft.keepass.free",
        "proton.android.pass",
        "com.google.android.apps.authenticator2",
        "com.beemdevelopment.aegis",
        "com.authy.authy",
        "com.microsoft.azureauthenticator",
        "com.duosecurity.duomobile",
        // Crypto wallets
        "io.metamask",
        "com.wallet.crypto.trustapp",
        "org.toshi",
        "com.coinbase.android",
        "com.binance.dev"
    )

    private val BLOCKED_PACKAGE_KEYWORDS = listOf(
        "bank", "banking", "upi", "wallet", "pay", "payment", "finance",
        "loan", "credit", "debit", "broker", "trading", "crypto", "binance",
        "coinbase", "password", "keychain", "keepass", "bitwarden", "1password",
        "lastpass", "dashlane", "auth", "authenticator", "totp", "vault"
    )

    private val CARD_REGEX = Regex("\\b\\d(?:[ -]?\\d){12,18}\\b")
    private val AADHAAR_REGEX = Regex("\\b\\d{4}[ -]\\d{4}[ -]\\d{4}\\b")
    private val PAN_REGEX = Regex("\\b[A-Z]{5}\\d{4}[A-Z]\\b")
    private val SSN_REGEX = Regex("\\b\\d{3}-\\d{2}-\\d{4}\\b")
    private val UPI_REGEX = Regex("\\b[a-zA-Z0-9._-]{2,64}@(?:upi|ybl|ibl|axl|okhdfcbank|okaxis|okicici|oksbi|paytm|apl|sbi|icici|hdfcbank|kotak|fbl|indus|federal|pnb|bob|axisbank)\\b", RegexOption.IGNORE_CASE)
    private val OTP_REGEX = Regex("(?i)\\b(?:otp|one[- ]time(?:\\s+password)?|verification\\s+code|passcode|pin|cvv|cvc)\\s*[:#=-]?\\s*\\d{3,8}\\b")
    private val SECRET_TOKEN_REGEX = Regex("\\b(?:sk-[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{20,}|ghp_[A-Za-z0-9]{20,}|Bearer\\s+[A-Za-z0-9._-]{16,})\\b")

    fun isBlockedPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase() ?: return false
        if (pkg.isEmpty()) return false
        if (pkg in BLOCKED_PACKAGE_EXACT.map { it.lowercase() }) return true
        // Split package segments so benign words like "display" don't false-match "pay"
        val segments = pkg.split('.', '_', '-')
        return segments.any { seg ->
            BLOCKED_PACKAGE_KEYWORDS.any { kw -> seg == kw || (kw.length >= 5 && seg.contains(kw)) }
        }
    }

    fun containsSensitiveText(input: String?): Boolean {
        if (input.isNullOrBlank()) return false
        return CARD_REGEX.containsMatchIn(input) ||
            AADHAAR_REGEX.containsMatchIn(input) ||
            PAN_REGEX.containsMatchIn(input) ||
            SSN_REGEX.containsMatchIn(input) ||
            UPI_REGEX.containsMatchIn(input) ||
            OTP_REGEX.containsMatchIn(input) ||
            SECRET_TOKEN_REGEX.containsMatchIn(input)
    }

    fun redact(input: String?): String {
        if (input.isNullOrBlank()) return ""
        return input
            .replace(SECRET_TOKEN_REGEX, "[REDACTED_SECRET]")
            .replace(OTP_REGEX, "[REDACTED_CODE]")
            .replace(UPI_REGEX, "[REDACTED_UPI]")
            .replace(CARD_REGEX, "[REDACTED_CARD]")
            .replace(AADHAAR_REGEX, "[REDACTED_ID]")
            .replace(PAN_REGEX, "[REDACTED_PAN]")
            .replace(SSN_REGEX, "[REDACTED_SSN]")
    }
}
