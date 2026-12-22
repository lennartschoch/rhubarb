package dev.jwise.rhubarb.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptTest {
    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject

    @Test
    fun consumesNormalizedNdjsonV1Stream() {
        val m = ChatModel()
        m.feed(obj("""{"v":1,"seq":1,"type":"hello","agent":"antigravity","session_id":"conv-1","cwd":"/repo","title":"Demo"}"""))
        m.feed(obj("""{"v":1,"seq":2,"type":"status","state":"working","model":"gemini-4-neon-xhigh"}"""))
        m.feed(obj("""{"v":1,"seq":3,"type":"message","id":"u1","role":"user","text":"Fix SSH"}"""))
        m.feed(obj("""{"v":1,"seq":4,"type":"thinking","id":"th1","text":"Checking JSch Bouncy Castle config."}"""))
        m.feed(obj("""{"v":1,"seq":5,"type":"tool_call","id":"tc1","name":"run_command","kind":"command","summary":"cargo test"}"""))
        m.feed(obj("""{"v":1,"seq":6,"type":"tool_call","id":"tc2","name":"read_file","kind":"read","summary":"Read SshTunnel.kt"}"""))
        m.feed(obj("""{"v":1,"seq":7,"type":"tool_result","id":"tr1","call_id":"tc1","output":"ok","is_error":false}"""))
        m.feed(obj("""{"v":1,"seq":8,"type":"tool_result","id":"tr2","call_id":"tc2","output":"file missing","is_error":true}"""))
        m.feed(obj("""{"v":1,"seq":9,"type":"message","id":"a1","role":"assistant","text":"Fixed!"}"""))
        m.feed(obj("""{"v":1,"seq":10,"type":"message","id":"e1","role":"error","text":"Rate limit"}"""))
        m.feed(obj("""{"v":1,"seq":11,"type":"prompt","id":"pr1","active":true,"kind":"question","question":"Continue?","options":[{"key":"1","label":"Yes"},{"key":"2","label":"No"}]}"""))
        m.feed(obj("""{"v":1,"seq":12,"type":"unknown_future_event","foo":"bar"}"""))
        m.feed(obj("""{"v":1,"seq":13,"type":"backlog_end"}"""))

        assertTrue(m.backlogComplete)
        assertEquals("antigravity", m.meta.agent)
        assertEquals("gemini-4-neon-xhigh", m.meta.model)
        assertNotNull(m.activePrompt)
        assertEquals("Continue?", m.activePrompt?.question)
        assertEquals(2, m.activePrompt?.options?.size)

        val items = m.items()
        assertEquals(5, items.size)
        assertEquals(ChatItem.User("u1", "Fix SSH", 0), items[0])
        assertEquals(ChatItem.Thinking("th1", "Checking JSch Bouncy Castle config."), items[1])
        val tools = items[2] as ChatItem.Tools
        assertEquals("Ran 1 command, read 1 file", toolsTitle(tools.calls))
        assertEquals("ok", tools.calls[0].result)
        assertFalse(tools.calls[0].error)
        assertEquals("file missing", tools.calls[1].result)
        assertTrue(tools.calls[1].error)
        assertEquals(ChatItem.Assistant("a1", "Fixed!"), items[3])
        assertEquals(ChatItem.Error("e1", "Rate limit"), items[4])

        // Duplicate IDs are ignored idempotently
        assertFalse(m.feed(obj("""{"v":1,"seq":14,"type":"message","id":"u1","role":"user","text":"Duplicate"}""")))
        assertEquals(5, m.items().size)

        // Clearing prompt + reset clears model cleanly
        m.feed(obj("""{"v":1,"seq":15,"type":"prompt","id":"pr1","active":false,"kind":"question"}"""))
        assertNull(m.activePrompt)

        m.feed(obj("""{"v":1,"seq":16,"type":"reset","reason":"session_switched","session_id":"conv-2"}"""))
        assertTrue(m.items().isEmpty())
        assertEquals("conv-2", m.meta.sessionId)
    }

    @Test
    fun consumesPiConfigEventFromSidecar() {
        val m = ChatModel()
        assertNull(m.piConfig)
        m.feed(
            obj(
                """{"v":1,"seq":1,"type":"pi_config","config":{"models":[{"provider":"inference-server","id":"osmos35b","reasoning":true,"images":true,"thinking_levels":["off","low","high"]}],"settings":{"default_provider":"inference-server","default_model":"osmos35b","default_thinking_level":"low","auto_compact":true},"scoped_models":["inference-server/*"],"current_provider":"inference-server","current_model":"osmos35b","current_thinking":"low"}}""",
            ),
        )
        val cfg = m.piConfig
        assertNotNull(cfg)
        assertEquals(1, cfg!!.models.size)
        assertEquals("inference-server/osmos35b", cfg.models[0].key)
        assertEquals("low", cfg.settings.defaultThinkingLevel)
        assertEquals(listOf("off", "low", "high"), cfg.models[0].thinkingLevels)
    }
}
