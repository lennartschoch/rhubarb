// Adapted from chuchu (https://github.com/jossephus/chuchu, MIT; see native/LICENSE-chuchu).
package dev.jwise.rhubarb.ghostty

import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.animation.AnimationUtils
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.round

@Composable
fun TerminalCanvas(
    snapshot: TerminalSnapshot,
    modifier: Modifier = Modifier,
    fontSizeSp: Float = 14f,
    fitSnapshotToCanvas: Boolean = false,
    // Rhubarb: with fitSnapshotToCanvas, scale to the canvas width and anchor the bottom
    // rows (the prompt) when the grid is taller than the canvas, instead of fitting both ways.
    fitWidth: Boolean = false,
    // Rhubarb: true only when a parent horizontalScroll can actually pan (zoomed Mac-width grid).
    canHorizontalPan: Boolean = false,
    // Rhubarb: long-press always selects text on the phone, even when the program reports
    // mouse drags (Claude Code does), since a drag sent to the Mac would select there instead.
    clientSelectionOnly: Boolean = false,
    enableGestures: Boolean = true,
    cursorColor: Color = Color.White.copy(alpha = 0.28f),
    cursorTextColor: Color? = null,
    selectionBackgroundColor: Color = Color(0x663B82F6),
    selectionForegroundColor: Color? = null,
    // Hoisted: the host owns selection state so it can render drag handles
    // and mutate either endpoint independently.
    selection: TerminalSelection? = null,
    onSelectionChange: (TerminalSelection?) -> Unit = {},
    terminalHandle: Long = 0,
    onResize: (cols: Int, rows: Int, cellWidth: Int, cellHeight: Int, widthPx: Int, heightPx: Int) -> Unit =
        { _, _, _, _, _, _ -> },
    onTap: () -> Unit = {},
    onPrimaryClick: (x: Float, y: Float) -> Unit = { _, _ -> },
    onAppSelectionDrag: (action: Int, x: Float, y: Float) -> Unit = { _, _, _ -> },
    onScroll: (delta: Int, x: Float, y: Float) -> Unit = { _, _, _ -> },
    // Rhubarb: fast local scrollback viewport commit (pairs with overscan row caching).
    onLocalScroll: ((deltaRows: Int) -> Unit)? = null,
    // Rhubarb: coalesced host wheel events for alt-screen / mouse-reporting programs.
    onRemoteWheel: ((deltaLines: Int, col: Int, row: Int) -> Unit)? = null,
    onCancelRemoteWheel: () -> Unit = {},
    // Rhubarb: when true (e.g. owned Pi pane), silently pre-warm ~48 rows above bottom viewport.
    enableRemotePreWarm: Boolean = false,
    // Rhubarb: running program name (e.g. "Pi", "Antigravity") for remote scroll-back indicator detection.
    programName: String? = null,
    // Rhubarb: incremented by caller when jumping to bottom / typing to cancel active flings immediately.
    scrollToBottomTick: Int = 0,
    // Rhubarb: incremented when starting a remote jump-to-bottom (drops stale pre-jump tape & prevRows).
    remoteJumpResetTick: Int = 0,
    // Rhubarb: incremented after a remote jump-to-bottom completes to cleanly re-anchor row 0 as bottom.
    remoteReanchorBottomTick: Int = 0,
    // Rhubarb: edge-triggered notification when local or remote scroll-back state flips (0 recompositions during scroll).
    onScrolledBackChange: (Boolean) -> Unit = {},
    // Rhubarb: writes latest remote scroll status into caller's non-Compose holder (0 recompositions during scroll).
    onRemoteScrollStatus: (RemoteScrollStatus) -> Unit = {},
    // Rhubarb: invoked on finger touch-down so caller can cancel any in-flight remote jump-to-bottom.
    onUserTouchDown: () -> Unit = {},
    minFontSizeSp: Float = 1f,
    maxFontSizeSp: Float = Float.MAX_VALUE,
    onFontSizeChange: (sizeSp: Float) -> Unit = {},
    onSelectionChanged: (TerminalSelectionState?) -> Unit = {},
    // Rhubarb: long-pressing a link calls this instead of starting a selection.
    onLinkLongPress: ((url: String) -> Unit)? = null,
    // Rhubarb: long-pressing a file path calls this (download it from the Mac).
    onPathLongPress: ((path: String) -> Unit)? = null,
    // Rhubarb: find-in-scrollback matches to tint, and which one is current.
    searchMatches: List<SearchMatch> = emptyList(),
    currentMatch: SearchMatch? = null,
    // Debug benchmark hook (null in production; zero overhead when null).
    onFrameTelemetry: ((TerminalFrameTelemetry) -> Unit)? = null,
) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val coroutineScope = rememberCoroutineScope()
    val fontSizePx = with(density) { fontSizeSp.sp.toPx() }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var lastResizedGrid by remember { mutableStateOf(Pair(0, 0)) }
    val doubleTapState = remember { DoubleTapState() }
    val androidViewConfiguration = remember(context) { ViewConfiguration.get(context) }
    val touchSlopPx = remember(androidViewConfiguration) { androidViewConfiguration.scaledTouchSlop.toFloat() }
    val longPressSlopPx = remember(touchSlopPx) { touchSlopPx * 1.5f }
    val minFlingVelocityPx = remember(androidViewConfiguration) { androidViewConfiguration.scaledMinimumFlingVelocity.toFloat() }
    val maxFlingVelocityPx = remember(androidViewConfiguration) { androidViewConfiguration.scaledMaximumFlingVelocity.toFloat() }
    val longPressTimeoutMillis = remember { ViewConfiguration.getLongPressTimeout().toLong() }
    val autoScrollEdgeZonePx = with(density) { 48.dp.toPx() }
    val autoScrollIntervalMs = 55L
    val doubleTapTimeoutMillis = remember { ViewConfiguration.getDoubleTapTimeout().toLong() }
    val doubleTapSlopPx = remember(androidViewConfiguration) { androidViewConfiguration.scaledDoubleTapSlop.toFloat() }
    // System fonts: monospace for text; Android's own fallback chain covers symbols.
    val primaryTypeface = Typeface.MONOSPACE
    val symbolsTypeface = Typeface.MONOSPACE
    val fallbackTypeface = Typeface.DEFAULT
    val primaryTextPaint = remember(primaryTypeface, fontSizePx) {
        Paint().apply {
            isAntiAlias = true
            textAlign = Paint.Align.LEFT
            textSize = fontSizePx
            typeface = primaryTypeface
        }
    }
    val symbolsTextPaint = remember(symbolsTypeface, fontSizePx) {
        Paint().apply {
            isAntiAlias = true
            textAlign = Paint.Align.LEFT
            textSize = fontSizePx
            typeface = symbolsTypeface
        }
    }
    val fallbackTextPaint = remember(fallbackTypeface, fontSizePx) {
        Paint().apply {
            isAntiAlias = true
            textAlign = Paint.Align.LEFT
            textSize = fontSizePx
            typeface = fallbackTypeface
        }
    }
    val emojiTextPaint = remember(fontSizePx) {
        Paint().apply {
            isAntiAlias = true
            textAlign = Paint.Align.LEFT
            textSize = fontSizePx
            typeface = Typeface.DEFAULT
        }
    }
    val bgPaint = remember {
        Paint().apply {
            isAntiAlias = false
            style = Paint.Style.FILL
        }
    }
    val cursorPaint = remember {
        Paint().apply {
            isAntiAlias = false
            style = Paint.Style.FILL
        }
    }
    val drawBuffer = remember { StringBuilder(256) }
    val singleGlyphCache = remember {
        HashMap<Int, String>(256).apply {
            for (cp in 33..126) this[cp] = cp.toChar().toString()
        }
    }
    val singlePaintChoiceCache = remember(primaryTypeface, symbolsTypeface, fallbackTypeface) {
        HashMap<Int, Int>(256)
    }
    val substituteCache = remember(primaryTypeface, fallbackTypeface) { HashMap<Int, Int>(16) }
    val clusterPaintChoiceCache = remember(primaryTypeface, symbolsTypeface, fallbackTypeface) {
        HashMap<String, Int>(64)
    }
    val fontMetrics = primaryTextPaint.fontMetrics
    val measuredHeight = fontMetrics.descent - fontMetrics.ascent
    val cellHeightPx = if (measuredHeight > 1f) measuredHeight else 16f
    val measuredWidth = primaryTextPaint.measureText("M")
    val cellWidthPx = if (measuredWidth > 1f) measuredWidth else 8f
    val baselineOffset = -fontMetrics.ascent
    val cellWidthInt = max(1, ceil(cellWidthPx).toInt())
    val cellHeightInt = max(1, ceil(cellHeightPx).toInt())
    val cellWidth = cellWidthInt.toFloat()
    val cellHeight = cellHeightInt.toFloat()
    val selectionBackgroundArgb = selectionBackgroundColor.toArgb()
    val selectionForegroundArgb = selectionForegroundColor?.toArgb()
    val hasSelectionFg = selectionForegroundArgb != null
    val cursorColorArgb = cursorColor.toArgb()
    val cursorTextColorArgb = cursorTextColor?.toArgb()

    // Client-side smooth scroll state layered over snapshot overscan rows (zero-recomposition Draw reads).
    val scrollFriction = remember { ViewConfiguration.getScrollFriction() }
    val splineFling = remember(density.density, scrollFriction) { AndroidSplineFling(density.density, scrollFriction) }
    val localScrollState = remember { LocalScrollBufferState() }
    val visualOffsetPxState = remember { mutableFloatStateOf(0f) }
    val remoteScrollState = remember { RemoteScrollViewportState() }
    val remoteVisualOffsetPxState = remember { mutableFloatStateOf(0f) }
    val remoteRenderTick = remember { mutableIntStateOf(0) }
    val remotePumpTick = remember { mutableIntStateOf(0) }
    val activeFlingJobRef = remember { arrayOf<Job?>(null) }
    val activeFlingVelocityRef = remember { FloatArray(1) }
    // Animatable read exclusively inside Canvas draw phase -> zero recompositions during 120fps scrolling.
    val scrollbarAlpha = remember { Animatable(0f) }
    val scrollbarFadeJobRef = remember { arrayOf<Job?>(null) }

    fun showScrollbarIfNeeded() {
        scrollbarFadeJobRef[0]?.cancel()
        scrollbarFadeJobRef[0] = null
        if (scrollbarAlpha.targetValue < 1f) {
            coroutineScope.launch {
                scrollbarAlpha.animateTo(1f, tween(durationMillis = 80))
            }
        }
    }

    fun scheduleScrollbarHide() {
        scrollbarFadeJobRef[0]?.cancel()
        scrollbarFadeJobRef[0] = coroutineScope.launch {
            delay(800)
            if (activeFlingJobRef[0]?.isActive != true) {
                scrollbarAlpha.animateTo(0f, tween(durationMillis = 420))
            }
        }
    }

    val currentSplineFling = rememberUpdatedState(splineFling)
    val currentEnableRemotePreWarm = rememberUpdatedState(enableRemotePreWarm)
    val currentProgramName = rememberUpdatedState(programName)
    val currentSnapshot = rememberUpdatedState(snapshot)
    val currentCellHeight = rememberUpdatedState(cellHeight)
    val currentOnScrolledBackChange = rememberUpdatedState(onScrolledBackChange)
    val currentOnRemoteScrollStatus = rememberUpdatedState(onRemoteScrollStatus)
    val currentOnUserTouchDown = rememberUpdatedState(onUserTouchDown)
    val lastReportedScrolledBack = remember { booleanArrayOf(false) }

    fun computeScrolledBack(snap: TerminalSnapshot, ch: Float, prog: String?): Boolean {
        return if (snap.remoteScroll && snap.viewportAtBottom && localScrollState.offsetPx == 0f) {
            if (remoteScrollState.isPreWarming) {
                false
            } else {
                remoteScrollState.isScrolledBack(ch) ||
                    findRemoteScrollIndicator(
                        snapshot = snap,
                        programName = prog,
                        scrollBottomRow = if (remoteScrollState.scrollRegionDetected) remoteScrollState.scrollBottomRow else null,
                    ) != null
            }
        } else {
            localScrollState.isScrolledBack(
                viewportScrollY = snap.viewportScrollY,
                viewportAtBottom = snap.viewportAtBottom,
                maxScrollY = snap.maxScrollY,
                cellHeight = ch,
            )
        }
    }

    fun syncScrollIndicators(snap: TerminalSnapshot, ch: Float) {
        if (snap.remoteScroll) {
            currentOnRemoteScrollStatus.value(remoteScrollState.status(ch))
        }
        val scrolled = computeScrolledBack(snap, ch, currentProgramName.value)
        if (scrolled != lastReportedScrolledBack[0]) {
            lastReportedScrolledBack[0] = scrolled
            currentOnScrolledBackChange.value(scrolled)
        }
    }

    // Reconcile snapshot overscan rebase & remote row-tape stitching synchronously BEFORE Canvas draws.
    val lastReconciledRef = remember { arrayOf<TerminalSnapshot?>(null) }
    if (lastReconciledRef[0] !== snapshot) {
        lastReconciledRef[0] = snapshot
        localScrollState.onSnapshot(
            viewportScrollY = snapshot.viewportScrollY,
            viewportAtBottom = snapshot.viewportAtBottom,
            overscanAbove = snapshot.overscanAbove,
            overscanBelow = snapshot.overscanBelow,
            maxScrollY = snapshot.maxScrollY,
            cellHeight = cellHeight,
            remoteScroll = snapshot.remoteScroll,
        )
        visualOffsetPxState.floatValue = localScrollState.renderOffsetPx(
            snapshot.overscanAbove,
            snapshot.overscanBelow,
            cellHeight,
        )
        remoteScrollState.onSnapshot(snapshot, cellHeight, SystemClock.uptimeMillis())
        remoteVisualOffsetPxState.floatValue = remoteScrollState.visualOffsetPx
    }

    val snapshotScrolledBack = computeScrolledBack(snapshot, cellHeight, programName)
    val snapshotRemoteStatus = if (snapshot.remoteScroll) remoteScrollState.status(cellHeight) else RemoteScrollStatus()
    androidx.compose.runtime.SideEffect {
        currentOnRemoteScrollStatus.value(snapshotRemoteStatus)
        if (snapshotScrolledBack != lastReportedScrolledBack[0]) {
            lastReportedScrolledBack[0] = snapshotScrolledBack
            currentOnScrolledBackChange.value(snapshotScrolledBack)
        }
    }

    LaunchedEffect(scrollToBottomTick) {
        if (scrollToBottomTick > 0) {
            activeFlingJobRef[0]?.cancel()
            activeFlingJobRef[0] = null
            activeFlingVelocityRef[0] = 0f
            localScrollState.reset()
            visualOffsetPxState.floatValue = 0f
            remoteScrollState.cancelAndSnapToLive(cellHeight)
            remoteVisualOffsetPxState.floatValue = remoteScrollState.visualOffsetPx
            remoteRenderTick.intValue++
            remotePumpTick.intValue++
            syncScrollIndicators(currentSnapshot.value, currentCellHeight.value)
            scheduleScrollbarHide()
        }
    }

    LaunchedEffect(remoteJumpResetTick) {
        if (remoteJumpResetTick > 0) {
            activeFlingJobRef[0]?.cancel()
            activeFlingJobRef[0] = null
            activeFlingVelocityRef[0] = 0f
            localScrollState.reset()
            visualOffsetPxState.floatValue = 0f
            remoteScrollState.prepareForJumpToBottom(confirmAtBottom = false)
            remoteVisualOffsetPxState.floatValue = 0f
            remoteRenderTick.intValue++
            remotePumpTick.intValue++
            syncScrollIndicators(currentSnapshot.value, currentCellHeight.value)
            scheduleScrollbarHide()
        }
    }

    LaunchedEffect(remoteReanchorBottomTick) {
        if (remoteReanchorBottomTick > 0) {
            remoteScrollState.prepareForJumpToBottom(confirmAtBottom = true, snapshot = currentSnapshot.value)
            remoteVisualOffsetPxState.floatValue = 0f
            remoteRenderTick.intValue++
            remotePumpTick.intValue++
            syncScrollIndicators(currentSnapshot.value, currentCellHeight.value)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            activeFlingJobRef[0]?.cancel()
            activeFlingJobRef[0] = null
            activeFlingVelocityRef[0] = 0f
            scrollbarFadeJobRef[0]?.cancel()
            scrollbarFadeJobRef[0] = null
        }
    }

    val currentOnSelectionChanged = rememberUpdatedState(onSelectionChanged)
    val currentSelectionState = rememberUpdatedState(selection)
    val currentOnSelectionChange = rememberUpdatedState(onSelectionChange)
    val currentOnTap = rememberUpdatedState(onTap)
    val currentOnPrimaryClick = rememberUpdatedState(onPrimaryClick)
    val currentOnAppSelectionDrag = rememberUpdatedState(onAppSelectionDrag)
    val currentOnScroll = rememberUpdatedState(onScroll)
    val currentOnLocalScroll = rememberUpdatedState(onLocalScroll)
    val currentOnRemoteWheel = rememberUpdatedState(onRemoteWheel)
    val currentOnCancelRemoteWheel = rememberUpdatedState(onCancelRemoteWheel)
    val currentOnFontSizeChange = rememberUpdatedState(onFontSizeChange)
    val currentFontSizeSp = rememberUpdatedState(fontSizeSp)
    val currentMinFontSizeSp = rememberUpdatedState(minFontSizeSp)
    val currentMaxFontSizeSp = rememberUpdatedState(maxFontSizeSp)
    val currentCellWidth = rememberUpdatedState(cellWidth)
    val currentFitSnapshotToCanvas = rememberUpdatedState(fitSnapshotToCanvas)
    val currentFitWidth = rememberUpdatedState(fitWidth)
    val currentCanHorizontalPan = rememberUpdatedState(canHorizontalPan)
    val currentHaptics = rememberUpdatedState(haptics)
    val currentTouchSlopPx = rememberUpdatedState(touchSlopPx)
    val currentLongPressSlopPx = rememberUpdatedState(longPressSlopPx)
    val currentMinFlingVelocityPx = rememberUpdatedState(minFlingVelocityPx)
    val currentMaxFlingVelocityPx = rememberUpdatedState(maxFlingVelocityPx)
    val currentOnLinkLongPress = rememberUpdatedState(onLinkLongPress)
    val currentOnPathLongPress = rememberUpdatedState(onPathLongPress)
    val currentLongPressTimeoutMillis = rememberUpdatedState(longPressTimeoutMillis)
    val currentAutoScrollEdgeZonePx = rememberUpdatedState(autoScrollEdgeZonePx)
    val currentDoubleTapTimeoutMillis = rememberUpdatedState(doubleTapTimeoutMillis)
    val currentDoubleTapSlopPx = rememberUpdatedState(doubleTapSlopPx)
    val ghosttyBridge = remember { GhosttyBridge() }

    var selectionViewportBaseline by remember { mutableStateOf<Int?>(null) }
    var autoScrollingSelection by remember { mutableStateOf(false) }

    // Background pump for remote alt-screen upfront pre-warming and post-scroll settle convergence.
    LaunchedEffect(snapshot, enableRemotePreWarm, remotePumpTick.intValue) {
        if (!snapshot.remoteScroll || currentOnRemoteWheel.value == null) return@LaunchedEffect
        while (isActive) {
            val s = currentSnapshot.value
            if (!s.remoteScroll) break
            val ch = currentCellHeight.value
            val nowMs = SystemClock.uptimeMillis()
            val prevOffset = remoteScrollState.visualOffsetPx
            val cmd = remoteScrollState.pollRemoteCommand(
                cellHeight = ch,
                nowMs = nowMs,
                enablePreWarm = currentEnableRemotePreWarm.value,
            )
            if (remoteScrollState.visualOffsetPx != prevOffset) {
                remoteVisualOffsetPxState.floatValue = remoteScrollState.visualOffsetPx
                remoteRenderTick.intValue++
            }
            syncScrollIndicators(s, ch)
            if (cmd != null) {
                currentOnRemoteWheel.value?.invoke(cmd.wheelEvents, cmd.col, cmd.row)
            }
            val needsMore = remoteScrollState.shouldRenderFromCache(ch) ||
                (currentEnableRemotePreWarm.value &&
                    remoteScrollState.preWarmPhase != RemoteScrollViewportState.PreWarmPhase.Done &&
                    remoteScrollState.topBoundaryRow == null)
            if (!needsMore) break
            delay(20L)
        }
    }

    val autoScrollChannel = remember { Channel<TerminalScrollDelta>(capacity = Channel.UNLIMITED) }
    LaunchedEffect(autoScrollChannel) {
        while (isActive) {
            val first = autoScrollChannel.receive()
            var accumulated = first.delta
            var latest = first
            while (true) {
                val next = autoScrollChannel.tryReceive().getOrNull() ?: break
                accumulated += next.delta
                latest = next
            }
            if (accumulated != 0) {
                val s = currentSnapshot.value
                if (s.remoteScroll && s.viewportAtBottom && currentOnRemoteWheel.value != null) {
                    val col = floor(latest.x / currentCellWidth.value).toInt().coerceIn(0, max(s.cols - 1, 0))
                    val row = floor(latest.y / currentCellHeight.value).toInt().coerceIn(0, max(s.rows - 1, 0))
                    currentOnRemoteWheel.value?.invoke(accumulated, col, row)
                } else {
                    currentOnLocalScroll.value?.invoke(accumulated) ?: currentOnScroll.value(accumulated, latest.x, latest.y)
                }
            }
            withFrameNanos { }
        }
    }

    val currentSelection = selection
    if (currentSelection != null) {
        LaunchedEffect(snapshot, currentSelection, cellWidth, cellHeight, canvasSize, terminalHandle) {
            currentOnSelectionChanged.value(
                buildSelectionState(
                    snapshot = snapshot,
                    selection = currentSelection,
                    cellWidth = cellWidth,
                    cellHeight = cellHeight,
                    canvasWidthPx = canvasSize.width,
                    canvasHeightPx = canvasSize.height,
                    terminalHandle = terminalHandle,
                    ghosttyBridge = ghosttyBridge,
                ),
            )
        }
    } else {
        LaunchedEffect(currentSelection) {
            currentOnSelectionChanged.value(null)
        }
    }
    val hasSelection = selection != null
    LaunchedEffect(hasSelection) {
        selectionViewportBaseline = if (hasSelection) currentSnapshot.value.viewportScrollY else null
    }

    LaunchedEffect(snapshot.viewportScrollY) {
        remapSelectionForViewportScroll(
            snapshot = snapshot,
            selection = currentSelectionState.value,
            baseline = selectionViewportBaseline,
            autoScrollingSelection = autoScrollingSelection,
            onBaselineChange = { selectionViewportBaseline = it },
            onSelectionChange = currentOnSelectionChange.value,
        )
    }

    LaunchedEffect(canvasSize, cellWidth, cellHeight) {
        if (canvasSize.width <= 0 || canvasSize.height <= 0) return@LaunchedEffect
        val cols = max(1, floor(canvasSize.width / cellWidth).toInt())
        val rows = max(1, floor(canvasSize.height / cellHeight).toInt())
        val grid = Pair(cols, rows)
        if (grid != lastResizedGrid) {
            lastResizedGrid = grid
            onResize(cols, rows, cellWidthInt, cellHeightInt, canvasSize.width, canvasSize.height)
        }
    }

    val canvasModifier = modifier
        .fillMaxSize()
        .onSizeChanged { size ->
            canvasSize = size
        }
        .let { baseModifier ->
            if (!enableGestures) {
                baseModifier
            } else {
                baseModifier.pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)

                        fun snapshotScale(s: TerminalSnapshot): Float {
                            if (!currentFitSnapshotToCanvas.value) return 1f
                            val cols = max(s.cols, 1)
                            val rows = max(s.rows, 1)
                            val contentWidth = cols * currentCellWidth.value
                            val contentHeight = rows * currentCellHeight.value
                            if (contentWidth <= 0f || contentHeight <= 0f) return 1f
                            return fitTransform(
                                canvasSize.width.toFloat(),
                                canvasSize.height.toFloat(),
                                contentWidth,
                                contentHeight,
                                currentFitWidth.value,
                            ).scale.coerceAtLeast(0.01f)
                        }

                        fun toSnapshotSpace(position: Offset, s: TerminalSnapshot): Offset {
                            if (!currentFitSnapshotToCanvas.value) return position
                            val cols = max(s.cols, 1)
                            val rows = max(s.rows, 1)
                            val contentWidth = cols * currentCellWidth.value
                            val contentHeight = rows * currentCellHeight.value
                            if (contentWidth <= 0f || contentHeight <= 0f) return position
                            val t = fitTransform(
                                canvasSize.width.toFloat(),
                                canvasSize.height.toFloat(),
                                contentWidth,
                                contentHeight,
                                currentFitWidth.value,
                            )
                            if (t.scale <= 0f) return position
                            return Offset((position.x - t.offsetX) / t.scale, (position.y - t.offsetY) / t.scale)
                        }

                        fun isRemoteMode(s: TerminalSnapshot): Boolean =
                            s.remoteScroll && s.viewportAtBottom && localScrollState.offsetPx == 0f

                        fun settleLocalScroll() {
                            val ch = currentCellHeight.value
                            val commit = localScrollState.settle(ch)
                            val s = currentSnapshot.value
                            visualOffsetPxState.floatValue = localScrollState.renderOffsetPx(s.overscanAbove, s.overscanBelow, ch)
                            syncScrollIndicators(s, ch)
                            if (commit != 0) {
                                currentOnLocalScroll.value?.invoke(commit)
                                    ?: currentOnScroll.value(commit, 0f, 0f)
                            }
                        }

                        // Touching down while a fling or remote jump-to-bottom is running halts it immediately.
                        currentOnUserTouchDown.value()
                        val caughtFling = activeFlingJobRef[0]?.isActive == true
                        activeFlingJobRef[0]?.cancel()
                        activeFlingJobRef[0] = null
                        activeFlingVelocityRef[0] = 0f
                        if (caughtFling) {
                            currentOnCancelRemoteWheel.value()
                        }
                        val downSnap = currentSnapshot.value
                        if (isRemoteMode(downSnap)) {
                            remoteScrollState.onTouchDown(currentCellHeight.value)
                            remoteVisualOffsetPxState.floatValue = remoteScrollState.visualOffsetPx
                            remoteRenderTick.intValue++
                        }

                        // Use Android's native platform VelocityTracker (identical to ScrollView/RecyclerView)
                        // so fling launch velocity matches native Android views across all digitizers & APIs.
                        val platformVelocityTracker = VelocityTracker.obtain()
                        val gestureDownTimeMs = down.uptimeMillis
                        run {
                            val ev = MotionEvent.obtain(
                                gestureDownTimeMs, down.uptimeMillis, MotionEvent.ACTION_DOWN,
                                down.position.x, down.position.y, 0,
                            )
                            platformVelocityTracker.addMovement(ev)
                            ev.recycle()
                        }

                        var startPinchDistance: Float? = null
                        var anchorFontSp = 0f
                        var lastSentSp = 0f
                        // Match AOSP ScrollView: catching an active fling enters vertical drag mode
                        // immediately with zero touch-slop dead zone so chained flicks track 1:1.
                        var didScroll = caughtFling
                        var didPinch = false
                        var didDragGesture = caughtFling
                        var selectionCleared = false
                        var lastSinglePointerId = down.id
                        var dragMode = if (caughtFling) DragMode.VerticalScroll else DragMode.None
                        var lastEventUptime = down.uptimeMillis
                        val longPressDeadline = down.uptimeMillis + currentLongPressTimeoutMillis.value
                        var lastPointerPos = down.position
                        var autoScrollDir = 0

                        fun applyVerticalDelta(
                            deltaSnapY: Float,
                            snapPos: Offset,
                            nowMs: Long = SystemClock.uptimeMillis(),
                            predictedTargetOffsetPx: Float? = null,
                        ): Boolean {
                            val s = currentSnapshot.value
                            val ch = currentCellHeight.value
                            if (isRemoteMode(s)) {
                                val hitBoundary = remoteScrollState.applyDragPx(deltaSnapY, ch)
                                remoteVisualOffsetPxState.floatValue = remoteScrollState.visualOffsetPx
                                remoteRenderTick.intValue++
                                showScrollbarIfNeeded()
                                val cmd = remoteScrollState.pollRemoteCommand(
                                    cellHeight = ch,
                                    nowMs = nowMs,
                                    predictedTargetOffsetPx = predictedTargetOffsetPx ?: remoteScrollState.visualOffsetPx,
                                    enablePreWarm = false,
                                )
                                syncScrollIndicators(s, ch)
                                if (cmd != null) {
                                    currentOnRemoteWheel.value?.invoke(cmd.wheelEvents, cmd.col, cmd.row)
                                        ?: currentOnScroll.value(cmd.wheelEvents, snapPos.x, snapPos.y)
                                }
                                return hitBoundary
                            }
                            val step = localScrollState.applyDragPx(
                                deltaSnapY = deltaSnapY,
                                overscanAbove = s.overscanAbove,
                                overscanBelow = s.overscanBelow,
                                viewportScrollY = s.viewportScrollY,
                                maxScrollY = s.maxScrollY,
                                cellHeight = ch,
                            )
                            visualOffsetPxState.floatValue = localScrollState.renderOffsetPx(
                                s.overscanAbove,
                                s.overscanBelow,
                                ch,
                            )
                            syncScrollIndicators(s, ch)
                            if (s.maxScrollY > 0) showScrollbarIfNeeded()
                            if (step.commitRows != 0) {
                                currentOnLocalScroll.value?.invoke(step.commitRows)
                                    ?: currentOnScroll.value(step.commitRows, snapPos.x, snapPos.y)
                            }
                            return step.hitBoundary
                        }

                        fun finishRemoteInteraction() {
                            val s = currentSnapshot.value
                            val ch = currentCellHeight.value
                            if (isRemoteMode(s)) {
                                remoteScrollState.onInteractionFinished(ch)
                                remoteVisualOffsetPxState.floatValue = remoteScrollState.visualOffsetPx
                                remoteRenderTick.intValue++
                                remotePumpTick.intValue++
                                syncScrollIndicators(s, ch)
                            }
                        }

                        try {
                            while (true) {
                                val timeoutMs = (longPressDeadline - lastEventUptime).coerceAtLeast(1L)
                                val inAutoScrollZone = dragMode == DragMode.ClientSelectionDrag && autoScrollDir != 0
                                val event = when {
                                    dragMode == DragMode.None && !didScroll && !didPinch && !didDragGesture && !caughtFling ->
                                        withTimeoutOrNull(timeoutMs) { awaitPointerEvent() }
                                    inAutoScrollZone ->
                                        withTimeoutOrNull(autoScrollIntervalMs) { awaitPointerEvent() }
                                    else -> awaitPointerEvent()
                                }

                                if (event == null) {
                                    if (dragMode == DragMode.None) {
                                        settleLocalScroll()
                                        val s = currentSnapshot.value
                                        val downPos = toSnapshotSpace(down.position, s)
                                        val cell = s.cellAt(downPos.x, downPos.y, currentCellWidth.value, currentCellHeight.value)
                                        val link = currentOnLinkLongPress.value?.let { cb ->
                                            cell?.let { s.urlAt(it) }?.takeIf { !it.startsWith("file:") }?.let { it to cb }
                                        } ?: currentOnPathLongPress.value?.let { cb ->
                                            cell?.let { s.pathAt(it) }?.let { it to cb }
                                        }
                                        if (link != null) {
                                            currentHaptics.value.performHapticFeedback(HapticFeedbackType.LongPress)
                                            link.second(link.first)
                                            didDragGesture = true
                                        } else if (s.appHandlesSelectionDrag && !clientSelectionOnly) {
                                            currentOnAppSelectionDrag.value(TerminalMouseAction.Press, downPos.x, downPos.y)
                                            currentHaptics.value.performHapticFeedback(HapticFeedbackType.LongPress)
                                            didDragGesture = true
                                            dragMode = DragMode.AppMouseDrag
                                        } else if (startSelection(
                                                s,
                                                downPos,
                                                currentCellWidth.value,
                                                currentCellHeight.value,
                                                currentOnSelectionChange.value,
                                            )
                                        ) {
                                            currentHaptics.value.performHapticFeedback(HapticFeedbackType.LongPress)
                                            dragMode = DragMode.ClientSelectionDrag
                                        }
                                        continue
                                    }
                                    val pos = lastPointerPos
                                    val depth = if (autoScrollDir > 0) {
                                        pos.y - (canvasSize.height - currentAutoScrollEdgeZonePx.value)
                                    } else {
                                        currentAutoScrollEdgeZonePx.value - pos.y
                                    }.coerceAtLeast(0f)
                                    val rows = (depth / currentCellHeight.value).toInt().coerceIn(1, 8)
                                    autoScrollChannel.trySend(TerminalScrollDelta(autoScrollDir * rows, pos.x, pos.y))
                                    continue
                                }

                                lastEventUptime = event.changes.maxOfOrNull { it.uptimeMillis } ?: lastEventUptime
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) {
                                    autoScrollDir = 0
                                    autoScrollingSelection = false
                                    val releasedDragMode = dragMode
                                    dragMode = DragMode.None
                                    val upChange = event.changes.firstOrNull { it.id == lastSinglePointerId }
                                        ?: event.changes.firstOrNull()
                                    if (upChange != null) {
                                        for (h in upChange.historical) {
                                            val hev = MotionEvent.obtain(
                                                gestureDownTimeMs, h.uptimeMillis, MotionEvent.ACTION_MOVE,
                                                h.position.x, h.position.y, 0,
                                            )
                                            platformVelocityTracker.addMovement(hev)
                                            hev.recycle()
                                        }
                                        val uev = MotionEvent.obtain(
                                            gestureDownTimeMs, upChange.uptimeMillis, MotionEvent.ACTION_UP,
                                            upChange.position.x, upChange.position.y, 0,
                                        )
                                        platformVelocityTracker.addMovement(uev)
                                        uev.recycle()
                                    }
                                    if (releasedDragMode == DragMode.AppMouseDrag) {
                                        val s = currentSnapshot.value
                                        val releasePos = toSnapshotSpace(lastPointerPos, s)
                                        currentOnAppSelectionDrag.value(TerminalMouseAction.Release, releasePos.x, releasePos.y)
                                        break
                                    }
                                    if (releasedDragMode == DragMode.VerticalScroll) {
                                        val maxVel = currentMaxFlingVelocityPx.value
                                        val minVel = currentMinFlingVelocityPx.value
                                        platformVelocityTracker.computeCurrentVelocity(1000, maxVel)
                                        val rawVy = platformVelocityTracker.yVelocity
                                        val launchVy = if (abs(rawVy) >= minVel) {
                                            rawVy.coerceIn(-maxVel, maxVel)
                                        } else {
                                            0f
                                        }
                                        val fling = if (launchVy != 0f) {
                                            currentSplineFling.value.createFling(launchVy)
                                        } else {
                                            null
                                        }
                                        if (fling != null && !fling.isFinishedImmediately) {
                                            val s = currentSnapshot.value
                                            val releaseSnapPos = toSnapshotSpace(lastPointerPos, s)
                                            // Anchor fling start to AnimationUtils.currentAnimationTimeMillis()
                                            // (exact clock used by AOSP OverScroller.fling()) and step directly on
                                            // Choreographer + Snapshot.sendApplyNotifications() so the VERY FIRST
                                            // vsync after ACTION_UP draws the fling with zero 1-frame lag!
                                            val flingStartAnimMs = AnimationUtils.currentAnimationTimeMillis()
                                            activeFlingVelocityRef[0] = launchVy
                                            activeFlingJobRef[0] = coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                try {
                                                    var prevPosPx = 0f
                                                    while (isActive) {
                                                        // Execute fling step SYNCHRONOUSLY inside withFrameNanos
                                                        // (Compose's Choreographer CALLBACK_ANIMATION) and flush
                                                        // Snapshot.sendApplyNotifications() so Canvas redraws on
                                                        // THIS exact vsync frame with zero 1-frame sawtooth lag!
                                                        val finished = withFrameNanos {
                                                            val nowAnimMs = AnimationUtils.currentAnimationTimeMillis()
                                                            val elapsedSec = ((nowAnimMs - flingStartAnimMs).coerceAtLeast(0L) / 1000f)
                                                            val posPx = fling.positionAt(elapsedSec)
                                                            val stepCanvasPx = posPx - prevPosPx
                                                            prevPosPx = posPx
                                                            activeFlingVelocityRef[0] = fling.velocityAt(elapsedSec)

                                                            var hitBoundary = false
                                                            if (stepCanvasPx != 0f) {
                                                                val snap = currentSnapshot.value
                                                                val scale = snapshotScale(snap)
                                                                val stepSnapPx = stepCanvasPx / scale
                                                                if (isRemoteMode(snap)) {
                                                                    val lookaheadSec = ((remoteScrollState.estimatedRttMs * 1.8f) / 1000f)
                                                                        .coerceIn(0.08f, 0.30f)
                                                                    val futurePosPx = fling.positionAt(
                                                                        (elapsedSec + lookaheadSec).coerceAtMost(fling.durationSec),
                                                                    )
                                                                    val futureRemainSnapPx = (futurePosPx - posPx) / scale
                                                                    val predictedTarget =
                                                                        remoteScrollState.visualOffsetPx - stepSnapPx - futureRemainSnapPx
                                                                    hitBoundary = applyVerticalDelta(
                                                                        deltaSnapY = stepSnapPx,
                                                                        snapPos = releaseSnapPos,
                                                                        nowMs = SystemClock.uptimeMillis(),
                                                                        predictedTargetOffsetPx = predictedTarget,
                                                                    )
                                                                } else {
                                                                    val ch = currentCellHeight.value
                                                                    val step = localScrollState.applyDragPx(
                                                                        deltaSnapY = stepSnapPx,
                                                                        overscanAbove = snap.overscanAbove,
                                                                        overscanBelow = snap.overscanBelow,
                                                                        viewportScrollY = snap.viewportScrollY,
                                                                        maxScrollY = snap.maxScrollY,
                                                                        cellHeight = ch,
                                                                    )
                                                                    visualOffsetPxState.floatValue = localScrollState.renderOffsetPx(
                                                                        snap.overscanAbove,
                                                                        snap.overscanBelow,
                                                                        ch,
                                                                    )
                                                                    syncScrollIndicators(snap, ch)
                                                                    if (snap.maxScrollY > 0) showScrollbarIfNeeded()
                                                                    if (step.commitRows != 0) {
                                                                        currentOnLocalScroll.value?.invoke(step.commitRows)
                                                                            ?: currentOnScroll.value(step.commitRows, releaseSnapPos.x, releaseSnapPos.y)
                                                                    }
                                                                    hitBoundary = step.hitBoundary
                                                                }
                                                                Snapshot.sendApplyNotifications()
                                                            }
                                                            hitBoundary || fling.isFinished(elapsedSec)
                                                        }
                                                        if (finished) break
                                                    }
                                                    if (isActive) {
                                                        activeFlingVelocityRef[0] = 0f
                                                        finishRemoteInteraction()
                                                        settleLocalScroll()
                                                        Snapshot.sendApplyNotifications()
                                                        scheduleScrollbarHide()
                                                    }
                                                } finally {
                                                    if (activeFlingJobRef[0] === coroutineContext[Job]) {
                                                        activeFlingJobRef[0] = null
                                                        activeFlingVelocityRef[0] = 0f
                                                    }
                                                }
                                            }
                                        } else {
                                            finishRemoteInteraction()
                                            settleLocalScroll()
                                            scheduleScrollbarHide()
                                        }
                                        break
                                    }
                                    finishRemoteInteraction()
                                    if (caughtFling) {
                                        settleLocalScroll()
                                        scheduleScrollbarHide()
                                    }
                                    if (releasedDragMode != DragMode.None) {
                                        break
                                    }
                                    if (!didScroll && !didPinch && !didDragGesture && !caughtFling) {
                                        val tapTime = event.changes.maxOfOrNull { it.uptimeMillis } ?: lastEventUptime
                                        val s = currentSnapshot.value
                                        val tapPos = toSnapshotSpace(down.position, s)
                                        val timeSinceLastTap = tapTime - doubleTapState.lastTime
                                        val distSinceLastTap = hypot(
                                            (tapPos.x - doubleTapState.lastPos.x).toDouble(),
                                            (tapPos.y - doubleTapState.lastPos.y).toDouble(),
                                        ).toFloat()
                                        doubleTapState.lastTime = tapTime
                                        doubleTapState.lastPos = tapPos

                                        if (timeSinceLastTap < currentDoubleTapTimeoutMillis.value &&
                                            distSinceLastTap < currentDoubleTapSlopPx.value
                                        ) {
                                            val cellIdx = s.cellAt(
                                                tapPos.x,
                                                tapPos.y,
                                                currentCellWidth.value,
                                                currentCellHeight.value,
                                            )
                                            if (cellIdx != null) {
                                                val wordRange = s.wordAt(cellIdx)
                                                if (wordRange != null) {
                                                    currentOnSelectionChange.value(TerminalSelection(wordRange.first, wordRange.last))
                                                    currentHaptics.value.performHapticFeedback(HapticFeedbackType.LongPress)
                                                }
                                            }
                                        } else {
                                            if (currentSelectionState.value != null) {
                                                currentOnSelectionChange.value(null)
                                            } else {
                                                currentOnPrimaryClick.value(tapPos.x, tapPos.y)
                                                currentOnTap.value()
                                            }
                                        }
                                    }
                                    break
                                }

                                if (pressed.size >= 2) {
                                    didPinch = true
                                    platformVelocityTracker.clear()
                                    val first = pressed[0].position
                                    val second = pressed[1].position
                                    val distance = hypot(
                                        (first.x - second.x).toDouble(),
                                        (first.y - second.y).toDouble(),
                                    ).toFloat()
                                    if (startPinchDistance == null && distance > 0f) {
                                        startPinchDistance = distance
                                        anchorFontSp = currentFontSizeSp.value
                                        lastSentSp = round(anchorFontSp)
                                    }
                                    val startDistance = startPinchDistance
                                    if (startDistance != null && distance > 0f) {
                                        val steppedSp = round(anchorFontSp * (distance / startDistance))
                                            .coerceIn(currentMinFontSizeSp.value, currentMaxFontSizeSp.value)
                                        if (steppedSp != lastSentSp) {
                                            currentOnFontSizeChange.value(steppedSp)
                                            currentHaptics.value.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            lastSentSp = steppedSp
                                        }
                                    }
                                    pressed.forEach { change ->
                                        if (change.position != change.previousPosition) change.consume()
                                    }
                                    continue
                                }

                                startPinchDistance = null
                                val change = pressed.firstOrNull { it.id == lastSinglePointerId } ?: pressed.first().also {
                                    lastSinglePointerId = it.id
                                }
                                lastPointerPos = change.position
                                for (h in change.historical) {
                                    val hev = MotionEvent.obtain(
                                        gestureDownTimeMs, h.uptimeMillis, MotionEvent.ACTION_MOVE,
                                        h.position.x, h.position.y, 0,
                                    )
                                    platformVelocityTracker.addMovement(hev)
                                    hev.recycle()
                                }
                                run {
                                    val mev = MotionEvent.obtain(
                                        gestureDownTimeMs, change.uptimeMillis, MotionEvent.ACTION_MOVE,
                                        change.position.x, change.position.y, 0,
                                    )
                                    platformVelocityTracker.addMovement(mev)
                                    mev.recycle()
                                }

                                val s = currentSnapshot.value
                                val changePos = toSnapshotSpace(change.position, s)
                                val changePrevPos = toSnapshotSpace(change.previousPosition, s)
                                val downPos = toSnapshotSpace(down.position, s)
                                val selectedCell = s.cellAt(
                                    changePos.x,
                                    changePos.y,
                                    currentCellWidth.value,
                                    currentCellHeight.value,
                                )
                                if (dragMode == DragMode.AppMouseDrag) {
                                    autoScrollDir = 0
                                    autoScrollingSelection = false
                                    if (change.position != change.previousPosition) {
                                        currentOnAppSelectionDrag.value(TerminalMouseAction.Motion, changePos.x, changePos.y)
                                        change.consume()
                                    }
                                    continue
                                }
                                if (dragMode == DragMode.ClientSelectionDrag && selectedCell != null) {
                                    updateSelectionDrag(
                                        existing = currentSelectionState.value,
                                        selectedCell = selectedCell,
                                        onSelectionChange = currentOnSelectionChange.value,
                                    )
                                    autoScrollDir = when {
                                        change.position.y < currentAutoScrollEdgeZonePx.value -> -1
                                        change.position.y > canvasSize.height - currentAutoScrollEdgeZonePx.value -> 1
                                        else -> 0
                                    }
                                    autoScrollingSelection = autoScrollDir != 0
                                    if (change.position != change.previousPosition) {
                                        change.consume()
                                    }
                                    continue
                                }
                                if (dragMode == DragMode.HorizontalPan) {
                                    continue
                                }

                                if (dragMode == DragMode.VerticalScroll) {
                                    val dragY = changePos.y - changePrevPos.y
                                    if (dragY != 0f) {
                                        applyVerticalDelta(dragY, changePos, nowMs = change.uptimeMillis)
                                    }
                                    if (change.position != change.previousPosition) {
                                        change.consume()
                                    }
                                    continue
                                }

                                // DragMode.None: lock axis cleanly as soon as standard touch slop is crossed.
                                val totalDx = abs(change.position.x - down.position.x)
                                val totalDy = abs(change.position.y - down.position.y)
                                val movedCanvasDist = hypot(totalDx.toDouble(), totalDy.toDouble()).toFloat()
                                if (movedCanvasDist > currentTouchSlopPx.value) {
                                    didDragGesture = true
                                    if (currentSelectionState.value != null && !selectionCleared) {
                                        currentOnSelectionChange.value(null)
                                        selectionCleared = true
                                    }
                                    if (currentCanHorizontalPan.value && totalDx > totalDy * 1.15f) {
                                        dragMode = DragMode.HorizontalPan
                                    } else {
                                        dragMode = DragMode.VerticalScroll
                                        didScroll = true
                                        // Subtract touchSlop on drag lock to match native Android ScrollView
                                        // (prevents an abrupt 21px jump on frame 1 and keeps 1:1 tracking).
                                        val rawCanvasDy = change.position.y - down.position.y
                                        val slop = currentTouchSlopPx.value
                                        val adjustedCanvasDy = if (rawCanvasDy > 0f) {
                                            (rawCanvasDy - slop).coerceAtLeast(0f)
                                        } else {
                                            (rawCanvasDy + slop).coerceAtMost(0f)
                                        }
                                        val initialDragY = adjustedCanvasDy / snapshotScale(s)
                                        if (initialDragY != 0f) {
                                            applyVerticalDelta(initialDragY, changePos, nowMs = change.uptimeMillis)
                                        }
                                        change.consume()
                                    }
                                }
                            }
                        } finally {
                            platformVelocityTracker.recycle()
                            autoScrollingSelection = false
                            if (dragMode == DragMode.AppMouseDrag) {
                                val s = currentSnapshot.value
                                val releasePos = toSnapshotSpace(lastPointerPos, s)
                                currentOnAppSelectionDrag.value(TerminalMouseAction.Release, releasePos.x, releasePos.y)
                            }
                        }
                    }
                }
            }
        }

    Canvas(modifier = canvasModifier) {
        val cols = max(snapshot.cols, 1)
        val rows = max(snapshot.rows, 1)
        val totalBufferRows = max(snapshot.totalBufferRows, rows)
        val overscanAbove = snapshot.overscanAbove
        val vpCellOffset = overscanAbove * cols
        val contentWidth = cols * cellWidth
        val contentHeight = rows * cellHeight
        val fit = if (fitSnapshotToCanvas && contentWidth > 0f && contentHeight > 0f) {
            fitTransform(size.width, size.height, contentWidth, contentHeight, fitWidth)
        } else {
            FitTransform(1f, 0f, 0f)
        }
        val previewScale = fit.scale.coerceAtLeast(0.01f)
        val contentOffsetX = fit.offsetX
        val contentOffsetY = fit.offsetY
        val scrollOffset = if (snapshot.remoteScroll && snapshot.viewportAtBottom) 0f else visualOffsetPxState.floatValue
        // Read remote draw-phase states unconditionally so remote scroll/prewarm invalidates Canvas with 0 recompositions.
        @Suppress("UNUSED_VARIABLE")
        val rTick = remoteRenderTick.intValue
        val remoteVisualOffsetPx = remoteVisualOffsetPxState.floatValue
        val useRemoteCache = snapshot.remoteScroll &&
            snapshot.viewportAtBottom &&
            remoteScrollState.shouldRenderFromCache(cellHeight)
        val sel = selection?.normalized(snapshot.codepoints.size)
        val selStart = sel?.first ?: -1
        val selEnd = sel?.last ?: -1
        val hasSel = sel != null

        val bufCodepoints = snapshot.bufferCodepoints
        val bufFg = snapshot.bufferFgArgb
        val bufBg = snapshot.bufferBgArgb
        val bufFlags = snapshot.bufferFlags
        val bufExtras = snapshot.bufferGraphemeExtras

        drawRect(color = Color(snapshot.defaultBgArgb))

        drawIntoCanvas { canvas ->
            val nCanvas = canvas.nativeCanvas
            nCanvas.save()
            nCanvas.translate(contentOffsetX, contentOffsetY)
            if (previewScale != 1f) {
                nCanvas.scale(previewScale, previewScale)
            }
            val sb = drawBuffer
            val defaultBg = snapshot.defaultBgArgb

            fun drawBufferRow(bufRow: Int, y: Float) {
                val vpRow = bufRow - overscanAbove
                val rowStart = bufRow * cols
                val rowEnd = minOf(rowStart + cols, bufCodepoints.size)
                val baseline = y + baselineOffset

                // Background runs
                var i = rowStart
                while (i < rowEnd) {
                    val vpI = i - vpCellOffset
                    val iSelected = hasSel && vpI in selStart..selEnd
                    val iInverse = !iSelected &&
                        (bufFlags[i].toInt() and TerminalSnapshot.CELL_FLAG_INVERSE) != 0
                    val bg = when {
                        iSelected -> selectionBackgroundArgb
                        iInverse -> bufFg[i]
                        else -> bufBg[i]
                    }
                    var j = i + 1
                    while (j < rowEnd) {
                        val vpJ = j - vpCellOffset
                        val jSelected = hasSel && vpJ in selStart..selEnd
                        val jInverse = !jSelected &&
                            (bufFlags[j].toInt() and TerminalSnapshot.CELL_FLAG_INVERSE) != 0
                        val nextBg = when {
                            jSelected -> selectionBackgroundArgb
                            jInverse -> bufFg[j]
                            else -> bufBg[j]
                        }
                        if (nextBg != bg || jInverse != iInverse) break
                        j++
                    }
                    if (iSelected || bg != defaultBg || iInverse) {
                        bgPaint.color = bg
                        nCanvas.drawRect(
                            (i - rowStart) * cellWidth,
                            y,
                            (j - rowStart) * cellWidth,
                            y + cellHeight,
                            bgPaint,
                        )
                    }
                    i = j
                }

                // Rhubarb: find-in-scrollback matches on this row, behind the text.
                if (searchMatches.isNotEmpty()) {
                    val sy = snapshot.viewportScrollY + vpRow
                    for (m in searchMatches) {
                        if (sy < m.startY || sy > m.endY) continue
                        val x0 = if (sy == m.startY) m.startX else 0
                        val x1 = if (sy == m.endY) m.endX + 1 else cols
                        bgPaint.color = if (m == currentMatch) 0xFFF59E0B.toInt() else 0x66FACC15
                        nCanvas.drawRect(x0 * cellWidth, y, x1 * cellWidth, y + cellHeight, bgPaint)
                    }
                }

                // Text runs
                i = rowStart
                while (i < rowEnd) {
                    val cp = displayCodepoint(bufCodepoints[i], substituteCache, primaryTextPaint, fallbackTextPaint, emojiTextPaint)
                    if (cp == 0 || cp == 32) {
                        i++
                        continue
                    }

                    val firstFlags = bufFlags[i].toInt()
                    val vpI = i - vpCellOffset
                    val firstSelected = hasSel && vpI in selStart..selEnd
                    val firstInverse = !firstSelected &&
                        (firstFlags and TerminalSnapshot.CELL_FLAG_INVERSE) != 0
                    val fg = when {
                        firstSelected && hasSelectionFg -> selectionForegroundArgb
                        firstInverse -> bufBg[i]
                        else -> bufFg[i]
                    }
                    val styleBits = firstFlags and TEXT_STYLE_MASK
                    val firstExtras = bufExtras[i]
                    val firstGlyph = if (firstExtras == null || firstExtras.isEmpty()) null else snapshot.bufferGlyphAt(i)
                    val firstPaintChoice = if (firstGlyph == null) {
                        pickPaintChoice(
                            codepoint = cp,
                            glyphCache = singleGlyphCache,
                            cache = singlePaintChoiceCache,
                            primaryPaint = primaryTextPaint,
                            symbolsPaint = symbolsTextPaint,
                            fallbackPaint = fallbackTextPaint,
                            emojiPaint = emojiTextPaint,
                        )
                    } else {
                        pickPaintChoice(
                            glyph = firstGlyph,
                            cache = clusterPaintChoiceCache,
                            primaryPaint = primaryTextPaint,
                            symbolsPaint = symbolsTextPaint,
                            fallbackPaint = fallbackTextPaint,
                            emojiPaint = emojiTextPaint,
                        )
                    }
                    sb.setLength(0)
                    if (firstGlyph == null) sb.appendCodePoint(cp) else sb.append(firstGlyph)
                    val startCol = i - rowStart
                    val firstIsWide = i + 1 < rowEnd && snapshot.isBufferSpacerContinuation(i + 1)
                    var j = if (firstIsWide) i + 2 else i + 1

                    while (j < rowEnd) {
                        val c = displayCodepoint(bufCodepoints[j], substituteCache, primaryTextPaint, fallbackTextPaint, emojiTextPaint)
                        if (c == 0) break
                        if (c == 32 && !snapshot.isBufferSpacerContinuation(j)) break
                        if (j + 1 < rowEnd && snapshot.isBufferSpacerContinuation(j + 1)) break

                        val jFlags = bufFlags[j].toInt()
                        val vpJ = j - vpCellOffset
                        val jSelected = hasSel && vpJ in selStart..selEnd
                        val jInverse = !jSelected &&
                            (jFlags and TerminalSnapshot.CELL_FLAG_INVERSE) != 0
                        val nextFg = when {
                            jSelected && hasSelectionFg -> selectionForegroundArgb
                            jInverse -> bufBg[j]
                            else -> bufFg[j]
                        }
                        if (nextFg != fg) break
                        if ((jFlags and TEXT_STYLE_MASK) != styleBits) break

                        if (c == 32) {
                            j++
                            continue
                        }

                        val extras = bufExtras[j]
                        val glyph = if (extras == null || extras.isEmpty()) null else snapshot.bufferGlyphAt(j)
                        val nextPaintChoice = if (glyph == null) {
                            pickPaintChoice(
                                codepoint = c,
                                glyphCache = singleGlyphCache,
                                cache = singlePaintChoiceCache,
                                primaryPaint = primaryTextPaint,
                                symbolsPaint = symbolsTextPaint,
                                fallbackPaint = fallbackTextPaint,
                                emojiPaint = emojiTextPaint,
                            )
                        } else {
                            pickPaintChoice(
                                glyph = glyph,
                                cache = clusterPaintChoiceCache,
                                primaryPaint = primaryTextPaint,
                                symbolsPaint = symbolsTextPaint,
                                fallbackPaint = fallbackTextPaint,
                                emojiPaint = emojiTextPaint,
                            )
                        }
                        if (nextPaintChoice != firstPaintChoice) break

                        if (glyph == null) sb.appendCodePoint(c) else sb.append(glyph)
                        j++
                    }

                    val paint = paintForChoice(
                        choice = firstPaintChoice,
                        primaryPaint = primaryTextPaint,
                        symbolsPaint = symbolsTextPaint,
                        fallbackPaint = fallbackTextPaint,
                        emojiPaint = emojiTextPaint,
                    )
                    paint.color = fg
                    paint.isFakeBoldText = (styleBits and TerminalSnapshot.CELL_FLAG_BOLD) != 0
                    paint.isUnderlineText = (styleBits and TerminalSnapshot.CELL_FLAG_UNDERLINE) != 0
                    paint.textSkewX = if ((styleBits and TerminalSnapshot.CELL_FLAG_ITALIC) != 0) -0.25f else 0f
                    paint.alpha = if ((styleBits and TerminalSnapshot.CELL_FLAG_FAINT) != 0) FAINT_TEXT_ALPHA else 255
                    nCanvas.drawText(sb.toString(), startCol * cellWidth, baseline, paint)
                    i = j
                }
            }

            fun drawCachedTapeRow(row: CachedTerminalRow, y: Float) {
                val rCols = minOf(row.cols, cols)
                val baseline = y + baselineOffset
                val rCps = row.codepoints
                val rFg = row.fgArgb
                val rBg = row.bgArgb
                val rFlags = row.flags
                val rExtras = row.graphemeExtras

                // Background runs
                var i = 0
                while (i < rCols) {
                    val iInverse = (rFlags[i].toInt() and TerminalSnapshot.CELL_FLAG_INVERSE) != 0
                    val bg = if (iInverse) rFg[i] else rBg[i]
                    var j = i + 1
                    while (j < rCols) {
                        val jInverse = (rFlags[j].toInt() and TerminalSnapshot.CELL_FLAG_INVERSE) != 0
                        val nextBg = if (jInverse) rFg[j] else rBg[j]
                        if (nextBg != bg || jInverse != iInverse) break
                        j++
                    }
                    if (bg != defaultBg || iInverse) {
                        bgPaint.color = bg
                        nCanvas.drawRect(i * cellWidth, y, j * cellWidth, y + cellHeight, bgPaint)
                    }
                    i = j
                }

                // Text runs
                i = 0
                while (i < rCols) {
                    val cp = displayCodepoint(rCps[i], substituteCache, primaryTextPaint, fallbackTextPaint, emojiTextPaint)
                    if (cp == 0 || cp == 32) {
                        i++
                        continue
                    }
                    val firstFlags = rFlags[i].toInt()
                    val firstInverse = (firstFlags and TerminalSnapshot.CELL_FLAG_INVERSE) != 0
                    val fg = if (firstInverse) rBg[i] else rFg[i]
                    val styleBits = firstFlags and TEXT_STYLE_MASK
                    val firstExtras = rExtras?.get(i)
                    val firstGlyph = if (firstExtras == null || firstExtras.isEmpty()) null else row.glyphAt(i)
                    val firstPaintChoice = if (firstGlyph == null) {
                        pickPaintChoice(
                            codepoint = cp,
                            glyphCache = singleGlyphCache,
                            cache = singlePaintChoiceCache,
                            primaryPaint = primaryTextPaint,
                            symbolsPaint = symbolsTextPaint,
                            fallbackPaint = fallbackTextPaint,
                            emojiPaint = emojiTextPaint,
                        )
                    } else {
                        pickPaintChoice(
                            glyph = firstGlyph,
                            cache = clusterPaintChoiceCache,
                            primaryPaint = primaryTextPaint,
                            symbolsPaint = symbolsTextPaint,
                            fallbackPaint = fallbackTextPaint,
                            emojiPaint = emojiTextPaint,
                        )
                    }
                    sb.setLength(0)
                    if (firstGlyph == null) sb.appendCodePoint(cp) else sb.append(firstGlyph)
                    val startCol = i
                    val firstIsWide = i + 1 < rCols && row.isSpacerContinuation(i + 1)
                    var j = if (firstIsWide) i + 2 else i + 1

                    while (j < rCols) {
                        val c = displayCodepoint(rCps[j], substituteCache, primaryTextPaint, fallbackTextPaint, emojiTextPaint)
                        if (c == 0) break
                        if (c == 32 && !row.isSpacerContinuation(j)) break
                        if (j + 1 < rCols && row.isSpacerContinuation(j + 1)) break

                        val jFlags = rFlags[j].toInt()
                        val jInverse = (jFlags and TerminalSnapshot.CELL_FLAG_INVERSE) != 0
                        val nextFg = if (jInverse) rBg[j] else rFg[j]
                        if (nextFg != fg) break
                        if ((jFlags and TEXT_STYLE_MASK) != styleBits) break

                        if (c == 32) {
                            j++
                            continue
                        }

                        val extras = rExtras?.get(j)
                        val glyph = if (extras == null || extras.isEmpty()) null else row.glyphAt(j)
                        val nextPaintChoice = if (glyph == null) {
                            pickPaintChoice(
                                codepoint = c,
                                glyphCache = singleGlyphCache,
                                cache = singlePaintChoiceCache,
                                primaryPaint = primaryTextPaint,
                                symbolsPaint = symbolsTextPaint,
                                fallbackPaint = fallbackTextPaint,
                                emojiPaint = emojiTextPaint,
                            )
                        } else {
                            pickPaintChoice(
                                glyph = glyph,
                                cache = clusterPaintChoiceCache,
                                primaryPaint = primaryTextPaint,
                                symbolsPaint = symbolsTextPaint,
                                fallbackPaint = fallbackTextPaint,
                                emojiPaint = emojiTextPaint,
                            )
                        }
                        if (nextPaintChoice != firstPaintChoice) break

                        if (glyph == null) sb.appendCodePoint(c) else sb.append(glyph)
                        j++
                    }

                    val paint = paintForChoice(
                        choice = firstPaintChoice,
                        primaryPaint = primaryTextPaint,
                        symbolsPaint = symbolsTextPaint,
                        fallbackPaint = fallbackTextPaint,
                        emojiPaint = emojiTextPaint,
                    )
                    paint.color = fg
                    paint.isFakeBoldText = (styleBits and TerminalSnapshot.CELL_FLAG_BOLD) != 0
                    paint.isUnderlineText = (styleBits and TerminalSnapshot.CELL_FLAG_UNDERLINE) != 0
                    paint.textSkewX = if ((styleBits and TerminalSnapshot.CELL_FLAG_ITALIC) != 0) -0.25f else 0f
                    paint.alpha = if ((styleBits and TerminalSnapshot.CELL_FLAG_FAINT) != 0) FAINT_TEXT_ALPHA else 255
                    nCanvas.drawText(sb.toString(), startCol * cellWidth, baseline, paint)
                    i = j
                }
            }

            if (useRemoteCache) {
                val topRow = remoteScrollState.scrollTopRow.coerceIn(0, rows - 1)
                val bottomRow = remoteScrollState.scrollBottomRow.coerceIn(topRow, rows - 1)
                val clipTopY = topRow * cellHeight
                val clipBottomY = (bottomRow + 1) * cellHeight

                // 1. Scrollable viewport clipped tightly so rows glide cleanly behind pinned chrome.
                nCanvas.save()
                nCanvas.clipRect(0f, clipTopY, contentWidth, clipBottomY)
                val firstVRow = floor(remoteVisualOffsetPx / cellHeight).toInt()
                val lastVRow = ceil((remoteVisualOffsetPx + (bottomRow - topRow + 1) * cellHeight) / cellHeight).toInt() - 1
                for (vRow in firstVRow..lastVRow) {
                    val y = clipTopY + (vRow * cellHeight - remoteVisualOffsetPx)
                    val cached = remoteScrollState.rowAt(vRow)
                    if (cached != null) {
                        drawCachedTapeRow(cached, y)
                    }
                }
                nCanvas.restore()

                // 2. Pinned top & bottom chrome drawn live from current snapshot (zero wiggle!).
                for (r in 0 until topRow) {
                    drawBufferRow(overscanAbove + r, r * cellHeight)
                }
                for (r in (bottomRow + 1) until rows) {
                    drawBufferRow(overscanAbove + r, r * cellHeight)
                }
            } else {
                val visibleTopY = -contentOffsetY / previewScale
                val visibleBottomY = (size.height - contentOffsetY) / previewScale
                val firstVpRow = floor((visibleTopY + scrollOffset) / cellHeight).toInt()
                val lastVpRow = ceil((visibleBottomY + scrollOffset) / cellHeight).toInt() - 1
                val firstBufRow = (firstVpRow + overscanAbove).coerceIn(0, totalBufferRows - 1)
                val lastBufRow = (lastVpRow + overscanAbove).coerceIn(-1, totalBufferRows - 1)

                for (bufRow in firstBufRow..lastBufRow) {
                    val vpRow = bufRow - overscanAbove
                    drawBufferRow(bufRow, vpRow * cellHeight - scrollOffset)
                }
            }

            // Images (shifted smoothly with scrollOffset alongside text rows).
            for (img in snapshot.images) {
                val srcRect = Rect(img.srcX, img.srcY, img.srcX + img.srcW, img.srcY + img.srcH)
                val imgDestX = (img.cellCol * cellWidth + img.cellXOffset.toFloat()).toInt()
                val imgDestY = (img.cellRow * cellHeight - scrollOffset + img.cellYOffset.toFloat()).toInt()
                val dstRect = RectF(
                    imgDestX.toFloat(),
                    imgDestY.toFloat(),
                    (imgDestX + img.destW).toFloat(),
                    (imgDestY + img.destH).toFloat(),
                )
                nCanvas.drawBitmap(img.bitmap, srcRect, dstRect, null)
            }

            val cursorPinned = !useRemoteCache ||
                snapshot.cursorY < remoteScrollState.scrollTopRow ||
                snapshot.cursorY > remoteScrollState.scrollBottomRow
            if (cursorPinned && snapshot.cursorVisible && snapshot.cursorX in 0 until cols && snapshot.cursorY in 0 until rows) {
                val cursorLeft = snapshot.cursorX * cellWidth
                val cursorTop = snapshot.cursorY * cellHeight - scrollOffset
                cursorPaint.color = cursorColorArgb
                when (snapshot.cursorStyle) {
                    TerminalSnapshot.CURSOR_STYLE_BAR -> {
                        val barWidth = (cellWidth * CURSOR_BAR_FRACTION).coerceAtLeast(1f)
                        nCanvas.drawRect(
                            cursorLeft,
                            cursorTop,
                            cursorLeft + barWidth,
                            cursorTop + cellHeight,
                            cursorPaint,
                        )
                    }
                    TerminalSnapshot.CURSOR_STYLE_UNDERLINE -> {
                        val underlineHeight = (cellHeight * CURSOR_UNDERLINE_FRACTION).coerceAtLeast(1f)
                        nCanvas.drawRect(
                            cursorLeft,
                            cursorTop + cellHeight - underlineHeight,
                            cursorLeft + cellWidth,
                            cursorTop + cellHeight,
                            cursorPaint,
                        )
                    }
                    TerminalSnapshot.CURSOR_STYLE_BLOCK_HOLLOW -> {
                        val stroke = (cellWidth * CURSOR_BAR_FRACTION).coerceAtLeast(1f)
                        cursorPaint.style = Paint.Style.STROKE
                        cursorPaint.strokeWidth = stroke
                        val inset = stroke / 2f
                        nCanvas.drawRect(
                            cursorLeft + inset,
                            cursorTop + inset,
                            cursorLeft + cellWidth - inset,
                            cursorTop + cellHeight - inset,
                            cursorPaint,
                        )
                        cursorPaint.style = Paint.Style.FILL
                    }
                    else -> {
                        nCanvas.drawRect(
                            cursorLeft,
                            cursorTop,
                            cursorLeft + cellWidth,
                            cursorTop + cellHeight,
                            cursorPaint,
                        )
                    }
                }

                val cursorIndex = snapshot.cursorY * cols + snapshot.cursorX
                if (snapshot.cursorStyle == TerminalSnapshot.CURSOR_STYLE_BLOCK &&
                    cursorTextColorArgb != null && cursorIndex in snapshot.codepoints.indices
                ) {
                    val codepoint = snapshot.codepoints[cursorIndex]
                    if (codepoint != 0 && codepoint != 32) {
                        val extras = snapshot.graphemeExtras[cursorIndex]
                        val glyph = if (extras == null || extras.isEmpty()) {
                            singleGlyphCache.getOrPut(codepoint) { String(Character.toChars(codepoint)) }
                        } else {
                            snapshot.glyphAt(cursorIndex)
                        }
                        val cursorPaintChoice = if (extras == null || extras.isEmpty()) {
                            pickPaintChoice(
                                codepoint = codepoint,
                                glyphCache = singleGlyphCache,
                                cache = singlePaintChoiceCache,
                                primaryPaint = primaryTextPaint,
                                symbolsPaint = symbolsTextPaint,
                                fallbackPaint = fallbackTextPaint,
                                emojiPaint = emojiTextPaint,
                            )
                        } else {
                            pickPaintChoice(
                                glyph = glyph,
                                cache = clusterPaintChoiceCache,
                                primaryPaint = primaryTextPaint,
                                symbolsPaint = symbolsTextPaint,
                                fallbackPaint = fallbackTextPaint,
                                emojiPaint = emojiTextPaint,
                            )
                        }
                        val paint = paintForChoice(
                            choice = cursorPaintChoice,
                            primaryPaint = primaryTextPaint,
                            symbolsPaint = symbolsTextPaint,
                            fallbackPaint = fallbackTextPaint,
                            emojiPaint = emojiTextPaint,
                        )
                        paint.isFakeBoldText = false
                        paint.isUnderlineText = false
                        paint.textSkewX = 0f
                        paint.alpha = 255
                        paint.color = cursorTextColorArgb
                        nCanvas.drawText(
                            glyph,
                            cursorLeft,
                            cursorTop + baselineOffset,
                            paint,
                        )
                    }
                }
            }
            nCanvas.restore()
        }

        // Subtle, 120fps scrollbar thumb while actively scrolling through local or remote history.
        val sbAlpha = scrollbarAlpha.value
        if (!snapshot.remoteScroll && snapshot.maxScrollY > 0 && sbAlpha > 0.01f && size.height > 0f) {
            val totalLines = (snapshot.maxScrollY + rows).toFloat()
            val trackPad = 6.dp.toPx()
            val trackH = (size.height - trackPad * 2f).coerceAtLeast(1f)
            val thumbH = (trackH * (rows / totalLines)).coerceIn(28.dp.toPx(), trackH * 0.85f)
            val visualRow = (snapshot.viewportScrollY + scrollOffset / cellHeight)
                .coerceIn(0f, snapshot.maxScrollY.toFloat())
            val progress = (visualRow / snapshot.maxScrollY.toFloat()).coerceIn(0f, 1f)
            val thumbW = 3.dp.toPx()
            val thumbX = size.width - thumbW - 3.dp.toPx()
            val thumbY = trackPad + progress * (trackH - thumbH)
            drawRoundRect(
                color = Color(snapshot.defaultFgArgb).copy(alpha = 0.36f * sbAlpha),
                topLeft = Offset(thumbX, thumbY),
                size = Size(thumbW, thumbH),
                cornerRadius = CornerRadius(thumbW / 2f, thumbW / 2f),
            )
        } else if (useRemoteCache && sbAlpha > 0.01f && size.height > 0f) {
            val vpH = remoteScrollState.scrollViewportRows.coerceAtLeast(1)
            val spanRows = (remoteScrollState.maxCachedRow - remoteScrollState.minCachedRow + 1).coerceAtLeast(vpH)
            val maxOffsetRows = (spanRows - vpH).coerceAtLeast(1)
            val regionTopPx = (contentOffsetY + remoteScrollState.scrollTopRow * cellHeight * previewScale)
                .coerceIn(0f, size.height)
            val regionBotPx = (contentOffsetY + (remoteScrollState.scrollBottomRow + 1) * cellHeight * previewScale)
                .coerceIn(regionTopPx, size.height)
            val trackPad = 6.dp.toPx()
            val trackH = (regionBotPx - regionTopPx - trackPad * 2f).coerceAtLeast(1f)
            val thumbH = (trackH * (vpH.toFloat() / spanRows.toFloat())).coerceIn(28.dp.toPx(), trackH * 0.85f)
            val visualTopRow = remoteVisualOffsetPx / cellHeight
            val progress = ((visualTopRow - remoteScrollState.minCachedRow) / maxOffsetRows.toFloat()).coerceIn(0f, 1f)
            val thumbW = 3.dp.toPx()
            val thumbX = size.width - thumbW - 3.dp.toPx()
            val thumbY = regionTopPx + trackPad + progress * (trackH - thumbH)
            drawRoundRect(
                color = Color(snapshot.defaultFgArgb).copy(alpha = 0.36f * sbAlpha),
                topLeft = Offset(thumbX, thumbY),
                size = Size(thumbW, thumbH),
                cornerRadius = CornerRadius(thumbW / 2f, thumbW / 2f),
            )
        }

        if (onFrameTelemetry != null) {
            val drawnRows = ArrayList<DrawnTerminalRow>(rows + 2)
            val rowSb = StringBuilder(cols)
            if (useRemoteCache) {
                val topRow = remoteScrollState.scrollTopRow.coerceIn(0, rows - 1)
                val bottomRow = remoteScrollState.scrollBottomRow.coerceIn(topRow, rows - 1)
                val clipTopY = topRow * cellHeight
                val firstVRow = floor(remoteVisualOffsetPx / cellHeight).toInt()
                val lastVRow = ceil((remoteVisualOffsetPx + (bottomRow - topRow + 1) * cellHeight) / cellHeight).toInt() - 1
                for (vRow in firstVRow..lastVRow) {
                    val y = clipTopY + (vRow * cellHeight - remoteVisualOffsetPx)
                    val canvasY = contentOffsetY + y * previewScale
                    val cached = remoteScrollState.rowAt(vRow)
                    if (cached != null) {
                        rowSb.setLength(0)
                        for (c in 0 until minOf(cached.cols, cols)) {
                            val cp = cached.codepoints[c]
                            rowSb.append(if (cp in 32..126) cp.toChar() else ' ')
                        }
                        drawnRows += DrawnTerminalRow(canvasY = canvasY, text = rowSb.toString(), cachedGap = false)
                    } else {
                        drawnRows += DrawnTerminalRow(canvasY = canvasY, text = "", cachedGap = true)
                    }
                }
            } else {
                val visibleTopY = -contentOffsetY / previewScale
                val visibleBottomY = (size.height - contentOffsetY) / previewScale
                val firstVpRow = floor((visibleTopY + scrollOffset) / cellHeight).toInt()
                val lastVpRow = ceil((visibleBottomY + scrollOffset) / cellHeight).toInt() - 1
                val firstBufRow = (firstVpRow + overscanAbove).coerceIn(0, totalBufferRows - 1)
                val lastBufRow = (lastVpRow + overscanAbove).coerceIn(-1, totalBufferRows - 1)
                for (bufRow in firstBufRow..lastBufRow) {
                    val vpRow = bufRow - overscanAbove
                    val rowStart = bufRow * cols
                    val rowEnd = minOf(rowStart + cols, bufCodepoints.size)
                    rowSb.setLength(0)
                    for (ci in rowStart until rowEnd) {
                        val cp = bufCodepoints[ci]
                        rowSb.append(if (cp in 32..126) cp.toChar() else ' ')
                    }
                    val canvasY = contentOffsetY + (vpRow * cellHeight - scrollOffset) * previewScale
                    drawnRows += DrawnTerminalRow(
                        canvasY = canvasY,
                        text = rowSb.toString(),
                        cachedGap = false,
                    )
                }
            }
            onFrameTelemetry(
                TerminalFrameTelemetry(
                    snapshot = snapshot,
                    scrollOffsetPx = if (useRemoteCache) remoteVisualOffsetPx else scrollOffset,
                    cellHeightPx = cellHeight * previewScale,
                    canvasHeightPx = size.height,
                    drawnRows = drawnRows,
                ),
            )
        }
    }
}

