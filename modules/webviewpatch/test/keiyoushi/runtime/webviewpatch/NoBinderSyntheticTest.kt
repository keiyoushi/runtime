package keiyoushi.runtime.webviewpatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Synthetic-snippet tests for the no-binder strategies (arm64 and arm32) and for ambiguous inputs. These
 * build tiny but well-formed ELFs with a hand-assembled `.text` and a `.rodata` carrying the two anchor
 * strings, so each strategy's instruction-shape gate and the fail-closed paths are exercised without a
 * 150 MB corpus `.so`. The corpus oracle ([NoBinderLocatorTest]) proves the shapes against the real builds.
 */
class NoBinderSyntheticTest {

    @Test
    fun standaloneEmitsRetAtEntry() {
        // A tiny standalone ReportNoBinderForInterface: paciasp entry, the frame-scope xref near it, a
        // concat bl and a (standalone) ReportBadMessage bl. The "No binder" xref lives in a different
        // function, so the regime partition resolves to standalone.
        val b = Arm64Elf()
        b.func("other") {
            adrpAdd(0, b.nobindVa) // "No binder" xref in another function
            bl(0x4000L)
            ret()
        }
        val entry = b.func("report") {
            adrpAdd(1, b.scopeVa) // the anchor
            bl(0x4000L) // concat
            addShiftedReg(0, 19, 20) // receiver = this + off
            bl(0x5000L) // ReportBadMessage
            ret()
        }
        val r = NoBinderLocator.locate(b.build())
        assertEquals("standalone", r.strategy)
        assertEquals(entry, r.site)
        assertEquals(entry, r.verifyVa)
        assertEquals("c0035fd6", r.patchHex)
        assertEquals(16 * 2, r.verifyHex!!.length)
    }

    @Test
    fun inlinedNopsReportBadMessageBl() {
        // An inlined BindInterface: the "No binder" and frame-scope xrefs share one function; after the
        // anchor a stack-temp concat bl, then the receiver (shifted-register add x0) ReportBadMessage bl.
        val b = Arm64Elf()
        var reportVa = 0L
        b.func("bind") {
            adrpAdd(0, b.nobindVa) // "No binder" xref, same function
            bl(0x6000L) // first concat ("No binder" + name), before the anchor
            adrpAdd(1, b.scopeVa) // the anchor
            addImm(0, 31, 0x20) // add x0, sp, #0x20  -> stack temp (concat dest)
            bl(0x6000L) // concat bl (stack x0)
            addShiftedReg(0, 20, 21) // add x0, x20, x21 -> receiver (host)
            reportVa = nextVa()
            bl(0x7000L) // ReportBadMessage bl (host x0) -> NOP target
            ret()
        }
        val r = NoBinderLocator.locate(b.build())
        assertEquals("inlined", r.strategy)
        assertEquals(reportVa, r.site)
        assertEquals(reportVa - 12, r.verifyVa)
        assertEquals("1f2003d5", r.patchHex)
    }

    @Test
    fun inlinedWithoutReceiverAddIsNoMatch() {
        // Same as inlined, but the ReportBadMessage receiver x0 is an ADRP string-pointer completion
        // (add x0, x0, #imm), never a shifted-register receiver. The host test rejects it -> no-match.
        val b = Arm64Elf()
        b.func("bind") {
            adrpAdd(0, b.nobindVa)
            bl(0x6000L)
            adrpAdd(1, b.scopeVa)
            addImm(0, 31, 0x20) // stack concat dest
            bl(0x6000L) // concat
            addImm(0, 0, 0x1af) // add x0, x0, #imm  -> NOT a receiver
            bl(0x7000L)
            ret()
        }
        val r = NoBinderLocator.locate(b.build())
        assertNull(r.site)
        assertTrue(r.reason!!.contains("ReportBadMessage"))
    }

