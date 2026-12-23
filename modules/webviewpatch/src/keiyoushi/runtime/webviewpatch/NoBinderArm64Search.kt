package keiyoushi.runtime.webviewpatch

/**
 * Shared arm64 search for [NoBinderLocator]: finds the one `" for the frame/document scope"` xref, decides
 * the era (standalone `ReportNoBinderForInterface` vs. inlined into `BindInterface`), and computes the
 * patch site. Built once per [Elf] (see [Elf.noBinderArm64]) and shared by the two arm64 strategies.
 *
 * Fail-closed throughout: the anchor string must be present and referenced exactly once, the enclosing
 * function must open with a real prologue, and the inlined patch bl must sit behind the exact
 * concat-then-`ReportBadMessage` instruction shape; anything else is a no-match with a specific reason.
 */
internal class NoBinderArm64Search(private val elf: Elf) {
    private val text = elf.named[SEC_TEXT]
    private val taddr = text?.addr ?: 0L
    private val tfoff = (text?.foff ?: 0L).toInt()
    private val n = ((text?.size ?: 0L) / 4).toInt()

    private fun word(i: Int): Long = elf.u32le(tfoff + i * 4)

    /** The one result, computed once. */
    val result: NoBinderResult by lazy { compute() }

    /**
     * `.text` VAs where an ADRP(+ADD/LDR) materialises a pointer into [targets]. Mirrors the XRW sweep's
     * ADRP lookahead (up to five instructions, stopping when the ADRP's register is overwritten).
     */
    private fun stringXrefs(targets: Set<Long>): List<Long> {
        if (targets.isEmpty()) return emptyList()
        val out = ArrayList<Long>()
        var idx = 0
        while (idx < n) {
            val w = word(idx)
            if (isAdrp(w)) {
                val pc = taddr + 4L * idx
                val page = adrpPage(pc, w)
                val reg = rd(w)
                var k = 1
                while (k <= 5) {
                    val j = idx + k
                    if (j >= n) break
                    val nw = word(j)
                    if (isAddImm(nw) && rn(nw) == reg) {
                        if (page + addImmShifted(nw) in targets) out.add(pc)
                        break
                    }
                    if (isLdrXUimm(nw) && rn(nw) == reg) {
                        if (page + ldrXUimmOff(nw) in targets) out.add(pc)
                        break
                    }
                    if (rd(nw) == reg) break
                    k++
                }
            }
            idx++
        }
        return out
    }

    /**
     * The entry of the function containing word [idx]: the nearest preceding `paciasp`, else the nearest
     * preceding `stp x29,x30,[sp,#-k]!`. Identical to [Arm64AdderSearch.entryOf] but in word-index space.
     */
    private fun entryOf(idx: Int): Int? {
        val lo = maxOf(0, idx - ENTRY_SCAN_BACK)
        for (i in idx downTo lo) if (isPaciasp(word(i))) return i
        for (i in idx downTo lo) if (isStpFpLr(word(i))) return i
        return null
    }

    private fun compute(): NoBinderResult {
        if (text == null || n == 0) return NoBinderResult.noMatch("no .text")
        val anchors = elf.findTails(ANCHOR_STR).toHashSet()
        if (anchors.size != 1) return NoBinderResult.noMatch("frame-scope string copies=${anchors.size}")
        val anchorPcs = stringXrefs(anchors)
        if (anchorPcs.size != 1) return NoBinderResult.noMatch("frame-scope xref sites=${anchorPcs.size}")
        val anchorPc = anchorPcs[0]
        val aIdx = ((anchorPc - taddr) / 4).toInt()
        val entryIdx = entryOf(aIdx) ?: return NoBinderResult.noMatch("no enclosing prologue for the frame-scope xref")

        val nobinds = elf.findTails(NOBIND_STR).toHashSet()
        val nobindPcs = stringXrefs(nobinds)
        val inlined = nobindPcs.any { entryOf(((it - taddr) / 4).toInt()) == entryIdx }

        return if (inlined) inlinedSite(aIdx) else standaloneSite(aIdx, entryIdx)
    }

    /**
     * Standalone era: the anchor sits in its own small `ReportNoBinderForInterface`; patch is RET-at-entry.
     * Guards: the enclosing function carries no `"No binder"` xref (caller decided), the anchor is within
     * [STANDALONE_FN_CAP] of the entry, and the entry word is a real prologue.
     */
    private fun standaloneSite(aIdx: Int, entryIdx: Int): NoBinderResult {
        if (aIdx - entryIdx > STANDALONE_FN_CAP) {
            return NoBinderResult.noMatch("standalone but frame-scope xref far from entry (+${(aIdx - entryIdx) * 4})")
        }
        val entryWord = word(entryIdx)
        if (!isPaciasp(entryWord) && !isStpFpLr(entryWord)) return NoBinderResult.noMatch("standalone entry is not a prologue")
        val entryVa = taddr + 4L * entryIdx
        val foff = (tfoff + (entryVa - taddr)).toInt()
        // RET-at-entry: the verify window starts at the entry, so verifyVa == site.
        return NoBinderResult.emit(entryVa, elf.sliceHex(foff, 16), "c0035fd6", entryVa, "standalone")
    }

