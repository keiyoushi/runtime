plugins {
    id("runtime.module")
}

runtimeModule {
    name = "webviewpatch"
    // api 2 adds WebViewPatchesV2.applyAll (the typed batch contract); minApi 1 keeps serving api-1 extensions,
    // which call only apply(id).
    api = 2
    minApi = 1
}

android {
    testOptions {
        // Forward `-Dxrw.webview-builds=<dir>` from the Gradle command line into the test JVM, as the
        // builds-gated locator tests' assumeTrue instructs. `xrw.official-libs` does the same for the
        // official-channel WebView check (OfficialCheckTest). When a property is not set, leave it unset on
        // the test JVM (never forward a blank) so those tests skip; the builds (real WebView `.so`s, ~150 MB
        // each) are never committed.
        unitTests.all { test ->
            listOf(
                "xrw.webview-builds",
                "xrw.official-libs",
                // The native-web-apis CommandLine locator's corpus matrix: a dir of <build>/classes*.dex (or
                // <build>/wv.apk). Unset in a normal build, so CommandLineLocatorTest's corpus tests skip.
                "nativewebapis.webview-dex",
                "nativewebapis.webview-apks",
                // The native-web-apis feature drift matrix: a dir of <version>.json5 (Chromium's
                // runtime_enabled_features.json5 at that tag), and a dir of <build>/*.so for its warn-only switch
                // check. Unset in a normal build, so FeatureNameDriftTest's matrix skips.
                "nativewebapis.blink-features",
                "nativewebapis.webview-libs",
            ).forEach { prop ->
                System.getProperty(prop)?.takeIf { it.isNotBlank() }?.let { test.systemProperty(prop, it) }
            }
            // Surface the official-channel check's per-row log (OfficialCheckTest: channel, version,
            // versionCode, ABI, found/era) in the CI console, not just the HTML report.
            test.testLogging.showStandardStreams = true
        }
    }
}

dependencies {
    implementation(project(":api:webviewpatch"))
    compileOnly(libs.androidx.annotation)
}
