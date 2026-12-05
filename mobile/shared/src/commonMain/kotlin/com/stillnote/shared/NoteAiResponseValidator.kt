package com.stillnote.shared

/** Why a local model response was not offered to the user. */
enum class NoteAiRejection {
    EMPTY,
    TOO_LONG,
    /** Proofreading produced the same text; nothing to review. */
    NO_CHANGE,
    /** Output length is implausible for the operation (answering instead of correcting, dropped content). */
    LENGTH_MISMATCH,
    /** Proofreading altered numbers, URLs or emoji that must be preserved verbatim. */
    PROTECTED_CHANGED,
    /** A summary mentions numbers that do not appear in the original. */
    UNSUPPORTED_FACT,
}

sealed interface NoteAiValidation {
    data class Accepted(val text: String) : NoteAiValidation
    data class Rejected(val reason: NoteAiRejection) : NoteAiValidation
}

/**
 * Deterministic, offline checks on on-device model output before it can be shown for review.
 * Conservative by design: a rejected response is discarded and the original is never touched.
 * These checks cannot prove a summary is faithful; the user still reviews before anything is applied.
 */
object NoteAiResponseValidator {
    const val MAX_OUTPUT = 32_000

    fun validate(operation: NoteAiOperation, input: String, raw: String): NoteAiValidation {
        if (raw.length > MAX_OUTPUT) return reject(NoteAiRejection.TOO_LONG)
        val core = normalize(input, raw)
        if (core.isBlank()) return reject(NoteAiRejection.EMPTY)
        val inputCore = input.trim()
        return when (operation) {
            NoteAiOperation.PROOFREAD -> {
                if (lf(core) == lf(inputCore)) return reject(NoteAiRejection.NO_CHANGE)
                if (core.length > inputCore.length + maxOf(10, inputCore.length / 2) ||
                    (inputCore.length >= 20 && core.length * 2 < inputCore.length)
                ) return reject(NoteAiRejection.LENGTH_MISMATCH)
                if (protectedTokens(core) != protectedTokens(inputCore)) {
                    return reject(NoteAiRejection.PROTECTED_CHANGED)
                }
                // Keep the selection's surrounding whitespace so replacement does not merge lines.
                val leading = input.takeWhile { it.isWhitespace() }
                val trailing = input.takeLastWhile { it.isWhitespace() }
                NoteAiValidation.Accepted(leading + matchLineEndings(inputCore, core) + trailing)
            }
            NoteAiOperation.SUMMARIZE -> {
                if (core.length > inputCore.length) return reject(NoteAiRejection.LENGTH_MISMATCH)
                val known = numbers(inputCore).toSet()
                // Each digit group is checked on its own so "14:30" may become "14시 30분".
                if (numbers(core).any { it !in known && !spelledOut(it, inputCore) }) {
                    return reject(NoteAiRejection.UNSUPPORTED_FACT)
                }
                NoteAiValidation.Accepted(core)
            }
            NoteAiOperation.EXTRACT_TASKS -> NoteAiValidation.Accepted(core)
        }
    }

    private fun reject(reason: NoteAiRejection) = NoteAiValidation.Rejected(reason)

