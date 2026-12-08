package com.stillnote.shared

data class NotesState(
    val notes: List<Note>,
    val visibleNotes: List<Note>,
    val activeNote: Note?,
    val hasUnsavedChanges: Boolean,
    val isNewNote: Boolean,
    val query: String,
    val pinnedOnly: Boolean,
    val saveFailed: Boolean,
    val loadFailed: Boolean,
    val message: String?,
    val canUndoDelete: Boolean,
    /** False when the platform created the store without a trash (deleting is then permanent, as before). */
    val trashEnabled: Boolean = false,
    /** Newest first. Never part of [notes], [visibleNotes], search results or JSON backups. */
    val trashedNotes: List<TrashedNote> = emptyList(),
    /** The trash file could not be read; it is not overwritten and deleting is held back. */
    val trashLoadFailed: Boolean = false,
    val trashRetentionDays: Int = NotesTrash.DEFAULT_RETENTION_DAYS,
    /** A write may have committed but its result could not be verified. Do not destroy recovery data. */
    val storageWriteUncertain: Boolean = false,
    /** The clock is behind a prior observation or expiry is otherwise deferred. */
    val trashRetentionDeferred: Boolean = false,
)
