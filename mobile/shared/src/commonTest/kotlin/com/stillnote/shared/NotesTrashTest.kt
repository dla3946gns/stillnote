package com.stillnote.shared

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Trash behaviour of [NotesStore] with a [NotesTrash]; synthetic notes and in-memory files only. */
class NotesTrashTest {
    private val notesFile = FakeFile()
    private val trashFile = FakeFile()

    private fun store() = NotesStore(notesFile, NotesTrash(trashFile))

    private fun NotesStore.saveNew(title: String, body: String): String {
        val id = assertNotNull(createNote())
        updateNote(id, title, body)
        assertTrue(saveNote())
        return id
    }

    private fun noteKeysOnDisk(): Set<Set<String>> =
        (Json.parseToJsonElement(notesFile.data!!) as JsonArray).map { (it as JsonObject).keys }.toSet()

    private fun trashJson(vararg items: String) =
        """{"version":1,"items":[${items.joinToString(",")}],"lastSeenAt":${now()}}"""

    private fun trashItem(trashId: String, noteId: String, title: String, deletedAt: Long, verifiedAge: Long? = null) =
        """{"trashId":"$trashId","note":{"id":"$noteId","title":"$title","body":"본문",""" +
            """"createdAt":1700000000000,"updatedAt":1700000000000,"pinned":false},"deletedAt":$deletedAt""" +
            (if (verifiedAge == null) "}" else ""","retentionElapsedMillis":$verifiedAge,"retentionCreditVerified":true}""")

    private fun verifiedTrashJson(vararg items: String) =
        """{"version":1,"items":[${items.joinToString(",")}],"lastSeenAt":${now()},"bootSession":"test-uptime","bootElapsedMillis":0}"""

    private fun verifiedStore() = NotesStore(notesFile, NotesTrash(trashFile, 30, { now() }, { 0 },
        TrashElapsedClock { TrashElapsedReading("test-uptime", 0) }))

    private fun now() = kotlin.time.Clock.System.now().toEpochMilliseconds()

    /** How often the user sees this content: in the note list plus in the trash. */
    private fun NotesStore.timesShown(title: String, body: String) =
        state.notes.count { it.title == title && it.body == body } +
            state.trashedNotes.count { it.note.title == title && it.note.body == body }

    @Test
    fun processDeathAfterEachDeleteWriteKeepsExactlyOneCopy() {
        forEveryCrashPoint { k ->
            val disk = FakeDisk()
            val notes = disk.file()
            val trash = disk.file()
            val app = NotesStore(notes, NotesTrash(trash))
            app.saveNew("synthetic", "body").let { id ->
                val died = disk.crashingAfter(k) { app.deleteNote(id) }
                val restarted = NotesStore(notes, NotesTrash(trash))
                assertEquals(1, restarted.timesShown("synthetic", "body"))
                died
            }
        }
    }

    @Test
    fun clockRollbackThenCorrectionNeverPurgesRecentlyDeletedNote() {
        val wall = FakeClock()
        val elapsed = FakeClock(0)
        val bin = NotesTrash(trashFile, 30, { wall.now }, { elapsed.now })
        val app = NotesStore(notesFile, bin)
        val id = app.saveNew("synthetic", "body")
        wall.advance(-60 * NotesTrash.DAY_MILLIS)
        app.deleteNote(id)
        wall.advance(60 * NotesTrash.DAY_MILLIS)
        elapsed.advance(1_000)
        assertEquals(0, app.purgeExpiredTrash())
        assertEquals(id, app.state.trashedNotes.single().note.id)
        assertEquals(30, app.trashRemainingDays(app.state.trashedNotes.single()))
    }

    @Test
    fun shortRollbackAcrossRestartKeepsPriorClockUntilCorrection() {
        val wall = FakeClock()
        val elapsed = FakeClock(0)
        val app = NotesStore(notesFile, NotesTrash(trashFile, 30, { wall.now }, { elapsed.now }))
        app.saveNew("first", "body").let { app.deleteNote(it) }
        val trusted = wall.now
        wall.advance(-2 * NotesTrash.DAY_MILLIS)
        app.saveNew("second", "body").let { app.deleteNote(it) }
        assertTrue(app.state.trashRetentionDeferred)
        val restarted = NotesStore(notesFile, NotesTrash(trashFile, 30, { wall.now }, { elapsed.now }))
        assertTrue(restarted.state.trashRetentionDeferred)
        wall.now = trusted
        elapsed.advance(1_000)
        assertEquals(0, restarted.purgeExpiredTrash())
        assertTrue(restarted.state.trashRetentionDeferred)
        // Correction itself contributes no time. Only a subsequent stable interval resumes credit.
        wall.advance(1_000)
        elapsed.advance(1_000)
        assertEquals(0, restarted.purgeExpiredTrash())
        assertFalse(restarted.state.trashRetentionDeferred)
        assertEquals(2, restarted.state.trashedNotes.size)
        assertTrue(restarted.state.trashedNotes.all { restarted.trashRemainingDays(it) == 30 })
    }

    @Test
    fun forwardWallJumpWithoutElapsedTimeDefersExpiry() {
        val wall = FakeClock()
        val elapsed = FakeClock(0)
        val app = NotesStore(notesFile, NotesTrash(trashFile, 30, { wall.now }, { elapsed.now }))
        val id = app.saveNew("synthetic", "body")
        app.deleteNote(id)
        wall.advance(31 * NotesTrash.DAY_MILLIS)
        elapsed.advance(1_000)
        assertEquals(0, app.purgeExpiredTrash())
        assertEquals(id, app.state.trashedNotes.single().note.id)
        val restarted = NotesStore(notesFile, NotesTrash(trashFile, 30, { wall.now }, { 0 }))
        assertEquals(id, restarted.state.trashedNotes.single().note.id)
    }

