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

    /** Cheap path+size+mtime identity for [lib], no file read. Wraps [NativeMemory.cheapKey]. */
    fun cheapKey(lib: NativeMemory.MappedLib): String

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
 * Fail-safe by construction, mirroring [XrwStripEngine]'s write path but without its survival state machine
 * (the drop has no cheap self-test, so its safety rests on the shape-verified locate and the verify-window
 * re-check):
 *  - the per-device [GiveUp] flag is checked FIRST: a device whose `/proc/self/mem` writes keep being refused
 *    has given up locally (the same guard the XRW patch uses, tracked by this patch's own flag in its own
 *    [store]), and nothing is written; nor is it when the XRW patch has given up on the device
 *    ([headerPatchGaveUp]), since it writes the same library the same way;
 *  - a non-arm64/arm32 ABI, or any locator no-match (an unsupported WebView era on either ABI), returns an
 *    `"unsupported:…"` status and writes nothing;
 *  - the located site must still carry its shape-verified 16-byte window live before the patch is written;
 *    a mismatch returns `"failed:…"` and writes nothing;
 *  - an already-patched site (an earlier runtime version in this process wrote it) is adopted without a
 *    second write, checked BEFORE the verify window, since patching a standalone site rewrites the window's
 *    own first word;
 *  - a kernel that refuses the write is deterministic for this build (hardened `proc_mem`), so the build is
 *    blocklisted and counted toward [GiveUp] at once, exactly like the XRW patch.
 *
 * The located site is cached per WebView build in [store], like [XrwStripEngine]'s `cachedApply`: a cheap
 * path+size+mtime identity maps to the library's sha and the sha to the located site, so a build already
 * located re-applies from the record (with the verify-window re-check) without mapping or locating the ~150 MB
 * library again. The store is the app's own `filesDir` file and survives restarts; it is shared with no other
 * patch.
 *
 * Floor: the standalone (~M130) and inlined (M138+) shapes only, arm64 and arm32 alike, the same era reasoning as
 * the locator; below that is unsupported.
 */
