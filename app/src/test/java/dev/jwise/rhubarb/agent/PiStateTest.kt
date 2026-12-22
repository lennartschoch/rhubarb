package dev.jwise.rhubarb.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PiStateTest {
    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject

    private val sampleConfigJson = """
        {
          "models": [
            {
              "provider": "inference-server",
              "id": "osmos35b",
              "name": "Osmos 35B",
              "context_window": "1.0M",
              "max_output": "131.1K",
              "reasoning": true,
              "images": true,
              "thinking_levels": ["off", "minimal", "low", "medium", "high", "xhigh", "max"]
            },
            {
              "provider": "inference-server",
              "id": "gemma-4-e4b",
              "name": "Gemma 4 E4B",
              "context_window": "32.8K",
              "max_output": "4.1K",
              "reasoning": false,
              "images": false,
              "thinking_levels": ["off"]
            },
            {
              "provider": "deepseek",
              "id": "deepseek-v4-pro",
              "name": "DeepSeek V4 Pro",
              "context_window": "1M",
              "max_output": "384K",
              "reasoning": true,
              "images": false,
              "thinking_levels": ["off", "high", "max"]
            },
            {
              "provider": "melious",
              "id": "deepseek-v4.1-flash",
              "name": "DeepSeek V4.1 Flash (Melious)",
              "context_window": "1.0M",
              "max_output": "16.4K",
              "reasoning": true,
              "images": true,
              "thinking_levels": ["off", "minimal", "low", "medium", "high"]
            },
            {
              "provider": "inference-server",
              "id": "deepseek-v4.1-flash",
              "name": "DeepSeek V4.1 Flash (local)",
              "context_window": "1.0M",
              "max_output": "262.1K",
              "reasoning": true,
              "images": false,
              "thinking_levels": ["off", "minimal", "low", "medium", "high", "xhigh", "max"]
            }
          ],
          "settings": {
            "default_provider": "inference-server",
            "default_model": "osmos35b",
            "default_thinking_level": "low",
            "auto_compact": true,
            "steering_mode": "one-at-a-time",
            "follow_up_mode": "all",
            "hide_thinking_block": true,
            "cache_warming": "streaming",
            "transport": "websocket",
            "auto_resize_images": true,
            "block_images": false,
            "enable_skill_commands": true,
            "default_project_trust": "always",
            "double_escape_action": "fork",
            "tree_filter_mode": "no-tools",
            "show_terminal_progress": true,
            "quiet_startup": "header"
          },
          "scoped_models": ["inference-server/*", "deepseek/deepseek-v4-pro:high"],
          "current_provider": "deepseek",
          "current_model": "deepseek-v4-pro",
          "current_thinking": "high",
          "session_name": "Pi UI work"
        }
    """.trimIndent()

    @Test fun parsesPiConfigJson() {
        val cfg = PiConfig.fromJson(obj(sampleConfigJson))
        assertNotNull(cfg)
        cfg!!
        assertEquals(5, cfg.models.size)
        assertEquals("inference-server", cfg.settings.defaultProvider)
        assertEquals("osmos35b", cfg.settings.defaultModel)
        assertEquals("low", cfg.settings.defaultThinkingLevel)
        assertEquals("all", cfg.settings.followUpMode)
        assertTrue(cfg.settings.hideThinkingBlock)
        assertEquals("streaming", cfg.settings.cacheWarming)
        assertEquals("websocket", cfg.settings.transport)
        assertEquals("always", cfg.settings.defaultProjectTrust)
        assertEquals("fork", cfg.settings.doubleEscapeAction)
        assertEquals("no-tools", cfg.settings.treeFilterMode)
        assertTrue(cfg.settings.showTerminalProgress)
        assertEquals("header", cfg.settings.quietStartup)
        assertEquals("Pi UI work", cfg.sessionName)
        assertEquals(listOf("off", "high", "max"), cfg.models[2].thinkingLevels)
    }

    @Test fun resolvesEffectiveStateWithPrecedenceAndPerModelThinkingLevels() {
        val cfg = PiConfig.fromJson(obj(sampleConfigJson))!!

        // Live footer overrides sidecar/config and selects exact model thinking levels
        val live = PiEffectiveState.resolve(
            screen = ClaudeScreen(provider = "deepseek", model = "deepseek-v4-pro", effort = "max", contextUsage = "12.4%/1M"),
            meta = SidecarMeta(model = "inference-server/osmos35b", effort = "low"),
            config = cfg,
        )
        assertEquals("deepseek", live.provider)
        assertEquals("deepseek-v4-pro", live.modelId)
        assertEquals("max", live.thinkingLevel)
        assertEquals("12.4%/1M", live.contextUsage)
        assertEquals(listOf("off", "high", "max"), live.availableThinkingLevels)

        // Narrow footer without provider resolves provider from sidecar metadata
        val narrow = PiEffectiveState.resolve(
            screen = ClaudeScreen(provider = null, model = "deepseek-v4.1-flash", effort = "medium"),
            meta = SidecarMeta(model = "melious/deepseek-v4.1-flash", effort = "medium"),
            config = cfg,
        )
        assertEquals("melious", narrow.provider)
        assertEquals("deepseek-v4.1-flash", narrow.modelId)
        assertEquals(listOf("off", "minimal", "low", "medium", "high"), narrow.availableThinkingLevels)

        // Optimistic model selection takes immediate precedence & restricts thinking levels for non-reasoning models
        val optimistic = PiEffectiveState.resolve(
            screen = ClaudeScreen(provider = "inference-server", model = "osmos35b", effort = "low"),
            meta = SidecarMeta(),
            config = cfg,
            optimisticModel = "inference-server" to "gemma-4-e4b",
            optimisticThinking = "off",
        )
        assertEquals("gemma-4-e4b", optimistic.modelId)
        assertEquals("off", optimistic.thinkingLevel)
        assertEquals(listOf("off"), optimistic.availableThinkingLevels)
        assertFalse(optimistic.activeModel!!.reasoning)
    }

    @Test fun filtersSortsAndMatchesScopedModels() {
        val cfg = PiConfig.fromJson(obj(sampleConfigJson))!!

        val providers = PiModelFilter.orderedProviders(
            models = cfg.models,
            activeProvider = "melious",
            defaultProvider = "inference-server",
        )
        assertEquals(listOf("melious", "inference-server", "deepseek"), providers)

        val sorted = PiModelFilter.filterAndSort(
            models = cfg.models,
            query = "",
            providerFilter = null,
            scopedOnly = false,
            scopedPatterns = cfg.scopedModels,
            activeProvider = "melious",
            activeModelId = "deepseek-v4.1-flash",
            defaultProvider = "inference-server",
            defaultModelId = "osmos35b",
        )
        // Active first, default second
        assertEquals("melious/deepseek-v4.1-flash", sorted[0].key)
        assertEquals("inference-server/osmos35b", sorted[1].key)

        // Scoped filter matches glob + thinking-suffixed pattern
        val scoped = PiModelFilter.filterAndSort(
            models = cfg.models,
            query = "",
            providerFilter = null,
            scopedOnly = true,
            scopedPatterns = cfg.scopedModels,
            activeProvider = null,
            activeModelId = null,
            defaultProvider = "inference-server",
            defaultModelId = "osmos35b",
        )
        assertEquals(4, scoped.size)
        assertTrue(scoped.none { it.provider == "melious" })
        assertTrue(scoped.any { it.key == "deepseek/deepseek-v4-pro" })

        // Multi-token search across provider + model id + name
        val searched = PiModelFilter.filterAndSort(
            models = cfg.models,
            query = "melious flash",
            providerFilter = null,
            scopedOnly = false,
            scopedPatterns = emptyList(),
            activeProvider = null,
            activeModelId = null,
            defaultProvider = null,
            defaultModelId = null,
        )
        assertEquals(listOf("melious/deepseek-v4.1-flash"), searched.map { it.key })

        // Searching "default" finds the configured default model
        val defSearch = PiModelFilter.filterAndSort(
            models = cfg.models,
            query = "default",
            providerFilter = null,
            scopedOnly = false,
            scopedPatterns = emptyList(),
            activeProvider = null,
            activeModelId = null,
            defaultProvider = "inference-server",
            defaultModelId = "osmos35b",
        )
        assertEquals(listOf("inference-server/osmos35b"), defSearch.map { it.key })
    }

    @Test fun splitProviderModelHandlesBareAndQualifiedIds() {
        assertEquals("melious" to "kimi-k3", PiEffectiveState.splitProviderModel("melious/kimi-k3"))
        assertEquals(null to "osmos35b", PiEffectiveState.splitProviderModel("osmos35b"))
        assertEquals(null to null, PiEffectiveState.splitProviderModel("  "))
        assertNull(PiEffectiveState.splitProviderModel(null).second)
    }

    @Test fun parsesSessionStatsRecentSessionsCommandsAndModelOverrides() {
        val rich = obj(
            """
            {
              "models": [],
              "settings": {
                "default_thinking_level": "low",
                "model_thinking_levels": { "deepseek/deepseek-v4-pro": "max" }
              },
              "session_stats": {
                "session_id": "abc12345",
                "total_messages": 12,
                "user_messages": 6,
                "assistant_messages": 6,
                "tool_calls": 9,
                "compactions": 1,
                "input_tokens": 5000,
                "output_tokens": 1200,
                "cache_read_tokens": 15000,
                "cache_write_tokens": 0,
                "total_tokens": 21200,
                "cache_hit_percent": 75.0,
                "cost_usd": 0.042
              },
              "recent_sessions": [
                {
                  "id": "abc12345",
                  "path": "/tmp/a'b.jsonl",
                  "name": "UI Polish",
                  "preview": "Add session tab",
                  "model": "inference-server/osmos35b",
                  "message_count": 12,
                  "updated_at_ms": 1700000000000,
                  "is_current": true
                }
              ],
              "commands": [
                {
                  "command": "/council",
                  "kind": "prompt",
                  "description": "Run a bounded council of advisors",
                  "argument_hint": "<question>",
                  "source": "pi-subagents"
                },
                {
                  "command": "/skill:android",
                  "kind": "skill",
                  "description": "Drive Android emulator",
                  "source": "user"
                },
                {
                  "command": "/copy",
                  "kind": "builtin",
                  "description": "Copy last reply",
                  "source": "pi"
                }
              ]
            }
            """.trimIndent(),
        )
        val cfg = PiConfig.fromJson(rich)!!
        assertEquals("max", cfg.settings.modelThinkingLevels["deepseek/deepseek-v4-pro"])

        val stats = cfg.sessionStats!!
        assertEquals(12, stats.totalMessages)
        assertEquals(9, stats.toolCalls)
        assertEquals("21k", PiSessionStats.formatTokens(stats.totalTokens))
        assertEquals("5.0k", PiSessionStats.formatTokens(stats.inputTokens))
        assertEquals("1.2M", PiSessionStats.formatTokens(1_200_000L))
        assertEquals(75.0, stats.cacheHitPercent!!, 0.01)

        assertEquals(1, cfg.recentSessions.size)
        assertEquals("UI Polish", cfg.recentSessions[0].displayTitle)
        assertEquals("'/tmp/a'\\''b.jsonl'", PiCommandFilter.shellQuote(cfg.recentSessions[0].path))

        assertTrue(cfg.commands[0].prefersComposer)
        assertTrue(cfg.commands[1].prefersComposer)
        assertFalse(cfg.commands[2].prefersComposer)

        assertEquals(
            listOf("/council"),
            PiCommandFilter.filter(cfg.commands, "advisor", "prompt").map { it.command },
        )
        assertEquals(
            listOf("/skill:android"),
            PiCommandFilter.filter(cfg.commands, "emulator", null).map { it.command },
        )
    }
}