    @Test
    fun unverifiedLongGapAcrossRestartDefersExpiry() {
        val wall = FakeClock()
        val app = NotesStore(notesFile, NotesTrash(trashFile, 30, { wall.now }, { 0 }))
        val id = app.saveNew("synthetic", "body")
        app.deleteNote(id)
        wall.advance(31 * NotesTrash.DAY_MILLIS)
        val restarted = NotesStore(notesFile, NotesTrash(trashFile, 30, { wall.now }, { 0 }))
        assertEquals(id, restarted.state.trashedNotes.single().note.id)
        assertEquals(30, restarted.trashRemainingDays(restarted.state.trashedNotes.single()))
    }

    @Test
    fun repeatedUnverifiedLongGapsDoNotResetPreviouslyEarnedRetention() {
        val wall = FakeClock()
        val elapsed = FakeClock(0)
        var app = NotesStore(notesFile, NotesTrash(trashFile, 30, { wall.now }, { elapsed.now }))
        val id = app.saveNew("synthetic", "body")
        app.deleteNote(id)
        wall.advance(10 * NotesTrash.DAY_MILLIS)
        elapsed.advance(10 * NotesTrash.DAY_MILLIS)
        app.purgeExpiredTrash()
        val original = app.state.trashedNotes.single()
        assertEquals(20, app.trashRemainingDays(original))
        repeat(4) {
            wall.advance(14 * NotesTrash.DAY_MILLIS)
            app = NotesStore(notesFile, NotesTrash(trashFile, 30, { wall.now }, { 0 }))
            val item = app.state.trashedNotes.single()
            assertEquals(original.deletedAt, item.deletedAt)
            assertEquals(original.retentionAnchorAt, item.retentionAnchorAt)
            assertEquals(20, app.trashRemainingDays(item))
            assertTrue(app.state.trashRetentionDeferred)
            // A repeated check in the same moment must not turn the unverified gap into credit.
            assertEquals(0, app.purgeExpiredTrash())
        }
    }

    @Test
    fun verifiedSameBootBiweeklyRestartsExpireWithoutReset() {
        val wall = FakeClock()
        val uptime = FakeClock(0)
        val evidence = TrashElapsedClock { TrashElapsedReading("synthetic-boot", uptime.now) }
        fun reopen() = NotesStore(notesFile, NotesTrash(trashFile, 30, { wall.now }, { 0 }, evidence))
        var app = reopen()
        val id = app.saveNew("synthetic", "body")
        app.deleteNote(id)
        repeat(2) { i ->
            wall.advance(14 * NotesTrash.DAY_MILLIS)
            uptime.advance(14 * NotesTrash.DAY_MILLIS)
            app = reopen()
            assertEquals(30 - 14 * (i + 1), app.trashRemainingDays(app.state.trashedNotes.single()))
        }
        wall.advance(14 * NotesTrash.DAY_MILLIS)
        uptime.advance(14 * NotesTrash.DAY_MILLIS)
        app = reopen()
        assertTrue(app.state.trashedNotes.isEmpty())
    }

    @Test
    fun verifiedBootRejectsForwardWallJumpEvenNearExpiry() {
        val wall = FakeClock()
        val uptime = FakeClock(0)
        val evidence = TrashElapsedClock { TrashElapsedReading("synthetic-boot", uptime.now) }
        fun reopen() = NotesStore(notesFile, NotesTrash(trashFile, 30, { wall.now }, { 0 }, evidence))
        var app = reopen()
        app.saveNew("synthetic", "body").let { app.deleteNote(it) }
        wall.advance(29 * NotesTrash.DAY_MILLIS)
        uptime.advance(29 * NotesTrash.DAY_MILLIS)
        app = reopen()
        assertEquals(1, app.trashRemainingDays(app.state.trashedNotes.single()))
        wall.advance(60 * NotesTrash.DAY_MILLIS)
        uptime.advance(1_000)
        app = reopen()
        assertEquals(1, app.state.trashedNotes.size)
        assertTrue(app.state.trashRetentionDeferred)
        assertEquals(1, app.trashRemainingDays(app.state.trashedNotes.single()))
        assertEquals(0, app.purgeExpiredTrash())
    }

    @Test
    fun deletionDuringRollbackCannotInheritPreDeletionElapsedTime() {
        val wall = FakeClock()
        val uptime = FakeClock(0)
        val evidence = TrashElapsedClock { TrashElapsedReading("synthetic-boot", uptime.now) }
        fun reopen() = NotesStore(notesFile, NotesTrash(trashFile, 30, { wall.now }, { 0 }, evidence))
        var app = reopen()
        val base = wall.now
        app.saveNew("first", "body").let { app.deleteNote(it) }
        // More than a retention period actually elapses, but the clock is then reset.
        uptime.advance(40 * NotesTrash.DAY_MILLIS)
        wall.now = base - 2 * NotesTrash.DAY_MILLIS
        app = reopen()
        val fresh = app.saveNew("fresh", "body")
        app.deleteNote(fresh)
        // Correcting the wall clock must not give the fresh deletion all 40 old days.
        wall.now = base + 40 * NotesTrash.DAY_MILLIS
        app = reopen()
        val item = app.state.trashedNotes.single { it.note.id == fresh }
        assertEquals(30, app.trashRemainingDays(item))
        assertTrue(app.state.trashRetentionDeferred)
        assertEquals(0, app.purgeExpiredTrash())
    }

