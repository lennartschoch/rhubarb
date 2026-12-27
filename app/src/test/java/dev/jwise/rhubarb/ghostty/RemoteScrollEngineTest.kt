package dev.jwise.rhubarb.ghostty

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

class RemoteScrollEngineTest {

    private fun makeRemoteSnapshot(
        lines: List<String>,
        cols: Int = 32,
        remoteScroll: Boolean = true,
        viewportAtBottom: Boolean = true,
    ): TerminalSnapshot {
        val rows = lines.size
        val total = cols * rows
        val cps = IntArray(total) { 32 }
        val fgs = IntArray(total) { 0xFFE6E6E1.toInt() }
        val bgs = IntArray(total) { 0xFF10120F.toInt() }
        val flgs = ByteArray(total)
        for (r in 0 until rows) {
            val s = lines[r]
            for (c in 0 until minOf(s.length, cols)) {
                cps[r * cols + c] = s[c].code
            }
        }
        return TerminalSnapshot(
            cols = cols,
            rows = rows,
            cursorX = 0,
            cursorY = rows - 1,
            cursorVisible = true,
            cursorStyle = 0,
            defaultBgArgb = 0xFF10120F.toInt(),
            defaultFgArgb = 0xFFE6E6E1.toInt(),
            codepoints = cps,
            fgArgb = fgs,
            bgArgb = bgs,
            flags = flgs,
            graphemeExtras = emptyMap(),
            viewportScrollY = 0,
            appHandlesSelectionDrag = true,
            viewportAtBottom = viewportAtBottom,
            remoteScroll = remoteScroll,
        )
    }

    /**
     * Simulates a Pi-like fullscreen TUI with:
     * - 1 pinned top header row
     * - [bodyRows] scrollable transcript rows from a [docSize]-line history, WITH a moving
     *   right-edge scrollbar thumb in the rightmost column!
     * - 3 pinned bottom chrome rows (editor border, input line, status bar)
     */
    private inner class FakePiTui(
        val docSize: Int = 400,
        val bodyRows: Int = 24,
        val cols: Int = 32,
    ) {
        val maxTop = docSize - bodyRows
        var topLine = maxTop // starts at bottom

        fun scroll(deltaLines: Int): Int {
            val prev = topLine
            topLine = (topLine + deltaLines).coerceIn(0, maxTop)
            return topLine - prev
        }

        fun renderSnapshot(customScreen: List<String>? = null): TerminalSnapshot {
            if (customScreen != null) return makeRemoteSnapshot(customScreen, cols)
            val lines = ArrayList<String>(bodyRows + 4)
            lines += "=== PI HEADER (pinned) ==="
            val thumbPos = ((topLine.toFloat() / maxTop.coerceAtLeast(1)) * (bodyRows - 1)).roundToInt()
            for (r in 0 until bodyRows) {
                val docIdx = topLine + r + 1
                val base = "BENCH_%04d content row".format(docIdx).padEnd(cols - 1, ' ')
                // Rightmost column has moving scrollbar thumb ('#' vs '.') to test scrollbar-invariant hashing.
                val sb = if (r == thumbPos) '#' else '.'
                lines += base.take(cols - 1) + sb
            }
            lines += "--------------------------------"
            lines += "> input editor (pinned)"
            lines += "status: pi ready (pinned)"
            return makeRemoteSnapshot(lines, cols)
        }
    }

