package run.freefall.android.protocol

import kotlin.math.roundToInt

/**
 * Parser for Freefall command lines (`protocol/freefall-protocol.v1.json` & `clients/core/src/lines.rs`)
 * plus Android-friendly aliases (`tap`, `swipe`, `back`, `home`, `recents`).
 */
sealed class ParsedCommand {
    open val postsInput: Boolean = true
    open val isElementAction: Boolean = false

    data class Move(val x: Int, val y: Int) : ParsedCommand()
    data class Click(val x: Int, val y: Int, val button: String = "left", val count: Int = 1) : ParsedCommand()
    data class DoubleClick(val x: Int, val y: Int) : ParsedCommand()
    data class Drag(val x1: Int, val y1: Int, val x2: Int, val y2: Int) : ParsedCommand()
    data class Scroll(val x: Int, val y: Int, val dx: Int, val dy: Int) : ParsedCommand()
    data class TypeText(val text: String) : ParsedCommand()
    data class PressKeys(val keys: List<String>) : ParsedCommand()
    data class Wait(val ms: Long) : ParsedCommand() {
        override val postsInput: Boolean = false
    }
    data class PressElement(val n: Int) : ParsedCommand() {
        override val isElementAction: Boolean = true
    }
    data class TypeElement(val n: Int, val text: String) : ParsedCommand() {
        override val isElementAction: Boolean = true
    }
    data class FocusElement(val n: Int) : ParsedCommand() {
        override val isElementAction: Boolean = true
    }
    data class OpenApp(val target: String) : ParsedCommand()
    data class SystemAction(val action: String) : ParsedCommand()
    data class NoInput(val verb: String, val rest: String) : ParsedCommand() {
        override val postsInput: Boolean = false
    }
}

object CommandLineParser {
    const val MAX_TYPE_CHARS = 2_000
    const val MAX_WAIT_MS = 10_000L

    private val NO_INPUT_VERBS = setOf("say", "done", "note", "task", "inspect", "point")
    private val ANDROID_GLOBAL_KEYS = mapOf(
        "back" to "back",
        "escape" to "back",
        "esc" to "back",
        "home" to "home",
        "recents" to "recents",
        "overview" to "recents",
        "notifications" to "notifications"
    )

    fun parse(rawLine: String): Result<ParsedCommand> {
        val trimmed = rawLine.trim().removePrefix("- ").removePrefix("* ").trim('`').trim()
        if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("empty command"))

        val firstSpace = trimmed.indexOfFirst { it.isWhitespace() || it == '(' }
        val verbRaw = if (firstSpace == -1) trimmed else trimmed.substring(0, firstSpace)
        val verb = verbRaw.lowercase()
        val tail = if (firstSpace == -1) "" else trimmed.substring(firstSpace).trim()
            .let { if (it.startsWith("(") && it.endsWith(")")) it.substring(1, it.length - 1).trim() else it }

