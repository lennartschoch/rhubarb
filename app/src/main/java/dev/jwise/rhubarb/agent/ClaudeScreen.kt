package dev.jwise.rhubarb.agent

/*
 * Reading Claude Code's screen. The rules (a menu counts only while it's live, answers are checked
 * against a fresh read before a key is pressed, Claude ignores digits for its first ~600 ms) follow
 * chompy by Jeff Arese (https://github.com/jeffarese/chompy, Apache License 2.0). This is a smaller
 * reader of plain screen text written for Rhubarb; see NOTICE.
 */

/** One option of a numbered menu Claude Code shows, such as a permission prompt's "1. Yes". */
data class MenuOption(val number: Int, val label: String, val detail: String?, val selected: Boolean) {
    /** Options that hand the terminal over for typing instead of answering: not offered as buttons. */
    val needsTyping: Boolean
        get() = TYPING.any { label.contains(it, ignoreCase = true) }

    private companion object {
        // "No, and tell Claude/Codex what to do differently" declines at once, so it stays a button.
        val TYPING = listOf("Type something", "Chat about this", "Type here", "Write-in")
    }
}

/** A live menu at the bottom of the screen, with the question above it. */
data class MenuPrompt(
    val question: String?,
    val context: List<String>,
    val options: List<MenuOption>,
    /** True when pressing the option's digit (`1`..`9`) selects it; false when ↑/↓ + Enter is needed. */
    val numbered: Boolean = true,
) {
    /** A permission prompt (run this, edit that) rather than one of the agent's own questions. */
    val permission: Boolean
        get() = question?.startsWith("Do you want", ignoreCase = true) == true ||
            question?.startsWith("Do you trust", ignoreCase = true) == true ||
            question?.startsWith("Trust ", ignoreCase = true) == true ||
            question?.startsWith("Run this", ignoreCase = true) == true ||
            question?.startsWith("Allow ", ignoreCase = true) == true ||
            options.firstOrNull()?.label?.startsWith("Yes") == true ||
            options.firstOrNull()?.label?.startsWith("Allow", ignoreCase = true) == true ||
            options.firstOrNull()?.label?.startsWith("Trust", ignoreCase = true) == true

    /** The options one press answers, in order. */
    val answers: List<MenuOption> get() = options.filterNot { it.needsTyping }

    /** Target command / file / path summary for permission prompts. */
    val permissionSummary: String?
        get() {
            if (!permission) return null
            val reqIdx = context.indexOfFirst { it.equals("Requesting permission for:", ignoreCase = true) }
            return when {
                reqIdx >= 0 && reqIdx + 1 < context.size -> context.drop(reqIdx + 1).joinToString(" ")
                else -> context.firstOrNull { it.startsWith("$ ") } ?: context.lastOrNull()
            }
        }

    /** The same question with the same options: safe to answer what was read earlier. */
    fun sameAs(o: MenuPrompt) =
        numbered == o.numbered &&
            question == o.question &&
            options.map { it.number to it.label } == o.options.map { it.number to it.label }

    /** Matches when [o] came from the sidecar (e.g. ask_question without "Question 1/1:" or "Write-in..."). */
    fun matchesSidecar(o: MenuPrompt): Boolean {
        if (sameAs(o)) return true
        if (answers.map { it.number to it.label } != o.answers.map { it.number to it.label }) return false
        val q = question?.trim() ?: return false
        val oq = o.question?.trim() ?: return false
        return q.equals(oq, ignoreCase = true) || q.contains(oq, ignoreCase = true)
    }
}

/** What the bottom of an agent pane shows. */
data class ClaudeScreen(
    val prompt: MenuPrompt? = null,
    /** The permission mode: "default", "auto", "plan", "accept edits", "manual"… Null if not shown. */
    val mode: String? = null,
    /** The effort / thinking level if the screen says it ("high", "low", "off"), else null. */
    val effort: String? = null,
    /** The agent is working and Esc would interrupt it. */
    val working: Boolean = false,
    /** The model (and effort) the agent's footer shows, for agents other than Claude Code. */
    val model: String? = null,
    /** Optional provider name shown in the footer (e.g. Pi's "(inference-server) osmos35b"). */
    val provider: String? = null,
    /** Optional context usage summary from the footer (e.g. Pi's "12.4%/1.0M"). */
    val contextUsage: String? = null,
)

