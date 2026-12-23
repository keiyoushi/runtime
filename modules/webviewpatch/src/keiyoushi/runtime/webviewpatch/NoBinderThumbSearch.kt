package keiyoushi.runtime.webviewpatch

/**
 * Shared arm32 (Thumb-2) search for [NoBinderLocator], the Thumb counterpart of [NoBinderArm64Search]: it
 * finds the one `" for the frame/document scope"` reference, decides the era (standalone
 * `ReportNoBinderForInterface` vs. inlined into the frame `BindInterface`), and computes the patch site.
 * Built once per [Elf] (see [Elf.noBinderThumb]) and shared by the two arm32 strategies.
 *
 * The anchor is the same string, with the same exactly-one-xref property, as on arm64 — but Thumb reaches
 * it through a PC-relative literal / MOVW+MOVT form (`ldr rD,[pc,#]` or `movw/movt rD` then `add rD,pc`),
 * not an ADRP, which is why the arm64 ADRP sweep sees none of these references. The resolver here is the
 * same one [ThumbModeLocator]/[ThumbLocator] use for their PIC string refs; reusing it (rather than the
 * naive absolute-word scan) is what lets arm32 reproduce the arm64 exactly-one-candidate gate.
 *
 * Fail-closed throughout: the anchor must be present and referenced exactly once, its enclosing function
 * must open with a real `push {..,lr}` prologue, and the inlined patch bl must sit behind the exact
 * receiver `add.w r0, rHost, #off` shape; anything else is a no-match with a specific reason.
 */
internal class NoBinderThumbSearch(private val elf: Elf) {
    private val t = elf.text()
    private val taddr = t.addr
    private val tfoff = t.foff.toInt()
    private val nhw = (t.size / 2).toInt()

    private fun hwIdx(i: Int): Int = elf.hw(tfoff + i * 2)

    /** The one result, computed once. */
    val result: NoBinderResult by lazy { compute() }

    private class TInsn(val addr: Long, val size: Int, val hw1: Int, val hw2: Int)

    private fun decodeOne(idx: Int): TInsn {
        val hw1 = hwIdx(idx)
        return if (isThumb32(hw1) && idx + 1 < nhw) {
            TInsn(taddr + 2L * idx, 4, hw1, hwIdx(idx + 1))
        } else {
            TInsn(taddr + 2L * idx, 2, hw1, 0)
        }
    }

    /** Linear Thumb decode from halfword index [startIdx], at most [maxInsns] instructions. */
    private fun decodeFrom(startIdx: Int, maxInsns: Int): List<TInsn> {
        val out = ArrayList<TInsn>(maxInsns)
        var i = startIdx
        while (i in 0 until nhw && out.size < maxInsns) {
            val ins = decodeOne(i)
            out.add(ins)
            i += ins.size / 2
        }
        return out
    }

    /**
     * `.text` VAs of the `add rD,pc` PIC sites whose nearest feeder in the [PIC_LOOKBACK] halfwords before
     * them resolves to [target]. For each `add rD,pc`, the nearest preceding `ldr rD,[pc,#]` (T1 16-bit) or
     * `movw`/`movt rD` pair supplies the PC-relative delta; no linear decode is involved, so a 32-bit
     * instruction straddling the back-scan can never desync the resolution (the same reasoning as
     * [ThumbModeLocator]).
     */
    private fun stringXrefs(targets: Set<Long>): List<Long> {
        if (targets.isEmpty()) return emptyList()
        val out = ArrayList<Long>()
        for (ai in 0 until nhw) {
            val va = resolvedVaAt(ai)
            if (va != null && va in targets) out.add(taddr + 2L * ai)
        }
        return out
    }

