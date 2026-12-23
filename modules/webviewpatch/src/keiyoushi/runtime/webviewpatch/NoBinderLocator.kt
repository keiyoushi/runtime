package keiyoushi.runtime.webviewpatch

/**
 * Pure-Kotlin structural locator for WebView's frame no-binder bad-message report
 * (`content::RenderFrameHostImpl::ReportNoBinderForInterface`, called from the frame
 * `BrowserInterfaceBrokerImpl::BindInterface` miss tail).
 *
 * Takes a [ByteArray] (the mapped `.so`) and returns a [NoBinderResult]; like [XrwLocator] it imports
 * nothing Android-specific and runs identically on the JVM and on device, and fails closed: it emits only
 * on a unique, shape-verified site, else no-match.
 *
 * The point of the site is Chrome parity for `navigator.share()`: when the WebShare Blink feature is
 * enabled but WebView registers no `ShareService` frame binder, a gesture-driven `share()` reaches this
 * miss tail. Unpatched, `ReportBadMessage(... " for the frame/document scope")` routes to
 * `RenderProcessHostImpl::OnMojoError` and the render process is killed. The patch neutralises only that
 * bad-message raise; `BindInterface`'s normal return still runs the `receiver` destructor (the mojo pipe
 * closes), so the renderer's `service_remote_` disconnect handler rejects the promise with `AbortError` —
 * the same `error.name` Chrome produces when the user dismisses the share sheet.
 *
 * The anchor is the error-string tail `" for the frame/document scope"`, present exactly once and
 * referenced by exactly one function on every WebView build 90-161, arm64 and arm32 alike. The patch shape
 * differs by era and ABI, so the locate is split into [NoBinderStrategy] implementations tried in order by
 * [strategies]:
 * - arm64 standalone (~M130): `ReportNoBinderForInterface` is its own function; patch is RET-at-entry.
 * - arm64 inlined (M138+): it is inlined into `BindInterface`'s no-binder branch; patch NOPs the inner
 *   `ReportBadMessage` call, leaving the receiver's destructor to close the pipe.
 * - arm32 standalone / inlined: the Thumb counterparts (see [NoBinderThumbSearch]) — `bx lr` at the
 *   standalone function entry, or a torn-safe 16-bit branch-over of the inlined `ReportBadMessage` bl.
 */
internal data class NoBinderResult(
    val site: Long?, // patch site VA (the ReportBadMessage bl to NOP, or the function entry for RET), or null (no-match)
    val verifyHex: String?, // the 16-byte verify window, or null
    val patchHex: String?, // patch bytes: arm64 RET c0035fd6 (standalone) / NOP 1f2003d5 (inlined)
    val verifyVa: Long?, // VA where the verify window begins (== site for RET, site-12 for the NOP), or null
    val strategy: String?, // "standalone" / "inlined", or null on no-match
    val reason: String?, // no-match reason, or null on emit
) {
    companion object {
        /** No-match, carrying only the [reason] (no site/window/patch/strategy). */
        fun noMatch(reason: String): NoBinderResult = NoBinderResult(null, null, null, null, null, reason)

        /** An emit: a located patch site with its verify window, patch bytes and owning strategy. */
        fun emit(
            site: Long,
            verifyHex: String,
            patchHex: String,
            verifyVa: Long,
            strategy: String,
        ): NoBinderResult = NoBinderResult(site, verifyHex, patchHex, verifyVa, strategy, null)
    }
}

/**
 * One era's locate. Fail-closed: returns a [NoBinderResult] with a non-null [NoBinderResult.site] only
 * when it is confident this build carries the shape it owns, else null (no-match). The two arm64
 * strategies read the single shared [NoBinderArm64Search] and each emits only for its regime; the regime
 * test is a strict partition (a build is inlined iff the anchor's enclosing function also references the
 * `"No binder found for interface "` string, standalone iff it does not), so they can never both emit.
 */
internal interface NoBinderStrategy {
    val id: String
    fun locate(elf: Elf): NoBinderResult?
}