object ClaudeScreenReader {
    // "❯ 1. Yes", "  2. No", "│ ❯ 3. Maybe │"; the number is 1-9.
    private val OPTION = Regex("""^(\s*)(❯|›|>)?(\s*)([1-9])\.\s+(.*\S)\s*$""")
    private val CHECKBOX = Regex("""^(\[[ xX✔]]|[☐☒✔])\s""")
    private val MODE = Regex("""(?:⏸|⏵⏵|⏵)\s*([a-z][a-z ]*?)(?: mode)? on\b""")
    private val EFFORT = Regex("""(?:thinking with (\w+) effort|[●◐◑◒◓◔◕○]\s*(\w+)\s*·\s*/effort|@(low|medium|high|xhigh|max)\b)""")
    val EFFORT_LEVELS = listOf("low", "medium", "high", "xhigh", "max")
    private val SPINNER = Regex("""^[·✢✳✶✻✽*]\s+\S.*…""")

    /** [lines]: the screen's last rows, top to bottom (more history above is fine). */
    fun read(lines: List<String>): ClaudeScreen {
        val rows = lines.map { stripBox(it.trimEnd()) }.dropLastWhile { it.isBlank() }
        val bottom = rows.takeLast(4)
        val mode = bottom.firstNotNullOfOrNull { MODE.find(it)?.groupValues?.get(1)?.trim() }
            ?: if (bottom.any { it.contains("? for shortcuts") }) "default" else null
        val effort = rows.takeLast(12).asReversed().firstNotNullOfOrNull { l ->
            EFFORT.find(l)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.lowercase()?.takeIf { it in EFFORT_LEVELS }
        }
        val working = bottom.any { it.contains("esc to interrupt", ignoreCase = true) } ||
            rows.takeLast(8).any { SPINNER.containsMatchIn(it.trim()) }
        return ClaudeScreen(readMenu(rows), mode, effort, working)
    }

    /** "│ text │" (an older boxed prompt) -> " text". */
    private fun stripBox(l: String): String {
        val t = l.trimEnd()
        return if (t.startsWith("│") && t.endsWith("│") && t.length >= 2) " " + t.substring(1, t.length - 1).trimEnd() else t
    }

    private fun isRule(l: String): Boolean {
        val t = l.trim()
        return t.length >= 8 && (t.startsWith("──") || t.startsWith("╌╌") || t.startsWith("╭") || t.startsWith("╰"))
    }

    private fun indent(l: String) = l.length - l.trimStart().length

    /** A live menu at the bottom of [lines] (Claude Code, Antigravity, Codex, Pi), or null. */
    fun readMenuOf(lines: List<String>): MenuPrompt? = readMenu(lines.map { stripBox(it.trimEnd()) }.dropLastWhile { it.isBlank() })

    private val TAIL_HINT = Regex("(?i)esc|enter|to select|to navigate|navigate|confirm|cancel|amend|skip")
    private val UNNUMBERED_NAV_HINT = Regex("(?i)(?:↑/↓|↑↓)\\s*navigate|navigate.*(?:confirm|select|save)|enter\\s+(?:confirm|select|save)")
    private val UNNUMBERED_SELECTED = Regex("""^(\s*)(❯|›|>|→)(\s+)(\S.*)$""")
    private val FOOTER_NOISE = Regex("(?i)^(?:\\?\\s*for shortcuts|esc to (?:cancel|interrupt))|(?:accept-edits|plan|auto)\\s*·\\s*\\S")
    private val ASKS = Regex("^(Do you|Would you|Allow|Should|Which|What|Proceed|Continue|Are you|Run this|Trust |Question\\s+\\d+)", RegexOption.IGNORE_CASE)

    private fun readMenu(rows: List<String>): MenuPrompt? =
        readNumberedMenu(rows) ?: readUnnumberedMenu(rows)

    /**
     * Checks whether [startIdx] (a flush-left / unindented wrapped continuation line, as Antigravity
     * emits on narrow terminals) is directly preceded within a few non-blank, non-rule lines by an
     * option numbered [wantNumber].
     */
    private fun hasOptionAbove(rows: List<String>, startIdx: Int, wantNumber: Int): Boolean {
        var j = startIdx - 1
        var seen = 0
        while (j >= 0 && seen < 6) {
            val r = rows[j]
            if (r.isBlank() || isRule(r)) return false
            val m = OPTION.matchEntire(r)
            if (m != null) return m.groupValues[4].toInt() == wantNumber
            seen++
            j--
        }
        return false
    }