/** Per-frame drawn row info exported only when [TerminalCanvas]'s debug telemetry hook is attached. */
data class DrawnTerminalRow(
    val canvasY: Float,
    val text: String,
    val cachedGap: Boolean = false,
)

/** Snapshot of what [TerminalCanvas] actually drew on one frame (used by debug scroll benchmarks). */
data class TerminalFrameTelemetry(
    val snapshot: TerminalSnapshot,
    val scrollOffsetPx: Float,
    val cellHeightPx: Float,
    val canvasHeightPx: Float,
    val drawnRows: List<DrawnTerminalRow>,
)

private data class TerminalScrollDelta(
    val delta: Int,
    val x: Float,
    val y: Float,
)

private fun startSelection(
    snapshot: TerminalSnapshot,
    downPos: Offset,
    cellWidth: Float,
    cellHeight: Float,
    onSelectionChange: (TerminalSelection?) -> Unit,
): Boolean {
    val selectedCell = snapshot.cellAt(downPos.x, downPos.y, cellWidth, cellHeight)
    onSelectionChange(selectedCell?.let { TerminalSelection(it, it) })
    return selectedCell != null
}

private fun updateSelectionDrag(
    existing: TerminalSelection?,
    selectedCell: Int,
    onSelectionChange: (TerminalSelection?) -> Unit,
) {
    if (existing == null || existing.focusIndex != selectedCell) {
        onSelectionChange(
            (existing ?: TerminalSelection(selectedCell, selectedCell)).copy(focusIndex = selectedCell),
        )
    }
}

