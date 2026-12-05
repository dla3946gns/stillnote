package com.stillnote.shared

/** Why a local model response was not offered to the user. */
enum class NoteAiRejection {
    EMPTY,
    TOO_LONG,
    /** Proofreading produced the same text; nothing to review. */
    NO_CHANGE,
    /** Output length or shape is implausible (answering/explaining instead of correcting, dropped content). */
    LENGTH_MISMATCH,
    /** Proofreading altered numbers, URLs, emoji, task checkboxes or format placeholders. */
    PROTECTED_CHANGED,
    /** Proofreading changed a meaning signal: negation or a person's name. */
    MEANING_CHANGED,
    /** A summary contains numbers, dates, names or certainty not supported by the original. */
    UNSUPPORTED_FACT,
}

sealed interface NoteAiValidation {
    data class Accepted(val text: String) : NoteAiValidation
    data class Rejected(val reason: NoteAiRejection) : NoteAiValidation
}

/**
 * Deterministic, offline checks on on-device model output before it can be shown for review.
 *
 * Limits: these are rule-based heuristics. They catch common, mechanically detectable distortions
 * (changed numbers/dates/URLs/placeholders, dropped negation, swapped names, uncertain → certain),
 * but they cannot prove a correction or summary is faithful. Every accepted result is still only a
 * proposal: the user compares it with the original and must explicitly confirm before it is applied,
 * and nothing is persisted until the normal Save action.
 */
object NoteAiResponseValidator {
    const val MAX_OUTPUT = 32_000

    fun validate(operation: NoteAiOperation, input: String, raw: String): NoteAiValidation {
        if (raw.length > MAX_OUTPUT) return reject(NoteAiRejection.TOO_LONG)
        val core = normalize(input, raw)
        if (core.isBlank()) return reject(NoteAiRejection.EMPTY)
        val inputCore = input.trim()
        return when (operation) {
            NoteAiOperation.PROOFREAD -> proofread(input, inputCore, core)
            NoteAiOperation.SUMMARIZE -> summary(inputCore, core)
            NoteAiOperation.EXTRACT_TASKS -> NoteAiValidation.Accepted(core)
        }
    }

    private fun proofread(input: String, inputCore: String, core: String): NoteAiValidation {
        if (lf(core) == lf(inputCore)) return reject(NoteAiRejection.NO_CHANGE)
        if (explanationMarkers.findAll(core).count() > explanationMarkers.findAll(inputCore).count() ||
            core.length > inputCore.length + maxOf(5, inputCore.length / 2) ||
            (inputCore.length >= 20 && core.length * 2 < inputCore.length)
        ) return reject(NoteAiRejection.LENGTH_MISMATCH)
        if (protectedTokens(core) != protectedTokens(inputCore)) return reject(NoteAiRejection.PROTECTED_CHANGED)
        if (negationSignature(core) != negationSignature(inputCore) || names(core) != names(inputCore)) {
            return reject(NoteAiRejection.MEANING_CHANGED)
        }
        // Keep the selection's surrounding whitespace so replacement does not merge lines.
        val leading = input.takeWhile { it.isWhitespace() }
        val trailing = input.takeLastWhile { it.isWhitespace() }
        return NoteAiValidation.Accepted(leading + matchLineEndings(inputCore, core) + trailing)
    }

    private fun summary(source: String, core: String): NoteAiValidation {
        if (core.length > source.length) return reject(NoteAiRejection.LENGTH_MISMATCH)
        if (!factsSupported(source, core)) return reject(NoteAiRejection.UNSUPPORTED_FACT)
        return NoteAiValidation.Accepted(core)
    }

    private fun reject(reason: NoteAiRejection) = NoteAiValidation.Rejected(reason)

    // ---------------------------------------------------------------- wrappers

    private val fence = Regex("""^```[A-Za-z]*\s*\n([\s\S]*?)\n?```$""")
    private val label = Regex(
        """^(?:(?:교정|수정|맞춤법\s*교정)(?:된|한)?\s*(?:결과|문장|본|텍스트)?|요약(?:\s*결과)?|""" +
            """(?:revised|corrected|proofread)\s+text|summary)\s*[:：]\s*""",
        RegexOption.IGNORE_CASE,
    )
    private val quotes = listOf("\"" to "\"", "“" to "”", "'" to "'", "‘" to "’", "「" to "」", "『" to "』")
    private val quoteChars = quotes.flatMap { listOf(it.first, it.second) }.toSet()