    private fun joinWrapped(head: String, wrapped: List<String>): String {
        if (wrapped.isEmpty()) return head
        return (listOf(head) + wrapped).joinToString(" ")
    }

    private fun readNumberedMenu(rows: List<String>): MenuPrompt? {
        var i = rows.lastIndex
        // Below a live menu there's at most a few lines of key hints ("Esc to cancel · Tab to amend",
        // Antigravity's "↑/↓ Navigate · tab Amend" + status bar) plus any wrapped tail of the last option.
        val tailRows = ArrayList<Pair<Int, String>>()
        var nonBlankTail = 0
        while (i >= 0 && OPTION.matchEntire(rows[i]) == null) {
            if (isRule(rows[i])) return null // Don't cross a divider (e.g. preview box + "Chat about this")
            tailRows.add(0, i to rows[i])
            if (rows[i].isNotBlank() && ++nonBlankTail > 6) return null
            i--
        }
        if (i < 0) return null

        // Split tail rows into: optional wrapped continuation lines attached directly to the bottom-most
        // option (before the first blank line or hint/footer line) and the trailing hint/footer lines.
        val lastWrapped = ArrayList<String>()
        val hintText = StringBuilder()
        var inHints = false
        for ((_, row) in tailRows) {
            if (row.isBlank()) {
                inHints = true
                continue
            }
            val t = row.trim()
            if (!inHints && !TAIL_HINT.containsMatchIn(t) && !FOOTER_NOISE.containsMatchIn(t) && lastWrapped.size < 3) {
                lastWrapped += t
            } else {
                inHints = true
                hintText.append(t).append(' ')
            }
        }
        if (hintText.isNotEmpty() && !TAIL_HINT.containsMatchIn(hintText)) return null

        // Options, bottom up. Indented lines under an option are its description (Claude Code);
        // flush-left wrapped lines right below option N-1 are its wrapped label (Antigravity CLI).
        val opts = ArrayList<MenuOption>()
        val detail = ArrayList<String>()
        val wrapped = ArrayList<String>(lastWrapped)
        var numberCol = -1
        while (i >= 0) {
            val r = rows[i]
            val m = OPTION.matchEntire(r)
            if (m != null) {
                val col = m.groupValues[1].length + m.groupValues[2].length + m.groupValues[3].length
                val rawLabel = m.groupValues[5]
                if (CHECKBOX.containsMatchIn(rawLabel)) return null // multi-select: needs the terminal
                val label = joinWrapped(rawLabel, wrapped)
                opts.add(0, MenuOption(m.groupValues[4].toInt(), label, detail.joinToString(" ").ifBlank { null }, m.groupValues[2].isNotEmpty()))
                detail.clear(); wrapped.clear(); numberCol = col; i--; continue
            }
            if (r.isBlank() || isRule(r)) {
                // A blank or rule line inside the menu (before "Chat about this"): keep going only if
                // an option with the next lower number is right above.
                var j = i - 1
                while (j >= 0 && (rows[j].isBlank() || isRule(rows[j]))) j--
                val above = if (j >= 0) OPTION.matchEntire(rows[j]) else null
                val next = opts.firstOrNull()?.number
                if (above != null && next != null && above.groupValues[4].toInt() == next - 1) { i = j; continue }
                break
            }
            if (numberCol >= 0 && indent(r) > numberCol) { detail.add(0, r.trim()); i--; continue }
            val nextNum = opts.firstOrNull()?.number
            if (nextNum != null && nextNum > 1 && hasOptionAbove(rows, i, nextNum - 1)) {
                wrapped.add(0, r.trim())
                i--
                continue
            }
            break
        }
        if (opts.size < 2) return null
        if (opts.map { it.number } != (1..opts.size).toList()) return null
        if (opts.count { it.selected } != 1) return null

        val (question, ctx) = extractQuestionAndContext(rows, i)
        return MenuPrompt(question, ctx, opts, numbered = true)
    }