    @Test
    fun inlinedReceiverAddMustBeTheLastWriteOfX0() {
        // A receiver-shaped add whose x0 is gone by the bl: replaced by a move or a load, or by the result of
        // a call in between. None of these bls takes the receiver, so none may be patched.
        val clobbers = mapOf<String, Arm64Elf.() -> Unit>(
            "mov x0, x22" to { raw(0xAA1603E0L) },
            "ldr x0, [x22]" to { raw(0xF94002C0L) },
            "ldp x8, x0, [x22]" to { raw(0xA94002C8L) },
            "blr x8" to { raw(0xD63F0100L) },
        )
        for ((name, clobber) in clobbers) {
            val r = NoBinderLocator.locate(inlinedWith(clobber).build())
            assertNull(name, r.site)
            assertTrue(name, r.reason!!.contains("ReportBadMessage"))
        }
    }

    @Test
    fun inlinedReceiverSurvivesInstructionsThatOnlyReadX0() {
        for ((name, w) in mapOf("str x0, [sp, #8]" to 0xF90007E0L, "stp x0, x8, [sp]" to 0xA90023E0L, "cmp x0, #0" to 0xF100001FL)) {
            assertEquals(name, "inlined", NoBinderLocator.locate(inlinedWith { raw(w) }.build()).strategy)
        }
    }

    /** The inlined shape with [between] placed after the receiver add and before the ReportBadMessage bl. */
    private fun inlinedWith(between: Arm64Elf.() -> Unit): Arm64Elf {
        val b = Arm64Elf()
        b.func("bind") {
            adrpAdd(0, b.nobindVa)
            bl(0x6000L)
            adrpAdd(1, b.scopeVa)
            addImm(0, 31, 0x20)
            bl(0x6000L) // concat
            addShiftedReg(0, 20, 21) // receiver
            between()
            bl(0x7000L)
            ret()
        }
        return b
    }

    @Test
    fun writesX0TellsWritersFromReaders() {
        val writers = mapOf(
            "movz w0, #1" to 0x52800020L, "adrp x0, #0" to 0x90000000L, "csel x0, x1, x2, eq" to 0x9A820020L,
            "mrs x0, tpidr_el0" to 0xD53BD040L, "ldrb w0, [x1]" to 0x39400020L, "ldur x0, [x1, #-8]" to 0xF85F8020L,
            "ldr x0, [x1, x2]" to 0xF8626820L, "ldr x0, <literal>" to 0x58000040L, "ldp x0, x1, [x2]" to 0xA9400440L,
            "ldp x1, x0, [x2]" to 0xA9400041L, "ldr x1, [x0], #8" to 0xF8408401L, "stp x1, x2, [x0, #16]!" to 0xA9810801L,
            "str q0, [x0], #16" to 0x3C810400L, "ldadd x1, x0, [x2]" to 0xF8210040L, "ldxr x0, [x1]" to 0xC85F7C20L,
        )
        val others = mapOf(
            "nop" to 0xD503201FL, "str x0, [x1]" to 0xF9000020L, "stp x0, x1, [x2]" to 0xA9000440L,
            "ldr x1, [x0]" to 0xF9400001L, "ldr q0, [x1]" to 0x3DC00020L, "ldp d0, d1, [x1]" to 0x6D400420L,
            "ccmp x1, x2, #0, eq" to 0xFA420020L, "prfm pldl1keep, [x1]" to 0xF9800020L, "cbz x0, #8" to 0xB4000040L,
            "stxr w1, x0, [x2]" to 0xC8017C40L,
        )
        for ((name, w) in writers) assertTrue(name, writesX0(w))
        for ((name, w) in others) assertFalse(name, writesX0(w))
    }

    @Test
    fun ambiguousTwoAnchorXrefsIsNoMatch() {
        // Two functions both reference the frame-scope string -> not exactly one candidate -> no-match.
        val b = Arm64Elf()
        b.func("a") {
            adrpAdd(1, b.scopeVa)
            ret()
        }
        b.func("b") {
            adrpAdd(1, b.scopeVa)
            ret()
        }
        val r = NoBinderLocator.locate(b.build())
        assertNull(r.site)
        assertEquals("frame-scope xref sites=2", r.reason)
    }