/**
 * arm64 ~M130: `ReportNoBinderForInterface` is a standalone function whose only rodata reference is the
 * frame-scope string; patch is RET-at-entry (`c0035fd6`), the same byte shape and CMODX reasoning as
 * [Arm64OutOfLineStrategy]. Disjoint from [Arm64InlinedNoBinderStrategy] because that one requires the
 * anchor's enclosing function to ALSO carry a `"No binder"` xref (the inlined `BindInterface`), the exact
 * negation of this one's gate.
 */
internal object Arm64StandaloneNoBinderStrategy : NoBinderStrategy {
    override val id = "standalone"
    override fun locate(elf: Elf): NoBinderResult? = if (!elf.is64) null else elf.noBinderArm64().result.takeIf { it.strategy == id }
}

/**
 * arm64 M138+: `ReportNoBinderForInterface` is inlined into the frame `BindInterface` no-binder branch;
 * patch NOPs the inner `ReportBadMessage` bl (`1f2003d5`), the same byte shape as [Arm64InlinedStrategy].
 * Disjoint from [Arm64StandaloneNoBinderStrategy] by requiring the `"No binder"` xref to share the
 * anchor's enclosing function.
 */
internal object Arm64InlinedNoBinderStrategy : NoBinderStrategy {
    override val id = "inlined"
    override fun locate(elf: Elf): NoBinderResult? = if (!elf.is64) null else elf.noBinderArm64().result.takeIf { it.strategy == id }
}

/**
 * arm32 (Thumb-2) ~M130: `ReportNoBinderForInterface` is a standalone function whose only rodata reference
 * is the frame-scope string; patch is `bx lr` at the entry (Thumb RET-at-entry, the same shape and
 * reasoning as [ThumbLocator]'s standalone adder). The two arm32 strategies read the single shared
 * [NoBinderThumbSearch] and each emits only for its regime; the regime test is the same strict partition as
 * arm64 (inlined iff the anchor's enclosing function also carries a `"No binder"` xref), so they can never
 * both emit.
 */
internal object Arm32StandaloneNoBinderStrategy : NoBinderStrategy {
    override val id = "arm32-standalone"
    override fun locate(elf: Elf): NoBinderResult? = if (elf.is64) null else elf.noBinderThumb().result.takeIf { it.strategy == id }
}

/**
 * arm32 (Thumb-2) M138+: `ReportNoBinderForInterface` is inlined into the frame `BindInterface` miss tail;
 * the patch neutralises the inner `ReportBadMessage` bl with a torn-safe 16-bit branch-over (see
 * [NoBinderThumbSearch.inlinedSite]). Disjoint from [Arm32StandaloneNoBinderStrategy] by the same
 * `"No binder"` shared-xref partition the arm64 pair uses.
 */
internal object Arm32InlinedNoBinderStrategy : NoBinderStrategy {
    override val id = "arm32-inlined"
    override fun locate(elf: Elf): NoBinderResult? = if (elf.is64) null else elf.noBinderThumb().result.takeIf { it.strategy == id }
}

internal object NoBinderLocator {
    /**
     * Ordered, append-only locate registry. The strategies are disjoint by construction, so order only
     * decides which no-match reason surfaces when none emits, never which build gets claimed. Add a new
     * era by appending a strategy, never by editing an existing one.
     */
    internal val strategies: List<NoBinderStrategy> = listOf(
        Arm64StandaloneNoBinderStrategy, // arm64 ~M130
        Arm64InlinedNoBinderStrategy, // arm64 M138+
        Arm32StandaloneNoBinderStrategy, // arm32 ~M130
        Arm32InlinedNoBinderStrategy, // arm32 M138+
    )

    fun locate(bytes: ByteArray): NoBinderResult = locate(ArrayByteSource(bytes))

    fun locate(src: ByteSource): NoBinderResult {
        val elf = Elf(src)
        for (strategy in strategies) {
            strategy.locate(elf)?.takeIf { it.site != null }?.let { return it }
        }
        return NoBinderLocatorReasons.pick(elf)
    }
}

/**
 * On a no-match, surface the most specific reason the per-ABI search recorded, rather than a bland
 * catch-all. Mirrors the way an [XrwLocator] no-match carries the losing era's reason.
 */
internal object NoBinderLocatorReasons {
    fun pick(elf: Elf): NoBinderResult = if (elf.is64) elf.noBinderArm64().result else elf.noBinderThumb().result
}
