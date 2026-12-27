package dev.jwise.rhubarb.agent

import dev.jwise.rhubarb.ghostty.TerminalSnapshot
import kotlin.math.max
import kotlin.math.min

/** Unsent draft text currently sitting in a coding agent's terminal input box (Pi, Antigravity). */
data class TerminalDraft(
    /** Reconstructed draft text (`""` when the editor box is visible and empty). */
    val text: String,
    /** Number of visual rows inside the editor box (used to size multiline clear sequences). */
    val visualLineCount: Int = 1,
    /**
     * True when the remote editor has hidden off-screen lines (`↑ N more` / `↓ N more`) or
     * collapsed large-paste markers (`[paste #1 ...]`) that cannot be safely reconstructed in full.
     */
    val truncated: Boolean = false,
)

/**
 * Reads the unsent draft text currently displayed in Pi's or Antigravity's terminal input box
 * directly from Ghostty's live [TerminalSnapshot] (including per-cell styling to distinguish
 * Antigravity's muted placeholder text and Pi's focused fake cursor from real user input).
 */
object TerminalDraftReader {
    private val PI_SCROLL_BORDER = Regex("""^─+\s*[↑↓]\s*\d+\s+more\s*─+$""")
    private val PASTE_MARKER = Regex("""\[(?:paste|Pasted text)\s+#\d+[^\]]*]""", RegexOption.IGNORE_CASE)
    private val KNOWN_AGY_PLACEHOLDER = Regex(
        """^(?:Accept-edits mode|Plan mode|Auto mode|Ask anything|Type your message|Send a message|Queue a message|Message Antigravity)""",
        RegexOption.IGNORE_CASE,
    )

    fun supports(programName: String): Boolean = programName == "Pi" || programName == "Antigravity"

    /**
     * Returns the visible editor's [TerminalDraft], or `null` when the editor box is not currently
     * visible/focused (e.g. local scrollback is scrolled up, or a modal/overlay is open).
     */
    fun read(snapshot: TerminalSnapshot?, programName: String): TerminalDraft? {
        if (snapshot == null || !supports(programName)) return null
        if (!snapshot.viewportAtBottom) return null
        if (snapshot.cols < 12 || snapshot.rows < 6) return null
        if (snapshot.codepoints.size < snapshot.cols * snapshot.rows) return null

        return when (programName) {
            "Pi" -> readPi(snapshot)
            "Antigravity" -> readAntigravity(snapshot)
            else -> null
        }
    }

    private fun readPi(snapshot: TerminalSnapshot): TerminalDraft? {
        val cols = snapshot.cols
        val rows = snapshot.rows
        val rowTexts = Array(rows) { r -> rowString(snapshot, r) }

        val borders = collectBorderRows(rowTexts, cols, allowScrollBorder = true)
        if (borders.size < 2) return null

        val maxEditorHeight = max(14, rows / 2)
        // Scan from bottommost pair upward to locate the focused Pi editor box.
        for (i in (borders.size - 1) downTo 1) {
            val bottomBorder = borders[i]
            val topBorder = borders[i - 1]
            val height = bottomBorder - topBorder - 1
            if (height !in 1..maxEditorHeight) continue

            // Exclude transcript boxes that carry a right-edge scrollbar inside the rows.
            if ((topBorder + 1 until bottomBorder).any { hasRightEdgeScrollbar(rowTexts[it], cols) }) {
                continue
            }

            // Pi always shows either the hardware cursor or an inverse-video fake cursor inside
            // its focused editor; modal overlays (/model, /tree, /settings) unfocus the editor.
            val cursor = findPiCursor(snapshot, topBorder + 1, bottomBorder) ?: continue

            val topBorderTrim = rowTexts[topBorder].trim()
            val botBorderTrim = rowTexts[bottomBorder].trim()
            val borderTruncated = topBorderTrim.contains('↑') || botBorderTrim.contains('↓')

            val rawLines = List(height) { idx -> rowTexts[topBorder + 1 + idx] }
            val text = reconstructWrappedLines(
                rawLines = rawLines,
                layoutWidth = max(1, cols - 1),
                cursorLineIdx = cursor.first - (topBorder + 1),
                cursorCol = cursor.second,
            )
            val truncated = borderTruncated || PASTE_MARKER.containsMatchIn(text)
            return TerminalDraft(
                text = text,
                visualLineCount = height,
                truncated = truncated,
            )
        }
        return null
    }

