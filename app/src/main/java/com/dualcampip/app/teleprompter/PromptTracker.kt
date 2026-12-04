package com.dualcampip.app.teleprompter

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Where the reader currently is, and how sure the tracker is about the last hop. */
data class PromptMatch(
    val cursor: Int,
    val score: Float,
    val matchedTokens: Int,
    val advanced: Boolean,
)

/**
 * Follows a script from speech recognition results.
 *
 * Recognition returns partial sentences that grow while the speaker talks, may drop a
 * character, and may repeat the previous sentence. The tracker therefore aligns the heard
 * text against a window around the current position, scores the alignment with an F1-like
 * ratio, and only moves forward when enough tokens line up. It never moves backwards:
 * a wrong recognition result must not yank the script away from the reader.
 *
 * This class is deliberately free of Android types so the alignment rules can be tested
 * as plain JVM unit tests.
 */
class PromptTracker(script: String) {
    private val tokens: List<String> = ScriptTokenizer.words(script)

    var cursor: Int = 0
        private set

    var lastScore: Float = 0f
        private set

    val tokenCount: Int
        get() = tokens.size

    val finished: Boolean
        get() = cursor >= tokens.size

    fun update(heardText: String): PromptMatch {
        val heard = ScriptTokenizer.words(heardText)
        if (heard.isEmpty() || tokens.isEmpty()) {
            return PromptMatch(cursor, lastScore, 0, false)
        }

        val from = max(0, cursor - BACKTRACK)
        val to = min(tokens.size, cursor + LOOKAHEAD + heard.size)
        if (from >= to) {
            return PromptMatch(cursor, lastScore, 0, false)
        }

        val window = tokens.subList(from, to)
        val minRelativeEnd = cursor - from + 1
        val candidate = bestAlignment(
            window = window,
            heard = heard,
            minRelativeEnd = minRelativeEnd,
            minMatched = minMatchedFor(heard.size),
        ) ?: return PromptMatch(cursor, lastScore, 0, false)

        val end = from + candidate.end
        lastScore = candidate.score
        if (end <= cursor) {
            return PromptMatch(cursor, candidate.score, candidate.matched, false)
        }

        // A burst of recognition must not teleport the view to the end of the script.
        cursor = min(end, cursor + MAX_STEP)
        return PromptMatch(cursor, candidate.score, candidate.matched, true)
    }

    fun seekTo(tokenIndex: Int) {
        cursor = tokenIndex.coerceIn(0, tokens.size)
        lastScore = 0f
    }

    fun step(delta: Int) = seekTo(cursor + delta)

    fun reset() = seekTo(0)

    private fun minMatchedFor(heardSize: Int): Int {
        val remaining = tokens.size - cursor
        if (remaining <= 2) return 1
        return min(3, max(2, heardSize))
    }

    /**
     * Longest-common-subsequence alignment of the script window against the heard words.
     * The score is 2 * matched / (scriptSpan + heardLength), so both missed words and
     * words that are not in the script pull the result down.
     */
    private fun bestAlignment(
        window: List<String>,
        heard: List<String>,
        minRelativeEnd: Int,
        minMatched: Int,
    ): Candidate? {
        val n = window.size
        val m = heard.size
        if (n == 0 || m == 0) return null

        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in 1..n) {
            for (j in 1..m) {
                dp[i][j] = if (window[i - 1] == heard[j - 1]) {
                    dp[i - 1][j - 1] + 1
                } else {
                    max(dp[i - 1][j], dp[i][j - 1])
                }
            }
        }

        var best: Candidate? = null
        // Recognition usually ends on the last word, but a trailing filler can be dropped.
        val lastHeardIndex = max(1, m - 2)
        for (i in minRelativeEnd..n) {
            for (j in lastHeardIndex..m) {
                val matched = dp[i][j]
                if (matched < minMatched) continue

                var x = i
                var y = j
                var start = i
                var matchedEnd = -1
                while (x > 0 && y > 0) {
                    when {
                        window[x - 1] == heard[y - 1] -> {
                            if (matchedEnd < 0) matchedEnd = x
                            x -= 1
                            y -= 1
                            start = x
                        }
                        dp[x - 1][y] >= dp[x][y - 1] -> x -= 1
                        else -> y -= 1
                    }
                }
                if (matchedEnd <= 0) continue
                val span = matchedEnd - start
                if (span <= 0) continue
                val score = (2f * matched) / (span + j).toFloat()
                if (score < MIN_SCORE) continue

                val candidate = Candidate(end = matchedEnd, score = score, matched = matched)
                if (best == null ||
                    score > best.score + SCORE_EPSILON ||
                    (abs(score - best.score) <= SCORE_EPSILON && matchedEnd > best.end)
                ) {
                    best = candidate
                }
            }
        }
        return best
    }

    private data class Candidate(val end: Int, val score: Float, val matched: Int)

    private companion object {
        /** How far behind the cursor to look, so a repeated partial can still align. */
        const val BACKTRACK = 12

        /** How far ahead a single result is allowed to look for a match. */
        const val LOOKAHEAD = 64

        /** Maximum tokens the cursor may move from one recognition result. */
        const val MAX_STEP = 16

        /** Below this the alignment is treated as noise and the view stays put. */
        const val MIN_SCORE = 0.58f

        const val SCORE_EPSILON = 0.0005f
    }
}
