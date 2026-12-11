package dev.jwise.rhubarb.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class UnifiedPushPayloadTest {
    @Test
    fun decodesRexSidecarWatchNtfyPayload() {
        val raw = """
            {
              "v": 1,
              "event": "blocked",
              "host": "rex.lennart.codes:2297",
              "session_id": "session:abc",
              "block_id": "block:def",
              "state": "blocked",
              "kind": "permission",
              "app": "claude-code",
              "title": "Claude Code needs permission",
              "msg": "Allow cargo test?",
              "where_label": "rhubarb › claude",
              "ts": "2026-12-11T12:47:00Z"
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val p = UnifiedPushReceiver.parsePayload(raw)
        assertNotNull(p)
        assertEquals("blocked", p!!.event)
        assertEquals("rex.lennart.codes:2297", p.host)
        assertEquals("session:abc", p.session_id)
        assertEquals("block:def", p.block_id)
        assertEquals("permission", p.kind)
        assertEquals("Claude Code needs permission", p.title)
        assertEquals("rhubarb › claude", p.where_label)

        assertNull(UnifiedPushReceiver.parsePayload("not json".toByteArray()))
        assertNull(UnifiedPushReceiver.parsePayload(ByteArray(0)))
    }
}