    private fun readAntigravity(snapshot: TerminalSnapshot): TerminalDraft? {
        val cols = snapshot.cols
        val rows = snapshot.rows
        val rowTexts = Array(rows) { r -> rowString(snapshot, r) }

        val borders = collectBorderRows(rowTexts, cols, allowScrollBorder = false)
        if (borders.size < 2) return null

        val maxEditorHeight = max(14, rows / 2)
        for (i in (borders.size - 1) downTo 1) {
            val bottomBorder = borders[i]
            val topBorder = borders[i - 1]
            val height = bottomBorder - topBorder - 1
            if (height !in 1..maxEditorHeight) continue

            val firstRow = topBorder + 1
            val firstText = rowTexts[firstRow]
            // Antigravity's input prompt always starts with "> " on its first row.
            if (firstText.length < 2 || firstText[0] != '>' || firstText[1] != ' ') continue
            // Continuation rows always start with 2-space indent (or blank).
            val contValid = (firstRow + 1 until bottomBorder).all { r ->
                val t = rowTexts[r]
                t.length >= 2 && t[0] == ' ' && t[1] == ' '
            }
            if (!contValid) continue

            // Skip when a full modal panel (/settings, ? shortcuts) is open below the input box.
            if (hasAntigravityModalBelow(rowTexts, bottomBorder, rows)) return null

            val contentStart = 2
            // Antigravity reserves 1 column at the right margin for the cursor, matching Pi.
            val layoutWidth = max(1, cols - contentStart - 1)

            // Detect empty placeholder (muted gray / faint text right after "> ").
            if (isAntigravityPlaceholder(snapshot, firstRow, bottomBorder, contentStart)) {
                return TerminalDraft(text = "", visualLineCount = height, truncated = false)
            }

            val rawLines = List(height) { idx ->
                val row = rowTexts[firstRow + idx]
                if (row.length > contentStart) row.substring(contentStart) else ""
            }
            val cursorInEditor = findAntigravityCursor(snapshot, firstRow, bottomBorder, contentStart)
            val text = reconstructWrappedLines(
                rawLines = rawLines,
                layoutWidth = layoutWidth,
                cursorLineIdx = cursorInEditor?.first?.let { it - firstRow },
                cursorCol = cursorInEditor?.second,
            )
            val topBorderTrim = rowTexts[topBorder].trim()
            val botBorderTrim = rowTexts[bottomBorder].trim()
            val truncated = topBorderTrim.contains('↑') || botBorderTrim.contains('↓') ||
                PASTE_MARKER.containsMatchIn(text)
            return TerminalDraft(
                text = text,
                visualLineCount = height,
                truncated = truncated,
            )
        }
        return null
    }

    private fun hasAntigravityModalBelow(rowTexts: Array<String>, bottomBorder: Int, rows: Int): Boolean {
        val end = min(rows, bottomBorder + 12)
        for (r in (bottomBorder + 1) until end) {
            val trimmed = rowTexts[r].trim()
            if (trimmed.startsWith("Keyboard: ↑/↓ Navigate") ||
                trimmed == "Keyboard Shortcuts" ||
                trimmed == "Settings"
            ) {
                return true
            }
        }
        return false
    }

    private fun isAntigravityPlaceholder(
        snapshot: TerminalSnapshot,
        firstRow: Int,
        bottomBorder: Int,
        contentStart: Int,
    ): Boolean {
        val cols = snapshot.cols
        val defaultFg = snapshot.defaultFgArgb
        val defaultBg = snapshot.defaultBgArgb

        var totalNonSpace = 0
        var bodyNonSpace = 0
        var allBodyFaintOrGray = true
        var singleBodyFg: Int? = null
        var uniformNonDefaultFg = true
        val sampleText = StringBuilder(64)

        for (r in firstRow until bottomBorder) {
            val base = r * cols
            for (c in contentStart until cols) {
                val idx = base + c
                val cp = snapshot.codepoints[idx]
                if (cp <= 32) continue
                totalNonSpace++
                if (sampleText.length < 48 && cp <= 0xFFFF) sampleText.append(cp.toChar())

                val flags = snapshot.flags[idx].toInt() and 0xFF
                val isCursorCell = (snapshot.cursorVisible && snapshot.cursorY == r && snapshot.cursorX == c) ||
                    (r == firstRow && c == contentStart &&
                        ((flags and TerminalSnapshot.CELL_FLAG_INVERSE) != 0 || snapshot.bgArgb[idx] != defaultBg))
                if (isCursorCell) continue

                bodyNonSpace++
                val fg = snapshot.fgArgb[idx]
                val isFaint = (flags and TerminalSnapshot.CELL_FLAG_FAINT) != 0
                val isGrayPlaceholder = fg != defaultFg && isMutedGray(fg)
                if (!isFaint && !isGrayPlaceholder) {
                    allBodyFaintOrGray = false
                }
                if (fg == defaultFg) {
                    uniformNonDefaultFg = false
                } else if (singleBodyFg == null) {
                    singleBodyFg = fg
                } else if (singleBodyFg != fg) {
                    uniformNonDefaultFg = false
                }
            }
        }

        if (totalNonSpace == 0) return true
        // Short 1-3 char drafts (e.g. "a", "/m") are never placeholders.
        if (bodyNonSpace < 4) return false

        val sample = sampleText.toString().trimStart()
        val startsWithCommandTrigger = sample.startsWith("/") || sample.startsWith("@") || sample.startsWith("!")
        if (allBodyFaintOrGray && !startsWithCommandTrigger) return true
        if (uniformNonDefaultFg && !startsWithCommandTrigger && KNOWN_AGY_PLACEHOLDER.containsMatchIn(sample)) {
            return true
        }
        return false
    }

