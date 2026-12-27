package dev.jwise.rhubarb.ghostty

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Immutable cached snapshot of a single terminal row (exact Ghostty-rendered cells & styling),
 * used by [RemoteScrollViewportState] to render smooth 60/120fps client-side sub-pixel scrolling
 * over alt-screen / mouse-reporting TUIs (Pi, tmux, vim, less, Claude Code).
 */
internal class CachedTerminalRow(
    val cols: Int,
    val codepoints: IntArray,
    val fgArgb: IntArray,
    val bgArgb: IntArray,
    val flags: ByteArray,
    val graphemeExtras: Map<Int, IntArray>?,
    val contentHash: Long,
    val isInformative: Boolean,
) {
    fun isSpacerContinuation(col: Int): Boolean =
        ((flags[col].toInt() and 0xFF) and TerminalSnapshot.CELL_FLAG_SPACER) != 0

    fun glyphAt(col: Int): String {
        val cp = codepoints[col]
        val extras = graphemeExtras?.get(col)
        if (extras == null || extras.isEmpty()) return String(Character.toChars(cp))
        val sb = StringBuilder(1 + extras.size)
        sb.appendCodePoint(cp)
        for (e in extras) sb.appendCodePoint(e)
        return sb.toString()
    }

    companion object {
        private const val FNV_OFFSET: Long = -3750763034362895579L // 0xcbf29ce484222325
        private const val FNV_PRIME: Long = 1099511628211L        // 0x100000001b3

        fun fromSnapshotRow(snapshot: TerminalSnapshot, vpRow: Int): CachedTerminalRow {
            val cols = max(snapshot.cols, 1)
            val start = vpRow * cols
            val end = min(start + cols, snapshot.codepoints.size)
            val len = max(0, end - start)
            val cps = IntArray(cols) { 32 }
            val fgs = IntArray(cols) { snapshot.defaultFgArgb }
            val bgs = IntArray(cols) { snapshot.defaultBgArgb }
            val flgs = ByteArray(cols)
            if (len > 0) {
                snapshot.codepoints.copyInto(cps, 0, start, end)
                snapshot.fgArgb.copyInto(fgs, 0, start, end)
                snapshot.bgArgb.copyInto(bgs, 0, start, end)
                snapshot.flags.copyInto(flgs, 0, start, end)
            }
            var extras: HashMap<Int, IntArray>? = null
            if (snapshot.graphemeExtras.isNotEmpty()) {
                for (c in 0 until len) {
                    val ex = snapshot.graphemeExtras[start + c]
                    if (ex != null && ex.isNotEmpty()) {
                        if (extras == null) extras = HashMap(4)
                        extras[c] = ex
                    }
                }
            }
            // Ignore the rightmost 2 columns when hashing so TUI scrollbars (e.g. Pi's right-edge
            // scrollbar thumb) never break row-identity matching across vertical shifts.
            val hashCols = if (cols > 6) cols - 2 else cols
            var h = FNV_OFFSET
            var informativeChars = 0
            for (c in 0 until hashCols) {
                val cp = cps[c]
                if (isInformativeCodepoint(cp)) informativeChars++
                h = (h xor cp.toLong()) * FNV_PRIME
                h = (h xor (fgs[c].toLong() and 0xFFFFFFFFL)) * FNV_PRIME
                h = (h xor (bgs[c].toLong() and 0xFFFFFFFFL)) * FNV_PRIME
                h = (h xor (flgs[c].toLong() and 0xFFL)) * FNV_PRIME
            }
            return CachedTerminalRow(
                cols = cols,
                codepoints = cps,
                fgArgb = fgs,
                bgArgb = bgs,
                flags = flgs,
                graphemeExtras = extras,
                contentHash = h,
                isInformative = informativeChars >= 2,
            )
        }

        private fun isInformativeCodepoint(cp: Int): Boolean {
            if (cp <= 32) return false
            // Exclude box-drawing & block-element rules (e.g. "────────") which repeat identically on many rows.
            if (cp in 0x2500..0x259F) return false
            return true
        }
    }
}

/** Command emitted by [RemoteScrollViewportState] telling the host how many wheel lines to send. */
internal data class RemoteScrollCommand(
    /** Signed line delta to send (`< 0` = wheel UP into older history, `> 0` = wheel DOWN). */
    val wheelEvents: Int,
    /** Cell column inside the scrollable region. */
    val col: Int,
    /** Cell row inside the scrollable region. */
    val row: Int,
)

/** Live remote scroll status exported by [RemoteScrollViewportState] for UI controls. */
data class RemoteScrollStatus(
    val scrolledBack: Boolean = false,
    val remoteRowsAboveBottom: Int = 0,
    val scrollCol: Int = 0,
    val scrollRow: Int = 0,
    val scrollBottomRow: Int? = null,
    val preWarming: Boolean = false,
    val hasInFlightScroll: Boolean = false,
)

/** Clickable on-screen jump-to-bottom indicator rendered by a fullscreen TUI (Pi, Antigravity). */
data class RemoteScrollIndicator(
    /** 0-based column inside the indicator suitable for clicking. */
    val col: Int,
    /** 0-based viewport row of the indicator. */
    val row: Int,
    /** Detected TUI indicator style. */
    val kind: Kind,
) {
    enum class Kind { Pi, Antigravity }
}

private val AGY_INDICATOR_REGEX = Regex("""↓\s*\d+(?:\s+lines?(?:\s*·\s*\d+\s+turns?)?)?$""")

/**
 * Inspects the live [TerminalSnapshot] for a TUI's built-in scroll-to-bottom indicator when
 * running in remote-scroll / alt-screen mode:
 * - Pi fullscreen: styled `↓ Jump to latest message · <key>` pill on the bottom row of the scroll view.
 * - Antigravity fullscreen: right-aligned styled `↓ N lines` / `↓ N` badge above the input divider.
 */
