package keiyoushi.runtime.webviewpatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The host-independent apply decision of the `"no-binder-drop"` patch ([NoBinderDrop]), driven off-device
 * through a fake [NoBinderOps]: a locator hit whose live window still matches plans exactly the located patch
 * bytes; a no-match or non-arm ABI writes nothing and reports `unsupported`; a window mismatch or refused write
 * reports `failed`; an already-patched site is adopted without a second write. No real memory write runs here.
 *
 * The WebShare coupling itself — that `WebShare` is in [NativeWebApis.requestedFeatures] iff the drop applied —
 * is pinned in [NativeWebApisTest]; the native reflection/WebView parts are exercised on a device.
 */
class NoBinderDropTest {

    // A 16-byte verify window whose first word (and whose last word) differ from the patch bytes, so neither
    // the standalone (site == window start) nor the inlined (site == window end - 4) adopt check false-matches.
    private val window = "3f2003d5fd7bbfa9fd0300910102030e"
    private val retPatch = "c0035fd6" // arm64 standalone RET-at-entry
    private val nopPatch = "1f2003d5" // arm64 inlined ReportBadMessage bl -> NOP
    private val bxLrPatch = "7047" // arm32 standalone bx lr-at-entry
    private val branchOverPatch = "00e0" // arm32 inlined ReportBadMessage bl -> 16-bit branch-over
    private val loadBase = 0x400000L

    private class FakeOps(
        var lib: NativeMemory.MappedLib? = NativeMemory.MappedLib(0x400000L, "/lib.so", 0L, "arm64"),
        var mapOk: Boolean = true,
        var locateResult: NoBinderResult = NoBinderResult.noMatch("default"),
    ) : NoBinderOps {
        val mem = HashMap<Long, Byte>()
        val writes = mutableListOf<Pair<Long, String>>()
        var writeAllowed = true
        var locateCalls = 0

        fun seed(addr: Long, hex: String) = hex.chunked(2).forEachIndexed { i, b -> mem[addr + i] = b.toInt(16).toByte() }

        override fun findLib(): NativeMemory.MappedLib? = lib
        override fun cheapKey(lib: NativeMemory.MappedLib): String = "cheap"
        override fun openLib(lib: NativeMemory.MappedLib): MappedImage? = if (mapOk) {
            object : MappedImage {
                override val source: ByteSource = ArrayByteSource(ByteArray(0))
                override fun sha256(): String = "S"
                override fun close() = Unit
            }
        } else {
            null
        }
        override fun locate(src: ByteSource): NoBinderResult = locateResult.also { locateCalls++ }
        override fun readMem(va: Long, len: Int): ByteArray? = ByteArray(len) { mem[va + it] ?: return null }
        override fun writeMem(va: Long, bytes: ByteArray): Boolean {
            val h = bytes.joinToString("") { "%02x".format(it) }
            writes += va to h
            if (writeAllowed) seed(va, h)
            return writeAllowed
        }
    }

