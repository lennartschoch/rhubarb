package dev.jwise.rhubarb.ghostty

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.pow

class TerminalScrollEngineTest {

    @Test
    fun localScrollStaysPurelyInClientOverscanCacheAndRebasesWithoutVisualJump() {
        val state = LocalScrollBufferState()
        val cellH = 40f

        // Initial snapshot at bottom of a 500-line scrollback, with 64 rows cached above viewport.
        state.onSnapshot(
            viewportScrollY = 500,
            viewportAtBottom = true,
            overscanAbove = 64,
            overscanBelow = 0,
            maxScrollY = 500,
            cellHeight = cellH,
            remoteScroll = false,
        )
        assertEquals(0f, state.offsetPx, 0.001f)

        // Small sub-cell and multi-row drags (< 16 rows = 1/4 of 64-row overscan) stay 100% client-side.
        val step1 = state.applyDragPx(deltaSnapY = 100f, overscanAbove = 64, overscanBelow = 0, viewportScrollY = 500, maxScrollY = 500, cellHeight = cellH)
        assertEquals(0, step1.commitRows)
        assertFalse(step1.hitBoundary)
        assertEquals(-100f, state.offsetPx, 0.001f)
        assertEquals(-100f, state.renderOffsetPx(64, 0, cellH), 0.001f)

        val step2 = state.applyDragPx(deltaSnapY = 500f, overscanAbove = 64, overscanBelow = 0, viewportScrollY = 500, maxScrollY = 500, cellHeight = cellH)
        assertEquals(0, step2.commitRows) // 600px = 15 rows (< 16 threshold)
        assertEquals(-600f, state.offsetPx, 0.001f)

        // Crossing 1/4 overscan (16 rows = 640px) triggers ONE async background refill while keeping 48 rows of runway.
        val step3 = state.applyDragPx(deltaSnapY = 80f, overscanAbove = 64, overscanBelow = 0, viewportScrollY = 500, maxScrollY = 500, cellHeight = cellH)
        assertEquals(-17, step3.commitRows) // 680px = 17 rows
        assertEquals(-17, state.pendingCommitRows)
        val visualRowBefore = 500f + state.offsetPx / cellH // 483.0

        // Dragging further BEFORE the background snapshot lands does not double-commit.
        val step4 = state.applyDragPx(deltaSnapY = 50f, overscanAbove = 64, overscanBelow = 0, viewportScrollY = 500, maxScrollY = 500, cellHeight = cellH)
        assertEquals(0, step4.commitRows)
        val visualRowMid = 500f + state.offsetPx / cellH // 481.75

        // Background refill lands with viewportScrollY = 483 (delta = -17) and fresh 64-row overscan!
        state.onSnapshot(
            viewportScrollY = 483,
            viewportAtBottom = false,
            overscanAbove = 64,
            overscanBelow = 17,
            maxScrollY = 500,
            cellHeight = cellH,
            remoteScroll = false,
        )
        assertEquals(0, state.pendingCommitRows)
        val visualRowAfter = 483f + state.offsetPx / cellH
        assertEquals("Rebase must preserve exact sub-pixel visual row", visualRowMid, visualRowAfter, 0.001f)
        assertEquals(-50f, state.offsetPx, 0.001f)
        assertTrue(visualRowBefore > visualRowAfter)

        // Settling rounds -50px (-1.25 rows) to -1 row and snaps cleanly to 0 once snapshot lands.
        val settleCommit = state.settle(cellH)
        assertEquals(-1, settleCommit)
        state.onSnapshot(
            viewportScrollY = 482,
            viewportAtBottom = false,
            overscanAbove = 64,
            overscanBelow = 18,
            maxScrollY = 500,
            cellHeight = cellH,
            remoteScroll = false,
        )
        assertEquals(0f, state.offsetPx, 0.001f)
        assertEquals(0, state.pendingCommitRows)
    }

