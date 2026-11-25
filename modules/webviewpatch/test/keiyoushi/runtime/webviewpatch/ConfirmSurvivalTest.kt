package keiyoushi.runtime.webviewpatch

import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * [confirmSurvival], which promotes an applied patch to OK: with no run it promotes before [Entry.apply]
 * returns (else the build stays unconfirmed and later launches blocklist it), and with a run it promotes
 * once the run ends, never on the thread that completed the run.
 */
class ConfirmSurvivalTest {

    /** A pending record that one promotion takes, like [SharedState.takePending]. */
    private class Pending {
        @Volatile var set = true
        val promotions = AtomicInteger(0)
        val thread = AtomicReference<Thread?>(null)
        val done = CountDownLatch(1)
        fun promote() {
            if (!set) return
            set = false
            promotions.incrementAndGet()
            thread.set(Thread.currentThread())
            done.countDown()
        }
    }

    @Test
    fun `with no run, the patch is promoted before the call returns`() {
        val p = Pending()
        runBlocking { confirmSurvival(null, { p.set }, p::promote) }
        assertEquals("promoted without a run", 1, p.promotions.get())
    }

    @Test
    fun `with a run, the patch is promoted only after the run ends, off the completing thread`() {
        val p = Pending()
        val run = Job()
        runBlocking { confirmSurvival(run, { p.set }, p::promote) }
        assertEquals("nothing promotes while the run is live", 0, p.promotions.get())

        run.complete()
        assertTrue("promoted after the run ended", p.done.await(5, TimeUnit.SECONDS))
        assertEquals(1, p.promotions.get())
        assertNotNull(p.thread.get())
        assertNotEquals("the store write never runs on the thread that ended the run", Thread.currentThread(), p.thread.get())
    }

    @Test
    fun `nothing pending means no hook and no promotion`() {
        val p = Pending().apply { set = false }
        val run = Job()
        runBlocking { confirmSurvival(run, { p.set }, p::promote) }
        run.complete()
        assertEquals(0, p.promotions.get())
        assertNull(p.thread.get())
    }
}
