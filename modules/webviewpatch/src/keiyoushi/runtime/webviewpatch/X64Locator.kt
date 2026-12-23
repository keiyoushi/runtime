package keiyoushi.runtime.webviewpatch

/**
 * x86_64 (emulators): the X-Requested-With adder, inlined into the request setup (M145) or standalone (M149),
 * guards its SetHeader with a lookup on the request's own headers:
 *
 * ```
 * call getter            ; GetCorsExemptRequestedWithHeaderName()
 * call find              ; request.headers.HasHeader(name), inlined to a find
 * cmp/test ...
 * jne after_set          ; header already set: skip the inject
 * call host_package_name ; M159 and earlier; M161+ load the package from globals instead (no call)
 * call SetHeader         ; cors_exempt_headers.SetHeader(name, package)
 * after_set:
 * ```
 *
 * The patch turns that `jne` into an unconditional jump, so the code always takes the branch it already takes
 * when the page set the header itself. A short `jne` (75 rel8) becomes `jmp` (eb rel8), one changed byte; a
 * near one (0f 85 rel32) becomes `nop; jmp rel32` (90 e9 rel32), the same target.
 *
 * The inject holds two calls through M159 (host package name, then SetHeader); from M161 the package name is
 * read from globals with RIP-relative loads, leaving one call (SetHeader), so the guard accepts one or two.
 *
 * Fail-closed: it emits only when exactly one caller of the getter carries that exact chain.
 *
 * Function entries: the `.eh_frame_hdr` table lists every function in older builds but only about a third of
 * them in M149 (the getter, the lookup and SetHeader are missing there), so an entry is also any frame-pointer
 * prologue (`push rbp; mov rbp, rsp`), and a call target is also accepted right after int3 padding, where the
 * frameless leaf functions start.
 */
internal object X64FindGuardStrategy : LocateStrategy {
    override val id = "x86_64-find-guard"
    override fun locate(elf: Elf): LocateResult? = if (!elf.isX86_64 || elf.named[SEC_TEXT] == null) null else X64Locator(elf).run().takeIf { it.adder != null }
}

internal class X64Locator(private val elf: Elf) {
    private val t = elf.text()
    private val tfoff = t.foff.toInt()
    private val tsize = t.size.toInt()

    /** The `.eh_frame_hdr` function starts (sorted), or none when the build has no such table. */
    private val listed = elf.functionStarts() ?: LongArray(0)

    private class Site(val jcc: Int, val len: Int, val target: Int)

    fun run(): LocateResult {
        val getter = findGetter() ?: return LocateResult.noMatch("getter not found")
        val sites = callersOf(getter).mapNotNull { guardAfter(it, getter) }
        if (sites.size != 1) return LocateResult.noMatch("no unique find-guard after the getter (${sites.size} found)")
        val s = sites[0]
        val patch = if (s.len == SHORT_JCC_LEN) {
            // short jne (75 rel8) -> jmp (eb rel8): only the opcode byte changes, so the live write never tears.
            byteArrayOf(JMP_REL8.toByte(), elf.slice(s.jcc + 1, 1)[0])
        } else {
            // near jne (0f 85 rel32) -> nop; jmp rel32 (90 e9 rel32): two bytes change, and both differ. writeMem
            // lands a small patch as one aligned store by widening it to the 4- or 8-byte word that holds it, but no
            // single aligned store can cover two bytes that straddle an 8-byte word, so fail closed there and leave
            // the header in place rather than risk a thread reading a half-written instruction.
            if (va(s.jcc) and 7L == 7L) return LocateResult.noMatch("near find-guard straddles an 8-byte word")
            byteArrayOf(NOP.toByte(), JMP_REL32.toByte())
        }
        val verifyFoff = s.jcc - VERIFY_LEAD
        return LocateResult.emit(va(s.jcc), elf.sliceHex(verifyFoff, VERIFY_WINDOW), patch.toHexString(), va(verifyFoff))
    }

    private fun va(foff: Int): Long = t.addr + (foff - tfoff)

    /** The file offset of [va] when it lies in `.text` with [len] bytes after it, else null. */
    private fun foffOf(va: Long, len: Int = 1): Int? = (va - t.addr).takeIf { it >= 0 && it + len <= tsize }?.let { tfoff + it.toInt() }

    /** Whether [va] opens with the frame-pointer prologue `push rbp; mov rbp, rsp` (55 48 89 e5). */
    private fun hasPrologue(va: Long): Boolean = foffOf(va, 4)?.let { elf.u32(it) == PROLOGUE } == true

    /**
     * The entry of the function holding [va]: the nearest prologue at or below it, searched back [ENTRY_BACK]
     * bytes and never past the listed start that holds it, else that listed start, else null.
     */
    private fun entryOf(va: Long): Long? {
        val i = listed.binarySearch(va)
        val at = if (i >= 0) i else -i - 2
        val start = if (at >= 0) listed[at] else null
        val floor = maxOf(start ?: t.addr, va - ENTRY_BACK, t.addr)
        var p = va
        while (p >= floor) {
            if (hasPrologue(p)) return p
            p--
        }
        return start
    }

    /** Whether a call to [va] lands on a function entry: a listed start, a prologue, or the byte after int3 padding. */
    private fun isEntry(va: Long): Boolean {
        if (listed.binarySearch(va) >= 0 || hasPrologue(va)) return true
        val o = foffOf(va) ?: return false
        return o > tfoff && elf.hw(o - 1) and 0xFF == INT3
    }