    private val fence = Regex("""^```[A-Za-z]*\s*\n([\s\S]*?)\n?```$""")
    private val label = Regex(
        """^(?:(?:교정|수정|맞춤법\s*교정)(?:된|한)?\s*(?:결과|문장|본|텍스트)?|요약(?:\s*결과)?|""" +
            """(?:revised|corrected|proofread)\s+text|summary)\s*[:：]\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val quotes = listOf("\"" to "\"", "“" to "”", "'" to "'", "‘" to "’", "「" to "」", "『" to "』")

    /** Strip wrappers some models add (code fences, a leading label, enclosing quotes) unless the input had them. */
    private fun normalize(input: String, raw: String): String {
        val source = input.trim()
        var text = raw.trim()
        if (!source.startsWith("```")) fence.matchEntire(text)?.let { text = it.groupValues[1].trim() }
        if (label.find(source)?.range?.first != 0) {
            label.find(text)?.takeIf { it.range.first == 0 }?.let { text = text.substring(it.range.last + 1).trim() }
        }
        val quoteChars = quotes.flatMap { listOf(it.first, it.second) }.toSet()
        val sourceWrapped = source.length >= 2 && source.take(1) in quoteChars && source.takeLast(1) in quoteChars
        for ((open, close) in quotes) {
            val wrapped = text.length >= 2 && text.startsWith(open) && text.endsWith(close)
            // Strip only a single enclosing pair: inner quotes mean the marks belong to the content.
            val inner = if (wrapped) text.substring(open.length, text.length - close.length) else ""
            if (wrapped && !sourceWrapped && inner.none { it.toString() in quoteChars }) {
                text = text.substring(open.length, text.length - close.length).trim()
                break
            }
        }
        return text
    }

    private fun lf(text: String) = text.replace("\r\n", "\n")

    /** Reuse the selection's own separators line by line; mixed LF/CRLF selections keep their mix. */
    private fun matchLineEndings(inputCore: String, text: String): String {
        val separators = Regex("\r\n|\n").findAll(inputCore).map { it.value }.toList()
        val lines = lf(text).split("\n")
        if (separators.isEmpty()) return lines.joinToString("\n")
        if (lines.size - 1 == separators.size) {
            return buildString {
                lines.forEachIndexed { i, line ->
                    if (i > 0) append(separators[i - 1])
                    append(line)
                }
            }
        }
        return lines.joinToString(if (separators.all { it == "\r\n" }) "\r\n" else "\n")
    }

    private val digitGroup = Regex("""\d+""")
    // Stop at Hangul so a particle attached to a URL ("…/a에서") is not treated as part of it.
    private val url = Regex("""(?i)\b(?:https?://|www\.)[^\sㄱ-ㆎ가-힣]+""")
    private val taskMarker = Regex("""(?m)^[ \t]*[-*+][ \t]+\[([ xX])\]""")

    /** Digit groups in order, leading zeros dropped; separators and spacing ("1,2" vs "1, 2") are ignored. */
    private fun numbers(text: String): List<String> =
        digitGroup.findAll(url.replace(text, " ")).map { it.value.trimStart('0').ifEmpty { "0" } }.toList()

    /**
     * Ordered URLs, numbers, emoji clusters and task checkboxes. Proofreading may fix spacing around them
     * but must not reorder, drop or alter any ("3월 15일" → "15월 3일", 🇰🇷 → 🇷🇰, ❤️ → ❤, "- [ ]" removed).
     */
    private fun protectedTokens(text: String): List<List<String>> = listOf(
        url.findAll(text).map { it.value.trimEnd('.', ',', ')', '!', '?') }.toList(),
        numbers(text),
        emojiClusters(text),
        taskMarker.findAll(text).map { it.groupValues[1].lowercase() }.toList(),
    )

    /** Maximal runs of emoji code units, joiners, selectors and keycap marks, compared verbatim. */
    private fun emojiClusters(text: String): List<String> {
        val found = mutableListOf<String>()
        val current = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val pair = c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()
            if (pair || isEmojiUnit(c)) {
                current.append(c)
                if (pair) current.append(text[i + 1])
                i += if (pair) 2 else 1
                continue
            }
            if (current.isNotEmpty()) {
                found += current.toString()
                current.clear()
            }
            i++
        }
        if (current.isNotEmpty()) found += current.toString()
        return found
    }

    private fun isEmojiUnit(c: Char) = c in '☀'..'➿' || c in '⬀'..'⯿' ||
        c == '‍' || c == '️' || c == '︎' || c == '⃣'


    private val nativeCounts = mapOf(
        "1" to listOf("한", "하나"), "2" to listOf("두", "둘"), "3" to listOf("세", "셋"),
        "4" to listOf("네", "넷"), "5" to listOf("다섯"), "6" to listOf("여섯"), "7" to listOf("일곱"),
        "8" to listOf("여덟"), "9" to listOf("아홉"), "10" to listOf("열"),
    )

    private const val COUNTERS = "가지|개|명|번|건|권|장|대|곳|차례|시간|시|살|마리|사람|주|달|회"

    /** "세 가지" in the original may become "3가지"; a counter is required so 한국/열심히/세상 do not count. */
    private fun spelledOut(number: String, source: String): Boolean =
        nativeCounts[number].orEmpty().any { word ->
            Regex("""(?:^|[\s(])$word\s?(?:$COUNTERS)""")
                .containsMatchIn(source)
        }
}