    private fun isMutedGray(argb: Int): Boolean {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        val spread = maxOf(r, g, b) - minOf(r, g, b)
        return spread <= 36
    }

    private fun findPiCursor(snapshot: TerminalSnapshot, startRow: Int, endRowExclusive: Int): Pair<Int, Int>? {
        val cols = snapshot.cols
        if (snapshot.cursorVisible && snapshot.cursorY in startRow until endRowExclusive &&
            snapshot.cursorX in 0 until cols
        ) {
            return snapshot.cursorY to snapshot.cursorX
        }
        for (r in startRow until endRowExclusive) {
            val base = r * cols
            for (c in 0 until cols) {
                val flags = snapshot.flags[base + c].toInt() and 0xFF
                if ((flags and TerminalSnapshot.CELL_FLAG_INVERSE) != 0) {
                    return r to c
                }
            }
        }
        return null
    }

    private fun findAntigravityCursor(
        snapshot: TerminalSnapshot,
        startRow: Int,
        endRowExclusive: Int,
        contentStart: Int,
    ): Pair<Int, Int>? {
        val cols = snapshot.cols
        if (snapshot.cursorVisible && snapshot.cursorY in startRow until endRowExclusive &&
            snapshot.cursorX in contentStart until cols
        ) {
            return snapshot.cursorY to (snapshot.cursorX - contentStart)
        }
        for (r in startRow until endRowExclusive) {
            val base = r * cols
            for (c in contentStart until cols) {
                val flags = snapshot.flags[base + c].toInt() and 0xFF
                if ((flags and TerminalSnapshot.CELL_FLAG_INVERSE) != 0) {
                    return r to (c - contentStart)
                }
            }
        }
        return null
    }

    private fun collectBorderRows(rowTexts: Array<String>, cols: Int, allowScrollBorder: Boolean): List<Int> {
        val out = ArrayList<Int>(6)
        for (r in rowTexts.indices) {
            if (isEditorBorderRow(rowTexts[r], cols, allowScrollBorder)) {
                out += r
            }
        }
        return out
    }

    private fun isEditorBorderRow(text: String, cols: Int, allowScrollBorder: Boolean): Boolean {
        val lastNonSpace = text.indexOfLast { it != ' ' }
        if (lastNonSpace < 0) return false
        val lastCh = text[lastNonSpace]
        if (lastCh == '│' || lastCh == '┃') return false

        var ruleChars = 0
        for (i in text.indices) {
            val ch = text[i]
            if (ch == '─' || ch == '━' || ch == '═' || ch == '╌' || ch == '┄') ruleChars++
        }
        if (ruleChars >= max(8, (cols * 2) / 3)) return true
        if (allowScrollBorder && PI_SCROLL_BORDER.matches(text.trim())) return true
        return false
    }

    private fun hasRightEdgeScrollbar(text: String, cols: Int): Boolean {
        if (cols <= 0 || text.length < cols) return false
        val last = text[cols - 1]
        return last == '│' || last == '┃'
    }

    private fun rowString(snapshot: TerminalSnapshot, row: Int): String {
        val cols = snapshot.cols
        val start = row * cols
        val chars = CharArray(cols)
        for (c in 0 until cols) {
            val cp = snapshot.codepoints[start + c]
            chars[c] = if (cp in 32..0xFFFF) cp.toChar() else ' '
        }
        return String(chars)
    }

