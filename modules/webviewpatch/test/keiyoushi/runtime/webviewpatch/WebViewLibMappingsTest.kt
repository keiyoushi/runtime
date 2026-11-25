package keiyoushi.runtime.webviewpatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [NativeMemory.webViewLibMappings], which picks the WebView library's mappings out of `/proc/self/maps`
 * before the load base is resolved from the lowest-offset one.
 */
class WebViewLibMappingsTest {

    private val apk = "/system/product/app/webview/webview.apk"

    // The library embedded at apk offset 0xd1c000, as the linker maps it (private), plus the module's own
    // MappedByteBuffer of the apk (shared) at a LOWER address and the same file offset, left after close().
    private val linked = listOf(
        "7522254000-7522a00000 r--p 00d1c000 fd:04 1234 $apk",
        "7522a00000-7527c00000 r-xp 014c8000 fd:04 1234 $apk",
        "7527c00000-7527e00000 rw-p 066c8000 fd:04 1234 $apk",
    )
    private val buffer = "74ddffd000-74e7a00000 r--s 00d1c000 fd:04 1234 $apk"

    @Test
    fun `a shared mapping of the library file is never taken for the library`() {
        val byFile = NativeMemory.webViewLibMappings(listOf(buffer) + linked)

        val mappings = byFile.getValue(apk)
        assertEquals("only the linker's private mappings", 3, mappings.size)
        assertTrue(mappings.none { it.perms.endsWith("s") })
        // resolveLib anchors on the lowest-offset mapping: that is now the linker's, not the buffer's.
        assertEquals(0x7522254000L, mappings.minBy { it.offset }.start)
    }

    @Test
    fun `a file with only shared mappings is not a library`() {
        val sharedOnly = "74ddffd000-74e7a00000 r-xs 00d1c000 fd:04 1234 $apk"
        assertTrue(NativeMemory.webViewLibMappings(listOf(sharedOnly)).isEmpty())
    }

    @Test
    fun `a provider apk with no executable mapping is skipped`() {
        val dataOnly = "7522254000-7522a00000 r--p 00000000 fd:04 99 /data/app/com.android.chrome-1/base.apk"
        assertTrue(NativeMemory.webViewLibMappings(listOf(dataOnly)).isEmpty())
    }

    @Test
    fun `a standalone library and unrelated mappings`() {
        val so = "/data/app/com.google.android.trichromelibrary/lib/arm64/libmonochrome_64.so"
        val lines = listOf(
            "7000000000-7000100000 r--p 00000000 fd:04 7 $so",
            "7000100000-7000900000 r-xp 00100000 fd:04 7 $so",
            "7100000000-7100001000 r-xp 00000000 fd:04 8 /system/lib64/libc.so",
            "7200000000-7200001000 rw-p 00000000 00:00 0 [anon:dalvik]",
        )
        assertEquals(setOf(so), NativeMemory.webViewLibMappings(lines).keys)
    }
}
