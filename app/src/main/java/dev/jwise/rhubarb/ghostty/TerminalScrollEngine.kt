package dev.jwise.rhubarb.ghostty

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Pure-Kotlin smooth scrolling primitives for the Ghostty terminal canvas:
 * 1. [LocalScrollBufferState] — 120fps client-side sub-pixel scrolling across a snapshot's cached
 *    overscan rows, with seamless background viewport refills and zero visual jump on rebase.
 * 2. [RemoteWheelCoalescer] — merges bursty remote wheel events for alt-screen / mouse-reporting
 *    TUIs so slow SSH links never accumulate multi-second RPC queues.
 * 3. [TouchVelocityEstimator] — polling-rate-invariant (60Hz–480Hz) touch velocity estimator
 *    immune to Compose's 20-sample Lsq2 ring-buffer truncation and thumb peel-off collapse.
 * 4. [AndroidSplineFling] — exact AOSP `OverScroller` / Compose `SplineBasedFloatDecayAnimationSpec`
 *    physics curve (super-linear distance D ~ |v|^1.736 and cubic Bézier deceleration spline).
 * 5. [FlingMomentumAccumulator] — carries residual fling velocity across quick consecutive
 *    same-direction flicks so repeated swipes accelerate smoothly through long histories.
 */
internal data class LocalScrollStep(
    /** Rows to commit asynchronously to Ghostty's scrollback viewport (`0` if staying within cache). */
    val commitRows: Int,
    /** True when scrolling hit the top or bottom limit of the terminal's scrollback history. */
    val hitBoundary: Boolean,
)

internal class LocalScrollBufferState {
    /**
     * Logical sub-viewport pixel offset relative to the current snapshot's `viewportScrollY`.
     * Negative values mean scrolled UP into older history (text shifts downward); positive values
     * mean scrolled DOWN toward newer output (text shifts upward).
     */
    var offsetPx: Float = 0f
        private set

    /** Rows already dispatched via `scrollLocal(...)` whose updated snapshot has not landed yet. */
    var pendingCommitRows: Int = 0
        private set

    private var lastViewportScrollY: Int = 0
    private var lastViewportAtBottom: Boolean = true
    private var initialized: Boolean = false
    private var settleSnapPending: Boolean = false

    fun reset() {
        offsetPx = 0f
        pendingCommitRows = 0
        settleSnapPending = false
    }

    /** True when the client visual viewport is scrolled above the bottom of local scrollback. */
    fun isScrolledBack(
        viewportScrollY: Int,
        viewportAtBottom: Boolean,
        maxScrollY: Int,
        cellHeight: Float,
    ): Boolean {
        if (maxScrollY <= 0) return false
        if (cellHeight <= 0f) return !viewportAtBottom
        val visualRow = viewportScrollY + offsetPx / cellHeight
        return visualRow < maxScrollY - 0.5f
    }

    /** Pixel offset clamped to the rows actually materialized in the current snapshot's overscan buffer. */
    fun renderOffsetPx(overscanAbove: Int, overscanBelow: Int, cellHeight: Float): Float {
        if (cellHeight <= 0f) return 0f
        val minPx = -overscanAbove * cellHeight
        val maxPx = overscanBelow * cellHeight
        return offsetPx.coerceIn(minPx, maxPx)
    }

