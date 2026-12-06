package idv.markkuo.cscblebridge.service.ant

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 2. point of the review: no reconnect after a timeout or a lost signal. */
class SearchKeeperTest {
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val opened = Collections.synchronizedList(ArrayList<Int>())
    private val closed = AtomicInteger()
    private val keeper = SearchKeeper(executor, 50) { n ->
        opened.add(n)
        AutoCloseable { closed.incrementAndGet() }
    }

    @After
    fun tearDown() {
        executor.shutdownNow()
    }

    private fun waitFor(cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 2000
        while (!cond() && System.currentTimeMillis() < end) Thread.sleep(5)
    }

    /** Let any pending retry run (or not). */
    private fun settle() = Thread.sleep(200)

    @Test
    fun searchTimeoutStartsANewWildcardSearch() {
        keeper.start()
        keeper.onLost()
        waitFor { opened.size == 2 }
        assertEquals(listOf(0, 0), opened.toList())
        assertEquals(1, closed.get())
    }

    @Test
    fun lostSignalReconnectsToTheSameSensor() {
        keeper.start()
        keeper.onConnected(12345)
        keeper.onLost()
        waitFor { opened.size == 2 }
        assertEquals(listOf(0, 12345), opened.toList())
    }

    @Test
    fun manyLostEventsGiveOneRetry() {
        keeper.start()
        repeat(10) { keeper.onLost() }
        settle()
        assertEquals(2, opened.size)
    }

    @Test
    fun noRetryAfterStop() {
        keeper.start()
        keeper.onLost()
        keeper.stop()
        settle()
        keeper.onLost()
        settle()
        assertEquals(listOf(0), opened.toList())
        assertEquals(1, closed.get())
    }

    /** Closing the old handle may itself report "lost"; that must not start a retry loop. */
    @Test
    fun lostReportedWhileClosingDoesNotLoop() {
        val ex = Executors.newSingleThreadScheduledExecutor()
        val opens = Collections.synchronizedList(ArrayList<Int>())
        var k: SearchKeeper? = null
        k = SearchKeeper(ex, 50) { n ->
            opens.add(n)
            AutoCloseable { k?.onLost() }
        }
        try {
            k.start()
            k.onLost()
            Thread.sleep(500)
            assertEquals(2, opens.size)
        } finally {
            k.stop()
            ex.shutdownNow()
        }
    }

    @Test
    fun stopDuringRetryLeavesNothingOpen() {
        val ex = Executors.newSingleThreadScheduledExecutor()
        val open = AtomicInteger()
        val k = SearchKeeper(ex, 0) { _ ->
            Thread.sleep(20) // slow plugin call
            open.incrementAndGet()
            AutoCloseable { open.decrementAndGet() }
        }
        try {
            repeat(20) {
                k.start()
                k.onLost()
                Thread.sleep((it % 4).toLong() * 10)
                k.stop()
            }
            ex.shutdown()
            assertTrue(ex.awaitTermination(2, TimeUnit.SECONDS))
            assertEquals(0, open.get())
        } finally {
            ex.shutdownNow()
        }
    }
}
