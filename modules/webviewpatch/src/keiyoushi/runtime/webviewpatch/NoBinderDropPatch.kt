package keiyoushi.runtime.webviewpatch

import android.content.Context
import android.os.Build
import android.util.Log
import android.webkit.WebSettings
import android.webkit.WebView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The thin Android entry for the `"no-binder-drop"` catalog patch: it decides host support, warms the WebView
 * provider (so the shared library is mapped) WITHOUT launching a renderer, builds the real [NoBinderOps] over
 * [NativeMemory]/[NoBinderLocator], and delegates the apply decision to [NoBinderDrop].
 *
 * Like [XrwStripper] it reuses the generic [NativeMemory] memory/map primitives and the generic
 * [hostUnsupportedReason] host guard, not the XRW survival state machine (see [NoBinderDrop]). It records the
 * live drop in [NoBinderDropState], which is the gate the renderer-side WebShare enable reads.
 *
 * **Timing.** The provider is warmed with [WebView.getWebViewClassLoader] on API 28+ (and
 * [WebSettings.getDefaultUserAgent] below 9), which maps the library WITHOUT constructing a
 * [android.webkit.WebView], so without launching a renderer, exactly as [NativeWebApis] does. This patch, which
 * [Entry] runs BEFORE `native-web-apis`, therefore never launches the spare renderer that would miss
 * `native-web-apis`'s `--enable-blink-features` append.
 */
internal object NoBinderDropPatch {

    private const val TAG = "NoBinderDrop"

    /** Persistent per-build store (the app's own `filesDir`) for the located site, keyed per WebView build. */
    private const val STORE_FILE = "keiyoushi-webview-nobinder.properties"

    // One no-binder-drop apply runs at a time in this process.
    private val applyLock = Mutex()

    /**
     * Applies the drop, returning an [keiyoushi.lib.webviewpatch.WebViewPatches.apply]-style status. Fail-safe:
     * an unsupported host returns `"unsupported:…"` before any work, and every throwable but
     * [CancellationException] maps to a `"failed:…"` status. Single-flighted, with a cheap adopt fast path when
     * the drop is already live in this process.
     */
    suspend fun apply(context: Context): String {
        hostUnsupportedReason()?.let { return "unsupported:$it" }
        val app = context.applicationContext
        return try {
            singleFlightApply(applyLock, { NoBinderDropState.isApplied() }) {
                warmWebViewProvider(app)
                val store = FileKvStore(File(app.filesDir, STORE_FILE), RuntimeSharedState.lock)
                val status = withContext(Dispatchers.IO) { NoBinderDrop(AndroidNoBinderOps(), store).apply() }
                if (status == "applied") NoBinderDropState.markApplied()
                status
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.e(TAG, "apply", t)
            "failed:${t.message ?: t.javaClass.simpleName}"
        }
    }

    // Starting the WebView provider maps libmonochrome into this process (so findWebViewLib can see it), but warms
    // NO renderer, unlike constructing a WebView. On API 28+ getWebViewClassLoader maps the library without
    // starting Chromium's browser process; below 9, where that call does not exist, the default user agent forces
    // provider startup. Runs on the main thread, where WebView provider startup belongs. A host that can't start
    // the provider falls through to findLib finding no library (a "failed:" status).
    private suspend fun warmWebViewProvider(app: Context) {
        withContext(Dispatchers.Main) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    WebView.getWebViewClassLoader()
                } else {
                    WebSettings.getDefaultUserAgent(app)
                }
            }
        }
    }

    // Computed once per classloader: whether this host supports the in-process patch at all (ART/Dalvik,
    // readable /proc/self/maps, arm ABI). Read before any android.* class so a stub/missing API can't break
    // the host's run. Reuses the generic PatchGuards host guard, the same signals XRW checks.
    private val supportedHostReason: String? by lazy {
        hostUnsupportedReason(System.getProperty("java.vm.name"), System.getProperty("os.arch"), File("/proc/self/maps").canRead())
    }

    private fun hostUnsupportedReason(): String? = try {
        supportedHostReason
    } catch (t: Throwable) {
        "this device can't run the patch"
    }
}

/** [NoBinderOps] over the same generic [NativeMemory] primitives XRW uses, plus the [NoBinderLocator]. */
internal class AndroidNoBinderOps : NoBinderOps {
    override fun findLib(): NativeMemory.MappedLib? = NativeMemory.findWebViewLib()

    override fun cheapKey(lib: NativeMemory.MappedLib): String = NativeMemory.cheapKey(lib)

    override fun openLib(lib: NativeMemory.MappedLib): MappedImage? = NativeMemory.mapSo(lib)

    override fun locate(src: ByteSource): NoBinderResult = NoBinderLocator.locate(src)

    override fun readMem(va: Long, len: Int): ByteArray? = NativeMemory.readMem(va, len)

    override fun writeMem(va: Long, bytes: ByteArray): Boolean = NativeMemory.writeMem(va, bytes)
}