    @Test
    fun detectsPinnedChromeAndStitchesVirtualTapeAcrossScrollbarChanges() {
        val tui = FakePiTui(docSize = 200, bodyRows = 20)
        val state = RemoteScrollViewportState()
        val cellH = 40f

        state.onSnapshot(tui.renderSnapshot(), cellH, nowMs = 1000L)
        assertEquals(24, state.rows)
        assertFalse(state.scrollRegionDetected)

        // User drags down (scrolling UP into history by 10 rows -> 400px).
        state.onTouchDown(cellH)
        assertFalse(state.applyDragPx(deltaSnapY = 400f, cellHeight = cellH))
        assertEquals(-400f, state.visualOffsetPx, 0.01f)
        assertTrue(state.shouldRenderFromCache(cellH))

        val cmd = state.pollRemoteCommand(cellH, nowMs = 1020L)
        assertNotNull(cmd)
        assertTrue("Expected upward wheel command", cmd!!.wheelEvents < 0)

        // Remote TUI processes wheel command and shifts viewport up (with moving right-edge scrollbar!).
        val actualShift = tui.scroll(cmd.wheelEvents)
        state.onSnapshot(tui.renderSnapshot(), cellH, nowMs = 1080L)

        // Pinned top header (row 0) and 3 pinned bottom chrome rows (rows 21..23) are automatically excluded!
        assertTrue(state.scrollRegionDetected)
        assertEquals(1, state.scrollTopRow)
        assertEquals(20, state.scrollBottomRow)
        assertEquals(actualShift, state.remoteViewportRow)

        // Virtual tape now holds both the newly fetched rows AND the initial bottom rows!
        assertEquals(actualShift, state.minCachedRow)
        assertEquals(19, state.maxCachedRow)
        assertNotNull(state.rowAt(actualShift))
        assertNotNull(state.rowAt(0))
        assertNotNull(state.rowAt(19))
    }

    @Test
    fun upfrontPreWarmPopulatesCushionSilentlyAndConfirmsBottomBoundary() {
        val tui = FakePiTui(docSize = 300, bodyRows = 24)
        val state = RemoteScrollViewportState()
        val cellH = 40f
        var now = 1000L

        state.onSnapshot(tui.renderSnapshot(), cellH, nowMs = now)
        assertEquals(RemoteScrollViewportState.PreWarmPhase.Idle, state.preWarmPhase)

        // Before PREWARM_QUIET_MS elapses, no pre-warm command is emitted.
        assertNull(state.pollRemoteCommand(cellH, nowMs = now + 50L, enablePreWarm = true))

        // Pump pre-warm to completion over simulated 50ms RTT.
        var rpcs = 0
        now += RemoteScrollViewportState.PREWARM_QUIET_MS + 10L
        while (state.preWarmPhase != RemoteScrollViewportState.PreWarmPhase.Done && rpcs < 10) {
            val cmd = state.pollRemoteCommand(cellH, nowMs = now, enablePreWarm = true)
            if (cmd != null) {
                rpcs++
                val prevTop = tui.topLine
                tui.scroll(cmd.wheelEvents)
                now += 50L
                if (tui.topLine != prevTop) {
                    state.onSnapshot(tui.renderSnapshot(), cellH, nowMs = now)
                }
            } else {
                now += 25L
            }
            // Visual offset MUST remain pinned at 0 during the entire background pre-warm!
            assertEquals("Pre-warm must be visually invisible", 0f, state.visualOffsetPx, 0.01f)
        }

        assertEquals(RemoteScrollViewportState.PreWarmPhase.Done, state.preWarmPhase)
        assertEquals(0, state.remoteViewportRow)
        assertEquals("Bottom boundary must be confirmed at row 0", 0, state.bottomBoundaryRow)
        assertTrue("Expected >= 40 rows pre-cached above bottom, got ${state.cachedRowsAbove(cellH)}", state.cachedRowsAbove(cellH) >= 40)
        // With 24-row viewport (maxStep = 10), 48 rows takes 4-5 upward steps + 1 fast return <= 6 RTTs;
        // on a real phone (~52-row viewport, maxStep = 23), it completes in 3 RTTs.
        assertTrue("Expected <= 6 RTTs for full pre-warm on 24-row pane, took $rpcs", rpcs <= 6)

        // Dragging up 320px (8 rows) and reversing back down 400px clamps cleanly at 0 with ZERO RPCs!
        state.onTouchDown(cellH)
        assertFalse(state.applyDragPx(deltaSnapY = 320f, cellHeight = cellH))
        assertEquals(-320f, state.visualOffsetPx, 0.01f)
        assertNull("Drag within pre-warmed cushion needs 0 network RPCs", state.pollRemoteCommand(cellH, nowMs = now + 60L))

        val hitBottom = state.applyDragPx(deltaSnapY = -400f, cellHeight = cellH)
        assertTrue("Reversing past confirmed bottom must report boundary hit", hitBottom)
        assertEquals("Must clamp strictly at 0px without blank gap", 0f, state.visualOffsetPx, 0.01f)
    }