    @Test
    fun failedClockWriteDoesNotDoubleCredit() {
        val wall = FakeClock()
        val elapsed = FakeClock(0)
        val app = NotesStore(notesFile, NotesTrash(trashFile, 30, { wall.now }, { elapsed.now }))
        app.saveNew("synthetic", "body").let { app.deleteNote(it) }
        wall.advance(10 * NotesTrash.DAY_MILLIS)
        elapsed.advance(10 * NotesTrash.DAY_MILLIS)
        trashFile.failingWrites = 1
        assertEquals(0, app.purgeExpiredTrash())
        assertEquals(30, app.trashRemainingDays(app.state.trashedNotes.single()))
        assertEquals(0, app.purgeExpiredTrash())
        assertEquals(20, app.trashRemainingDays(app.state.trashedNotes.single()))
        assertEquals(0, app.purgeExpiredTrash())
        assertEquals(20, app.trashRemainingDays(app.state.trashedNotes.single()))
    }

    @Test
    fun trustedElapsedRetentionPurgesAndDisablesUndo() {
        val wall = FakeClock()
        val elapsed = FakeClock(0)
        val app = NotesStore(notesFile, NotesTrash(trashFile, 30, { wall.now }, { elapsed.now }))
        val id = app.saveNew("synthetic", "body")
        app.deleteNote(id)
        assertTrue(app.state.canUndoDelete)
        wall.advance(30 * NotesTrash.DAY_MILLIS)
        elapsed.advance(30 * NotesTrash.DAY_MILLIS)
        assertEquals(1, app.purgeExpiredTrash())
        assertFalse(app.state.canUndoDelete)
        app.undoDelete()
        assertTrue(app.state.notes.isEmpty())
    }

    @Test
    fun legacyTrashWithoutClockRecordIsRetainedConservatively() {
        val wall = FakeClock()
        val old = trashItem("t-old", "n-old", "legacy", wall.now - 40 * NotesTrash.DAY_MILLIS)
        trashFile.data = """{"version":1,"items":[$old]}"""
        val app = NotesStore(notesFile, NotesTrash(trashFile, 30, { wall.now }, { 0 }))
        assertEquals("n-old", app.state.trashedNotes.single().note.id)
        assertEquals(30, app.trashRemainingDays(app.state.trashedNotes.single()))
    }

    @Test
    fun committedDeleteReportedAsFailureIsVerifiedBeforeHousekeeping() {
        val app = store()
        val id = app.saveNew("synthetic", "body")
        notesFile.failAfterWrite = true
        app.deleteNote(id)
        assertFalse(app.state.storageWriteUncertain)
        assertTrue(app.state.notes.isEmpty())
        assertEquals(1, app.state.trashedNotes.size)
        app.purgeExpiredTrash()
        assertEquals(1, store().state.trashedNotes.size)
    }

    @Test
    fun unknownDeleteWriteBlocksSameSessionDestructionUntilRestart() {
        val app = store()
        val id = app.saveNew("synthetic", "body")
        notesFile.failAfterWrite = true
        notesFile.failReadAfterWrite = true
        app.deleteNote(id)
        assertTrue(app.state.storageWriteUncertain)
        val protectedTrash = trashFile.data
        app.purgeExpiredTrash()
        app.retryTrashLoad()
        assertFalse(app.emptyTrash())
        app.retrySave()
        assertEquals(protectedTrash, trashFile.data)
        notesFile.failRead = false
        app.retryLoad()
        assertTrue(app.state.storageWriteUncertain)
        val reopened = store()
        assertTrue(reopened.state.notes.isEmpty())
        assertEquals(id, reopened.state.trashedNotes.single().note.id)
    }

    @Test
    fun committedTrashWriteReportedAsFailureIsVerified() {
        val app = store()
        val id = app.saveNew("synthetic", "body")
        trashFile.failAfterWrite = true
        app.deleteNote(id)
        assertTrue(app.state.notes.isEmpty())
        assertEquals(id, store().state.trashedNotes.single().note.id)
    }

    @Test
    fun blankTrashIsUnreadableAndNotOverwritten() {
        trashFile.data = " "
        val app = store()
        val id = app.saveNew("synthetic", "body")
        app.deleteNote(id)
        assertTrue(app.state.trashLoadFailed)
        assertEquals(" ", trashFile.data)
        assertEquals(id, app.state.notes.single().id)
    }

    @Test
    fun deleteMovesNoteToTrashWithoutChangingTheNotesFileFormat() {
        val store = store()
        val keep = store.saveNew("남길 메모", "본문")
        val gone = store.saveNew("버릴 메모", "검색어 포함")

        store.deleteNote(gone)

        assertEquals(listOf(keep), store.state.notes.map { it.id })
        assertEquals("버릴 메모", store.state.trashedNotes.single().note.title)
        assertEquals("메모를 휴지통으로 옮겼어요.", store.state.message)
        assertTrue(store.state.canUndoDelete)
        assertEquals(setOf(setOf("id", "title", "body", "createdAt", "updatedAt", "pinned")), noteKeysOnDisk())
        assertFalse(store.exportBackup().contains("버릴 메모"))
        store.setQuery("검색어")
        assertTrue(store.state.visibleNotes.isEmpty())
    }

    @Test
    fun trashSurvivesRestartAndRestoresOriginalNote() {
        val store = store()
        val id = store.saveNew("되살릴 메모", "본문 🌱")
        val original = store.state.notes.single()
        store.deleteNote(id)

        val reopened = store()
        val item = reopened.state.trashedNotes.single()
        assertEquals(original, item.note)
        assertTrue(reopened.restoreFromTrash(item.trashId))

        assertEquals(listOf(original), reopened.state.notes)
        assertTrue(reopened.state.trashedNotes.isEmpty())
        assertEquals("메모를 복원했어요.", reopened.state.message)
        assertEquals(listOf(original), store().state.notes)
        assertTrue(store().state.trashedNotes.isEmpty())
    }