private fun remapSelectionForViewportScroll(
    snapshot: TerminalSnapshot,
    selection: TerminalSelection?,
    baseline: Int?,
    autoScrollingSelection: Boolean,
    onBaselineChange: (Int) -> Unit,
    onSelectionChange: (TerminalSelection?) -> Unit,
) {
    val sel = selection ?: return
    val startBaseline = baseline ?: return
    val cur = snapshot.viewportScrollY
    if (startBaseline == cur) return
    val deltaCells = (startBaseline - cur) * max(snapshot.cols, 1)
    onBaselineChange(cur)
    onSelectionChange(
        if (autoScrollingSelection) sel.copy(anchorIndex = sel.anchorIndex + deltaCells)
        else sel.copy(anchorIndex = sel.anchorIndex + deltaCells, focusIndex = sel.focusIndex + deltaCells),
    )
}

private fun TerminalSnapshot.cellAt(x: Float, y: Float, cellWidth: Float, cellHeight: Float): Int? {
    if (cols <= 0 || rows <= 0 || cellWidth <= 0f || cellHeight <= 0f) return null
    val col = floor(x / cellWidth).toInt().coerceIn(0, cols - 1)
    val row = floor(y / cellHeight).toInt().coerceIn(0, rows - 1)
    return row * cols + col
}