    @Test
    fun highSpeedFlingOver60msRttStaysPopulatedAndSettlesCleanly() {
        val tui = FakePiTui(docSize = 500, bodyRows = 30)
        val state = RemoteScrollViewportState()
        val cellH = 40f
        var now = 2000L

        state.onSnapshot(tui.renderSnapshot(), cellH, nowMs = now)
        // Complete pre-warm first.
        now += RemoteScrollViewportState.PREWARM_QUIET_MS + 20L
        var safety = 0
        while (state.preWarmPhase != RemoteScrollViewportState.PreWarmPhase.Done && safety++ < 20) {
            val cmd = state.pollRemoteCommand(cellH, nowMs = now, enablePreWarm = true)
            if (cmd != null) {
                tui.scroll(cmd.wheelEvents)
                now += 60L
                state.onSnapshot(tui.renderSnapshot(), cellH, nowMs = now)
            } else {
                now += 20L
            }
        }
        assertEquals(RemoteScrollViewportState.PreWarmPhase.Done, state.preWarmPhase)

        // Run a real 7,000 px/s AndroidSplineFling (~2,500px = ~63 rows) at 60fps over 60ms RTT!
        val fling = AndroidSplineFling(density = 2.625f, friction = 0.015f).createFling(7_000f)
        val inFlight = ArrayDeque<Pair<Long, Int>>() // (deliverAtMs, wheelEvents)
        state.onTouchDown(cellH)

        var elapsed = 0f
        var prevPos = 0f
        var blankFrames = 0
        while (elapsed < fling.durationSec) {
            now += 16L
            elapsed += 0.016f
            while (inFlight.isNotEmpty() && inFlight.first().first <= now) {
                val (_, evs) = inFlight.removeFirst()
                val prevTop = tui.topLine
                tui.scroll(evs)
                if (tui.topLine != prevTop) {
                    state.onSnapshot(tui.renderSnapshot(), cellH, nowMs = now)
                }
            }

            val pos = fling.positionAt(elapsed)
            val stepPx = pos - prevPos
            prevPos = pos
            state.applyDragPx(stepPx, cellH)

            val lookaheadPos = fling.positionAt((elapsed + 0.12f).coerceAtMost(fling.durationSec))
            val predictedTarget = state.visualOffsetPx - (lookaheadPos - pos)
            val cmd = state.pollRemoteCommand(cellH, nowMs = now, predictedTargetOffsetPx = predictedTarget)
            if (cmd != null) {
                inFlight.addLast((now + 60L) to cmd.wheelEvents)
            }

            // Check whether every visible row in the scrollable region is populated in the tape!
            val firstVRow = kotlin.math.floor(state.visualOffsetPx / cellH).toInt()
            val lastVRow = firstVRow + state.scrollViewportRows - 1
            if ((firstVRow..lastVRow).any { state.rowAt(it) == null }) {
                blankFrames++
            }
        }

        // Finish and pump post-scroll settle until remote TUI converges on the exact target row.
        val expectedFinalRow = (state.visualOffsetPx / cellH).roundToInt()
        state.onInteractionFinished(cellH)
        for (tick in 0 until 40) {
            now += 20L
            while (inFlight.isNotEmpty() && inFlight.first().first <= now) {
                val (_, evs) = inFlight.removeFirst()
                val prevTop = tui.topLine
                tui.scroll(evs)
                if (tui.topLine != prevTop) {
                    state.onSnapshot(tui.renderSnapshot(), cellH, nowMs = now)
                }
            }
            val cmd = state.pollRemoteCommand(cellH, nowMs = now)
            if (cmd != null) inFlight.addLast((now + 60L) to cmd.wheelEvents)
            if (!state.shouldRenderFromCache(cellH) && inFlight.isEmpty()) break
        }

        assertEquals("60ms RTT fling with pre-warm + lookahead should have 0 blank frames", 0, blankFrames)
        assertTrue(
            "Remote viewport should converge on visual row ($expectedFinalRow vs ${state.remoteViewportRow})",
            abs(state.remoteViewportRow - expectedFinalRow) <= 1,
        )
    }