    private fun resolvedVaAt(ai: Int): Long? {
        val h = hwIdx(ai)
        if (!isThumbAddPc(h)) return null
        val rd = thumbAddPcRd(h)
        val pcBase = taddr + 2L * ai + 4
        var lit: Long? = null
        var movw: Int? = null
        var movt: Int? = null
        var k = ai - 1
        val lo = maxOf(0, ai - PIC_LOOKBACK)
        while (k >= lo) {
            val a = hwIdx(k)
            val b = if (k + 1 < nhw) hwIdx(k + 1) else 0
            val kva = taddr + 2L * k
            if (lit == null && rd < 8 && (a and LDR_LIT_T1_MASK) == LDR_LIT_T1 && ((a ushr 8) and 7) == rd) {
                lit = elf.rdword(((kva + 4) and 3L.inv()) + (a and 0xFF) * 4L)
            }
            if (k + 1 < ai && thumbMovwtRd(b) == rd) {
                if (movw == null && (a and MOVW_MASK) == MOVW) movw = thumbMovImm16(a, b)
                if (movt == null && (a and MOVT_MASK) == MOVT) movt = thumbMovImm16(a, b)
            }
            k--
        }
        val delta: Long = when {
            movw != null && movt != null -> (movt.toLong() shl 16) or movw.toLong()
            lit != null -> lit
            else -> return null
        }
        return (delta + pcBase) and 0xFFFFFFFFL
    }

    /** Nearest `push {..,lr}` / `push.w {..,lr}` at or below [va]. */
    private fun entryOf(va: Long): Long? {
        var k = ((va - taddr) / 2).toInt()
        val lo = maxOf(0, k - ENTRY_SCAN_BACK)
        while (k >= lo) {
            val h = hwIdx(k)
            if (isThumbPushLrT1(h)) return taddr + 2L * k
            if (h == PUSH_LR_W_HW1 && k + 1 < nhw && (hwIdx(k + 1) and PUSH_LR_W_LR_BIT) != 0) return taddr + 2L * k
            k--
        }
        return null
    }

    private fun compute(): NoBinderResult {
        if (nhw == 0) return NoBinderResult.noMatch("no .text")
        val anchors = elf.findTails(NoBinderArm64Search.ANCHOR_STR).toHashSet()
        if (anchors.size != 1) return NoBinderResult.noMatch("frame-scope string copies=${anchors.size}")
        val anchorPcs = stringXrefs(anchors)
        if (anchorPcs.size != 1) return NoBinderResult.noMatch("frame-scope xref sites=${anchorPcs.size}")
        val anchorPc = anchorPcs[0]
        val entry = entryOf(anchorPc) ?: return NoBinderResult.noMatch("no enclosing prologue for the frame-scope xref")

        // All copies of the multi-xref "No binder" string, like the arm64 search: a tail-merged build can hold
        // several, and the inlined BindInterface may reference any one of them, so checking only the first could
        // read an inlined build as standalone.
        val nobinds = elf.findTails(NoBinderArm64Search.NOBIND_STR).toHashSet()
        val inlined = stringXrefs(nobinds).any { entryOf(it) == entry }

        return if (inlined) inlinedSite(anchorPc) else standaloneSite(anchorPc, entry)
    }

    /**
     * Standalone era: the anchor sits in its own small `ReportNoBinderForInterface`; patch is `bx lr` at the
     * entry (the Thumb RET-at-entry, the same byte shape and reasoning as [ThumbLocator]'s standalone adder).
     * Guards: the enclosing function carries no `"No binder"` xref (caller decided) and the anchor is within
     * [STANDALONE_FN_CAP] halfwords of the entry.
     */
    private fun standaloneSite(anchorPc: Long, entry: Long): NoBinderResult {
        if (anchorPc - entry > STANDALONE_FN_CAP * 2) {
            return NoBinderResult.noMatch("standalone but frame-scope xref far from entry (+${anchorPc - entry})")
        }
        val foff = (tfoff + (entry - taddr)).toInt()
        // bx lr at entry: the verify window starts at the entry, so verifyVa == site.
        return NoBinderResult.emit(entry, elf.sliceHex(foff, 16), THUMB_BX_LR_PATCH, entry, "arm32-standalone")
    }