    @Test
    fun standaloneTooFarFromEntryIsNoMatch() {
        // The frame-scope xref sits well past STANDALONE_FN_CAP words from the only prologue, with no
        // "No binder" xref in the function -> standalone gate rejects the oversized function.
        val b = Arm64Elf()
        b.func("big") {
            repeat(80) { nop() }
            adrpAdd(1, b.scopeVa)
            ret()
        }
        val r = NoBinderLocator.locate(b.build())
        assertNull(r.site)
        assertTrue(r.reason!!.contains("far from entry"))
    }

    @Test
    fun arm32StandaloneEmitsBxLrAtEntry() {
        // A tiny Thumb standalone ReportNoBinderForInterface: the "No binder" xref lives in another
        // function, so the regime partition resolves to standalone and the patch is bx lr at the entry.
        val b = Arm32Elf()
        b.func {
            picRef(0, b.nobindVa) // "No binder" xref in another function
            bl()
            popPc()
        }
        val entry = b.func {
            picRef(2, b.scopeVa) // the anchor
            bl() // concat
            addwR0(5, 0x60) // receiver add (unused by the standalone patch)
            bl() // ReportBadMessage
            bl() // destructor
            popPc()
        }
        val r = NoBinderLocator.locate(b.build())
        assertEquals("arm32-standalone", r.strategy)
        assertEquals(entry, r.site)
        assertEquals(entry, r.verifyVa)
        assertEquals("7047", r.patchHex)
        assertEquals(16 * 2, r.verifyHex!!.length)
    }

    @Test
    fun arm32InlinedBranchesOverReportBl() {
        // An inlined Thumb BindInterface: the "No binder" and frame-scope xrefs share one function; after
        // the anchor a concat bl, then the receiver (add.w r0, rHost, #off) ReportBadMessage bl, then the
        // two std::string destructor bls. The patch is a 16-bit branch-over of the report bl.
        val b = Arm32Elf()
        var reportVa = 0L
        b.func {
            picRef(0, b.nobindVa) // "No binder" xref, same function
            bl() // first concat ("No binder" + name)
            picRef(2, b.scopeVa) // the anchor
            bl() // concat ("error" + scope)
            addwR0(5, 0xf3c) // receiver = this + 0xf3c
            reportVa = nextVa()
            bl() // ReportBadMessage bl -> branch-over target
            bl() // ~std::string
            bl() // ~std::string
            popPc()
        }
        val r = NoBinderLocator.locate(b.build())
        assertEquals("arm32-inlined", r.strategy)
        assertEquals(reportVa, r.site)
        assertEquals(reportVa - 12, r.verifyVa)
        assertEquals("00e0", r.patchHex) // 16-bit b .+4 (skips the 4-byte bl)
    }

    @Test
    fun arm32InlinedWithoutReceiverAddIsNoMatch() {
        // Same inlined shape, but no bl after the anchor is fed by a receiver add.w r0 -> no ReportBadMessage
        // bl can be identified -> no-match.
        val b = Arm32Elf()
        b.func {
            picRef(0, b.nobindVa)
            bl()
            picRef(2, b.scopeVa)
            bl() // concat
            bl() // a bl with no receiver add before it
            popPc()
        }
        val r = NoBinderLocator.locate(b.build())
        assertNull(r.site)
        assertTrue(r.reason!!.contains("ReportBadMessage"))
    }

    @Test
    fun arm32AmbiguousTwoAnchorXrefsIsNoMatch() {
        // Two Thumb functions both reference the frame-scope string -> not exactly one candidate -> no-match.
        val b = Arm32Elf()
        b.func {
            picRef(2, b.scopeVa)
            popPc()
        }
        b.func {
            picRef(3, b.scopeVa)
            popPc()
        }
        val r = NoBinderLocator.locate(b.build())
        assertNull(r.site)
        assertEquals("frame-scope xref sites=2", r.reason)
    }
}