fun findRemoteScrollIndicator(
    snapshot: TerminalSnapshot,
    programName: String? = null,
    scrollBottomRow: Int? = null,
): RemoteScrollIndicator? {
    if (!snapshot.remoteScroll || snapshot.cols < 12 || snapshot.rows < 6) return null
    val cols = snapshot.cols
    val rows = snapshot.rows
    val cps = snapshot.codepoints
    if (cps.size < cols * rows) return null

    fun rowString(r: Int): String {
        val start = r * cols
        val chars = CharArray(cols)
        for (c in 0 until cols) {
            val cp = cps[start + c]
            chars[c] = if (cp in 32..0xFFFF) cp.toChar() else ' '
        }
        return String(chars)
    }

    fun isHorizontalRuleRow(text: String): Boolean {
        var ruleChars = 0
        val lastNonSpace = text.indexOfLast { it != ' ' }
        if (lastNonSpace < 0) return false
        // Exclude transcript rules that end with a scrollbar glyph (│/┃).
        val lastCh = text[lastNonSpace]
        if (lastCh == '│' || lastCh == '┃') return false
        for (i in 0 until text.length) {
            val ch = text[i]
            if (ch == '─' || ch == '━' || ch == '═' || ch == '╌' || ch == '┄') ruleChars++
        }
        return ruleChars >= max(8, (cols * 2) / 3)
    }

    // Locate the top horizontal divider of the pinned bottom editor chrome (if present).
    val rowTexts = Array(rows) { r -> rowString(r) }
    val minDividerRow = rows / 2
    var bottomMostDivider = -1
    for (r in (rows - 1) downTo minDividerRow) {
        if (isHorizontalRuleRow(rowTexts[r])) {
            bottomMostDivider = r
            break
        }
    }
    var editorTopDivider = bottomMostDivider
    if (bottomMostDivider > 0) {
        // Both Pi and Antigravity frame their input box with two horizontal rules 2..6 rows apart.
        val upperBound = max(minDividerRow, bottomMostDivider - 7)
        for (r in (bottomMostDivider - 1) downTo upperBound) {
            if (isHorizontalRuleRow(rowTexts[r])) {
                editorTopDivider = r
                break
            }
        }
    }

    val searchBottom = when {
        editorTopDivider > 0 -> editorTopDivider - 1
        scrollBottomRow != null -> scrollBottomRow.coerceIn(0, rows - 1)
        else -> rows - 1
    }
    val searchTop = max(rows / 3, searchBottom - 8)
    val candidateRows = ArrayList<Int>(10)
    for (r in searchBottom downTo searchTop) candidateRows += r
    if (scrollBottomRow != null && scrollBottomRow in 0 until rows && scrollBottomRow !in searchTop..searchBottom) {
        candidateRows += scrollBottomRow
    }

    val checkPi = programName == null || programName == "Pi"
    val checkAgy = programName == null || programName == "Antigravity"

    fun hasPillBackground(cellIndex: Int): Boolean {
        val flags = snapshot.flags[cellIndex].toInt() and 0xFF
        return snapshot.bgArgb[cellIndex] != snapshot.defaultBgArgb ||
            (flags and TerminalSnapshot.CELL_FLAG_INVERSE) != 0
    }

    fun hasStyledCell(cellIndex: Int): Boolean {
        val flags = snapshot.flags[cellIndex].toInt() and 0xFF
        return snapshot.fgArgb[cellIndex] != snapshot.defaultFgArgb ||
            snapshot.bgArgb[cellIndex] != snapshot.defaultBgArgb ||
            (flags and TerminalSnapshot.CELL_FLAG_INVERSE) != 0
    }

    for (r in candidateRows) {
        val text = rowTexts[r]
        val rowBase = r * cols

        if (checkPi) {
            val needle = if (cols < 26) "↓ Jump to" else "↓ Jump to latest"
            val idx = text.indexOf(needle)
            if (idx >= 0) {
                val clickCol = (idx + 2).coerceAtMost(cols - 1)
                val styledPill = hasPillBackground(rowBase + idx) || hasPillBackground(rowBase + clickCol)
                val onIndicatorRow = (scrollBottomRow != null && r == scrollBottomRow) ||
                    (editorTopDivider > 0 && r in (editorTopDivider - 2)..(editorTopDivider - 1))
                if (styledPill || (programName == "Pi" && onIndicatorRow)) {
                    return RemoteScrollIndicator(
                        col = clickCol,
                        row = r,
                        kind = RemoteScrollIndicator.Kind.Pi,
                    )
                }
            }
        }

        if (checkAgy) {
            val trimmedRight = text.trimEnd { it == ' ' || it == '│' || it == '┃' }
            val m = AGY_INDICATOR_REGEX.find(trimmedRight)
            if (m != null) {
                val arrowCol = m.range.first
                val rightAligned = arrowCol >= cols / 2 && trimmedRight.length >= cols - 8
                val styledArrow = hasStyledCell(rowBase + arrowCol)
                if (rightAligned && styledArrow) {
                    return RemoteScrollIndicator(
                        col = arrowCol.coerceIn(0, cols - 1),
                        row = r,
                        kind = RemoteScrollIndicator.Kind.Antigravity,
                    )
                }
            }
        }
    }
    return null
}

/**
 * Pure-Kotlin client-side virtual row tape, automatic scroll-region detector, closed-loop shift
 * stitcher, and predictive lookahead + upfront pre-warm state machine for alt-screen / mouse-reporting
 * TUIs (Pi, tmux, vim, less, Claude Code).
 *
 * Coordinate convention (matches [LocalScrollBufferState]):
 * - Virtual row `0` is the top row of the scrollable viewport when initialized (e.g. at bottom).
 * - Negative virtual rows (`-1, -2, ...`) represent older history ABOVE the initial viewport.
 * - `visualOffsetPx` is the current displayed top of the scrollable region in virtual pixels
 *   (`visualTopRow = visualOffsetPx / cellHeight`). Moving a finger DOWN (`deltaSnapY > 0`)
 *   decreases `visualOffsetPx` (revealing older negative rows above).
 */
internal class RemoteScrollViewportState {
    var cols: Int = 0
        private set
    var rows: Int = 0
        private set

    /** Detected inclusive row bounds of the scrollable viewport inside `0 until rows`. */
    var scrollTopRow: Int = 0
        private set
    var scrollBottomRow: Int = -1
        private set
    var scrollRegionDetected: Boolean = false
        private set

    val scrollViewportRows: Int
        get() = if (scrollBottomRow >= scrollTopRow) (scrollBottomRow - scrollTopRow + 1) else max(rows, 1)

    /** Observed virtual row index currently sitting at `scrollTopRow` in the live remote snapshot. */
    var remoteViewportRow: Int = 0
        private set

    /** Deepest (most bottomward) virtual viewport row observed since the screen was anchored. */
    var highestObservedViewportRow: Int = 0
        private set

    /** Best known virtual row corresponding to the bottom of the remote TUI document. */
    val bottomAnchorRow: Int
        get() = bottomBoundaryRow?.let { max(it, highestObservedViewportRow) } ?: highestObservedViewportRow

    /** True while silent upfront pre-warming is actively probing above bottom. */
    val isPreWarming: Boolean
        get() = preWarmPhase == PreWarmPhase.FetchingUp || preWarmPhase == PreWarmPhase.ReturningDown

    /** Client-side smooth visual top row in virtual pixels (`visualOffsetPx / cellHeight`). */
    var visualOffsetPx: Float = 0f
        private set

    /** Virtual row tape storing exact Ghostty-rendered rows by virtual row index. */
    private val tape = HashMap<Int, CachedTerminalRow>(512)
    var minCachedRow: Int = 0
        private set
    var maxCachedRow: Int = -1
        private set

    /** Confirmed top/bottom scroll boundaries of the remote document (null = unknown). */
    var topBoundaryRow: Int? = null
        private set
    var bottomBoundaryRow: Int? = null
        private set

    /** Estimated network + TUI render round-trip time in milliseconds (adapts automatically). */
    var estimatedRttMs: Float = 45f
        private set

    /** Estimated extra rows Pi's `WheelScrollAccelerator` adds to rapid consecutive bursts (0..5). */
    private var accelExtraPerBurst: Float = 0f

    // Previous snapshot's full rows for automatic scroll-region & shift detection.
    private var prevRows: Array<CachedTerminalRow>? = null