internal fun TerminalSnapshot.isSpacerContinuation(cellIndex: Int): Boolean {
    return ((flags[cellIndex].toInt() and 0xFF) and TerminalSnapshot.CELL_FLAG_SPACER) != 0
}

internal fun TerminalSnapshot.isBufferSpacerContinuation(cellIndex: Int): Boolean {
    return ((bufferFlags[cellIndex].toInt() and 0xFF) and TerminalSnapshot.CELL_FLAG_SPACER) != 0
}

internal fun TerminalSnapshot.glyphAt(cellIndex: Int): String {
    val codepoint = codepoints[cellIndex]
    val extras = graphemeExtras[cellIndex]
    if (extras == null || extras.isEmpty()) return String(Character.toChars(codepoint))
    val builder = StringBuilder(1 + extras.size)
    builder.appendCodePoint(codepoint)
    for (cp in extras) builder.appendCodePoint(cp)
    return builder.toString()
}

internal fun TerminalSnapshot.bufferGlyphAt(cellIndex: Int): String {
    val codepoint = bufferCodepoints[cellIndex]
    val extras = bufferGraphemeExtras[cellIndex]
    if (extras == null || extras.isEmpty()) return String(Character.toChars(codepoint))
    val builder = StringBuilder(1 + extras.size)
    builder.appendCodePoint(codepoint)
    for (cp in extras) builder.appendCodePoint(cp)
    return builder.toString()
}

