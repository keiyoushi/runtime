package keiyoushi.runtime.webviewpatch

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Feature-name drift check for CI (`.github/workflows/webview-official.yml`). Every Blink feature name the
 * `"native-web-apis"` patch passes to `--enable-blink-features` must still exist in each build's
 * `libwebviewchromium` `.so`; a name Chromium renamed or dropped would be a silent no-op at runtime, so its
 * disappearance has to fail the daily job early.
 *
 * The names come from production ([NativeWebApis.requestedFeatures] with `major = Int.MAX_VALUE` and
 * `multiProcess`/`noBinderApplied` both true, i.e. every feature the patch appends whose range has no upper
 * bound), not a copy, so this test and the patch can never drift apart. `WebShare` is the one the no-binder drop
 * unlocks, so its rename or removal would mean the patch enables a dead feature; it is checked like the rest.
 * Presence is a **tail
 * match**: the name followed by a NUL anywhere in a string section ([Elf.findTails]). An exact `\0Name\0` match
 * would miss names the linker tail-merged into a longer literal (e.g. `Notifications`), so the tail match is the
 * one that held across the corpus (all names found in every arm build 100-158; WebView 90, which predates
 * `DevicePosture`/`ViewportSegments`, is below the patch floor).
 *
 * Gated on `-Dnativewebapis.webview-libs=<dir>` (skipped when unset): a directory whose immediate subdirectories
 * are builds, each holding one or more `*.so`. The daily CI job points it at its verified official-channel lib
 * layout (`<label>/libwebviewchromium.so`); locally it can be pointed at a corpus whose build dirs hold `.so`.
 *
 * Warn-only: a WebView `--disable-*` switch name that has vanished from the `.so` (meaning WebView may no longer
 * be disabling that API, so the patch's enable would be redundant) is reported as a GitHub `::warning::` and does
 * not fail the job. The exact disable list, binder presence and the renderer `enable-blink-features` copy are
 * source-at-tag checks that are not reliable from the `.so` alone and are deliberately not implemented here (see
 * the workflow comment and work/webview-native-apis/legacy-era.md §5.3).
 *
 * What it does not see: a feature whose range has an upper bound is not searched, because the check asks
 * production at `major = Int.MAX_VALUE`; that is no gap, since later versions no longer request it (currently
 * `SharedWorker`, which the patch stops requesting once WebView refuses shared workers at 161). Presence is
 * name-in-the-binary only: it does not prove WebView still honours the feature. And a tail match can fall inside a
 * longer unrelated literal when one name is the tail of another (say `Serial` in `ContentSerial`), so that rename
 * could pass unnoticed.
 */
class FeatureNameDriftTest {

    @Test
    fun everyEnabledBlinkFeatureNameExistsInEachBuildSo() {
        val dir = System.getProperty("nativewebapis.webview-libs")?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }
        assumeTrue("set -Dnativewebapis.webview-libs=<dir> of <build>/*.so to run the feature-name matrix", dir != null)
        val builds = dir!!.listFiles { f -> f.isDirectory }?.sortedBy { it.name } ?: emptyList()
        assumeTrue("no build dirs under the libs dir", builds.isNotEmpty())

        // Every unbounded-range feature name the patch can pass to --enable-blink-features, straight from
        // production (not a copy): major = Int.MAX_VALUE reaches every feature whose range has no upper bound, so a
        // recent, high-floor name is covered. A renamed/removed WebShare would be a silent no-op, so it is
        // drift-checked like the rest.
        val features = NativeWebApis.requestedFeatures(major = Int.MAX_VALUE, multiProcess = true, noBinderApplied = true)

        val failures = mutableListOf<String>()
        var checked = 0
        for (build in builds) {
            val sos = build.listFiles { f -> f.isFile && f.name.endsWith(".so") }?.sortedBy { it.name } ?: emptyList()
            for (so in sos) {
                val elf = runCatching { Elf(so.readBytes()) }.getOrNull()
                if (elf == null) {
                    failures += "${build.name}/${so.name}: not a parseable ELF"
                    continue
                }
                checked++
                val missing = features.filter { elf.findTails(it).isEmpty() }
                println("FEATURES ${build.name}/${so.name}: ${if (missing.isEmpty()) "all ${features.size} present" else "MISSING ${missing.joinToString(",")}"}")
                if (missing.isNotEmpty()) {
                    failures += "${build.name}/${so.name}: --enable-blink-features name(s) gone: ${missing.joinToString(",")}"
                }
                // Warn-only (never fails): a WebView disable switch that is no longer compiled in.
                val disableGone = DISABLE_SWITCHES.filter { elf.findTails(it).isEmpty() }
                if (disableGone.isNotEmpty()) {
                    println("::warning::${build.name}/${so.name}: WebView disable switch(es) gone from the .so: ${disableGone.joinToString(",")} — an API may no longer be disabled, so the patch's enable would be redundant")
                }
            }
        }
        assumeTrue("no .so laid out under the libs dir", checked > 0)
        assertEquals("a feature name the patch enables is gone from a verified official WebView — it would be a silent no-op", emptyList<String>(), failures)
    }

    private companion object {
        /**
         * The `--disable-*` switches WebView appends for the APIs the patch re-enables; present in every corpus
         * build 90-158. Warn-only: a vanished switch is a weak signal (an API may no longer be disabled), never a
         * failure. Legacy-era.md §5.3, "`--disable-*` switch names still compiled in".
         */
        val DISABLE_SWITCHES = listOf(
            "disable-notifications",
            "disable-speech-synthesis-api",
            "disable-presentation-api",
            "disable-remote-playback-api",
            "disable-media-session-api",
            "disable-shared-workers",
            "disable-file-system",
        )
    }
}