    @Test
    fun localScrollReportsScrolledBackImmediatelyWithinOverscanAndHidesAtBottom() {
        val state = LocalScrollBufferState()
        val cellH = 40f

        // Empty scrollback -> never scrolled back.
        state.onSnapshot(0, true, 0, 0, maxScrollY = 0, cellHeight = cellH, remoteScroll = false)
        assertFalse(state.isScrolledBack(0, true, 0, cellH))

        // At bottom of 200-line scrollback -> false.
        state.onSnapshot(200, true, overscanAbove = 64, overscanBelow = 0, maxScrollY = 200, cellHeight = cellH, remoteScroll = false)
        assertFalse(state.isScrolledBack(200, true, 200, cellH))

        // Micro-jitter (< 0.5 rows) stays false.
        state.applyDragPx(deltaSnapY = 12f, overscanAbove = 64, overscanBelow = 0, viewportScrollY = 200, maxScrollY = 200, cellHeight = cellH)
        assertFalse(state.isScrolledBack(200, true, 200, cellH))

        // Dragging 2 rows up inside overscan (no commit yet, viewportAtBottom still true) reports scrolled back immediately!
        state.applyDragPx(deltaSnapY = 68f, overscanAbove = 64, overscanBelow = 0, viewportScrollY = 200, maxScrollY = 200, cellHeight = cellH)
        assertTrue(state.isScrolledBack(200, true, 200, cellH))

        // Dragging back down to bottom inside overscan hides immediately.
        state.applyDragPx(deltaSnapY = -100f, overscanAbove = 64, overscanBelow = 0, viewportScrollY = 200, maxScrollY = 200, cellHeight = cellH)
        assertFalse(state.isScrolledBack(200, true, 200, cellH))

        // Settled scrolled back -> true; dragging all the way to bottom inside overscan -> false immediately.
        state.onSnapshot(190, false, overscanAbove = 64, overscanBelow = 10, maxScrollY = 200, cellHeight = cellH, remoteScroll = false)
        assertTrue(state.isScrolledBack(190, false, 200, cellH))
        state.applyDragPx(deltaSnapY = -400f, overscanAbove = 64, overscanBelow = 10, viewportScrollY = 190, maxScrollY = 200, cellHeight = cellH)
        assertFalse(state.isScrolledBack(190, false, 200, cellH))
    }

