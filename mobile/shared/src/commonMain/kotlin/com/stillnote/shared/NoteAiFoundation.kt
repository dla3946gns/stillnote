package com.stillnote.shared

/** Capabilities are reported by the platform, never inferred from the OS version alone. */
enum class NoteAiCapability { UNAVAILABLE, NEEDS_MODEL, READY }
enum class NoteAiOperation { PROOFREAD, SUMMARIZE, EXTRACT_TASKS }

data class NoteAiRequest(
    val token: Long,
    val operation: NoteAiOperation,
    val input: String,
)

data class NoteAiProposal(val token: Long, val original: String, val suggested: String)

/**
 * Main-thread editor session. No model, network, storage, or automatic save.
 * The platform must invalidate on every user edit, navigation, or editor closure,
 * even when the draft later returns to its previous text.
 */
class NoteAiEditSession {
    private data class Pending(
        val request: NoteAiRequest,
        val snapshot: Note,
        val start: Int,
        val end: Int,
        val proposal: NoteAiProposal? = null,
    )
    private data class Applied(val before: Note, val after: Note)
    private var sequence = 0L
    private var pending: Pending? = null
    private var undo: Applied? = null

    /** Reason the most recent response was discarded, for platform messaging. Cleared by begin/invalidate. */
    var lastRejection: NoteAiRejection? = null
        private set

    /** True while a request is waiting for its single response; platforms disable duplicate runs. */
    val isAwaitingResponse: Boolean
        get() = pending?.let { it.proposal == null } ?: false

    val canUndo: Boolean
        get() = undo != null

    fun invalidate() {
        cancelPending()
        undo = null
    }

    /** Drop an outstanding request or unapplied proposal but keep the undo of an earlier applied proofread. */
    fun cancelPending() {
        pending = null
        lastRejection = null
    }

    /**
     * UTF-16 offsets, end exclusive. Summaries and extracted tasks are preview-only;
     * only proofreading supports replacing a selection through this session.
     */
    fun begin(note: Note, start: Int, end: Int, operation: NoteAiOperation): NoteAiRequest? {
        pending = null
        lastRejection = null
        val body = note.body
        if (start < 0 || end > body.length || start >= end) return null
        if (!isBoundary(body, start) || !isBoundary(body, end)) return null
        val input = body.substring(start, end)
        if (input.isBlank() || input.length > MAX_INPUT) return null
        val request = NoteAiRequest(++sequence, operation, input)
        pending = Pending(request, note, start, end)
        return request
    }

    /** Accept exactly one response for the current request and unchanged draft. */
    fun receive(token: Long, current: Note, suggested: String): NoteAiProposal? {
        val work = pending ?: return null
        if (work.request.token != token || work.snapshot != current || work.proposal != null) return null
        val text = when (val result = NoteAiResponseValidator.validate(work.request.operation, work.request.input, suggested)) {
            is NoteAiValidation.Rejected -> {
                pending = null
                lastRejection = result.reason
                return null
            }
            is NoteAiValidation.Accepted -> result.text
        }
        val proposal = NoteAiProposal(token, work.request.input, text)
        pending = work.copy(proposal = proposal)
        return proposal
    }

    /** Call only after explicit user confirmation. Returns a new draft, not a persisted note. */
    fun applyProofread(token: Long, current: Note): Note? {
        val work = pending ?: return null
        val proposal = work.proposal ?: return null
        if (work.request.token != token || work.snapshot != current ||
            work.request.operation != NoteAiOperation.PROOFREAD) return null
        pending = null
        val result = current.copy(body = current.body.replaceRange(work.start, work.end, proposal.suggested))
        undo = Applied(current, result)
        return result
    }

    /** Single-step undo, only if no intervening change has occurred. */
    fun undo(current: Note): Note? {
        val applied = undo ?: return null
        undo = null
        pending = null
        return applied.before.takeIf { applied.after == current }
    }

