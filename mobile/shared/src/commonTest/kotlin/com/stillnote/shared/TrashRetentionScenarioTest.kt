package com.stillnote.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Long-term retention on a simulated device with three clocks: the wall clock (the user can set it), the
 * process's monotonic clock and the since-boot clock (restarts at reboot, counts sleep). The rule under test:
 * never remove a note earlier than 30 real days after it was deleted; removing it later is acceptable.
 */
class TrashRetentionScenarioTest {
    private val day = NotesTrash.DAY_MILLIS
    private val start = 1_800_000_000_000L
    private val notesFile = FakeFile()
    private val trashFile = FakeFile()
    private var wall = start
    private var real = start // true time, for assertions only
    private var monotonic = 0L
    private var uptime = 100 * day
    private var adapterAvailable = true
    private var adapterThrows = false

    private val bootClock = TrashElapsedClock {
        if (adapterThrows) error("unavailable")
        if (adapterAvailable) TrashElapsedReading("synthetic-uptime", uptime) else null
    }

    /** Time really passes: every clock moves. */
    private fun pass(millis: Long) {
        wall += millis
        real += millis
        monotonic += millis
        uptime += millis
    }

    private fun reboot() {
        uptime = 0
    }

    private fun launch() = NotesStore(notesFile, NotesTrash(trashFile, 30, { wall }, { monotonic }, bootClock))

    private fun NotesStore.saveNew(body: String): String {
        val id = assertNotNull(createNote())
        updateNote(id, "메모", body)
        assertTrue(saveNote())
        return id
    }

    private fun NotesStore.has(body: String) = state.trashedNotes.any { it.note.body == body }

    /** Deletes a note and returns the real time of the deletion. */
    private fun deleteNew(body: String): Long {
        val app = launch()
        app.deleteNote(app.saveNew(body))
        assertTrue(app.has(body))
        return real
    }

    @Test
    fun launchingEvery14DaysOnTheSameBootRemovesTheNoteAfter30Days() {
        deleteNew("2주 간격")
        pass(14 * day)
        assertTrue(launch().has("2주 간격"))
        pass(14 * day)
        val day28 = launch()
        assertTrue(day28.has("2주 간격"))
        assertEquals(2, day28.trashRemainingDays(day28.state.trashedNotes.single()))
        pass(14 * day)
        assertFalse(launch().has("2주 간격"))
    }

    @Test
    fun withoutAnySinceBootClockLongGapsAreNotCreditedSoTheNoteStays() {
        adapterAvailable = false
        deleteNew("증빙 없음")
        repeat(5) {
            pass(14 * day)
            val app = launch()
            assertTrue(app.has("증빙 없음")) // documented limit: kept longer, never removed early
            assertTrue(app.state.trashRetentionDeferred)
        }
    }

    @Test
    fun thirtyAndSixtyDaysWithoutUsingTheAppOnTheSameBoot() {
        deleteNew("30일")
        pass(29 * day)
        assertTrue(launch().has("30일"))
        pass(1 * day)
        assertFalse(launch().has("30일"))

        deleteNew("60일")
        pass(60 * day)
        assertFalse(launch().has("60일"))
    }

    @Test
    fun aRebootDuringALongAbsenceCreditsOnlyTheProvenTime() {
        val deletedAt = deleteNew("재부팅")
        pass(50 * day)
        reboot()
        pass(10 * day) // 60 real days, but only the 10 days since the reboot are proven
        val app = launch()
        assertTrue(app.has("재부팅"))
        assertEquals(20, app.trashRemainingDays(app.state.trashedNotes.single()))
        pass(20 * day)
        assertFalse(launch().has("재부팅"))
        assertTrue(real - deletedAt >= 30 * day)
    }

    @Test
    fun aShortRebootGapCreditsOnlyTheProvenPostBootTime() {
        deleteNew("짧은 재부팅")
        pass(2 * day)
        reboot()
        pass(60_000)
        val app = launch()
        assertEquals(60_000L, app.state.trashedNotes.single().retentionElapsedMillis)
        assertEquals(30, app.trashRemainingDays(app.state.trashedNotes.single()))
    }

    @Test
    fun repeatedShortForwardJumpsAcrossRebootsNeverCauseEarlyExpiry() {
        val deleted = deleteNew("reboot wall jump")
        repeat(12) {
            reboot()
            pass(60_000)
            wall += 6 * day
            val app = launch()
            assertTrue(app.has("reboot wall jump"))
            assertTrue(app.state.trashedNotes.single().retentionElapsedMillis!! <= real - deleted)
        }
    }

    @Test
    fun repeatedShortForwardJumpsWithoutUptimeNeverCauseEarlyExpiry() {
        adapterAvailable = false
        val deleted = deleteNew("missing uptime wall jump")
        repeat(12) {
            pass(60_000)
            wall += 6 * day
            val app = launch()
            assertTrue(app.has("missing uptime wall jump"))
            assertEquals(0L, app.state.trashedNotes.single().retentionElapsedMillis)
        }
        assertTrue(real - deleted < day)
    }

    @Test
    fun oldUnverifiedCreditCannotAuthorizeExpiry() {
        val note = """{"id":"n","title":"t","body":"old credit","createdAt":1,"updatedAt":2,"pinned":false}"""
        trashFile.data = """{"version":1,"items":[{"trashId":"t1","note":$note,"deletedAt":${start - 40 * day},"retentionElapsedMillis":${30 * day}}],"lastSeenAt":$start,"bootSession":"synthetic-uptime","bootElapsedMillis":$uptime}"""
        val app = launch()
        assertTrue(app.has("old credit"))
        assertEquals(0L, app.state.trashedNotes.single().retentionElapsedMillis)
        assertTrue(app.state.trashedNotes.single().retentionCreditVerified)
        pass(14 * day)
        val next = launch()
        assertEquals(16, next.trashRemainingDays(next.state.trashedNotes.single()))
    }

