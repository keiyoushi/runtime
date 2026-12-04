package keiyoushi.runtime.webviewpatch

import android.content.Context
import android.os.Bundle
import keiyoushi.lib.webviewpatch.WebViewPatches
import keiyoushi.lib.webviewpatch.WebViewPatchesV2
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.thread

/**
 * The Keiyoushi Runtime's implementation of [WebViewPatches], a catalog of WebView compatibility patches keyed
 * by id:
 *  - `"requested-with"` — drops WebView's `X-Requested-With` header by an in-process native patch ([XrwStripper]
 *    over [XrwStripEngine]).
 *  - `"native-web-apis"` — turns WebView's switched-off Blink web APIs back on, native, by appending
 *    `--enable-blink-features` to the app process's `CommandLine` ([NativeWebApis]).
 *  - `"no-binder-drop"` — neutralises WebView's frame no-binder bad-message raise by an in-process native patch
 *    ([NoBinderDropPatch] over [NoBinderDrop]), so a gesture-driven `navigator.share()` no longer kills the
 *    renderer. It also gates `native-web-apis`'s `WebShare` enable (see [NoBinderDropState]).
 *
 * It owns the one copy of the patch machinery in the process; extensions reach it through the thin
 * `lib:webviewpatch` shim. Each patch records that it is applied in process-wide shared state ([RuntimeSharedState]
 * for `requested-with`, [RuntimeHost.state][keiyoushi.lib.runtime.RuntimeHost] for `native-web-apis`), so a later
 * caller — or a newer runtime version loaded mid-session — reads that the patch is already live and returns
 * without writing again. An unknown id returns `"unknown"` and never throws.
 *
 * [apply] applies one patch; [applyAll] applies several in one call and version-checks each against the catalog
 * ([PATCH_VERSIONS]). Both return only once every patch has applied and self-tested, so a caller can hold every
 * WebView request until it has read the statuses. The WebView library is mapped before the first navigation by
 * [warmWebViewLibrary].
 */
object Entry : WebViewPatches, WebViewPatchesV2 {

    private const val REQUESTED_WITH = "requested-with"
    private const val NATIVE_WEB_APIS = "native-web-apis"
    private const val NO_BINDER_DROP = "no-binder-drop"

    /**
     * The catalog version of each patch this runtime serves. [applyAll] reports `"outdated:<version>"` for a
     * known id whose version is below the one a caller asks for, so a newer extension can require a fixed or
     * extended patch. Bump an id's version when its behaviour changes in a way a caller might depend on.
     */
    private val PATCH_VERSIONS = mapOf(
        REQUESTED_WITH to 1,
        NATIVE_WEB_APIS to 1,
        NO_BINDER_DROP to 1,
    )

    /**
     * The order several patches apply in when requested together — not requests' order. `no-binder-drop` goes
     * first: `native-web-apis` reads its applied flag ([NoBinderDropState]) to decide whether to enable
     * `WebShare`, and it warms the provider without launching a renderer (so it does not break the timing
     * below). `native-web-apis` must then append its command-line switch before any WebView renderer launches,
     * and `requested-with`'s self-test warms a throwaway WebView (which can launch one), so it goes last. An id
     * not listed keeps its position after the listed ones. The returned map is keyed by id, so this order isn't
     * caller-visible.
     */
    private val APPLY_ORDER = listOf(NO_BINDER_DROP, NATIVE_WEB_APIS, REQUESTED_WITH)

    override suspend fun apply(id: String, context: Context, runJob: Job?): String = applyOne(id, context, runJob)