internal class NoBinderDrop(
    private val ops: NoBinderOps,
    private val store: KvStore,
    private val headerPatchGaveUp: () -> Boolean = { false },
    private val version: Int = NOBINDER_LOCATOR_VERSION,
) {

    /**
     * Applies the drop once, returning an [apply]-style status string ([Entry.statusToResponse] maps it):
     * `"applied"`, `"unsupported:<detail>"` or `"failed:<detail>"`. Never writes on anything but a
     * shape-verified, live-window-confirmed site, and never once [GiveUp] has disabled the device.
     */
    fun apply(): String {
        // Per-device give-up FIRST: this patch's own (the kernel keeps refusing the write), or the header
        // patch's (three builds died on this device after an in-process write, so it tolerates none).
        if (GiveUp.isDisabled(store, version) || headerPatchGaveUp()) return "failed:no-binder drop disabled on this device"

        val lib = ops.findLib() ?: return "failed:WebView library not mapped yet"
        // An unsupported ABI (x86/x86_64/other) is covered neither here nor by the locator; arm64 and arm32
        // both reach the locator, which emits for its supported eras and no-matches below.
        if (lib.abi != "arm64" && lib.abi != "arm32") return "unsupported:WebView ${lib.abi} not covered"

        // Cheap identity (path + size + mtime) -> sha, so a build already located needs no 150 MB map or hash:
        // the persisted cheap-key -> sha and sha -> record carry what the re-apply needs.
        val cheapKey = ops.cheapKey(lib)
        val knownSha = store.get(LIB_PREFIX + cheapKey)
        val cached = knownSha?.let { store.get(SHA_PREFIX + it) }
        when {
            cached == null -> Unit // fresh build, or sha not resolved yet: map, hash and locate below
            // A site an older locator found is located again, and a corrupt record too.
            cached.startsWith(NoBinderSite.PREFIX) -> if (stateStamp(cached) >= version) {
                NoBinderSite.parse(stateName(cached))?.let { return cachedApply(lib, it) }
            }
            stateName(cached) == NOMATCH && !negativeStateStale(cached, version) ->
                return "unsupported:${unsupportedDetail(lib.abi, null)}"
            stateName(cached) == BLOCKLISTED && !negativeStateStale(cached, version) ->
                return "failed:this WebView build was blocklisted after a refused write"
            // A stale negative, or an unreadable value, falls through to a fresh locate.
        }

        val mapped = ops.openLib(lib) ?: return "failed:could not map the WebView library"
        val sha = knownSha ?: mapped.sha256().also { store.put(LIB_PREFIX + cheapKey, it) }
        val result = try {
            ops.locate(mapped.source)
        } finally {
            mapped.close()
        }
        return attempt(lib, sha, result)
    }

    /** A fresh (or re-attempted) locate: verify the live window, adopt or write the patch, and cache the site. */
    private fun attempt(lib: NativeMemory.MappedLib, sha: String, result: NoBinderResult): String {
        val site = result.site ?: run {
            store.put(SHA_PREFIX + sha, stampState(NOMATCH, version))
            return "unsupported:${unsupportedDetail(lib.abi, result.reason)}"
        }
        // site non-null implies the locator emitted; these are the matching non-null fields of that emit.
        val record = NoBinderSite(site, result.verifyVa!!, result.verifyHex!!, result.patchHex!!)
        val status = applySite(lib, record) { store.put(SHA_PREFIX + sha, stampState(record.encode(), version)) }
        if (status == REFUSED) {
            // A refused write is deterministic for this build (hardened proc_mem), not an ambiguous crash:
            // blocklist it and count it toward the per-device give-up at once, exactly like the XRW patch.
            store.put(SHA_PREFIX + sha, stampState(BLOCKLISTED, version))
            GiveUp.recordBlocklisted(store, sha, version)
        }
        return status
    }

    /** A cached site re-applies without mapping or locating; the verify window is re-checked before the write. */
    private fun cachedApply(lib: NativeMemory.MappedLib, record: NoBinderSite): String = applySite(lib, record) {}

    /**
     * The shared write path for a known [record]: adopt an already-patched site first (patching a standalone
     * site rewrites the window's own first word, so the verify would no longer match), else re-check the live
     * verify window and write. [onApplied] caches the site on a fresh write; a cached re-apply passes a no-op.
     */
    private fun applySite(lib: NativeMemory.MappedLib, record: NoBinderSite, onApplied: () -> Unit): String {
        val patchBytes = record.patchHex.decodeHex()
        val siteLive = lib.loadBase + record.site
        if (ops.readMem(siteLive, patchBytes.size)?.contentEquals(patchBytes) == true) {
            onApplied()
            return "applied"
        }
        val verifyBytes = record.verifyHex.decodeHex()
        val liveWindow = ops.readMem(lib.loadBase + record.verifyVa, verifyBytes.size)
        if (liveWindow == null || !liveWindow.contentEquals(verifyBytes)) return "failed:verify window did not match"
        return if (ops.writeMem(siteLive, patchBytes)) {
            onApplied()
            "applied"
        } else {
            REFUSED
        }
    }

    private fun unsupportedDetail(abi: String, reason: String?): String = "WebView $abi no-binder drop not covered${reason?.let { " ($it)" }.orEmpty()}"

    companion object {
        const val LIB_PREFIX = "lib." // cheap lib-identity key -> sha
        const val SHA_PREFIX = "sha." // sha -> cached site record or terminal state
        const val NOMATCH = "nomatch" // locator found no clean site (unsupported build)
        const val BLOCKLISTED = "blocklisted" // a refused write: never write this build again

        private const val REFUSED = "failed:kernel refused the write"
    }
}

/**
 * Decision version of [NoBinderLocator], stamped on every cached site, no-match and blocklist entry. Bump it
 * whenever the locator's decisions change, so a build decided by an older one is located again. Pin the new
 * version in `NoBinderLocatorTest`.
 */
internal const val NOBINDER_LOCATOR_VERSION = 1

/** A located no-binder site cached per build: the patch site, its verify window and the bytes to write. */
internal data class NoBinderSite(val site: Long, val verifyVa: Long, val verifyHex: String, val patchHex: String) {
    fun encode(): String = "$PREFIX$site,$verifyVa,$verifyHex,$patchHex"

    companion object {
        const val PREFIX = "site:"

        fun parse(raw: String): NoBinderSite? {
            if (!raw.startsWith(PREFIX)) return null
            val parts = raw.removePrefix(PREFIX).split(',')
            if (parts.size != 4) return null
            val site = parts[0].toLongOrNull() ?: return null
            val verifyVa = parts[1].toLongOrNull() ?: return null
            if (parts[2].isEmpty() || parts[3].isEmpty()) return null
            return NoBinderSite(site, verifyVa, parts[2], parts[3])
        }
    }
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