    /**
     * Reconcile [offsetPx] when a new snapshot lands so background viewport shifts preserve the
     * exact visual row on screen without jumping.
     */
    fun onSnapshot(
        viewportScrollY: Int,
        viewportAtBottom: Boolean,
        overscanAbove: Int,
        overscanBelow: Int,
        maxScrollY: Int,
        cellHeight: Float,
        remoteScroll: Boolean,
    ) {
        if (remoteScroll && viewportAtBottom) {
            reset()
            lastViewportScrollY = viewportScrollY
            lastViewportAtBottom = viewportAtBottom
            initialized = true
            return
        }
        if (!initialized || cellHeight <= 0f) {
            lastViewportScrollY = viewportScrollY
            lastViewportAtBottom = viewportAtBottom
            initialized = true
            return
        }

        val vpDelta = viewportScrollY - lastViewportScrollY
        lastViewportScrollY = viewportScrollY
        lastViewportAtBottom = viewportAtBottom

        if (vpDelta != 0) {
            if (pendingCommitRows != 0) {
                offsetPx -= vpDelta * cellHeight
                pendingCommitRows = remainingAfterCommit(pendingCommitRows, vpDelta)
                if (settleSnapPending && pendingCommitRows == 0) {
                    offsetPx = 0f
                    settleSnapPending = false
                }
            } else if (offsetPx < 0f && vpDelta > 0) {
                // User has already scrolled up in client cache while live output appended rows:
                // keep their visual row anchored instead of snapping back to bottom.
                offsetPx -= vpDelta * cellHeight
            } else if (viewportAtBottom) {
                offsetPx = 0f
                settleSnapPending = false
            }
        } else if (settleSnapPending && pendingCommitRows == 0) {
            offsetPx = 0f
            settleSnapPending = false
        }

        if (viewportScrollY <= 0 && pendingCommitRows < 0) pendingCommitRows = 0
        if (viewportAtBottom && pendingCommitRows > 0) pendingCommitRows = 0

        val minLogicalPx = -max(viewportScrollY, overscanAbove) * cellHeight
        val maxLogicalPx = max(maxScrollY - viewportScrollY, overscanBelow) * cellHeight
        offsetPx = offsetPx.coerceIn(minLogicalPx, maxLogicalPx)
    }

    /**
     * Apply a vertical finger/fling displacement [deltaSnapY] in snapshot pixels (`> 0` = finger
     * moved down, revealing older history above). Returns rows to commit asynchronously (if any).
     */
    fun applyDragPx(
        deltaSnapY: Float,
        overscanAbove: Int,
        overscanBelow: Int,
        viewportScrollY: Int,
        maxScrollY: Int,
        cellHeight: Float,
    ): LocalScrollStep {
        if (cellHeight <= 0f || deltaSnapY == 0f) return LocalScrollStep(0, hitBoundary = false)
        settleSnapPending = false

        val minLogicalPx = -max(viewportScrollY, overscanAbove) * cellHeight
        val maxLogicalPx = max(maxScrollY - viewportScrollY, overscanBelow) * cellHeight
        val raw = offsetPx - deltaSnapY
        val clamped = raw.coerceIn(minLogicalPx, maxLogicalPx)
        val hitBoundary = (raw < minLogicalPx && deltaSnapY > 0f) || (raw > maxLogicalPx && deltaSnapY < 0f)
        offsetPx = clamped

        val currentRows = (offsetPx / cellHeight).toInt()
        val uncommittedRows = currentRows - pendingCommitRows
        if (uncommittedRows == 0) return LocalScrollStep(0, hitBoundary)

        val relevantOverscan = if (uncommittedRows < 0) overscanAbove else overscanBelow
        // Trigger background viewport refill after 1/4 of overscan (e.g. 16 of 64 rows), leaving
        // 3/4 of pre-rendered runway so even accumulated 48,000 px/s flings never hit the edge.
        val refillThreshold = max(1, relevantOverscan / 4)
        val moreBeyondCache = if (uncommittedRows < 0) {
            viewportScrollY > overscanAbove
        } else {
            (maxScrollY - viewportScrollY) > overscanBelow
        }
        val shouldCommit = abs(uncommittedRows) >= refillThreshold ||
            (moreBeyondCache && abs(offsetPx) >= relevantOverscan * cellHeight)

        return if (shouldCommit) {
            pendingCommitRows += uncommittedRows
            LocalScrollStep(uncommittedRows, hitBoundary)
        } else {
            LocalScrollStep(0, hitBoundary)
        }
    }