    // In-flight remote scroll tracking for closed-loop control & boundary detection.
    private var inFlightEstimatedRows: Int = 0
    private var inFlightCommands: Int = 0
    private var lastCommandSentAtMs: Long = Long.MIN_VALUE
    private var lastCommandDirection: Int = 0
    private var lastCommandEvents: Int = 0
    private var lastBurstSentAtMs: Long = Long.MIN_VALUE
    private var lastSnapshotChangedAtMs: Long = 0L
    private var consecutiveZeroShiftsInDirection: Int = 0
    private var awaitingFirstResponseSinceMs: Long = Long.MIN_VALUE
    private var pendingBoundaryCheckDir: Int = 0

    // Interaction / pre-warm lifecycle state.
    private var userInteracting: Boolean = false
    private var settling: Boolean = false
    private var settleTargetRow: Int = 0

    enum class PreWarmPhase { Idle, FetchingUp, ReturningDown, Done }

    var preWarmPhase: PreWarmPhase = PreWarmPhase.Idle
        private set
    private var preWarmStepsRemaining: Int = 0
    private var preWarmAnchorRow: Int = 0
    private var preWarmStartedAtMs: Long = 0L
    private var preWarmTargetRows: Int = DEFAULT_PREWARM_ROWS

    /** True when [TerminalCanvas] should render the scrollable region from [tape] with sub-pixel offset. */
    fun shouldRenderFromCache(cellHeight: Float): Boolean {
        if (tape.isEmpty() || rows <= 0 || cellHeight <= 0f) return false
        if (preWarmPhase == PreWarmPhase.FetchingUp || preWarmPhase == PreWarmPhase.ReturningDown) return true
        if (userInteracting || settling) return true
        return abs(visualOffsetPx - remoteViewportRow * cellHeight) > 0.5f
    }

    /**
     * True when the user has scrolled above the known bottom of the remote TUI viewport.
     * Never triggers during background upfront pre-warming or speculative drags on non-scrollable screens.
     */
    fun isScrolledBack(cellHeight: Float): Boolean {
        if (tape.isEmpty() || rows <= 0 || cellHeight <= 0f) return false
        if (isPreWarming) return false
        val bottomAnchor = bottomAnchorRow
        val visualTopRow = visualOffsetPx / cellHeight
        if (visualTopRow >= bottomAnchor - 0.5f) return false
        return remoteViewportRow < bottomAnchor || minCachedRow < bottomAnchor
    }

    /** Snapshot of remote scroll status for UI controls (jump-to-bottom visibility and fallback wheel). */
    fun status(cellHeight: Float): RemoteScrollStatus {
        val targetCol = (cols / 2).coerceIn(0, max(cols - 1, 0))
        val targetRow = if (scrollBottomRow >= scrollTopRow) {
            ((scrollTopRow + scrollBottomRow) / 2).coerceIn(0, max(rows - 1, 0))
        } else {
            (rows / 2).coerceIn(0, max(rows - 1, 0))
        }
        return RemoteScrollStatus(
            scrolledBack = isScrolledBack(cellHeight),
            remoteRowsAboveBottom = if (isPreWarming) 0 else (bottomAnchorRow - remoteViewportRow).coerceAtLeast(0),
            scrollCol = targetCol,
            scrollRow = targetRow,
            scrollBottomRow = if (scrollRegionDetected) scrollBottomRow else null,
            preWarming = isPreWarming,
            hasInFlightScroll = !isPreWarming && (inFlightEstimatedRows != 0 || inFlightCommands > 0),
        )
    }

    /** Cached row at virtual tape index [vRow], or null if not yet fetched from the remote TUI. */
    fun rowAt(vRow: Int): CachedTerminalRow? = tape[vRow]

    /** Number of cached rows currently available strictly ABOVE the current visual top row. */
    fun cachedRowsAbove(cellHeight: Float): Int {
        if (tape.isEmpty() || cellHeight <= 0f) return 0
        val visualTop = floor(visualOffsetPx / cellHeight).toInt()
        return (visualTop - minCachedRow).coerceAtLeast(0)
    }

    /** Number of cached rows currently available strictly BELOW the current visual bottom row. */
    fun cachedRowsBelow(cellHeight: Float): Int {
        if (tape.isEmpty() || cellHeight <= 0f) return 0
        val visualBottom = floor(visualOffsetPx / cellHeight).toInt() + scrollViewportRows - 1
        return (maxCachedRow - visualBottom).coerceAtLeast(0)
    }

    fun reset() {
        cols = 0
        rows = 0
        scrollTopRow = 0
        scrollBottomRow = -1
        scrollRegionDetected = false
        remoteViewportRow = 0
        highestObservedViewportRow = 0
        visualOffsetPx = 0f
        tape.clear()
        minCachedRow = 0
        maxCachedRow = -1
        topBoundaryRow = null
        bottomBoundaryRow = null
        prevRows = null
        inFlightEstimatedRows = 0
        inFlightCommands = 0
        lastCommandSentAtMs = Long.MIN_VALUE
        lastCommandDirection = 0
        lastCommandEvents = 0
        lastBurstSentAtMs = Long.MIN_VALUE
        consecutiveZeroShiftsInDirection = 0
        awaitingFirstResponseSinceMs = Long.MIN_VALUE
        pendingBoundaryCheckDir = 0
        userInteracting = false
        settling = false
        settleTargetRow = 0
        preWarmPhase = PreWarmPhase.Idle
        preWarmStepsRemaining = 0
    }

    /** Called when user types a key or cancels scroll: snap immediately back to live snapshot. */
    fun cancelAndSnapToLive(cellHeight: Float) {
        userInteracting = false
        settling = false
        inFlightEstimatedRows = 0
        inFlightCommands = 0
        awaitingFirstResponseSinceMs = Long.MIN_VALUE
        pendingBoundaryCheckDir = 0
        consecutiveZeroShiftsInDirection = 0
        preWarmPhase = PreWarmPhase.Idle
        preWarmStepsRemaining = 0
        topBoundaryRow = null
        bottomBoundaryRow = null
        remoteViewportRow = 0
        highestObservedViewportRow = 0
        visualOffsetPx = 0f
        tape.clear()
        prevRows?.let { storeViewportIntoTape(it, 0) }
    }

    /**
     * Called when jumping the remote TUI back to the live bottom.
     * - [confirmAtBottom] = false: drops stale pre-jump `prevRows` so the arriving bottom frame
     *   initializes cleanly at virtual row 0 without computing spurious shifts against scrolled history.
     * - [confirmAtBottom] = true: re-anchors the already-arrived bottom frame at row 0 and confirms
     *   `bottomBoundaryRow = 0` so future pre-warming and scrolling start cleanly from bottom.
     */
    fun prepareForJumpToBottom(confirmAtBottom: Boolean = false, snapshot: TerminalSnapshot? = null) {
        userInteracting = false
        settling = false
        inFlightEstimatedRows = 0
        inFlightCommands = 0
        awaitingFirstResponseSinceMs = Long.MIN_VALUE
        pendingBoundaryCheckDir = 0
        consecutiveZeroShiftsInDirection = 0
        preWarmPhase = PreWarmPhase.Idle
        preWarmStepsRemaining = 0
        topBoundaryRow = null
        bottomBoundaryRow = if (confirmAtBottom) 0 else null
        remoteViewportRow = 0
        highestObservedViewportRow = 0
        visualOffsetPx = 0f
        tape.clear()
        if (confirmAtBottom) {
            if (prevRows == null && snapshot != null && snapshot.remoteScroll && snapshot.cols > 0 && snapshot.rows > 0) {
                cols = snapshot.cols
                rows = snapshot.rows
                scrollTopRow = 0
                scrollBottomRow = rows - 1
                scrollRegionDetected = false
                prevRows = Array(snapshot.rows) { r -> CachedTerminalRow.fromSnapshotRow(snapshot, r) }
            }
            prevRows?.let { storeViewportIntoTape(it, 0) }
        } else {
            prevRows = null
        }
    }