    @Test
    fun resetsTapeCleanlyOnUnrelatedScreenSwitchAndCancelToLive() {
        val tui = FakePiTui(docSize = 100, bodyRows = 20)
        val state = RemoteScrollViewportState()
        val cellH = 40f

        state.onSnapshot(tui.renderSnapshot(), cellH, nowMs = 1000L)
        state.onTouchDown(cellH)
        state.applyDragPx(200f, cellH)
        val cmd = state.pollRemoteCommand(cellH, nowMs = 1020L)!!
        tui.scroll(cmd.wheelEvents)
        state.onSnapshot(tui.renderSnapshot(), cellH, nowMs = 1060L)
        assertTrue(state.scrollRegionDetected)
        state.onInteractionFinished(cellH)

        // Unrelated modal overlay replaces the whole screen -> stale tape must drop immediately!
        val modalLines = List(24) { r -> "MODAL_DIALOG_LINE_%02d_COMPLETELY_NEW".format(r) }
        state.onSnapshot(tui.renderSnapshot(customScreen = modalLines), cellH, nowMs = 1200L)
        assertFalse(state.scrollRegionDetected)
        assertEquals(0, state.remoteViewportRow)
        assertEquals(0f, state.visualOffsetPx, 0.01f)

        // Calling cancelAndSnapToLive (e.g. keypress) clears offset and pre-warm state immediately.
        state.onTouchDown(cellH)
        state.applyDragPx(160f, cellH)
        assertTrue(state.shouldRenderFromCache(cellH))
        state.cancelAndSnapToLive(cellH)
        assertEquals(0f, state.visualOffsetPx, 0.01f)
        assertFalse(state.shouldRenderFromCache(cellH))
    }

    @Test
    fun trailingBoundaryPokeReArmsTimeoutAfterEarlierResponseAndSnapsCleanly() {
        val tui = FakePiTui(docSize = 200, bodyRows = 24)
        val state = RemoteScrollViewportState()
        val cellH = 40f

        // Start at bottom WITHOUT pre-warm (bottomBoundaryRow == null).
        state.onSnapshot(tui.renderSnapshot(), cellH, nowMs = 1000L)
        assertNull(state.bottomBoundaryRow)

        // User drags up 80px, triggering upward burst #1, then immediately drags back past bottom (-101px -> +21px).
        state.onTouchDown(cellH)
        state.applyDragPx(80f, cellH)
        val upCmd = state.pollRemoteCommand(cellH, nowMs = 1020L)
        assertNotNull(upCmd)

        state.applyDragPx(-101f, cellH)
        assertEquals(21f, state.visualOffsetPx, 0.01f)
        state.onInteractionFinished(cellH) // settleTargetRow = +1 (below bottom)

        // Settle sends a +1 downward poke while upward response arrives first.
        val downCmd = state.pollRemoteCommand(cellH, nowMs = 1080L)
        assertNotNull(downCmd)
        assertTrue(downCmd!!.wheelEvents > 0)

        // Now advance past boundary timeout with NO response from remote (already at bottom):
        // timeout MUST fire, confirm bottomBoundaryRow = 0, and snap visualOffsetPx cleanly back to 0!
        state.pollRemoteCommand(cellH, nowMs = 1650L)
        assertEquals(0, state.bottomBoundaryRow)
        assertEquals(0f, state.visualOffsetPx, 0.01f)
        assertFalse(state.shouldRenderFromCache(cellH))
    }

