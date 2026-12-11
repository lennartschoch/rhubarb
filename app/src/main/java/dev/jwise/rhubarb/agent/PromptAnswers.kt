package dev.jwise.rhubarb.agent

import android.os.SystemClock
import dev.jwise.rhubarb.rex.RexHub
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Reads and answers Claude Code's menus over the control connection, whether or not the pane is
 * open. An answer goes only to the prompt that was read: the screen is read again first and
 * nothing is pressed if the question or its options changed (after chompy's PanePrompts; see
 * NOTICE).
 */
object PromptAnswers {
    enum class Result { ANSWERED, UNCONFIRMED, CHANGED, UNREACHABLE, BUSY }

    /** Claude Code ignores digits typed in the first ~600 ms its menu shows. */
    private const val ARM_MS = 650L
    private const val CONFIRM_MS = 2_500L

    private val answering = ConcurrentHashMap.newKeySet<String>()
    /** When each pane's current menu was first seen, keyed by block and question. */
    private val firstSeen = ConcurrentHashMap<String, Long>()

    suspend fun read(h: RexHub, sid: String, blockId: String, profile: AgentProfile? = null): ClaudeScreen? = try {
        val lines = h.screenTail(sid, blockId)
        val screen = profile?.read?.invoke(lines) ?: ClaudeScreenReader.read(lines)
        screen.also { s ->
            s.prompt?.let { firstSeen.putIfAbsent(blockId + "\u0000" + it.question, SystemClock.elapsedRealtime()) }
        }
    } catch (e: Exception) { null }

    /** Read until a menu shows (an agent may report "blocked" just before drawing it), up to [timeoutMs]. */
    suspend fun awaitPrompt(h: RexHub, sid: String, blockId: String, timeoutMs: Long = 4_000, profile: AgentProfile? = null): MenuPrompt? =
        withTimeoutOrNull(timeoutMs) {
            while (true) {
                read(h, sid, blockId, profile)?.prompt?.let { return@withTimeoutOrNull it }
                delay(500)
            }
            @Suppress("UNREACHABLE_CODE") null
        }

    /** Press option [number] of [asked], if the pane still shows that same menu. */
    suspend fun answer(
        h: RexHub,
        sid: String,
        blockId: String,
        asked: MenuPrompt,
        number: Int,
        profile: AgentProfile? = null,
    ): Result {
        if (!answering.add(blockId)) return Result.BUSY
        try {
            val now = read(h, sid, blockId, profile) ?: return Result.UNREACHABLE
            val cur = now.prompt?.takeIf { it.matchesSidecar(asked) } ?: return Result.CHANGED
            if (cur.answers.none { it.number == number }) return Result.CHANGED
            val seen = firstSeen[blockId + "\u0000" + cur.question] ?: SystemClock.elapsedRealtime()
            val armMs = if (profile == null || profile === AgentProfiles.claude) ARM_MS else 150L
            val wait = seen + armMs - SystemClock.elapsedRealtime()
            if (wait > 0) delay(wait)
            try {
                if (cur.numbered) {
                    h.write(sid, blockId, number.toString())
                } else {
                    val curIdx = cur.options.indexOfFirst { it.selected }.coerceAtLeast(0)
                    val targetIdx = cur.options.indexOfFirst { it.number == number }
                    if (targetIdx < 0) return Result.CHANGED
                    val delta = targetIdx - curIdx
                    val arrow = if (delta >= 0) "\u001b[B" else "\u001b[A"
                    repeat(kotlin.math.abs(delta)) {
                        h.write(sid, blockId, arrow)
                        delay(45)
                    }
                    h.write(sid, blockId, "\r")
                }
            } catch (e: Exception) { return Result.UNREACHABLE }
            val gone = withTimeoutOrNull(CONFIRM_MS) {
                do { delay(350); val after = read(h, sid, blockId, profile) } while (after == null || after.prompt?.sameAs(cur) == true)
                true
            }
            if (gone == true) firstSeen.remove(blockId + "\u0000" + cur.question)
            return if (gone == true) Result.ANSWERED else Result.UNCONFIRMED
        } finally { answering.remove(blockId) }
    }
}