    /**
     * Commit any remaining fractional/cached offset when dragging or flinging finishes so
     * Ghostty's viewport, `viewportAtBottom`, and text selection stay aligned on exact rows.
     */
    fun settle(cellHeight: Float): Int {
        if (cellHeight <= 0f) {
            reset()
            return 0
        }
        val targetRows = (offsetPx / cellHeight).roundToInt()
        val commit = targetRows - pendingCommitRows
        if (commit != 0) {
            pendingCommitRows += commit
            settleSnapPending = true
            return commit
        }
        if (pendingCommitRows == 0) {
            offsetPx = 0f
            settleSnapPending = false
        } else {
            settleSnapPending = true
        }
        return 0
    }

    private fun remainingAfterCommit(pending: Int, vpDelta: Int): Int {
        if (pending == 0 || vpDelta == 0) return pending
        if ((pending > 0 && vpDelta > 0) || (pending < 0 && vpDelta < 0)) {
            val rem = pending - vpDelta
            return if ((pending > 0 && rem < 0) || (pending < 0 && rem > 0)) 0 else rem
        }
        return pending
    }
}

internal data class WheelBatch(
    val lines: Int,
    val col: Int,
    val row: Int,
)

/**
 * Thread-safe coalescer for host-side wheel RPCs (`block.event` `type: "wheel"`).
 *
 * Guarantees at most one scheduled drain at a time while merging all intermediate line deltas into
 * one batched RPC. Reversing scroll direction immediately cancels stale opposite-direction backlog.
 */
class RemoteWheelCoalescer(
    private val maxLinesPerBatch: Int = 64,
) {
    private val lock = Any()
    private var pendingLines: Int = 0
    private var latestCol: Int = 0
    private var latestRow: Int = 0
    private var scheduled: Boolean = false

    fun enqueue(lines: Int, col: Int, row: Int, onSchedule: () -> Unit) {
        if (lines == 0) return
        val shouldSchedule: Boolean
        synchronized(lock) {
            // Reversing direction discards stale opposite-direction queued momentum for instant response.
            if ((pendingLines > 0 && lines < 0) || (pendingLines < 0 && lines > 0)) {
                pendingLines = lines
            } else {
                pendingLines += lines
            }
            latestCol = col
            latestRow = row
            shouldSchedule = !scheduled
            if (shouldSchedule) scheduled = true
        }
        if (shouldSchedule) onSchedule()
    }

    internal fun takeBatch(): WheelBatch? = synchronized(lock) {
        if (pendingLines == 0) {
            scheduled = false
            return null
        }
        val batch = pendingLines.coerceIn(-maxLinesPerBatch, maxLinesPerBatch)
        pendingLines -= batch
        WheelBatch(batch, latestCol, latestRow)
    }

    /** Called after sending a batch to check whether more coalesced lines arrived while in flight. */
    fun markBatchDoneAndCheckMore(): Boolean = synchronized(lock) {
        if (pendingLines != 0) {
            true
        } else {
            scheduled = false
            false
        }
    }

    fun cancel() = synchronized(lock) {
        pendingLines = 0
        scheduled = false
    }
}

/**
 * Allocation-free, polling-rate-invariant vertical touch velocity estimator implementing AOSP's
 * native Android 14+ `VelocityTracker` `IMPULSE` kinetic-energy strategy.
 *
 * Matches `android.widget.ScrollView` / `RecyclerView` / `OverScroller` velocity directly across
 * 60Hz–480Hz digitizers while rejecting pauses (`> 40ms`), stationary holds, and pre-reversal
 * samples without Lsq2 quadratic parabola collapse.
 */
internal class TouchVelocityEstimator {
    private val times = LongArray(CAPACITY)
    private val ys = FloatArray(CAPACITY)
    private var head: Int = -1
    private var count: Int = 0
    private var lastSampleTimeMs: Long = Long.MIN_VALUE

    // Reusable scratch buffers for zero-allocation velocity calculation.
    private val winTimes = LongArray(CAPACITY)
    private val winYs = FloatArray(CAPACITY)

