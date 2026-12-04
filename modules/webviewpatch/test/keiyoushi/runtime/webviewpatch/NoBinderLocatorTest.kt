package keiyoushi.runtime.webviewpatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Keeps the pure-Kotlin no-binder drop locator regression-tested inside the runtime module, the same way
 * [XrwLocatorTest] does for the XRW locator. The locator must reproduce the checked-in oracle bit-for-bit
 * on every WebView-build `.so` it claims, each build claimed by at most one [NoBinderStrategy], and must
 * fail closed on anything else.
 *
 * The WebView-build `.so` files are far too large to commit, so the full-matrix tests read them from the
 * directory named by `-Dxrw.webview-builds=<dir>` (skipped when unset); the oracle values themselves are
 * committed in `test-resources/nobinder/oracle.tsv`. The fail-closed and synthetic tests always run.
 */
class NoBinderLocatorTest {

    @Test
    fun existingDecisionsChangeOnlyWithANewVersion() {
        val (count, hash) = DECISION_PINS.getValue(NOBINDER_LOCATOR_VERSION)
        val rows = oracleRows()
        assertTrue("oracle rows were removed", rows.size >= count)
        assertEquals("an existing build's decision changed: bump NOBINDER_LOCATOR_VERSION and pin it", hash, decisionHash(rows.take(count)))
    }

    @Test
    fun failsClosedOnNonElf() {
        val inputs = listOf(
            ByteArray(0),
            "not an elf".toByteArray(),
            ByteArray(64),
            junkElf(is64 = true),
            junkElf(is64 = false),
        )
        val outcomes = inputs.mapIndexed { i, bytes ->
            val r = runCatching { NoBinderLocator.locate(bytes) }.getOrNull()
            if (r == null) {
                "threw"
            } else {
                assertNull("input $i: site", r.site)
                assertNull("input $i: verifyVa", r.verifyVa)
                assertNull("input $i: verifyHex", r.verifyHex)
                assertNull("input $i: patchHex", r.patchHex)
                assertNull("input $i: strategy", r.strategy)
                "no-match"
            }
        }
        // Both shells reach a returned no-match (the 64-bit shell via the arm64 search's "no .text"/string
        // reasons, the 32-bit shell via the arm32 strategy's deliberate withholding).
        assertEquals(2, outcomes.count { it == "no-match" })
    }

    @Test
    fun arm32StringlessShellIsStructuralNoMatch() {
        // A 32-bit shell with no .rodata runs the Thumb search (no longer a blanket withholding) and fails
        // closed on the real structural gate: the frame-scope anchor is absent.
        val r = NoBinderLocator.locate(junkElf(is64 = false))
        assertNull(r.site)
        assertEquals("frame-scope string copies=0", r.reason)
    }

    @Test
    fun oracleTsvIsWellFormed() {
        val rows = oracleRows()
        assertEquals("one row per build", rows.size, rows.map { it.sha }.toSet().size)
        rows.forEach { row ->
            if (row.site == "-") {
                assertEquals("-", row.verify)
                assertEquals("-", row.verifyVa)
                assertEquals("-", row.patch)
                assertEquals("none", row.strategy)
            } else {
                assertEquals(32, row.verify.length)
                val siteVa = row.site.removePrefix("0x").toLong(16)
                val verifyOff = when (row.strategy) {
                    "standalone" -> {
                        assertEquals("c0035fd6", row.patch) // arm64 RET at the function entry
                        0L
                    }
                    "inlined" -> {
                        assertEquals("1f2003d5", row.patch) // arm64 NOP; window ends at the ReportBadMessage bl
                        -12L
                    }
                    "arm32-standalone" -> {
                        assertEquals("7047", row.patch) // Thumb bx lr at the function entry
                        0L
                    }
                    "arm32-inlined" -> {
                        assertEquals("00e0", row.patch) // Thumb 16-bit branch-over of the ReportBadMessage bl
                        -12L
                    }
                    else -> error("emitting row ${row.file} has unknown strategy ${row.strategy}")
                }
                assertEquals("${row.file}: verifyVa", vaHex(siteVa + verifyOff), row.verifyVa)
            }
        }
    }

    @Test
    fun reproducesOracleOnWebViewBuilds() {
        val webViewBuilds = webViewBuildsDir() ?: return
        val divergences = oracleRows().mapNotNull { row ->
            val so = File(File(webViewBuilds, row.build), row.file)
            if (!so.isFile) return@mapNotNull "${row.build}/${row.file}: missing"
            val bytes = so.readBytes()
            val r = NoBinderLocator.locate(bytes)
            when {
                sha256Hex(bytes) != row.sha -> "${row.file}: sha ${sha256Hex(bytes)} != ${row.sha}"
                vaHex(r.site) != row.site -> "${row.file}: site ${vaHex(r.site)} != ${row.site}"
                (r.verifyHex ?: "-") != row.verify -> "${row.file}: verify != oracle"
                vaHex(r.verifyVa) != row.verifyVa -> "${row.file}: verifyVa != oracle"
                (r.patchHex ?: "-") != row.patch -> "${row.file}: patch != oracle"
                (r.strategy ?: "none") != row.strategy -> "${row.file}: strategy ${r.strategy} != ${row.strategy}"
                else -> null
            }
        }
        assertEquals(emptyList<String>(), divergences)
    }

