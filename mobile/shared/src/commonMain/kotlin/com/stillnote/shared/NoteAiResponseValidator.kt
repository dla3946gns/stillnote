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
        if (protectedTokens(core) != protectedTokens(inputCore) || !sameUrls(inputCore, urls(inputCore), urls(core))) {
            return reject(NoteAiRejection.PROTECTED_CHANGED)
        }
        if (!sameNegation(inputCore, core) || names(core) != names(inputCore)) {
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
        """에서|에게|으로|로|에|을|를|이|가|은|는|의|와|과|도|만|까지|부터|처럼|이나|나|이랑|랑""",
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
        numbers(text),
        emojiClusters(text),
        taskMarker.findAll(text).map { it.groupValues[1].lowercase() }.toList(),
        placeholder.findAll(text).map { it.value }.toList(),
    )

    private fun urls(text: String): List<String> =
        url.findAll(text).map { it.value.trimEnd('.', ',', ')', '!', '?') }.toList()

    /**
     * URLs must be identical, in order. The only allowed difference is attaching a particle that followed
     * the URL in the input (possibly corrected) ("…/a 에서" → "…/a에서"). Nothing is ever removed from a URL, so "/사과" → "/사는"
     * or "/사과" → "/사" is caught even though 과/는 look like particles.
     */
    private fun sameUrls(input: String, before: List<String>, after: List<String>): Boolean =
        before.size == after.size && before.zip(after).all { (a, b) ->
            if (a == b) return@all true
            if (!b.startsWith(a)) return@all false
            val particle = b.substring(a.length)
            urlParticle.matches(particle) &&
                // The input had a separated particle right after the URL (it may itself be corrected, 를 → 을).
                Regex(Regex.escape(a) + """\s+(?:""" + urlParticle.pattern + """)(?![가-힣])""").containsMatchIn(input)
        }

    /**
     * Number tokens exactly as written (leading zeros, sign and inner separators kept); only whitespace
     * around inner separators is ignored, so "1,2,3" == "1, 2, 3" and "2026.12.5" == "2026. 12. 5".
     */
    private fun numbers(text: String): List<String> {
        val masked = url.replace(text) { " ".repeat(it.value.length) }
        return numberCore.findAll(masked).map { match ->
            val value = match.value.filterNot { it == ' ' || it == '\t' }
            val start = match.range.first
            // A sign is any +/- not directly after a digit (that would be a range "3-5", kept inside the token),
            // so attached forms like "기온이-5도" and "+5" are protected too.
            val sign = if (start >= 1 && masked[start - 1] in "-−+" && (start == 1 || !masked[start - 2].isDigit())) {
                if (masked[start - 1] == '+') "+" else "-"
            } else ""
            sign + value
        }.toList()
    }

    /**
     * Emoji grapheme clusters in order; whitespace between clusters is ignored but splitting one is not:
     * flags (regional-indicator pairs), ZWJ chains, skin tones, variation selectors, keycaps and tag sequences.
     * "😀👍" == "😀 👍", while "🇰🇷" ≠ "🇰 🇷", "👨‍👩‍👧" ≠ "👨👩👧", "❤️" ≠ "❤".
     */
    private fun emojiClusters(text: String): List<String> {
        val cps = codePoints(text)
        val clusters = mutableListOf<String>()
        var i = 0
        fun str(cp: Int) = codePointString(cp)
        while (i < cps.size) {
            val cp = cps[i]
            val keycapBase = (cp in 0x30..0x39 || cp == 0x23 || cp == 0x2A) &&
                i + 1 < cps.size && (cps[i + 1] == 0x20E3 || (cps[i + 1] == 0xFE0F && i + 2 < cps.size && cps[i + 2] == 0x20E3))
            if (!isEmojiCodePoint(cp) && !keycapBase) {
                i++
                continue
            }
            val cluster = StringBuilder(str(cp))
            i++
            if (isRegional(cp)) {
                if (i < cps.size && isRegional(cps[i])) cluster.append(str(cps[i++]))
            } else {
                while (i < cps.size) {
                    val next = cps[i]
                    if (next == 0xFE0F || next == 0xFE0E || next == 0x20E3 || next in 0x1F3FB..0x1F3FF || next in 0xE0020..0xE007F) {
                        cluster.append(str(next))
                        i++
                    } else if (next == 0x200D && i + 1 < cps.size) {
                        cluster.append(str(next)).append(str(cps[i + 1]))
                        i += 2
                    } else break
                }
            }
            clusters += cluster.toString()
        }
        return clusters
    }

    private fun isRegional(cp: Int) = cp in 0x1F1E6..0x1F1FF

    /** Supplementary emoji planes, BMP emoji/symbol ranges, and stray joiners/selectors (so dropping them shows). */
    private fun isEmojiCodePoint(cp: Int): Boolean =
        cp in 0x1F000..0x1FAFF || cp in 0xE0020..0xE007F || (cp < 0x10000 && isEmojiUnit(cp.toChar()))

    private fun codePoints(text: String): List<Int> {
        val out = ArrayList<Int>(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
                out += ((c.code - 0xD800) shl 10) + (text[i + 1].code - 0xDC00) + 0x10000
                i += 2
            } else {
                out += c.code
                i++
            }
        }
        return out
    }

    private fun codePointString(cp: Int): String =
        if (cp < 0x10000) cp.toChar().toString()
        else {
            val v = cp - 0x10000
            charArrayOf((0xD800 + (v shr 10)).toChar(), (0xDC00 + (v and 0x3FF)).toChar()).concatToString()
        }

    private fun isEmojiUnit(c: Char): Boolean = c in '☀'..'➿' || c in '⬀'..'⯿' ||
        c in '⌀'..'⏿' || c in '■'..'◿' || c in '↔'..'↙' ||
        c == '‍' || c == '️' || c == '︎' || c == '⃣' || c == '©' || c == '®' ||
        c == '™' || c == 'ℹ' || c == '〰' || c == '〽' || c == '㊗' || c == '㊙'

    // ---------------------------------------------------------------- meaning signals

    private val negationMarker = Regex("""[안않못없]|아니|말(?:고|아|자|라)|마(?:세요|라|십시오)""")

    /**
     * Each negation marker with what it negates: the two nearest preceding Hangul syllables (whitespace
     * ignored) plus the marker kind, in order. 안/않 are pooled.
     */
    private fun negationTargets(text: String): List<Pair<String, String>> = negationMarker.findAll(text).map { m ->
        val target = StringBuilder()
        var j = m.range.first - 1
        while (j >= 0 && target.length < 2) {
            if (text[j] in '가'..'힣') target.insert(0, text[j]) else if (!text[j].isWhitespace()) break
            j--
        }
        while (target.length < 2) target.insert(0, '^')
        val kind = if (m.value == "않") "안" else m.value.take(1)
        target.toString() to kind
    }.toList()

    /**
     * Same negations on the same words. A spelling fix may change one of the two target syllables
     * ("어의없게" → "어이없게", "됬지 않아" → "됐지 않아") and spacing fixes keep both ("안되요" → "안 돼요"),
     * but dropping a negation or moving it to another word ("취소 안 함, 예약 함" → "취소 함, 예약 안 함") fails.
     */
    private fun sameNegation(before: String, after: String): Boolean {
        val a = negationTargets(before)
        val b = negationTargets(after)
        return a.size == b.size && a.zip(b).all { (x, y) ->
            x.second == y.second && (x.first[0] == y.first[0] || x.first[1] == y.first[1])
        }
    }

    private val honorific =
        "씨|님|선생님?|팀장님?|과장님?|대리님?|부장님?|사장님?|대표님?|교수님?|박사님?|매니저님?|실장님?|원장님?"
    private val koreanName = Regex("""([가-힣]{2,4}?)\s?(?:$honorific)""")
    private val latinName = Regex("""\b[A-Z][A-Za-z]+\b""")

    private const val SURNAMES = "김이박최정강조윤장임한오서신권황안송류전홍고문양손배백허유남심노하곽성차주우구민진나지엄채원천방공현함변염여추도소석선설마길연위표명기반왕금옥육인맹제모탁국어은편용"
    private val bareName =
        Regex("""(?:^|[^가-힣])([$SURNAMES][가-힣]{2})(?:이가|이는|이를|이와|이랑|에게|한테|가|이|는|은|를|을|와|과|의|도|랑)(?![가-힣])""")

    /**
     * Summary-only check for people written without an honorific: a three-syllable "surname + name" word
     * in the summary that is not in the source, while the source has such a word that is one syllable away
     * (김민수 → 박민수 / 김민서) or the source's names are all missing from the summary (김민수 → 이영희).
     * Heuristic: two-syllable given names alone ("민수가") are not covered.
     */
    private fun bareNameSwapped(source: String, summary: String): Boolean {
        fun candidates(text: String) = bareName.findAll(text).map { it.groupValues[1] }.filter { it.last() !in "님씨" }
        val srcNames = candidates(source).toSet()
        if (srcNames.isEmpty()) return false
        val newNames = candidates(summary).filter { it !in source }.toList()
        if (newNames.isEmpty()) return false
        val anySourceNameKept = srcNames.any { it in summary }
        return newNames.any { y -> !anySourceNameKept || srcNames.any { x -> x.zip(y).count { (a, b) -> a != b } == 1 } }
    }

    /** Name-like tokens: Hangul words before an honorific and capitalised Latin words, in order. */
    private fun names(text: String): List<String> =
        koreanName.findAll(text).map { it.groupValues[1] }.toList() + latinName.findAll(text).map { it.value }.toList()

    // ---------------------------------------------------------------- summary facts

    private val ymd = Regex("""(\d{4})[ \t]*[./\-][ \t]*(\d{1,2})[ \t]*[./\-][ \t]*(\d{1,2})""")
    private val koreanDate = Regex("""(?:(\d{4})\s*년\s*)?(\d{1,2})\s*월\s*(\d{1,2})\s*일""")
    private val koreanYear = Regex("""(\d{4})\s*년""")
    private val colonTime = Regex("""(\d{1,2})[ \t]*:[ \t]*(\d{2})""")
    private val koreanTime = Regex("""(오전|오후)?\s*(\d{1,2})\s*시(?!간)(?:\s*(\d{1,2})\s*분|\s*(반))?""")

    private fun n(s: String) = s.toInt().toString()

    private class Facts(
        val dates: Set<String>,
        val times: Set<String>,
        val atoms: Set<String>,
        val years: Set<String>,
        val rest: String,
    )

    /** Canonical dates (m/d) and times (h:mm); matched spans are blanked so their digits are not rechecked. */
    private fun facts(text: String): Facts {
        val dates = mutableSetOf<String>()
        val times = mutableSetOf<String>()
        val atoms = mutableSetOf<String>()
        val years = mutableSetOf<String>()
        var rest = text
        fun blank(r: Regex, onMatch: (MatchResult) -> Unit) {
            rest = r.replace(rest) { m -> onMatch(m); " ".repeat(m.value.length) }
        }
        // A date is recorded as "m/d" and, when a year is written, also as "y/m/d".
        blank(ymd) { m ->
            val md = n(m.groupValues[2]) + "/" + n(m.groupValues[3])
            dates += md
            dates += m.groupValues[1] + "/" + md
            atoms += listOf(m.groupValues[1], n(m.groupValues[2]), n(m.groupValues[3]))
        }
        blank(koreanDate) { m ->
            val md = n(m.groupValues[2]) + "/" + n(m.groupValues[3])
            dates += md
            if (m.groupValues[1].isNotEmpty()) dates += m.groupValues[1] + "/" + md
            atoms += listOf(n(m.groupValues[2]), n(m.groupValues[3]))
        }
        blank(koreanYear) { m -> years += m.groupValues[1] }
        blank(colonTime) { m ->
            times += n(m.groupValues[1]) + ":" + m.groupValues[2]
            atoms += listOf(n(m.groupValues[1]), m.groupValues[2])
        }
        blank(koreanTime) { m ->
            var hour = m.groupValues[2].toInt()
            if (m.groupValues[1] == "오후" && hour < 12) hour += 12
            if (m.groupValues[1] == "오전" && hour == 12) hour = 0 // 오전 12시 = 00:00 (자정)
            val minute = when {
                m.groupValues[4].isNotEmpty() -> "30"
                m.groupValues[3].isNotEmpty() -> m.groupValues[3].padStart(2, '0')
                else -> "00"
            }
            times += "$hour:$minute"
            if (m.groupValues[1].isEmpty()) atoms += m.groupValues[2]
        }
        return Facts(dates, times, atoms, years, rest)
    }

    private fun factsSupported(source: String, summary: String): Boolean {
        val src = facts(source)
        val sum = facts(summary)
        // Dates and times must exist as a whole in the source: no recombining "3월 15일"+"4월 2일" into "3월 2일".
        // A year written in the summary must match: "2026년 12월 5일" → "2027년 12월 5일" is caught.
        if (!src.dates.containsAll(sum.dates)) return false
        val sourceYears = src.years + src.dates.filter { it.count { c -> c == '/' } == 2 }.map { it.substringBefore('/') }
        if (!sourceYears.containsAll(sum.years)) return false
        if (!src.times.containsAll(sum.times)) return false
        // Remaining numbers must appear exactly (sign, decimals, leading zeros) or as a part of a source date/time.
        val known = numbers(src.rest).toSet() + numbers(source).toSet()
        if (numbers(sum.rest).any { it !in known && it !in src.atoms && !spelledOut(it, source) }) return false
        // People and capitalised names must come from the source.
        if (names(summary).any { it !in source }) return false
        if (bareNameSwapped(source, summary)) return false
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

    private fun negatedStems(text: String): Set<String> = negatedVerb.findAll(text).map { m ->
        (m.groupValues[1].ifEmpty { m.groupValues[2] }).removeSuffix("하").takeLast(4)
    }.filter { it.length >= 2 }.toSet()

    private val connective = Regex("""([가-힣])(고|며|지만)\s""")
    private val clauseBreak = Regex("""[,.;!?\n·]""")

    /** Clauses: sentences split further at commas and "~고 / ~며 / ~지만" connectives. */
    private fun clauses(text: String): List<String> =
        connective.replace(text, "$1$2\n").split(clauseBreak).map { it.trim() }.filter { it.isNotEmpty() }

    /** Words identifying what a clause is about: Latin/digit identifiers and the first two syllables of Hangul words. */
    private fun clauseIds(clause: String): Set<String> = clause.split(Regex("""\s+""")).mapNotNull { word ->
        val latin = Regex("""^[A-Za-z0-9]+""").find(word)?.value
        when {
            latin != null -> latin.lowercase()
            word.count { it in '가'..'힣' } >= 2 -> word.filter { it in '가'..'힣' }.take(2)
            else -> null
        }
    }.toSet()

    /**
     * Negation must stay on the same action and the same item. For every action stem negated in the source
     * or the summary, each summary clause mentioning it is matched to the most similar source clause that
     * mentions it; their polarity must agree. Catches "A는 연기하지 않음, B는 연기" → "A 연기, B는 연기하지 않음".
     */
    private fun negationDropped(source: String, summary: String): Boolean {
        val srcClauses = clauses(source)
        val stems = negatedStems(source) + negatedStems(summary)
        for (stem in stems) {
            val candidates = srcClauses.filter { stem in it }
            if (candidates.isEmpty()) continue
            for (clause in clauses(summary).filter { stem in it }) {
                val negated = stem in negatedStems(clause)
                val ids = clauseIds(clause)
                val scored = candidates.map { it to (clauseIds(it) intersect ids).size }
                val best = scored.maxOf { it.second }
                if (scored.filter { it.second == best }.none { (stem in negatedStems(it.first)) == negated }) return true
            }
        }
        return false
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
