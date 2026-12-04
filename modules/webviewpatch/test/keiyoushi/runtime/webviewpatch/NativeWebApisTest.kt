package keiyoushi.runtime.webviewpatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The host-independent logic of the `"native-web-apis"` patch ([NativeWebApis]): which features it asks for, and
 * how it merges them into any existing `--enable-blink-features` value. The reflection and WebView parts are
 * exercised on a device (see work/webview-native-apis/patch.md).
 */
class NativeWebApisTest {

    private val requested = listOf("Notifications", "PushMessaging", "WebXR")

    @Test
    fun `merge with no existing value lists the requested features in order`() {
        assertEquals("Notifications,PushMessaging,WebXR", mergeBlinkFeatures(null, requested))
    }

    @Test
    fun `merge keeps an existing value and appends only the new features`() {
        assertEquals(
            "SomeOtherFeature,Notifications,PushMessaging,WebXR",
            mergeBlinkFeatures("SomeOtherFeature", requested),
        )
    }

    @Test
    fun `merge drops duplicates an existing value already carries`() {
        assertEquals(
            "Notifications,WebBluetooth,PushMessaging,WebXR",
            mergeBlinkFeatures("Notifications,WebBluetooth", requested),
        )
    }

    @Test
    fun `merge trims whitespace and ignores blank entries in an existing value`() {
        assertEquals("A,B,Notifications,PushMessaging,WebXR", mergeBlinkFeatures(" A , , B ", requested))
    }

    @Test
    fun `multiprocess adds SharedWorker and FileSystem, single-process does not`() {
        val multi = NativeWebApis.requestedFeatures(multiProcess = true)
        val single = NativeWebApis.requestedFeatures(multiProcess = false)
        assertTrue("SharedWorker" in multi)
        assertTrue("FileSystem" in multi)
        assertFalse("SharedWorker" in single)
        assertFalse("FileSystem" in single)
    }

    @Test
    fun `InstalledApp and WebHID are never requested`() {
        val all = NativeWebApis.requestedFeatures(multiProcess = true, noBinderApplied = true)
        assertFalse("InstalledApp" in all)
        assertFalse("WebHID" in all)
    }

    @Test
    fun `WebShare is enabled only when the no-binder drop is applied`() {
        assertFalse("WebShare" in NativeWebApis.requestedFeatures(multiProcess = true, noBinderApplied = false))
        assertFalse("WebShare" in NativeWebApis.requestedFeatures(multiProcess = false, noBinderApplied = false))
        assertTrue("WebShare" in NativeWebApis.requestedFeatures(multiProcess = true, noBinderApplied = true))
        assertTrue("WebShare" in NativeWebApis.requestedFeatures(multiProcess = false, noBinderApplied = true))
    }

    @Test
    fun `WebShare defaults off when the no-binder flag is unspecified`() {
        assertFalse("WebShare" in NativeWebApis.requestedFeatures(multiProcess = true))
    }

    @Test
    fun `the required APIs are all requested on a multiprocess host`() {
        val all = NativeWebApis.requestedFeatures(multiProcess = true)
        val required = listOf(
            "Notifications", "PushMessaging", "ScriptedSpeechSynthesis", "Presentation", "RemotePlayback",
            "MediaSession", "SharedWorker", "FileSystem", "WebBluetooth", "WebUSB", "Serial",
            "WebXR", "DevicePosture", "ViewportSegments",
        )
        assertEquals(required.toSet(), all.toSet())
    }
}