/**
 * A minimal hand-assembled arm64 ELF builder for the synthetic tests: one `.text`, one `.rodata` holding
 * the two anchor strings, and a `.shstrtab`. Functions are appended with [func]; instruction helpers
 * encode exactly the forms the locator decodes.
 */
private class Arm64Elf {
    private val textAddr = 0x10000L
    private val words = ArrayList<Int>()
    private val rodata: ByteArray
    val scopeVa: Long
    val nobindVa: Long

    init {
        val scope = " for the frame/document scope".toByteArray(Charsets.US_ASCII) + 0
        val nobind = "No binder found for interface ".toByteArray(Charsets.US_ASCII) + 0
        rodata = scope + nobind
        // .rodata is laid out right after a generous .text; its VA is fixed below in build(), but the
        // string offsets within it are known now.
        scopeVa = RODATA_ADDR
        nobindVa = RODATA_ADDR + scope.size
    }

    fun nextVa(): Long = textAddr + 4L * words.size

    private fun emit(w: Int) = words.add(w)

    fun nop() = emit(0xD503201F.toInt())
    fun ret() = emit(0xD65F03C0.toInt())
    fun raw(w: Long) = emit(w.toInt())
    private fun paciasp() = emit(0xD503233F.toInt())

    fun bl(targetVa: Long) {
        val pc = nextVa()
        val off = ((targetVa - pc) / 4).toInt() and 0x03FFFFFF
        emit((0x94000000.toInt()) or off)
    }

    /** adrp xRd, <page of va>; add xRd, xRd, #<va low 12>. */
    fun adrpAdd(rd: Int, va: Long) {
        val pc = nextVa()
        val page = (va and 0xFFFL.inv()) - (pc and 0xFFFL.inv())
        val imm = (page shr 12)
        val immlo = (imm and 3).toInt()
        val immhi = ((imm shr 2) and 0x7FFFF).toInt()
        emit((0x90000000.toInt()) or (immlo shl 29) or (immhi shl 5) or rd)
        addImm(rd, rd, (va and 0xFFF).toInt())
    }

    /** add xRd, xRn, #imm12 (no shift). */
    fun addImm(rd: Int, rn: Int, imm12: Int) = emit((0x91000000.toInt()) or ((imm12 and 0xFFF) shl 10) or (rn shl 5) or rd)

    /** add xRd, xRn, xRm (shifted register, shift 0). */
    fun addShiftedReg(rd: Int, rn: Int, rm: Int) = emit((0x8B000000.toInt()) or (rm shl 16) or (rn shl 5) or rd)

    /** Append a function: a paciasp prologue, then [body], returning the entry VA. */
    fun func(@Suppress("UNUSED_PARAMETER") name: String, body: Arm64Elf.() -> Unit): Long {
        // Pad so functions are well separated and the back-scan finds the right prologue.
        repeat(8) { nop() }
        val entry = nextVa()
        paciasp()
        body()
        return entry
    }