private const val FAINT_TEXT_ALPHA: Int = 96

private const val CURSOR_BAR_FRACTION: Float = 0.15f
private const val CURSOR_UNDERLINE_FRACTION: Float = 0.15f

private const val TEXT_STYLE_MASK: Int =
    TerminalSnapshot.CELL_FLAG_BOLD or
        TerminalSnapshot.CELL_FLAG_ITALIC or
        TerminalSnapshot.CELL_FLAG_UNDERLINE or
        TerminalSnapshot.CELL_FLAG_FAINT

private const val PAINT_PRIMARY: Int = 0
private const val PAINT_SYMBOLS: Int = 1
private const val PAINT_FALLBACK: Int = 2
private const val PAINT_EMOJI: Int = 3

private val lookAlikes = mapOf(
    0x23F4 to 0x25C2, 0x23F5 to 0x25B8, 0x23F6 to 0x25B4, 0x23F7 to 0x25BE, // ⏴⏵⏶⏷ → ◂▸▴▾
    0x23F8 to 0x2016, 0x23F9 to 0x25A0, 0x23FA to 0x25CF,                  // ⏸⏹⏺ → ‖■●
    0x23E9 to 0x00BB, 0x23EA to 0x00AB,                                    // ⏩⏪ → »«
)

private fun displayCodepoint(cp: Int, cache: HashMap<Int, Int>, primary: Paint, fallback: Paint, emoji: Paint): Int {
    if (cp < 0x2000) return cp
    return lookAlikes[cp] ?: cp
}