    /**
     * The function referencing both a `...Requested` and a `...With` string tail through a RIP-relative operand
     * (any instruction: ModRM mod=00 rm=101, then disp32 and up to four immediate bytes), as the arm64 search does
     * with ADRP pairs. Unique or null.
     */
    private fun findGetter(): Long? {
        val rq = elf.findTails("Requested").sorted().toLongArray()
        val wi = elf.findTails("With").sorted().toLongArray()
        if (rq.isEmpty() || wi.isEmpty()) return null
        val lo = minOf(rq.first(), wi.first())
        val hi = maxOf(rq.last(), wi.last())
        val byRq = HashSet<Long>()
        val byWi = HashSet<Long>()
        scanText { buf, len, base ->
            for (m in 0 until len) {
                if (buf[m].toInt() and MODRM_MASK != MODRM_RIP) continue
                val end = va(base + m) + 1 + 4 + le32(buf, m + 1)
                for (imm in IMM_SIZES) {
                    val target = end + imm
                    if (target < lo || target > hi) continue
                    val isRq = rq.binarySearch(target) >= 0
                    if (!isRq && wi.binarySearch(target) < 0) continue
                    val f = entryOf(va(base + m)) ?: continue
                    if (isRq) byRq.add(f) else byWi.add(f)
                }
            }
        }
        return byRq.filter { it in byWi }.singleOrNull()
    }

    /** File offsets of every direct `call rel32` to [target]. */
    private fun callersOf(target: Long): List<Int> {
        val out = ArrayList<Int>()
        scanText { buf, len, base ->
            for (q in 0 until len) {
                if (buf[q].toInt() and 0xFF != CALL_REL32) continue
                if (va(base + q) + CALL_LEN + le32(buf, q + 1) == target) out.add(base + q)
            }
        }
        return out
    }

    /**
     * The find-guard after the getter call at [call]: the first `jne` within [GUARD_SCAN] bytes that has exactly
     * one call (the lookup) between the getter call and itself, and that jumps forward over one or two calls
     * (SetHeader, optionally preceded by the package-name call) to land right after the last. Every call counted
     * here targets a function entry ([isEntry]), so a stray `e8` byte inside another instruction can't pass for one.
     */
    private fun guardAfter(call: Int, getter: Long): Site? {
        val after = call + CALL_LEN
        val window = elf.slice(after, minOf(GUARD_SCAN + MAX_SKIP + 8, tfoff + tsize - after))
        fun callTarget(i: Int): Long? {
            if (i < 0 || i + CALL_LEN > window.size || window[i].toInt() and 0xFF != CALL_REL32) return null
            val target = va(after + i) + CALL_LEN + le32(window, i + 1)
            return target.takeIf { isEntry(it) }
        }
        fun callsIn(from: Int, to: Int): List<Pair<Int, Long>> = (from..to - CALL_LEN).mapNotNull { i -> callTarget(i)?.let { i to it } }

        for (p in 0 until minOf(GUARD_SCAN, window.size - 6)) {
            val op = window[p].toInt() and 0xFF
            val (len, dest) = when {
                op == JNE_REL8 -> SHORT_JCC_LEN to p + SHORT_JCC_LEN + window[p + 1]
                op == 0x0F && window[p + 1].toInt() and 0xFF == JNE_REL32_2 -> NEAR_JCC_LEN to p + NEAR_JCC_LEN + le32(window, p + 2).toInt()
                else -> continue
            }
            if (dest <= p + len || dest - p > MAX_SKIP || dest > window.size) continue
            val before = callsIn(0, p)
            val inside = callsIn(p + len, dest)
            if (before.size != 1 || inside.size !in 1..2 || inside.last().first + CALL_LEN != dest) continue
            if ((inside.size == 2 && inside[0].second == inside[1].second) || inside.any { it.second == getter } || before[0].second == getter) continue
            return Site(after + p, len, after + dest)
        }
        return null
    }

    /** Walks `.text` in chunks; each chunk carries [CHUNK_TAIL] extra bytes so a disp32 never straddles two. */
    private inline fun scanText(block: (buf: ByteArray, len: Int, base: Int) -> Unit) {
        var off = 0
        while (off < tsize) {
            val len = minOf(CHUNK, tsize - off)
            val buf = elf.slice(tfoff + off, minOf(len + CHUNK_TAIL, tsize - off))
            block(buf, minOf(len, buf.size - CHUNK_TAIL).coerceAtLeast(0), tfoff + off)
            off += len
        }
    }

    private fun le32(b: ByteArray, i: Int): Long = (
        (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8) or
            ((b[i + 2].toInt() and 0xFF) shl 16) or (b[i + 3].toInt() shl 24)
        ).toLong()

    private companion object {
        const val MODRM_MASK = 0xC7
        const val MODRM_RIP = 0x05
        val IMM_SIZES = intArrayOf(0, 1, 2, 4)
        const val CALL_REL32 = 0xE8
        const val CALL_LEN = 5
        const val JNE_REL8 = 0x75
        const val JNE_REL32_2 = 0x85
        const val JMP_REL8 = 0xEB
        const val JMP_REL32 = 0xE9
        const val NOP = 0x90
        const val INT3 = 0xCC
        const val PROLOGUE = 0xE5894855L // 55 48 89 e5, read little-endian
        const val SHORT_JCC_LEN = 2
        const val NEAR_JCC_LEN = 6

        /** Bytes after the getter call searched for the guard, and the longest jump over the inject. */
        const val GUARD_SCAN = 0x40
        const val MAX_SKIP = 0x80

        /** The verify window starts this many bytes before the guard, so it covers the compare feeding it. */
        const val VERIFY_LEAD = 8

        /** How far back from a string reference [entryOf] looks for its function's prologue. */
        const val ENTRY_BACK = 0x2000L

        const val CHUNK = 1 shl 20
        const val CHUNK_TAIL = 16
    }
}
