package dev.jwise.rhubarb.ghostty

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One Ghostty terminal fed by Rex's data stream instead of a local PTY.
 *
 * Rex runs the real terminal on the Mac; this is a mirror of it. So bytes Ghostty wants to
 * send back after server output (query replies such as device attributes) are dropped, because
 * the Mac's terminal already answered.
 *
 * All native calls run on one thread. Snapshots use leading-edge frame pacing (0ms delay when idle,
 * coalesced at ~120fps during bursts) and local scrollback commits publish immediately so the
 * client-side overscan scroll cache stays silky smooth.
 */
class GhosttyTerminal(private val scope: CoroutineScope) {
    private val bridge = GhosttyBridge()
    private val dispatcher: ExecutorCoroutineDispatcher =
        Executors.newSingleThreadExecutor { r -> Thread(r, "ghostty").apply { isDaemon = true } }.asCoroutineDispatcher()
    private var handle = 0L
    private var cols = 80
    private var rows = 24
    private var cellW = 8
    private var cellH = 16
    private var colors: Colors? = null
    private var snapshotJob: Job? = null
    private var lastPublishNs = 0L
    @Volatile private var closed = false

    private val pendingLocalScroll = AtomicInteger(0)
    private val localScrollScheduled = AtomicBoolean(false)

    private val _snapshot = MutableStateFlow<TerminalSnapshot?>(null)
    val snapshot: StateFlow<TerminalSnapshot?> = _snapshot

    val available: Boolean get() = bridge.isLoaded()
    val status: String get() = bridge.nativeStatus()

    class Colors(val fg: IntArray, val bg: IntArray, val cursor: IntArray, val palette: ByteArray)

    private fun ensure() {
        if (handle != 0L || closed) return
        handle = bridge.nativeCreate(cols, rows, 32 * 1024 * 1024)
        if (handle == 0L) return
        bridge.nativeResize(handle, cols, rows, cellW, cellH)
        bridge.nativeSetMouseEncodingSize(handle, cols * cellW, rows * cellH, cellW, cellH, 0, 0, 0, 0)
        colors?.let { bridge.nativeSetDefaultColors(handle, it.fg, it.bg, it.cursor, it.palette) }
    }

    private fun run(block: () -> Unit) {
        if (!available || closed) return
        scope.launch(dispatcher) { ensure(); if (handle != 0L) block() }
    }

    /** Start over with an empty screen (a fresh stream follows). */
    fun reset() = run {
        bridge.nativeDestroy(handle); handle = 0L
        ensure(); publishNow()
    }

    /**
     * Replace the terminal with one restored from Rex's Ghostty snapshot: the Mac's exact screen,
     * modes and scrollback. Returns false (keeping the current terminal) if it can't be decoded.
     */
    suspend fun restore(snapshot: ByteArray): Boolean {
        if (!available || closed) return false
        return withContext(dispatcher) {
            val h = runCatching { bridge.nativeRestoreSnapshot(snapshot) }.getOrDefault(0L)
            if (h == 0L || closed) { if (h != 0L) bridge.nativeDestroy(h); return@withContext false }
            if (handle != 0L) bridge.nativeDestroy(handle)
            handle = h
            bridge.nativeSetMouseEncodingSize(handle, cols * cellW, rows * cellH, cellW, cellH, 0, 0, 0, 0)
            colors?.let { bridge.nativeSetDefaultColors(handle, it.fg, it.bg, it.cursor, it.palette) }
            publishNow()
            true
        }
    }

    /** Output from the Mac's terminal. */
    fun write(bytes: ByteArray) = run {
        bridge.nativeWriteRemote(handle, bytes)
        bridge.nativeDrainPtyWrites(handle) // replies to the program: the Mac already sent them
        publishSoon()
    }

    /** The Mac terminal's grid. [cellWpx]/[cellHpx] size mouse coordinates; use the drawn cell size. */
    fun resize(cols: Int, rows: Int, cellWpx: Int = cellW, cellHpx: Int = cellH) = run {
        this.cols = cols.coerceAtLeast(1); this.rows = rows.coerceAtLeast(1)
        cellW = cellWpx.coerceAtLeast(1); cellH = cellHpx.coerceAtLeast(1)
        bridge.nativeResize(handle, this.cols, this.rows, cellW, cellH)
        bridge.nativeSetMouseEncodingSize(handle, this.cols * cellW, this.rows * cellH, cellW, cellH, 0, 0, 0, 0)
        publishNow()
    }

