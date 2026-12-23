package dev.jwise.rhubarb.ghostty

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class TerminalScrollEngineTest {

    @Test
    fun localScrollStaysPurelyInClientOverscanCacheAndRebasesWithoutVisualJump() {
        val state = LocalScrollBufferState()
        val cellH = 40f

        // Initial snapshot at bottom of a 200-line scrollback, with 32 rows cached above viewport.
        state.onSnapshot(
            viewportScrollY = 200,
            viewportAtBottom = true,
            overscanAbove = 32,
            overscanBelow = 0,
            maxScrollY = 200,
            cellHeight = cellH,
            remoteScroll = false,
        )
        assertEquals(0f, state.offsetPx, 0.001f)

        // Small sub-cell and multi-row drags (< 16 rows = half overscan) stay 100% client-side (0 commits).
        val step1 = state.applyDragPx(deltaSnapY = 100f, overscanAbove = 32, overscanBelow = 0, viewportScrollY = 200, maxScrollY = 200, cellHeight = cellH)
        assertEquals(0, step1.commitRows)
        assertFalse(step1.hitBoundary)
        assertEquals(-100f, state.offsetPx, 0.001f)
        assertEquals(-100f, state.renderOffsetPx(32, 0, cellH), 0.001f)

        val step2 = state.applyDragPx(deltaSnapY = 500f, overscanAbove = 32, overscanBelow = 0, viewportScrollY = 200, maxScrollY = 200, cellHeight = cellH)
        assertEquals(0, step2.commitRows) // 600px = 15 rows (< 16 threshold)
        assertEquals(-600f, state.offsetPx, 0.001f)

        // Crossing half-overscan (16 rows = 640px) triggers ONE async background refill while keeping smooth pixels.
        val step3 = state.applyDragPx(deltaSnapY = 80f, overscanAbove = 32, overscanBelow = 0, viewportScrollY = 200, maxScrollY = 200, cellHeight = cellH)
        assertEquals(-17, step3.commitRows) // 680px = 17 rows
        assertEquals(-17, state.pendingCommitRows)
        val visualRowBefore = 200f + state.offsetPx / cellH // 183.0

        // Dragging further BEFORE the background snapshot lands does not double-commit.
        val step4 = state.applyDragPx(deltaSnapY = 50f, overscanAbove = 32, overscanBelow = 0, viewportScrollY = 200, maxScrollY = 200, cellHeight = cellH)
        assertEquals(0, step4.commitRows)
        val visualRowMid = 200f + state.offsetPx / cellH // 181.75

        // Background refill lands with viewportScrollY = 183 (delta = -17) and fresh ±32 overscan!
        state.onSnapshot(
            viewportScrollY = 183,
            viewportAtBottom = false,
            overscanAbove = 32,
            overscanBelow = 17,
            maxScrollY = 200,
            cellHeight = cellH,
            remoteScroll = false,
        )
        assertEquals(0, state.pendingCommitRows)
        val visualRowAfter = 183f + state.offsetPx / cellH
        assertEquals("Rebase must preserve exact sub-pixel visual row", visualRowMid, visualRowAfter, 0.001f)
        assertEquals(-50f, state.offsetPx, 0.001f)
        assertTrue(visualRowBefore > visualRowAfter)

        // Settling rounds -50px (-1.25 rows) to -1 row and snaps cleanly to 0 once snapshot lands.
        val settleCommit = state.settle(cellH)
        assertEquals(-1, settleCommit)
        state.onSnapshot(
            viewportScrollY = 182,
            viewportAtBottom = false,
            overscanAbove = 32,
            overscanBelow = 18,
            maxScrollY = 200,
            cellHeight = cellH,
            remoteScroll = false,
        )
        assertEquals(0f, state.offsetPx, 0.001f)
        assertEquals(0, state.pendingCommitRows)
    }

    @Test
    fun localScrollClampsAtTopAndBottomBoundariesAndDoesNotDriftOnLiveOutput() {
        val state = LocalScrollBufferState()
        val cellH = 40f

        state.onSnapshot(10, true, overscanAbove = 10, overscanBelow = 0, maxScrollY = 10, cellHeight = cellH, remoteScroll = false)

        // New output pushes scrollback while user sits at bottom -> offset stays 0.
        state.onSnapshot(15, true, overscanAbove = 15, overscanBelow = 0, maxScrollY = 15, cellHeight = cellH, remoteScroll = false)
        assertEquals(0f, state.offsetPx, 0.001f)

        // Trying to scroll past bottom immediately reports boundary and stays at 0.
        val downPastBottom = state.applyDragPx(deltaSnapY = -120f, overscanAbove = 15, overscanBelow = 0, viewportScrollY = 15, maxScrollY = 15, cellHeight = cellH)
        assertTrue(downPastBottom.hitBoundary)
        assertEquals(0f, state.offsetPx, 0.001f)

        // Scrolling past top clamps to -15 * 40 and reports boundary.
        val upPastTop = state.applyDragPx(deltaSnapY = 1200f, overscanAbove = 15, overscanBelow = 0, viewportScrollY = 15, maxScrollY = 15, cellHeight = cellH)
        assertTrue(upPastTop.hitBoundary)
        assertEquals(-600f, state.offsetPx, 0.001f)
        assertEquals(-15, upPastTop.commitRows)
    }

    @Test
    fun remoteWheelCoalescerMergesBurstsAndCancelsStaleDirectionOnReversal() {
        val coalescer = RemoteWheelCoalescer(maxLinesPerBatch = 10)
        var schedules = 0

        // 15 lines enqueued rapidly while only 1 drain is scheduled.
        coalescer.enqueue(-3, col = 5, row = 10) { schedules++ }
        coalescer.enqueue(-4, col = 6, row = 11) { schedules++ }
        coalescer.enqueue(-8, col = 7, row = 12) { schedules++ }
        assertEquals(1, schedules)

        // First batch caps at 10 lines with latest coordinates.
        val b1 = coalescer.takeBatch()
        assertNotNull(b1)
        assertEquals(WheelBatch(-10, 7, 12), b1)

        // While RPC #1 is in flight, user reverses direction (+2 lines): stale -5 backlog is discarded immediately!
        coalescer.enqueue(+2, col = 8, row = 13) { schedules++ }
        assertEquals(1, schedules) // still in flight, no duplicate schedule

        assertTrue(coalescer.markBatchDoneAndCheckMore())
        val b2 = coalescer.takeBatch()
        assertEquals(WheelBatch(+2, 8, 13), b2)
        assertFalse(coalescer.markBatchDoneAndCheckMore())
        assertNull(coalescer.takeBatch())
    }

    @Test
    fun flingPhysicsDecaysSmoothlyAndFrameRateIndependently() {
        // Two 8ms steps (125Hz) must match one 16ms step (62.5Hz) analytically!
        val (dBig, vBig) = FlingPhysics.step(2000f, 0.016f)
        val (dHalf1, vHalf1) = FlingPhysics.step(2000f, 0.008f)
        val (dHalf2, vHalf2) = FlingPhysics.step(vHalf1, 0.008f)

        assertEquals(dBig, dHalf1 + dHalf2, 0.01f)
        assertEquals(vBig, vHalf2, 0.01f)
        assertTrue(dBig > 0f && vBig < 2000f)
    }

    @Test
    fun terminalSnapshotParsesOverscanRowsAndPreservesViewportSelectionSlice() {
        val cols = 4
        val rows = 2
        val overscanAbove = 1
        val overscanBelow = 1
        val totalRows = overscanAbove + rows + overscanBelow // 4 rows
        val totalCells = cols * totalRows // 16 cells
        val headerBytes = TerminalSnapshot.HEADER_I32_COUNT * 4
        val gridBytes = totalCells * TerminalSnapshot.CELL_SIZE_BYTES
        // Add 1 grapheme extra on viewport row 0 col 1 (buffer index = 4 + 1 = 5 -> viewport index = 1).
        val extrasBytes = 4 + 4 + 4 + 4
        val buf = ByteBuffer.allocate(headerBytes + gridBytes + extrasBytes).order(ByteOrder.LITTLE_ENDIAN)

        buf.putInt(cols)
        buf.putInt(rows)
        buf.putInt(0) // cursorX
        buf.putInt(1) // cursorY
        buf.putInt(1) // cursorVisible
        buf.putInt(0); buf.putInt(0); buf.putInt(0) // default bg
        buf.putInt(255); buf.putInt(255); buf.putInt(255) // default fg
        buf.putInt(headerBytes + gridBytes) // extrasOffset
        buf.putInt(50) // viewportScrollY
        buf.putInt(0) // appHandlesSelectionDrag
        buf.putInt(0) // cursorStyle
        buf.putInt(0) // viewportAtBottom = false
        buf.putInt(0) // remoteScroll = false
        buf.putInt(overscanAbove)
        buf.putInt(overscanBelow)
        buf.putInt(80) // maxScrollY

        // Fill buffer rows with 'A', 'B', 'C', 'D' per row.
        val rowChars = charArrayOf('A', 'B', 'C', 'D')
        for (r in 0 until totalRows) {
            for (c in 0 until cols) {
                buf.putInt(rowChars[r].code)
                buf.put(255.toByte()); buf.put(255.toByte()); buf.put(255.toByte())
                buf.put(0); buf.put(0); buf.put(0)
                buf.put(if (r == 1 && c == 1) TerminalSnapshot.CELL_FLAG_HAS_GRAPHEME.toByte() else 0)
            }
        }
        // Grapheme extras: 1 record at buffer cell 5 -> combining acute accent U+0301
        buf.putInt(1)
        buf.putInt(5)
        buf.putInt(1)
        buf.putInt(0x0301)

        val snap = TerminalSnapshot.fromByteBuffer(buf)
        assertEquals(cols, snap.cols)
        assertEquals(rows, snap.rows)
        assertEquals(1, snap.overscanAbove)
        assertEquals(1, snap.overscanBelow)
        assertEquals(4, snap.totalBufferRows)
        assertEquals(80, snap.maxScrollY)
        assertFalse(snap.remoteScroll)
        assertFalse(snap.viewportAtBottom)

        // Full buffer holds all 4 rows: A, B, C, D
        assertEquals('A'.code, snap.bufferCodepoints[0])
        assertEquals('B'.code, snap.bufferCodepoints[4])
        assertEquals('C'.code, snap.bufferCodepoints[8])
        assertEquals('D'.code, snap.bufferCodepoints[12])

        // Viewport slice holds ONLY rows B and C (indices 0..7) so selection & copy stay viewport-relative!
        assertEquals(rows * cols, snap.codepoints.size)
        assertEquals('B'.code, snap.codepoints[0])
        assertEquals('C'.code, snap.codepoints[4])
        assertEquals(listOf(0x0301), snap.bufferGraphemeExtras[5]?.toList())
        assertEquals(listOf(0x0301), snap.graphemeExtras[1]?.toList())
    }
}