    @Test
    fun undoDeleteRestoresNoteAndClearsItsTrashEntry() {
        val store = store()
        val id = store.saveNew("실행 취소", "본문")
        store.deleteNote(id)

        store.undoDelete()

        assertEquals(listOf(id), store.state.notes.map { it.id })
        assertTrue(store.state.trashedNotes.isEmpty())
        assertTrue(store().state.trashedNotes.isEmpty())
    }

    @Test
    fun restoringOverAnExistingDifferentNoteCreatesACopyInsteadOfOverwriting() {
        val store = store()
        val id = store.saveNew("원본", "삭제된 버전")
        val backup = store.exportBackup()
        store.deleteNote(id)
        store.importBackup(backup.replace("삭제된 버전", "다시 가져온 버전"))
        val live = store.state.notes.single()

        assertTrue(store.restoreFromTrash(store.state.trashedNotes.single().trashId))

        assertEquals(2, store.state.notes.size)
        assertEquals(live, store.state.notes.single { it.id == id })
        val copy = store.state.notes.single { it.id != id }
        assertEquals("삭제된 버전", copy.body)
        assertEquals("같은 메모가 이미 있어 사본으로 복원했어요.", store.state.message)
        assertTrue(store.state.trashedNotes.isEmpty())
    }

    @Test
    fun deletedNoteThatComesBackUnchangedWithAnImportIsRestoredByIt() {
        val store = store()
        val id = store.saveNew("같은 메모", "본문")
        val backup = store.exportBackup()
        store.deleteNote(id)

        store.importBackup(backup)

        assertEquals(1, store.state.notes.size)
        assertTrue(store.state.trashedNotes.isEmpty())
        assertTrue(NotesTrash(trashFile).items.isEmpty())
    }

    @Test
    fun anEntryIdenticalToALiveNoteIsHiddenAndCleanedUpAtStart() {
        val store = store()
        val id = store.saveNew("같은 메모", "본문")
        val backup = store.exportBackup()
        store.deleteNote(id)
        trashFile.plan += listOf(false, true) // the import is prepared, removing the restored entry fails

        store.importBackup(backup)

        assertEquals(1, store.state.notes.size)
        assertTrue(store.state.trashedNotes.isEmpty())
        assertEquals(1, NotesTrash(trashFile).items.size)
        store()
        assertTrue(NotesTrash(trashFile).items.isEmpty())
    }

    @Test
    fun deletingTheSameIdTwiceKeepsBothDeletedVersions() {
        val store = store()
        val id = store.saveNew("두 번 삭제", "첫 버전")
        val backup = store.exportBackup()
        store.deleteNote(id)
        store.importBackup(backup.replace("첫 버전", "둘째 버전"))
        store.deleteNote(id)

        assertEquals(setOf("첫 버전", "둘째 버전"), store.state.trashedNotes.map { it.note.body }.toSet())
        assertEquals(2, store.state.trashedNotes.map { it.trashId }.toSet().size)
    }

    @Test
    fun permanentDeleteAndEmptyTrashRemoveEntriesAndCancelUndo() {
        val store = store()
        val first = store.saveNew("첫째", "본문")
        val second = store.saveNew("둘째", "본문")
        store.deleteNote(first)
        store.deleteNote(second)

        val newest = store.state.trashedNotes.first()
        assertEquals("둘째", newest.note.title)
        assertTrue(store.deleteFromTrash(newest.trashId))
        assertFalse(store.state.canUndoDelete)
        assertEquals("메모를 영구 삭제했어요.", store.state.message)
        assertEquals(listOf("첫째"), store.state.trashedNotes.map { it.note.title })

        assertTrue(store.emptyTrash())
        assertTrue(store.state.trashedNotes.isEmpty())
        assertTrue(store().state.trashedNotes.isEmpty())
        assertTrue(store.state.notes.isEmpty())
    }

    @Test
    fun expiredEntriesArePurgedAtStartupAndRecentOnesKept() {
        val now = now()
        trashFile.data = verifiedTrashJson(
            trashItem("t-old", "n-old", "오래된 메모", now - 31 * NotesTrash.DAY_MILLIS, 31 * NotesTrash.DAY_MILLIS),
            trashItem("t-new", "n-new", "최근 메모", now - 29 * NotesTrash.DAY_MILLIS, 29 * NotesTrash.DAY_MILLIS),
        )

        val store = verifiedStore()

        assertEquals(listOf("최근 메모"), store.state.trashedNotes.map { it.note.title })
        assertFalse(trashFile.data!!.contains("오래된 메모"))
        assertEquals(1, store.trashRemainingDays(store.state.trashedNotes.single()))
    }

    @Test
    fun remainingDaysRoundUpAndAreClampedToTheRetentionPeriod() {
        val trash = NotesTrash(FakeFile())
        val day = NotesTrash.DAY_MILLIS
        val deletedAt = 1_800_000_000_000L
        val item = TrashedNote("t", Note("n", "", "", 0, 0), deletedAt, retentionCreditVerified = true)

        assertEquals(30, trash.remainingDays(item, deletedAt))
        assertEquals(30, trash.remainingDays(item.copy(retentionElapsedMillis = 1), deletedAt))
        assertEquals(1, trash.remainingDays(item.copy(retentionElapsedMillis = 29 * day), deletedAt))
        assertEquals(0, trash.remainingDays(item.copy(retentionElapsedMillis = 30 * day), deletedAt))
        assertTrue(trash.isExpired(item.copy(retentionElapsedMillis = 30 * day), deletedAt))
        assertFalse(trash.isExpired(item.copy(retentionElapsedMillis = 30 * day - 1), deletedAt + 30 * day))
        assertFalse(trash.isExpired(item.copy(retentionCreditVerified = false), deletedAt + 365 * day))
    }

