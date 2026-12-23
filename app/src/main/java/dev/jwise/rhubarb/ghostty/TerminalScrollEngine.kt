package dev.jwise.rhubarb.ghostty

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure-Kotlin smooth scrolling primitives for the Ghostty terminal canvas:
 * 1. [LocalScrollBufferState] — 120fps client-side sub-pixel scrolling across a snapshot's cached
 *    overscan rows, with seamless background viewport refills and zero visual jump on rebase.
 * 2. [RemoteWheelCoalescer] — merges bursty remote wheel events for alt-screen / mouse-reporting
 *    TUIs so slow SSH links never accumulate multi-second RPC queues.
 * 3. [FlingPhysics] — frame-rate-independent analytic exponential decay for kinetic flings.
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
        val refillThreshold = max(1, relevantOverscan / 2)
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
    private val maxLinesPerBatch: Int = 24,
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

/** Frame-rate-independent analytic exponential decay for touch fling animations. */
internal object FlingPhysics {
    /** Deceleration rate in s^-1 (~3.4 gives crisp Android-like coasting of ~0.7–1.1s). */
    const val FRICTION: Float = 3.4f

    /** Stop animating once speed falls below this threshold (in canvas px/s). */
    const val STOP_VELOCITY_PX_PER_SEC: Float = 45f

    /** Advance velocity over [dtSec] and return `(displacementPx, nextVelocityPxPerSec)`. */
    fun step(velocityPxPerSec: Float, dtSec: Float, friction: Float = FRICTION): Pair<Float, Float> {
        if (dtSec <= 0f || velocityPxPerSec == 0f) return 0f to velocityPxPerSec
        val decay = exp((-friction * dtSec).toDouble()).toFloat()
        val displacement = velocityPxPerSec * (1f - decay) / friction
        val nextVelocity = velocityPxPerSec * decay
        return displacement to nextVelocity
    }
}
