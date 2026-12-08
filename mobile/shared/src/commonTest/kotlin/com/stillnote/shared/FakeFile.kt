package com.stillnote.shared

/** In-memory stand-in for one app file, with fault injection (storage full, unreadable file, process death). */
internal class FakeFile(var data: String? = null, private val disk: FakeDisk? = null) : NotesStorage {
    /** Number of upcoming writes that fail, as when storage is full. */
    var failingWrites = 0
    /** Per-write plan consumed before [failingWrites]: true fails that write, false lets it succeed. */
    val plan = ArrayDeque<Boolean>()
    var failRead = false
    var failAfterWrite = false
    var failReadAfterWrite = false
    var writes = 0
        private set

    override fun read(): String? {
        if (failRead) error("read unavailable")
        return data
    }

    override fun write(content: String) {
        disk?.beforeWrite()
        if (plan.isNotEmpty()) {
            if (plan.removeFirst()) error("disk full")
        } else if (failingWrites > 0) {
            failingWrites--
            error("disk full")
        }
        writes++
        data = content
        disk?.afterWrite()
        if (failAfterWrite) {
            failAfterWrite = false
            if (failReadAfterWrite) failRead = true
            error("write committed before failure")
        }
    }
}

/** The process dying at a write. An [Error], so the store's handling of failed writes never sees it. */
internal class SimulatedCrash : Error("simulated process death")

/** The files of one device, sharing a count of write attempts so the process can die at any of them. */
internal class FakeDisk {
    private var attempts = 0
    private var crashAt = Int.MAX_VALUE
    private var crashAfter = Int.MAX_VALUE

    fun file(data: String? = null) = FakeFile(data, this)

    fun beforeWrite() {
        if (attempts >= crashAt) throw SimulatedCrash()
        attempts++
    }

    fun afterWrite() {
        if (attempts - 1 >= crashAfter) throw SimulatedCrash()
    }

    fun crashingAfter(k: Int, operation: () -> Unit): Boolean {
        crashAfter = attempts + k
        return try {
            operation()
            false
        } catch (_: SimulatedCrash) {
            true
        } finally {
            crashAfter = Int.MAX_VALUE
        }
    }

    /** Runs [operation] with the process dying at its [k]-th write (0-based). Returns true if it died. */
    fun crashingAt(k: Int, operation: () -> Unit): Boolean {
        crashAt = attempts + k
        return try {
            operation()
            false
        } catch (_: SimulatedCrash) {
            true
        } finally {
            crashAt = Int.MAX_VALUE
        }
    }
}

/**
 * Repeats [scenario] for k = 0, 1, 2, … while it reports that the process died, so that every write of the
 * operation under test is once the point of death, followed by one run that completes.
 */
internal fun forEveryCrashPoint(scenario: (k: Int) -> Boolean) {
    var k = 0
    while (scenario(k)) {
        k++
        check(k < 50) { "the operation never completed" }
    }
}

/** Manually advanced epoch-millisecond clock. */
internal class FakeClock(var now: Long = 1_800_000_000_000L) {
    fun advance(millis: Long) {
        now += millis
    }
}