    @Test
    fun strategiesAreDisjointAndClaimTheOracleEra() {
        val webViewBuilds = webViewBuildsDir() ?: return
        val divergences = oracleRows().mapNotNull { row ->
            val so = File(File(webViewBuilds, row.build), row.file)
            if (!so.isFile) return@mapNotNull "${row.build}/${row.file}: missing"
            val bytes = so.readBytes()
            val elf = Elf(bytes)
            val emits = NoBinderLocator.strategies
                .mapNotNull { s -> s.locate(elf)?.takeIf { it.site != null }?.let { s.id to it } }
            when {
                emits.size > 1 -> "${row.file}: ${emits.map { it.first }} both emit (not disjoint)"
                row.site == "-" && emits.isNotEmpty() -> "${row.file}: expected no-match, got ${emits[0].first}"
                row.site == "-" -> null
                emits.isEmpty() -> "${row.file}: expected ${row.strategy}, got no-match"
                emits[0].first != row.strategy -> "${row.file}: claimed by ${emits[0].first} != ${row.strategy}"
                vaHex(emits[0].second.site) != row.site -> "${row.file}: site != oracle"
                (emits[0].second.patchHex ?: "-") != row.patch -> "${row.file}: patch != oracle"
                else -> null
            }
        }
        assertEquals(emptyList<String>(), divergences)
    }

    /**
     * Official-channel no-binder drop check for CI (`.github/workflows/webview-official.yml`), the no-binder
     * counterpart of [OfficialCheckTest]. Runs [NoBinderLocator] over each verified Google-signed Play
     * `libwebviewchromium.so` the CI script lays out under `-Dxrw.official-libs=<dir>` — the same layout XRW's
     * [OfficialCheckTest] reads (`<label>/libwebviewchromium.so` with a `meta.tsv` of
     * `label, channel, version, versionCode, abi, variant`). Unset in a normal build, so this skips.
     *
     * Every `arm64-v8a` AND `armeabi-v7a` build at milestone >= [NO_BINDER_FLOOR] (the drop's supported set)
     * must locate exactly one patch site: zero (the drop would stop applying, so enabling `WebShare` would kill
     * the renderer on a gesture-driven `navigator.share()`) fails, and more than one [NoBinderStrategy] emitting
     * — the disjoint-by-construction invariant breaking, an ambiguous shape — fails on any build. Other ABIs,
     * and builds below the floor, are logged but not required.
     */
    @Test
    fun officialBuildsLocateExactlyOneSite() {
        val dir = System.getProperty("xrw.official-libs")?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }
        assumeTrue("set -Dxrw.official-libs=<dir> (CI only)", dir != null)
        val rows = officialRows(File(dir!!, "meta.tsv"))
        assumeTrue("no verified official libs laid out", rows.isNotEmpty())