    @Test
    fun extremeTimestampsInADamagedFileGiveConsistentResults() {
        val trash = NotesTrash(FakeFile())
        val now = 1_800_000_000_000L
        val farFuture = TrashedNote("f", Note("n", "", "", 0, 0), deletedAt = Long.MAX_VALUE)
        val farPast = TrashedNote("p", Note("n", "", "", 0, 0), deletedAt = Long.MIN_VALUE)

        assertFalse(trash.isExpired(farFuture, now))
        assertEquals(30, trash.remainingDays(farFuture, now))
        assertFalse(trash.isExpired(farPast, now)) // a reset clock, see the next test
        assertEquals(30, trash.remainingDays(farPast, now))
    }

    @Test
    fun noteDeletedWhileTheClockWasResetKeepsItsFullRetentionPeriod() {
        trashFile.data = trashJson(trashItem("t-1970", "n-1970", "시계가 초기화됐을 때 삭제", deletedAt = 5_000))

        val store = store()

        val item = store.state.trashedNotes.single()
        assertTrue(item.deletedAt >= now() - 60_000) // dated from now instead of being purged as 56 years old
        assertEquals(30, store.trashRemainingDays(item))
        assertEquals(1, store().state.trashedNotes.size)
    }

    @Test
    fun trashWriteFailureKeepsTheNoteAndOffersNoUndo() {
        val store = store()
        val id = store.saveNew("지킬 메모", "본문")
        val notesBefore = notesFile.data
        trashFile.failingWrites = 1

        store.deleteNote(id)

        assertEquals(listOf(id), store.state.notes.map { it.id })
        assertEquals(notesBefore, notesFile.data)
        assertFalse(store.state.canUndoDelete)
        assertTrue(store.state.trashedNotes.isEmpty())
        assertEquals("메모를 휴지통으로 옮기지 못했어요. 다시 시도해 주세요.", store.state.message)
    }

    @Test
    fun notesWriteFailureKeepsTheNoteAndOnlyAnUnlistedTrashCopy() {
        val store = store()
        val id = store.saveNew("지킬 메모", "본문")
        val notesBefore = notesFile.data
        notesFile.failingWrites = 1

        store.deleteNote(id)

        assertEquals(listOf(id), store.state.notes.map { it.id })
        assertEquals(notesBefore, notesFile.data)
        assertTrue(store.state.trashedNotes.isEmpty()) // the copy left in the trash file is not listed
        assertEquals(1, NotesTrash(trashFile).items.size) // kept rather than rolled back
        assertFalse(store.state.canUndoDelete)
        assertTrue(store.state.saveFailed)
        val restarted = store()
        assertEquals(listOf(id), restarted.state.notes.map { it.id })
        assertTrue(NotesTrash(trashFile).items.isEmpty()) // removed at the next start
    }

    @Test
    fun failedDeleteLeavesNoGhostInTheTrashOnceTheNoteIsEdited() {
        val store = store()
        val id = store.saveNew("메모", "원래")
        notesFile.failingWrites = 1
        store.deleteNote(id)
        assertEquals(listOf(id), store.state.notes.map { it.id })

        store.updateNote(id, "메모", "고침")
        assertTrue(store.saveNote())

        assertTrue(store.state.trashedNotes.isEmpty())
        assertTrue(store().state.trashedNotes.isEmpty())
        assertTrue(NotesTrash(trashFile).items.isEmpty()) // removed at the start
    }

    @Test
    fun deletingAgainAfterAFailedDeleteKeepsOneTrashEntry() {
        val store = store()
        val id = store.saveNew("메모", "본문")
        notesFile.failingWrites = 1
        store.deleteNote(id)

        store.deleteNote(id)

        assertTrue(store.state.notes.isEmpty())
        assertEquals(1, store.state.trashedNotes.size)
        assertEquals(1, NotesTrash(trashFile).items.size)
    }

    @Test
    fun undoWhoseTrashCleanupFailsLeavesNoGhostOnceTheNoteIsEdited() {
        val store = store()
        val id = store.saveNew("메모", "원래")
        store.deleteNote(id)
        trashFile.failingWrites = 1
        store.undoDelete()
        assertEquals(listOf(id), store.state.notes.map { it.id })

        store.updateNote(id, "메모", "고침")
        assertTrue(store.saveNote())

        assertTrue(store.state.trashedNotes.isEmpty())
        assertTrue(store().state.trashedNotes.isEmpty())
    }

    @Test
    fun crashAtAnyWriteOfDeleteUndoOrRestoreNeverLosesOrDuplicatesANote() {
        val operations = listOf<Pair<String, (NotesStore) -> Unit>>(
            "delete" to { s -> s.deleteNote(s.state.notes.single { it.title == "대상" }.id) },
            "undo" to { s -> s.deleteNote(s.state.notes.single { it.title == "대상" }.id); s.undoDelete() },
            "restore" to { s ->
                s.deleteNote(s.state.notes.single { it.title == "대상" }.id)
                s.restoreFromTrash(s.state.trashedNotes.single().trashId)
            },
        )
        for ((name, operation) in operations) {
            forEveryCrashPoint { k ->
                val disk = FakeDisk()
                val notes = disk.file()
                val trash = disk.file()
                val store = NotesStore(notes, NotesTrash(trash))
                store.saveNew("다른 메모", "그대로")
                store.saveNew("대상", "본문")
                val died = disk.crashingAt(k) { operation(store) }

                val restarted = NotesStore(notes, NotesTrash(trash))
                assertEquals(1, restarted.timesShown("대상", "본문"), "$name, process died at write $k")
                assertEquals(1, restarted.timesShown("다른 메모", "그대로"), "$name, process died at write $k")
                died
            }
        }
    }