private fun pickPaintChoice(
    glyph: String,
    cache: HashMap<String, Int>,
    primaryPaint: Paint,
    symbolsPaint: Paint,
    fallbackPaint: Paint,
    emojiPaint: Paint,
): Int {
    return cache.getOrPut(glyph) {
        if (primaryPaint.hasGlyph(glyph)) return@getOrPut PAINT_PRIMARY
        val firstCp = glyph.codePointAt(0)
        if (isNerdFontPrivateUse(firstCp) && symbolsPaint.hasGlyph(glyph)) {
            return@getOrPut PAINT_SYMBOLS
        }
        if (emojiPaint.hasGlyph(glyph)) return@getOrPut PAINT_EMOJI
        if (fallbackPaint.hasGlyph(glyph)) return@getOrPut PAINT_FALLBACK
        PAINT_EMOJI
    }
}

private fun pickPaintChoice(
    codepoint: Int,
    glyphCache: HashMap<Int, String>,
    cache: HashMap<Int, Int>,
    primaryPaint: Paint,
    symbolsPaint: Paint,
    fallbackPaint: Paint,
    emojiPaint: Paint,
): Int {
    if (codepoint in 0x21..0x7E) return PAINT_PRIMARY

    return cache.getOrPut(codepoint) {
        val glyph = glyphCache.getOrPut(codepoint) { String(Character.toChars(codepoint)) }
        if (primaryPaint.hasGlyph(glyph)) return@getOrPut PAINT_PRIMARY
        if (isNerdFontPrivateUse(codepoint) && symbolsPaint.hasGlyph(glyph)) {
            return@getOrPut PAINT_SYMBOLS
        }
        if (emojiPaint.hasGlyph(glyph)) return@getOrPut PAINT_EMOJI
        if (fallbackPaint.hasGlyph(glyph)) return@getOrPut PAINT_FALLBACK
        PAINT_EMOJI
    }
}