    @Test
    fun localScrollClampsAtTopAndBottomBoundariesAndPreservesScrollUpDuringLiveOutput() {
        val state = LocalScrollBufferState()
        val cellH = 40f

        state.onSnapshot(10, true, overscanAbove = 10, overscanBelow = 0, maxScrollY = 10, cellHeight = cellH, remoteScroll = false)

        // New output pushes scrollback while user sits at bottom (offset == 0) -> offset stays 0.
        state.onSnapshot(15, true, overscanAbove = 15, overscanBelow = 0, maxScrollY = 15, cellHeight = cellH, remoteScroll = false)
        assertEquals(0f, state.offsetPx, 0.001f)

        // User scrolls up 5 rows (-200px) in client cache while live output appends 2 rows:
        // visual row (15 - 5 = 10) must stay anchored instead of snapping back to bottom!
        state.applyDragPx(deltaSnapY = 200f, overscanAbove = 15, overscanBelow = 0, viewportScrollY = 15, maxScrollY = 15, cellHeight = cellH)
        assertEquals(-200f, state.offsetPx, 0.001f)
        state.onSnapshot(17, true, overscanAbove = 17, overscanBelow = 0, maxScrollY = 17, cellHeight = cellH, remoteScroll = false)
        assertEquals(-280f, state.offsetPx, 0.001f) // 17 - 7 = 10 visual row preserved!

        // Scroll back to bottom then try to scroll past bottom -> clamps at 0.
        state.applyDragPx(deltaSnapY = -400f, overscanAbove = 17, overscanBelow = 0, viewportScrollY = 17, maxScrollY = 17, cellHeight = cellH)
        assertEquals(0f, state.offsetPx, 0.001f)
        val downPastBottom = state.applyDragPx(deltaSnapY = -120f, overscanAbove = 17, overscanBelow = 0, viewportScrollY = 17, maxScrollY = 17, cellHeight = cellH)
        assertTrue(downPastBottom.hitBoundary)
        assertEquals(0f, state.offsetPx, 0.001f)

        // Scrolling past top clamps to -17 * 40 and reports boundary.
        val upPastTop = state.applyDragPx(deltaSnapY = 1200f, overscanAbove = 17, overscanBelow = 0, viewportScrollY = 17, maxScrollY = 17, cellHeight = cellH)
        assertTrue(upPastTop.hitBoundary)
        assertEquals(-680f, state.offsetPx, 0.001f)
        assertEquals(-17, upPastTop.commitRows)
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
    fun touchVelocityEstimatorIsInvariantAcross60HzTo360HzAndRejectsStops() {
        val est = TouchVelocityEstimator()
        val maxVel = 24_000f

        // Simulate the exact same 9,000 px/s thumb flick across 60Hz, 120Hz, 240Hz, and 360Hz touch polling rates.
        fun simulateFlick(hz: Int, peakVel: Float = 9_000f, totalMs: Int = 110, peelMs: Int = 16): Float {
            est.reset()
            val dtMs = 1000.0 / hz
            var t = 0.0
            var y = 0.0
            var prevTMs = 0L
            while (t <= totalMs) {
                val curTMs = t.toLong()
                val stepSec = (curTMs - prevTMs) / 1000.0
                val v = when {
                    curTMs < 30L -> peakVel * (curTMs / 30.0)
                    peelMs <= 0 || curTMs <= totalMs - peelMs -> peakVel.toDouble()
                    else -> {
                        val frac = (curTMs - (totalMs - peelMs)).toDouble() / peelMs
                        peakVel * maxOf(0.25, (1.0 - frac).pow(1.3))
                    }
                }
                y += v * stepSec
                est.addSample(curTMs, y.toFloat())
                prevTMs = curTMs
                t += dtMs
            }
            return est.calculateVelocityPxPerSec(releaseTimeMs = prevTMs + 4L, maxVelocityPxPerSec = maxVel)
        }

        // Pure cruise flick: AOSP Impulse matches true ~9,000 px/s across all polling rates.
        val c60 = simulateFlick(60, peelMs = 0)
        val c120 = simulateFlick(120, peelMs = 0)
        val c240 = simulateFlick(240, peelMs = 0)
        val c360 = simulateFlick(360, peelMs = 0)
        assertTrue("60Hz cruise velocity out of range: $c60", c60 in 8_500f..9_200f)
        assertEquals(c60, c120, 250f)
        assertEquals(c60, c240, 250f)
        assertEquals(c60, c360, 250f)

        // Flick with tail peel-off preserves positive launch velocity across 60Hz..360Hz without
        // collapsing to 0 or flipping sign (unlike quadratic Lsq2 regression).
        val v60 = simulateFlick(60, peelMs = 16)
        val v120 = simulateFlick(120, peelMs = 16)
        val v240 = simulateFlick(240, peelMs = 16)
        val v360 = simulateFlick(360, peelMs = 16)
        assertTrue("60Hz peel velocity out of range: $v60", v60 > 4_000f)
        assertTrue("120Hz peel velocity out of range: $v120", v120 > 3_500f)
        assertTrue("240Hz peel velocity out of range: $v240", v240 > 2_500f)
        assertTrue("360Hz peel velocity out of range: $v360", v360 > 2_000f)

        // Holding still > 40ms before lift returns 0 (no accidental fling).
        est.reset()
        est.addSample(0L, 0f)
        est.addSample(16L, 120f)
        est.addSample(32L, 260f)
        assertEquals(0f, est.calculateVelocityPxPerSec(releaseTimeMs = 80L, maxVelocityPxPerSec = maxVel), 0.01f)

        // Intentionally braking to a near-stop for 40ms before lift returns 0.
        est.reset()
        est.addSample(0L, 0f)
        est.addSample(20L, 180f)
        est.addSample(40L, 360f)
        est.addSample(60L, 540f)
        est.addSample(75L, 542f)
        est.addSample(90L, 543f)
        est.addSample(105L, 544f)
        assertEquals(0f, est.calculateVelocityPxPerSec(releaseTimeMs = 109L, maxVelocityPxPerSec = maxVel), 0.01f)

        // Dragging down then flicking UP uses only the final upward flick direction.
        est.reset()
        est.addSample(0L, 0f)
        est.addSample(20L, 100f)
        est.addSample(40L, 200f)
        est.addSample(55L, 210f)
        est.addSample(70L, 130f)
        est.addSample(85L, 20f)
        est.addSample(100L, -110f)
        val vReverse = est.calculateVelocityPxPerSec(releaseTimeMs = 104L, maxVelocityPxPerSec = maxVel)
        assertTrue("Expected fast negative velocity after reversal, got $vReverse", vReverse < -6_000f)
    }

    @Test
    fun androidSplineFlingMatchesNativeAndroidOverScrollerPhysicsAndSuperLinearCurve() {
        // Side-by-side verification against native Android OverScroller / Compose SplineBasedDecay
        // at density = 3.0 (typical 480dpi flagship) and ViewConfiguration.getScrollFriction() = 0.015f.
        val physics = AndroidSplineFling(density = 3.0f, friction = 0.015f)

        val f2k = physics.createFling(2_000f)
        val f6k = physics.createFling(6_000f)
        val f12k = physics.createFling(12_000f)
        val f24k = physics.createFling(24_000f)

        // Exact alignment with native Android FlingCalculator distances & durations.
        assertEquals(288f, f2k.totalDistancePx, 3f)
        assertEquals(0.41f, f2k.durationSec, 0.02f)

        assertEquals(1_942f, f6k.totalDistancePx, 10f)
        assertEquals(0.92f, f6k.durationSec, 0.02f)

        assertEquals(6_471f, f12k.totalDistancePx, 20f)
        assertEquals(1.54f, f12k.durationSec, 0.02f)

        assertEquals(21_559f, f24k.totalDistancePx, 50f)
        assertEquals(2.57f, f24k.durationSec, 0.03f)

        // Non-linear physics: doubling velocity scales distance by 2^(D/(D-1)) ~= 3.332x (NOT linear 2.0x).
        val expectedDoubleRatio = 2.0.pow(
            AndroidSplineFling.DECELERATION_RATE.toDouble() / (AndroidSplineFling.DECELERATION_RATE.toDouble() - 1.0),
        ).toFloat()
        assertEquals(expectedDoubleRatio, f12k.totalDistancePx / f6k.totalDistancePx, 0.01f)
        assertEquals(expectedDoubleRatio, f24k.totalDistancePx / f12k.totalDistancePx, 0.01f)

        // Stock AOSP friction scale (1.0f = 0.015f) matches native Android ScrollView pixel-for-pixel.
        assertEquals(1.0f, AndroidSplineFling.TERMINAL_FRICTION_SCALE, 0.0001f)
        val terminalPhysics = AndroidSplineFling(
            density = 3.0f,
            friction = AndroidSplineFling.DEFAULT_SCROLL_FRICTION * AndroidSplineFling.TERMINAL_FRICTION_SCALE,
        )
        val termNormal = terminalPhysics.createFling(5_000f)
        val termFast = terminalPhysics.createFling(10_000f)
        assertEquals(physics.createFling(5_000f).totalDistancePx, termNormal.totalDistancePx, 0.01f)
        assertEquals(expectedDoubleRatio, termFast.totalDistancePx / termNormal.totalDistancePx, 0.01f)

        // Cubic Bézier trajectory: starts at 0 with full release velocity, coasts smoothly, stops at 0.
        assertEquals(0f, f12k.positionAt(0f), 0.01f)
        assertEquals(12_000f, f12k.velocityAt(0f), 150f)
        assertEquals(f12k.totalDistancePx, f12k.positionAt(f12k.durationSec), 0.01f)
        assertEquals(0f, f12k.velocityAt(f12k.durationSec), 0.01f)
        assertTrue(f12k.positionAt(f12k.durationSec * 0.25f) > f12k.totalDistancePx * 0.55f)
        assertTrue(f12k.velocityAt(f12k.durationSec * 0.1f) > 10_000f)

        // Sign symmetry for upward (-v) vs downward (+v) flings.
        val fNeg = physics.createFling(-12_000f)
        assertEquals(-f12k.positionAt(0.5f), fNeg.positionAt(0.5f), 0.01f)
        assertEquals(-f12k.velocityAt(0.5f), fNeg.velocityAt(0.5f), 0.01f)
    }

    @Test
    fun consecutiveSameDirectionFlicksAccumulateMomentumAndResetOnPauseOrReversal() {
        val physics = AndroidSplineFling(
            density = 3.0f,
            friction = AndroidSplineFling.DEFAULT_SCROLL_FRICTION * AndroidSplineFling.TERMINAL_FRICTION_SCALE,
        )
        val momentum = FlingMomentumAccumulator()
        val minVel = 150f
        val maxSingle = 24_000f

        // 4 rapid flicks of identical finger force (6,000 px/s), catching each fling 220ms after release.
        var nowMs = 1_000L
        val distances = mutableListOf<Float>()
        val launchVelocities = mutableListOf<Float>()
        var activeVel = 0f
        for (i in 0 until 4) {
            momentum.onTouchDown(activeVel, nowMs)
            nowMs += 110L
            val launch = momentum.resolveLaunchVelocity(6_000f, nowMs, minVel, maxSingle)
            val fling = physics.createFling(launch)
            launchVelocities += launch
            distances += fling.totalDistancePx
            nowMs += 220L
            activeVel = fling.velocityAt(0.22f)
        }

        // First flick matches single flick; each consecutive flick accelerates smoothly.
        assertEquals(6_000f, launchVelocities[0], 0.01f)
        assertTrue("v1=${launchVelocities[1]}", launchVelocities[1] > 8_800f)
        assertTrue("v2=${launchVelocities[2]}", launchVelocities[2] > 11_000f)
        assertTrue("v3=${launchVelocities[3]}", launchVelocities[3] > 12_500f)
        assertTrue("d1=${distances[1]} d0=${distances[0]}", distances[1] > distances[0] * 1.8f)
        assertTrue("d2=${distances[2]} d1=${distances[1]}", distances[2] > distances[1] * 1.3f)
        assertTrue("d3=${distances[3]} d0=${distances[0]}", distances[3] > distances[0] * 3.5f)

        // Chaining a flick shortly after a previous fling finishes still carries decaying tail momentum.
        momentum.clear()
        momentum.onFlingFinished(launchVelocityPxPerSec = 8_000f, nowMs = 5_000L, hitBoundary = false)
        momentum.onTouchDown(activeFlingVelocityPxPerSec = 0f, nowMs = 5_100L)
        val chained = momentum.resolveLaunchVelocity(6_000f, nowMs = 5_180L, minVel, maxSingle)
        assertTrue("Expected post-fling grace boost > 7,500 px/s, got $chained", chained > 7_500f)

        // Boundary hit does NOT carry tail momentum.
        momentum.onFlingFinished(launchVelocityPxPerSec = 8_000f, nowMs = 6_000L, hitBoundary = true)
        momentum.onTouchDown(activeFlingVelocityPxPerSec = 0f, nowMs = 6_050L)
        assertEquals(6_000f, momentum.resolveLaunchVelocity(6_000f, nowMs = 6_120L, minVel, maxSingle), 0.01f)

        // Opposite-direction drag immediately discards carried momentum.
        momentum.onTouchDown(18_000f, nowMs)
        momentum.onDragDelta(-30f, cancelSlopPx = 24f)
        assertEquals(0f, momentum.carriedVelocityPxPerSec, 0.01f)
        val afterReverse = momentum.resolveLaunchVelocity(-8_000f, nowMs + 80L, minVel, maxSingle)
        assertEquals(-8_000f, afterReverse, 0.01f)

        // Holding finger longer than carry window expires momentum.
        momentum.onTouchDown(18_000f, nowMs)
        val afterHold = momentum.resolveLaunchVelocity(8_000f, nowMs + 600L, minVel, maxSingle)
        assertEquals(8_000f, afterHold, 0.01f)

        // Accumulated velocity stays safely capped at maxSingle * 2.5x.
        momentum.onTouchDown(55_000f, nowMs)
        val capped = momentum.resolveLaunchVelocity(24_000f, nowMs + 80L, minVel, maxSingle)
        assertEquals(maxSingle * FlingMomentumAccumulator.DEFAULT_MAX_VELOCITY_MULTIPLIER, capped, 0.01f)
    }

    @Test
    fun highSpeedAccumulatedFlingNeverClampsAgainst64RowOverscanRunway() {
        val physics = AndroidSplineFling(
            density = 3.0f,
            friction = AndroidSplineFling.DEFAULT_SCROLL_FRICTION * AndroidSplineFling.TERMINAL_FRICTION_SCALE,
        )
        val state = LocalScrollBufferState()
        val cellH = 46f
        val overscanCap = 64
        val maxScrollY = 3_000
        var vpScrollY = maxScrollY

        state.onSnapshot(
            viewportScrollY = vpScrollY,
            viewportAtBottom = true,
            overscanAbove = overscanCap,
            overscanBelow = 0,
            maxScrollY = maxScrollY,
            cellHeight = cellH,
            remoteScroll = false,
        )

        // Simulate a 36,000 px/s accumulated fling (~1,440 rows) at 120fps with 2-frame (~16.6ms)
        // background Ghostty snapshot latency.
        val fling = physics.createFling(36_000f)
        val dt = 1f / 120f
        var t = 0f
        var prevPos = 0f
        val inFlightCommits = ArrayDeque<Pair<Int, Int>>() // (deliverAtFrame, deltaRows)
        var frame = 0
        var totalRefills = 0

        while (t < fling.durationSec) {
            frame++
            t += dt
            while (inFlightCommits.isNotEmpty() && inFlightCommits.first().first <= frame) {
                val (_, deltaRows) = inFlightCommits.removeFirst()
                vpScrollY = (vpScrollY + deltaRows).coerceIn(0, maxScrollY)
                state.onSnapshot(
                    viewportScrollY = vpScrollY,
                    viewportAtBottom = vpScrollY >= maxScrollY,
                    overscanAbove = minOf(overscanCap, vpScrollY),
                    overscanBelow = minOf(overscanCap, maxScrollY - vpScrollY),
                    maxScrollY = maxScrollY,
                    cellHeight = cellH,
                    remoteScroll = false,
                )
            }

            val pos = fling.positionAt(t)
            val deltaPx = pos - prevPos
            prevPos = pos
            val overscanAbove = minOf(overscanCap, vpScrollY)
            val overscanBelow = minOf(overscanCap, maxScrollY - vpScrollY)
            val step = state.applyDragPx(
                deltaSnapY = deltaPx,
                overscanAbove = overscanAbove,
                overscanBelow = overscanBelow,
                viewportScrollY = vpScrollY,
                maxScrollY = maxScrollY,
                cellHeight = cellH,
            )
            if (step.commitRows != 0) {
                totalRefills++
                inFlightCommits.addLast((frame + 2) to step.commitRows)
            }

            // Render offset must NEVER clamp against overscan bounds on any single frame!
            val rendered = state.renderOffsetPx(overscanAbove, overscanBelow, cellH)
            assertEquals(
                "Frame $frame clamped overscan (offset=${state.offsetPx}, rendered=$rendered)",
                state.offsetPx,
                rendered,
                0.01f,
            )
        }
        val expectedRows = (fling.totalDistancePx / cellH).toInt()
        assertTrue("Expected periodic background overscan refills, got $totalRefills", totalRefills in 40..120)
        assertTrue(
            "Expected ~$expectedRows rows traveled, got ${maxScrollY - vpScrollY}",
            abs((maxScrollY - vpScrollY) - expectedRows) < 30,
        )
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