    fun reset() {
        head = -1
        count = 0
        lastSampleTimeMs = Long.MIN_VALUE
    }

    fun addSample(timeMs: Long, yPx: Float) {
        if (count > 0) {
            if (timeMs < lastSampleTimeMs) return
            if (timeMs == lastSampleTimeMs) {
                ys[head] = yPx
                return
            }
        }
        head = (head + 1) % CAPACITY
        times[head] = timeMs
        ys[head] = yPx
        if (count < CAPACITY) count++
        lastSampleTimeMs = timeMs
    }

    fun calculateVelocityPxPerSec(releaseTimeMs: Long, maxVelocityPxPerSec: Float): Float {
        if (count < 2 || maxVelocityPxPerSec <= 0f) return 0f
        if (releaseTimeMs - lastSampleTimeMs > PAUSE_STOP_MS) return 0f

        // 1. Collect newest-to-oldest within HORIZON_MS (100ms), stopping at any > 40ms gap.
        val tLast = times[head]
        var winCount = 0
        var prevT = tLast
        for (k in 0 until count) {
            val idx = (head - k + CAPACITY) % CAPACITY
            val t = times[idx]
            if (tLast - t > HORIZON_MS) break
            if (k > 0 && prevT - t > PAUSE_STOP_MS) break
            winTimes[winCount] = t
            winYs[winCount] = ys[idx]
            winCount++
            prevT = t
        }
        if (winCount < 2) return 0f

        // Reverse in place to chronological order (oldest -> newest).
        var lo = 0
        var hi = winCount - 1
        while (lo < hi) {
            val tt = winTimes[lo]; winTimes[lo] = winTimes[hi]; winTimes[hi] = tt
            val ty = winYs[lo]; winYs[lo] = winYs[hi]; winYs[hi] = ty
            lo++; hi--
        }

        // 2. Reject intentional braking (finger nearly stopped over final ~35ms).
        var tailIdx = winCount - 1
        while (tailIdx > 0 && (tLast - winTimes[tailIdx]) < BRAKE_WINDOW_MS) {
            tailIdx--
        }
        val tailDtSec = (tLast - winTimes[tailIdx]) / 1000f
        if (tailDtSec >= MIN_BRAKE_DT_SEC) {
            val tailVel = abs(winYs[winCount - 1] - winYs[tailIdx]) / tailDtSec
            if (tailVel < BRAKE_STOP_VEL_PX_PER_SEC) return 0f
        }

        // 3. Exact AOSP Impulse kinetic-energy integration (frameworks/native VelocityTracker.cpp).
        var work = 0.0
        var validSegments = 0
        for (i in 0 until winCount - 1) {
            val dtSec = (winTimes[i + 1] - winTimes[i]) / 1000.0
            if (dtSec <= 0.0) continue
            val vPrev = kineticEnergyToVelocity(work)
            val vCurr = (winYs[i + 1] - winYs[i]) / dtSec
            work += (vCurr - vPrev) * abs(vCurr)
            if (validSegments == 0) {
                work *= 0.5
            }
            validSegments++
        }
        if (validSegments == 0) return 0f
        val velocity = kineticEnergyToVelocity(work).toFloat()
        return velocity.coerceIn(-maxVelocityPxPerSec, maxVelocityPxPerSec)
    }

    private fun kineticEnergyToVelocity(work: Double): Double =
        sign(work) * kotlin.math.sqrt(2.0 * abs(work))

    private companion object {
        const val CAPACITY: Int = 128
        const val HORIZON_MS: Long = 100L
        const val PAUSE_STOP_MS: Long = 40L
        const val BRAKE_WINDOW_MS: Long = 35L
        const val MIN_BRAKE_DT_SEC: Float = 0.032f
        const val BRAKE_STOP_VEL_PX_PER_SEC: Float = 150f
    }
}

