package keiyoushi.runtime.webviewpatch

import keiyoushi.lib.runtime.RuntimeHost

/**
 * The side-effecting dependencies the [NoBinderDrop] apply touches, behind one seam so the apply decision
 * runs off-device against fakes. The real implementation ([AndroidNoBinderOps]) wraps the
 * [NativeMemory] / [NoBinderLocator] calls directly — the SAME generic memory/map primitives the XRW patch
 * uses through [NativeOps], kept as their own objects rather than forked. The XRW-specific survival/self-test
 * machinery of [XrwStripEngine] is not reused: the no-binder drop has no cheap loopback self-test (nothing on
 * the wire changes), so its safety rests only on the shape-verified locate and the verify-window re-check here.
 */
internal interface NoBinderOps {
    /** The mapped WebView library, or null (cold process / not mapped). Wraps [NativeMemory.findWebViewLib]. */
    fun findLib(): NativeMemory.MappedLib?

    /** Maps the `.so` bytes the locator needs, or null on failure. Wraps [NativeMemory.mapSo]. */
    fun openLib(lib: NativeMemory.MappedLib): MappedImage?

    /** Structural locate of the no-binder bad-message raise over [src]. Wraps [NoBinderLocator.locate]. */
    fun locate(src: ByteSource): NoBinderResult

    /** Reads [len] bytes of our own process memory at [va], or null. Wraps [NativeMemory.readMem]. */
    fun readMem(va: Long, len: Int): ByteArray?

    /** Copy-on-write self-patch at [va], true only on a verified read-back. Wraps [NativeMemory.writeMem]. */
    fun writeMem(va: Long, bytes: ByteArray): Boolean
}

/**
 * The "blanket drop": locate WebView's frame no-binder bad-message raise ([NoBinderLocator]) and neutralise it
 * in this process's own copy-on-write page of the shared WebView library, so a gesture-driven `navigator.share()`
 * that reaches the no-`ShareService`-binder miss tail no longer kills the renderer. No logic is added at the
 * site: the located RET/NOP is written whole, exactly as the locator planned it, or nothing is written at all.
 *
 * Fail-safe by construction, mirroring [XrwStripEngine]'s write path but without its survival state machine:
 *  - a non-arm64/arm32 ABI, or any locator no-match (an unsupported WebView era on either ABI), returns an
 *    `"unsupported:…"` status and writes nothing;
 *  - the located site must still carry its shape-verified 16-byte window live before the patch is written;
 *    a mismatch returns `"failed:…"` and writes nothing;
 *  - an already-patched site (an earlier runtime version in this process wrote it) is adopted without a
 *    second write — checked BEFORE the verify window, since patching a standalone site rewrites the window's
 *    own first word.
 *
 * Floor: standalone (~M130) and inlined (M138+) arm64 shapes only, the same era reasoning as the locator;
 * below that, or arm32, is unsupported.
 */
internal class NoBinderDrop(private val ops: NoBinderOps) {

    /**
     * Applies the drop once, returning an [apply]-style status string ([Entry.statusToResponse] maps it):
     * `"applied"`, `"unsupported:<detail>"` or `"failed:<detail>"`. Never writes on anything but a
     * shape-verified, live-window-confirmed arm64 site.
     */
    fun apply(): String {
        val lib = ops.findLib() ?: return "failed:WebView library not mapped yet"
        // An unsupported ABI (x86/x86_64/other) is covered neither here nor by the locator; arm64 and arm32
        // both reach the locator, which emits for its supported eras and no-matches below.
        if (lib.abi != "arm64" && lib.abi != "arm32") return "unsupported:WebView ${lib.abi} not covered"

        val mapped = ops.openLib(lib) ?: return "failed:could not map the WebView library"
        val result = try {
            ops.locate(mapped.source)
        } finally {
            mapped.close()
        }

        val site = result.site
            ?: return "unsupported:${unsupportedDetail(lib.abi, result.reason)}"
        // site non-null implies the locator emitted; these are the matching non-null fields of that emit.
        val verifyVa = result.verifyVa!!
        val verifyHex = result.verifyHex!!
        val patchHex = result.patchHex!!

        val patchBytes = patchHex.decodeHex()
        val siteLive = lib.loadBase + site
        // Adopt an already-patched site FIRST: on the standalone era the verify window starts at the patch
        // site, so a prior patch has already overwritten the window's first word and the verify below would
        // (correctly) no longer match. Reading the live bytes back is authoritative.
        if (ops.readMem(siteLive, patchBytes.size)?.contentEquals(patchBytes) == true) return "applied"

        val verifyBytes = verifyHex.decodeHex()
        val liveWindow = ops.readMem(lib.loadBase + verifyVa, verifyBytes.size)
        if (liveWindow == null || !liveWindow.contentEquals(verifyBytes)) {
            return "failed:verify window did not match"
        }

        return if (ops.writeMem(siteLive, patchBytes)) "applied" else "failed:kernel refused the write"
    }

    private fun unsupportedDetail(abi: String, reason: String?): String = "WebView $abi no-binder drop not covered${reason?.let { " ($it)" }.orEmpty()}"
}

/**
 * Process-wide record that the no-binder browser-side drop is live in THIS process, and the one gate the
 * renderer-side WebShare enable hangs on.
 *
 * **Contract (the WebShare coupling).** `navigator.share()` needs two independent patches to work rather than
 * kill the renderer: the browser-side drop here (so the no-`ShareService`-binder miss raises no bad message)
 * AND the `WebShare` Blink runtime feature enabled renderer-side ([NativeWebApis], which appends it to
 * `--enable-blink-features`). [NativeWebApis.requestedFeatures] adds `WebShare` to its enable list IF AND ONLY
 * IF [isApplied] holds, and [isApplied] is set ([markApplied]) only after [NoBinderDrop.apply] returned
 * `"applied"` — i.e. the native write succeeded and read back. So it is impossible to enable `WebShare`
 * renderer-side without the browser-side drop already in place; without the drop, enabling the feature would
 * route the gesture-driven `share()` into a `ReportBadMessage` that kills the renderer. [Entry] therefore
 * applies `no-binder-drop` before `native-web-apis` so this flag is set when the feature list is built.
 *
 * Held in [RuntimeHost.state] (as a [String], the only kind the next runtime version can read) so it survives
 * a runtime hand-over, exactly like [NativeWebApis]'s own applied-record.
 */
internal object NoBinderDropState {
    private const val APPLIED_KEY = "webviewpatch.nobinder.applied"

    /** Whether the browser-side drop is live in this process (its native write succeeded). */
    fun isApplied(): Boolean = RuntimeHost.state[APPLIED_KEY] is String

    /** Records that the drop is live, so the renderer-side WebShare enable may proceed. */
    fun markApplied() {
        RuntimeHost.state[APPLIED_KEY] = "applied"
    }
}
