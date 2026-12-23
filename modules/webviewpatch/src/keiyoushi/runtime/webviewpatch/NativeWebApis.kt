package keiyoushi.runtime.webviewpatch

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.util.Log
import android.webkit.WebView
import keiyoushi.lib.runtime.RuntimeHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile
import kotlin.system.measureTimeMillis

/**
 * Turns WebView's switched-off Blink web APIs back on with their own native implementations, for the `"native-web-apis"`
 * catalog entry. It appends `--enable-blink-features=<list>` to the app process's Chromium `CommandLine`
 * (`org.chromium.base.CommandLine`, located by [CommandLineLocator] since R8 renames it below WebView 148, and
 * reached through WebView's provider classloader): Blink applies the command-line disable switches at renderer
 * startup and then applies `--enable-blink-features` after them, so an explicit enable wins, and the app process
 * copies the switch into every renderer it launches. The APIs come back native — `toString` reads `[native code]`
 * — rather than as JS stubs.
 *
 * It is NOT a native-memory patch like [XrwStripper]: it reads the WebView APK's dex to find the class, then calls
 * public WebView and Chromium reflection, never touches process memory, and fails safe. On any host it can't
 * handle — below Android 9 (no public WebView classloader), no WebView provider, a `CommandLine` the locator can't
 * resolve to exactly one class, an unexpected shape — it appends nothing, returns an `unsupported` or `failed`
 * status, and the APIs stay absent. It never throws to the caller.
 *
 * **Timing.** The switch reaches only renderers launched AFTER it is appended; a renderer already running keeps its
 * stock feature set. Mihon instantiates sources at app start, before any reader WebView navigates, and
 * [WebView.getWebViewClassLoader] maps the library and initialises the `CommandLine` without constructing a WebView,
 * so without launching a renderer: a spare child process WebView may bind ahead of a real launch, but it carries no
 * command line of its own and is sent one only when it is launched for real, after the append, so it too gets the
 * switch. An extension that opts in from its source init therefore appends the switch before the first renderer
 * launches, and its own WebView, opened later, runs with the APIs. The status [enable] reports is read from whether
 * WebView was already loaded in this process when the apply began ([Entry] reads it once, before the first patch):
 * `"applied"` when nothing had loaded WebView (the next, and first, renderer gets the APIs), or
 * `"applied:next-renderer"` when it was already loaded (a renderer may be running and keeps the stock set; only
 * renderers launched from now on gain the APIs).
 *
 * **Left off on purpose.** `InstalledApp` is never enabled: WebView registers no binder for it, so a page that
 * calls it kills the renderer (bad IPC). `WebShare` is enabled ONLY when the `no-binder-drop` patch is live in
 * this process ([NoBinderDropState]): on its own WebView registers no `ShareService` binder, so a gesture-driven
 * `navigator.share()` would kill the renderer, but with the browser-side drop in place the miss raises no bad
 * message and `share()` resolves/rejects normally (see [NoBinderDropState] for the full coupling contract).
 * `SharedWorker` and `FileSystem` are enabled only on a
 * multiprocess WebView: WebView disables `SharedWorker` in single-process mode, and `FileSystem` was disabled for
 * a missing API binding rather than for the process model, so both stay behind the multiprocess gate as the
 * conservative set. The gate reads WebView's own multiprocess flag; when it can't be read, both drop out.
 *
 * **Version gate.** Only WebView majors verified to carry a native binder for every listed feature are patched
 * (>= [MIN_WEBVIEW_MAJOR]); an older build returns `"unsupported:webview-<major>"` and nothing is appended.
 */
internal object NativeWebApis {

    private const val TAG = "NativeWebApis"
    private const val SWITCH = "enable-blink-features"

    /**
     * Lowest WebView major version this patch applies on. Below it, [enable] returns `"unsupported:webview-<major>"`
     * and appends nothing: the process-wide switch would turn the APIs on in every WebView in the app, and only
     * builds at or above this major are verified to carry a native binder for each listed feature. Widen (lower)
     * it only after verifying a build.
     *
     * 130 is the floor because it is the lowest build device-tested to apply and run each listed API natively with
     * no renderer or app crash. [scanForCommandLine] finds the `CommandLine` class structurally (it is renamed by
     * R8 below 148), which works statically on every build down to 90; the floor is a device-test limit, not a
     * locate limit, so it can be lowered once a 90-129 build is verified on a device.
     */
    private const val MIN_WEBVIEW_MAJOR = 130