/**
 * Immutable trajectory of one Android spline fling (`OverScroller` / `SplineBasedFloatDecayAnimationSpec`).
 *
 * All distances and velocities are in canvas pixels (`> 0` = finger flicked downward, revealing older
 * scrollback above; `< 0` = finger flicked upward, scrolling toward newer output).
 */
internal data class SplineFlingState(
    val initialVelocityPxPerSec: Float,
    val totalDistancePx: Float,
    val durationSec: Float,
) {
    val isFinishedImmediately: Boolean get() = durationSec <= 0f || totalDistancePx <= 0f

    fun isFinished(elapsedSec: Float): Boolean = isFinishedImmediately || elapsedSec >= durationSec

    /** Signed cumulative canvas pixel displacement at [elapsedSec] since fling start. */
    fun positionAt(elapsedSec: Float): Float {
        if (isFinishedImmediately || elapsedSec <= 0f) return 0f
        if (elapsedSec >= durationSec) return sign(initialVelocityPxPerSec) * totalDistancePx
        val (distCoef, _) = AndroidSplineFling.sampleSpline(elapsedSec / durationSec)
        return sign(initialVelocityPxPerSec) * totalDistancePx * distCoef
    }

    /** Signed instantaneous velocity in canvas px/s at [elapsedSec] since fling start. */
    fun velocityAt(elapsedSec: Float): Float {
        if (isFinishedImmediately || elapsedSec >= durationSec) return 0f
        if (elapsedSec <= 0f) return initialVelocityPxPerSec
        val (_, velCoef) = AndroidSplineFling.sampleSpline(elapsedSec / durationSec)
        return sign(initialVelocityPxPerSec) * velCoef * totalDistancePx / durationSec
    }
}

/**
 * Pure-Kotlin implementation of Android's native `OverScroller` / Compose
 * `SplineBasedFloatDecayAnimationSpec` (`FlingCalculator` + `AndroidFlingSpline`).
 *
 * Produces the exact super-linear distance curve (`D ~ |v|^1.736`) and cubic Bézier deceleration
 * profile used by Android `ScrollView`, `RecyclerView`, and Compose `LazyColumn` for the given
 * screen [density] and scroll [friction].
 *
 * Using `friction = ViewConfiguration.getScrollFriction() * TERMINAL_FRICTION_SCALE` (`~0.0084f`)
 * keeps the exact Android spline physics while matching modern flagship Android / Chrome / OneUI
 * glide distance on dense terminal scrollback.
 */
