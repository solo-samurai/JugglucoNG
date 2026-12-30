package tk.glucodata.ui

import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class CloneSerialWorkRunnerTests {
    @Test
    fun reconnectWaitsForCurrentUiActionAndCoalescesTapsThroughCompletion() {
        val main = ArrayDeque<() -> Unit>()
        val worker = ArrayDeque<Runnable>()
        val events = mutableListOf<String>()
        val runner = CloneSerialWorkRunner(Executor { worker.add(it) }, { main.add(it) }, { throw it })

        events += "delete old sender"
        assertTrue(runner.start(deferSubmission = true, work = { events += "reset" },
            onFinished = { assertTrue(it); assertTrue(runner.running); events += "finished" }))
        events += "create replacement"
        assertTrue(runner.running)
        assertTrue(worker.isEmpty())
        fun duplicate() = runner.start(work = { fail("overlapping mutation") }, onFinished = { fail("duplicate completion") })
        assertFalse(duplicate())

        main.removeFirst().invoke()
        assertEquals(1, worker.size)
        assertFalse(duplicate())
        worker.removeFirst().run()
        assertEquals(listOf("delete old sender", "create replacement", "reset"), events)
        assertTrue(runner.running)
        assertFalse(duplicate())
        main.removeFirst().invoke()
        assertFalse(runner.running)
        assertEquals(listOf("delete old sender", "create replacement", "reset", "finished"), events)
        assertTrue(duplicateSafe(runner))
    }

    private fun duplicateSafe(runner: CloneSerialWorkRunner) =
        runner.start(work = {}, onFinished = {})

    @Test
    fun blockedNativeResetDoesNotBlockMainAndCompletionWaitsForWorker() {
        val executor = Executors.newSingleThreadExecutor()
        val main = LinkedBlockingQueue<() -> Unit>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val errors = mutableListOf<Throwable>()
        val events = mutableListOf<String>()
        val caller = Thread.currentThread()
        val runner = CloneSerialWorkRunner(executor, { main.add(it) }, { errors += it })
        try {
            assertTrue(runner.start(
                desired = false,
                prepare = { assertSame(caller, Thread.currentThread()); events += "close gate" },
                work = {
                    assertNotSame(caller, Thread.currentThread())
                    events += "native teardown"
                    events += "after native"
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    events += "reset returned"
                },
                onFinished = {
                    assertTrue(it)
                    assertSame(caller, Thread.currentThread())
                    assertEquals(false, runner.desiredEnabled)
                    assertTrue(runner.running)
                    events += "main finished"
                },
            ))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(false, runner.desiredEnabled)
            assertTrue(runner.running)
            assertFalse(duplicateSafe(runner))
            assertTrue(main.isEmpty())
            release.countDown()
            assertNotNull(main.poll(5, TimeUnit.SECONDS)?.apply { invoke() })
            assertFalse(runner.running)
            assertNull(runner.desiredEnabled)
            assertTrue(errors.isEmpty())
            assertEquals(listOf("close gate", "native teardown", "after native", "reset returned", "main finished"), events)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun oldCardCannotActOnTheHostThatMovesIntoItsDeletedSlot() {
        val main = ArrayDeque<() -> Unit>()
        val worker = ArrayDeque<Runnable>()
        val runner = CloneSerialWorkRunner(Executor { worker.add(it) }, { main.add(it) }, { throw it })
        val nativeHosts = mutableListOf("deleted", "remaining")
        val actedOn = mutableListOf<String>()
        fun renderedAction(index: Int, revision: Long): () -> Unit = {
            if (runner.canUseSnapshot(revision)) actedOn += nativeHosts[index]
        }
        val originalRevision = runner.snapshotRevision
        val oldCard = renderedAction(0, originalRevision)
        assertTrue(runner.canUseSnapshot(originalRevision))

        // One main event: native delete shifts index 1 into slot 0, then schedules reset.
        nativeHosts.removeAt(0)
        assertTrue(runner.start(deferSubmission = true, work = {}, onFinished = {}))
        oldCard()
        main.removeFirst().invoke()
        worker.removeFirst().run()
        oldCard()
        main.removeFirst().invoke()
        assertFalse(runner.running)
        // The worker is finished, but the list has not been reloaded.
        assertFalse(runner.canUseSnapshot(originalRevision))
        oldCard()
        assertTrue(actedOn.isEmpty())

        // The UI's immediate completion-triggered reload reads the compacted roster.
        val refreshedRevision = runner.snapshotRevision
        assertEquals(listOf("remaining"), nativeHosts)
        val newCard = renderedAction(0, refreshedRevision)
        oldCard() // a callback retained by the old composition must still fail
        newCard()
        assertEquals(listOf("remaining"), actedOn)
    }

    @Test
    fun failedPreparationAndNativeWorkReleaseBusyWithoutFalseSuccess() {
        val main = ArrayDeque<() -> Unit>()
        val worker = ArrayDeque<Runnable>()
        val errors = mutableListOf<Throwable>()
        val results = mutableListOf<Boolean>()
        val runner = CloneSerialWorkRunner(Executor { worker.add(it) }, { main.add(it) }, { errors.add(it) })
        assertFalse(runner.start(
            desired = false,
            prepare = { error("prepare failed") },
            work = { fail("must not enter native teardown") },
            onFinished = { results += it },
        ))
        assertTrue(worker.isEmpty())
        assertFalse(runner.running)
        assertNull(runner.desiredEnabled)

        assertTrue(runner.start(work = { error("native failed") }, onFinished = { results += it }))
        worker.removeFirst().run()
        assertTrue(runner.running)
        assertEquals(listOf(false), results)
        main.removeFirst().invoke()
        assertFalse(runner.running)
        assertEquals(listOf(false, false), results)
        assertEquals(2, errors.size)
    }
}