    /**
     * Reconstructs logical text from wrapped visual editor lines:
     * - Hard character wrap (line fills full [layoutWidth]) joins directly (`""`).
     * - Soft word wrap (next line's first word would not fit after space on previous line) joins with `" "`.
     * - Explicit newline (next line's first word would have fit on previous line, or blank line) joins with `"\n"`.
     * - Preserves trailing spaces up to the cursor position on the cursor's line (e.g. `"fix the "`).
     */
    internal fun reconstructWrappedLines(
        rawLines: List<String>,
        layoutWidth: Int,
        cursorLineIdx: Int?,
        cursorCol: Int?,
    ): String {
        if (rawLines.isEmpty()) return ""
        val trimmed = rawLines.map { it.trimEnd() }.toMutableList()

        // Drop trailing blank padding rows below the last non-empty row, keeping an intentional
        // trailing blank row only when the cursor sits on it below non-empty content.
        var lastNonBlank = trimmed.indexOfLast { it.isNotEmpty() }
        if (lastNonBlank < 0) return ""
        val keepCursorBlank = cursorLineIdx != null && cursorLineIdx > lastNonBlank && cursorLineIdx < trimmed.size
        val endIdx = if (keepCursorBlank) cursorLineIdx else lastNonBlank

        // Preserve trailing spaces before the cursor on the last kept line (e.g. user typed "hello ").
        if (cursorLineIdx != null && cursorLineIdx == endIdx && cursorCol != null && cursorCol > trimmed[endIdx].length) {
            val raw = rawLines[endIdx]
            val capped = min(cursorCol, raw.length)
            if (capped > trimmed[endIdx].length) {
                trimmed[endIdx] = raw.substring(0, capped)
            }
        }

        val sb = StringBuilder()
        sb.append(trimmed[0])
        for (i in 0 until endIdx) {
            val prev = trimmed[i]
            val next = trimmed[i + 1]
            if (prev.isEmpty() || next.isEmpty()) {
                sb.append('\n')
                sb.append(next)
                continue
            }
            val nextFirstWordLen = firstWordLength(next)
            val trailingSpaceAfterFirstWord = if (nextFirstWordLen < next.length) 1 else 0
            val lastTokenLen = prev.length - (prev.lastIndexOf(' ') + 1)
            val isHardWrap = prev.length >= layoutWidth && (!prev.contains(' ') || lastTokenLen >= max(8, layoutWidth / 2))
            val nextStartsWithSpace = next.first().isWhitespace()
            when {
                isHardWrap && !nextStartsWithSpace -> {
                    // Hard character wrap across the right margin (e.g. long URL/path/token).
                    sb.append(next)
                }
                !nextStartsWithSpace && prev.length + 1 + nextFirstWordLen + trailingSpaceAfterFirstWord > layoutWidth -> {
                    // Soft word wrap: next word (plus its following space when more words follow)
                    // couldn't have fit on the previous visual line without backtracking.
                    sb.append(' ')
                    sb.append(next)
                }
                else -> {
                    sb.append('\n')
                    sb.append(next)
                }
            }
        }
        return sb.toString()
    }

    private fun firstWordLength(s: String): Int {
        var i = 0
        while (i < s.length && !s[i].isWhitespace()) i++
        return i
    }
}

/**
 * Coordinates one-way draft sync (remote terminal input box → Rhubarb message box) and
 * override-on-send / override-on-clear semantics without fighting local edits on the phone.
 */
internal class TerminalDraftSyncState {
    /** Latest non-null draft observed in the remote terminal's editor box. */
    var lastRemoteDraft: TerminalDraft? = null
        private set

    /** The remote draft text that was last adopted into Rhubarb's message box. */
    var lastSyncedText: String = ""
        private set

    /** True once the user has modified Rhubarb's message box relative to [lastSyncedText]. */
    var localDirty: Boolean = false
        private set

    /**
     * True when the user intentionally cleared a synced non-empty remote draft to empty in Rhubarb
     * and the remote terminal's input box has not been cleared yet.
     */
    var pendingRemoteClear: Boolean = false
        private set

    /** Uptime ms before which remote snapshots are ignored (prevents echo while pasting/submitting). */
    private var suppressUntilMs: Long = 0L

    fun isSuppressed(nowMs: Long): Boolean = nowMs < suppressUntilMs