    // Reads the request Bundle into plain (id -> minVersion) pairs, applies, and writes the plain results back
    // out as a Bundle. The Bundle touching (readRequest/writeResponse) is the only Android here; the catalog
    // check, apply order and status-to-fields mapping (statusToResponse) are pure and unit-tested. An id gated
    // out by the catalog check never reaches applyOne, so an all-gated batch touches no WebView.
    override suspend fun applyAll(request: Bundle, context: Context, runJob: Job?): Bundle {
        val requests = readRequest(request)
        val results = requests.keys
            .sortedBy { APPLY_ORDER.indexOf(it).takeIf { i -> i >= 0 } ?: APPLY_ORDER.size }
            .associateWith { id ->
                val version = PATCH_VERSIONS[id] ?: 0
                val status = catalogStatus(PATCH_VERSIONS[id], requests.getValue(id)) ?: applyOne(id, context, runJob)
                statusToResponse(status, version)
            }
        return writeResponse(results)
    }

    private suspend fun applyOne(id: String, context: Context, runJob: Job?): String {
        val app = context.applicationContext
        return when (id) {
            REQUESTED_WITH -> try {
                applyRequestedWith(app, runJob)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                failedStatus(t)
            }
            // NativeWebApis.enable is fail-safe on its own: it only maps CancellationException out.
            NATIVE_WEB_APIS -> NativeWebApis.enable(app)
            // NoBinderDropPatch.apply is fail-safe on its own too (maps CancellationException out).
            NO_BINDER_DROP -> NoBinderDropPatch.apply(app)
            else -> "unknown"
        }
    }

    private suspend fun applyRequestedWith(app: Context, runJob: Job?): String {
        XrwStripper.hostUnsupportedReason()?.let { return "unsupported:$it" }

        val status = singleFlightApply(RuntimeSharedState.applyLock, { XrwStripper.stripped() }) {
            warmWebViewLibrary(app)
            XrwStripper.patchProcess(app)
            // stripped() reads the live bytes and is authoritative; lastStatus only supplies the failure detail.
            if (XrwStripper.stripped()) {
                "applied"
            } else {
                val detail = XrwStripper.lastStatus()
                if (detail == null || detail == "applied") "failed:patch did not take" else detail
            }
        }

        if (status == "applied") {
            confirmSurvival(runJob, XrwStripper::hasPendingSurvival) { XrwStripper.markRunSurvived(app) }
        }
        return status
    }

    // Constructing a WebView maps the provider's native library into this process. The run loads nothing and
    // resolves at once. A host that can't build a WebView falls through to patchProcess finding no library.
    private suspend fun warmWebViewLibrary(app: Context) {
        runCatching { runWebView<Unit>(app) { resolve(Unit) } }
    }

    private fun failedStatus(t: Throwable): String = "failed:${t.message ?: t.javaClass.simpleName}"

    // Reads the request Bundle into plain (id -> minVersion) pairs. Ignores KEY_SCHEMA, any non-Bundle key and a
    // nested Bundle with no minVersion (default 1), so an unexpected shape yields fewer requests, never a throw.
    private fun readRequest(request: Bundle): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        for (key in request.keySet()) {
            if (key == WebViewPatchesV2.KEY_SCHEMA) continue
            val nested = runCatching { request.getBundle(key) }.getOrNull() ?: continue
            out[key] = nested.getInt(WebViewPatchesV2.KEY_MIN_VERSION, 1)
        }
        return out
    }

    // Writes the plain per-id results back out as the result Bundle.
    private fun writeResponse(results: Map<String, PatchResponse>): Bundle {
        val bundle = Bundle()
        bundle.putInt(WebViewPatchesV2.KEY_SCHEMA, WebViewPatchesV2.SCHEMA)
        for ((id, result) in results) {
            val nested = Bundle()
            nested.putString(WebViewPatchesV2.KEY_STATE, result.state)
            result.scope?.let { nested.putString(WebViewPatchesV2.KEY_SCOPE, it) }
            result.detail?.let { nested.putString(WebViewPatchesV2.KEY_DETAIL, it) }
            nested.putInt(WebViewPatchesV2.KEY_VERSION, result.version)
            bundle.putBundle(id, nested)
        }
        return bundle
    }
}

/** One patch's [WebViewPatchesV2.applyAll] result as plain Kotlin fields, before [Bundle] serialisation. */
internal data class PatchResponse(val state: String, val scope: String?, val detail: String?, val version: Int)

