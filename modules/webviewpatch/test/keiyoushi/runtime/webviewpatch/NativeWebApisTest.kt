package keiyoushi.runtime.webviewpatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The host-independent logic of the `"native-web-apis"` patch ([NativeWebApis]): which features it asks for on a
 * given WebView major, and how it merges them into any existing `--enable-blink-features` value. The reflection and
 * WebView parts are exercised on a device.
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
        val multi = NativeWebApis.requestedFeatures(major = 159, multiProcess = true)
        val single = NativeWebApis.requestedFeatures(major = 159, multiProcess = false)
        assertTrue("SharedWorker" in multi)
        assertTrue("FileSystem" in multi)
        assertFalse("SharedWorker" in single)
        assertFalse("FileSystem" in single)
    }

    @Test
    fun `InstalledApp, BackgroundFetch and PaymentApp are never requested`() {
        val all = NativeWebApis.requestedFeatures(major = 159, multiProcess = true, noBinderApplied = true)
        assertFalse("InstalledApp" in all)
        assertFalse("BackgroundFetch" in all)
        assertFalse("PaymentApp" in all)
    }

    @Test
    fun `the extra page-visible features appear from their since major`() {
        // ScrollbarColor is in from the 130 floor; WebAppLaunchQueue from 140, WebHID from 158.
        assertTrue("ScrollbarColor" in NativeWebApis.requestedFeatures(major = 130, multiProcess = true))
        assertFalse("WebAppLaunchQueue" in NativeWebApis.requestedFeatures(major = 139, multiProcess = true))
        assertTrue("WebAppLaunchQueue" in NativeWebApis.requestedFeatures(major = 140, multiProcess = true))
        assertFalse("WebHID" in NativeWebApis.requestedFeatures(major = 157, multiProcess = true))
        assertTrue("WebHID" in NativeWebApis.requestedFeatures(major = 158, multiProcess = true))
    }

    @Test
    fun `WebShare is enabled only when the no-binder drop is applied`() {
        assertFalse("WebShare" in NativeWebApis.requestedFeatures(major = 159, multiProcess = true, noBinderApplied = false))
        assertFalse("WebShare" in NativeWebApis.requestedFeatures(major = 159, multiProcess = false, noBinderApplied = false))
        assertTrue("WebShare" in NativeWebApis.requestedFeatures(major = 159, multiProcess = true, noBinderApplied = true))
        assertTrue("WebShare" in NativeWebApis.requestedFeatures(major = 159, multiProcess = false, noBinderApplied = true))
    }

    @Test
    fun `WebShare defaults off when the no-binder flag is unspecified`() {
        assertFalse("WebShare" in NativeWebApis.requestedFeatures(major = 159, multiProcess = true))
    }

    @Test
    fun `the required APIs are all requested on a recent multiprocess host`() {
        val all = NativeWebApis.requestedFeatures(major = 159, multiProcess = true)
        val required = listOf(
            "Notifications", "PushMessaging", "ScriptedSpeechSynthesis", "Presentation", "RemotePlayback",
            "MediaSession", "SharedWorker", "FileSystem", "WebBluetooth", "WebUSB", "Serial",
            "WebXR", "DevicePosture", "ViewportSegments",
            "PeriodicBackgroundSync", "ScrollbarColor", "ScrollbarWidth",
            "WebAppLaunchQueue", "WebIdentityDigitalCredentials", "WebHID",
        )
        assertEquals(required.toSet(), all.toSet())
    }

    @Test
    fun `a feature is not requested below its first version`() {
        val atFloor = NativeWebApis.requestedFeatures(major = 130, multiProcess = true)
        assertFalse("DevicePosture" in atFloor) // from 132
        assertFalse("ViewportSegments" in atFloor) // from 138
        assertFalse("Serial" in atFloor) // from 141
        assertFalse("SharedWorker" in atFloor) // from 148
        // The floor features are present.
        assertTrue("Notifications" in atFloor)
        assertTrue("FileSystem" in atFloor)
    }

    @Test
    fun `each versioned feature turns on from its first version`() {
        assertFalse("DevicePosture" in NativeWebApis.requestedFeatures(major = 131, multiProcess = false))
        assertTrue("DevicePosture" in NativeWebApis.requestedFeatures(major = 132, multiProcess = false))
        assertFalse("ViewportSegments" in NativeWebApis.requestedFeatures(major = 137, multiProcess = false))
        assertTrue("ViewportSegments" in NativeWebApis.requestedFeatures(major = 138, multiProcess = false))
        assertFalse("Serial" in NativeWebApis.requestedFeatures(major = 140, multiProcess = false))
        assertTrue("Serial" in NativeWebApis.requestedFeatures(major = 141, multiProcess = false))
    }

    @Test
    fun `SharedWorker is enabled from 148 through 160 only`() {
        assertFalse("SharedWorker" in NativeWebApis.requestedFeatures(major = 147, multiProcess = true))
        assertTrue("SharedWorker" in NativeWebApis.requestedFeatures(major = 148, multiProcess = true))
        assertTrue("SharedWorker" in NativeWebApis.requestedFeatures(major = 160, multiProcess = true))
        assertFalse("SharedWorker" in NativeWebApis.requestedFeatures(major = 161, multiProcess = true))
        // FileSystem has no upper bound, so it stays on past 160.
        assertTrue("FileSystem" in NativeWebApis.requestedFeatures(major = 161, multiProcess = true))
    }

    @Test
    fun `status is applied on a cold process and next-renderer when WebView was already loaded`() {
        assertEquals("applied", blinkAppliedStatus(webViewAlreadyLoaded = false))
        assertEquals("applied:next-renderer", blinkAppliedStatus(webViewAlreadyLoaded = true))
    }

    @Test
    fun `a no-match is cached only when every dex read cleanly and a class was seen`() {
        assertTrue(noMatchIsConclusive(sawClass = true, readError = false))
        assertFalse(noMatchIsConclusive(sawClass = false, readError = false))
        assertFalse(noMatchIsConclusive(sawClass = true, readError = true))
        assertFalse(noMatchIsConclusive(sawClass = false, readError = true))
    }

    @Test
    fun `a later apply completes the list with the union when the no-binder drop went live after it`() {
        // First apply, before the no-binder drop went live: WebShare is withheld.
        val first = NativeWebApis.requestedFeatures(major = 159, multiProcess = true, noBinderApplied = false)
        assertFalse("WebShare" in first)
        // The drop goes live, so a later apply now requests WebShare too.
        val later = NativeWebApis.requestedFeatures(major = 159, multiProcess = true, noBinderApplied = true)
        assertTrue("WebShare" in later)
        // Merging the later request into what the first apply put down yields the union: every earlier feature,
        // plus WebShare, no duplicates. On device this rewritten switch is what the next renderer reads.
        val merged = mergeBlinkFeatures(first.joinToString(","), later)
        assertEquals((first + "WebShare").toSet(), merged.split(",").toSet())
    }
}