    /**
     * Unnumbered cursor-selected menus such as Antigravity's "Trust this folder?" prompt or Pi's
     * "Trust project folder?" / extension selector prompts:
     * ```
     * → Trust
     *   Do not trust
     * ↑↓ navigate  enter select  escape/ctrl+c cancel
     * ```
     * Requires an explicit interactive navigation hint in the tail so ordinary terminal lines
     * beginning with `>` or `→` never match.
     */
    private fun readUnnumberedMenu(rows: List<String>): MenuPrompt? {
        var i = rows.lastIndex
        var hintIdx = -1
        var seen = 0
        var crossedRules = 0
        while (i >= 0 && seen < 6) {
            val r = rows[i]
            if (isRule(r)) {
                // Allow a single bottom border below the hint (e.g. Pi's DynamicBorder + 2 footer lines),
                // but stop if we cross a second border.
                if (++crossedRules > 1) return null
                i--
                continue
            }
            if (r.isNotBlank()) {
                seen++
                if (UNNUMBERED_NAV_HINT.containsMatchIn(r)) {
                    hintIdx = i
                    break
                }
            }
            i--
        }
        if (hintIdx < 0) return null

        i = hintIdx - 1
        while (i >= 0 && rows[i].isBlank()) i--
        if (i < 0) return null

        val rawOpts = ArrayList<Pair<Boolean, String>>()
        var labelCol = -1
        while (i >= 0 && rawOpts.size < 8) {
            val r = rows[i]
            if (r.isBlank() || isRule(r)) break
            if (FOOTER_NOISE.containsMatchIn(r.trim()) || UNNUMBERED_NAV_HINT.containsMatchIn(r.trim())) break
            val sm = UNNUMBERED_SELECTED.matchEntire(r)
            if (sm != null) {
                val col = sm.groupValues[1].length + sm.groupValues[2].length + sm.groupValues[3].length
                val label = sm.groupValues[4].trim()
                if (CHECKBOX.containsMatchIn(label)) return null
                if (labelCol >= 0 && kotlin.math.abs(col - labelCol) > 1) break
                labelCol = col
                rawOpts.add(0, true to label)
                i--
                continue
            }
            val ind = indent(r)
            if (ind >= 2 && (labelCol < 0 || kotlin.math.abs(ind - labelCol) <= 1)) {
                val label = r.trim()
                if (CHECKBOX.containsMatchIn(label)) return null
                if (labelCol < 0) labelCol = ind
                rawOpts.add(0, false to label)
                i--
                continue
            }
            break
        }
        if (rawOpts.size < 2) return null
        if (rawOpts.count { it.first } != 1) return null

        val opts = rawOpts.mapIndexed { idx, (selected, label) ->
            MenuOption(number = idx + 1, label = label, detail = null, selected = selected)
        }
        val (question, ctx) = extractQuestionAndContext(rows, i)
        return MenuPrompt(question, ctx, opts, numbered = false)
    }

    private fun extractQuestionAndContext(rows: List<String>, startIdx: Int): Pair<String?, List<String>> {
        // Everything above the options up to the rule over the prompt (or ~16 lines): a command, a file
        // name, a reason. The question is the line nearest the options that ends in "?" (Codex puts
        // the command between its question and the options); without one, the text right above.
        val above = ArrayList<String>()
        var i = startIdx
        var guard = 0
        while (i >= 0 && guard++ < 16) {
            val r = rows[i]
            if (isRule(r) && r.trim().startsWith("──")) break
            if (!isRule(r)) above.add(0, r.trim())
            i--
        }
        val qi = above.indexOfLast { it.endsWith("?") && ASKS.containsMatchIn(it) }.takeIf { it >= 0 }
            ?: above.indexOfLast { it.endsWith("?") }
        val question: String?
        val ctxLines: List<String>
        if (qi >= 0) {
            question = above[qi]
            ctxLines = above.filterIndexed { k, _ -> k != qi }
        } else {
            var k = above.lastIndex
            while (k >= 0 && above[k].isBlank()) k--
            val q = ArrayList<String>()
            while (k >= 0 && above[k].isNotBlank() && q.size < 3) { q.add(0, above[k]); k-- }
            question = q.joinToString(" ").ifBlank { null }
            ctxLines = above.subList(0, (k + 1).coerceAtLeast(0))
        }
        val ctx = ctxLines.filter { it.isNotBlank() && !it.startsWith("Tip:") }.map { it.removePrefix("☐ ").trim() }
        return question to ctx.takeLast(6)
    }
}