        return runCatching {
            when (verb) {
                in NO_INPUT_VERBS -> ParsedCommand.NoInput(verb, tail)
                "back", "home", "recents", "overview", "notifications" ->
                    ParsedCommand.SystemAction(ANDROID_GLOBAL_KEYS[verb] ?: verb)
                "wait", "sleep" -> {
                    val ms = parseNumber(tokens(tail).firstOrNull())?.toLong()
                        ?: throw IllegalArgumentException("wait requires milliseconds")
                    ParsedCommand.Wait(ms.coerceIn(0L, MAX_WAIT_MS))
                }
                "move" -> {
                    val t = tokens(tail)
                    require(t.size >= 2) { "move requires X Y" }
                    ParsedCommand.Move(reqInt(t[0]), reqInt(t[1]))
                }
                "click", "tap" -> {
                    val t = tokens(tail)
                    require(t.size >= 2) { "$verb requires X Y" }
                    val x = reqInt(t[0])
                    val y = reqInt(t[1])
                    var button = "left"
                    var count = 1
                    for (extra in t.drop(2)) {
                        val low = extra.lowercase()
                        when {
                            low in setOf("left", "right", "middle") -> button = low
                            low.startsWith("x") && low.drop(1).all { it.isDigit() } ->
                                count = low.drop(1).toInt().coerceIn(1, 3)
                        }
                    }
                    ParsedCommand.Click(x, y, button, count)
                }
                "double", "double_click", "doubleclick" -> {
                    val t = tokens(tail)
                    require(t.size >= 2) { "double requires X Y" }
                    ParsedCommand.DoubleClick(reqInt(t[0]), reqInt(t[1]))
                }
                "drag", "swipe" -> {
                    val t = tokens(tail)
                    require(t.size >= 4) { "$verb requires X1 Y1 X2 Y2" }
                    ParsedCommand.Drag(reqInt(t[0]), reqInt(t[1]), reqInt(t[2]), reqInt(t[3]))
                }
                "scroll" -> {
                    val t = tokens(tail)
                    when {
                        t.size >= 4 -> ParsedCommand.Scroll(reqInt(t[0]), reqInt(t[1]), reqInt(t[2]), reqInt(t[3]))
                        t.size == 1 -> {
                            val dy = when (t[0].lowercase()) {
                                "down" -> -400
                                "up" -> 400
                                else -> reqInt(t[0])
                            }
                            ParsedCommand.Scroll(540, 1200, 0, dy)
                        }
                        t.size == 2 -> ParsedCommand.Scroll(540, 1200, reqInt(t[0]), reqInt(t[1]))
                        else -> throw IllegalArgumentException("scroll requires X Y DX DY")
                    }
                }
                "type" -> {
                    if (tail.startsWith("#")) {
                        val (n, rest) = parseElementId(tail)
                        val text = unquote(rest).take(MAX_TYPE_CHARS)
                        ParsedCommand.TypeElement(n, text)
                    } else {
                        val text = unquote(tail).take(MAX_TYPE_CHARS)
                        require(text.isNotEmpty()) { "type requires text" }
                        ParsedCommand.TypeText(text)
                    }
                }
                "press", "hotkey", "key" -> {
                    if (tail.startsWith("#")) {
                        val (n, _) = parseElementId(tail)
                        ParsedCommand.PressElement(n)
                    } else {
                        val keys = tail.split('+', ' ', ',')
                            .map { it.trim().lowercase() }
                            .filter { it.isNotEmpty() }
                        require(keys.isNotEmpty()) { "press requires a key or #N" }
                        if (keys.size == 1 && keys[0] in ANDROID_GLOBAL_KEYS) {
                            ParsedCommand.SystemAction(ANDROID_GLOBAL_KEYS[keys[0]]!!)
                        } else {
                            ParsedCommand.PressKeys(keys)
                        }
                    }
                }
                "focus" -> {
                    val (n, _) = parseElementId(tail)
                    ParsedCommand.FocusElement(n)
                }
                "open", "launch" -> {
                    val target = unquote(tail).take(200)
                    require(target.isNotEmpty()) { "open requires an app name or package" }
                    ParsedCommand.OpenApp(target)
                }
                else -> throw IllegalArgumentException("unsupported command: $verb")
            }
        }
    }

    private fun tokens(s: String): List<String> =
        s.split(Regex("[\\s,]+")).filter { it.isNotEmpty() }

    private fun parseNumber(token: String?): Double? {
        if (token.isNullOrBlank()) return null
        val normalized = token.trim()
        if (!normalized.matches(Regex("-?\\d+(\\.\\d+)?"))) return null
        return normalized.toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    private fun reqInt(token: String): Int =
        parseNumber(token)?.roundToInt() ?: throw IllegalArgumentException("invalid number: $token")

    private fun parseElementId(rest: String): Pair<Int, String> {
        require(rest.startsWith("#")) { "missing #N" }
        val digits = rest.drop(1).takeWhile { it.isDigit() }
        val n = digits.toIntOrNull() ?: throw IllegalArgumentException("bad element id")
        require(n in 1..100_000) { "element id out of range: $n" }
        val tail = rest.drop(1 + digits.length).trim()
        return n to tail
    }

    fun unquote(input: String): String {
        val s = input.trim()
        if (s.length < 2) return s
        val q = s[0]
        if ((q != '"' && q != '\'') || s.last() != q) return s
        val out = StringBuilder()
        var i = 1
        while (i < s.length - 1) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length - 1) {
                when (val next = s[i + 1]) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    '"', '\'', '\\' -> out.append(next)
                    else -> {
                        out.append('\\')
                        out.append(next)
                    }
                }
                i += 2
            } else {
                out.append(c)
                i += 1
            }
        }
        return out.toString()
    }
}

/**
 * Client-side safety gate matching Freefall's protocol rules:
 * - Dry-run plans without posting input.
 * - Guide never acts (refuses every input-posting command).
 * - Background only allows Accessibility element commands (#N) and system actions.
 * - High-risk actions trigger confirmation before execution.
 */
object SafetyPolicy {
    enum class Verdict { ALLOW, DRY_RUN, REFUSE_GUIDE, REFUSE_BACKGROUND_COORDS, NEEDS_CONFIRM }

    private val SENSITIVE_WORDS = listOf(
        "delete", "uninstall", "pay", "purchase", "buy", "checkout", "transfer",
        "send money", "factory reset", "erase", "remove account", "sign out"
    )

    fun evaluate(
        mode: AgentMode,
        cmd: ParsedCommand,
        rawLine: String,
        confirmed: Boolean,
        targetLabel: String? = null
    ): Verdict {
        if (!cmd.postsInput) return Verdict.ALLOW
        return when (mode) {
            AgentMode.DRY_RUN -> Verdict.DRY_RUN
            AgentMode.GUIDE -> Verdict.REFUSE_GUIDE
            AgentMode.BACKGROUND -> {
                if (!cmd.isElementAction && cmd !is ParsedCommand.OpenApp && cmd !is ParsedCommand.SystemAction) {
                    Verdict.REFUSE_BACKGROUND_COORDS
                } else if (!confirmed && isSensitive(cmd, rawLine, targetLabel)) {
                    Verdict.NEEDS_CONFIRM
                } else {
                    Verdict.ALLOW
                }
            }
            AgentMode.DRIVE -> {
                if (!confirmed && isSensitive(cmd, rawLine, targetLabel)) {
                    Verdict.NEEDS_CONFIRM
                } else {
                    Verdict.ALLOW
                }
            }
        }
    }

    fun isSensitive(cmd: ParsedCommand, rawLine: String, targetLabel: String?): Boolean {
        val combined = "${rawLine.lowercase()} ${targetLabel.orEmpty().lowercase()}"
        if (cmd is ParsedCommand.PressKeys && cmd.keys.any { it in setOf("enter", "return") }) {
            return true
        }
        return SENSITIVE_WORDS.any { combined.contains(it) }
    }
}
