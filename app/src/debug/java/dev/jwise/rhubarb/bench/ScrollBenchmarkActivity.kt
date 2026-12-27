package dev.jwise.rhubarb.bench

import android.content.Context
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import dev.jwise.rhubarb.ghostty.GhosttyTerminal
import dev.jwise.rhubarb.ghostty.RemoteWheelCoalescer
import dev.jwise.rhubarb.ghostty.TerminalCanvas
import dev.jwise.rhubarb.ghostty.TerminalFrameTelemetry
import dev.jwise.rhubarb.rex.ConnState
import dev.jwise.rhubarb.rex.RexControl
import dev.jwise.rhubarb.rex.TermEvent
import dev.jwise.rhubarb.rex.TerminalStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Debug-only side-by-side scrolling benchmark comparing:
 *  - LEFT:  Native Android View scrolling (`ScrollView` / `OverScroller`, or Compose `LazyColumn`)
 *  - RIGHT: Real Rhubarb `TerminalCanvas` + `GhosttyTerminal` connected to a live Rex/Pi session.
 *
 * Injects bit-for-bit identical `MotionEvent` streams into both views simultaneously and samples
 * actual rendered pixel positions on every Choreographer vsync frame.
 */
class ScrollBenchmarkActivity : ComponentActivity() {

    private lateinit var statusView: TextView
    private lateinit var leftContainer: FrameLayout
    private lateinit var rightContainer: FrameLayout
    private var nativeScrollView: ScrollView? = null
    private var nativeLinesView: MonospaceLinesView? = null
    private var lazyListState: LazyListState? = null
    private val lazyCellHeightPxState = mutableFloatStateOf(40f)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var control: RexControl? = null
    private var stream: TerminalStream? = null
    private var ghostty: GhosttyTerminal? = null
    private val remoteWheelGen = AtomicInteger(0)
    private val scrollToBottomTick = mutableIntStateOf(0)

    @Volatile private var latestTelemetry: TerminalFrameTelemetry? = null
    private val rpcCounter = AtomicInteger(0)
    private val snapshotCounter = AtomicInteger(0)
    private val resizeReady = CompletableDeferred<IntArray>()