    /**
     * Ingest a new [TerminalSnapshot] while in remote-scroll mode.
     * Detects the scrollable region, computes the exact observed vertical row shift, stitches all
     * visible rows into [tape], and updates RTT / acceleration calibration.
     */
    fun onSnapshot(snapshot: TerminalSnapshot, cellHeight: Float, nowMs: Long) {
        if (!snapshot.remoteScroll || snapshot.cols <= 0 || snapshot.rows <= 0) {
            if (tape.isNotEmpty() || prevRows != null) reset()
            return
        }
        val currRows = Array(snapshot.rows) { r -> CachedTerminalRow.fromSnapshotRow(snapshot, r) }

        if (snapshot.cols != cols || snapshot.rows != rows || prevRows == null) {
            cols = snapshot.cols
            rows = snapshot.rows
            scrollTopRow = 0
            scrollBottomRow = rows - 1
            scrollRegionDetected = false
            remoteViewportRow = 0
            highestObservedViewportRow = 0
            visualOffsetPx = 0f
            tape.clear()
            topBoundaryRow = null
            bottomBoundaryRow = null
            inFlightEstimatedRows = 0
            inFlightCommands = 0
            awaitingFirstResponseSinceMs = Long.MIN_VALUE
            pendingBoundaryCheckDir = 0
            consecutiveZeroShiftsInDirection = 0
            preWarmPhase = PreWarmPhase.Idle
            storeViewportIntoTape(currRows, remoteViewportRow)
            prevRows = currRows
            lastSnapshotChangedAtMs = nowMs
            return
        }

        val previous = prevRows!!
        val anyRowChanged = (0 until rows).any { previous[it].contentHash != currRows[it].contentHash }
        if (!anyRowChanged) {
            // Identical frame: if we were waiting on a scroll command, count toward boundary check.
            if (pendingBoundaryCheckDir != 0) {
                consecutiveZeroShiftsInDirection++
            }
            return
        }

        // 1. Detect or refine pinned top/bottom chrome when the first scroll shift arrives.
        val expectingShift = inFlightEstimatedRows != 0 ||
            lastCommandDirection != 0 && (nowMs - lastCommandSentAtMs) < 600L ||
            preWarmPhase == PreWarmPhase.FetchingUp ||
            preWarmPhase == PreWarmPhase.ReturningDown

        if (expectingShift && !scrollRegionDetected) {
            detectScrollRegionFromDiff(previous, currRows)
        }

        // 2. Compute exact vertical shift inside [scrollTopRow..scrollBottomRow].
        val expectedDir = when {
            inFlightEstimatedRows != 0 -> sign(inFlightEstimatedRows.toFloat()).toInt()
            lastCommandDirection != 0 && (nowMs - lastCommandSentAtMs) < 600L -> lastCommandDirection
            else -> 0
        }
        val shift = detectVerticalShift(
            previous = previous,
            current = currRows,
            topRow = scrollTopRow,
            bottomRow = scrollBottomRow,
            expectedDelta = inFlightEstimatedRows,
            expectedDir = expectedDir,
        )

        if (shift != null && shift != 0) {
            // Valid observed scroll shift!
            val prevRemote = remoteViewportRow
            remoteViewportRow += shift
            if (!isPreWarming && remoteViewportRow > highestObservedViewportRow) {
                highestObservedViewportRow = remoteViewportRow
            }
            storeViewportIntoTape(currRows, remoteViewportRow)
            evictDistantTapeRows()

            if (shift < 0) bottomBoundaryRow = null
            if (shift > 0) topBoundaryRow = null

            // Update RTT estimate from first observed shift after a command.
            if (awaitingFirstResponseSinceMs != Long.MIN_VALUE) {
                val rtt = (nowMs - awaitingFirstResponseSinceMs).coerceIn(8L, 400L).toFloat()
                estimatedRttMs = 0.7f * estimatedRttMs + 0.3f * rtt
                awaitingFirstResponseSinceMs = Long.MIN_VALUE
            }

            // Calibrate Pi's WheelScrollAccelerator extra rows if shift exceeded sent events in same direction.
            if (lastCommandEvents != 0 && sign(shift.toFloat()) == sign(lastCommandEvents.toFloat())) {
                val extra = (abs(shift) - abs(lastCommandEvents)).coerceIn(0, 6).toFloat()
                if (extra > 0f) {
                    accelExtraPerBurst = 0.6f * accelExtraPerBurst + 0.4f * extra
                } else {
                    accelExtraPerBurst *= 0.85f
                }
            }

            // Reconcile in-flight estimate against actual observed shift.
            val wasSingleInFlight = inFlightCommands <= 1 &&
                lastCommandEvents != 0 &&
                abs(inFlightEstimatedRows) <= abs(lastCommandEvents) + 2
            inFlightEstimatedRows = remainingAfterShift(inFlightEstimatedRows, shift)
            inFlightCommands = max(0, inFlightCommands - 1)
            if (inFlightCommands == 0) {
                // Every dispatched command has now produced a response; clear any residual rounding/accel estimate!
                inFlightEstimatedRows = 0
            }
            consecutiveZeroShiftsInDirection = 0

            // Only treat a strictly smaller observed shift as a boundary clamp when a SINGLE
            // unpipelined command was in flight (pipelined bursts arrive one-by-one and must not
            // falsely trigger a boundary when burst #1 is smaller than burst #2!).
            val sent = lastCommandEvents
            val leftover = abs(sent) - abs(shift)
            if (wasSingleInFlight && sent != 0 && sign(shift.toFloat()) == sign(sent.toFloat()) &&
                abs(sent) >= 2 && leftover > 0
            ) {
                inFlightEstimatedRows = 0
                inFlightCommands = 0
                if (shift < 0) {
                    topBoundaryRow = remoteViewportRow
                    if (visualOffsetPx < remoteViewportRow * cellHeight) {
                        visualOffsetPx = remoteViewportRow * cellHeight
                    }
                } else if (findRemoteScrollIndicator(snapshot) == null) {
                    bottomBoundaryRow = remoteViewportRow
                    if (visualOffsetPx > remoteViewportRow * cellHeight) {
                        visualOffsetPx = remoteViewportRow * cellHeight
                    }
                }
            }

            // If another pipelined command is still outstanding, re-arm boundary timeout from now!
            if (inFlightEstimatedRows != 0) {
                awaitingFirstResponseSinceMs = nowMs
                pendingBoundaryCheckDir = sign(inFlightEstimatedRows.toFloat()).toInt()
            } else {
                pendingBoundaryCheckDir = 0
            }

            // If we weren't interacting/pre-warming/settling (e.g. external scroll), keep visual aligned.
            if (!userInteracting && !settling && preWarmPhase == PreWarmPhase.Idle) {
                visualOffsetPx = remoteViewportRow * cellHeight
            } else if (settling && remoteViewportRow == settleTargetRow && inFlightEstimatedRows == 0) {
                visualOffsetPx = remoteViewportRow * cellHeight
                settling = false
            }

            // Advance pre-warm state machine if active.
            if (preWarmPhase == PreWarmPhase.FetchingUp && shift < 0) {
                // Keep visual pinned at preWarmAnchorRow while fetching!
                visualOffsetPx = preWarmAnchorRow * cellHeight
                if (cachedRowsAbove(cellHeight) >= preWarmTargetRows || preWarmStepsRemaining <= 0) {
                    preWarmPhase = PreWarmPhase.ReturningDown
                }
            } else if (preWarmPhase == PreWarmPhase.ReturningDown && shift > 0) {
                visualOffsetPx = preWarmAnchorRow * cellHeight
                if (remoteViewportRow >= preWarmAnchorRow) {
                    val neededToAnchor = preWarmAnchorRow - prevRemote
                    if (preWarmAnchorRow == 0 && lastCommandEvents > neededToAnchor) {
                        bottomBoundaryRow = 0
                    }
                    remoteViewportRow = preWarmAnchorRow
                    visualOffsetPx = preWarmAnchorRow * cellHeight
                    inFlightEstimatedRows = 0
                    inFlightCommands = 0
                    pendingBoundaryCheckDir = 0
                    preWarmPhase = PreWarmPhase.Done
                }
            }
        } else if (preWarmPhase == PreWarmPhase.ReturningDown && matchesTapeAt(currRows, preWarmAnchorRow)) {
            // Fast 1-RTT pre-warm return landed directly on our saved anchor viewport (even across
            // a jump larger than 1 viewport height, so no overlap with previous was needed!).
            val jumpedDelta = preWarmAnchorRow - remoteViewportRow
            remoteViewportRow = preWarmAnchorRow
            visualOffsetPx = preWarmAnchorRow * cellHeight
            inFlightEstimatedRows = 0
            inFlightCommands = 0
            awaitingFirstResponseSinceMs = Long.MIN_VALUE
            pendingBoundaryCheckDir = 0
            consecutiveZeroShiftsInDirection = 0
            if (preWarmAnchorRow == 0 && lastCommandEvents > jumpedDelta) {
                bottomBoundaryRow = 0
            }
            preWarmPhase = PreWarmPhase.Done
        } else if (shift == 0) {
            // Content updated in place without shifting (e.g. live typing, spinner, status update, or hit boundary).
            val wasIdleAtLive = !userInteracting && !settling &&
                preWarmPhase != PreWarmPhase.FetchingUp && preWarmPhase != PreWarmPhase.ReturningDown
            storeViewportIntoTape(currRows, remoteViewportRow)
            if (wasIdleAtLive) {
                // Live output appended or updated while sitting at live screen:
                // invalidate stale tape rows if content changed substantially while idle at bottom.
                val liveChanged = countChangedRows(previous, currRows, scrollTopRow, scrollBottomRow)
                if (liveChanged >= 2 && preWarmPhase == PreWarmPhase.Done) {
                    // Live transcript changed (new messages streamed): allow re-prewarm once quiet again.
                    preWarmPhase = PreWarmPhase.Idle
                    clearTapeOutsideViewport(remoteViewportRow)
                }
                visualOffsetPx = remoteViewportRow * cellHeight
            }
        } else {
            // Completely unrelated screen (e.g. opened /model overlay, switched panes, cleared screen),
            // OR a large jump that exceeded 1-viewport overlap. First check if currRows matches any
            // already-cached window in tape before resetting!
            val tapeAnchor = findTapeMatch(currRows)
            if (tapeAnchor != null) {
                remoteViewportRow = tapeAnchor
                if (!isPreWarming && remoteViewportRow > highestObservedViewportRow) {
                    highestObservedViewportRow = remoteViewportRow
                }
                inFlightEstimatedRows = 0
                inFlightCommands = 0
                pendingBoundaryCheckDir = 0
                storeViewportIntoTape(currRows, remoteViewportRow)
            } else if ((userInteracting || settling) && abs(inFlightEstimatedRows) >= scrollViewportRows - 2) {
                // Fast scroll jumped past overlap: anchor to best estimate.
                remoteViewportRow += inFlightEstimatedRows
                if (remoteViewportRow > highestObservedViewportRow) {
                    highestObservedViewportRow = remoteViewportRow
                }
                inFlightEstimatedRows = 0
                inFlightCommands = 0
                pendingBoundaryCheckDir = 0
                storeViewportIntoTape(currRows, remoteViewportRow)
                evictDistantTapeRows()
            } else {
                // Genuine screen switch (modal/overlay/clear) -> drop stale tape immediately!
                tape.clear()
                scrollRegionDetected = false
                scrollTopRow = 0
                scrollBottomRow = rows - 1
                remoteViewportRow = 0
                highestObservedViewportRow = 0
                visualOffsetPx = 0f
                topBoundaryRow = null
                bottomBoundaryRow = null
                inFlightEstimatedRows = 0
                inFlightCommands = 0
                pendingBoundaryCheckDir = 0
                settling = false
                preWarmPhase = PreWarmPhase.Idle
                storeViewportIntoTape(currRows, 0)
            }
        }

        prevRows = currRows
        lastSnapshotChangedAtMs = nowMs
    }

