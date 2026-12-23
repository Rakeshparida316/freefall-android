package run.freefall.android.agent

import run.freefall.android.protocol.AXElement
import run.freefall.android.protocol.AgentMode
import run.freefall.android.protocol.InkShape
import run.freefall.android.protocol.WireCommand

data class AgentPlan(
    val say: String,
    val commands: List<WireCommand>,
    val highlights: List<InkShape> = emptyList()
)

/**
 * 100% offline, on-device planner.
 * Contains zero HTTP clients, zero WebSocket code, zero API keys, and zero screenshot capture.
 */
class OfflineAgent {

    fun plan(
        prompt: String,
        mode: AgentMode,
        screenWidth: Int,
        screenHeight: Int,
        frontmostApp: String?,
        elements: List<AXElement>,
        blockedAppReason: String? = null
    ): AgentPlan {
        if (blockedAppReason != null) {
            return AgentPlan(
                say = "Blocked by Privacy Shield: $blockedAppReason. No data read or acted on.",
                commands = emptyList()
            )
        }

        val safePrompt = PrivacyGuard.redact(prompt).trim()
        val lower = safePrompt.lowercase()
        val cx = screenWidth / 2
        val cy = screenHeight / 2

        val matchingElement = findMatchingElement(lower, elements)

        val line: String
        val targetLabel: String
        val hl: InkShape?

        when {
            "scroll down" in lower || lower == "down" -> {
                line = "scroll $cx $cy 0 -550"
                targetLabel = "downward scroll"
                hl = InkShape("circle", x = cx.toFloat(), y = cy.toFloat(), radius = 42f, text = "scroll down", ttlMs = 2200L)
            }
            "scroll up" in lower || lower == "up" -> {
                line = "scroll $cx $cy 0 550"
                targetLabel = "upward scroll"
                hl = InkShape("circle", x = cx.toFloat(), y = cy.toFloat(), radius = 42f, text = "scroll up", ttlMs = 2200L)
            }
            lower == "back" || "go back" in lower -> {
                line = "back"
                targetLabel = "system back"
                hl = null
            }
            lower == "home" || "go home" in lower -> {
                line = "home"
                targetLabel = "system home"
                hl = null
            }
            "recents" in lower || "overview" in lower || "recent apps" in lower -> {
                line = "recents"
                targetLabel = "recent apps"
                hl = null
            }
            "notification" in lower -> {
                line = "notifications"
                targetLabel = "notifications shade"
                hl = null
            }
            lower.startsWith("open ") || lower.startsWith("launch ") -> {
                val app = safePrompt.substringAfter(' ').trim().trim('"', '\'')
                if (PrivacyGuard.isBlockedPackage(app)) {
                    return AgentPlan(
                        say = "Blocked by Privacy Shield: refusing to automate financial or password app \"$app\".",
                        commands = emptyList()
                    )
                }
                line = "open \"$app\""
                targetLabel = app
                hl = null
            }
            matchingElement != null && (lower.startsWith("tap ") || lower.startsWith("click ") || lower.startsWith("press ")) -> {
                line = "press #${matchingElement.n}"
                targetLabel = matchingElement.title ?: matchingElement.label ?: "#${matchingElement.n}"
                hl = highlightFor(matchingElement, targetLabel)
            }
            matchingElement != null && lower.startsWith("find ") -> {
                val label = matchingElement.title ?: matchingElement.label ?: "#${matchingElement.n}"
                return AgentPlan(
                    say = "Found \"$label\" (#${matchingElement.n}) on screen. Highlighted locally.",
                    commands = emptyList(),
                    highlights = listOf(highlightFor(matchingElement, label))
                )
            }
            matchingElement != null -> {
                line = if (mode == AgentMode.BACKGROUND) "press #${matchingElement.n}" else "click ${matchingElement.centerX} ${matchingElement.centerY}"
                targetLabel = matchingElement.title ?: matchingElement.label ?: "#${matchingElement.n}"
                hl = highlightFor(matchingElement, targetLabel)
            }
            else -> {
                val hint = if (elements.isEmpty()) "Turn on Accessibility to inspect non-sensitive apps." else "Try: scroll down, back, home, open Settings, or tap <button name>."
                return AgentPlan(
                    say = "Offline mode: no matching control for \"$safePrompt\". $hint",
                    commands = emptyList()
                )
            }
        }

        val appSuffix = frontmostApp?.let { " in $it" }.orEmpty()
        val verb = when (mode) {
            AgentMode.DRY_RUN -> "Planned (dry-run)"
            AgentMode.GUIDE -> "Highlighted (guide)"
            AgentMode.BACKGROUND, AgentMode.DRIVE -> "Ready"
        }
        return AgentPlan(
            say = "$verb: `$line` ($targetLabel)$appSuffix. 100% offline.",
            commands = listOf(
                WireCommand(
                    cmdId = "loc_1",
                    line = line,
                    mode = mode,
                    targetX = matchingElement?.centerX ?: cx,
                    targetY = matchingElement?.centerY ?: cy,
                    elementN = matchingElement?.n
                )
            ),
            highlights = listOfNotNull(hl)
        )
    }

    private fun findMatchingElement(lowerPrompt: String, elements: List<AXElement>): AXElement? {
        val query = lowerPrompt
            .removePrefix("tap ").removePrefix("click ").removePrefix("press ").removePrefix("find ")
            .trim()
        if (query.isEmpty()) return null
        val safe = elements.filter { !it.isPassword && it.enabled }
        return safe.firstOrNull { el ->
            val names = listOfNotNull(el.title, el.label, el.placeholder).map { it.lowercase() }
            names.any { it == query }
        } ?: safe.firstOrNull { el ->
            val names = listOfNotNull(el.title, el.label, el.placeholder).map { it.lowercase() }
            names.any { it.contains(query) || (it.length >= 3 && query.contains(it)) }
        }
    }

    private fun highlightFor(el: AXElement, label: String): InkShape = InkShape(
        shape = "rect",
        x = el.x.toFloat(),
        y = el.y.toFloat(),
        w = el.w.toFloat(),
        h = el.h.toFloat(),
        text = PrivacyGuard.redact(label).take(24),
        colorHex = "#4285FF",
        ttlMs = 2800L
    )
}