    /**
     * Called when a new [TerminalDraft] is read from the terminal screen.
     * Returns the text Rhubarb's message box should be updated to, or `null` to leave it unchanged.
     */
    fun onRemoteDraft(draft: TerminalDraft?, currentLocalText: String, nowMs: Long): String? {
        if (draft == null) return null
        if (nowMs < suppressUntilMs) return null

        val prevRemoteText = lastRemoteDraft?.text
        lastRemoteDraft = draft

        // Never auto-populate or claim full sync for a truncated/overflowing remote draft.
        if (draft.truncated) return null

        // Remote editor became empty on its own (e.g. submitted or cleared on computer).
        if (draft.text.isEmpty()) {
            pendingRemoteClear = false
            if (!localDirty && currentLocalText == lastSyncedText && currentLocalText.isNotEmpty()) {
                lastSyncedText = ""
                return ""
            }
            if (currentLocalText.isEmpty()) {
                lastSyncedText = ""
                localDirty = false
            }
            return null
        }

        // Remote matches what's already in Rhubarb's message box.
        if (currentLocalText == draft.text) {
            lastSyncedText = draft.text
            localDirty = false
            pendingRemoteClear = false
            return null
        }

        // Sync into Rhubarb's box when:
        // 1) User hasn't edited locally (`!localDirty`), OR
        // 2) User's local box is empty, they didn't just intentionally clear this remote draft,
        //    and the remote draft is new/changed (e.g. typed on computer while phone box was empty).
        val remoteChanged = draft.text != prevRemoteText && draft.text != lastSyncedText
        val shouldSync = !localDirty || (currentLocalText.isEmpty() && !pendingRemoteClear && remoteChanged)
        if (shouldSync) {
            lastSyncedText = draft.text
            localDirty = false
            pendingRemoteClear = false
            return draft.text
        }
        return null
    }

    /** Called whenever the user edits Rhubarb's Compose TextField (or dictation / prefill inserts text). */
    fun onLocalEdit(newLocalText: String) {
        if (newLocalText == lastSyncedText) {
            localDirty = false
            pendingRemoteClear = false
        } else {
            localDirty = true
            val remoteHasText = lastRemoteDraft?.let { !it.truncated && it.text.isNotEmpty() } == true
            pendingRemoteClear = newLocalText.isEmpty() && remoteHasText
        }
    }

    /**
     * How many visual lines to clear in the remote editor before overriding, or `0` if the remote
     * editor is already empty or truncated (never silently wipe hidden off-screen lines).
     */
    fun remoteLinesToClearForOverride(latestDraft: TerminalDraft? = lastRemoteDraft): Int {
        val d = latestDraft ?: return 0
        if (d.text.isEmpty() || d.truncated) return 0
        return d.visualLineCount.coerceAtLeast(1)
    }

    /** Called right before sending / overriding / clearing the remote editor. */
    fun onOutgoingOverrideStarted(nowMs: Long, suppressMs: Long = 1200L) {
        suppressUntilMs = maxOf(suppressUntilMs, nowMs + suppressMs)
        lastSyncedText = ""
        localDirty = false
        pendingRemoteClear = false
        lastRemoteDraft = lastRemoteDraft?.copy(text = "", visualLineCount = 1, truncated = false)
    }

    /** Extend suppression slightly after the final Enter/clear write completes on the wire. */
    fun onOutgoingOverrideFinished(nowMs: Long, settleMs: Long = 450L) {
        suppressUntilMs = maxOf(suppressUntilMs, nowMs + settleMs)
    }

    companion object {
        /**
         * Safe multiline editor clear sequence for Pi and Antigravity:
         * 1) Clears the current line first (also dismisses slash autocomplete before moving down).
         * 2) Moves to the bottom visual line via `Down` (never triggers Up prompt history).
         * 3) Wipes every line bottom-to-top using `Ctrl+E`, `Ctrl+U`, `Ctrl+K`, `Backspace`.
         * Never sends `Ctrl+C` (exits Antigravity / interrupts working agent) or `Esc` (cancels agent).
         */
        fun buildClearEditorSequence(visualLineCount: Int): String {
            val steps = (visualLineCount.coerceAtLeast(1) + 2).coerceIn(3, 18)
            val sb = StringBuilder(steps * 7 + 3)
            sb.append("\u0005\u0015\u000b")
            repeat(steps) { sb.append("\u001b[B") }
            repeat(steps) { sb.append("\u0005\u0015\u000b\u007f") }
            return sb.toString()
        }
    }
}