    /** Called on finger touch-down. Aborts any background pre-warm cleanly. */
    fun onTouchDown(cellHeight: Float) {
        if (preWarmPhase == PreWarmPhase.FetchingUp || preWarmPhase == PreWarmPhase.ReturningDown) {
            // User touched while pre-warming: keep all already-cached rows in the tape and stop pre-warm!
            preWarmPhase = PreWarmPhase.Done
            preWarmStepsRemaining = 0
            topBoundaryRow = null
        }
        // Clear any stale pre-warm / settle timeout timers so a new gesture never inherits an expired
        // boundary timeout on its very first frame!
        inFlightEstimatedRows = 0
        inFlightCommands = 0
        awaitingFirstResponseSinceMs = Long.MIN_VALUE
        pendingBoundaryCheckDir = 0
        consecutiveZeroShiftsInDirection = 0
        settling = false
        userInteracting = true
    }

    /**
     * Apply a vertical finger or fling displacement [deltaSnapY] in snapshot pixels (`> 0` = finger
     * moved DOWN, revealing older history above -> `visualOffsetPx` decreases).
     * Returns true if visual scrolling clamped against a confirmed document boundary.
     */
    fun applyDragPx(deltaSnapY: Float, cellHeight: Float): Boolean {
        if (cellHeight <= 0f || deltaSnapY == 0f || rows <= 0) return false
        userInteracting = true
        settling = false

        val raw = visualOffsetPx - deltaSnapY
        val vpH = scrollViewportRows
        // Unconfirmed predictive runway past cached tape edge: allow smooth motion while network
        // fetches rows in flight, bounded so a non-scrollable screen doesn't fly into infinity.
        val maxUncachedRows = max(8, vpH / 2)
        val minAllowedPx = when (val topB = topBoundaryRow) {
            null -> (minCachedRow - maxUncachedRows) * cellHeight
            else -> topB * cellHeight
        }
        val maxAllowedPx = when (val botB = bottomBoundaryRow) {
            null -> ((maxCachedRow - vpH + 1).coerceAtLeast(remoteViewportRow) + maxUncachedRows) * cellHeight
            else -> botB * cellHeight
        }
        val clamped = raw.coerceIn(minAllowedPx, maxAllowedPx)
        val hitConfirmedBoundary =
            (topBoundaryRow != null && raw < minAllowedPx && deltaSnapY > 0f) ||
                (bottomBoundaryRow != null && raw > maxAllowedPx && deltaSnapY < 0f)
        visualOffsetPx = clamped
        return hitConfirmedBoundary
    }