    @Test
    fun crashAtAnyWriteOfARestoreAsCopyShowsTheDeletedVersionOnce() {
        forEveryCrashPoint { k ->
            val disk = FakeDisk()
            val notes = disk.file()
            val trash = disk.file()
            val store = NotesStore(notes, NotesTrash(trash))
            val id = store.saveNew("원본", "삭제된 버전")
            val backup = store.exportBackup()
            store.deleteNote(id)
            store.importBackup(backup.replace("삭제된 버전", "다시 가져온 버전"))
            val died = disk.crashingAt(k) { store.restoreFromTrash(store.state.trashedNotes.single().trashId) }

            val restarted = NotesStore(notes, NotesTrash(trash))
            assertEquals(1, restarted.timesShown("원본", "삭제된 버전"), "process died at write $k")
            assertEquals(1, restarted.timesShown("원본", "다시 가져온 버전"), "process died at write $k")
            died
        }
    }

    @Test
    fun restoreAsCopyWhoseCleanupFailedCannotBeRepeatedIntoDuplicates() {
        val store = store()
        val id = store.saveNew("원본", "삭제된 버전")
        val backup = store.exportBackup()
        store.deleteNote(id)
        store.importBackup(backup.replace("삭제된 버전", "다시 가져온 버전"))
        val item = store.state.trashedNotes.single()
        trashFile.plan += listOf(false, true) // the entry records the copy's id, then its removal fails

        assertTrue(store.restoreFromTrash(item.trashId))
        assertTrue(store.state.trashedNotes.isEmpty()) // already restored as a copy: not listed
        assertTrue(store.restoreFromTrash(item.trashId)) // a stale button press

        assertEquals(1, store.state.notes.count { it.body == "삭제된 버전" })
        assertEquals("이미 목록에 있는 메모예요. 휴지통에서 정리했어요.", store.state.message)
        assertTrue(NotesTrash(trashFile).items.isEmpty())
    }

    @Test
    fun deletingACopyRestoredFromALeftoverEntryShowsOnlyTheNewDeletion() {
        val store = store()
        val id = store.saveNew("원본", "삭제된 버전")
        val backup = store.exportBackup()
        store.deleteNote(id)
        store.importBackup(backup.replace("삭제된 버전", "다시 가져온 버전"))
        trashFile.plan += listOf(false, true)
        assertTrue(store.restoreFromTrash(store.state.trashedNotes.single().trashId))
        val copy = store.state.notes.single { it.body == "삭제된 버전" }.id

        store.deleteNote(copy)

        assertEquals(listOf(copy), store.state.trashedNotes.map { it.note.id })
        assertEquals(1, NotesTrash(trashFile).items.size)
    }

    /** Two live notes with the same content under different ids, made with user actions only. */
    private fun NotesStore.makeTwins(): Pair<String, String> {
        val a = saveNew("회의록", "원본 내용")
        val backup = exportBackup()
        deleteNote(a)
        importBackup(backup.replace("원본 내용", "다른 기기에서 고친 내용"))
        assertTrue(restoreFromTrash(state.trashedNotes.single().trashId)) // a copy: same content, new id
        val b = state.notes.single { it.body == "원본 내용" }.id
        deleteNote(a)
        importBackup(backup)
        assertEquals(2, state.notes.count { it.body == "원본 내용" })
        return a to b
    }

    @Test
    fun aDeletedNoteStaysInTheTrashEvenWhenAnotherNoteHasTheSameContent() {
        val store = store()
        val (a, b) = store.makeTwins()

        store.deleteNote(b)

        assertTrue(store.state.trashedNotes.any { it.note.id == b && it.note.body == "원본 내용" })
        store.selectNote(a)
        store.updateNote(a, "회의록", "고친 내용") // editing the other note must not drop the deleted one
        assertTrue(store.saveNote())
        assertTrue(store.state.trashedNotes.any { it.note.id == b && it.note.body == "원본 내용" })
        val restarted = store()
        assertTrue(restarted.state.trashedNotes.any { it.note.id == b && it.note.body == "원본 내용" })
    }

    @Test
    fun aDeletedTwinSurvivesARestartFollowedByEditingTheOtherTwin() {
        val store = store()
        val (a, b) = store.makeTwins()
        store.deleteNote(b)

        val restarted = store()
        restarted.selectNote(a)
        restarted.updateNote(a, "회의록", "고친 내용")
        assertTrue(restarted.saveNote())

        assertTrue(store().state.trashedNotes.any { it.note.id == b && it.note.body == "원본 내용" })
    }

    @Test
    fun leftoverOfAChangedNoteStaysHiddenAcrossRestartsWhileTheTrashCannotBeWritten() {
        val store = store()
        val id = store.saveNew("메모", "원래")
        notesFile.failingWrites = 1
        store.deleteNote(id) // the trash write succeeds, the notes write fails: an unlisted leftover
        trashFile.failingWrites = 100 // from now on only the trash file cannot be written

        store.updateNote(id, "메모", "고침")
        assertTrue(store.saveNote())
        store.togglePinned(id)

        assertTrue(store.state.trashedNotes.isEmpty())
        assertTrue(store().state.trashedNotes.isEmpty()) // on disk, the entry names the live note
        trashFile.failingWrites = 0
        assertTrue(store().state.trashedNotes.isEmpty())
        assertTrue(NotesTrash(trashFile).items.isEmpty())
    }