internal class AndroidSplineFling(
    private val density: Float,
    private val friction: Float = DEFAULT_SCROLL_FRICTION,
) {
    private val physicalCoeff: Float = computeDeceleration(density)

    fun createFling(initialVelocityPxPerSec: Float): SplineFlingState {
        val absVel = abs(initialVelocityPxPerSec)
        if (absVel < 1f || density <= 0f || friction <= 0f) {
            return SplineFlingState(0f, 0f, 0f)
        }
        val l = ln(INFLECTION * absVel.toDouble() / (friction * physicalCoeff).toDouble())
        val decelMinusOne = DECELERATION_RATE.toDouble() - 1.0
        val distance = (friction * physicalCoeff * exp((DECELERATION_RATE / decelMinusOne) * l)).toFloat()
        val durationSec = exp(l / decelMinusOne).toFloat()
        if (!distance.isFinite() || !durationSec.isFinite() || distance <= 0f || durationSec <= 0f) {
            return SplineFlingState(0f, 0f, 0f)
        }
        return SplineFlingState(
            initialVelocityPxPerSec = initialVelocityPxPerSec,
            totalDistancePx = distance,
            durationSec = durationSec,
        )
    }

    internal companion object {
        const val DEFAULT_SCROLL_FRICTION: Float = 0.015f

        /**
         * Exact stock AOSP friction scale (`1.0f` = `ViewConfiguration.getScrollFriction()` = `0.015f`)
         * so terminal flings match native Android `ScrollView` / `OverScroller` pixel-for-pixel.
         */
        const val TERMINAL_FRICTION_SCALE: Float = 1.0f

        private const val NB_SAMPLES: Int = 100
        private const val INFLECTION: Float = 0.35f
        private const val START_TENSION: Float = 0.5f
        private const val END_TENSION: Float = 1.0f
        private const val P1: Float = START_TENSION * INFLECTION
        private const val P2: Float = 1.0f - END_TENSION * (1.0f - INFLECTION)
        private const val GRAVITY_INCHES_PER_SEC2: Float = 386.0878f
        private const val MDPI_DPI: Float = 160f
        private const val VISCOUS_FLUID_SCALE: Float = 0.84f
        val DECELERATION_RATE: Float = (ln(0.78) / ln(0.9)).toFloat()

        private val splinePositions = FloatArray(NB_SAMPLES + 1).also { positions ->
            var xMin = 0f
            for (i in 0 until NB_SAMPLES) {
                val alpha = i.toFloat() / NB_SAMPLES
                var xMax = 1f
                var x: Float
                var coef: Float
                while (true) {
                    x = xMin + (xMax - xMin) / 2f
                    coef = 3f * x * (1f - x)
                    val tx = coef * ((1f - x) * P1 + x * P2) + x * x * x
                    if (abs(tx - alpha) < 1e-5f) break
                    if (tx > alpha) xMax = x else xMin = x
                }
                positions[i] = coef * ((1f - x) * START_TENSION + x) + x * x * x
            }
            positions[0] = 0f
            positions[NB_SAMPLES] = 1f
        }

        private fun computeDeceleration(density: Float): Float =
            GRAVITY_INCHES_PER_SEC2 * MDPI_DPI * VISCOUS_FLUID_SCALE * density

        /** Returns `(distanceCoefficient, velocityCoefficient)` for normalized spline time `t in 0..1`. */
        fun sampleSpline(t: Float): Pair<Float, Float> {
            val clamped = t.coerceIn(0f, 1f)
            val index = (NB_SAMPLES * clamped).toInt()
            if (index >= NB_SAMPLES) return 1f to 0f
            val tInf = index.toFloat() / NB_SAMPLES
            val tSup = (index + 1).toFloat() / NB_SAMPLES
            val dInf = splinePositions[index]
            val dSup = splinePositions[index + 1]
            val velCoef = (dSup - dInf) / (tSup - tInf)
            val distCoef = dInf + (clamped - tInf) * velCoef
            return distCoef to velCoef
        }
    }
}

/**
 * Carries residual fling velocity across rapid consecutive flicks in the same direction.
 *
 * - Single flick: exact native Android velocity (`<= maxSingleFlingVelocityPxPerSec`).
 * - Repeated quick flicks in the same direction (catching an active fling, or chaining within
 *   [postFlingGraceMs] of a fling finishing): adds `carriedVelocity * carryFactor`, capped at
 *   `maxSingleFlingVelocityPxPerSec * maxVelocityMultiplier`, so scroll speed ramps smoothly.
 * - Tapping to stop, pausing longer than [maxCarryHoldMs], hitting a boundary, or reversing
 *   direction clears momentum immediately.
 */