    /** Update pixel cell size for mouse coordinate encoding without forcing a terminal grid resize. */
    fun updateCellMetrics(cellWpx: Int, cellHpx: Int) = run {
        cellW = cellWpx.coerceAtLeast(1); cellH = cellHpx.coerceAtLeast(1)
        bridge.nativeSetMouseEncodingSize(handle, cols * cellW, rows * cellH, cellW, cellH, 0, 0, 0, 0)
    }

    fun setColors(c: Colors) {
        colors = c
        run { bridge.nativeSetDefaultColors(handle, c.fg, c.bg, c.cursor, c.palette); publishNow() }
    }

    /**
     * Fast, coalesced local scrollback viewport commit. Publishes the refreshed overscan snapshot
     * immediately on [dispatcher] with zero artificial delay so smooth scrolling never stalls.
     */
    fun scrollLocal(delta: Int) {
        if (!available || closed || delta == 0) return
        pendingLocalScroll.addAndGet(delta)
        if (!localScrollScheduled.compareAndSet(false, true)) return
        scope.launch(dispatcher) {
            while (!closed) {
                val d = pendingLocalScroll.getAndSet(0)
                if (d == 0) {
                    localScrollScheduled.set(false)
                    if (pendingLocalScroll.get() == 0) break
                    if (!localScrollScheduled.compareAndSet(false, true)) break
                    continue
                }
                ensure()
                if (handle == 0L || closed) {
                    localScrollScheduled.set(false)
                    break
                }
                bridge.nativeScrollViewport(handle, d)
                publishNow()
            }
        }
    }

    /**
     * Encode remote mouse-wheel / alt-screen scroll escape sequences for [delta] lines at cell
     * ([col], [row]) using Ghostty's exact active mouse/cursor-key modes without rebuilding or
     * publishing a snapshot. Returns null when the terminal is in local scrollback mode.
     *
     * Encodes 1 unit via `nativeScroll(±1)` and repeats it `|delta|` times in Kotlin so large
     * bursts never truncate against the 512-byte native stack buffer.
     */
    suspend fun encodeRemoteScrollBytes(delta: Int, col: Int, row: Int): ByteArray? {
        if (!available || closed || delta == 0) return null
        val count = kotlin.math.abs(delta).coerceAtMost(MAX_REMOTE_WHEEL_BURST)
        val unitDelta = if (delta < 0) -1 else 1
        val unit = withContext(dispatcher) {
            ensure()
            if (handle == 0L || closed) return@withContext null
            val px = (col.coerceIn(0, (cols - 1).coerceAtLeast(0)) * cellW + cellW / 2).toFloat()
            val py = (row.coerceIn(0, (rows - 1).coerceAtLeast(0)) * cellH + cellH / 2).toFloat()
            bridge.nativeDrainPtyWrites(handle)
            bridge.nativeScroll(handle, unitDelta, px, py)
            val out = bridge.nativeDrainPtyWrites(handle)
            out.takeIf { it.isNotEmpty() }
        } ?: return null
        if (count == 1) return unit
        val repeated = ByteArray(unit.size * count)
        for (i in 0 until count) {
            unit.copyInto(repeated, i * unit.size)
        }
        return repeated
    }

    /**
     * Encode a left-button mouse click (press + release) at cell ([col], [row]) using Ghostty's
     * active mouse protocol (SGR 1006, X10, etc.). Returns null if mouse reporting is inactive.
     */
    suspend fun encodeRemoteMouseClickBytes(col: Int, row: Int): ByteArray? {
        if (!available || closed) return null
        return withContext(dispatcher) {
            ensure()
            if (handle == 0L || closed) return@withContext null
            val px = (col.coerceIn(0, (cols - 1).coerceAtLeast(0)) * cellW + cellW / 2).toFloat()
            val py = (row.coerceIn(0, (rows - 1).coerceAtLeast(0)) * cellH + cellH / 2).toFloat()
            val press = bridge.nativeEncodeMouse(
                handle,
                TerminalMouseAction.Press,
                TerminalMouseButton.Left,
                0,
                px,
                py,
                false,
                false,
            )
            val release = bridge.nativeEncodeMouse(
                handle,
                TerminalMouseAction.Release,
                TerminalMouseButton.Left,
                0,
                px,
                py,
                false,
                false,
            )
            if (press == null || press.isEmpty()) return@withContext null
            if (release == null || release.isEmpty()) return@withContext press
            press + release
        }
    }