/**
 * Maps an [apply]-style [status] string and the patch's catalog [version] to the structured [PatchResponse] the
 * [WebViewPatchesV2.applyAll] result carries. `"applied"` → [STATE_APPLIED][WebViewPatchesV2.STATE_APPLIED];
 * `"applied:next-renderer"` → applied with [SCOPE_NEXT_RENDERER][WebViewPatchesV2.SCOPE_NEXT_RENDERER];
 * `"unsupported:<detail>"`/`"failed:<detail>"` carry the detail; `"outdated:…"` and `"unknown"` map to their
 * states (the version field already carries the catalog version). An unrecognised head maps to
 * [STATE_FAILED][WebViewPatchesV2.STATE_FAILED] carrying the whole status, never throwing.
 */
internal fun statusToResponse(status: String, version: Int): PatchResponse {
    val head = status.substringBefore(':')
    val tail = status.substringAfter(':', "").ifEmpty { null }
    return when (head) {
        WebViewPatchesV2.STATE_APPLIED -> PatchResponse(WebViewPatchesV2.STATE_APPLIED, scope = tail, detail = null, version = version)
        WebViewPatchesV2.STATE_UNSUPPORTED -> PatchResponse(WebViewPatchesV2.STATE_UNSUPPORTED, scope = null, detail = tail, version = version)
        WebViewPatchesV2.STATE_FAILED -> PatchResponse(WebViewPatchesV2.STATE_FAILED, scope = null, detail = tail, version = version)
        WebViewPatchesV2.STATE_OUTDATED -> PatchResponse(WebViewPatchesV2.STATE_OUTDATED, scope = null, detail = null, version = version)
        WebViewPatchesV2.STATE_UNKNOWN -> PatchResponse(WebViewPatchesV2.STATE_UNKNOWN, scope = null, detail = null, version = version)
        else -> PatchResponse(WebViewPatchesV2.STATE_FAILED, scope = null, detail = status, version = version)
    }
}

/**
 * The status a catalog-version check gives a requested patch, or null when it passes and the patch should be
 * applied. [version] is the id's catalog version in this runtime, or null when the runtime doesn't know the id;
 * [minVersion] is the lowest version the caller asked for. Gives `"unknown"` for an absent id and
 * `"outdated:<version>"` when the runtime's version is below [minVersion].
 */
internal fun catalogStatus(version: Int?, minVersion: Int): String? = when {
    version == null -> "unknown"
    version < minVersion -> "outdated:$version"
    else -> null
}

/**
 * Promotes a patch awaiting survival ([pending]) to OK through [promote], always off the calling thread's
 * hot path. With a [runJob], it promotes once that run ends: a completion handler runs synchronously on the
 * thread that completes the job (often Main) and must not block, so the store write (load, fsync, rename)
 * goes to a thread of its own. With no run, the attempt itself — the patch and the self-test's in-process
 * WebView load — is the only run there is, so it promotes now; otherwise the build would stay unconfirmed,
 * and every later launch would count the clean exit as a crash until a good build is blocklisted.
 * [promote] takes the pending record atomically, so several callers may race here but only one promotes.
 */
internal suspend fun confirmSurvival(runJob: Job?, pending: () -> Boolean, promote: () -> Unit) {
    if (!pending()) return
    if (runJob == null) {
        withContext(Dispatchers.IO) { if (pending()) promote() }
    } else {
        runJob.invokeOnCompletion {
            thread(name = "xrw-survival", isDaemon = true) { if (pending()) promote() }
        }
    }
}

/**
 * Runs [patch] at most once across the callers racing on [lock]. Returns `"applied"` without calling [patch]
 * when [applied] already holds — before taking the lock for the common adopt case, and again under it so a
 * caller that waited behind the one that patched sees the result instead of patching a second time.
 */
internal suspend fun singleFlightApply(
    lock: Mutex,
    applied: () -> Boolean,
    patch: suspend () -> String,
): String {
    if (applied()) return "applied"
    return lock.withLock {
        if (applied()) "applied" else patch()
    }
}