    @Test
    fun touchDownDuringPreWarmClearsStaleTimeoutAndNeverFalseTriggersTopBoundary() {
        val tui = FakePiTui(docSize = 300, bodyRows = 24)
        val state = RemoteScrollViewportState()
        val cellH = 40f

        state.onSnapshot(tui.renderSnapshot(), cellH, nowMs = 1000L)
        // Start pre-warm at t=1150ms (emits FetchingUp command, sets awaitingFirstResponseSinceMs=1150).
        val pwCmd = state.pollRemoteCommand(cellH, nowMs = 1150L, enablePreWarm = true)
        assertNotNull(pwCmd)
        assertEquals(RemoteScrollViewportState.PreWarmPhase.FetchingUp, state.preWarmPhase)

        // User touches down 500ms later (before pre-warm finished) and starts a fast upward flick!
        state.onTouchDown(cellH)
        assertNull(state.topBoundaryRow)
        state.applyDragPx(deltaSnapY = 400f, cellHeight = cellH)
        val flickCmd = state.pollRemoteCommand(cellH, nowMs = 1650L)
        assertNotNull(flickCmd)
        // Next frame 16ms later MUST NOT falsely fire boundary timeout from the aborted pre-warm!
        state.applyDragPx(deltaSnapY = 120f, cellHeight = cellH)
        state.pollRemoteCommand(cellH, nowMs = 1666L)
        assertNull("Aborted pre-warm timer must not poison topBoundaryRow", state.topBoundaryRow)
        assertEquals(-520f, state.visualOffsetPx, 0.01f)
    }

    @Test
    fun remoteScrolledBackIgnoresPreWarmAndNonScrollableScreensAndTracksJumpToBottom() {
        val tui = FakePiTui(docSize = 300, bodyRows = 24)
        val state = RemoteScrollViewportState()
        val cellH = 40f
        var now = 1000L

        state.onSnapshot(tui.renderSnapshot(), cellH, nowMs = now)
        assertFalse(state.isScrolledBack(cellH))

        // During silent upfront pre-warm, isScrolledBack MUST remain false on every step!
        now += RemoteScrollViewportState.PREWARM_QUIET_MS + 10L
        var steps = 0
        while (state.preWarmPhase != RemoteScrollViewportState.PreWarmPhase.Done && steps++ < 15) {
            val cmd = state.pollRemoteCommand(cellH, nowMs = now, enablePreWarm = true)
            assertFalse("Pre-warm must never trigger scrolled-back button", state.isScrolledBack(cellH))
            if (cmd != null) {
                val prevTop = tui.topLine
                tui.scroll(cmd.wheelEvents)
                now += 50L
                if (tui.topLine != prevTop) {
                    state.onSnapshot(tui.renderSnapshot(), cellH, nowMs = now)
                }
            } else {
                now += 25L
            }
            assertFalse("Pre-warm snapshot must never trigger scrolled-back button", state.isScrolledBack(cellH))
        }
        assertEquals(RemoteScrollViewportState.PreWarmPhase.Done, state.preWarmPhase)
        assertFalse(state.isScrolledBack(cellH))

        // Dragging up 2 rows into pre-warmed cache shows jump-to-bottom IMMEDIATELY (0ms)!
        state.onTouchDown(cellH)
        state.applyDragPx(deltaSnapY = 80f, cellHeight = cellH)
        assertTrue(state.isScrolledBack(cellH))
        assertEquals(0, state.status(cellH).remoteRowsAboveBottom)

        // Dragging back down to bottom hides it immediately.
        state.applyDragPx(deltaSnapY = -80f, cellHeight = cellH)
        assertFalse(state.isScrolledBack(cellH))

        // Dragging far up shifts remote viewport and reports remoteRowsAboveBottom > 0.
        state.applyDragPx(deltaSnapY = 2000f, cellHeight = cellH)
        val cmd = state.pollRemoteCommand(cellH, nowMs = now + 100L)
        assertNotNull(cmd)
        tui.scroll(cmd!!.wheelEvents)
        state.onSnapshot(tui.renderSnapshot(), cellH, nowMs = now + 150L)
        assertTrue(state.isScrolledBack(cellH))
        assertTrue(state.status(cellH).remoteRowsAboveBottom > 0)

        // prepareForJumpToBottom clears scrolled-back state cleanly and re-anchors bottom frame at row 0.
        state.prepareForJumpToBottom(confirmAtBottom = false)
        assertFalse(state.isScrolledBack(cellH))
        tui.topLine = tui.maxTop
        val bottomSnap = tui.renderSnapshot()
        state.onSnapshot(bottomSnap, cellH, nowMs = now + 220L)
        state.prepareForJumpToBottom(confirmAtBottom = true, snapshot = bottomSnap)
        assertFalse(state.isScrolledBack(cellH))
        assertEquals(0, state.remoteViewportRow)
        assertEquals(0, state.bottomBoundaryRow)

        // Non-scrollable empty TUI (docSize == bodyRows) MUST NOT flash scrolled-back on speculative drag!
        val nonScrollableTui = FakePiTui(docSize = 24, bodyRows = 24)
        val emptyState = RemoteScrollViewportState()
        emptyState.onSnapshot(nonScrollableTui.renderSnapshot(), cellH, nowMs = 5000L)
        emptyState.onTouchDown(cellH)
        emptyState.applyDragPx(deltaSnapY = 200f, cellHeight = cellH)
        assertFalse("Speculative drag on non-scrollable screen must not flash button", emptyState.isScrolledBack(cellH))
    }