    /**
     * The command-line switch WebView appends during provider startup when it runs renderers out of process.
     * Reading it back is WebView's own multiprocess flag, with no renderer warmed (see [CommandLineAccess.isMultiProcess]).
     */
    private const val SANDBOXED_RENDERER_SWITCH = "webview-sandboxed-renderer"

    /**
     * Process-wide record that this process already appended the switch, with the list it appended. Lives in
     * [RuntimeHost.state] so it survives a runtime hand-over: a second caller, or a newer runtime loaded
     * mid-session, reads it and adopts instead of appending again, unless the request has since grown (the
     * no-binder drop going live adds `WebShare`, or a newer runtime knows more features), when the switch is
     * rewritten with the union of this list and the new request ([appliedCoversRequest]). Value: the merged
     * feature list (a [String], the only kind of value the next runtime version can still read).
     */
    private const val APPLIED_KEY = "webviewpatch.blink.applied"

    /**
     * Process-wide record of the status the most recent append in this process returned (`"applied"` or
     * `"applied:next-renderer"`). A later caller whose request the appended list already covers adopts this exact
     * status rather than a plain `"applied"`, so it learns the same next-renderer caveat the append did. A
     * [String], for the same cross-version reason as [APPLIED_KEY].
     */
    private const val STATUS_KEY = "webviewpatch.blink.status"

    /**
     * Process-wide record of the host's multiprocess flag at the first apply, so [appliedCoversRequest] can tell
     * cheaply, without reloading the provider, which features a fresh request would gate in. Fixed per process. A
     * [String] `"true"`/`"false"`, for the same cross-version reason as [APPLIED_KEY].
     */
    private const val MULTIPROCESS_KEY = "webviewpatch.blink.multiprocess"

    // One native-web-apis apply runs at a time in this process.
    private val applyLock = Mutex()

    /** Persistent store (in the app's own `filesDir`) for the located `CommandLine` class, keyed per WebView build. */
    private const val STORE_FILE = "keiyoushi-webview-native-web-apis.properties"

    /** Serialises writes to [STORE_FILE]; only this patch touches that file. */
    private val STORE_LOCK = Any()

    /**
     * Version of the locate cached in [STORE_FILE]. A cache entry written by a different version is ignored (a
     * rescan), so a locator change never trusts a stale class name. Bump when the locate changes what it resolves.
     */
    private const val LOCATOR_CACHE_VERSION = 1

    /** A top-level `classes.dex` / `classes<n>.dex` entry of an APK (the dex the scan reads). */
    private val DEX_ENTRY = Regex("""classes\d*\.dex""")

    /** How a feature is gated on the host, beyond its WebView version range. */
    private enum class Gate { ALWAYS, MULTIPROCESS, NO_BINDER }

    /**
     * One Blink runtime feature the patch can turn back on: its [name], the inclusive WebView major range it is
     * enabled over ([since]..[until]) and the host condition it needs ([gate]).
     */
    private class BlinkFeature(
        val name: String,
        val since: Int = MIN_WEBVIEW_MAJOR,
        val until: Int = Int.MAX_VALUE,
        val gate: Gate = Gate.ALWAYS,
    )