private fun paintForChoice(
    choice: Int,
    primaryPaint: Paint,
    symbolsPaint: Paint,
    fallbackPaint: Paint,
    emojiPaint: Paint,
): Paint = when (choice) {
    PAINT_SYMBOLS -> symbolsPaint
    PAINT_FALLBACK -> fallbackPaint
    PAINT_EMOJI -> emojiPaint
    else -> primaryPaint
}

private fun isNerdFontPrivateUse(cp: Int): Boolean {
    return (cp in 0xE000..0xF8FF) ||
        (cp in 0xF0000..0xFFFFD) ||
        (cp in 0x100000..0x10FFFD)
}

private enum class DragMode {
    None,
    VerticalScroll,
    HorizontalPan,
    ClientSelectionDrag,
    AppMouseDrag,
}

private class DoubleTapState {
    var lastTime: Long = 0L
    var lastPos: Offset = Offset.Zero
}

/** Where the scaled terminal grid sits on the canvas; shared by drawing and touch mapping. */
internal data class FitTransform(val scale: Float, val offsetX: Float, val offsetY: Float)

internal fun fitTransform(canvasW: Float, canvasH: Float, contentW: Float, contentH: Float, fitWidth: Boolean): FitTransform {
    if (fitWidth) {
        val scale = canvasW / contentW
        val scaledH = contentH * scale
        // Taller than the canvas: keep the bottom rows (where the prompt is) in view.
        val offsetY = if (scaledH > canvasH) canvasH - scaledH else 0f
        return FitTransform(scale, 0f, offsetY)
    }
    val scale = minOf(canvasW / contentW, canvasH / contentH)
    return FitTransform(
        scale,
        ((canvasW - contentW * scale) * 0.5f).coerceAtLeast(0f),
        ((canvasH - contentH * scale) * 0.5f).coerceAtLeast(0f),
    )
}

/** A find-in-scrollback match in screen coordinates (rows count from the top of the scrollback; end inclusive). */
data class SearchMatch(val startY: Int, val startX: Int, val endY: Int, val endX: Int)