        val failures = rows.mapNotNull { row ->
            val tag = "${row.channel} ${row.version} versionCode=${row.versionCode} ${row.abi} (${row.variant})"
            val so = File(File(dir, row.label), "libwebviewchromium.so")
            if (!so.isFile) {
                println("NOBINDER $tag: MISSING")
                return@mapNotNull "${row.label}: missing lib"
            }
            val elf = runCatching { Elf(so.readBytes()) }.getOrNull()
            if (elf == null) {
                println("NOBINDER $tag: not a parseable ELF")
                return@mapNotNull "${row.label}: not a parseable ELF"
            }
            val emits = NoBinderLocator.strategies.mapNotNull { s -> s.locate(elf)?.takeIf { it.site != null }?.let { s.id to it.site!! } }
            val milestone = milestone(row.version)
            val supported = (row.abi == "arm64-v8a" || row.abi == "armeabi-v7a") && milestone >= NO_BINDER_FLOOR
            val sites = emits.joinToString(",") { "${it.first}@0x${it.second.toString(16)}" }.ifEmpty { "-" }
            println("NOBINDER $tag: supported=$supported emits=${emits.size} [$sites]")
            when {
                emits.size > 1 -> "$tag: ambiguous no-binder site — ${emits.map { it.first }} both emit"
                supported && emits.isEmpty() -> "$tag: ${row.abi} M$milestone but the no-binder locator found no site (standalone or inlined)"
                else -> null
            }
        }
        assertEquals(
            "the no-binder locator misfired on a verified official WebView lib — the drop would stop applying (a gesture-driven navigator.share would kill the renderer) or the site is ambiguous",
            emptyList<String>(),
            failures,
        )
    }

    /** Milestone (major Chromium version) of a `131.0.6778.261` versionName; 0 when unparseable. */
    private fun milestone(version: String): Int = version.substringBefore('.').toIntOrNull() ?: 0

    private data class OfficialRow(
        val label: String,
        val channel: String,
        val version: String,
        val versionCode: String,
        val abi: String,
        val variant: String,
    )

    private fun officialRows(tsv: File): List<OfficialRow> {
        if (!tsv.isFile) return emptyList()
        return tsv.readLines().filter { it.isNotBlank() }.map { it.split('\t') }
            .map { OfficialRow(it[0], it[1], it[2], it[3], it[4], it[5]) }
    }

    private fun webViewBuildsDir(): File? = System.getProperty("xrw.webview-builds")?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }
        .also { assumeTrue("set -Dxrw.webview-builds=<dir> to run the full no-binder locator matrix", it != null) }

    private fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun decisionHash(rows: List<Row>): String = sha256Hex(rows.joinToString("\n") { listOf(it.sha, it.site, it.verify, it.verifyVa, it.patch, it.strategy).joinToString("\t") }.toByteArray())

    private fun vaHex(va: Long?): String = va?.let { "0x" + it.toString(16) } ?: "-"

    private fun junkElf(is64: Boolean): ByteArray {
        val text = ByteArray(64)
        val shstrtab = byteArrayOf(0) + ".text".toByteArray(Charsets.US_ASCII) + 0.toByte() +
            ".shstrtab".toByteArray(Charsets.US_ASCII) + 0.toByte()
        val textOff = if (is64) 64 else 52
        val shEnt = if (is64) 64 else 40
        val shstrOff = textOff + text.size
        val shOff = shstrOff + shstrtab.size
        val buf = ByteBuffer.allocate(shOff + 2 * shEnt).order(ByteOrder.LITTLE_ENDIAN)
        fun u8(at: Int, v: Int) = buf.put(at, v.toByte())
        fun u16(at: Int, v: Int) = buf.putShort(at, v.toShort())
        fun u32(at: Int, v: Long) = buf.putInt(at, v.toInt())
        fun u64(at: Int, v: Long) = buf.putLong(at, v)
        fun sec(at: Int, nameOff: Int, addr: Long, off: Long, size: Long) {
            u32(at + SH_NAME, nameOff.toLong())
            if (is64) {
                u64(at + SH_ADDR_64, addr)
                u64(at + SH_OFFSET_64, off)
                u64(at + SH_SIZE_64, size)
            } else {
                u32(at + SH_ADDR_32, addr)
                u32(at + SH_OFFSET_32, off)
                u32(at + SH_SIZE_32, size)
            }
        }
        u8(0, ELF_MAG0)
        u8(1, ELF_MAG1)
        u8(2, ELF_MAG2)
        u8(3, ELF_MAG3)
        u8(EI_CLASS, if (is64) ELFCLASS64 else 1)
        u8(5, 1)
        u8(6, 1)
        u16(16, 3)
        u16(18, if (is64) 183 else 40)
        u32(20, 1L)
        if (is64) {
            u64(E_SHOFF_64, shOff.toLong())
            u16(E_SHENTSIZE_64, shEnt)
            u16(E_SHNUM_64, 2)
            u16(E_SHSTRNDX_64, 1)
        } else {
            u32(E_SHOFF_32, shOff.toLong())
            u16(E_SHENTSIZE_32, shEnt)
            u16(E_SHNUM_32, 2)
            u16(E_SHSTRNDX_32, 1)
        }
        sec(shOff, 1, 0x1000L, textOff.toLong(), text.size.toLong())
        sec(shOff + shEnt, 7, 0L, shstrOff.toLong(), shstrtab.size.toLong())
        buf.position(textOff)
        buf.put(text)
        buf.position(shstrOff)
        buf.put(shstrtab)
        return buf.array()
    }

    private data class Row(
        val build: String,
        val file: String,
        val sha: String,
        val site: String,
        val verify: String,
        val verifyVa: String,
        val patch: String,
        val strategy: String,
    )

    private fun oracleRows(): List<Row> = javaClass.getResourceAsStream("/nobinder/oracle.tsv")!!.bufferedReader().readLines()
        .filter { it.isNotBlank() }
        .map { it.split('\t') }
        .map { Row(it[0], it[1], it[3], it[4], it[5], it[6], it[7], it[8]) }
}

/**
 * The no-binder oracle is append-only, like the XRW one. Each version pins the decisions of the rows that
 * existed when it was cut: changing what an existing build gets needs a new version (and its pin), while a
 * new build's row needs none.
 */
private const val NOBINDER_LOCATOR_VERSION = 1

/**
 * The drop's supported floor for the official-channel check: every arm64-v8a AND armeabi-v7a Play build at or
 * above this milestone must locate exactly one site. M130 is the first era the daily channels carry (stable is
 * far past it); below it the corpus still emits from M120 (arm32 from M100), but the official check only gates
 * what the channels ship.
 */
private const val NO_BINDER_FLOOR = 130

/** Per [NOBINDER_LOCATOR_VERSION]: how many leading oracle rows it pins, and the hash of their decisions. */
private val DECISION_PINS = mapOf(
    1 to (82 to "02956c3111d5f860c5f30b138e5780ee5e98237d3bbfcd99202bedc8532c4b81"),
)