    @Test
    fun restoringAnOlderDeletedVersionKeepsANewerDeletionOfTheSameNote() {
        val store = store()
        val id = store.saveNew("메모", "첫 버전")
        val backup = store.exportBackup()
        store.deleteNote(id)
        store.importBackup(backup.replace("첫 버전", "둘째 버전"))
        store.deleteNote(id)
        val older = store.state.trashedNotes.single { it.note.body == "첫 버전" }

        assertTrue(store.restoreFromTrash(older.trashId))

        assertEquals("첫 버전", store.state.notes.single().body)
        assertEquals(listOf("둘째 버전"), store.state.trashedNotes.map { it.note.body })
        assertEquals(listOf("둘째 버전"), store().state.trashedNotes.map { it.note.body })
    }

    @Test
    fun importIsHeldBackWhileTheTrashIsUnreadable() {
        val store = store()
        val id = store.saveNew("메모", "본문")
        val backup = store.exportBackup()
        store.deleteNote(id)
        trashFile.failRead = true
        store.retryTrashLoad()
        val notesBefore = notesFile.data

        store.importBackup(backup.replace("본문", "다른 버전"))

        assertEquals(notesBefore, notesFile.data)
        assertEquals("휴지통을 읽을 수 없어 메모를 가져오지 않았어요. 휴지통을 다시 불러온 뒤 시도해 주세요.", store.state.message)
        trashFile.failRead = false
        store.retryTrashLoad()
        store.importBackup(backup.replace("본문", "다른 버전"))
        assertEquals(listOf("다른 버전"), store.state.notes.map { it.body })
        assertEquals(listOf("본문"), store.state.trashedNotes.map { it.note.body }) // the deletion is kept
        assertEquals(listOf("본문"), store().state.trashedNotes.map { it.note.body })
    }

    @Test
    fun importThatCannotPrepareTheTrashChangesNothing() {
        val store = store()
        val id = store.saveNew("메모", "본문")
        val backup = store.exportBackup()
        store.deleteNote(id)
        val notesBefore = notesFile.data
        trashFile.failingWrites = 1

        store.importBackup(backup.replace("본문", "다른 버전"))

        assertEquals(notesBefore, notesFile.data)
        assertTrue(store.state.notes.isEmpty())
        assertEquals(listOf("본문"), store.state.trashedNotes.map { it.note.body })
    }

    @Test
    fun trashListsDeletionsInTheOrderTheyHappenedAndDatesThemByTheClock() {
        val ahead = now() + 365 * NotesTrash.DAY_MILLIS // saved while the clock was a year ahead
        notesFile.data = """[{"id":"ahead","title":"메모","body":"먼저 삭제","createdAt":$ahead,"updatedAt":$ahead,"pinned":false}]"""
        val store = store()
        store.deleteNote("ahead")
        val id = store.saveNew("메모", "나중에 삭제")
        store.deleteNote(id)

        assertEquals(listOf("나중에 삭제", "먼저 삭제"), store.state.trashedNotes.map { it.note.body })
        val first = store.state.trashedNotes.last()
        assertTrue(first.deletedAt <= now()) // not the note's own future timestamp
        assertEquals(0L, first.retentionElapsedMillis) // retention is counted from the deletion, not the note
    }

    @Test
    fun restoreFailureKeepsTheTrashEntry() {
        val store = store()
        val id = store.saveNew("복원 실패", "본문")
        store.deleteNote(id)
        val item = store.state.trashedNotes.single()
        notesFile.failingWrites = 1

        assertFalse(store.restoreFromTrash(item.trashId))

        assertTrue(store.state.notes.isEmpty())
        assertEquals(listOf(item), store.state.trashedNotes)
        // After a restart only the retention credit may have grown (by the real time that passed).
        assertEquals(listOf(item.trashId to item.note), store().state.trashedNotes.map { it.trashId to it.note })
    }

    @Test
    fun restoreWhoseTrashCleanupFailsIsCompletedAtNextStart() {
        val store = store()
        val id = store.saveNew("정리 실패", "본문")
        store.deleteNote(id)
        trashFile.failingWrites = 1

        assertTrue(store.restoreFromTrash(store.state.trashedNotes.single().trashId))
        assertEquals("메모를 복원했지만 휴지통 목록을 정리하지 못했어요.", store.state.message)

        val restarted = store()
        assertEquals(listOf(id), restarted.state.notes.map { it.id })
        assertTrue(restarted.state.trashedNotes.isEmpty())
    }

    @Test
    fun restoreWhoseTrashCleanupFailsLeavesNoGhostOncePinned() {
        val store = store()
        val id = store.saveNew("정리 실패", "본문")
        store.deleteNote(id)
        trashFile.failingWrites = 1
        assertTrue(store.restoreFromTrash(store.state.trashedNotes.single().trashId))

        store.togglePinned(id) // even a pin change would make the leftover entry differ from the note

        assertTrue(store.state.trashedNotes.isEmpty())
        assertTrue(store().state.trashedNotes.isEmpty())
    }

    @Test
    fun purgeExpiredTrashCountsOnlyExpiredEntries() {
        val now = now()
        val live = """{"id":"n-live","title":"살아 있음","body":"b","createdAt":1,"updatedAt":2,"pinned":false}"""
        notesFile.data = "[$live]"
        trashFile.data = verifiedTrashJson(
            trashItem("t-old", "n-old", "오래됨", now - 31 * NotesTrash.DAY_MILLIS, 31 * NotesTrash.DAY_MILLIS),
            """{"trashId":"t-copy","note":$live,"deletedAt":$now}""",
        )
        trashFile.failingWrites = 1 // the clean-up at startup fails
        val store = verifiedStore()
        assertEquals(2, NotesTrash(trashFile).items.size)

        assertEquals(1, store.purgeExpiredTrash())

        assertTrue(NotesTrash(trashFile).items.isEmpty())
    }

