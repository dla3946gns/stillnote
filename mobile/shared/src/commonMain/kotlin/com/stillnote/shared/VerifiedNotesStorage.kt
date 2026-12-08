package com.stillnote.shared

/**
 * Atomic replacement may report an error after committing. Verify the exact bytes before
 * callers roll back their in-memory transaction. If neither the old nor the new bytes can
 * be established, freeze writes until the owning store safely reconciles its state.
 * Used on the same thread as NotesStore.
 */
internal class VerifiedNotesStorage(private val delegate: NotesStorage) : NotesStorage {
    private var knownContent: String? = null
    private var hasRead = false
    var writeUncertain: Boolean = false
        private set

    override fun read(): String? {
        val content = delegate.read()
        knownContent = content
        hasRead = true
        writeUncertain = false
        return content
    }

    /** Resume a live store only if its previous durable snapshot is still intact. */
    fun recheckUnchanged(): Boolean {
        if (!writeUncertain) return true
        return try {
            if (hasRead && delegate.read() == knownContent) {
                writeUncertain = false
                true
            } else false
        } catch (_: Exception) {
            false
        }
    }

    override fun write(content: String) {
        check(hasRead && !writeUncertain) { "Storage state must be verified before writing" }
        try {
            delegate.write(content)
            knownContent = content
        } catch (failure: Exception) {
            val observed = try {
                delegate.read()
            } catch (_: Exception) {
                writeUncertain = true
                throw failure
            }
            if (observed == content && observed != knownContent) {
                // The requested atomic replacement committed despite the reported failure.
                knownContent = observed
                return
            }
            if (observed != knownContent) writeUncertain = true
            throw failure
        }
    }
}