    /**
     * The catalog of features the `"native-web-apis"` patch can enable. One floor for all of them would turn a
     * feature on in builds where Chrome for Android has not shipped it yet, letting a page tell it is not Chrome; so
     * each feature carries the first Chrome-for-Android major that exposes it ([BlinkFeature.since], from that tag's
     * `runtime_enabled_features.json5`) and, when WebView later refuses it, the last major that still accepts it
     * ([BlinkFeature.until]). Gating beyond the range:
     *  - [Gate.ALWAYS]: every supported build in range.
     *  - [Gate.MULTIPROCESS]: only when WebView runs its renderers out of process. `SharedWorker` is
     *    single-process-unsafe, and `FileSystem` was disabled for a missing API binding, not for the process model;
     *    both stay behind this gate conservatively.
     *  - [Gate.NO_BINDER]: only when the `no-binder-drop` browser-side patch is live in this process (see the class
     *    note and [NoBinderDropState]); without it a gesture-driven `navigator.share()` would kill the renderer.
     *
     * `PeriodicBackgroundSync`, `ScrollbarColor`, `ScrollbarWidth`, `WebAppLaunchQueue`,
     * `WebIdentityDigitalCredentials` and `WebHID` are APIs Chrome for Android ships and WebView switches off
     * (`aw_field_trials.cc`) without providing the browser side. The interface appears to a feature-detecting page
     * and a call fails cleanly rather than crashing the renderer: a periodic sync registration is refused by the
     * permission check, a digital credentials request is refused by the browser process, and `WebHID` lists no
     * devices.
     *
     * Left off on purpose: `PaymentApp` (WebView exposes `PaymentRequest` only when the host app calls
     * `setPaymentRequestEnabled`, and no Chrome has payment handlers without it); `BackgroundFetch` (a `fetch()`
     * would be accepted but never run, `BackgroundFetchDelegateProxy` returning without a delegate, so a page that
     * used it would wait forever where today it takes another path); `InstalledApp` (WebView registers no binder, so
     * a call kills the renderer); and `FedCm`, `WebOTP`, `DigitalGoods`, `LanguageDetectionAPI` and
     * `TranslationAPI` (a browser-side `CHECK` for the first, a missing binding for the rest). `SharedWorker` is
     * capped at 160: from 161 `AwContentBrowserClient::AllowSharedWorker` refuses every shared worker.
     */
    private val FEATURES = listOf(
        BlinkFeature("Notifications"),
        BlinkFeature("PushMessaging"),
        BlinkFeature("ScriptedSpeechSynthesis"),
        BlinkFeature("Presentation"),
        BlinkFeature("RemotePlayback"),
        BlinkFeature("MediaSession"),
        BlinkFeature("WebBluetooth"),
        BlinkFeature("WebUSB"),
        BlinkFeature("Serial", since = 141),
        BlinkFeature("WebXR"),
        BlinkFeature("DevicePosture", since = 132),
        BlinkFeature("ViewportSegments", since = 138),
        BlinkFeature("PeriodicBackgroundSync"),
        BlinkFeature("ScrollbarColor"),
        BlinkFeature("ScrollbarWidth"),
        BlinkFeature("WebAppLaunchQueue", since = 140),
        BlinkFeature("WebIdentityDigitalCredentials", since = 141),
        BlinkFeature("WebHID", since = 158),
        BlinkFeature("SharedWorker", since = 148, until = 160, gate = Gate.MULTIPROCESS),
        BlinkFeature("FileSystem", gate = Gate.MULTIPROCESS),
        BlinkFeature("WebShare", gate = Gate.NO_BINDER),
    )

    /**
     * The features to enable on a WebView of major [major], given whether it is [multiProcess] and whether the
     * `no-binder-drop` patch is live ([noBinderApplied], default false keeps `WebShare` off unless the browser side
     * is in place). A feature is in when [major] falls within its range and its gate holds. The feature-name drift
     * check passes `major = Int.MAX_VALUE` to reach every feature whose range has no upper bound, so a recent,
     * high-floor feature is still covered.
     */
    internal fun requestedFeatures(major: Int, multiProcess: Boolean, noBinderApplied: Boolean = false): List<String> = FEATURES.filter { f ->
        major >= f.since && major <= f.until && when (f.gate) {
            Gate.ALWAYS -> true
            Gate.MULTIPROCESS -> multiProcess
            Gate.NO_BINDER -> noBinderApplied
        }
    }.map { it.name }

