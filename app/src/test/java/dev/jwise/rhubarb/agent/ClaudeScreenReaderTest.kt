package dev.jwise.rhubarb.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeScreenReaderTest {
    private fun screen(name: String): ClaudeScreen {
        val text = javaClass.classLoader!!.getResource("screens/$name.txt")!!.readText()
        return ClaudeScreenReader.read(text.lines())
    }

    @Test fun bashPermission() {
        val p = screen("claude-permission-bash").prompt!!
        assertEquals("Do you want to proceed?", p.question)
        assertTrue(p.permission)
        assertEquals(listOf(1, 2, 3, 4), p.options.map { it.number })
        assertEquals("Yes", p.options[0].label)
        assertTrue(p.options[0].selected)
        assertEquals("No", p.options[3].label)
        assertTrue(p.options[1].detail!!.contains("from this project"))
        assertTrue(p.context.any { it == "date > out.txt" })
        assertTrue(p.context.none { it.startsWith("Tip:") })
        assertEquals(4, p.answers.size)
    }

    @Test fun narrowBashPermission() {
        val p = screen("claude-permission-bash-narrow").prompt
        assertNotNull(p)
        assertEquals("Yes", p!!.options.first().label)
    }

    @Test fun writePermission() {
        val p = screen("claude-permission-write").prompt!!
        assertEquals("Do you want to create hello.txt?", p.question)
        assertEquals(listOf("Yes", "Yes, and switch to accept edits", "No"), p.options.map { it.label })
        assertTrue(p.options[1].detail!!.contains("auto-approve"))
        assertTrue(p.context.contains("hello.txt"))
    }

    @Test fun claudeQuestion() {
        val p = screen("claude-ask-colour").prompt!!
        assertEquals("Which of these three colours do you prefer?", p.question)
        assertFalse(p.permission)
        assertEquals(listOf("Red", "Green", "Blue", "Type something.", "Chat about this"), p.options.map { it.label })
        assertTrue(p.options[0].detail!!.startsWith("A bold, warm colour"))
        // Typing options take the terminal, so they're not buttons.
        assertEquals(listOf("Red", "Green", "Blue"), p.answers.map { it.label })
        assertTrue(p.context.contains("Colour"))
    }

    @Test fun multiSelectAndPreviewNeedTheTerminal() {
        assertNull(screen("claude-ask-multi").prompt)
        assertNull(screen("claude-ask-preview-phone").prompt)
    }

    @Test fun noMenuOnOrdinaryScreens() {
        for (n in listOf("claude-idle-manual", "claude-reply-bullets", "claude-working", "claude-after-no", "claude-streaming", "shell-yn"))
            assertNull(n, screen(n).prompt)
    }

    @Test fun modes() {
        assertEquals("manual", screen("claude-idle-manual").mode)
        assertEquals("auto", screen("claude-idle-auto").mode)
        assertEquals("plan", screen("claude-idle-plan").mode)
        assertEquals("accept edits", screen("claude-idle-accept-edits-narrow").mode)
    }

    @Test fun effortAndWorking() {
        assertEquals("high", screen("claude-effort-high").effort)
        assertEquals("medium", screen("claude-working").effort)
        assertTrue(screen("claude-working").working)
        assertFalse(screen("claude-idle-manual").working)
    }

    @Test fun effortBadgeWithAnyMeter() {
        val lines = listOf("                ◐ medium · /effort", "────────────", "❯ Try \"fix typecheck errors\"", "────────────",
            "  ⏸ manual mode on · ? for shortcuts")
        val s = ClaudeScreenReader.read(lines)
        assertEquals("medium", s.effort)
        assertEquals("manual", s.mode)
    }

    @Test fun codexApproval() {
        val text = javaClass.classLoader!!.getResource("screens/codex-approval.txt")!!.readText()
        val p = ClaudeScreenReader.readMenuOf(text.lines())!!
        assertEquals("Would you like to run the following command?", p.question)
        assertTrue(p.permission)
        assertEquals(listOf(1, 2, 3), p.options.map { it.number })
        assertEquals("Yes, proceed (y)", p.options[0].label)
        assertTrue(p.options[0].selected)
        assertTrue(p.options[2].label.startsWith("No, and tell Codex"))
        assertEquals(3, p.answers.size)
        assertTrue(p.context.any { it.startsWith("$ rex run") })
        // Codex's profile reads the same menu along with its mode and model.
        assertNotNull(AgentProfiles.codex.read(text.lines()).prompt)
    }

    @Test fun sameAsComparesQuestionAndOptions() {
        val a = screen("claude-permission-bash").prompt!!
        assertTrue(a.sameAs(a.copy(context = emptyList())))
        assertFalse(a.sameAs(screen("claude-permission-write").prompt!!))
    }

    @Test fun antigravityNarrowBashPermissionWithColumnZeroWrapping() {
        val lines = javaClass.classLoader!!.getResource("screens/agy-permission-bash-narrow.txt")!!.readText().lines()
        val s = AgentProfiles.antigravity.read(lines)
        val p = s.prompt!!
        assertEquals("Run this command?", p.question)
        assertTrue(p.permission)
        assertTrue(p.numbered)
        assertEquals(listOf(1, 2, 3, 4), p.options.map { it.number })
        assertEquals("Yes, run command", p.options[0].label)
        assertTrue(p.options[0].selected)
        assertEquals("Yes, and always allow in this conversation for commands that start with 'ls'", p.options[1].label)
        assertEquals("Yes, and always allow for commands that start with 'ls' (Persist to settings.json)", p.options[2].label)
        assertEquals("No, cancel", p.options[3].label)
        assertEquals("ls -la /tmp/does-not-matter-long-command-name", p.permissionSummary)
        assertEquals(4, p.answers.size)
        assertFalse("Prompting should not report working=true", s.working)
        assertEquals("default", s.mode)
        assertEquals("Gemini 4 Neon", s.model)
        assertEquals("high", s.effort)
    }

    @Test fun antigravityWideBashPermission() {
        val lines = javaClass.classLoader!!.getResource("screens/agy-permission-bash-wide.txt")!!.readText().lines()
        val s = AgentProfiles.antigravity.read(lines)
        val p = s.prompt!!
        assertEquals("Run this command?", p.question)
        assertTrue(p.permission)
        assertEquals("echo hi-from-probe", p.permissionSummary)
        assertEquals(listOf(1, 2, 3, 4), p.options.map { it.number })
        assertEquals("Yes, and always allow in this conversation for commands that start with 'echo'", p.options[1].label)
        assertEquals("Yes, and always allow for commands that start with 'echo' (Persist to settings.json)", p.options[2].label)
        assertEquals("accept-edits", s.mode)
    }

    @Test fun antigravityWrappedLastOption() {
        val lines = listOf(
            "Command",
            "────────────────────────────────────────────",
            "",
            "Requesting permission for:",
            "   rm -rf /tmp/foo",
            "",
            "Run this command?",
            "> 1. Yes, run command",
            "  2. No, cancel and tell Antigravity",
            "what to do differently",
            "",
            "  ↑/↓ Navigate · tab Amend",
            "esc to cancel           Gemini 4 Neon · high",
        )
        val p = ClaudeScreenReader.readMenuOf(lines)!!
        assertEquals(listOf(1, 2), p.options.map { it.number })
        assertEquals("No, cancel and tell Antigravity what to do differently", p.options[1].label)
    }

    @Test fun antigravityUnnumberedTrustPrompt() {
        val lines = javaClass.classLoader!!.getResource("screens/agy-trust-folder.txt")!!.readText().lines()
        val s = AgentProfiles.antigravity.read(lines)
        val p = s.prompt!!
        assertEquals("Do you trust the contents of this project?", p.question)
        assertTrue(p.permission)
        assertFalse(p.numbered)
        assertEquals(listOf("Yes, I trust this folder", "No, exit"), p.options.map { it.label })
        assertTrue(p.options[0].selected)
        assertFalse(p.options[1].selected)
    }

    @Test fun antigravityAskQuestionFiltersWriteInAndMatchesSidecar() {
        val lines = javaClass.classLoader!!.getResource("screens/agy-ask-question.txt")!!.readText().lines()
        val s = AgentProfiles.antigravity.read(lines)
        val p = s.prompt!!
        assertEquals("Question 1/1: Do you prefer Python or Rust?", p.question)
        assertFalse(p.permission)
        assertTrue(p.numbered)
        assertEquals(listOf("Python", "Rust", "Write-in..."), p.options.map { it.label })
        assertEquals(listOf("Python", "Rust"), p.answers.map { it.label })
        assertEquals("plan", s.mode)
        assertFalse(s.working)

        val sidecarPrompt = MenuPrompt(
            question = "Do you prefer Python or Rust?",
            context = emptyList(),
            options = listOf(
                MenuOption(1, "Python", null, true),
                MenuOption(2, "Rust", null, false),
            ),
        )
        assertTrue(p.matchesSidecar(sidecarPrompt))
    }

    @Test fun antigravityIdleAndWorkingHaveNoPrompt() {
        val idleLines = javaClass.classLoader!!.getResource("screens/agy-idle.txt")!!.readText().lines()
        val idle = AgentProfiles.antigravity.read(idleLines)
        assertNull(idle.prompt)
        assertFalse(idle.working)
        assertEquals("accept-edits", idle.mode)
        assertEquals("Gemini 4 Neon", idle.model)
        assertEquals("high", idle.effort)

        val workLines = javaClass.classLoader!!.getResource("screens/agy-working.txt")!!.readText().lines()
        val work = AgentProfiles.antigravity.read(workLines)
        assertNull(work.prompt)
        assertTrue(work.working)
        assertEquals("accept-edits", work.mode)
    }

    @Test fun piIdleNarrowAndWorkingFixtures() {
        val idleLines = javaClass.classLoader!!.getResource("screens/pi-idle.txt")!!.readText().lines()
        val idle = AgentProfiles.pi.read(idleLines)
        assertNull(idle.prompt)
        assertFalse(idle.working)
        assertEquals("inference-server", idle.provider)
        assertEquals("osmos35b", idle.model)
        assertEquals("low", idle.effort)
        assertEquals("0.0%/1.0M", idle.contextUsage)

        val narrowLines = javaClass.classLoader!!.getResource("screens/pi-idle-narrow.txt")!!.readText().lines()
        val narrow = AgentProfiles.pi.read(narrowLines)
        assertNull(narrow.prompt)
        assertFalse(narrow.working)
        assertNull(narrow.provider)
        assertEquals("osmos35b", narrow.model)
        assertEquals("low", narrow.effort)

        val workLines = javaClass.classLoader!!.getResource("screens/pi-working.txt")!!.readText().lines()
        val work = AgentProfiles.pi.read(workLines)
        assertNull(work.prompt)
        assertTrue(work.working)
        assertEquals("melious", work.provider)
        assertEquals("kimi-k3", work.model)
        assertEquals("high", work.effort)
    }

    @Test fun piTrustAndExtensionPromptsParseCleanly() {
        val trustLines = javaClass.classLoader!!.getResource("screens/pi-trust-folder.txt")!!.readText().lines()
        val trust = AgentProfiles.pi.read(trustLines)
        val tp = trust.prompt!!
        assertEquals("Trust project folder?", tp.question)
        assertTrue(tp.permission)
        assertFalse(tp.numbered)
        assertEquals(5, tp.options.size)
        assertEquals("Trust", tp.options[0].label)
        assertTrue(tp.options[0].selected)
        assertEquals("Do not trust (this session only)", tp.options[4].label)

        val extLines = javaClass.classLoader!!.getResource("screens/pi-extension-select.txt")!!.readText().lines()
        val ext = AgentProfiles.pi.read(extLines)
        val ep = ext.prompt!!
        assertEquals("Choose deployment target", ep.question)
        assertFalse(ep.permission)
        assertFalse(ep.numbered)
        assertEquals(listOf("Staging", "Production", "Cancel"), ep.options.map { it.label })
        assertTrue(ep.options[0].selected)
        assertEquals("osmos35b", ext.model)
        assertEquals("low", ext.effort)
    }

    @Test fun piSettingsAndModelOverlaysDoNotTriggerAnswerCard() {
        val settingsLines = javaClass.classLoader!!.getResource("screens/pi-settings-open.txt")!!.readText().lines()
        val settingsScreen = AgentProfiles.pi.read(settingsLines)
        assertNull("Settings overlay must not trigger AnswerCard", settingsScreen.prompt)
        assertEquals("osmos35b", settingsScreen.model)

        val modelLines = javaClass.classLoader!!.getResource("screens/pi-model-open.txt")!!.readText().lines()
        val modelScreen = AgentProfiles.pi.read(modelLines)
        assertNull("Model overlay must not trigger AnswerCard", modelScreen.prompt)
        assertEquals("osmos35b", modelScreen.model)
    }
}
