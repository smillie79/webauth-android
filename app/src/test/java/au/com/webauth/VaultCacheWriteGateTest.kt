package au.com.webauth

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultCacheWriteGateTest {
    @Test
    fun staleRevisionIsRejectedAfterInvalidate() = runBlocking {
        val gate = VaultCacheWriteGate()
        val oldRevision = gate.currentRevision()
        val events = mutableListOf<String>()

        gate.invalidate()

        val saved = gate.saveIfCurrent(oldRevision, { true }) { events.add("stale") }
        assertFalse(saved)
        assertTrue(events.isEmpty())
    }

    @Test
    fun currentRevisionSavesAndReturnsTrue() = runBlocking {
        val gate = VaultCacheWriteGate()
        val revision = gate.currentRevision()
        var saved = false

        val result = gate.saveIfCurrent(revision, { true }) { saved = true }

        assertTrue(result)
        assertTrue(saved)
    }

    @Test
    fun stillValidFalsePreventsSave() = runBlocking {
        val gate = VaultCacheWriteGate()
        val revision = gate.currentRevision()
        var saved = false

        val result = gate.saveIfCurrent(revision, { false }) { saved = true }

        assertFalse(result)
        assertFalse(saved)
    }

    @Test
    fun deleteWriteWaitsForInFlightWriteAndFinishesLast() = runBlocking {
        val gate = VaultCacheWriteGate()
        val revision = gate.currentRevision()
        val writerStarted = CompletableDeferred<Unit>()
        val releaseWriter = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()

        val oldWriter = launch(Dispatchers.Default) {
            gate.saveIfCurrent(revision, { true }) {
                events.add("old-start")
                writerStarted.complete(Unit)
                runBlocking { releaseWriter.await() }
                events.add("old-end")
            }
        }
        writerStarted.await()

        val deleteWriter = launch(Dispatchers.Default) {
            gate.saveNow({ true }) { events.add("delete") }
        }
        // give the delete writer a chance to invalidate and queue on the lock
        delay(50)
        releaseWriter.complete(Unit)
        oldWriter.join()
        deleteWriter.join()

        assertEquals(listOf("old-start", "old-end", "delete"), events)
        assertTrue(gate.currentRevision() > revision)
    }

    @Test
    fun saveNowSkipsWhenSessionIsNoLongerValid() = runBlocking {
        val gate = VaultCacheWriteGate()
        var saved = false

        val result = gate.saveNow({ false }) { saved = true }

        assertFalse(result)
        assertFalse(saved)
        assertEquals(1L, gate.currentRevision())
    }
}