    /**
     * Enables the native Blink web APIs for renderers launched from now on. Returns one of:
     *  - `"applied"`: the switch is in the command line and WebView wasn't loaded in this process before the call, so
     *    no renderer is up and the next one (the caller's own WebView, opened after this returns) has the APIs.
     *  - `"applied:next-renderer"`: the switch is in the command line, but WebView was already loaded, so a renderer
     *    may be up and keeps the stock set; only renderers launched after this call gain the APIs.
     *  - `"unsupported:<detail>"`: this host has no reachable WebView `CommandLine`; nothing was appended.
     *  - `"failed:<detail>"`: the switch could not be appended here.
     *
     * Never throws (except [CancellationException]); every other failure maps to a `failed:` status.
     */
    suspend fun enable(context: Context, webViewAlreadyLoaded: Boolean): String {
        val app = context.applicationContext
        return try {
            // Adopt the recorded status when this process already applied AND the list it appended already
            // covers what we'd request now; a later caller (or a newer runtime loaded mid-session) then gets the
            // same next-renderer caveat, not a plain "applied". When the request has since grown (the no-binder
            // drop went live, or a newer runtime knows more features), fall through to doEnable, which appends the
            // union. Checked before the lock for the common adopt case, and again under it so a caller that waited
            // behind the one that applied sees the stored status instead of applying twice. doEnable reads the
            // cache, scans the dex and writes the cache on Dispatchers.IO and does every WebView/CommandLine touch
            // on Dispatchers.Main, so no step races a renderer launch. Fail-safe: any Throwable but
            // CancellationException is a status.
            appliedStatus()?.takeIf { appliedCoversRequest() }?.let { return it }
            applyLock.withLock {
                appliedStatus()?.takeIf { appliedCoversRequest() } ?: doEnable(app, webViewAlreadyLoaded)
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.e(TAG, "enable", t)
            "failed:${t.message ?: t.javaClass.simpleName}"
        }
    }

    /** The status the first apply in this process stored, or null when nothing has applied here yet. */
    private fun appliedStatus(): String? = RuntimeHost.state[STATUS_KEY] as? String

    /**
     * Whether the list already appended ([APPLIED_KEY]) covers every feature a fresh request would ask for now,
     * so the stored status can be adopted without re-appending. A request only ever GROWS within a process: the
     * no-binder drop going live adds `WebShare`, and a newer runtime loaded mid-session may know more features.
     * Cheap: the WebView major needs no provider, and the multiprocess flag is read from [MULTIPROCESS_KEY]. When
     * the major can't be read, the stored status is kept rather than risk re-running the locate.
     */
    private fun appliedCoversRequest(): Boolean {
        val applied = RuntimeHost.state[APPLIED_KEY] as? String ?: return false
        val major = webViewMajorVersion() ?: return true
        val multiProcess = RuntimeHost.state[MULTIPROCESS_KEY] == true.toString()
        return applied.containsFeatures(requestedFeatures(major, multiProcess, NoBinderDropState.isApplied()))
    }

    // The cache read/write and the dex scan/locate are pure file I/O and parse (they touch no live WebView or
    // CommandLine state) and run on Dispatchers.IO so a multi-dex scan never blocks the main thread. Every
    // WebView/CommandLine touch (the reflection confirm against WebView's classloader, which also loads the
    // provider, and the append) then runs on Dispatchers.Main, with no suspension between the provider load and
    // the append, so no such step races a renderer launch (see [enable]). [webViewAlreadyLoaded] is the pre-apply
    // library state [Entry] read before the first patch; the floor gate stays before any scanning. Cancellation
    // propagates at each withContext.
    private suspend fun doEnable(app: Context, webViewAlreadyLoaded: Boolean): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return "unsupported:requires Android 9+ for the WebView classloader"
        }

        // Gate on the WebView major before touching the command line or scanning any dex: only verified builds
        // get the process-wide switch. An unreadable version is treated as below the floor.
        val major = webViewMajorVersion()
        if (major == null || major < MIN_WEBVIEW_MAJOR) {
            return "unsupported:webview-${major ?: "unknown"}"
        }

        // Locate the CommandLine class (dex scan of the WebView APK, cached per WebView build), reading the cache
        // before scanning, both off the main thread. A build the locator can't resolve to exactly one class
        // appends nothing.
        val cacheResult = withContext(Dispatchers.IO) { readCachedCommandLine(app) }
        // A build this locator version has already failed to resolve is remembered, so the dex is not re-scanned on
        // every apply; a locator-version bump retries it (the marker carries the version).
        if (cacheResult is CommandLineCache.NoMatch) return "unsupported:WebView CommandLine unavailable on this build"
        val cached = (cacheResult as? CommandLineCache.Hit)?.resolved
        var fromCache = cached != null
        var scanMs = 0L
        val located = cached ?: run {
            var scan: ScanResult = ScanResult.Incomplete
            scanMs += measureTimeMillis { scan = withContext(Dispatchers.IO) { scanForCommandLine() } }
            // Remember a no-match (so the dex is not re-scanned on every apply) ONLY for a conclusive scan; a
            // missing package or an unreadable APK/dex is transient, so write nothing and retry on the next apply.
            if (scan is ScanResult.CleanNoMatch) withContext(Dispatchers.IO) { writeNoMatchCommandLine(app) }
            (scan as? ScanResult.Located)?.resolved
        } ?: return "unsupported:WebView CommandLine unavailable on this build"

