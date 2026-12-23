package keiyoushi.runtime.webviewpatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * The x86_64 locator ([X64FindGuardStrategy], emulator WebView builds).
 *
 * The synthetic tests assemble a small x86_64 ELF holding the getter, the guarded inject and the `.eh_frame_hdr`
 * table the locator reads, so they always run. The real builds are listed in `test-resources/xrw/x86_64.tsv` (the
 * oracle's columns) and read from `-Dxrw.webview-builds=<dir>` as `<dir>/<build>/<file>`, like the arm matrix; a
 * row whose `.so` isn't there is skipped.
 */
class X64LocatorTest {

    @Test
    fun `a short find-guard becomes a short jmp`() {
        val s = SyntheticX64()
        val r = XrwLocator.locate(s.bytes)
        assertEquals(s.guardVa, r.adder)
        assertEquals("eb0a", r.patchHex)
        assertEquals(s.guardVa - 8, r.verifyVa)
        assertEquals(s.hexAt(s.guardVa - 8, 16), r.verifyHex)
    }

    @Test
    fun `a near find-guard becomes a nop and a near jmp to the same target`() {
        val s = SyntheticX64(nearGuard = true)
        val r = XrwLocator.locate(s.bytes)
        assertEquals(s.guardVa, r.adder)
        assertEquals("90e9", r.patchHex)
        assertEquals(s.guardVa - 8, r.verifyVa)
        assertEquals(s.hexAt(s.guardVa - 8, 16), r.verifyHex)
    }

    @Test
    fun `entries missing from a sparse function table are found by prologue and int3 padding`() {
        // As in M149: only the caller is listed; the getter, SetHeader and the package-name getter open with the
        // frame-pointer prologue, and the frameless lookup starts right after int3 padding.
        val s = SyntheticX64(listAll = false)
        val r = XrwLocator.locate(s.bytes)
        assertEquals(s.guardVa, r.adder)
        assertEquals("eb0a", r.patchHex)
    }

    @Test
    fun `a call that lands mid-function is not counted`() {
        // The lookup call targets a byte inside the lookup: no listed start, no prologue, no int3 before it.
        assertNull(XrwLocator.locate(SyntheticX64(listAll = false, midFind = true).bytes).adder)
    }

    @Test
    fun `two guarded callers fail closed`() {
        assertNull(XrwLocator.locate(SyntheticX64(callers = 2).bytes).adder)
    }

    @Test
    fun `a jne over more than the inject fails closed`() {
        assertNull(XrwLocator.locate(SyntheticX64(extraCall = true).bytes).adder)
    }

    @Test
    fun `the x86_64 strategy leaves arm images alone`() {
        // The same bytes labelled arm64: the x86_64 strategy declines, and no arm strategy finds an adder in x86 code.
        val bytes = SyntheticX64(machine = EM_AARCH64).bytes
        assertNull(X64FindGuardStrategy.locate(Elf(bytes)))
        assertNull(runCatching { XrwLocator.locate(bytes) }.getOrNull()?.adder)
    }

    @Test
    fun `an x86_64 image without code fails closed`() {
        val r = XrwLocator.locate(emptyElf(machine = EM_X86_64))
        assertNull(r.adder)
        assertEquals("no strategy matched", r.reason)
    }

    @Test
    fun `the x86_64 table is well formed`() {
        val rows = rows()
        assertTrue("no x86_64 row", rows.isNotEmpty())
        assertEquals("one row per build", rows.size, rows.map { it.sha }.toSet().size)
        rows.forEach { row ->
            assertEquals("${row.file}: abi", "x86_64", row.abi)
            if (row.adder == "-") {
                val rest = listOf(row.verify, row.verifyVa, row.patch, row.strategy)
                assertEquals("${row.file}: no-match row", listOf("-", "-", "-", "none"), rest)
            } else {
                assertEquals(X64FindGuardStrategy.id, row.strategy)
                assertEquals(32, row.verify.length)
                // jmp rel8 (eb) over a short jne, or nop then jmp rel32 (90 e9) over a near one
                assertTrue("${row.file}: patch ${row.patch}", (row.patch.length == 4 && row.patch.startsWith("eb")) || row.patch == "90e9")
                assertEquals("${row.file}: verifyVa", vaHex(row.adder.removePrefix("0x").toLong(16) - 8), row.verifyVa)
            }
        }
    }

    @Test
    fun `reproduces the recorded decisions on x86_64 WebView builds`() {
        val dir = System.getProperty("xrw.webview-builds")?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }
        assumeTrue("set -Dxrw.webview-builds=<dir> to run the x86_64 matrix", dir != null)
        val present = rows().map { it to File(File(dir, it.build), it.file) }.filter { it.second.isFile }
        assumeTrue("no x86_64 build under $dir", present.isNotEmpty())

        val divergences = present.mapNotNull { (row, so) ->
            val bytes = so.readBytes()
            val r = XrwLocator.locate(bytes)
            when {
                sha256Hex(bytes) != row.sha -> "${row.file}: sha ${sha256Hex(bytes)} != ${row.sha}"
                vaHex(r.adder) != row.adder -> "${row.file}: adder ${vaHex(r.adder)} != ${row.adder} (${r.reason})"
                (r.verifyHex ?: "-") != row.verify -> "${row.file}: verify != recorded"
                vaHex(r.verifyVa) != row.verifyVa -> "${row.file}: verifyVa != recorded"
                (r.patchHex ?: "-") != row.patch -> "${row.file}: patch != recorded"
                else -> null
            }
        }
        assertEquals(emptyList<String>(), divergences)
    }

    private fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** A VA rendered the way the tables record it, or "-" for a no-match. */
    private fun vaHex(va: Long?): String = va?.let { "0x" + it.toString(16) } ?: "-"

    /** A 64-bit ELF header with [machine] and a section table holding only `.shstrtab`. */
    private fun emptyElf(machine: Int): ByteArray {
        val names = byteArrayOf(0) + ".shstrtab".toByteArray(Charsets.US_ASCII) + 0.toByte()
        val shOff = 64 + names.size
        val out = ByteArray(shOff + 2 * 64)
        byteArrayOf(0x7f, 0x45, 0x4c, 0x46, 2, 1, 1).copyInto(out)
        out[E_MACHINE] = machine.toByte()
        fun put(at: Int, v: Long, n: Int) {
            for (k in 0 until n) out[at + k] = (v ushr (8 * k)).toByte()
        }
        put(E_SHOFF_64, shOff.toLong(), 8)
        put(E_SHENTSIZE_64, 64, 2)
        put(E_SHNUM_64, 2, 2)
        put(E_SHSTRNDX_64, 1, 2)
        names.copyInto(out, 64)
        val sh = shOff + 64
        put(sh + SH_NAME, 1, 4)
        put(sh + SH_OFFSET_64, 64, 8)
        put(sh + SH_SIZE_64, names.size.toLong(), 8)
        return out
    }

    private data class Row(
        val build: String,
        val file: String,
        val abi: String,
        val sha: String,
        val adder: String,
        val verify: String,
        val verifyVa: String,
        val patch: String,
        val strategy: String,
    )

    private fun rows(): List<Row> = javaClass.getResourceAsStream("/xrw/x86_64.tsv")!!.bufferedReader().readLines()
        .filter { it.isNotBlank() }
        .map { it.split('\t') }
        .map { Row(it[0], it[1], it[2], it[3], it[4], it[5], it[6], it[7], it[8]) }
}

