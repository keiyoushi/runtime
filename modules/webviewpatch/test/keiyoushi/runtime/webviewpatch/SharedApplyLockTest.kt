package keiyoushi.runtime.webviewpatch

import keiyoushi.lib.runtime.RuntimeHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [RuntimeSharedState.applyLock]: the apply lock lives in [RuntimeHost.state], so two runtime versions in one
 * process (each with its own `Entry`) take turns instead of the second one adopting the first one's patch
 * before its self-test has a verdict.
 */
class SharedApplyLockTest {

    @Test
    fun `every reader gets the one lock, kept in the process-wide state`() {
        val lock = RuntimeSharedState.applyLock
        assertSame(lock, RuntimeSharedState.applyLock)
        assertSame("a later runtime version finds the same lock", lock, RuntimeHost.state["webviewpatch.applylock"])
    }

    @Test
    fun `each patch has its own lock, kept in the process-wide state`() {
        val locks = mapOf(
            "webviewpatch.applylock" to RuntimeSharedState.applyLock,
            "webviewpatch.nobinder.applylock" to RuntimeSharedState.noBinderApplyLock,
            "webviewpatch.blink.applylock" to RuntimeSharedState.blinkApplyLock,
        )
        for ((key, lock) in locks) assertSame(key, lock, RuntimeHost.state[key])
        assertEquals("a shared lock would deadlock if one patch ever ran inside another", 3, locks.values.toSet().size)
    }

    @Test
    fun `a second version waits for the first one's verdict instead of reporting applied`() = runBlocking {
        // Version A has written the patch and is in its self-test; version B arrives meanwhile. The patch is
        // only marked applied once A has its verdict, so B must not return before that.
        val verdict = CompletableDeferred<Unit>()
        val aStarted = CompletableDeferred<Unit>()
        val applied = AtomicBoolean(false)
        val aDone = AtomicBoolean(false)

        val a = async(Dispatchers.Default) {
            singleFlightApply(RuntimeSharedState.applyLock, applied::get) {
                aStarted.complete(Unit)
                verdict.await()
                aDone.set(true)
                "failed:self-test showed no change"
            }
        }
        aStarted.await()
        val b = async(Dispatchers.Default) {
            singleFlightApply(RuntimeSharedState.applyLock, applied::get) {
                // B runs only after A, and sees what A left: nothing live.
                assertEquals(true, aDone.get())
                "failed:self-test showed no change"
            }
        }

        delay(200)
        assertFalse("B is still waiting while A has no verdict", b.isCompleted)
        verdict.complete(Unit)
        withTimeout(5_000) {
            assertEquals("failed:self-test showed no change", a.await())
            assertEquals("B reports A's outcome, not an early applied", "failed:self-test showed no change", b.await())
        }
    }
}