internal class FlingMomentumAccumulator(
    private val carryFactor: Float = DEFAULT_CARRY_FACTOR,
    private val maxCarryHoldMs: Long = DEFAULT_MAX_CARRY_HOLD_MS,
    private val postFlingGraceMs: Long = DEFAULT_POST_FLING_GRACE_MS,
    private val maxVelocityMultiplier: Float = DEFAULT_MAX_VELOCITY_MULTIPLIER,
) {
    var carriedVelocityPxPerSec: Float = 0f
        private set
    private var caughtAtMs: Long = 0L
    private var oppositeDragPx: Float = 0f
    private var lastEndedLaunchVelocity: Float = 0f
    private var lastEndedAtMs: Long = Long.MIN_VALUE

    /** Record when a fling completes naturally so an immediately chained flick still builds speed. */
    fun onFlingFinished(launchVelocityPxPerSec: Float, nowMs: Long, hitBoundary: Boolean) {
        if (hitBoundary || abs(launchVelocityPxPerSec) < 1f) {
            lastEndedLaunchVelocity = 0f
            lastEndedAtMs = Long.MIN_VALUE
        } else {
            lastEndedLaunchVelocity = launchVelocityPxPerSec
            lastEndedAtMs = nowMs
        }
    }

    fun onTouchDown(activeFlingVelocityPxPerSec: Float, nowMs: Long) {
        if (abs(activeFlingVelocityPxPerSec) >= 1f) {
            carriedVelocityPxPerSec = activeFlingVelocityPxPerSec
            caughtAtMs = nowMs
            oppositeDragPx = 0f
            lastEndedLaunchVelocity = 0f
            lastEndedAtMs = Long.MIN_VALUE
            return
        }
        val sinceEnd = nowMs - lastEndedAtMs
        if (lastEndedLaunchVelocity != 0f && sinceEnd in 0L..postFlingGraceMs) {
            val decay = 1f - (sinceEnd.toFloat() / postFlingGraceMs.toFloat())
            carriedVelocityPxPerSec = lastEndedLaunchVelocity * POST_FLING_TAIL_FRACTION * decay
            caughtAtMs = nowMs
            oppositeDragPx = 0f
            lastEndedLaunchVelocity = 0f
            lastEndedAtMs = Long.MIN_VALUE
        } else {
            clear()
        }
    }

    /** Discard carried momentum immediately if the user drags back in the opposite direction. */
    fun onDragDelta(deltaCanvasY: Float, cancelSlopPx: Float) {
        val carried = carriedVelocityPxPerSec
        if (carried == 0f || deltaCanvasY == 0f) return
        if (sign(deltaCanvasY) != sign(carried)) {
            oppositeDragPx += abs(deltaCanvasY)
            if (oppositeDragPx > cancelSlopPx) {
                clear()
            }
        } else {
            oppositeDragPx = 0f
        }
    }

    /**
     * Resolve the final fling launch velocity on finger release, combining [releaseVelocityPxPerSec]
     * with any eligible carried velocity and clearing the carried slot.
     */
    fun resolveLaunchVelocity(
        releaseVelocityPxPerSec: Float,
        nowMs: Long,
        minFlingVelocityPxPerSec: Float,
        maxSingleFlingVelocityPxPerSec: Float,
    ): Float {
        val carried = carriedVelocityPxPerSec
        val elapsedMs = nowMs - caughtAtMs
        clear()

        val clampedRelease = releaseVelocityPxPerSec.coerceIn(
            -maxSingleFlingVelocityPxPerSec,
            maxSingleFlingVelocityPxPerSec,
        )
        if (abs(clampedRelease) < minFlingVelocityPxPerSec) return 0f

        val sameDirection = carried != 0f && sign(clampedRelease) == sign(carried)
        val withinWindow = elapsedMs in 0L..maxCarryHoldMs
        if (!sameDirection || !withinWindow) return clampedRelease

        val boosted = clampedRelease + carried * carryFactor
        val maxAccumulated = maxSingleFlingVelocityPxPerSec * maxVelocityMultiplier
        return boosted.coerceIn(-maxAccumulated, maxAccumulated)
    }

    fun clear() {
        carriedVelocityPxPerSec = 0f
        caughtAtMs = 0L
        oppositeDragPx = 0f
        lastEndedLaunchVelocity = 0f
        lastEndedAtMs = Long.MIN_VALUE
    }

    companion object {
        const val DEFAULT_CARRY_FACTOR: Float = 0.90f
        const val DEFAULT_MAX_CARRY_HOLD_MS: Long = 450L
        const val DEFAULT_POST_FLING_GRACE_MS: Long = 300L
        const val DEFAULT_MAX_VELOCITY_MULTIPLIER: Float = 2.5f
        private const val POST_FLING_TAIL_FRACTION: Float = 0.45f
    }
}