        return withContext(Dispatchers.Main) {
            // Confirm the located class by reflection, re-resolving its members by signature. Loading the class
            // through [commandLineClass] calls WebView.getWebViewClassLoader, which creates the provider, maps the
            // library and switches CommandLine to native WITHOUT constructing a WebView, so without launching a
            // renderer: every touch the append needs, and nothing more. If a cached class no longer confirms (e.g.
            // a stale entry from an older locator), drop it and rescan the APK once (on IO), before the append.
            var resolved = located
            var access = openAccess(resolved)
            if (access == null && cached != null) {
                fromCache = false
                var rescanned: ScanResult = ScanResult.Incomplete
                scanMs += measureTimeMillis { rescanned = withContext(Dispatchers.IO) { scanForCommandLine() } }
                resolved = (rescanned as? ScanResult.Located)?.resolved
                    ?: return@withContext "unsupported:WebView CommandLine unavailable on this build"
                access = openAccess(resolved)
            }
            access ?: return@withContext "unsupported:unrecognised CommandLine shape"
            if (!access.isInitialized()) return@withContext "failed:WebView CommandLine not initialised"

            val locateSource = if (fromCache) "cached" else "scanned in $scanMs ms"
            Log.i(TAG, "located CommandLine ${resolved.className} (era ${resolved.era.name}, $locateSource)")

            val multiProcess = access.isMultiProcess() ?: false
            // WebShare is added only when the no-binder-drop browser-side patch is live in this process (Entry
            // applies it before native-web-apis); without the drop a share() would kill the renderer.
            val requested = requestedFeatures(major, multiProcess, NoBinderDropState.isApplied())
            val existing = access.getSwitchValue(SWITCH)
            val merged = mergeBlinkFeatures(existing, requested)
            access.appendSwitchWithValue(SWITCH, merged)

            // Confirm the append landed before claiming success.
            val after = access.getSwitchValue(SWITCH)
            if (after == null || !after.containsFeatures(requested)) {
                return@withContext "failed:append did not take"
            }

            // Derive the status from the already-loaded signal for every append, first apply or completion: a
            // completion adds features only to renderers launched from here on, so when one is already running
            // "applied:next-renderer" is the honest answer, not the first apply's plain "applied".
            val status = blinkAppliedStatus(webViewAlreadyLoaded)
            RuntimeHost.state[APPLIED_KEY] = merged
            RuntimeHost.state[STATUS_KEY] = status
            RuntimeHost.state[MULTIPROCESS_KEY] = multiProcess.toString()
            // Cache the located class only AFTER the append, and only for a fresh scan or a rescan (fromCache
            // false). Writing it earlier hands the main thread to IO between the provider load and the append, and
            // a WebView opened by another source in that gap would launch the renderer without the switch. A
            // confirmed cache hit is unchanged, so rewriting it would only churn the file on every cold start. The
            // write swallows its own failures, so a cache miss never undoes the applied switch.
            if (!fromCache) withContext(Dispatchers.IO) { writeCachedCommandLine(app, resolved) }
            Log.i(TAG, "enabled blink features (multiProcess=$multiProcess, webViewAlreadyLoaded=$webViewAlreadyLoaded): $merged")
            status
        }
    }

    /** The installed WebView's major version, or null when it can't be read. */
    private fun webViewMajorVersion(): Int? = runCatching {
        WebView.getCurrentWebViewPackage()?.versionName?.substringBefore('.')?.toIntOrNull()
    }.getOrNull()

    /** [commandLineClass] + [CommandLineAccess.of]: the reflection confirm and member resolution of a located class. */
    private fun openAccess(resolved: ResolvedCommandLine): CommandLineAccess? = commandLineClass(resolved.className)?.let { CommandLineAccess.of(it, resolved.era) }

    /**
     * Loads [className] (the located `CommandLine` class) from WebView's provider, or null if it isn't reachable.
     * The classloader [WebView.getWebViewClassLoader] returns is a filtering one that exposes only the
     * support-library boundary classes and hides chromium internals like `CommandLine`, so this reaches the APK's
     * real `PathClassLoader` through a class the filter does expose (`SupportLibReflectionUtil`) and loads the
     * class from that.
     */
    // getWebViewClassLoader is API 28; reached only from doEnable, which returns before here below Android 9.
    @SuppressLint("NewApi")
    private fun commandLineClass(className: String): Class<*>? {
        val webViewLoader = runCatching { WebView.getWebViewClassLoader() }.getOrNull() ?: return null
        val realLoader = runCatching {
            Class.forName("org.chromium.support_lib_glue.SupportLibReflectionUtil", false, webViewLoader).classLoader
        }.getOrNull() ?: webViewLoader
        // `false` only skips the class initialiser at this load; the class is still initialised later, when
        // CommandLineAccess reads its static singleton via Field.get(null). Harmless: any initialiser failure is
        // contained by enable's catch, and the WebView provider start has already run it in the common case.
        return runCatching { Class.forName(className, false, realLoader) }.getOrNull()
    }

    /**
     * Finds the `CommandLine` class by scanning the installed WebView APK's dex ([CommandLineLocator]): reads every
     * `classes*.dex` of the provider's `sourceDir` (plus any split APKs and the Trichrome static-library APK) with
     * [DexReader] and locates the one class with CommandLine's structure. R8 renames the class below WebView 148,
     * so a by-name lookup can't reach it; the structural scan does, on every build down to 90. Reading another
     * package's APK needs no permission (its `sourceDir` and the shared-library APKs are world-readable). Returns a
     * [ScanResult.Located] class, a [ScanResult.CleanNoMatch] when every APK and dex read without error and the
     * locate still found nothing, or a [ScanResult.Incomplete] when the package was missing or an APK or dex could
     * not be read. The scan runs once per WebView build and its result is cached ([readCachedCommandLine]).
     */
    private fun scanForCommandLine(): ScanResult {
        val info = runCatching { WebView.getCurrentWebViewPackage()?.applicationInfo }.getOrNull() ?: return ScanResult.Incomplete
        val apks = buildList {
            info.sourceDir?.let(::add)
            info.splitSourceDirs?.let(::addAll)
            // A Trichrome WebView carries its Chromium Java dex in a uses-static-library APK listed in
            // sharedLibraryFiles (com.google.android.trichromelibrary*), not in the thin stub's own sourceDir. Scan
            // those too, but keep only the Trichrome library APKs: sharedLibraryFiles also lists unrelated shared
            // libraries (framework/androidx jars) that carry no CommandLine and are not worth parsing.
            info.sharedLibraryFiles
                ?.filter { it.endsWith(".apk") && it.contains("trichrome", ignoreCase = true) }
                ?.let(::addAll)
        }
        val classes = ArrayList<ClassModel>()
        var readError = false
        for (apk in apks) {
            runCatching {
                ZipFile(apk).use { zip ->
                    for (entry in zip.entries()) {
                        if (entry.isDirectory || !DEX_ENTRY.matches(entry.name)) continue
                        // Catch per dex, not per APK: a single unreadable/corrupt dex is skipped (and logged) so the
                        // other dex of a multidex APK still contribute their classes. Any read failure (a bad zip, an
                        // unreadable dex) marks the scan incomplete, so a no-match it yields is retried, not cached.
                        runCatching {
                            val bytes = zip.getInputStream(entry).use { it.readBytes() }
                            classes += DexReader(bytes).classes()
                        }.onFailure {
                            readError = true
                            Log.i(TAG, "skip dex ${entry.name} in ${File(apk).name}: ${it.message ?: it.javaClass.simpleName}")
                        }
                    }
                }
            }.onFailure {
                readError = true
                Log.i(TAG, "skip APK ${File(apk).name}: ${it.message ?: it.javaClass.simpleName}")
            }
        }
        val resolved = if (classes.isEmpty()) {
            null
        } else {
            CommandLineLocator.locate(classes).also { if (it.resolved == null) Log.i(TAG, "CommandLine locate: ${it.reason}") }.resolved
        }
        return when {
            resolved != null -> ScanResult.Located(resolved)
            // A no-match is cached only when every APK and dex read cleanly and at least one class was seen;
            // otherwise the scan was incomplete (missing package or a transient read failure) and is retried.
            noMatchIsConclusive(classes.isNotEmpty(), readError) -> ScanResult.CleanNoMatch
            else -> ScanResult.Incomplete
        }
    }

    /** What this WebView build's cache holds: a confirmed class, a remembered no-match, or nothing. */
    private sealed interface CommandLineCache {
        data class Hit(val resolved: ResolvedCommandLine) : CommandLineCache
        object NoMatch : CommandLineCache
        object Miss : CommandLineCache
    }

    // The outcome of one dex scan. A Located class is used (and cached); a CleanNoMatch (every APK and dex read, at
    // least one class seen, and the locate still empty) is remembered as a no-match; an Incomplete scan (missing
    // package or a transient read failure) is not cached, so the next apply scans again.
    private sealed interface ScanResult {
        data class Located(val resolved: ResolvedCommandLine) : ScanResult
        object CleanNoMatch : ScanResult
        object Incomplete : ScanResult
    }

    /** The cache entry for this WebView build: a confirmed class ([CommandLineCache.Hit]), a remembered no-match, or a miss. */
    private fun readCachedCommandLine(app: Context): CommandLineCache {
        val key = cacheKey() ?: return CommandLineCache.Miss
        val raw = store(app).get(key) ?: return CommandLineCache.Miss
        if (raw == noMatchMarker()) return CommandLineCache.NoMatch
        return decodeCache(raw)?.let { CommandLineCache.Hit(it) } ?: CommandLineCache.Miss
    }

    // The negative-cache value: the locator version (so a bump retries, the stored marker no longer matching) plus a
    // "nomatch" tag that can never collide with an encodeCache value (which has seven '|'-separated fields).
    private fun noMatchMarker(): String = "$LOCATOR_CACHE_VERSION|nomatch"

    /** Remembers that the locator found no CommandLine class on this WebView build, so a later apply skips the scan. */
    private fun writeNoMatchCommandLine(app: Context) {
        val key = cacheKey() ?: return
        runCatching {
            store(app).edit {
                clear()
                setProperty(key, noMatchMarker())
            }
        }
    }

    /**
     * Remembers the confirmed located class for this WebView build, so a later apply skips the dex scan. Keeps
     * only the current WebView's entry: clears any entry left by an earlier WebView build in the same write, so
     * the file holds one line rather than growing by one per WebView update over the app's life.
     */
    private fun writeCachedCommandLine(app: Context, resolved: ResolvedCommandLine) {
        val key = cacheKey() ?: return
        runCatching {
            store(app).edit {
                clear()
                setProperty(key, encodeCache(resolved))
            }
        }
    }

    private fun store(app: Context): FileKvStore = FileKvStore(File(app.filesDir, STORE_FILE), STORE_LOCK)

    /** Keyed by the WebView package's version code and last-update time, so a WebView update rescans. */
    // longVersionCode is API 28; reached only from doEnable, which returns before here below Android 9.
    @SuppressLint("NewApi")
    private fun cacheKey(): String? {
        val pkg = runCatching { WebView.getCurrentWebViewPackage() }.getOrNull() ?: return null
        return "commandline.${pkg.longVersionCode}.${pkg.lastUpdateTime}"
    }

    // Cache value: "<locatorVersion>|<className>|<era>|<singleton>|<append>|<get>|<has>" (empty <has> = none). The
    // version prefix makes a cache from a different locator a miss (rescan), not a wrong answer. Class/field/method
    // names carry no '|', so splitting is unambiguous.
    private fun encodeCache(r: ResolvedCommandLine): String = listOf(
        LOCATOR_CACHE_VERSION.toString(),
        r.className,
        r.era.name,
        r.singletonField,
        r.appendMethod,
        r.getSwitchValueMethod,
        r.hasSwitchMethod.orEmpty(),
    ).joinToString("|")

    private fun decodeCache(raw: String?): ResolvedCommandLine? {
        val parts = raw?.split('|') ?: return null
        if (parts.size != 7 || parts[0] != LOCATOR_CACHE_VERSION.toString()) return null
        val era = runCatching { CommandLineEra.valueOf(parts[2]) }.getOrNull() ?: return null
        return ResolvedCommandLine(
            className = parts[1],
            era = era,
            singletonField = parts[3],
            appendMethod = parts[4],
            getSwitchValueMethod = parts[5],
            hasSwitchMethod = parts[6].ifEmpty { null },
        )
    }

    /**
     * The `CommandLine` members this patch uses, resolved by SIGNATURE rather than name so it survives the R8
     * minification of the production WebView, which renames every method and field (e.g. `appendSwitchWithValue`
     * → `a`, `getSwitchValue` → `b`) and inlines the static accessors (`getInstance`, `isInitialized`) away.
     * Resolution is unambiguous: `appendSwitchWithValue` is the one non-static `void(String, String)`;
     * `getSwitchValue(String)` is the one non-static `String(String)`. [of] returns null (→ a fail-safe
     * `unsupported` status, never a crash) if any is missing or ambiguous on an unexpected build.
     *
     * The singleton is read per era ([CommandLineLocator]): era B/C the one static field of the class's own type;
     * era A the instance held by the one static `AtomicReference` (and the append/getter are abstract on the base
     * class, so invoking them on that instance dispatches to the native subclass). [of] takes the era from the
     * locate, so it reads the singleton the right way without re-deriving it.
     *
     * Appending reaches the native command line: after WebView starts, `CommandLine` has switched to its native
     * backing, so [appendSwitchWithValue] forwards to it — and `RenderProcessHostImpl` copies `enable-blink-features`
     * from there into each renderer it launches.
     */
    private class CommandLineAccess private constructor(
        private val instance: Any,
        private val argsBeginField: Field?,
        private val appendMethod: Method,
        private val getSwitchValueMethod: Method,
        private val hasSwitchMethod: Method?,
    ) {
        /**
         * Whether the command line has been initialised. Era B/C: `mArgsBegin != 0`. Era A has no such field on the
         * base, and its singleton is non-null only once init has run (see [of]), so reaching here means initialised
         * — true when the field is absent.
         */
        fun isInitialized(): Boolean = argsBeginField?.let { it.getInt(instance) != 0 } ?: true

        fun getSwitchValue(switch: String): String? = getSwitchValueMethod.invoke(instance, switch) as String?

        fun appendSwitchWithValue(switch: String, value: String) {
            appendMethod.invoke(instance, switch, value)
        }

        /**
         * Whether this WebView runs its renderers out of process, read from WebView's own multiprocess flag:
         * WebView appends [SANDBOXED_RENDERER_SWITCH] to the command line during provider startup when multiprocess,
         * so `hasSwitch` of it is the real flag (and `getSwitchValue` can't tell a present valueless switch from an
         * absent one). Null when the flag can't be read — no `hasSwitch` on this build, or the read threw — so the
         * caller leaves the single-process-unsafe features off.
         */
        fun isMultiProcess(): Boolean? = hasSwitchMethod?.let {
            runCatching { it.invoke(instance, SANDBOXED_RENDERER_SWITCH) as Boolean }.getOrNull()
        }

        companion object {
            fun of(cls: Class<*>, era: CommandLineEra): CommandLineAccess? {
                val append = cls.declaredMethods.singleOrNull {
                    !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                        it.parameterTypes.size == 2 && it.parameterTypes.all { p -> p == String::class.java }
                }?.apply { isAccessible = true } ?: return null
                val getSwitchValue = cls.declaredMethods.singleOrNull {
                    !Modifier.isStatic(it.modifiers) && it.returnType == String::class.java &&
                        it.parameterTypes.size == 1 && it.parameterTypes[0] == String::class.java
                }?.apply { isAccessible = true } ?: return null
                // Optional: the one non-static boolean(String). Missing or ambiguous → multiprocess reads unknown.
                val hasSwitch = cls.declaredMethods.singleOrNull {
                    !Modifier.isStatic(it.modifiers) && it.returnType == java.lang.Boolean.TYPE &&
                        it.parameterTypes.size == 1 && it.parameterTypes[0] == String::class.java
                }?.apply { isAccessible = true }

                // The singleton, read the era's way. Null (not yet initialised, or an unexpected shape) → no access.
                val instance = when (era) {
                    CommandLineEra.A -> {
                        val ref = cls.declaredFields
                            .singleOrNull { Modifier.isStatic(it.modifiers) && it.type == AtomicReference::class.java }
                            ?.apply { isAccessible = true }
                            ?.get(null) as? AtomicReference<*> ?: return null
                        ref.get() ?: return null
                    }
                    CommandLineEra.B, CommandLineEra.C ->
                        cls.declaredFields
                            .singleOrNull { Modifier.isStatic(it.modifiers) && it.type == cls }
                            ?.apply { isAccessible = true }
                            ?.get(null) ?: return null
                }

                // mArgsBegin is on the concrete B/C class; era A keeps no Java args on the abstract base (its init
                // test is the AtomicReference holding an instance, checked above), so it has no such field.
                val argsBegin = if (era == CommandLineEra.A) {
                    null
                } else {
                    cls.declaredFields.singleOrNull {
                        !Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType
                    }?.apply { isAccessible = true }
                }
                return CommandLineAccess(instance, argsBegin, append, getSwitchValue, hasSwitch)
            }
        }
    }
}

