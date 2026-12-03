package keiyoushi.runtime.webviewpatch

import keiyoushi.lib.runtime.RuntimeHost
import keiyoushi.lib.runtime.RuntimeModule
import keiyoushi.lib.webviewpatch.WebViewPatches
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Proves the lib's [WebViewPatches] contract binds against the runtime's [Entry] through [RuntimeModule.bind]:
 * every contract method (both `apply` and `applyAll`) resolves to an `Entry` method with matching name,
 * parameter types and return type, and each is `@Throws(Exception::class)`. A mismatch (a renamed or
 * re-signatured `Entry` method, a missing `@Throws`) makes `bind()` throw, so a green bind is the check.
 */
class WebViewPatchesContractTest {

    @Test
    fun `the webviewpatch contract binds against Entry`() {
        RuntimeHost.register(
            versionCode = 1,
            versionName = "test",
            apis = mapOf("webviewpatch" to 2),
            minApis = mapOf("webviewpatch" to 1),
            entries = mapOf("webviewpatch" to Entry),
        )

        val patches = RuntimeModule("webviewpatch", api = 2).bind<WebViewPatches>()
        assertNotNull(patches)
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
}