    fun build(): ByteArray {
        val textBytes = ByteBuffer.allocate(words.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        words.forEach { textBytes.putInt(it) }
        val text = textBytes.array()

        val shstrtab = byteArrayOf(0) +
            ".text".toByteArray() + 0 + ".rodata".toByteArray() + 0 + ".shstrtab".toByteArray() + 0
        val textNameOff = 1
        val rodataNameOff = 1 + ".text".length + 1
        val shstrNameOff = rodataNameOff + ".rodata".length + 1

        val ehSize = 64
        val textFoff = ehSize
        val rodataFoff = textFoff + text.size
        val shstrFoff = rodataFoff + rodata.size
        val shOff = shstrFoff + shstrtab.size
        val shEnt = 64
        val buf = ByteBuffer.allocate(shOff + 4 * shEnt).order(ByteOrder.LITTLE_ENDIAN)
        fun u8(at: Int, v: Int) = buf.put(at, v.toByte())
        fun u16(at: Int, v: Int) = buf.putShort(at, v.toShort())
        fun u32(at: Int, v: Long) = buf.putInt(at, v.toInt())
        fun u64(at: Int, v: Long) = buf.putLong(at, v)
        fun sec(i: Int, nameOff: Int, addr: Long, off: Long, size: Long) {
            val at = shOff + i * shEnt
            u32(at + SH_NAME, nameOff.toLong())
            u64(at + SH_ADDR_64, addr)
            u64(at + SH_OFFSET_64, off)
            u64(at + SH_SIZE_64, size)
        }
        u8(0, ELF_MAG0)
        u8(1, ELF_MAG1)
        u8(2, ELF_MAG2)
        u8(3, ELF_MAG3)
        u8(EI_CLASS, ELFCLASS64)
        u8(5, 1)
        u8(6, 1)
        u16(16, 3)
        u16(18, 183)
        u32(20, 1L)
        u64(E_SHOFF_64, shOff.toLong())
        u16(E_SHENTSIZE_64, shEnt)
        u16(E_SHNUM_64, 4)
        u16(E_SHSTRNDX_64, 3)
        sec(0, 0, 0L, 0L, 0L) // SHN_UNDEF
        sec(1, textNameOff, textAddr, textFoff.toLong(), text.size.toLong())
        sec(2, rodataNameOff, RODATA_ADDR, rodataFoff.toLong(), rodata.size.toLong())
        sec(3, shstrNameOff, 0L, shstrFoff.toLong(), shstrtab.size.toLong())
        buf.position(textFoff)
        buf.put(text)
        buf.position(rodataFoff)
        buf.put(rodata)
        buf.position(shstrFoff)
        buf.put(shstrtab)
        return buf.array()
    }

    private companion object {
        /** A fixed .rodata VA, comfortably past any synthetic .text these tests build. */
        const val RODATA_ADDR = 0x80000L
    }
}

/**
 * A minimal hand-assembled Thumb-2 ELF32 builder for the arm32 synthetic tests: one `.text`, one `.rodata`
 * holding the two anchor strings, and a `.shstrtab`. Functions are appended with [func]; the instruction
 * helpers encode exactly the Thumb forms [NoBinderThumbSearch] decodes, and [picRef] builds the PC-relative
 * `movw/movt rD; add rD,pc` string reference the Thumb string-xref resolver follows.
 */
private class Arm32Elf {
    private val textAddr = 0x10000L
    private val hw = ArrayList<Int>()
    private val rodata: ByteArray
    val scopeVa: Long
    val nobindVa: Long

    init {
        val scope = " for the frame/document scope".toByteArray(Charsets.US_ASCII) + 0
        val nobind = "No binder found for interface ".toByteArray(Charsets.US_ASCII) + 0
        rodata = scope + nobind
        scopeVa = RODATA_ADDR
        nobindVa = RODATA_ADDR + scope.size
    }

    fun nextVa(): Long = textAddr + 2L * hw.size

    private fun e16(h: Int) {
        hw.add(h and 0xFFFF)
    }
    private fun e32(h1: Int, h2: Int) {
        hw.add(h1 and 0xFFFF)
        hw.add(h2 and 0xFFFF)
    }

    fun nop() = e16(0xBF00)
    private fun pushLr() = e16(0xB510) // push {r4,lr}
    fun popPc() = e16(0xBD10) // pop {r4,pc}
    fun bl() = e32(0xF000, 0xF800) // a plain 32-bit BL (target irrelevant to the locator)

    private fun movw(rd: Int, imm: Int) = e32(0xF240 or ((imm ushr 12) and 0xF) or (((imm ushr 11) and 1) shl 10), (((imm ushr 8) and 7) shl 12) or (rd shl 8) or (imm and 0xFF))

    private fun movt(rd: Int, imm: Int) = e32(0xF2C0 or ((imm ushr 12) and 0xF) or (((imm ushr 11) and 1) shl 10), (((imm ushr 8) and 7) shl 12) or (rd shl 8) or (imm and 0xFF))