/**
 * A small x86_64 ELF shaped like the emulator builds. `.text` holds the getter (RIP-relative leas to a `Requested`
 * and a `With` string tail in `.rodata`), the three functions the request setup calls, then [callers] copies of that
 * setup: call the getter, call the lookup, test, then a `jne` over the package-name and SetHeader calls (and over one
 * more call with [extraCall]). Every function but the frameless lookup opens with `push rbp; mov rbp, rsp`, and int3
 * pads the gaps. `.eh_frame_hdr` lists every function start, or with [listAll] off only the callers, as M149 leaves
 * most functions out. [midFind] aims the lookup call one byte into the lookup. Every section's VA is [BASE] plus its
 * file offset.
 */
private class SyntheticX64(
    machine: Int = EM_X86_64,
    nearGuard: Boolean = false,
    callers: Int = 1,
    extraCall: Boolean = false,
    listAll: Boolean = true,
    midFind: Boolean = false,
) {
    val bytes: ByteArray

    /** VA of the first caller's `jne`. */
    val guardVa: Long = BASE + TEXT_OFF + CALLER0 + GUARD_AT

    fun hexAt(va: Long, len: Int): String = bytes.copyOfRange((va - BASE).toInt(), (va - BASE).toInt() + len).toHexString()

    init {
        val strings = byteArrayOf(0) + cstr("X-Requested") + cstr("With")
        val text = ByteArray(CALLER0 + callers * CALLER_SLOT) { INT3 }
        val textVa = BASE + TEXT_OFF
        val rodataOff = TEXT_OFF + text.size
        val requestedVa = BASE + rodataOff + 3 // after the leading NUL and "X-"
        val withVa = requestedVa + "Requested".length + 1

        fun put(at: Int, vararg b: Int) = b.forEachIndexed { i, v -> text[at + i] = v.toByte() }
        fun put32(at: Int, v: Long) = (0 until 4).forEach { text[at + it] = (v ushr (8 * it)).toByte() }
        fun prologue(at: Int) = put(at, 0x55, 0x48, 0x89, 0xE5) // push rbp; mov rbp, rsp
        fun call(at: Int, target: Int): Int {
            put(at, 0xE8)
            put32(at + 1, (target - (at + 5)).toLong())
            return at + 5
        }

        // getter: prologue; lea rdx, [rip + Requested]; lea rcx, [rip + With]; pop rbp; ret
        prologue(GETTER)
        put(GETTER + 4, 0x48, 0x8D, 0x15)
        put32(GETTER + 7, requestedVa - (textVa + GETTER + 11))
        put(GETTER + 11, 0x48, 0x8D, 0x0D)
        put32(GETTER + 14, withVa - (textVa + GETTER + 18))
        put(GETTER + 18, 0x5D, 0xC3)
        put(FIND, 0x31, 0xC0, 0xC3) // xor eax, eax; ret (frameless, right after the getter's int3 padding)
        for (f in listOf(PKG, SET_HEADER)) {
            prologue(f)
            put(f + 4, 0x5D, 0xC3) // pop rbp; ret
        }
        repeat(callers) { k ->
            val c = CALLER0 + k * CALLER_SLOT
            prologue(c)
            call(c + 4, GETTER)
            call(c + 9, if (midFind) FIND + 1 else FIND)
            put(c + 14, 0x84, 0xC0) // test al, al
            val skip = (if (extraCall) 3 else 2) * 5
            var at = if (nearGuard) {
                put(c + GUARD_AT, 0x0F, 0x85)
                put32(c + GUARD_AT + 2, skip.toLong())
                c + GUARD_AT + 6
            } else {
                put(c + GUARD_AT, 0x75, skip)
                c + GUARD_AT + 2
            }
            at = call(at, PKG)
            at = call(at, SET_HEADER)
            if (extraCall) at = call(at, PKG)
            put(at, 0x5D, 0xC3) // pop rbp; ret
        }

        val callerStarts = (0 until callers).map { CALLER0 + it * CALLER_SLOT }
        val funcs = if (listAll) listOf(GETTER, FIND, PKG, SET_HEADER) + callerStarts else callerStarts
        val hdrOff = align(rodataOff + strings.size, 4)
        val hdr = ByteBuffer.allocate(12 + funcs.size * 8).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put(1).put(EH_PE_PCREL_SDATA4.toByte()).put(EH_PE_UDATA4.toByte()).put(EH_PE_DATAREL_SDATA4.toByte())
        hdr.putInt(0) // eh_frame_ptr, unread
        hdr.putInt(funcs.size)
        funcs.forEach { hdr.putInt((textVa + it - (BASE + hdrOff)).toInt()).putInt(0) }

        val nameOffs = ArrayList<Int>()
        var names = byteArrayOf(0)
        for (n in listOf(SEC_TEXT, SEC_RODATA, SEC_EH_FRAME_HDR, ".shstrtab")) {
            nameOffs.add(names.size)
            names += cstr(n)
        }
        val namesOff = hdrOff + hdr.capacity()
        val shOff = align(namesOff + names.size, 8)
        val sections = listOf(TEXT_OFF to text.size, rodataOff to strings.size, hdrOff to hdr.capacity(), namesOff to names.size)

        val out = ByteBuffer.allocate(shOff + sections.size * SH_ENTRY).order(ByteOrder.LITTLE_ENDIAN)
        out.put(0, ELF_MAG0.toByte()).put(1, ELF_MAG1.toByte()).put(2, ELF_MAG2.toByte()).put(3, ELF_MAG3.toByte())
        out.put(EI_CLASS, ELFCLASS64.toByte()).put(5, 1).put(6, 1) // little-endian, version 1
        out.putShort(16, 3) // ET_DYN
        out.putShort(E_MACHINE, machine.toShort())
        out.putInt(20, 1) // e_version
        out.putLong(E_SHOFF_64, shOff.toLong())
        out.putShort(E_SHENTSIZE_64, SH_ENTRY.toShort())
        out.putShort(E_SHNUM_64, sections.size.toShort())
        out.putShort(E_SHSTRNDX_64, (sections.size - 1).toShort())
        out.position(TEXT_OFF)
        out.put(text)
        out.position(rodataOff)
        out.put(strings)
        out.position(hdrOff)
        out.put(hdr.array())
        out.position(namesOff)
        out.put(names)
        sections.forEachIndexed { i, (off, size) ->
            val sh = shOff + i * SH_ENTRY
            out.putInt(sh + SH_NAME, nameOffs[i])
            out.putLong(sh + SH_ADDR_64, BASE + off)
            out.putLong(sh + SH_OFFSET_64, off.toLong())
            out.putLong(sh + SH_SIZE_64, size.toLong())
        }
        bytes = out.array()
    }

    private fun cstr(s: String): ByteArray = s.toByteArray(Charsets.US_ASCII) + 0.toByte()

    private fun align(v: Int, to: Int): Int = (v + to - 1) / to * to

    private companion object {
        const val BASE = 0x10000L
        const val TEXT_OFF = 64 // right after the ELF header
        const val SH_ENTRY = 64

        // Function offsets in .text, and each caller's layout
        const val GETTER = 0x00
        const val FIND = 0x20
        const val PKG = 0x30
        const val SET_HEADER = 0x40
        const val CALLER0 = 0x50
        const val CALLER_SLOT = 0x40
        const val GUARD_AT = 16 // prologue (4), call getter (5), call find (5), test (2)
        const val INT3 = 0xCC.toByte()
    }
}
