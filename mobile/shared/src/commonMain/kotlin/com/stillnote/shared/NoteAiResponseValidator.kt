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
                if (core == inputCore) return reject(NoteAiRejection.NO_CHANGE)
                if (core.length > inputCore.length * 2 + 20 ||
                    (inputCore.length >= 20 && core.length * 2 < inputCore.length)
                ) return reject(NoteAiRejection.LENGTH_MISMATCH)
                if (protectedTokens(core) != protectedTokens(inputCore)) {
                    return reject(NoteAiRejection.PROTECTED_CHANGED)
                }
                // Keep the selection's surrounding whitespace so replacement does not merge lines.
                val leading = input.takeWhile { it.isWhitespace() }
                val trailing = input.takeLastWhile { it.isWhitespace() }
                NoteAiValidation.Accepted(leading + matchLineEndings(input, core) + trailing)
            }
            NoteAiOperation.SUMMARIZE -> {
                if (core.length > inputCore.length) return reject(NoteAiRejection.LENGTH_MISMATCH)
                val known = numbers(inputCore).toSet()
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
        for ((open, close) in quotes) {
            val wrapped = text.length >= 2 && text.startsWith(open) && text.endsWith(close)
            val sourceWrapped = source.startsWith(open) && source.endsWith(close)
            if (wrapped && !sourceWrapped) {
                text = text.substring(open.length, text.length - close.length).trim()
                break
            }
        }
        return text
    }

    private fun matchLineEndings(input: String, text: String): String =
        if ("\r\n" in input) text.replace("\r\n", "\n").replace("\n", "\r\n") else text

    private val digitRun = Regex("""\d+(?:[.,:]\d+)*""")
    private val url = Regex("""(?i)\b(?:https?://|www\.)\S+""")

    private fun numbers(text: String): List<String> =
        digitRun.findAll(url.replace(text, " ")).map { it.value }.toList()

    /** Multiset of numbers, URLs and emoji; proofreading must not change any of them. */
    private fun protectedTokens(text: String): Map<String, Int> {
        val tokens = mutableListOf<String>()
        tokens += url.findAll(text).map { "u:" + it.value.trimEnd('.', ',', ')', '!', '?') }
        tokens += numbers(text).map { "n:$it" }
        tokens += emoji(text).map { "e:$it" }
        return tokens.groupingBy { it }.eachCount()
    }

    private fun emoji(text: String): List<String> {
        val found = mutableListOf<String>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
                found += text.substring(i, i + 2)
                i += 2
                continue
            }
            if (c in '☀'..'➿' || c in '⬀'..'⯿') found += c.toString()
            i++
        }
        return found
    }

    private val nativeCounts = mapOf(
        "1" to listOf("한", "하나"), "2" to listOf("두", "둘"), "3" to listOf("세", "셋"),
        "4" to listOf("네", "넷"), "5" to listOf("다섯"), "6" to listOf("여섯"), "7" to listOf("일곱"),
        "8" to listOf("여덟"), "9" to listOf("아홉"), "10" to listOf("열"),
    )

    /** "세 가지" in the original may legitimately become "3가지" in a summary. */
    private fun spelledOut(number: String, source: String): Boolean =
        nativeCounts[number].orEmpty().any { word ->
            Regex("""(?:^|[\s(])${word}\s?[가-힣]""").containsMatchIn(source)
        }
}