    /** `addw r0, rN, #imm12` (ADDW T4, direct immediate) — the receiver member access. */
    fun addwR0(rn: Int, imm: Int) = e32(0xF200 or (((imm ushr 11) and 1) shl 10) or rn, (((imm ushr 8) and 7) shl 12) or (imm and 0xFF))

    /** A PC-relative string reference `movw rD,#lo; movt rD,#hi; add rD,pc` resolving to [stringVa]. */
    fun picRef(rd: Int, stringVa: Long) {
        val addpc = nextVa() + 8 // the add rD,pc sits after movw(4) + movt(4)
        val delta = (stringVa - (addpc + 4)) and 0xFFFFFFFFL
        movw(rd, (delta and 0xFFFF).toInt())
        movt(rd, ((delta ushr 16) and 0xFFFF).toInt())
        e16(0x4478 or (rd and 7)) // add rD,pc (low form, rD 0..7)
    }

    /** Append a function: a `push {r4,lr}` prologue, then [body], returning the entry VA. */
    fun func(body: Arm32Elf.() -> Unit): Long {
        repeat(8) { nop() } // separate functions so the prologue back-scan finds the right entry
        val entry = nextVa()
        pushLr()
        body()
        return entry
    }

    fun build(): ByteArray {
        val textBytes = ByteBuffer.allocate(hw.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        hw.forEach { textBytes.putShort(it.toShort()) }
        val text = textBytes.array()

        val shstrtab = byteArrayOf(0) +
            ".text".toByteArray() + 0 + ".rodata".toByteArray() + 0 + ".shstrtab".toByteArray() + 0
        val textNameOff = 1
        val rodataNameOff = 1 + ".text".length + 1
        val shstrNameOff = rodataNameOff + ".rodata".length + 1

        val ehSize = 52
        val textFoff = ehSize
        val rodataFoff = textFoff + text.size
        val shstrFoff = rodataFoff + rodata.size
        val shOff = shstrFoff + shstrtab.size
        val shEnt = 40
        val buf = ByteBuffer.allocate(shOff + 4 * shEnt).order(ByteOrder.LITTLE_ENDIAN)
        fun u8(at: Int, v: Int) = buf.put(at, v.toByte())
        fun u16(at: Int, v: Int) = buf.putShort(at, v.toShort())
        fun u32(at: Int, v: Long) = buf.putInt(at, v.toInt())
        fun sec(i: Int, nameOff: Int, addr: Long, off: Long, size: Long) {
            val at = shOff + i * shEnt
            u32(at + SH_NAME, nameOff.toLong())
            u32(at + SH_ADDR_32, addr)
            u32(at + SH_OFFSET_32, off)
            u32(at + SH_SIZE_32, size)
        }
        u8(0, ELF_MAG0)
        u8(1, ELF_MAG1)
        u8(2, ELF_MAG2)
        u8(3, ELF_MAG3)
        u8(EI_CLASS, 1) // ELFCLASS32
        u8(5, 1)
        u8(6, 1)
        u16(16, 3)
        u16(18, 40) // EM_ARM
        u32(20, 1L)
        u32(E_SHOFF_32, shOff.toLong())
        u16(E_SHENTSIZE_32, shEnt)
        u16(E_SHNUM_32, 4)
        u16(E_SHSTRNDX_32, 3)
        sec(0, 0, 0L, 0L, 0L) // SHN_UNDEF
        sec(1, textNameOff, textAddr, textFoff.toLong(), text.size.toLong())
        sec(2, rodataNameOff, RODATA_ADDR, rodataFoff.toLong(), rodata.size.toLong())
        sec(3, shstrNameOff, 0L, shstrFoff.toLong(), shstrtab.size.toLong())
        buf.position(textFoff)
        buf.put(text)
        buf.position(rodataFoff)
        buf.put(rodata)
        buf.position(shstrFoff)
        buf.put(shstrtab)
        return buf.array()
    }

    private companion object {
        /** A fixed .rodata VA, comfortably past any synthetic .text these tests build. */
        const val RODATA_ADDR = 0x80000L
    }
}