    /** Called when finger lifts (with no fling) or when a fling finishes. */
    fun onInteractionFinished(cellHeight: Float) {
        userInteracting = false
        if (cellHeight <= 0f) return
        settleTargetRow = (visualOffsetPx / cellHeight).roundToInt()
        topBoundaryRow?.let { if (settleTargetRow < it) settleTargetRow = it }
        bottomBoundaryRow?.let { if (settleTargetRow > it) settleTargetRow = it }
        if (remoteViewportRow == settleTargetRow && inFlightEstimatedRows == 0) {
            visualOffsetPx = settleTargetRow * cellHeight
            settling = false
        } else {
            settling = true
        }
    }

    /**
     * Closed-loop controller ticked on every frame (and during settle / pre-warm).
     * Decides whether to dispatch a batched wheel command right now, using:
     * - [predictedTargetOffsetPx]: lookahead visual offset (e.g. `fling.positionAt(t + 1.5*RTT)`),
     *   or current [visualOffsetPx] during drag / settle.
     * - [enablePreWarm]: whether background upfront pre-warm is allowed on this pane.
     */
    fun pollRemoteCommand(
        cellHeight: Float,
        nowMs: Long,
        predictedTargetOffsetPx: Float = visualOffsetPx,
        enablePreWarm: Boolean = false,
    ): RemoteScrollCommand? {
        if (cellHeight <= 0f || rows <= 0) return null

        // Check for silent boundary timeout (we sent wheel events, remote TUI sent NO output at all
        // because it was already clamped at top or bottom!).
        checkBoundaryTimeout(cellHeight, nowMs)

        // Minimum spacing between outgoing bursts so Pi's 16ms render loop emits overlapping frames
        // we can stitch cleanly.
        val minSpacingMs = max(16L, (estimatedRttMs * 0.40f).toLong().coerceAtMost(40L))
        if (lastBurstSentAtMs != Long.MIN_VALUE && (nowMs - lastBurstSentAtMs) < minSpacingMs) {
            return null
        }

        val vpH = scrollViewportRows
        // Cap per-burst step at 45% of viewport and total pipelined in-flight at 78% of viewport:
        // even if ALL in-flight bursts coalesce into a single remote render frame, >= 22% viewport
        // overlap is mathematically guaranteed for exact row-hash stitching!
        val maxStep = max(6, (vpH * 0.45f).toInt())
        val targetCol = (cols / 2).coerceIn(0, max(cols - 1, 0))
        val targetRow = ((scrollTopRow + scrollBottomRow) / 2).coerceIn(0, max(rows - 1, 0))

        // 1. Background Upfront Pre-Warm (only when completely idle & quiet at bottom).
        if (!userInteracting && !settling) {
            if (preWarmPhase == PreWarmPhase.Idle && enablePreWarm && topBoundaryRow == null) {
                val quietMs = nowMs - lastSnapshotChangedAtMs
                val neededAbove = preWarmTargetRows - cachedRowsAbove(cellHeight)
                if (quietMs >= PREWARM_QUIET_MS && neededAbove > 4 && tape.isNotEmpty()) {
                    preWarmAnchorRow = remoteViewportRow
                    preWarmStartedAtMs = nowMs
                    // 2 overlapping ~50% viewport steps fetch ~48 rows (~1,920px) above bottom cleanly.
                    preWarmTargetRows = min(DEFAULT_PREWARM_ROWS, max(24, vpH * 2))
                    preWarmStepsRemaining = max(1, (preWarmTargetRows + maxStep - 1) / maxStep)
                    preWarmPhase = PreWarmPhase.FetchingUp
                }
            }

            if (preWarmPhase == PreWarmPhase.FetchingUp) {
                // Safety timeout: never stay stuck in pre-warm longer than 1.2s.
                if (nowMs - preWarmStartedAtMs > 1200L) {
                    preWarmPhase = PreWarmPhase.ReturningDown
                } else if (inFlightEstimatedRows == 0 && preWarmStepsRemaining > 0) {
                    val step = min(maxStep, max(6, preWarmTargetRows - cachedRowsAbove(cellHeight)))
                    preWarmStepsRemaining--
                    return recordOutgoingCommand(-step, targetCol, targetRow, nowMs)
                }
                return null
            }

            if (preWarmPhase == PreWarmPhase.ReturningDown) {
                if (nowMs - preWarmStartedAtMs > 1800L) {
                    visualOffsetPx = remoteViewportRow * cellHeight
                    preWarmPhase = PreWarmPhase.Done
                    return null
                }
                val returnDelta = preWarmAnchorRow - (remoteViewportRow + inFlightEstimatedRows)
                if (returnDelta > 0 && inFlightEstimatedRows == 0) {
                    // Return in one fast 1-RTT burst (tape[preWarmAnchorRow] verifies exact arrival,
                    // plus +2 uncompensated probe clicks when returning to row 0 to confirm bottomBoundaryRow!).
                    val probeExtra = if (preWarmAnchorRow == 0 && bottomBoundaryRow == null) 2 else 0
                    val step = min(96, returnDelta + probeExtra)
                    return recordOutgoingCommand(
                        desiredRowsDelta = step,
                        col = targetCol,
                        row = targetRow,
                        nowMs = nowMs,
                        compensateAccel = probeExtra == 0,
                    )
                } else if (returnDelta <= 0 && inFlightEstimatedRows == 0) {
                    visualOffsetPx = preWarmAnchorRow * cellHeight
                    preWarmPhase = PreWarmPhase.Done
                }
                return null
            }
            return null
        }

        // 2. Active Drag / Fling Lookahead OR Post-Scroll Settle.
        val expectedRemote = remoteViewportRow + inFlightEstimatedRows
        val desiredRow = if (settling) {
            settleTargetRow
        } else {
            val visualRow = (visualOffsetPx / cellHeight).roundToInt()
            val lookaheadRow = (predictedTargetOffsetPx / cellHeight).roundToInt()
            val movingUp = lookaheadRow < visualRow || (lookaheadRow == visualRow && visualOffsetPx < remoteViewportRow * cellHeight)
            val movingDown = lookaheadRow > visualRow || (lookaheadRow == visualRow && visualOffsetPx > remoteViewportRow * cellHeight)

            // Ensure generous cached tape runway ahead of the predicted edge so fast flings on
            // 60-120ms SSH links never overtake the network fetch!
            val refillMargin = max(20, (vpH * 0.65f).toInt())
            when {
                movingUp -> {
                    val wantTop = min(visualRow, lookaheadRow) - refillMargin
                    if (wantTop >= minCachedRow) {
                        // Already cached in tape! No urgent fetch needed yet.
                        return null
                    }
                    // Aim right past minCachedRow (bounded by topBoundaryRow if known).
                    val clampedTarget = topBoundaryRow?.let { max(wantTop, it) } ?: wantTop
                    clampedTarget
                }
                movingDown -> {
                    val wantBottom = max(visualRow, lookaheadRow) + vpH - 1 + refillMargin
                    if (wantBottom <= maxCachedRow) {
                        // Already cached in tape!
                        return null
                    }
                    val targetTop = wantBottom - vpH + 1
                    bottomBoundaryRow?.let { min(targetTop, it) } ?: targetTop
                }
                else -> return null
            }
        }

        val deltaNeeded = desiredRow - expectedRemote
        if (deltaNeeded == 0) {
            if (settling && inFlightEstimatedRows == 0) {
                visualOffsetPx = remoteViewportRow * cellHeight
                settling = false
            }
            return null
        }

        // Respect confirmed boundaries: don't keep poking past top/bottom!
        if (deltaNeeded < 0 && topBoundaryRow != null && expectedRemote <= topBoundaryRow!!) {
            if (settling) {
                visualOffsetPx = remoteViewportRow * cellHeight
                settling = false
            }
            return null
        }
        if (deltaNeeded > 0 && bottomBoundaryRow != null && expectedRemote >= bottomBoundaryRow!!) {
            if (settling) {
                visualOffsetPx = remoteViewportRow * cellHeight
                settling = false
            }
            return null
        }

        // Bound total SAME-direction in-flight rows to <= 78% of viewport during active flings
        // (<= maxStep during settle) so even full burst coalescing preserves >= 22% overlap.
        // Direction reversals are never blocked by stale opposite-direction in-flight estimates.
        val maxInFlight = if (settling) maxStep else max(maxStep, (vpH * 0.78f).toInt())
        val sameDirInFlight = inFlightEstimatedRows != 0 &&
            sign(inFlightEstimatedRows.toFloat()).toInt() == sign(deltaNeeded.toFloat()).toInt()
        if (sameDirInFlight && abs(inFlightEstimatedRows) >= maxInFlight) return null

        val clampedStep = deltaNeeded.coerceIn(-maxStep, maxStep)
        // Settle commands require exact 1:1 row convergence without speculative accel subtraction.
        return recordOutgoingCommand(
            desiredRowsDelta = clampedStep,
            col = targetCol,
            row = targetRow,
            nowMs = nowMs,
            compensateAccel = !settling,
        )
    }

