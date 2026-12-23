package run.freefall.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import run.freefall.android.protocol.AgentMode
import run.freefall.android.protocol.CommandLineParser
import run.freefall.android.protocol.ParsedCommand
import run.freefall.android.protocol.SafetyPolicy

class CommandLineParserTest {
    @Test
    fun parsesCoreFreefallAndAndroidCommands() {
        assertEquals(
            ParsedCommand.Click(640, 360, "left", 1),
            CommandLineParser.parse("click 640 360").getOrThrow()
        )
        assertEquals(
            ParsedCommand.Click(100, 200, "left", 1),
            CommandLineParser.parse("tap 100, 200").getOrThrow()
        )
        assertEquals(
            ParsedCommand.Drag(10, 20, 300, 400),
            CommandLineParser.parse("swipe 10 20 300 400").getOrThrow()
        )
        assertEquals(
            ParsedCommand.PressElement(3),
            CommandLineParser.parse("press #3").getOrThrow()
        )
        assertEquals(
            ParsedCommand.TypeElement(2, "hello world"),
            CommandLineParser.parse("type #2 \"hello world\"").getOrThrow()
        )
        assertEquals(
            ParsedCommand.OpenApp("Settings"),
            CommandLineParser.parse("open \"Settings\"").getOrThrow()
        )
        assertEquals(
            ParsedCommand.SystemAction("back"),
            CommandLineParser.parse("back").getOrThrow()
        )
        assertTrue(CommandLineParser.parse("say done").getOrThrow() is ParsedCommand.NoInput)
    }

    @Test
    fun safetyPolicyEnforcesModesAndConfirmation() {
        val click = ParsedCommand.Click(50, 50)
        val axPress = ParsedCommand.PressElement(4)

        assertEquals(SafetyPolicy.Verdict.DRY_RUN, SafetyPolicy.evaluate(AgentMode.DRY_RUN, click, "click 50 50", false))
        assertEquals(SafetyPolicy.Verdict.REFUSE_GUIDE, SafetyPolicy.evaluate(AgentMode.GUIDE, axPress, "press #4", false))
        assertEquals(
            SafetyPolicy.Verdict.REFUSE_BACKGROUND_COORDS,
            SafetyPolicy.evaluate(AgentMode.BACKGROUND, click, "click 50 50", false)
        )
        assertEquals(
            SafetyPolicy.Verdict.ALLOW,
            SafetyPolicy.evaluate(AgentMode.BACKGROUND, axPress, "press #4", false, targetLabel = "Search")
        )
        assertEquals(
            SafetyPolicy.Verdict.NEEDS_CONFIRM,
            SafetyPolicy.evaluate(AgentMode.DRIVE, axPress, "press #4", false, targetLabel = "Delete account")
        )
        assertEquals(
            SafetyPolicy.Verdict.ALLOW,
            SafetyPolicy.evaluate(AgentMode.DRIVE, axPress, "press #4", true, targetLabel = "Delete account")
        )
    }
}