    @Test
    fun aTimeZoneChangeDoesNotChangeAnything() {
        deleteNew("시간대")
        pass(day)
        // Epoch milliseconds do not depend on the time zone: nothing to change but the display.
        val app = launch()
        assertEquals(29, app.trashRemainingDays(app.state.trashedNotes.single()))
        assertFalse(app.state.trashRetentionDeferred)
    }

    @Test
    fun theClockSetSixtyDaysAheadNeverRemovesTheNoteEarly() {
        val deletedAt = deleteNew("60일 앞당김")
        pass(60_000)
        wall += 60 * day
        val app = launch()
        assertTrue(app.has("60일 앞당김"))
        assertTrue(app.state.trashRetentionDeferred)
        assertEquals(0, app.purgeExpiredTrash())
        // Every later launch while the clock stays ahead credits only the proven time.
        repeat(3) {
            pass(day)
            assertTrue(launch().has("60일 앞당김"))
        }
        assertTrue(real - deletedAt < 30 * day)
    }

    @Test
    fun aClockMovedBackPausesRemovalAndResumesWithoutEarlyRemoval() {
        val deletedAt = deleteNew("역행")
        pass(20 * day)
        assertTrue(launch().has("역행"))
        wall -= 15 * day
        pass(day)
        val behind = launch()
        assertTrue(behind.has("역행"))
        assertTrue(behind.state.trashRetentionDeferred)
        wall += 15 * day // corrected
        pass(day)
        assertTrue(launch().has("역행"))
        while (launch().has("역행")) pass(day)
        assertTrue(real - deletedAt >= 30 * day)
    }

    @Test
    fun aNoteDeletedWhileTheClockWasBehindNeverExpiresEarlyAfterTheClockIsFixed() {
        deleteNew("먼저 삭제")
        pass(10 * day)
        assertTrue(launch().has("먼저 삭제"))
        wall -= 40 * day // reset to an older date
        pass(60_000)
        val deletedAt = deleteNew("역행 중 삭제")
        pass(60_000)
        wall = real // the clock is fixed
        while (launch().has("역행 중 삭제")) {
            pass(day)
            assertTrue(real - deletedAt < 200 * day)
        }
        assertTrue(real - deletedAt >= 30 * day)
    }

    @Test
    fun aFutureDateThenBackToTheRealDateNeverRemovesEarly() {
        val deletedAt = deleteNew("미래 갔다 복귀")
        pass(60_000)
        wall += 40 * day
        assertTrue(launch().has("미래 갔다 복귀"))
        wall = real + 60_000
        pass(60_000)
        while (launch().has("미래 갔다 복귀")) {
            pass(day)
            assertTrue(real - deletedAt < 200 * day)
        }
        assertTrue(real - deletedAt >= 30 * day)
    }

    @Test
    fun repeatedSmallForwardClockChangesAreBoundedByTheSinceBootClock() {
        val deletedAt = deleteNew("반복 변경")
        repeat(10) {
            pass(10 * 60_000)
            wall += 7 * day // the user keeps moving the clock a week ahead
            assertTrue(launch().has("반복 변경"))
        }
        assertTrue(real - deletedAt < day)
    }

    @Test
    fun anUnavailableSinceBootClockDoesNotCreditWallOnlyGaps() {
        adapterThrows = true
        deleteNew("증빙 오류")
        pass(5 * day)
        val app = launch()
        assertEquals(30, app.trashRemainingDays(app.state.trashedNotes.single()))
        pass(10 * day)
        assertEquals(30, launch().let { it.trashRemainingDays(it.state.trashedNotes.single()) })
    }

    @Test
    fun aFailedBookkeepingWriteNeverCreditsTheSameTimeTwice() {
        deleteNew("저장 실패")
        pass(10 * day)
        trashFile.failingWrites = 1
        launch() // the clean-up write with the new credit fails
        val app = launch()
        assertEquals(20, app.trashRemainingDays(app.state.trashedNotes.single()))
    }

    @Test
    fun anOlderTrashFileWithoutRetentionCreditIsMigratedConservatively() {
        val note = """{"id":"n","title":"t","body":"구버전","createdAt":1,"updatedAt":2,"pinned":false}"""
        trashFile.data = """{"version":1,"items":[{"trashId":"t1","note":$note,"deletedAt":${start - 10 * day}}],"lastSeenAt":${start - 4 * day}}"""
        val app = launch()
        val item = app.state.trashedNotes.single()
        // Historical wall-only observations cannot prove elapsed time.
        assertEquals(30, app.trashRemainingDays(item))

        trashFile.data = """{"version":1,"items":[{"trashId":"t1","note":$note,"deletedAt":${start - 10 * day}}]}"""
        val noObservation = launch()
        assertEquals(30, noObservation.trashRemainingDays(noObservation.state.trashedNotes.single()))
    }

    @Test
    fun frequentLaunchesDoNotRewriteTheTrashFileEachTime() {
        deleteNew("잦은 실행")
        val writes = trashFile.writes
        repeat(5) {
            pass(60_000)
            launch()
        }
        assertEquals(writes, trashFile.writes)
    }
}