    /** Strip wrappers some models add (code fences, a leading label, enclosing quotes) unless the input had them. */
    private fun normalize(input: String, raw: String): String {
        val source = input.trim()
        var text = raw.trim()
        if (!source.startsWith("```")) fence.matchEntire(text)?.let { text = it.groupValues[1].trim() }
        if (label.find(source)?.range?.first != 0) {
            label.find(text)?.takeIf { it.range.first == 0 }?.let { text = text.substring(it.range.last + 1).trim() }
        }
        val sourceWrapped = source.length >= 2 && source.take(1) in quoteChars && source.takeLast(1) in quoteChars
        for ((open, close) in quotes) {
            val wrapped = text.length >= 2 && text.startsWith(open) && text.endsWith(close)
            // Strip only a single enclosing pair: inner quotes mean the marks belong to the content.
            val inner = if (wrapped) text.substring(open.length, text.length - close.length) else ""
            if (wrapped && !sourceWrapped && inner.none { it.toString() in quoteChars }) {
                text = inner.trim()
                break
            }
        }
        return text
    }

    private fun lf(text: String) = text.replace("\r\n", "\n")

    /** Reuse the selection's own separators line by line; otherwise keep CRLF if the selection used any. */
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
        return lines.joinToString(if ("\r\n" in separators) "\r\n" else "\n")
    }

    // ---------------------------------------------------------------- protected tokens (proofreading)

    private val explanationMarkers = Regex("""→|->|=>|⇒|⟶""")
    private val url = Regex("""(?i)\b(?:https?://|www\.)\S+""")
    private val urlParticle = Regex(
        """(?:에서|에게|으로|로|에|을|를|이|가|은|는|의|와|과|도|만|까지|부터|처럼|이나|나|이랑|랑)$""",
    )
    private val numberCore = Regex("""\d+(?:[ \t]*[.,:/~\-][ \t]*\d+)*""")
    private val taskMarker = Regex("""(?m)^[ \t]*[-*+][ \t]+\[([ xX])\]""")
    private val placeholder = Regex(
        """%(?:\d+\$)?[-+#0]*\d*(?:\.\d+)?[sdifxXeEgGcpuo@]|%%|\{\{[^{}\s]*\}\}|\$\{[^}\s]*\}|\{[A-Za-z0-9_.]*\}|\$[A-Za-z_]\w*""",
    )

    /**
     * Ordered URLs, numbers, emoji, task checkboxes and format placeholders. Proofreading may fix spacing
     * around them but must not reorder, drop or alter any ("3월 15일" → "15월 3일", "-5" → "5",
     * "1.25" → "1,25", "0012" → "12", 🇰🇷 → 🇷🇰, ❤️ → ❤, "- [ ]" removed, "%s" → "%d").
     */
    private fun protectedTokens(text: String): List<List<String>> = listOf(
        urls(text),
        numbers(text),
        listOf(emojiSequence(text)),
        taskMarker.findAll(text).map { it.groupValues[1].lowercase() }.toList(),
        placeholder.findAll(text).map { it.value }.toList(),
    )

    /** URLs keep their full path (Hangul included); only a trailing Korean particle is ignored. */
    private fun urls(text: String): List<String> = url.findAll(text).map {
        it.value.trimEnd('.', ',', ')', '!', '?').replace(urlParticle, "")
    }.toList()

    /**
     * Number tokens exactly as written (leading zeros, sign and inner separators kept); only whitespace
     * around inner separators is ignored, so "1,2,3" == "1, 2, 3" and "2026.12.5" == "2026. 12. 5".
     */
    private fun numbers(text: String): List<String> {
        val masked = url.replace(text) { " ".repeat(it.value.length) }
        return numberCore.findAll(masked).map { match ->
            val value = match.value.filterNot { it == ' ' || it == '\t' }
            val start = match.range.first
            val signed = start >= 1 && masked[start - 1] in "-−" &&
                (start == 1 || masked[start - 2].isWhitespace() || masked[start - 2] in "([~:=")
            if (signed) "-$value" else value
        }.toList()
    }

    /** All emoji code units in order, whitespace ignored: joiners, selectors, skin tones and flags included. */
    private fun emojiSequence(text: String): String = buildString {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
                append(c).append(text[i + 1])
                i += 2
                continue
            }
            if (isEmojiUnit(c)) append(c)
            i++
        }
    }

    private fun isEmojiUnit(c: Char): Boolean = c in '☀'..'➿' || c in '⬀'..'⯿' ||
        c in '⌀'..'⏿' || c in '■'..'◿' || c in '↔'..'↙' ||
        c == '‍' || c == '️' || c == '︎' || c == '⃣' || c == '©' || c == '®' ||
        c == '™' || c == 'ℹ' || c == '〰' || c == '〽' || c == '㊗' || c == '㊙'

    // ---------------------------------------------------------------- meaning signals

    /** Counts of negation markers; spacing/spelling fixes keep them, "취소 안 함" → "취소함" does not. 안/않 are pooled. */
    private fun negationSignature(text: String): List<Int> = listOf(
        text.count { it == '안' || it == '않' },
        text.count { it == '못' },
        text.count { it == '없' },
        Regex("아니").findAll(text).count(),
        Regex("""말(?:고|아|자|라)|마(?:세요|라|십시오)""").findAll(text).count(),
    )

    private val honorific =
        "씨|님|선생님?|팀장님?|과장님?|대리님?|부장님?|사장님?|대표님?|교수님?|박사님?|매니저님?|실장님?|원장님?"
    private val koreanName = Regex("""([가-힣]{2,4}?)\s?(?:$honorific)""")
    private val latinName = Regex("""\b[A-Z][A-Za-z]+\b""")

    /** Name-like tokens: Hangul words before an honorific and capitalised Latin words, in order. */
    private fun names(text: String): List<String> =
        koreanName.findAll(text).map { it.groupValues[1] }.toList() + latinName.findAll(text).map { it.value }.toList()

    // ---------------------------------------------------------------- summary facts

    private val ymd = Regex("""(\d{4})[ \t]*[./\-][ \t]*(\d{1,2})[ \t]*[./\-][ \t]*(\d{1,2})""")
    private val koreanDate = Regex("""(?:(\d{4})\s*년\s*)?(\d{1,2})\s*월\s*(\d{1,2})\s*일""")
    private val colonTime = Regex("""(\d{1,2})[ \t]*:[ \t]*(\d{2})""")
    private val koreanTime = Regex("""(오전|오후)?\s*(\d{1,2})\s*시(?!간)(?:\s*(\d{1,2})\s*분|\s*(반))?""")

    private fun n(s: String) = s.toInt().toString()

    private class Facts(val dates: Set<String>, val times: Set<String>, val atoms: Set<String>, val rest: String)

    /** Canonical dates (m/d) and times (h:mm); matched spans are blanked so their digits are not rechecked. */
    private fun facts(text: String): Facts {
        val dates = mutableSetOf<String>()
        val times = mutableSetOf<String>()
        val atoms = mutableSetOf<String>()
        var rest = text
        fun blank(r: Regex, onMatch: (MatchResult) -> Unit) {
            rest = r.replace(rest) { m -> onMatch(m); " ".repeat(m.value.length) }
        }
        blank(ymd) { m ->
            dates += n(m.groupValues[2]) + "/" + n(m.groupValues[3])
            atoms += listOf(m.groupValues[1], n(m.groupValues[2]), n(m.groupValues[3]))
        }
        blank(koreanDate) { m ->
            dates += n(m.groupValues[2]) + "/" + n(m.groupValues[3])
            if (m.groupValues[1].isNotEmpty()) atoms += m.groupValues[1]
            atoms += listOf(n(m.groupValues[2]), n(m.groupValues[3]))
        }
        blank(colonTime) { m ->
            times += n(m.groupValues[1]) + ":" + m.groupValues[2]
            atoms += listOf(n(m.groupValues[1]), m.groupValues[2])
        }
        blank(koreanTime) { m ->
            var hour = m.groupValues[2].toInt()
            if (m.groupValues[1] == "오후" && hour < 12) hour += 12
            val minute = when {
                m.groupValues[4].isNotEmpty() -> "30"
                m.groupValues[3].isNotEmpty() -> m.groupValues[3].padStart(2, '0')
                else -> "00"
            }
            times += "$hour:$minute"
            atoms += listOf(m.groupValues[2], hour.toString())
        }
        return Facts(dates, times, atoms, rest)
    }

    private fun factsSupported(source: String, summary: String): Boolean {
        val src = facts(source)
        val sum = facts(summary)
        // Dates and times must exist as a whole in the source: no recombining "3월 15일"+"4월 2일" into "3월 2일".
        if (!src.dates.containsAll(sum.dates)) return false
        val sourceTimes = src.times + src.times.filter { it.endsWith(":00") }.map { it.substringBefore(":") + ":00" }
        if (!sum.times.all { it in sourceTimes }) return false
        // Remaining numbers must appear exactly (sign, decimals, leading zeros) or as a part of a source date/time.
        val known = numbers(src.rest).toSet() + numbers(source).toSet()
        if (numbers(sum.rest).any { it !in known && it !in src.atoms && !spelledOut(it, source) }) return false
        // People and capitalised names must come from the source.
        if (names(summary).any { it !in source }) return false
        // Uncertain → certain: "미확정/불확실/미정" in the source must not become "확정/확실/정해짐" alone.
        if (certaintyFlip(source, summary)) return false
        // A verb negated in the source ("취소하지 않음", "취소 안 함") must not appear un-negated in the summary.
        if (negationDropped(source, summary)) return false
        return true
    }

    private val negPrefixed = Regex("""(?:^|[^가-힣])([미불비무])([가-힣]{2,3})""")

    private fun certaintyFlip(source: String, summary: String): Boolean =
        negPrefixed.findAll(source).any { m ->
            val prefix = m.groupValues[1]
            val base = m.groupValues[2].take(2)
            val bare = Regex("""(?:^|[^가-힣미불비무])$base""")
            !bare.containsMatchIn(source) && bare.containsMatchIn(summary) && !summary.contains(prefix + base)
        }

    private val negatedVerb = Regex(
        """([가-힣]{2,}?)[은는을를도]?\s*(?:하지|지)\s*(?:않|못)|([가-힣]{2,}?)[은는을를도]?\s+(?:안|못)\s*[가-힣]""",
    )

    private fun negationDropped(source: String, summary: String): Boolean {
        val summaryNegates = negationSignature(summary).any { it > 0 } || "미" in summary
        if (summaryNegates) return false
        return negatedVerb.findAll(source).any { m ->
            val stem = (m.groupValues[1].ifEmpty { m.groupValues[2] }).removeSuffix("하").takeLast(4)
            stem.length >= 2 && summary.contains(stem)
        }
    }

    private val nativeCounts = mapOf(
        "1" to listOf("한", "하나"), "2" to listOf("두", "둘"), "3" to listOf("세", "셋"),
        "4" to listOf("네", "넷"), "5" to listOf("다섯"), "6" to listOf("여섯"), "7" to listOf("일곱"),
        "8" to listOf("여덟"), "9" to listOf("아홉"), "10" to listOf("열"),
    )

    /** Multi-syllable counters may attach ("세가지"); one-syllable ones need the standard space ("세 대", not "세대"). */
    private const val LONG_COUNTERS = "가지|차례|시간|마리|사람|그릇|켤레|송이|자루|군데|바퀴|묶음|상자|접시|개월"
    private const val SHORT_COUNTERS = "개|명|번|건|권|장|대|곳|시|살|주|달|회|쪽|잔|줄|벌|병|통|채|판|쌍|칸|분"

    /** "세 가지" in the original may legitimately become "3가지" in a summary; 한국/열심히/세대 do not count. */
    private fun spelledOut(number: String, source: String): Boolean =
        nativeCounts[number].orEmpty().any { word ->
            Regex("""(?:^|[\s(])$word(?:\s?(?:$LONG_COUNTERS)|\s(?:$SHORT_COUNTERS))(?![가-힣])|""" +
                """(?:^|[\s(])$word(?:\s?(?:$LONG_COUNTERS)|\s(?:$SHORT_COUNTERS))[은는이가을를의에도만씩으로]""")
                .containsMatchIn(source)
        }
}