    // In-memory [KvStore] standing in for the persistent per-build store; a fresh one is an empty store.
    private class MemKv : KvStore {
        private val map = HashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String) {
            map[key] = value
        }
        override fun remove(key: String) {
            map.remove(key)
        }
        override fun transact(block: KvStore.Txn.() -> Unit) {
            object : KvStore.Txn {
                override fun get(key: String): String? = map[key]
                override fun set(key: String, value: String) {
                    map[key] = value
                }
                override fun remove(key: String) {
                    map.remove(key)
                }
            }.block()
        }
    }

    @Test
    fun `standalone hit with a matching live window writes the RET at the site`() {
        val ops = FakeOps(locateResult = NoBinderResult.emit(0x1000L, window, retPatch, 0x1000L, "standalone"))
        ops.seed(loadBase + 0x1000L, window) // verifyVa == site for the standalone era
        assertEquals("applied", NoBinderDrop(ops, MemKv()).apply())
        assertEquals(listOf((loadBase + 0x1000L) to retPatch), ops.writes)
    }

    @Test
    fun `inlined hit with a matching live window NOPs the ReportBadMessage bl`() {
        // Inlined era: verifyVa sits 12 bytes before the patch site (the window ends at and includes the bl).
        val ops = FakeOps(locateResult = NoBinderResult.emit(0x2000L, window, nopPatch, 0x2000L - 12, "inlined"))
        ops.seed(loadBase + 0x2000L - 12, window)
        assertEquals("applied", NoBinderDrop(ops, MemKv()).apply())
        assertEquals(listOf((loadBase + 0x2000L) to nopPatch), ops.writes)
    }

    @Test
    fun `a locator no-match is unsupported and writes nothing`() {
        val ops = FakeOps(locateResult = NoBinderResult.noMatch("frame-scope xref sites=0"))
        val status = NoBinderDrop(ops, MemKv()).apply()
        assertTrue(status.startsWith("unsupported:"))
        assertTrue(ops.writes.isEmpty())
    }

    @Test
    fun `arm32 standalone hit writes the bx lr at the entry`() {
        val ops = FakeOps(
            lib = NativeMemory.MappedLib(0x400000L, "/lib.so", 0L, "arm32"),
            locateResult = NoBinderResult.emit(0x1000L, window, bxLrPatch, 0x1000L, "arm32-standalone"),
        )
        ops.seed(loadBase + 0x1000L, window) // verifyVa == site for the standalone era
        assertEquals("applied", NoBinderDrop(ops, MemKv()).apply())
        assertEquals(listOf((loadBase + 0x1000L) to bxLrPatch), ops.writes)
    }

    @Test
    fun `arm32 inlined hit branches over the ReportBadMessage bl`() {
        // Inlined era: verifyVa sits 12 bytes before the patch site (the window ends at and includes the bl).
        val ops = FakeOps(
            lib = NativeMemory.MappedLib(0x400000L, "/lib.so", 0L, "arm32"),
            locateResult = NoBinderResult.emit(0x2000L, window, branchOverPatch, 0x2000L - 12, "arm32-inlined"),
        )
        ops.seed(loadBase + 0x2000L - 12, window)
        assertEquals("applied", NoBinderDrop(ops, MemKv()).apply())
        assertEquals(listOf((loadBase + 0x2000L) to branchOverPatch), ops.writes)
    }

    @Test
    fun `an arm32 no-match (unsupported era) is unsupported and writes nothing`() {
        val ops = FakeOps(
            lib = NativeMemory.MappedLib(0x400000L, "/lib.so", 0L, "arm32"),
            locateResult = NoBinderResult.noMatch("frame-scope string copies=0"),
        )
        val status = NoBinderDrop(ops, MemKv()).apply()
        assertTrue(status.startsWith("unsupported:"))
        assertTrue(ops.writes.isEmpty())
    }

    @Test
    fun `an unsupported ABI is reported before any locate`() {
        val ops = FakeOps(lib = NativeMemory.MappedLib(0x400000L, "/lib.so", 0L, "x86_64"))
        val status = NoBinderDrop(ops, MemKv()).apply()
        assertTrue(status.startsWith("unsupported:"))
        assertEquals(0, ops.locateCalls)
        assertTrue(ops.writes.isEmpty())
    }

    @Test
    fun `a live window that no longer matches fails and writes nothing`() {
        val ops = FakeOps(locateResult = NoBinderResult.emit(0x1000L, window, retPatch, 0x1000L, "standalone"))
        ops.seed(loadBase + 0x1000L, "deadbeeffd7bbfa9fd0300910102030e") // first word differs from the window
        assertEquals("failed:verify window did not match", NoBinderDrop(ops, MemKv()).apply())
        assertTrue(ops.writes.isEmpty())
    }

    @Test
    fun `an already-patched site is adopted without a second write, before the window check`() {
        val ops = FakeOps(locateResult = NoBinderResult.emit(0x1000L, window, retPatch, 0x1000L, "standalone"))
        // The site already carries the RET; the rest of the window is left as whatever, so the verify would
        // NOT match — proving the adopt check runs first.
        ops.seed(loadBase + 0x1000L, retPatch + "fd7bbfa9fd0300910102030e")
        assertEquals("applied", NoBinderDrop(ops, MemKv()).apply())
        assertTrue(ops.writes.isEmpty())
    }

    @Test
    fun `a refused kernel write fails`() {
        val ops = FakeOps(locateResult = NoBinderResult.emit(0x1000L, window, retPatch, 0x1000L, "standalone"))
        ops.seed(loadBase + 0x1000L, window)
        ops.writeAllowed = false
        assertEquals("failed:kernel refused the write", NoBinderDrop(ops, MemKv()).apply())
    }

    @Test
    fun `a library not yet mapped fails and writes nothing`() {
        val ops = FakeOps(lib = null)
        assertTrue(NoBinderDrop(ops, MemKv()).apply().startsWith("failed:"))
        assertEquals(0, ops.locateCalls)
        assertTrue(ops.writes.isEmpty())
    }

    @Test
    fun `a located site is cached and re-applied without a second locate`() {
        val store = MemKv()
        val first = FakeOps(locateResult = NoBinderResult.emit(0x1000L, window, retPatch, 0x1000L, "standalone"))
        first.seed(loadBase + 0x1000L, window)
        assertEquals("applied", NoBinderDrop(first, store).apply())
        assertEquals(1, first.locateCalls)

        // A fresh process (new ops, same persistent store, same build) re-applies from the cached site: the
        // library is neither mapped nor located again, only the verify window re-checked and the patch rewritten.
        val second = FakeOps(locateResult = NoBinderResult.emit(0x1000L, window, retPatch, 0x1000L, "standalone"))
        second.seed(loadBase + 0x1000L, window)
        assertEquals("applied", NoBinderDrop(second, store).apply())
        assertEquals(0, second.locateCalls)
        assertEquals(listOf((loadBase + 0x1000L) to retPatch), second.writes)
    }

    @Test
    fun `a device that has given up writes nothing and never locates`() {
        val store = MemKv()
        store.put(GiveUp.DISABLED, stampState("true"))
        val ops = FakeOps(locateResult = NoBinderResult.emit(0x1000L, window, retPatch, 0x1000L, "standalone"))
        ops.seed(loadBase + 0x1000L, window)
        assertTrue(NoBinderDrop(ops, store).apply().startsWith("failed:"))
        assertEquals(0, ops.locateCalls)
        assertTrue(ops.writes.isEmpty())
    }

    @Test
    fun `a device the header patch gave up on is left alone`() {
        val headerStore = MemKv()
        repeat(GiveUp.THRESHOLD) { GiveUp.recordBlocklisted(headerStore, "sha$it") }
        val ops = FakeOps(locateResult = NoBinderResult.emit(0x1000L, window, retPatch, 0x1000L, "standalone"))
        ops.seed(loadBase + 0x1000L, window)
        val drop = NoBinderDrop(ops, MemKv(), headerPatchGaveUp = { GiveUp.isDisabled(headerStore) })
        assertTrue(drop.apply().startsWith("failed:"))
        assertEquals(0, ops.locateCalls)
        assertTrue(ops.writes.isEmpty())
    }

    @Test
    fun `a site an older locator cached is located again`() {
        val store = MemKv()
        val old = FakeOps(locateResult = NoBinderResult.emit(0x1000L, window, retPatch, 0x1000L, "standalone"))
        old.seed(loadBase + 0x1000L, window)
        assertEquals("applied", NoBinderDrop(old, store, version = 1).apply())

        // The newer locator puts the site elsewhere: the old one must not be written again.
        val new = FakeOps(locateResult = NoBinderResult.emit(0x2000L, window, retPatch, 0x2000L, "standalone"))
        new.seed(loadBase + 0x1000L, window)
        new.seed(loadBase + 0x2000L, window)
        assertEquals("applied", NoBinderDrop(new, store, version = 2).apply())
        assertEquals(1, new.locateCalls)
        assertEquals(listOf((loadBase + 0x2000L) to retPatch), new.writes)
    }

    @Test
    fun `a refused write blocklists the build so a later apply writes nothing`() {
        val store = MemKv()
        val first = FakeOps(locateResult = NoBinderResult.emit(0x1000L, window, retPatch, 0x1000L, "standalone"))
        first.seed(loadBase + 0x1000L, window)
        first.writeAllowed = false
        assertEquals("failed:kernel refused the write", NoBinderDrop(first, store).apply())

        // Same build, new process: the blocklist is honoured from the store without re-locating.
        val second = FakeOps(locateResult = NoBinderResult.emit(0x1000L, window, retPatch, 0x1000L, "standalone"))
        second.seed(loadBase + 0x1000L, window)
        assertTrue(NoBinderDrop(second, store).apply().startsWith("failed:"))
        assertEquals(0, second.locateCalls)
        assertTrue(second.writes.isEmpty())
    }
}
