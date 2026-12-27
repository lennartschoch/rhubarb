package dev.jwise.rhubarb.agent

import dev.jwise.rhubarb.ghostty.TerminalSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalDraftTest {

    private val defaultBg = 0xFF12160F.toInt()
    private val defaultFg = 0xFFDDE3D3.toInt()
    private val mutedGrayFg = 0xFF5B6156.toInt() // TermDark ANSI 8 placeholder gray
    private val accentBlueFg = 0xFF86AEF0.toInt()

    private fun makeSnapshot(
        lines: List<String>,
        cols: Int,
        cursorX: Int = 0,
        cursorY: Int = 0,
        cursorVisible: Boolean = true,
        viewportAtBottom: Boolean = true,
        remoteScroll: Boolean = true,
        styleFn: (row: Int, col: Int, ch: Char, fgs: IntArray, bgs: IntArray, flags: ByteArray, idx: Int) -> Unit =
            { _, _, _, _, _, _, _ -> },
    ): TerminalSnapshot {
        val rows = lines.size
        val total = cols * rows
        val cps = IntArray(total) { 32 }
        val fgs = IntArray(total) { defaultFg }
        val bgs = IntArray(total) { defaultBg }
        val flgs = ByteArray(total)
        for (r in 0 until rows) {
            val s = lines[r]
            for (c in 0 until cols) {
                val idx = r * cols + c
                val ch = if (c < s.length) s[c] else ' '
                cps[idx] = ch.code
                styleFn(r, c, ch, fgs, bgs, flgs, idx)
            }
        }
        return TerminalSnapshot(
            cols = cols,
            rows = rows,
            cursorX = cursorX,
            cursorY = cursorY,
            cursorVisible = cursorVisible,
            defaultBgArgb = defaultBg,
            defaultFgArgb = defaultFg,
            codepoints = cps,
            fgArgb = fgs,
            bgArgb = bgs,
            flags = flgs,
            viewportAtBottom = viewportAtBottom,
            remoteScroll = remoteScroll,
        )
    }

    @Test
    fun readsPiEmptyWrappedMultilineAndTrailingSpaceDrafts() {
        val cols = 46

        // 1. Empty Pi editor with inverse fake cursor at row 26 col 0.
        val emptyLines = MutableList(30) { "" }
        emptyLines[23] = "─".repeat(cols) // warning box border above
        emptyLines[24] = "Run /mcp to fix."
        emptyLines[25] = "─".repeat(cols)
        emptyLines[26] = ""
        emptyLines[27] = "─".repeat(cols)
        emptyLines[28] = "~/workspace/rhubarb (main)"
        emptyLines[29] = "0.0%/1.0M (auto)                osmos35b • low"
        val emptySnap = makeSnapshot(emptyLines, cols, cursorVisible = false) { r, c, _, _, _, flags, idx ->
            if (r == 26 && c == 0) flags[idx] = TerminalSnapshot.CELL_FLAG_INVERSE.toByte()
        }
        val emptyDraft = TerminalDraftReader.read(emptySnap, "Pi")
        assertNotNull(emptyDraft)
        assertEquals("", emptyDraft!!.text)
        assertEquals(1, emptyDraft.visualLineCount)
        assertFalse(emptyDraft.truncated)

        // 2. Wrapped single line + explicit newlines + trailing space before cursor.
        val multiLines = MutableList(30) { "" }
        multiLines[22] = "─".repeat(cols)
        multiLines[23] = "start of my message that wraps across two"
        multiLines[24] = "whole lines on a phone screen easily"
        multiLines[25] = "second line here"
        multiLines[26] = "third line "
        multiLines[27] = "─".repeat(cols)
        multiLines[28] = "~/workspace/rhubarb (main)"
        multiLines[29] = "0.0%/1.0M (auto)                osmos35b • low"
        val multiSnap = makeSnapshot(multiLines, cols, cursorVisible = false) { r, c, _, _, _, flags, idx ->
            if (r == 26 && c == 11) flags[idx] = TerminalSnapshot.CELL_FLAG_INVERSE.toByte()
        }
        val multiDraft = TerminalDraftReader.read(multiSnap, "Pi")
        assertNotNull(multiDraft)
        assertEquals(
            "start of my message that wraps across two whole lines on a phone screen easily\nsecond line here\nthird line ",
            multiDraft!!.text,
        )
        assertEquals(4, multiDraft.visualLineCount)
        assertFalse(multiDraft.truncated)

        // 3. Unfocused Pi editor (e.g. /model modal open, no cursor inside borders) -> returns null.
        val modalSnap = makeSnapshot(multiLines, cols, cursorVisible = false)
        assertNull(TerminalDraftReader.read(modalSnap, "Pi"))

        // 4. Scrolled/truncated Pi editor border ("─── ↑ 3 more ───") flags truncated = true.
        val truncLines = multiLines.toMutableList()
        truncLines[22] = "─── ↑ 3 more " + "─".repeat(cols - 13)
        val truncSnap = makeSnapshot(truncLines, cols, cursorVisible = false) { r, c, _, _, _, flags, idx ->
            if (r == 26 && c == 11) flags[idx] = TerminalSnapshot.CELL_FLAG_INVERSE.toByte()
        }
        val truncDraft = TerminalDraftReader.read(truncSnap, "Pi")
        assertNotNull(truncDraft)
        assertTrue(truncDraft!!.truncated)

        // 5. Exact-boundary trailing-space backtrack wrap in Pi (54 cols -> layoutWidth 53: 47 + 1 + 5 == 53, + 1 space wraps).
        val boundaryCols = 54
        val boundaryLines = MutableList(20) { "" }
        boundaryLines[14] = "─".repeat(boundaryCols)
        boundaryLines[15] = "wrong start please fix the parser and make sure"
        boundaryLines[16] = "every edge case works cleanly"
        boundaryLines[17] = "─".repeat(boundaryCols)
        val boundarySnap = makeSnapshot(boundaryLines, boundaryCols, cursorVisible = false) { r, c, _, _, _, flags, idx ->
            if (r == 16 && c == 29) flags[idx] = TerminalSnapshot.CELL_FLAG_INVERSE.toByte()
        }
        assertEquals(
            "wrong start please fix the parser and make sure every edge case works cleanly",
            TerminalDraftReader.read(boundarySnap, "Pi")?.text,
        )
    }

    @Test
    fun readsAntigravityPlaceholderVsTypedDraftAndSkipsOverlaysOrScrolledBackLocal() {
        val cols = 46

        // 1. Empty Antigravity placeholder (muted gray text after "> ").
        val phLines = MutableList(30) { "" }
        phLines[26] = "─".repeat(cols)
        phLines[27] = "> Accept-edits mode: file edits auto-appro..."
        phLines[28] = "─".repeat(cols)
        phLines[29] = "? for shortcuts  accept-edits · Gemini Neon"
        val phSnap = makeSnapshot(phLines, cols, cursorX = 2, cursorY = 27, cursorVisible = true, remoteScroll = false) { r, c, _, fgs, _, flags, idx ->
            if (r == 27 && c == 0) fgs[idx] = accentBlueFg
            if (r == 27 && c == 2) flags[idx] = TerminalSnapshot.CELL_FLAG_INVERSE.toByte()
            if (r == 27 && c >= 3) fgs[idx] = mutedGrayFg
        }
        val phDraft = TerminalDraftReader.read(phSnap, "Antigravity")
        assertNotNull(phDraft)
        assertEquals("", phDraft!!.text)

        // 2. Single-character typed draft "a" (must NOT be misclassified as placeholder).
        val oneCharLines = phLines.toMutableList()
        oneCharLines[27] = "> a"
        val oneCharSnap = makeSnapshot(oneCharLines, cols, cursorX = 3, cursorY = 27, cursorVisible = true, remoteScroll = false) { r, c, _, fgs, _, _, idx ->
            if (r == 27 && c == 0) fgs[idx] = accentBlueFg
        }
        assertEquals("a", TerminalDraftReader.read(oneCharSnap, "Antigravity")?.text)

        // 3. Wrapped + multiline typed draft with trailing space before cursor.
        val draftLines = MutableList(30) { "" }
        draftLines[24] = "─".repeat(cols)
        draftLines[25] = "> start of my message that wraps across two"
        draftLines[26] = "  whole lines on a phone screen"
        draftLines[27] = "  second line "
        draftLines[28] = "─".repeat(cols)
        draftLines[29] = "? for shortcuts  accept-edits · Gemini Neon"
        val draftSnap = makeSnapshot(draftLines, cols, cursorX = 14, cursorY = 27, cursorVisible = true, remoteScroll = true) { r, c, _, fgs, _, _, idx ->
            if (r == 25 && c == 0) fgs[idx] = accentBlueFg
        }
        val agyDraft = TerminalDraftReader.read(draftSnap, "Antigravity")
        assertNotNull(agyDraft)
        assertEquals(
            "start of my message that wraps across two whole lines on a phone screen\nsecond line ",
            agyDraft!!.text,
        )
        assertEquals(3, agyDraft.visualLineCount)

        // 4. Local scrollback scrolled up (viewportAtBottom = false) -> returns null.
        val scrolledUpSnap = makeSnapshot(draftLines, cols, cursorX = 14, cursorY = 27, viewportAtBottom = false, remoteScroll = false)
        assertNull(TerminalDraftReader.read(scrolledUpSnap, "Antigravity"))

        // 5. /settings overlay below editor -> returns null.
        val settingsLines = MutableList(30) { "" }
        settingsLines[15] = "─".repeat(cols)
        settingsLines[16] = "> "
        settingsLines[17] = "─".repeat(cols)
        settingsLines[18] = "Settings"
        settingsLines[25] = "Keyboard: ↑/↓ Navigate  esc Clear Search/Exit"
        val settingsSnap = makeSnapshot(settingsLines, cols, cursorX = 2, cursorY = 16)
        assertNull(TerminalDraftReader.read(settingsSnap, "Antigravity"))

        // 6. Fresh inline Antigravity session near top of screen (above row rows/4) still reads draft.
        val topLines = MutableList(36) { "" }
        topLines[4] = "─".repeat(cols)
        topLines[5] = "> hello from fresh inline session"
        topLines[6] = "─".repeat(cols)
        topLines[7] = "? for shortcuts  accept-edits · Gemini Neon"
        val topSnap = makeSnapshot(topLines, cols, cursorX = 33, cursorY = 5, cursorVisible = true, remoteScroll = false) { r, c, _, fgs, _, _, idx ->
            if (r == 5 && c == 0) fgs[idx] = accentBlueFg
        }
        assertEquals("hello from fresh inline session", TerminalDraftReader.read(topSnap, "Antigravity")?.text)

        // 7. Exact-boundary trailing-space backtrack wrap in Antigravity (54 cols -> layoutWidth 51: 45 + 1 + 5 == 51, + 1 space wraps).
        val agyCols = 54
        val agyBoundary = MutableList(20) { "" }
        agyBoundary[14] = "─".repeat(agyCols)
        agyBoundary[15] = "> aaaaaaaaaa bbbbbbbbbb cccccccccc dddddddddd e"
        agyBoundary[16] = "  hello world"
        agyBoundary[17] = "─".repeat(agyCols)
        val agyBoundarySnap = makeSnapshot(agyBoundary, agyCols, cursorX = 13, cursorY = 16, cursorVisible = true) { r, c, _, fgs, _, _, idx ->
            if (r == 15 && c == 0) fgs[idx] = accentBlueFg
        }
        assertEquals(
            "aaaaaaaaaa bbbbbbbbbb cccccccccc dddddddddd e hello world",
            TerminalDraftReader.read(agyBoundarySnap, "Antigravity")?.text,
        )
    }

    @Test
    fun syncStatePopulatesProtectsLocalEditsClearsAndSuppressesSubmitEcho() {
        val sync = TerminalDraftSyncState()

        // 1. Opening pane with draft typed on computer -> syncs into empty Rhubarb box.
        assertEquals(
            "start from computer",
            sync.onRemoteDraft(TerminalDraft("start from computer", 1), currentLocalText = "", nowMs = 1000L),
        )
        assertFalse(sync.localDirty)
        assertEquals(1, sync.remoteLinesToClearForOverride())

        // 2. Computer types more while phone user hasn't edited -> updates cleanly.
        assertEquals(
            "start from computer now longer",
            sync.onRemoteDraft(TerminalDraft("start from computer now longer", 2), currentLocalText = "start from computer", nowMs = 1300L),
        )
        assertEquals(2, sync.remoteLinesToClearForOverride())

        // 3. Phone user edits the synced text (removes start!) -> localDirty protects against clobber!
        sync.onLocalEdit("now longer")
        assertTrue(sync.localDirty)
        assertFalse(sync.pendingRemoteClear)
        assertNull(
            sync.onRemoteDraft(TerminalDraft("start from computer now longer", 2), currentLocalText = "now longer", nowMs = 1600L),
        )
        assertEquals(2, sync.remoteLinesToClearForOverride())

        // 4. Phone user deletes everything to empty -> sets pendingRemoteClear and does NOT re-populate old text!
        sync.onLocalEdit("")
        assertTrue(sync.pendingRemoteClear)
        assertNull(
            sync.onRemoteDraft(TerminalDraft("start from computer now longer", 2), currentLocalText = "", nowMs = 1800L),
        )

        // 5. Outgoing override suppresses echo snapshots while paste + Enter are in flight.
        sync.onOutgoingOverrideStarted(nowMs = 2000L, suppressMs = 1000L)
        assertFalse(sync.pendingRemoteClear)
        assertEquals(0, sync.remoteLinesToClearForOverride())
        assertNull(
            sync.onRemoteDraft(TerminalDraft("brand new message", 1), currentLocalText = "", nowMs = 2200L),
        )

        // 6. After suppression expires, a brand new draft typed on computer syncs again!
        sync.onOutgoingOverrideFinished(nowMs = 2250L, settleMs = 300L)
        assertEquals(
            "next prompt on mac",
            sync.onRemoteDraft(TerminalDraft("next prompt on mac", 1), currentLocalText = "", nowMs = 3100L),
        )

        // 7. Truncated remote draft is never auto-populated or blindly wiped.
        val truncSync = TerminalDraftSyncState()
        val truncDraft = TerminalDraft("partial visible lines", visualLineCount = 6, truncated = true)
        assertNull(truncSync.onRemoteDraft(truncDraft, currentLocalText = "", nowMs = 4000L))
        assertEquals(0, truncSync.remoteLinesToClearForOverride(truncDraft))

        // 8. Clear sequence never contains Ctrl+C (\u0003), Esc alone, or Up (\u001b[A).
        val seq = TerminalDraftSyncState.buildClearEditorSequence(3)
        assertFalse("Clear sequence must never contain Ctrl+C", seq.contains('\u0003'))
        assertFalse("Clear sequence must never contain Up arrow", seq.contains("\u001b[A"))
        assertTrue(seq.contains("\u0005\u0015\u000b"))
        assertTrue(seq.contains("\u001b[B"))
    }
}