    @Test
    fun unreadableTrashIsNeverOverwrittenAndHoldsBackDeletion() {
        trashFile.data = "{not json"
        val store = store()
        val id = store.saveNew("보존", "본문")

        store.deleteNote(id)

        assertTrue(store.state.trashLoadFailed)
        assertEquals(listOf(id), store.state.notes.map { it.id })
        assertEquals("{not json", trashFile.data)
        assertEquals("휴지통을 읽을 수 없어 메모를 삭제하지 않았어요.", store.state.message)
        assertFalse(store.emptyTrash())
        assertEquals("{not json", trashFile.data)
    }

    @Test
    fun unreadableTrashIsReplacedOnlyWhenTheUserGivesItUp() {
        trashFile.data = "{not json"
        val store = store()
        val id = store.saveNew("지울 메모", "본문")
        store.retryTrashLoad()
        assertEquals("{not json", trashFile.data)

        assertTrue(store.discardUnreadableTrash())

        assertFalse(store.state.trashLoadFailed)
        assertEquals("휴지통을 초기화했어요.", store.state.message)
        store.deleteNote(id)
        assertTrue(store.state.notes.isEmpty())
        assertEquals(listOf("지울 메모"), store().state.trashedNotes.map { it.note.title })
    }

    @Test
    fun newerTrashFormatIsNotOverwritten() {
        val newer = """{"version":2,"items":[]}"""
        trashFile.data = newer
        val store = store()
        val id = store.saveNew("보존", "본문")

        store.deleteNote(id)

        assertTrue(store.state.trashLoadFailed)
        assertEquals(newer, trashFile.data)
        assertEquals(1, store.state.notes.size)
    }

    @Test
    fun duplicateTrashIdsAreRejectedAsCorruption() {
        val now = now()
        trashFile.data = trashJson(trashItem("same", "a", "가", now), trashItem("same", "b", "나", now))

        assertTrue(store().state.trashLoadFailed)
    }

    @Test
    fun retryTrashLoadRecoversAfterATemporaryReadError() {
        val id = store().saveNew("메모", "본문")
        store().deleteNote(id)
        trashFile.failRead = true
        val store = store()
        assertTrue(store.state.trashLoadFailed)

        trashFile.failRead = false
        store.retryTrashLoad()

        assertFalse(store.state.trashLoadFailed)
        assertEquals(1, store.state.trashedNotes.size)
    }

    @Test
    fun unreadableNotesFileSkipsTrashHousekeeping() {
        val old = trashJson(trashItem("t-old", "n-old", "오래된 메모", now() - 40 * NotesTrash.DAY_MILLIS))
        trashFile.data = old
        notesFile.data = "{broken"

        val store = store()

        assertTrue(store.state.loadFailed)
        assertEquals(old, trashFile.data)
        assertFalse(store.restoreFromTrash("t-old"))
        assertFalse(store.deleteFromTrash("t-old"))
        assertFalse(store.emptyTrash())
        assertEquals(old, trashFile.data)
    }

    @Test
    fun storeWithoutTrashKeepsPermanentDeleteAndUndo() {
        val storage = FakeFile()
        val store = NotesStore(storage)
        val id = store.saveNew("영구 삭제", "본문")

        store.deleteNote(id)

        assertFalse(store.state.trashEnabled)
        assertEquals("메모를 삭제했어요.", store.state.message)
        assertTrue(store.state.notes.isEmpty())
        assertTrue(store.state.canUndoDelete)
        assertFalse(store.restoreFromTrash("anything"))
        store.undoDelete()
        assertEquals(listOf(id), NotesStore(storage).state.notes.map { it.id })
    }

    @Test
    fun legacyNotesFileAndBackupStillLoadWithTrashEnabled() {
        notesFile.data = """[{"id":"11111111-1111-4111-8111-111111111111","title":"예전 메모","body":"본문",""" +
            """"createdAt":1700000000000,"updatedAt":1700000000123}]"""
        val store = store()
        assertEquals("예전 메모", store.state.notes.single().title)
        assertFalse(store.state.notes.single().pinned)

        store.importBackup(
            """[{"id":"22222222-2222-4222-8222-222222222222","title":"백업","body":"첫 줄\n둘째 줄",""" +
                """"createdAt":1700000000456,"updatedAt":1700000000789,"pinned":true}]""",
        )

        assertEquals(2, store.state.notes.size)
        assertTrue(store.state.trashedNotes.isEmpty())
        assertEquals(setOf(setOf("id", "title", "body", "createdAt", "updatedAt", "pinned")), noteKeysOnDisk())
    }

    @Test
    fun trashLeavesTheEditorAndUnsavedDraftUntouchedWhenRestoring() {
        val store = store()
        val gone = store.saveNew("휴지통", "본문")
        store.deleteNote(gone)
        val editing = store.saveNew("편집 중", "원래")
        store.updateNote(editing, "편집 중", "저장 안 함")

        assertTrue(store.restoreFromTrash(store.state.trashedNotes.single().trashId))

        assertEquals(editing, store.state.activeNote?.id)
        assertEquals("저장 안 함", store.state.activeNote?.body)
        assertTrue(store.state.hasUnsavedChanges)
        assertNotNull(store.state.notes.find { it.id == gone })
        assertEquals("원래", store.state.notes.single { it.id == editing }.body)
    }
}