    /**
     * Inlined era: `ReportNoBinderForInterface` is folded into `BindInterface`'s no-binder branch. After the
     * anchor the compiler emits the `error + " for the frame/document scope"` concat (a bl writing a
     * stack-temp `std::string`) and then `broker_receiver().ReportBadMessage(...)` (a bl whose receiver x0
     * is `this + broker-offset`). The patch NOPs that `ReportBadMessage` bl; the receiver's destructor in
     * the normal epilogue still closes the pipe.
     *
     * Site = the first bl after the anchor whose x0 is a shifted-register `add x0, xHost, xOff` (the
     * receiver), which must be preceded by at least one bl whose x0 is a stack-temp add/sub (the concat).
     * The register-only receiver test means an ADRP string-pointer completion (`add x0, x0, #imm`) can
     * never be mistaken for the receiver.
     */
    private fun inlinedSite(aIdx: Int): NoBinderResult {
        var concat = -1
        var report = -1
        var k = aIdx
        val end = minOf(aIdx + BL_SCAN, n)
        while (k < end) {
            if (isBl(word(k))) {
                when (x0Source(k, aIdx)) {
                    X0.STACK -> if (concat < 0) concat = k
                    X0.HOST -> if (concat >= 0) {
                        report = k
                        break
                    }
                    else -> {}
                }
            }
            k++
        }
        if (concat < 0) return NoBinderResult.noMatch("inlined: no stack-temp concat bl after the anchor")
        if (report < 0) return NoBinderResult.noMatch("inlined: no receiver ReportBadMessage bl after the concat")
        val site = taddr + 4L * report
        val foff = (tfoff + (site - taddr)).toInt()
        // NOP target: the verify window is the 16 bytes ending at and including the ReportBadMessage bl,
        // so it starts 12 bytes before the patch site.
        return NoBinderResult.emit(site, elf.sliceHex(foff - 12, 16), "1f2003d5", site - 12, "inlined")
    }

    private enum class X0 { STACK, HOST, OTHER }

    /**
     * How the x0 argument of the bl at word [blIdx] is formed, reading back up to [X0_LOOKBACK]
     * instructions (never before the anchor at [aIdx]):
     * - STACK: an immediate `add`/`sub x0, <sp|x29>, #imm` — a stack-temp pointer (the concat dest).
     * - HOST: a shifted-register `add x0, xBase, xOff` with xBase neither sp nor x29 — `this + offset`.
     * - OTHER: anything else, including x0 left by a call or by any other instruction, or not written in the
     *   window. Only the last writer counts: an add further back no longer holds at the bl.
     */
    private fun x0Source(blIdx: Int, aIdx: Int): X0 {
        val lo = maxOf(aIdx, blIdx - X0_LOOKBACK)
        var j = blIdx - 1
        while (j >= lo) {
            val w = word(j)
            if (isBl(w) || isBlr(w)) return X0.OTHER
            if (writesX0(w)) {
                if (isAddImm(w) || isSubImm(w)) return if (rn(w) == 29L || rn(w) == 31L) X0.STACK else X0.OTHER
                if (isAddShiftedReg(w)) return if (rn(w) == 29L || rn(w) == 31L) X0.STACK else X0.HOST
                return X0.OTHER
            }
            j--
        }
        return X0.OTHER
    }

    internal companion object {
        /** The unique on-target anchor string (frame broker scope suffix). Shared with [NoBinderThumbSearch]. */
        const val ANCHOR_STR = " for the frame/document scope"

        /** The multi-xref "No binder" string, used only to tell the standalone era from the inlined one. */
        const val NOBIND_STR = "No binder found for interface "

        /** Back-scan span (words) for the nearest prologue; matches [Arm64AdderSearch]. */
        const val ENTRY_SCAN_BACK = 4000

        /** A standalone `ReportNoBinderForInterface` is tiny; the anchor sits within this many words of entry. */
        const val STANDALONE_FN_CAP = 64

        /** Forward span (words) the inlined concat/ReportBadMessage bls are searched over. */
        const val BL_SCAN = 40

        /** Look-back span (words) for the add/sub feeding a bl's x0. */
        const val X0_LOOKBACK = 8
    }
}

/** `sub xN, xBase, #imm` (64-bit immediate). */
internal const val SUB_IMM = 0xD1000000L
internal const val SUB_IMM_MASK = 0xFF800000L

/** `add xN, xBase, xOff{, shift}` (64-bit shifted-register ADD). */
internal const val ADD_SHIFTED_REG = 0x8B000000L
internal const val ADD_SHIFTED_REG_MASK = 0xFF200000L

internal fun isSubImm(w: Long): Boolean = (w and SUB_IMM_MASK) == SUB_IMM

internal fun isAddShiftedReg(w: Long): Boolean = (w and ADD_SHIFTED_REG_MASK) == ADD_SHIFTED_REG