    private fun recordOutgoingCommand(
        desiredRowsDelta: Int,
        col: Int,
        row: Int,
        nowMs: Long,
        compensateAccel: Boolean = true,
    ): RemoteScrollCommand {
        val dir = sign(desiredRowsDelta.toFloat()).toInt()
        // Compensate for Pi's WheelScrollAccelerator when sending a rapid same-direction burst
        // within 180ms of the previous burst: subtract estimated extra lines so actual shift matches desiredRowsDelta!
        val rapidSameDir = compensateAccel &&
            dir == lastCommandDirection &&
            lastCommandSentAtMs != Long.MIN_VALUE &&
            (nowMs - lastCommandSentAtMs) in 6L..190L
        val compensatedMag = if (rapidSameDir && accelExtraPerBurst >= 0.75f && abs(desiredRowsDelta) > 1) {
            max(1, abs(desiredRowsDelta) - accelExtraPerBurst.roundToInt())
        } else {
            abs(desiredRowsDelta)
        }
        val events = dir * compensatedMag

        if (inFlightEstimatedRows != 0 && sign(inFlightEstimatedRows.toFloat()).toInt() != dir) {
            // Direction reversal: replace stale opposite-direction estimate cleanly.
            inFlightEstimatedRows = events
            inFlightCommands = 1
            awaitingFirstResponseSinceMs = nowMs
        } else {
            inFlightEstimatedRows += events
            inFlightCommands++
            if (awaitingFirstResponseSinceMs == Long.MIN_VALUE) {
                awaitingFirstResponseSinceMs = nowMs
            }
        }
        lastCommandSentAtMs = nowMs
        lastBurstSentAtMs = nowMs
        lastCommandDirection = dir
        lastCommandEvents = events
        pendingBoundaryCheckDir = dir
        return RemoteScrollCommand(wheelEvents = events, col = col, row = row)
    }

    private fun checkBoundaryTimeout(cellHeight: Float, nowMs: Long) {
        if (pendingBoundaryCheckDir == 0 || awaitingFirstResponseSinceMs == Long.MIN_VALUE) return
        // Generous timeout (at least 350ms, or 4x RTT + 150ms) so network/render jitter never
        // falsely triggers a top/bottom boundary clamp while a real response is still in flight.
        val timeoutMs = max(350L, (estimatedRttMs * 4.0f + 150f).toLong())
        if (nowMs - awaitingFirstResponseSinceMs < timeoutMs) return

        // Remote TUI produced zero frame change after sending scroll in `pendingBoundaryCheckDir`!
        val dir = pendingBoundaryCheckDir
        inFlightEstimatedRows = 0
        inFlightCommands = 0
        awaitingFirstResponseSinceMs = Long.MIN_VALUE
        pendingBoundaryCheckDir = 0
        consecutiveZeroShiftsInDirection = 0

        if (dir < 0) {
            topBoundaryRow = remoteViewportRow
            if (visualOffsetPx < remoteViewportRow * cellHeight) {
                visualOffsetPx = remoteViewportRow * cellHeight
            }
            if (preWarmPhase == PreWarmPhase.FetchingUp) {
                preWarmPhase = if (remoteViewportRow < preWarmAnchorRow) PreWarmPhase.ReturningDown else PreWarmPhase.Done
            }
            if (settling && settleTargetRow <= remoteViewportRow) {
                visualOffsetPx = remoteViewportRow * cellHeight
                settling = false
            }
        } else if (dir > 0) {
            bottomBoundaryRow = remoteViewportRow
            if (visualOffsetPx > remoteViewportRow * cellHeight) {
                visualOffsetPx = remoteViewportRow * cellHeight
            }
            if (preWarmPhase == PreWarmPhase.ReturningDown) {
                visualOffsetPx = remoteViewportRow * cellHeight
                preWarmPhase = PreWarmPhase.Done
            }
            if (settling && settleTargetRow >= remoteViewportRow) {
                visualOffsetPx = remoteViewportRow * cellHeight
                settling = false
            }
        }
    }

    private fun detectScrollRegionFromDiff(previous: Array<CachedTerminalRow>, current: Array<CachedTerminalRow>) {
        var top = 0
        while (top < rows && previous[top].contentHash == current[top].contentHash) {
            top++
        }
        var bottom = rows - 1
        while (bottom > top && previous[bottom].contentHash == current[bottom].contentHash) {
            bottom--
        }
        // Only lock in a sub-region if the moving band is at least 4 rows tall (otherwise keep full screen).
        if (bottom - top + 1 >= 4) {
            // Re-index existing tape rows if scrollTopRow shifted from 0 -> top.
            if (top != scrollTopRow || bottom != scrollBottomRow) {
                scrollTopRow = top
                scrollBottomRow = bottom
                tape.clear()
                storeViewportIntoTape(previous, remoteViewportRow)
            }
            scrollRegionDetected = true
        }
    }

