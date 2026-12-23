package keiyoushi.lib.webviewpatch

import android.content.Context
import android.os.Bundle
import keiyoushi.lib.runtime.RuntimeContract
import kotlinx.coroutines.Job

/**
 * The Keiyoushi Runtime's `webviewpatch` module: a catalog of compatibility patches to the app's own WebView,
 * each named by a string id and carrying a catalog version. The runtime's
 * `keiyoushi.runtime.webviewpatch.Entry` object implements this; extensions reach it through the `lib:webviewpatch`
 * shim rather than calling it directly. The ids are:
 *  - `"requested-with"` — stops WebView adding the `X-Requested-With` header.
 *  - `"native-web-apis"` — turns WebView's switched-off Blink web APIs (Notifications, WebBluetooth, WebXR and
 *    others) back on with their native implementations, for the WebView renderers launched after the call.
 *  - `"no-binder-drop"`: keeps the renderer alive when a page calls an API WebView has no binder for, such as
 *    `navigator.share()`. `"native-web-apis"` turns `WebShare` on only when it's live.
 *
 * It is a catalog so a later patch, or a new behaviour of an existing one, ships as a runtime-only release: a
 * new id, or a higher catalog version, needs no change to any adopting extension's build file.
 *
 * **[apply] status vocabulary.** [apply] reports a patch's outcome as a status string. A status is `"applied"`,
 * or begins with `"applied:"`, exactly when the patch is live:
 *  - `"applied"` — live for the rest of the app's run.
 *  - `"applied:<detail>"` — live, with the caveat <detail> names (for `"native-web-apis"`,
 *    `"applied:next-renderer"`: a WebView renderer was already running, so the APIs reach only renderers launched
 *    afterwards).
 *  - `"unsupported:<detail>"` — this device or WebView build isn't covered; <detail> names it. The patch did
 *    nothing.
 *  - `"failed:<detail>"` — the patch is known but could not be applied here.
 *  - `"unknown"` — this runtime doesn't know the id.
 *
 * [WebViewPatchesV2.applyAll] carries the same outcomes as structured [Bundle] fields instead; see its
 * documentation and the key and value constants on [WebViewPatchesV2.Companion].
 */
interface WebViewPatches : RuntimeContract {

    /**
     * Applies the patch [id] to this app process and returns its status (see the [apply] status vocabulary on the
     * type). Returns only once the patch has finished applying and passed its self-test, so a caller may hold every
     * WebView request until the status starts with `"applied"`. [context] is any app [Context]; [runJob] is the
     * WebView run's [Job] (so a patch can confirm itself only after a run survives), or null when there is no run
     * to tie it to; the patch then confirms itself as soon as it applies. Never throws for an unknown [id].
     */
    @Throws(Exception::class)
    suspend fun apply(id: String, context: Context, runJob: Job?): String
}

/**
 * The `webviewpatch` module's api-2 contract: [applyAll], the typed batch form of [WebViewPatches.apply]. It is a
 * contract in its own right, not an extension of [WebViewPatches], so the runtime's `Entry` can gain or lose it
 * without touching a bind to [WebViewPatches]: an extension that needs only [WebViewPatches.apply] binds
 * [WebViewPatches], and an `Entry` that predates [applyAll] still resolves there; an extension that needs the
 * batch form binds [WebViewPatchesV2]. The runtime's `Entry` implements both. This mirrors `Demo`/`DemoV2` in the
 * contract's own tests: a second contract that carries only the added function.
 */
interface WebViewPatchesV2 : RuntimeContract {

    /**
     * Applies several patches declared in [request] and returns their outcomes in a [Bundle].
     *
     * [request] carries an int [SCHEMA] and, under each patch id, a nested [Bundle] with an int [KEY_MIN_VERSION]:
     * the lowest catalog version of that patch the caller needs. The result carries an int [SCHEMA] and, under
     * each requested patch id, a nested [Bundle] with:
     *  - [KEY_STATE] (a [String]): one of [STATE_APPLIED], [STATE_UNSUPPORTED], [STATE_FAILED], [STATE_OUTDATED],
     *    [STATE_UNKNOWN].
     *  - [KEY_SCOPE] (a [String], optional): [SCOPE_NEXT_RENDERER] when the patch is live only for WebView
     *    renderers launched after the call; absent when it is live for every renderer.
     *  - [KEY_DETAIL] (a [String], optional): names the device or build an [STATE_UNSUPPORTED]/[STATE_FAILED]
     *    patch did not cover.
     *  - [KEY_VERSION] (an int): the catalog version of the patch in this runtime, or 0 for [STATE_UNKNOWN].
     *
     * The result holds a nested [Bundle] for every id in [request] and no others. An unknown id reports
     * [STATE_UNKNOWN]; an id this runtime serves below the requested version reports [STATE_OUTDATED]. Unknown
     * keys, an unrecognised [SCHEMA] and unknown [KEY_STATE] values are ignored or mapped safely, never thrown on.
     * The runtime may apply the patches in an order other than [request]'s when one must precede another.
     *
     * Returns only once every patch has finished applying and self-testing, so a caller may hold WebView requests
     * until it has read the result. [context] is any app [Context]; [runJob] is the WebView run's [Job], or null.
     * Never throws for an unknown or outdated id.
     */
    @Throws(Exception::class)
    suspend fun applyAll(request: Bundle, context: Context, runJob: Job?): Bundle

    /** The wire contract of [applyAll]: the [Bundle] schema, keys and values both sides agree on. */
    companion object {
        /** Current [applyAll] [Bundle] schema, under [KEY_SCHEMA] in both the request and the result. */
        const val SCHEMA = 1

        /** Int: the [applyAll] [Bundle] schema. Present in both directions. */
        const val KEY_SCHEMA = "schema"

        /** Request, int: the lowest catalog version of the patch the caller needs. */
        const val KEY_MIN_VERSION = "minVersion"

        /** Result, [String]: the patch's state, one of the `STATE_*` values. */
        const val KEY_STATE = "state"

        /** Result, [String], optional: a caveat on an applied patch, one of the `SCOPE_*` values. */
        const val KEY_SCOPE = "scope"

        /** Result, [String], optional: what an unsupported or failed patch did not cover. */
        const val KEY_DETAIL = "detail"

        /** Result, int: the patch's catalog version in this runtime, or 0 when unknown. */
        const val KEY_VERSION = "version"

        /** [KEY_STATE]: live, for every renderer unless [KEY_SCOPE] narrows it. */
        const val STATE_APPLIED = "applied"

        /** [KEY_STATE]: this device or WebView build isn't covered; [KEY_DETAIL] names it. The patch did nothing. */
        const val STATE_UNSUPPORTED = "unsupported"

        /** [KEY_STATE]: the patch is known but could not be applied here. */
        const val STATE_FAILED = "failed"

        /** [KEY_STATE]: the runtime has the patch, but below the requested [KEY_MIN_VERSION]. */
        const val STATE_OUTDATED = "outdated"

        /** [KEY_STATE]: this runtime doesn't know the id. */
        const val STATE_UNKNOWN = "unknown"

        /** [KEY_SCOPE]: live only for WebView renderers launched after the call. */
        const val SCOPE_NEXT_RENDERER = "next-renderer"
    }
}