    /**
     * Refuse offsets that would split one visible character: surrogate pairs, emoji sequences (ZWJ,
     * variation selectors, keycaps, skin tones, tag sequences, regional-indicator flag pairs), combining
     * marks and conjoining Hangul jamo (UAX #29 rules L×(L|V|LV|LVT), (LV|V)×(V|T), (LVT|T)×T).
     */
    private fun isBoundary(text: String, offset: Int): Boolean {
        if (offset == 0 || offset == text.length) return true
        val before = text[offset - 1]
        val after = text[offset]
        if (before.isHighSurrogate() && after.isLowSurrogate()) return false
        if (before == '\u200D' || after == '\u200D' || after == '\uFE0F' || after == '\uFE0E' || after == '\u20E3') {
            return false
        }
        if (after.category == CharCategory.NON_SPACING_MARK || after.category == CharCategory.ENCLOSING_MARK ||
            after.category == CharCategory.COMBINING_SPACING_MARK
        ) return false
        if (isJamoL(before) && (isJamoL(after) || isJamoV(after) || after in '\uAC00'..'\uD7A3')) return false
        if (isJamoV(after) || isJamoT(after)) return false
        val next = if (offset + 1 < text.length) text.substring(offset, offset + 2) else ""
        if (next.length == 2 && next[0] == '\uD83C' && next[1] in '\uDFFB'..'\uDFFF') return false // skin tone
        if (next.length == 2 && next[0] == '\uDB40' && next[1] in '\uDC20'..'\uDC7F') return false // tag
        // Inside a flag only when an odd number of regional indicators precede the offset.
        if (isRegionalAt(text, offset)) {
            var count = 0
            var i = offset
            while (i >= 2 && isRegionalAt(text, i - 2)) {
                count++
                i -= 2
            }
            if (count % 2 == 1) return false
        }
        return true
    }

    private fun isRegionalAt(text: String, index: Int): Boolean =
        index >= 0 && index + 1 < text.length && text[index] == '\uD83C' && text[index + 1] in '\uDDE6'..'\uDDFF'

    private fun isJamoL(c: Char) = c in '\u1100'..'\u115F' || c in '\uA960'..'\uA97F'
    private fun isJamoV(c: Char) = c in '\u1160'..'\u11A7' || c in '\uD7B0'..'\uD7C6'
    private fun isJamoT(c: Char) = c in '\u11A8'..'\u11FF' || c in '\uD7CB'..'\uD7FB'

    private companion object {
        const val MAX_INPUT = 16_000
    }
}

data class WeeklyNoteTask(val noteId: String, val lineIndex: Int, val text: String)

/**
 * Deterministic offline extraction of explicit unchecked Markdown tasks.
 * The caller supplies local-week boundaries as epoch milliseconds; the end is exclusive.
 * No guessing from prose and no changes to existing Note or backup schemas.
 */
object WeeklyNoteTasks {
    private val unchecked = Regex("""^\s*[-*+]\s+\[ \]\s+(.+?)\s*$""")

    fun collect(notes: List<Note>, startInclusive: Long, endExclusive: Long): List<WeeklyNoteTask> {
        require(startInclusive < endExclusive)
        return notes.asSequence()
            .filter { it.createdAt >= startInclusive && it.createdAt < endExclusive }
            .sortedWith(compareBy<Note> { it.createdAt }.thenBy { it.id })
            .flatMap { note ->
                note.body.lineSequence().mapIndexedNotNull { index, line ->
                    unchecked.matchEntire(line)?.groupValues?.get(1)?.trim()
                        ?.takeIf { it.isNotBlank() }
                        ?.let { WeeklyNoteTask(note.id, index, it) }
                }
            }.toList()
    }

    /**
     * Explicit user action: convert each nonblank body line into a task.
     * Preserve checked/unchecked lines and original CRLF/LF separators.
     * No persistence or inference occurs here.
     */
    fun markBodyAsTasks(body: String): String {
        val line = Regex("""(?m)^[^\r\n]+""")
        val alreadyTask = Regex("""^[ \t]*[-*+][ \t]+\[[ xX]\](?:[ \t].*)?$""")
        val bullet = Regex("""^([ \t]*)[-*+][ \t]+(.+)$""")
        return line.replace(body) { match ->
            val text = match.value
            if (text.isBlank() || alreadyTask.matches(text)) text
            else {
                val existing = bullet.matchEntire(text)
                if (existing != null) existing.groupValues[1] + "- [ ] " + existing.groupValues[2]
                else {
                    val indentation = text.takeWhile { it == ' ' || it == '\t' }
                    indentation + "- [ ] " + text.drop(indentation.length)
                }
            }
        }
    }

    /** Draft text for explicitly selected tasks; caller remains responsible for saving. */
    fun draftBody(tasks: List<WeeklyNoteTask>): String =
        tasks.distinctBy { it.noteId to it.lineIndex }.joinToString("\n") { "- [ ] ${it.text}" }
}
