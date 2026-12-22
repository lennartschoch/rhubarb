package dev.jwise.rhubarb.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Footers captured from the real agents (Codex 0.167, OpenCode 2.0.21, Copilot CLI 1.0.91). */
class AgentProfilesTest {
    @Test fun codexDefaultAndPlan() {
        val idle = listOf(
            "› Ask Codex to do anything",
            "  GPT-6-Luna default · ~/Library/Caches/rexAndroid/agent-test",
            "  ← for agents · ? for shortcuts                       ⚠ 1 warning · f2 to view",
        )
        AgentProfiles.codex.read(idle).let {
            assertEquals("default", it.mode)
            assertEquals("GPT-6-Luna default", it.model)
            assertFalse(it.working)
        }
        val plan = listOf(
            "› /",
            "  GPT-6-Luna medium · ~/Library/Caches/rexAndroid/agent-test         Plan mode",
            "                                                       ⚠ 1 warning · f2 to view",
        )
        AgentProfiles.codex.read(plan).let {
            assertEquals("plan", it.mode)
            assertEquals("GPT-6-Luna medium", it.model)
        }
    }

    @Test fun openCodeBuildAndPlan() {
        val build = listOf(
            "   ┃  Ask anything… \"Fix a TODO in the codebase\"",
            "   ┃",
            "   ┃  Build · Qwen3.8 27B (local) LM Studio (local)",
            "   ╹▀▀▀▀▀▀▀▀▀▀▀▀▀▀▀▀▀▀▀▀",
            "   ~/Library/Caches/rexAndroid/agent-test    shift+tab agents  ctrl+p commands",
        )
        AgentProfiles.openCode.read(build).let {
            assertEquals("build", it.mode)
            assertEquals("Qwen3.8 27B (local) LM Studio (local)", it.model)
        }
        assertEquals("plan", AgentProfiles.openCode.read(build.map { it.replace("Build ·", "Plan ·") }).mode)
    }

    @Test fun copilotModes() {
        val footer = listOf(
            " v1.0.112 downloaded · next· ← open   · Interactive ·    · / commands · ? help",
            "  launch or /restart         sidebar    Manual Approval    · tab next tab",
            " GitHub Copilot • Auto",
        )
        AgentProfiles.copilot.read(footer).let {
            assertEquals("interactive", it.mode)
            assertEquals("Auto", it.model)
        }
        assertEquals("autopilot", AgentProfiles.copilot.read(footer.map { it.replace("Interactive", "Autopilot") }).mode)
    }

    @Test fun workingWhenEscInterrupts() {
        assertTrue(AgentProfiles.codex.read(listOf("• Working (3s • esc to interrupt)", "  GPT-6-Luna default · ~/x")).working)
    }

    @Test fun piFootersAndProfile() {
        val wide = listOf(
            "~/workspace/rhubarb (main)",
            "0.0%/1.0M (auto)                                                   (inference-server) osmos35b • low",
        )
        AgentProfiles.pi.read(wide).let {
            assertEquals("inference-server", it.provider)
            assertEquals("osmos35b", it.model)
            assertEquals("low", it.effort)
            assertEquals("0.0%/1.0M", it.contextUsage)
            assertFalse(it.working)
        }

        val thinkingOff = listOf(
            "~/workspace/rhubarb (main)",
            "12.4%/256K (auto)                                          (inference-server) osmos35b • thinking off",
        )
        AgentProfiles.pi.read(thinkingOff).let {
            assertEquals("inference-server", it.provider)
            assertEquals("osmos35b", it.model)
            assertEquals("off", it.effort)
            assertEquals("12.4%/256K", it.contextUsage)
        }

        val noReasoning = listOf(
            "~/workspace/rhubarb (main)",
            "0.0%/33k (auto)                                                       (inference-server) gemma-4-e4b",
        )
        AgentProfiles.pi.read(noReasoning).let {
            assertEquals("inference-server", it.provider)
            assertEquals("gemma-4-e4b", it.model)
            assertNull(it.effort)
            assertEquals("0.0%/33k", it.contextUsage)
        }

        val narrow = listOf(
            "~/workspace/rhubarb (main)",
            "0.0%/1.0M (auto)                osmos35b • high",
        )
        AgentProfiles.pi.read(narrow).let {
            assertNull(it.provider)
            assertEquals("osmos35b", it.model)
            assertEquals("high", it.effort)
        }

        val routed = listOf(
            "~/workspace/rhubarb (main)",
            "5.1%/1M (auto)                             (openrouter) auto → claude-opus-5-5 • xhigh",
        )
        AgentProfiles.pi.read(routed).let {
            assertEquals("openrouter", it.provider)
            assertEquals("auto", it.model)
            assertEquals("xhigh", it.effort)
        }

        val truncatedPhone = listOf(
            "/tmp/pi-ui-e2e-v2 • Architecture Brainstorm",
            "↑1.2k ↓320 $0.004 0.2%/1.0M (auto)  deepseek-v4-pro •",
        )
        AgentProfiles.pi.read(truncatedPhone).let {
            assertNull(it.provider)
            assertEquals("deepseek-v4-pro", it.model)
            assertNull(it.effort)
            assertEquals("0.2%/1.0M", it.contextUsage)
        }

        val truncatedMidWord = listOf(
            "/tmp/pi-ui-e2e-v2 • Architecture Brainstorm",
            "↑1.2k ↓320 $0.004 0.2%/1.0M (auto)  deepseek-v4-pro • hi",
        )
        AgentProfiles.pi.read(truncatedMidWord).let {
            assertEquals("deepseek-v4-pro", it.model)
            assertNull(it.effort)
        }

        assertNull(AgentProfiles.pi.modeKey)
        assertTrue(AgentProfiles.pi.pasteCommands)
        assertEquals("/thinking", AgentProfiles.pi.effortCommand)
        assertTrue("/tree" in AgentProfiles.pi.terminalCommands)
        assertTrue("/resume" in AgentProfiles.pi.terminalCommands)
    }

    @Test fun profilesByProgramName() {
        for (n in listOf("Claude Code", "Antigravity", "Pi", "Codex", "OpenCode", "Copilot CLI", "Gemini CLI")) assertNotNull(n, AgentProfiles.forProgram(n))
        assertNull(AgentProfiles.forProgram("zsh"))
    }
}