    @Test
    fun detectsPiAndAntigravityRemoteScrollIndicatorsWithoutFalsePositives() {
        val defaultBg = 0xFF10120F.toInt()
        val defaultFg = 0xFFE6E6E1.toInt()
        val pillBg = 0xFF2B3A4A.toInt()
        val blueFg = 0xFF5599FF.toInt()

        fun styledSnapshot(
            lines: List<String>,
            cols: Int,
            remoteScroll: Boolean = true,
            styleFn: (row: Int, col: Int, ch: Char, fgs: IntArray, bgs: IntArray, idx: Int) -> Unit = { _, _, _, _, _, _ -> },
        ): TerminalSnapshot {
            val rows = lines.size
            val total = cols * rows
            val cps = IntArray(total) { 32 }
            val fgs = IntArray(total) { defaultFg }
            val bgs = IntArray(total) { defaultBg }
            val flgs = ByteArray(total)
            for (r in 0 until rows) {
                val s = lines[r]
                for (c in 0 until minOf(s.length, cols)) {
                    val idx = r * cols + c
                    cps[idx] = s[c].code
                    styleFn(r, c, s[c], fgs, bgs, idx)
                }
            }
            return TerminalSnapshot(
                cols = cols,
                rows = rows,
                cursorX = 0,
                cursorY = rows - 1,
                cursorVisible = true,
                defaultBgArgb = defaultBg,
                defaultFgArgb = defaultFg,
                codepoints = cps,
                fgArgb = fgs,
                bgArgb = bgs,
                flags = flgs,
                remoteScroll = remoteScroll,
            )
        }

        // 1. Real Pi 42x30 scrolled-up screen with styled "↓ Jump to latest message · Ctrl+End" pill.
        val piLines = MutableList(30) { r -> "transcript line $r".padEnd(41, ' ') + "│" }
        piLines[20] = "─".repeat(41) + "│" // transcript divider with scrollbar (must NOT fool editor divider detector)
        piLines[23] = " u ↓ Jump to latest message · Ctrl+End   ┃"
        piLines[24] = ""
        piLines[25] = "─".repeat(42)
        piLines[26] = ""
        piLines[27] = "─".repeat(42)
        piLines[28] = "~/workspace/rhubarb"
        piLines[29] = "↑334k ↓244k $0.505 28.5%/1.0M"
        val piSnap = styledSnapshot(piLines, cols = 42) { r, c, _, _, bgs, idx ->
            if (r == 23 && c in 2..39) bgs[idx] = pillBg
        }
        val piInd = findRemoteScrollIndicator(piSnap, programName = "Pi")
        assertNotNull("Expected Pi jump indicator", piInd)
        assertEquals(RemoteScrollIndicator.Kind.Pi, piInd!!.kind)
        assertEquals(23, piInd.row)
        assertEquals(5, piInd.col)

        // 2. Casual unstyled mention of "↓ Jump to latest message" mid-transcript -> NO false positive!
        val piFalseLines = MutableList(30) { r -> "transcript line $r".padEnd(41, ' ') + "│" }
        piFalseLines[18] = "  we fixed ↓ Jump to latest message bug  │"
        piFalseLines[25] = "─".repeat(42)
        piFalseLines[27] = "─".repeat(42)
        piFalseLines[29] = "↑334k ↓244k $0.505 28.5%/1.0M"
        val piFalseSnap = styledSnapshot(piFalseLines, cols = 42)
        assertNull("Unstyled mid-transcript mention must not trigger indicator", findRemoteScrollIndicator(piFalseSnap, programName = "Pi"))

        // 3. Real Antigravity 42x30 scrolled-up screens: "↓ 11 lines" and narrow "↓ 114".
        for (badge in listOf("↓ 11 lines", "↓ 1 line", "↓ 114")) {
            val agyLines = MutableList(30) { r -> "  output row $r" }
            val prefix = "  x86_64.tar.gz (2.58 MB) + .sha".take(42 - badge.length)
            agyLines[24] = prefix + badge
            agyLines[25] = ""
            agyLines[26] = "─".repeat(42)
            agyLines[27] = "> Accept-edits mode"
            agyLines[28] = "─".repeat(42)
            agyLines[29] = "? for shortcuts"
            val arrowCol = prefix.length
            val agySnap = styledSnapshot(agyLines, cols = 42) { r, c, _, fgs, _, idx ->
                if (r == 24 && c == arrowCol) fgs[idx] = blueFg
            }
            val agyInd = findRemoteScrollIndicator(agySnap, programName = "Antigravity")
            assertNotNull("Expected Antigravity indicator for '$badge'", agyInd)
            assertEquals(RemoteScrollIndicator.Kind.Antigravity, agyInd!!.kind)
            assertEquals(24, agyInd.row)
            assertEquals(arrowCol, agyInd.col)
        }

        // 4. Antigravity autocomplete "↓ 49 more" and Pi token footer "↑334k ↓244k" -> NO false positive!
        val agyMenuLines = MutableList(30) { "" }
        agyMenuLines[22] = "                                 ↓ 49 more"
        agyMenuLines[26] = "─".repeat(42)
        agyMenuLines[28] = "─".repeat(42)
        val agyMenuSnap = styledSnapshot(agyMenuLines, cols = 42) { r, c, _, fgs, _, idx ->
            if (r == 22 && c == 33) fgs[idx] = blueFg
        }
        assertNull("Autocomplete '↓ 49 more' must not trigger indicator", findRemoteScrollIndicator(agyMenuSnap, programName = "Antigravity"))

        // 5. Non-remote (local scrollback) snapshot -> always null.
        val localSnap = styledSnapshot(piLines, cols = 42, remoteScroll = false) { r, c, _, _, bgs, idx ->
            if (r == 23 && c in 2..39) bgs[idx] = pillBg
        }
        assertNull(findRemoteScrollIndicator(localSnap, programName = "Pi"))
    }
}
