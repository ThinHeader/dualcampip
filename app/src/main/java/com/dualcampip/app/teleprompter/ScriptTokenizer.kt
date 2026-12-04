package com.dualcampip.app.teleprompter

import java.util.Locale

/** A word-sized unit of the script, with its exact character range in the original text. */
data class ScriptToken(
    val text: String,
    val start: Int,
    val end: Int,
)

/**
 * Splits a script into units that speech recognition can be compared against.
 *
 * Chinese has no spaces, so every Han character is its own token. Latin words and
 * numbers stay together and are lower-cased. Punctuation and whitespace are separators,
 * which keeps a spoken sentence aligned with a script that has commas, quotes or
 * line breaks in it.
 */
object ScriptTokenizer {
    fun tokenize(raw: String): List<ScriptToken> {
        val tokens = ArrayList<ScriptToken>()
        var i = 0
        while (i < raw.length) {
            val codePoint = raw.codePointAt(i)
            val width = Character.charCount(codePoint)
            when {
                Character.isWhitespace(codePoint) -> i += width

                isHan(codePoint) -> {
                    tokens += ScriptToken(raw.substring(i, i + width), i, i + width)
                    i += width
                }

                Character.isLetterOrDigit(codePoint) -> {
                    val start = i
                    while (i < raw.length) {
                        val next = raw.codePointAt(i)
                        if (isHan(next) || !Character.isLetterOrDigit(next)) break
                        i += Character.charCount(next)
                    }
                    tokens += ScriptToken(raw.substring(start, i).lowercase(Locale.ROOT), start, i)
                }

                else -> i += width
            }
        }
        return tokens
    }

    fun words(raw: String): List<String> = tokenize(raw).map { it.text }

    private fun isHan(codePoint: Int): Boolean =
        Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN
}