    /**
     * Inlined era: `ReportNoBinderForInterface` is folded into the frame `BindInterface` miss tail. After the
     * anchor the compiler emits the `error + " for the frame/document scope"` concat (a bl) and then
     * `broker_receiver().ReportBadMessage(...)`, whose receiver r0 is a member access `add.w r0, rHost, #off`
     * (off a large member offset). The patch neutralises that `ReportBadMessage` bl.
     *
     * Site = the first bl after the anchor whose r0 is set by `add.w/addw r0, rHost, #off` (off >=
     * [MIN_RECV_OFF], rHost neither sp nor pc), which must be preceded by at least one earlier bl (the
     * concat). The receiver-add signature is what tells the `ReportBadMessage` bl from the concat and the
     * two trailing `~std::string` destructor bls.
     *
     * The `ReportBadMessage` bl is a 32-bit BL, and across the corpus it is as often 2-aligned as 4-aligned,
     * so a 4-byte `nop.w` over it is not a single word-aligned store (it would straddle two words — the same
     * concurrent-modification hazard [ThumbInlinedLocator] avoids). Instead the patch overwrites the bl's
     * FIRST halfword with a 16-bit unconditional branch to the instruction right after it (`b .+4`), which
     * [NativeMemory.writeMem] lands as one aligned widened halfword store: a racing CPU reads either the
     * whole old BL or the whole new branch, never a torn mix, and both are valid. The branch skips the call
     * and continues exactly where `ReportBadMessage` (void, its side effect the renderer kill) would have
     * returned, so the two trailing destructor bls still run — semantically the arm64 NOP, reached through a
     * branch the function gains.
     */
    private fun inlinedSite(anchorPc: Long): NoBinderResult {
        val insns = decodeFrom(((anchorPc - taddr) / 2).toInt(), BL_SCAN)
        var concatSeen = false
        var report = -1
        for (k in insns.indices) {
            if (!isThumbBl(insns[k].size, insns[k].hw1, insns[k].hw2)) continue
            if (receiverFeeds(insns, k)) {
                report = k
                break
            }
            concatSeen = true
        }
        if (report < 0) return NoBinderResult.noMatch("inlined: no receiver ReportBadMessage bl after the anchor")
        if (!concatSeen) return NoBinderResult.noMatch("inlined: no concat bl before the ReportBadMessage bl")
        val site = insns[report].addr
        val foff = (tfoff + (site - taddr)).toInt()
        val patch = thumbForceBranch(site, site + 4) ?: return NoBinderResult.noMatch("inlined: branch-over out of range")
        // Branch-over of the report bl: the verify window ends at and includes the bl (its first halfword is
        // the one overwritten), so it starts 12 bytes before the site, as in the arm64 inlined era.
        return NoBinderResult.emit(site, elf.sliceHex(foff - 12, 16), patch, site - 12, "arm32-inlined")
    }

    /**
     * Whether the bl at [insns]\[k\] takes its r0 from a receiver `add.w/addw r0, rHost, #off` (off >=
     * [MIN_RECV_OFF], rHost neither sp nor pc) within [RECV_LOOKBACK] instructions before it, with no other
     * bl in between (which would clobber r0 with its own return value).
     */
    private fun receiverFeeds(insns: List<TInsn>, k: Int): Boolean {
        var j = k - 1
        val lo = maxOf(0, k - RECV_LOOKBACK)
        while (j >= lo) {
            val ins = insns[j]
            if (isThumbBl(ins.size, ins.hw1, ins.hw2)) return false
            val fed = thumbAddR0RnImm(ins.size, ins.hw1, ins.hw2)
            if (fed != null) return fed.second >= MIN_RECV_OFF
            j--
        }
        return false
    }

    internal companion object {
        /** Back-scan span (halfwords) for an `add rD,pc`'s feeding literal load or movw/movt. */
        const val PIC_LOOKBACK = 10

        /** Back-scan span (halfwords) for the nearest prologue; matches [ThumbLocator]. */
        const val ENTRY_SCAN_BACK = 4000

        /** A standalone `ReportNoBinderForInterface` is tiny; the anchor sits within this many halfwords of entry. */
        const val STANDALONE_FN_CAP = 64

        /** Forward span (instructions) the inlined concat/ReportBadMessage bls are searched over. */
        const val BL_SCAN = 40

        /** Look-back span (instructions) for the `add.w r0` feeding a bl's receiver. */
        const val RECV_LOOKBACK = 8

        /** The receiver member offset is large; a disassembler renders it hex, and it never collides with a small local. */
        const val MIN_RECV_OFF = 0x100L
    }
}
