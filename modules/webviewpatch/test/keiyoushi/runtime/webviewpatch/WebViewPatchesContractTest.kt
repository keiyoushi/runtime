package keiyoushi.runtime.webviewpatch

import android.content.Context
import keiyoushi.lib.runtime.RuntimeHost
import keiyoushi.lib.runtime.RuntimeModule
import keiyoushi.lib.webviewpatch.WebViewPatches
import keiyoushi.lib.webviewpatch.WebViewPatchesV2
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * Proves the lib's [WebViewPatches] and [WebViewPatchesV2] contracts bind against the runtime's [Entry] through
 * [RuntimeModule.bind]: every contract method (`apply` on [WebViewPatches], `applyAll` on [WebViewPatchesV2])
 * resolves to an `Entry` method with matching name, parameter types and return type, each
 * `@Throws(Exception::class)`. A mismatch (a renamed or re-signatured `Entry` method, a missing `@Throws`) makes
 * `bind()` throw, so a green bind is the check. [WebViewPatchesV2.applyAll] living on its own contract also lets an
 * older `Entry` that predates it still bind [WebViewPatches].
 */
class WebViewPatchesContractTest {

    @Before
    @After
    fun clear() {
        // The runtime's registration and shared-state keys (internal to the contract module), cleared between
        // tests so each registers afresh, as RuntimeFactoryTest does in the host module.
        System.getProperties().remove("keiyoushi.runtime.v1")
        System.getProperties().remove("keiyoushi.runtime.state")
    }

    @Test
    fun `both webviewpatch contracts bind against Entry`() {
        RuntimeHost.register(
            versionCode = 1,
            versionName = "test",
            apis = mapOf("webviewpatch" to 2),
            minApis = mapOf("webviewpatch" to 1),
            entries = mapOf("webviewpatch" to Entry),
        )

        val module = RuntimeModule("webviewpatch", api = 2)
        assertNotNull(module.bind<WebViewPatches>())
        assertNotNull(module.bind<WebViewPatchesV2>())
    }

    @Test
    fun `an Entry without applyAll still binds WebViewPatches`() {
        // apply (api 1) and applyAll (api 2) are separate contracts, so an older Entry that predates applyAll binds
        // WebViewPatches, while WebViewPatchesV2 does not resolve against it.
        RuntimeHost.register(
            versionCode = 1,
            versionName = "test",
            apis = mapOf("webviewpatch" to 1),
            minApis = mapOf("webviewpatch" to 1),
            entries = mapOf("webviewpatch" to ApplyOnlyEntry),
        )

        assertNotNull(RuntimeModule("webviewpatch", api = 1).bind<WebViewPatches>())
        assertThrows(IOException::class.java) { RuntimeModule("webviewpatch", api = 1).bind<WebViewPatchesV2>() }
    }

    @Test
    fun `catalog check passes a known patch at or above the requested version`() {
        assertNull(catalogStatus(version = 1, minVersion = 1))
        assertNull(catalogStatus(version = 3, minVersion = 1))
    }

    @Test
    fun `catalog check reports unknown for an absent patch`() {
        assertEquals("unknown", catalogStatus(version = null, minVersion = 1))
    }

    @Test
    fun `catalog check reports outdated with the runtime's version when it is too low`() {
        assertEquals("outdated:1", catalogStatus(version = 1, minVersion = 2))
        assertEquals("outdated:2", catalogStatus(version = 2, minVersion = 5))
    }

    @Test
    fun `status maps applied to the applied state with no scope`() {
        assertEquals(PatchResponse("applied", scope = null, detail = null, version = 1), statusToResponse("applied", 1))
    }

    @Test
    fun `status maps applied next-renderer to the applied state carrying the scope`() {
        assertEquals(
            PatchResponse("applied", scope = "next-renderer", detail = null, version = 2),
            statusToResponse("applied:next-renderer", 2),
        )
    }

    @Test
    fun `status maps unsupported and failed to their states carrying the detail`() {
        assertEquals(
            PatchResponse("unsupported", scope = null, detail = "webview-150", version = 1),
            statusToResponse("unsupported:webview-150", 1),
        )
        assertEquals(
            PatchResponse("failed", scope = null, detail = "append did not take", version = 1),
            statusToResponse("failed:append did not take", 1),
        )
    }

    @Test
    fun `status maps outdated and unknown to their states with no detail`() {
        assertEquals(PatchResponse("outdated", scope = null, detail = null, version = 1), statusToResponse("outdated:1", 1))
        assertEquals(PatchResponse("unknown", scope = null, detail = null, version = 0), statusToResponse("unknown", 0))
    }

    @Test
    fun `status maps an unrecognised head to failed carrying the whole status, never throwing`() {
        assertEquals(PatchResponse("failed", scope = null, detail = "weird", version = 1), statusToResponse("weird", 1))
    }

    @Test
    fun `applyAll runs no-binder-drop then native-web-apis then requested-with`() {
        // native-web-apis must append its command-line switch before requested-with warms a throwaway WebView
        // (which can launch a renderer), and it reads no-binder-drop's applied flag to gate WebShare, so the drop
        // runs first, whatever order the request lists them in.
        assertEquals(
            listOf("no-binder-drop", "native-web-apis", "requested-with"),
            Entry.applyOrder(listOf("requested-with", "native-web-apis", "no-binder-drop")),
        )
    }

    @Test
    fun `applyAll runs an unlisted id after the ordered patches, keeping request order`() {
        assertEquals(
            listOf("no-binder-drop", "requested-with", "zz", "aa"),
            Entry.applyOrder(listOf("zz", "requested-with", "no-binder-drop", "aa")),
        )
    }

    // An Entry that implements only the api-1 contract (apply), with no applyAll.
    private object ApplyOnlyEntry : WebViewPatches {
        override suspend fun apply(id: String, context: Context, runJob: Job?): String = "unknown"
    }
}