    /**
     * Find the vertical shift `d` such that `current[topRow + r]` matches `previous[topRow + r + d]`.
     * - `d < 0`: viewport scrolled UP into older history (content moved DOWN on screen:
     *   `current[topRow + r] == previous[topRow + r + d]` means `current[topRow + (-d)] == previous[topRow]`).
     * - `d > 0`: viewport scrolled DOWN toward newer content (content moved UP on screen).
     * Returns `null` if no shift produces a confident match (completely different screen).
     */
    internal fun detectVerticalShift(
        previous: Array<CachedTerminalRow>,
        current: Array<CachedTerminalRow>,
        topRow: Int,
        bottomRow: Int,
        expectedDelta: Int,
        expectedDir: Int,
    ): Int? {
        val h = bottomRow - topRow + 1
        if (h <= 1) return 0
        val maxShift = max(1, h - 2)

        var bestShift: Int? = null
        var bestScore = -1.0

        for (d in -maxShift..maxShift) {
            val overlap = h - abs(d)
            if (overlap < 2) continue
            var exact = 0
            var infoExact = 0
            var infoTotal = 0
            for (r in 0 until h) {
                val prevR = r + d
                if (prevR !in 0 until h) continue
                val pRow = previous[topRow + prevR]
                val cRow = current[topRow + r]
                val isInfo = pRow.isInformative || cRow.isInformative
                if (isInfo) infoTotal++
                if (pRow.contentHash == cRow.contentHash) {
                    exact++
                    if (isInfo) infoExact++
                }
            }
            val exactRatio = exact.toDouble() / overlap.toDouble()
            val infoRatio = if (infoTotal > 0) infoExact.toDouble() / infoTotal.toDouble() else exactRatio
            val valid = if (infoTotal >= 2) {
                infoRatio >= 0.72 && exactRatio >= 0.65
            } else {
                exactRatio >= 0.85
            }
            if (!valid) continue

            // Prefer higher informative match ratio, then more matched rows, with gentle tie-breaker
            // favoring expected direction/distance (helps when repeated blank/identical rows exist).
            var score = infoRatio * 100.0 + exactRatio * 40.0 + min(infoExact, 12) * 1.5
            if (expectedDir != 0 && d != 0 && sign(d.toFloat()).toInt() == expectedDir) {
                score += 2.0
            }
            if (expectedDelta != 0) {
                val distErr = abs(d - expectedDelta)
                score -= min(distErr, 20) * 0.05
            }
            if (score > bestScore) {
                bestScore = score
                bestShift = d
            }
        }
        return bestShift
    }

    private fun findTapeMatch(frameRows: Array<CachedTerminalRow>): Int? {
        if (tape.isEmpty()) return null
        val top = scrollTopRow.coerceIn(0, max(frameRows.size - 1, 0))
        val bottom = scrollBottomRow.coerceIn(top, max(frameRows.size - 1, 0))
        val h = bottom - top + 1
        if (h < 3) return null
        // Pick an informative probe row near the middle of the scrollable region and match against tape.
        var probeOffset = -1
        val mid = h / 2
        for (delta in 0 until h) {
            val cand = if (delta % 2 == 0) mid + delta / 2 else mid - (delta + 1) / 2
            if (cand in 0 until h && frameRows[top + cand].isInformative) {
                probeOffset = cand
                break
            }
        }
        if (probeOffset < 0) return null
        val probeHash = frameRows[top + probeOffset].contentHash
        for ((vRow, cached) in tape) {
            if (cached.contentHash == probeHash) {
                val candidateAnchor = vRow - probeOffset
                if (matchesTapeAt(frameRows, candidateAnchor)) return candidateAnchor
            }
        }
        return null
    }

    private fun matchesTapeAt(frameRows: Array<CachedTerminalRow>, anchorRow: Int): Boolean {
        val top = scrollTopRow.coerceIn(0, max(frameRows.size - 1, 0))
        val bottom = scrollBottomRow.coerceIn(top, max(frameRows.size - 1, 0))
        val h = bottom - top + 1
        if (h < 2) return false
        var matched = 0
        var checked = 0
        for (r in 0 until h) {
            val expected = tape[anchorRow + r] ?: continue
            checked++
            if (expected.contentHash == frameRows[top + r].contentHash) matched++
        }
        return checked >= max(2, h / 2) && matched.toFloat() / checked.toFloat() >= 0.75f
    }

    private fun storeViewportIntoTape(frameRows: Array<CachedTerminalRow>, vpBaseRow: Int) {
        val top = scrollTopRow.coerceIn(0, max(frameRows.size - 1, 0))
        val bottom = scrollBottomRow.coerceIn(top, max(frameRows.size - 1, 0))
        val wasEmpty = tape.isEmpty()
        for (r in top..bottom) {
            val vRow = vpBaseRow + (r - top)
            tape[vRow] = frameRows[r]
            if (wasEmpty && r == top) {
                minCachedRow = vRow
                maxCachedRow = vRow
            } else {
                if (vRow < minCachedRow) minCachedRow = vRow
                if (vRow > maxCachedRow) maxCachedRow = vRow
            }
        }
    }

    private fun clearTapeOutsideViewport(vpBaseRow: Int) {
        val keepMin = vpBaseRow
        val keepMax = vpBaseRow + scrollViewportRows - 1
        tape.keys.retainAll { it in keepMin..keepMax }
        minCachedRow = keepMin
        maxCachedRow = keepMax
    }

    private fun evictDistantTapeRows() {
        if (tape.size <= MAX_TAPE_ROWS) return
        val center = remoteViewportRow
        val half = MAX_TAPE_ROWS / 2
        val keepMin = center - half
        val keepMax = center + half
        tape.keys.retainAll { it in keepMin..keepMax }
        if (tape.isEmpty()) {
            minCachedRow = remoteViewportRow
            maxCachedRow = remoteViewportRow
        } else {
            var lo = Int.MAX_VALUE
            var hi = Int.MIN_VALUE
            for (k in tape.keys) {
                if (k < lo) lo = k
                if (k > hi) hi = k
            }
            minCachedRow = lo
            maxCachedRow = hi
        }
    }

    private fun countChangedRows(a: Array<CachedTerminalRow>, b: Array<CachedTerminalRow>, top: Int, bottom: Int): Int {
        var count = 0
        for (r in top..bottom) {
            if (a[r].contentHash != b[r].contentHash) count++
        }
        return count
    }

    private fun remainingAfterShift(pending: Int, observedShift: Int): Int {
        if (pending == 0 || observedShift == 0) return pending
        if ((pending > 0 && observedShift > 0) || (pending < 0 && observedShift < 0)) {
            val rem = pending - observedShift
            return if ((pending > 0 && rem < 0) || (pending < 0 && rem > 0)) 0 else rem
        }
        return pending
    }

    companion object {
        const val DEFAULT_PREWARM_ROWS: Int = 48
        const val PREWARM_QUIET_MS: Long = 120L
        private const val MAX_TAPE_ROWS: Int = 2400
    }
}