    /**
     * Scroll by [delta] lines (negative = back in history) at pixel ([x], [y]). Full-screen and
     * mouse-reporting programs get wheel events, returned here to send to the Mac; otherwise the
     * local scrollback moves and this returns null.
     */
    suspend fun scroll(delta: Int, x: Float, y: Float): ByteArray? {
        if (!available || closed) return null
        return withContext(dispatcher) {
            ensure()
            if (handle == 0L) return@withContext null
            bridge.nativeDrainPtyWrites(handle)
            bridge.nativeScroll(handle, delta, x, y)
            val out = bridge.nativeDrainPtyWrites(handle)
            publishNow()
            out.takeIf { it.isNotEmpty() }
        }
    }

    /** Matches for [query] on screen and in scrollback, oldest first (empty if none). */
    suspend fun search(query: String, max: Int = 2000): List<SearchMatch> {
        if (!available || closed || query.isEmpty()) return emptyList()
        return withContext(dispatcher) {
            if (handle == 0L) return@withContext emptyList()
            val a = bridge.nativeSearch(handle, query, max) ?: return@withContext emptyList()
            List(a.size / 4) { i -> SearchMatch(a[i * 4], a[i * 4 + 1], a[i * 4 + 2], a[i * 4 + 3]) }.asReversed()
        }
    }

    /** Scroll so [m] sits a little below the middle of the grid, visible even when the phone shows only its bottom part. */
    fun reveal(m: SearchMatch) = run { bridge.nativeScrollToRow(handle, m.startY, rows * 3 / 5); publishNow() }

    /** Return to live output (e.g. after typing while scrolled back). */
    fun scrollToBottom() {
        pendingLocalScroll.set(0)
        run { bridge.nativeScrollToActive(handle); publishNow() }
    }

    /** Leading-edge throttled publish: 0ms latency when idle, ~120fps coalescing under burst output. */
    private fun publishSoon() {
        val now = System.nanoTime()
        val elapsedMs = (now - lastPublishNs) / 1_000_000L
        if (elapsedMs >= MIN_BURST_INTERVAL_MS && snapshotJob?.isActive != true) {
            publishNow()
            return
        }
        if (snapshotJob?.isActive == true) return
        val waitMs = (MIN_BURST_INTERVAL_MS - elapsedMs).coerceIn(1L, MIN_BURST_INTERVAL_MS)
        snapshotJob = scope.launch(dispatcher) {
            delay(waitMs)
            if (handle == 0L || closed) return@launch
            publishNow()
        }
    }

    private fun publishNow() {
        if (handle == 0L || closed) return
        snapshotJob?.cancel()
        snapshotJob = null
        val raw = bridge.nativeSnapshot(handle)
        val images = TerminalSnapshot.parseImages(bridge.nativeSnapshotImages(handle))
        val snap = TerminalSnapshot.fromByteBuffer(raw, images)
        if (snap.cols > 0 && snap.rows > 0 && (snap.cols != cols || snap.rows != rows)) {
            cols = snap.cols
            rows = snap.rows
            bridge.nativeSetMouseEncodingSize(handle, cols * cellW, rows * cellH, cellW, cellH, 0, 0, 0, 0)
        }
        _snapshot.value = snap
        lastPublishNs = System.nanoTime()
    }

    fun close() {
        closed = true
        pendingLocalScroll.set(0)
        scope.launch(dispatcher) {
            snapshotJob?.cancel()
            if (handle != 0L) bridge.nativeDestroy(handle)
            handle = 0L
        }.invokeOnCompletion { dispatcher.close() }
    }

    companion object {
        private const val MIN_BURST_INTERVAL_MS = 8L
        private const val MAX_REMOTE_WHEEL_BURST = 96

        private fun rgb(hex: String): IntArray {
            val v = hex.removePrefix("#").toInt(16)
            return intArrayOf((v shr 16) and 0xFF, (v shr 8) and 0xFF, v and 0xFF)
        }

        /** Default colors plus a full 256-color palette: the 16 given ANSI colors, then xterm's cube and grays. */
        fun colors(fg: String, bg: String, cursor: String, ansi16: List<String>): Colors {
            val pal = ByteArray(256 * 3)
            fun put(i: Int, r: Int, g: Int, b: Int) { pal[i * 3] = r.toByte(); pal[i * 3 + 1] = g.toByte(); pal[i * 3 + 2] = b.toByte() }
            ansi16.take(16).forEachIndexed { i, h -> val c = rgb(h); put(i, c[0], c[1], c[2]) }
            val steps = intArrayOf(0, 95, 135, 175, 215, 255)
            for (i in 16 until 232) { val n = i - 16; put(i, steps[n / 36], steps[(n / 6) % 6], steps[n % 6]) }
            for (i in 232 until 256) { val v = 8 + (i - 232) * 10; put(i, v, v, v) }
            return Colors(rgb(fg), rgb(bg), rgb(cursor), pal)
        }
    }
}