/**
 * The status an apply reports, read from whether WebView was already loaded in this process when it began. The
 * library not being mapped yet means no renderer could have launched, so the next (and first) renderer gets the
 * switch: `"applied"`. Otherwise one may already be running and keeps the stock set: `"applied:next-renderer"`.
 */
internal fun blinkAppliedStatus(webViewAlreadyLoaded: Boolean): String = if (webViewAlreadyLoaded) "applied:next-renderer" else "applied"

/**
 * Whether a scan that resolved no `CommandLine` class is a real no-match worth remembering, rather than a
 * transient miss to retry. True only when every APK and dex read without error ([readError] false) and at least
 * one class was seen ([sawClass]); a missing WebView package or an unreadable APK/dex (low memory, a mid-update
 * provider) leaves one false, so the scan is retried on the next apply instead of being cached.
 */
internal fun noMatchIsConclusive(sawClass: Boolean, readError: Boolean): Boolean = sawClass && !readError

/**
 * Merges [requested] Blink feature names into [existing] (a comma-separated `--enable-blink-features` value, or
 * null), preserving order and dropping duplicates and blanks, so an existing value — set by a prior apply or a
 * debuggable device's command-line file — is kept rather than overwritten.
 */
internal fun mergeBlinkFeatures(existing: String?, requested: List<String>): String {
    val features = LinkedHashSet<String>()
    existing?.splitFeatures()?.let(features::addAll)
    features.addAll(requested)
    return features.joinToString(",")
}

private fun String.splitFeatures(): List<String> = split(',').map { it.trim() }.filter { it.isNotEmpty() }

private fun String.containsFeatures(features: List<String>): Boolean {
    val present = splitFeatures().toHashSet()
    return features.all { it in present }
}