    private var benchJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val url = intent.getStringExtra("url") ?: "ws://127.0.0.1:17297"
        val sessionId = intent.getStringExtra("session_id") ?: ""
        val blockId = intent.getStringExtra("block_id") ?: ""
        val marker = intent.getStringExtra("marker") ?: "BENCH_"
        val refKind = intent.getStringExtra("ref") ?: "scrollview"
        val runId = intent.getStringExtra("run_id") ?: "bench"
        val autoRun = intent.getBooleanExtra("auto", true)
        val enablePreWarm = intent.getBooleanExtra("prewarm", true)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AndroidColor.parseColor("#10120F"))
        }

        statusView = TextView(this).apply {
            setTextColor(AndroidColor.WHITE)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(12, 48, 12, 8)
            text = "Bench init: ref=$refKind marker=$marker url=$url"
        }
        root.addView(statusView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val split = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        leftContainer = FrameLayout(this)
        val divider = View(this).apply { setBackgroundColor(AndroidColor.parseColor("#334433")) }
        rightContainer = FrameLayout(this)

        split.addView(leftContainer, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        split.addView(divider, LinearLayout.LayoutParams(2, ViewGroup.LayoutParams.MATCH_PARENT))
        split.addView(rightContainer, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        root.addView(split, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        setupNativeReference(refKind, marker)
        setupRhubarbTerminal(url, sessionId, blockId, enablePreWarm)

        if (autoRun && sessionId.isNotEmpty() && blockId.isNotEmpty()) {
            benchJob = lifecycleScope.launch {
                runSuite(sessionId, blockId, marker, refKind, runId)
            }
        }
    }

    override fun onDestroy() {
        benchJob?.cancel()
        remoteWheelGen.incrementAndGet()
        stream?.stop()
        ghostty?.close()
        control?.stop()
        super.onDestroy()
    }

    private fun setupNativeReference(refKind: String, marker: String) {
        if (refKind == "lazycolumn") {
            val composeView = ComposeView(this).apply {
                setContent {
                    val state = rememberLazyListState()
                    lazyListState = state
                    val density = LocalDensity.current
                    val rowDp = with(density) { lazyCellHeightPxState.floatValue.toDp() }
                    LazyColumn(
                        state = state,
                        modifier = Modifier.fillMaxSize().background(Color(0xFF10120F)),
                    ) {
                        items(TOTAL_LINES) { idx ->
                            Box(Modifier.fillMaxWidth().height(rowDp)) {
                                Text(
                                    text = String.format(Locale.US, "%s%04d row", marker, idx + 1),
                                    color = Color(0xFFE6E6E1),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
            leftContainer.addView(composeView, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        } else {
            val linesView = MonospaceLinesView(this, marker, TOTAL_LINES)
            val sv = ScrollView(this).apply {
                isVerticalScrollBarEnabled = true
                setBackgroundColor(AndroidColor.parseColor("#10120F"))
                addView(linesView, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
            }
            nativeLinesView = linesView
            nativeScrollView = sv
            leftContainer.addView(sv, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        }
    }

    private fun setupRhubarbTerminal(url: String, sessionId: String, blockId: String, enablePreWarm: Boolean) {
        val g = GhosttyTerminal(lifecycleScope)
        ghostty = g
        val ctrl = RexControl(
            baseUrl = url,
            scope = lifecycleScope,
            clientName = "RhubarbBench",
            onConnected = { c, _ ->
                c.callNow("session.attach", buildJsonObject { put("session_id", sessionId) })
            },
        )
        control = ctrl
        ctrl.start()

        fun cancelRemoteWheel() {
            remoteWheelGen.incrementAndGet()
        }

        // Exact mirror of production TerminalScreen.wheel(): Ghostty-encoded N-line wheel burst
        // sent pipelined via com.superlogical.terminal.write!
        fun onRemoteWheel(lines: Int, col: Int, row: Int) {
            if (lines == 0) return
            val gen = remoteWheelGen.get()
            lifecycleScope.launch {
                val bytes = g.encodeRemoteScrollBytes(lines, col, row) ?: return@launch
                if (remoteWheelGen.get() != gen) return@launch
                rpcCounter.incrementAndGet()
                runCatching {
                    ctrl.blockCall(sessionId, blockId, "com.superlogical.terminal.write", buildJsonObject {
                        put("data", String(bytes, Charsets.UTF_8))
                    })
                }
            }
        }

        val st = TerminalStream(ctrl, sessionId, blockId, lifecycleScope, g::restore)
        stream = st
        lifecycleScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            st.events.collect { ev ->
                when (ev) {
                    is TermEvent.Reset -> g.reset()
                    is TermEvent.Output -> g.write(ev.bytes)
                    is TermEvent.Resize -> g.resize(ev.cols, ev.rows)
                    else -> Unit
                }
            }
        }
        lifecycleScope.launch {
            g.snapshot.collect { snap ->
                if (snap != null) snapshotCounter.incrementAndGet()
            }
        }
        st.start()

        val composeView = ComposeView(this).apply {
            setContent {
                val snap by g.snapshot.collectAsState()
                val s = snap
                if (s != null) {
                    TerminalCanvas(
                        snapshot = s,
                        modifier = Modifier.fillMaxSize(),
                        fontSizeSp = 13f,
                        fitSnapshotToCanvas = false,
                        fitWidth = false,
                        canHorizontalPan = false,
                        clientSelectionOnly = true,
                        onLocalScroll = { delta -> g.scrollLocal(delta) },
                        onRemoteWheel = ::onRemoteWheel,
                        onCancelRemoteWheel = ::cancelRemoteWheel,
                        enableRemotePreWarm = enablePreWarm,
                        scrollToBottomTick = scrollToBottomTick.intValue,
                        onResize = { cols, rows, cw, ch, _, _ ->
                            g.updateCellMetrics(cw, ch)
                            if (!resizeReady.isCompleted) resizeReady.complete(intArrayOf(cols, rows, cw, ch))
                        },
                        onFrameTelemetry = { tel ->
                            latestTelemetry = tel
                        },
                    )
                }
            }
        }
        rightContainer.addView(composeView, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
    }

    private fun readNativeScrollFromBottomPx(refKind: String): Float {
        if (refKind == "lazycolumn") {
            val st = lazyListState ?: return 0f
            val layout = st.layoutInfo
            val cellH = lazyCellHeightPxState.floatValue
            val totalHeight = TOTAL_LINES * cellH
            val maxScroll = max(0f, totalHeight - layout.viewportSize.height.toFloat())
            val currentTop = st.firstVisibleItemIndex * cellH + st.firstVisibleItemScrollOffset
            return (maxScroll - currentTop).coerceAtLeast(0f)
        }
        val sv = nativeScrollView ?: return 0f
        val child = sv.getChildAt(0) ?: return 0f
        val maxScroll = max(0, child.height - sv.height)
        return (maxScroll - sv.scrollY).toFloat()
    }

    private suspend fun resetNativeToBottom(refKind: String) {
        if (refKind == "lazycolumn") {
            lazyListState?.scrollToItem(TOTAL_LINES - 1)
        } else {
            val sv = nativeScrollView ?: return
            val child = sv.getChildAt(0) ?: return
            // Stop any active OverScroller fling by injecting a cancelled 0ms tap, then scroll cleanly to bottom.
            val now = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
            val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 10f, 10f, 0)
            sv.dispatchTouchEvent(down)
            sv.dispatchTouchEvent(cancel)
            down.recycle()
            cancel.recycle()
            val maxScroll = max(0, child.height - sv.height)
            sv.scrollTo(0, maxScroll)
            sv.post {
                val m = max(0, child.height - sv.height)
                sv.scrollTo(0, m)
            }
        }
        delay(100)
    }

    private suspend fun resetRhubarbToBottom(sessionId: String, blockId: String, markerRegex: Regex) {
        val g = ghostty ?: return
        val ctrl = control ?: return
        remoteWheelGen.incrementAndGet()
        scrollToBottomTick.intValue++
        val snap = g.snapshot.value
        if (snap != null && snap.remoteScroll) {
            // Drain any in-flight wheel responses from the previous gesture before jumping to bottom.
            delay(180)
            runCatching {
                ctrl.blockCall(sessionId, blockId, "com.superlogical.terminal.write", buildJsonObject {
                    put("data", "\u001b[1;5F")
                })
            }
            val deadline = SystemClock.uptimeMillis() + 1800L
            while (SystemClock.uptimeMillis() < deadline) {
                val tel = latestTelemetry
                if (tel != null && tel.drawnRows.any { it.text.contains("0800") }) break
                delay(40)
            }
            // Re-arm clean bottom state & allow background upfront pre-warm (~120ms quiet + 3 RTTs) to complete.
            scrollToBottomTick.intValue++
            delay(800)
        } else {
            g.scrollToBottom()
            delay(150)
        }
    }

    private data class RhubarbVisualSample(
        val contentOriginY: Float?,
        val markerCount: Int,
        val blankGapRows: Int,
        val minMarker: Int,
        val maxMarker: Int,
        val scrollOffsetPx: Float,
        val cellHeightPx: Float,
    )

    private fun sampleRhubarbVisual(markerRegex: Regex): RhubarbVisualSample {
        val tel = latestTelemetry ?: return RhubarbVisualSample(null, 0, 0, -1, -1, 0f, 0f)
        val ch = tel.cellHeightPx
        if (ch <= 0f) return RhubarbVisualSample(null, 0, 0, -1, -1, tel.scrollOffsetPx, ch)
        val origins = ArrayList<Float>(tel.drawnRows.size)
        var minM = Int.MAX_VALUE
        var maxM = Int.MIN_VALUE
        var gapRows = 0
        for (row in tel.drawnRows) {
            if (row.cachedGap) gapRows++
            val m = markerRegex.find(row.text)
            if (m != null) {
                val num = m.groupValues[1].toInt()
                if (num < minM) minM = num
                if (num > maxM) maxM = num
                origins += (row.canvasY - num * ch)
            }
        }
        val medianOrigin = if (origins.isEmpty()) {
            null
        } else {
            origins.sort()
            origins[origins.size / 2]
        }
        return RhubarbVisualSample(
            contentOriginY = medianOrigin,
            markerCount = origins.size,
            blankGapRows = gapRows,
            minMarker = if (minM == Int.MAX_VALUE) -1 else minM,
            maxMarker = if (maxM == Int.MIN_VALUE) -1 else maxM,
            scrollOffsetPx = tel.scrollOffsetPx,
            cellHeightPx = ch,
        )
    }

    private data class TouchStep(val offsetMs: Long, val action: Int, val yOffsetPx: Float)

    private data class GestureSpec(
        val name: String,
        val totalRecordMs: Long,
        val steps: List<TouchStep>,
    )

    private fun buildGestureSpecs(): List<GestureSpec> {
        fun flickSteps(
            startMs: Long,
            distancePx: Float,
            durationMs: Long,
            directionSign: Float = 1f, // +1 = finger moves DOWN (scrolling up into history)
            peelMs: Long = 16L,
            sampleDtMs: Long = 8L,
        ): List<TouchStep> {
            val out = ArrayList<TouchStep>()
            out += TouchStep(startMs, MotionEvent.ACTION_DOWN, 0f)
            var t = sampleDtMs
            while (t < durationMs) {
                // Smooth acceleration ramp up, cruise, slight capacitive thumb peel-off in final peelMs
                val u = t.toFloat() / durationMs.toFloat()
                val peelStart = ((durationMs - peelMs).coerceAtLeast(1L)).toFloat() / durationMs.toFloat()
                val frac = if (u <= peelStart) {
                    // Ease-in quadratic/linear blend
                    val k = u / peelStart
                    0.92f * (0.25f * k * k + 0.75f * k)
                } else {
                    val p = (u - peelStart) / (1f - peelStart)
                    0.92f + 0.08f * (1f - (1f - p).pow(1.6f))
                }
                out += TouchStep(startMs + t, MotionEvent.ACTION_MOVE, directionSign * distancePx * frac)
                t += sampleDtMs
            }
            out += TouchStep(startMs + durationMs, MotionEvent.ACTION_MOVE, directionSign * distancePx)
            out += TouchStep(startMs + durationMs + 2L, MotionEvent.ACTION_UP, directionSign * distancePx)
            return out
        }

        // 1. Controlled slow drag (no fling): 360px over 300ms, hold stationary 80ms, lift.
        val slowDrag = ArrayList<TouchStep>().apply {
            add(TouchStep(0L, MotionEvent.ACTION_DOWN, 0f))
            var t = 8L
            while (t <= 300L) {
                add(TouchStep(t, MotionEvent.ACTION_MOVE, 360f * (t / 300f)))
                t += 8L
            }
            while (t < 380L) {
                add(TouchStep(t, MotionEvent.ACTION_MOVE, 360f))
                t += 16L
            }
            add(TouchStep(380L, MotionEvent.ACTION_UP, 360f))
        }

        // 2. Medium thumb flick: 480px over 96ms (~5,000 px/s)
        val mediumFlick = flickSteps(0L, distancePx = 480f, durationMs = 96L)

        // 3. Fast thumb flick: 640px over 64ms (~10,000 px/s)
        val fastFlick = flickSteps(0L, distancePx = 640f, durationMs = 64L)

        // 4. Triple rapid flicks: 3 flicks spaced 340ms apart
        val tripleFlick = ArrayList<TouchStep>().apply {
            addAll(flickSteps(0L, distancePx = 480f, durationMs = 88L))
            addAll(flickSteps(340L, distancePx = 480f, durationMs = 88L))
            addAll(flickSteps(680L, distancePx = 480f, durationMs = 88L))
        }

        // 5. Drag down 420px then immediately reverse up 420px (tests instant reversal & cache)
        val dragReverse = ArrayList<TouchStep>().apply {
            add(TouchStep(0L, MotionEvent.ACTION_DOWN, 0f))
            var t = 8L
            while (t <= 200L) {
                add(TouchStep(t, MotionEvent.ACTION_MOVE, 420f * (t / 200f)))
                t += 8L
            }
            while (t <= 400L) {
                add(TouchStep(t, MotionEvent.ACTION_MOVE, 420f * (1f - (t - 200f) / 200f)))
                t += 8L
            }
            add(TouchStep(480L, MotionEvent.ACTION_UP, 0f))
        }

        // 6. Fast flick then catch/stop 220ms later
        val flickAndCatch = ArrayList<TouchStep>().apply {
            addAll(flickSteps(0L, distancePx = 600f, durationMs = 72L))
            add(TouchStep(292L, MotionEvent.ACTION_DOWN, 0f))
            add(TouchStep(412L, MotionEvent.ACTION_UP, 0f))
        }

        return listOf(
            GestureSpec("slow_drag", 750L, slowDrag),
            GestureSpec("medium_flick", 1700L, mediumFlick),
            GestureSpec("fast_flick", 2300L, fastFlick),
            GestureSpec("triple_flick", 2800L, tripleFlick),
            GestureSpec("drag_reverse", 950L, dragReverse),
            GestureSpec("flick_and_catch", 1000L, flickAndCatch),
        )
    }

    private data class FrameRow(
        val frame: Int,
        val tMs: Float,
        val nativePx: Float,
        val rhubarbPx: Float,
        val nativeDeltaPx: Float,
        val rhubarbDeltaPx: Float,
        val diffPx: Float,
        val markerCount: Int,
        val blankGapRows: Int,
        val rpcs: Int,
        val snapshots: Int,
    )

    private suspend fun runSuite(
        sessionId: String,
        blockId: String,
        marker: String,
        refKind: String,
        runId: String,
    ) {
        val ctrl = control ?: return
        val markerRegex = Regex("${Regex.escape(marker)}(\\d{4})")

        // 1. Wait for RexControl Connected & TerminalCanvas initial layout
        statusView.text = "Waiting for Rex connection + canvas layout..."
        while (ctrl.state.value !is ConnState.Connected) delay(50)
        val grid = resizeReady.await()
        val cols = grid[0]
        val rows = grid[1]
        val cw = grid[2]
        val ch = grid[3]

        // Sync native reference row height to exact Ghostty cellHeight!
        lazyCellHeightPxState.floatValue = ch.toFloat()
        nativeLinesView?.setCellMetrics(cw, ch)
        nativeLinesView?.requestLayout()

        // Resize remote terminal to match half-screen grid cleanly (exact match with TerminalScreen.takeOver).
        runCatching {
            ctrl.call("session.own_block", buildJsonObject {
                put("session_id", sessionId)
                put("block_ids", kotlinx.serialization.json.buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive(blockId))
                })
                put("mode", "take")
            })
            ctrl.blockCall(sessionId, blockId, "com.superlogical.terminal.resize", buildJsonObject {
                put("columns", cols); put("rows", rows)
                put("cell_width_px", cw); put("cell_height_px", ch)
            })
        }

        // Wait until numbered marker rows appear on screen and settle!
        statusView.text = "Waiting for $marker rows (${cols}x${rows}, ch=${ch}px)..."
        val readyDeadline = SystemClock.uptimeMillis() + 8000L
        while (SystemClock.uptimeMillis() < readyDeadline) {
            val s = sampleRhubarbVisual(markerRegex)
            if (s.markerCount >= 5) break
            delay(50)
        }
        delay(500)
        resetNativeToBottom(refKind)
        resetRhubarbToBottom(sessionId, blockId, markerRegex)

        val initSample = sampleRhubarbVisual(markerRegex)
        val isRemote = latestTelemetry?.snapshot?.remoteScroll == true
        Log.i(TAG, "BENCH_START run=$runId ref=$refKind remote=$isRemote grid=${cols}x${rows} cellH=$ch initMarkers=${initSample.markerCount} range=${initSample.minMarker}..${initSample.maxMarker}")

        val outDir = getExternalFilesDir(null) ?: filesDir
        val summaryLines = ArrayList<String>()
        summaryLines += "{"
        summaryLines += "  \"run_id\": \"$runId\","
        summaryLines += "  \"ref\": \"$refKind\","
        summaryLines += "  \"remote_scroll\": $isRemote,"
        summaryLines += "  \"cols\": $cols, \"rows\": $rows, \"cell_height_px\": $ch,"
        summaryLines += "  \"density\": ${resources.displayMetrics.density},"
        summaryLines += "  \"gestures\": {"

        val gestures = buildGestureSpecs()
        for ((gIdx, spec) in gestures.withIndex()) {
            resetNativeToBottom(refKind)
            resetRhubarbToBottom(sessionId, blockId, markerRegex)
            delay(150)

            val baseNativePx = readNativeScrollFromBottomPx(refKind)
            val baseSample = sampleRhubarbVisual(markerRegex)
            val baseOriginY = baseSample.contentOriginY
            if (baseOriginY == null) {
                Log.e(TAG, "No baseline markers for gesture ${spec.name}!")
                continue
            }

            statusView.text = "Running [$runId] ${spec.name} (${gIdx + 1}/${gestures.size})..."
            val rpcsStart = rpcCounter.get()
            val snapsStart = snapshotCounter.get()

            val frames = ArrayList<FrameRow>(256)
            val gestureStartNs = System.nanoTime()
            val gestureStartMs = SystemClock.uptimeMillis()
            var prevNative = 0f
            var prevRhubarb = 0f
            var lastKnownRhubarb = 0f
            var frameIdx = 0
            var recording = true

            val choreographer = Choreographer.getInstance()
            val frameCallback = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (!recording) return
                    val tMs = (System.nanoTime() - gestureStartNs) / 1_000_000f
                    // Post to main Looper so sampling executes immediately AFTER ViewRootImpl.doTraversal()
                    // finishes drawing BOTH ScrollView and Compose TerminalCanvas for THIS exact vsync!
                    mainHandler.post {
                        if (!recording) return@post
                        val curNative = readNativeScrollFromBottomPx(refKind) - baseNativePx
                        val sample = sampleRhubarbVisual(markerRegex)
                        val curRhubarb = if (sample.contentOriginY != null) {
                            val v = sample.contentOriginY - baseOriginY
                            lastKnownRhubarb = v
                            v
                        } else {
                            lastKnownRhubarb
                        }
                        frames += FrameRow(
                            frame = frameIdx++,
                            tMs = tMs,
                            nativePx = curNative,
                            rhubarbPx = curRhubarb,
                            nativeDeltaPx = curNative - prevNative,
                            rhubarbDeltaPx = curRhubarb - prevRhubarb,
                            diffPx = curRhubarb - curNative,
                            markerCount = sample.markerCount,
                            blankGapRows = sample.blankGapRows,
                            rpcs = rpcCounter.get() - rpcsStart,
                            snapshots = snapshotCounter.get() - snapsStart,
                        )
                        prevNative = curNative
                        prevRhubarb = curRhubarb
                    }
                    choreographer.postFrameCallback(this)
                }
            }
            choreographer.postFrameCallback(frameCallback)

            // Inject touch stream simultaneously into leftContainer and rightContainer!
            val leftW = leftContainer.width.toFloat().coerceAtLeast(100f)
            val rightW = rightContainer.width.toFloat().coerceAtLeast(100f)
            val viewH = rightContainer.height.toFloat().coerceAtLeast(400f)
            val baseTouchY = viewH * 0.25f
            val leftX = leftW * 0.5f
            val rightX = rightW * 0.5f

            var activeDownTime = gestureStartMs
            for (step in spec.steps) {
                val targetMs = gestureStartMs + step.offsetMs
                val waitMs = targetMs - SystemClock.uptimeMillis()
                if (waitMs > 0) delay(waitMs)
                val nowMs = SystemClock.uptimeMillis()
                if (step.action == MotionEvent.ACTION_DOWN) activeDownTime = nowMs
                val y = baseTouchY + step.yOffsetPx
                val evL = MotionEvent.obtain(activeDownTime, nowMs, step.action, leftX, y, 0)
                val evR = MotionEvent.obtain(activeDownTime, nowMs, step.action, rightX, y, 0)
                leftContainer.dispatchTouchEvent(evL)
                rightContainer.dispatchTouchEvent(evR)
                evL.recycle()
                evR.recycle()
            }

            // Continue recording until totalRecordMs elapses
            val remainingMs = (gestureStartMs + spec.totalRecordMs) - SystemClock.uptimeMillis()
            if (remainingMs > 0) delay(remainingMs)
            recording = false
            choreographer.removeFrameCallback(frameCallback)

            // Compute comprehensive metrics
            val firstNativeMoveMs = frames.firstOrNull { abs(it.nativePx) >= 2f }?.tMs ?: -1f
            val firstRhubarbMoveMs = frames.firstOrNull { abs(it.rhubarbPx) >= 2f }?.tMs ?: -1f
            val startLatencyDiffMs = if (firstNativeMoveMs >= 0f && firstRhubarbMoveMs >= 0f) {
                firstRhubarbMoveMs - firstNativeMoveMs
            } else -1f

            val peakNativePx = frames.maxOfOrNull { it.nativePx } ?: 0f
            val peakRhubarbPx = frames.maxOfOrNull { it.rhubarbPx } ?: 0f
            val finalNativePx = frames.lastOrNull()?.nativePx ?: 0f
            val finalRhubarbPx = frames.lastOrNull()?.rhubarbPx ?: 0f
            val ratio = if (abs(peakNativePx) > 1f) peakRhubarbPx / peakNativePx else 0f

            var sqErrSum = 0.0
            var maxAbsErr = 0f
            var stutterFrames = 0
            var activeNativeFrames = 0
            var blankFrames = 0
            var maxBlankRows = 0
            for (f in frames) {
                val e = abs(f.diffPx)
                sqErrSum += e.toDouble() * e.toDouble()
                if (e > maxAbsErr) maxAbsErr = e
                if (abs(f.nativeDeltaPx) >= 3f) {
                    activeNativeFrames++
                    if (abs(f.rhubarbDeltaPx) < 0.5f) stutterFrames++
                }
                if (f.blankGapRows > 0) {
                    blankFrames++
                    if (f.blankGapRows > maxBlankRows) maxBlankRows = f.blankGapRows
                }
            }
            val rmsePx = if (frames.isNotEmpty()) sqrt(sqErrSum / frames.size).toFloat() else 0f
            val totalRpcs = frames.lastOrNull()?.rpcs ?: 0
            val totalSnaps = frames.lastOrNull()?.snapshots ?: 0

            // Write per-frame CSV
            withContext(Dispatchers.IO) {
                val csvFile = File(outDir, "${runId}_${spec.name}.csv")
                csvFile.bufferedWriter().use { w ->
                    w.write("frame,t_ms,native_px,rhubarb_px,native_dpx,rhubarb_dpx,diff_px,markers,blank_rows,rpcs,snaps\n")
                    for (f in frames) {
                        w.write(String.format(
                            Locale.US,
                            "%d,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%d,%d,%d,%d\n",
                            f.frame, f.tMs, f.nativePx, f.rhubarbPx, f.nativeDeltaPx, f.rhubarbDeltaPx,
                            f.diffPx, f.markerCount, f.blankGapRows, f.rpcs, f.snapshots,
                        ))
                    }
                }
            }

            val comma = if (gIdx < gestures.lastIndex) "," else ""
            summaryLines += String.format(
                Locale.US,
                "    \"%s\": {\"frames\": %d, \"first_native_ms\": %.1f, \"first_rhubarb_ms\": %.1f, \"start_lag_ms\": %.1f, \"peak_native_px\": %.1f, \"peak_rhubarb_px\": %.1f, \"final_native_px\": %.1f, \"final_rhubarb_px\": %.1f, \"distance_ratio\": %.3f, \"rmse_px\": %.1f, \"max_err_px\": %.1f, \"stutter_frames\": %d, \"active_native_frames\": %d, \"blank_frames\": %d, \"max_blank_rows\": %d, \"rpcs\": %d, \"snaps\": %d}%s",
                spec.name, frames.size, firstNativeMoveMs, firstRhubarbMoveMs, startLatencyDiffMs,
                peakNativePx, peakRhubarbPx, finalNativePx, finalRhubarbPx, ratio, rmsePx, maxAbsErr,
                stutterFrames, activeNativeFrames, blankFrames, maxBlankRows, totalRpcs, totalSnaps, comma,
            )

            Log.i(
                TAG,
                String.format(
                    Locale.US,
                    "GESTURE %-15s | lag=%+5.1fms (N=%.0f R=%.0f) | peak N=%6.0f R=%6.0f (ratio=%.2fx) | final N=%6.0f R=%6.0f | rmse=%5.1fpx | stutter=%2d/%2d | blanks=%d | rpcs=%d snaps=%d",
                    spec.name, startLatencyDiffMs, firstNativeMoveMs, firstRhubarbMoveMs,
                    peakNativePx, peakRhubarbPx, ratio, finalNativePx, finalRhubarbPx,
                    rmsePx, stutterFrames, activeNativeFrames, blankFrames, totalRpcs, totalSnaps,
                ),
            )
        }

        summaryLines += "  }"
        summaryLines += "}"
        val summaryFile = File(outDir, "${runId}_summary.json")
        withContext(Dispatchers.IO) {
            summaryFile.writeText(summaryLines.joinToString("\n"))
        }
        statusView.text = "DONE: ${summaryFile.absolutePath}"
        Log.i(TAG, "BENCH_DONE file=${summaryFile.absolutePath}")
    }

    private class MonospaceLinesView(
        context: Context,
        private val marker: String,
        private val lineCount: Int,
    ) : View(context) {
        private var cellH = 44
        private val paint = Paint().apply {
            isAntiAlias = true
            color = AndroidColor.parseColor("#E6E6E1")
            typeface = Typeface.MONOSPACE
            textSize = 13f * context.resources.displayMetrics.scaledDensity
        }
        private val baselineOffset = -paint.fontMetrics.ascent

        fun setCellMetrics(cw: Int, ch: Int) {
            if (ch > 0 && ch != cellH) {
                cellH = ch
                requestLayout()
                invalidate()
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec)
            setMeasuredDimension(w, lineCount * cellH)
        }

        override fun onDraw(canvas: AndroidCanvas) {
            val clip = canvas.clipBounds
            val first = (clip.top / cellH).coerceIn(0, lineCount - 1)
            val last = ((clip.bottom / cellH) + 1).coerceIn(0, lineCount - 1)
            for (i in first..last) {
                val y = i * cellH + baselineOffset
                canvas.drawText(String.format(Locale.US, "%s%04d row", marker, i + 1), 8f, y, paint)
            }
        }
    }

    companion object {
        private const val TAG = "ScrollBench"
        private const val TOTAL_LINES = 800
    }
}
