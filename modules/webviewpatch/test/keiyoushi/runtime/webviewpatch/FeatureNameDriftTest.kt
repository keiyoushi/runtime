package keiyoushi.runtime.webviewpatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Feature drift check for CI (`.github/workflows/webview-official.yml`). Every Blink feature name the
 * `"native-web-apis"` patch passes to `--enable-blink-features` must still be a feature Chrome for Android ships
 * in that version: a name Chromium renamed or dropped would be a silent no-op at runtime, and one it no longer
 * ships would let a page tell the WebView is not Chrome.
 *
 * The names come from production ([NativeWebApis.requestedFeatures] at the build's own major, with
 * `multiProcess`/`noBinderApplied` both true), not a copy, so this test and the patch can never drift apart. They
 * are checked against Chromium's own list at the build's version tag, `runtime_enabled_features.json5`, which the
 * binary is generated from. Searching the `.so` for the name cannot do this: most names are also the tail of some
 * other string there (an interface or histogram name), so they would be found long after the feature is gone.
 *
 * Gated on `-Dnativewebapis.blink-features=<dir>` (skipped when unset): a directory of `<version>.json5` files.
 *
 * Warn-only, gated on `-Dnativewebapis.webview-libs=<dir>` of `<build>/<file>.so`: a WebView `--disable-*` switch name
 * that has vanished from the `.so` (WebView may no longer be disabling that API, so the patch's enable would be
 * redundant) is reported as a GitHub `::warning::`. The exact disable list, binder presence and the renderer
 * `enable-blink-features` copy are not checked here.
 */
class FeatureNameDriftTest {

    @Test
    fun everyEnabledBlinkFeatureShipsInChromeForAndroid() {
        val dir = dirProperty("nativewebapis.blink-features")
        assumeTrue("set -Dnativewebapis.blink-features=<dir> of <version>.json5 to run the feature matrix", dir != null)
        val lists = dir!!.listFiles { f -> f.extension == "json5" }?.sortedBy { it.name } ?: emptyList()
        assertTrue("no <version>.json5 under $dir", lists.isNotEmpty())

        val failures = mutableListOf<String>()
        for (list in lists) {
            val version = list.nameWithoutExtension
            val problems = problems(version.substringBefore('.').toInt(), BlinkRuntimeFeatures.parse(list.readText()))
            println("FEATURES $version: ${problems.ifEmpty { "all shipped" }}")
            problems.mapTo(failures) { "$version: $it" }
        }
        assertEquals("the patch enables a feature Chrome for Android does not ship in that version", emptyList<String>(), failures)
    }

    @Test
    fun aRenamedOrUnshippedFeatureIsReported() {
        val shipped = NativeWebApis.requestedFeatures(MAJOR, multiProcess = true, noBinderApplied = true)
            .associateWith { if (it in ENABLED_BY_CHROME) "test" else "stable" }
        assertEquals(emptyList<String>(), problems(MAJOR, shipped))
        assertEquals(listOf("Serial is not declared"), problems(MAJOR, shipped - "Serial" + ("ContentSerial" to "stable")))
        assertEquals(listOf("WebShare is not declared"), problems(MAJOR, shipped - "WebShare"))
        assertEquals(listOf("WebUSB is null on Android"), problems(MAJOR, shipped + ("WebUSB" to null)))
    }

    @Test
    fun theFeatureListIsReadPastCommentsAndPlatformStatuses() {
        val json5 = """
            {
              // {
              //   name: "ExampleFeature",
              //   status: {"Android": "stable", "Win": "experimental"},
              // }
              parameters: { status: { valid_values: ["stable", "experimental", "test"] } },
              data: [
                { name: "Plain", status: "stable" },
                {
                  name: "PerPlatform", // see https://example.org/ "quoted
                  origin_trial_feature_name: "PerPlatform",
                  status: {"Android": "test", "default": "stable"},
                },
                { name: "DefaultOnly", status: {"Win": "test", "default": "experimental"} },
                { name: "OffOnAndroid", status: {"Mac": "stable"} },
                { name: "NoStatus", depends_on: ["Plain"], url: "https://example.org/x" },
                { public: true, name: "Last", status: "experimental" },
              ],
            }
        """.trimIndent()
        val expected = mapOf(
            "Plain" to "stable",
            "PerPlatform" to "test",
            "DefaultOnly" to "experimental",
            "OffOnAndroid" to null,
            "NoStatus" to null,
            "Last" to "experimental",
        )
        assertEquals(expected, BlinkRuntimeFeatures.parse(json5))
    }

    @Test
    fun warnWhenAWebViewDisableSwitchIsGone() {
        val dir = dirProperty("nativewebapis.webview-libs")
        assumeTrue("set -Dnativewebapis.webview-libs=<dir> of <build>/*.so to look for the disable switches", dir != null)
        for (so in dir!!.walk().maxDepth(2).filter { it.isFile && it.extension == "so" }.sorted()) {
            val elf = runCatching { Elf(so.readBytes()) }.getOrNull() ?: continue // OfficialCheckTest reports a bad lib
            val gone = DISABLE_SWITCHES.filter { elf.findTails(it).isEmpty() }
            if (gone.isNotEmpty()) {
                println("::warning::${so.parentFile?.name}/${so.name}: WebView disable switch(es) gone from the .so: ${gone.joinToString(",")} — an API may no longer be disabled, so the patch's enable would be redundant")
            }
        }
    }

    /** What is wrong with the features the patch requests on a WebView of [major], whose list [declared] is. */
    private fun problems(major: Int, declared: Map<String, String?>): List<String> = NativeWebApis.requestedFeatures(major, multiProcess = true, noBinderApplied = true).mapNotNull {
        when {
            it !in declared -> "$it is not declared"
            it !in ENABLED_BY_CHROME && declared[it] != "stable" -> "$it is ${declared[it]} on Android"
            else -> null
        }
    }

    private fun dirProperty(name: String): File? = System.getProperty(name)?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }

    private companion object {
        const val MAJOR = 159

        /** Not `stable` in the list: Chrome for Android turns it on itself, in its renderer client. */
        val ENABLED_BY_CHROME = setOf("WebShare")

        /**
         * The `--disable-*` switches WebView appends for the APIs the patch re-enables; present in every corpus
         * build 90-158. Warn-only: a vanished switch is a weak signal (an API may no longer be disabled), never a
         * failure.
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
