package keiyoushi.runtime.webviewpatch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipFile

/**
 * Exercises the production [DexReader] + [CommandLineLocator] over real DEX bytes:
 *  - fast tests build tiny synthetic dex (one per era, plus the ambiguity cases the corpus showed) with the
 *    in-test [DexWriter] and assert the locator picks exactly the right class, era and members — no WebView
 *    binaries in git;
 *  - a corpus test, gated on `-Dnativewebapis.webview-dex=<dir>` (skipped when unset), runs the locator over
 *    every `<build>/classes*.dex` set in a directory and asserts exactly one confirmed class per build, with the
 *    era matching the WebView major (A <= 133, B 134-135, C >= 136), and the patch's loader-boundary class
 *    [SUPPORT_LIB] still present in the dex. The daily CI job (`webview-official-check.sh`) lays the current
 *    official Stable/Beta/Canary dex out in this layout and runs this test over them.
 */
class CommandLineLocatorTest {

    // ---- fast synthetic-dex tests ----

    /** A concrete class carrying CommandLine's shape (own-type static + HashMap/ArrayList/int + the method pair). */
    private fun commandLineB(name: String, finalStatic: Boolean) = DexWriter.Cls(
        name = name,
        superName = "java.lang.Object",
        abstract = false,
        fields = listOf(
            DexWriter.Fld("d", name, static = true, final = finalStatic),
            DexWriter.Fld("a", "java.util.HashMap", static = false, final = false),
            DexWriter.Fld("b", "java.util.ArrayList", static = false, final = false),
            DexWriter.Fld("c", "int", static = false, final = false),
        ),
        methods = listOf(
            DexWriter.Mtd("a", "void", listOf("java.lang.String", "java.lang.String"), static = false, abstract = false),
            DexWriter.Mtd("b", "java.lang.String", listOf("java.lang.String"), static = false, abstract = false),
            DexWriter.Mtd("c", "boolean", listOf("java.lang.String"), static = false, abstract = false),
        ),
    )

    @Test
    fun `era C concrete class with a final own-type static`() {
        val classes = DexReader(DexWriter.dex(commandLineB("WV.t00", finalStatic = true), someOtherClass())).classes()
        val r = CommandLineLocator.locate(classes).resolved
        assertEquals(ResolvedCommandLine("WV.t00", CommandLineEra.C, "d", "a", "b", "c"), r)
    }

    @Test
    fun `era B concrete class with a non-final own-type static`() {
        val classes = DexReader(DexWriter.dex(commandLineB("WV.bg", finalStatic = false), someOtherClass())).classes()
        val r = CommandLineLocator.locate(classes).resolved
        assertEquals(ResolvedCommandLine("WV.bg", CommandLineEra.B, "d", "a", "b", "c"), r)
    }

    @Test
    fun `era A abstract base with an AtomicReference singleton and a data-bearing subclass`() {
        val base = DexWriter.Cls(
            name = "WV.Af",
            superName = "java.lang.Object",
            abstract = true,
            fields = listOf(DexWriter.Fld("a", "java.util.concurrent.atomic.AtomicReference", static = true, final = true)),
            methods = listOf(
                DexWriter.Mtd("b", "void", listOf("java.lang.String", "java.lang.String"), static = false, abstract = true),
                DexWriter.Mtd("d", "java.lang.String", listOf("java.lang.String"), static = false, abstract = true),
                DexWriter.Mtd("f", "boolean", listOf("java.lang.String"), static = false, abstract = true),
            ),
        )
        // The Java subclass carries the data fields; the native subclass has none. Neither is itself confirmable.
        val javaSub = DexWriter.Cls(
            name = "WV.zf",
            superName = "WV.Af",
            abstract = false,
            fields = listOf(
                DexWriter.Fld("a", "java.util.HashMap", static = false, final = false),
                DexWriter.Fld("b", "java.util.ArrayList", static = false, final = false),
                DexWriter.Fld("c", "int", static = false, final = false),
            ),
            methods = listOf(
                DexWriter.Mtd("b", "void", listOf("java.lang.String", "java.lang.String"), static = false, abstract = false),
                DexWriter.Mtd("d", "java.lang.String", listOf("java.lang.String"), static = false, abstract = false),
            ),
        )
        val nativeSub = DexWriter.Cls(
            name = "WV.ze",
            superName = "WV.Af",
            abstract = false,
            fields = emptyList(),
            methods = listOf(
                DexWriter.Mtd("b", "void", listOf("java.lang.String", "java.lang.String"), static = false, abstract = false),
                DexWriter.Mtd("d", "java.lang.String", listOf("java.lang.String"), static = false, abstract = false),
            ),
        )
        val classes = DexReader(DexWriter.dex(base, javaSub, nativeSub, someOtherClass())).classes()
        val r = CommandLineLocator.locate(classes).resolved
        assertEquals(ResolvedCommandLine("WV.Af", CommandLineEra.A, "a", "b", "d", "f"), r)
    }

    @Test
    fun `a self-typed-static class without the data fields does not confirm (Clipboard case)`() {
        // Like org.chromium.ui.base.Clipboard in 147: own-type static + the method pair, but no HashMap/ArrayList/int.
        val clipboard = DexWriter.Cls(
            name = "WV.cb",
            superName = "java.lang.Object",
            abstract = false,
            fields = listOf(DexWriter.Fld("x", "WV.cb", static = true, final = true)),
            methods = listOf(
                DexWriter.Mtd("a", "void", listOf("java.lang.String", "java.lang.String"), static = false, abstract = false),
                DexWriter.Mtd("b", "java.lang.String", listOf("java.lang.String"), static = false, abstract = false),
            ),
        )
        // Alongside the real one, the locate still resolves exactly the real one.
        val classes = DexReader(DexWriter.dex(clipboard, commandLineB("WV.t00", finalStatic = true))).classes()
        assertEquals("WV.t00", CommandLineLocator.locate(classes).resolved?.className)
        // On its own, nothing confirms.
        val alone = DexReader(DexWriter.dex(clipboard, someOtherClass())).classes()
        assertNull(CommandLineLocator.locate(alone).resolved)
        assertEquals("commandline-not-found", CommandLineLocator.locate(alone).reason)
    }

    @Test
    fun `a data-shaped class without the unique method pair does not confirm (payments case)`() {
        // Like the payments class in 135/136: own-type static + HashMap/ArrayList/int, but a second void(String,String).
        val payments = commandLineB("WV.pay", finalStatic = true).let { c ->
            c.copy(
                methods = c.methods + DexWriter.Mtd(
                    "z",
                    "void",
                    listOf("java.lang.String", "java.lang.String"),
                    static = false,
                    abstract = false,
                ),
            )
        }
        val classes = DexReader(DexWriter.dex(payments, someOtherClass())).classes()
        assertNull(CommandLineLocator.locate(classes).resolved)
    }

    @Test
    fun `two confirmable classes are reported ambiguous, never guessed`() {
        val classes = DexReader(
            DexWriter.dex(commandLineB("WV.one", finalStatic = true), commandLineB("WV.two", finalStatic = true)),
        ).classes()
        val result = CommandLineLocator.locate(classes)
        assertNull(result.resolved)
        assertEquals("commandline-ambiguous:2", result.reason)
    }

    @Test
    fun `an abstract AtomicReference holder without a data-bearing subclass does not confirm`() {
        val holder = DexWriter.Cls(
            name = "WV.h",
            superName = "java.lang.Object",
            abstract = true,
            fields = listOf(DexWriter.Fld("a", "java.util.concurrent.atomic.AtomicReference", static = true, final = true)),
            methods = listOf(
                DexWriter.Mtd("b", "void", listOf("java.lang.String", "java.lang.String"), static = false, abstract = true),
                DexWriter.Mtd("d", "java.lang.String", listOf("java.lang.String"), static = false, abstract = true),
            ),
        )
        val classes = DexReader(DexWriter.dex(holder, someOtherClass())).classes()
        assertNull(CommandLineLocator.locate(classes).resolved)
    }

    @Test
    fun `DexReader reads names, supers, abstractness, field and method shapes`() {
        val c = commandLineB("WV.t00", finalStatic = true)
        val model = DexReader(DexWriter.dex(c)).classes().single { it.name == "WV.t00" }
        assertEquals("java.lang.Object", model.superName)
        assertTrue(!model.isAbstract)
        val d = model.fields.single { it.name == "d" }
        assertEquals("WV.t00", d.type)
        assertTrue(d.isStatic && d.isFinal)
        val append = model.methods.single { it.name == "a" }
        assertEquals("void", append.returnType)
        assertEquals(listOf("java.lang.String", "java.lang.String"), append.params)
        assertTrue(!append.isStatic)
    }

    // ---- hostile-input tests (DexReader): garbage in -> plain IllegalArgumentException, no OOM, no long loop ----

    /** A well-formed two-class dex to corrupt one field at a time. */
    private fun validDex() = DexWriter.dex(commandLineB("WV.t00", finalStatic = true), someOtherClass())

    private fun u32le(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
        ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun putU32le(b: ByteArray, o: Int, v: Int) {
        b[o] = (v and 0xFF).toByte()
        b[o + 1] = ((v ushr 8) and 0xFF).toByte()
        b[o + 2] = ((v ushr 16) and 0xFF).toByte()
        b[o + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun assertRejects(bytes: ByteArray) {
        assertThrows(IllegalArgumentException::class.java) { DexReader(bytes).classes() }
    }

    @Test
    fun `empty buffer is rejected`() = assertRejects(ByteArray(0))

    @Test
    fun `buffer shorter than the header is rejected`() = assertRejects(validDex().copyOf(0x40))

    @Test
    fun `bad magic is rejected`() = assertRejects(validDex().also { it[1] = 'X'.code.toByte() })

    @Test
    fun `missing nul magic terminator is rejected`() = assertRejects(validDex().also { it[7] = 'x'.code.toByte() })

    @Test
    fun `out-of-range dex version is rejected`() {
        // "042" is a well-formed digit triple but outside the shipped 035-041 range.
        assertRejects(validDex().also { it[6] = '2'.code.toByte() })
        // A non-digit version byte is rejected too.
        assertRejects(validDex().also { it[5] = 'Z'.code.toByte() })
    }

    @Test
    fun `id tables that run past the buffer are rejected`() {
        // Valid header, body truncated: the id tables now extend past the end.
        assertRejects(validDex().copyOf(0x80))
    }

    @Test
    fun `huge class_defs_size is rejected before any allocation (no OutOfMemoryError)`() {
        // Near Int.MAX_VALUE: the old code did ArrayList(this) -> OOM. It must be rejected by the bounds check,
        // cheaply, with no large allocation.
        assertRejects(validDex().also { putU32le(it, 0x60, 0x7FFFFFFF) })
    }

    @Test
    fun `out-of-range type index is rejected`() {
        val dex = validDex()
        val classDefsOff = u32le(dex, 0x64)
        putU32le(dex, classDefsOff, 0x7FFFFFF) // class_def[0].class_idx -> far past type_ids
        assertRejects(dex)
    }

    @Test
    fun `out-of-range string index is rejected`() {
        // Shrink string_ids_size so an in-table type_id points at a now-out-of-range string.
        assertRejects(validDex().also { putU32le(it, 0x38, 0) })
    }

    @Test
    fun `out-of-range method index is rejected`() {
        // Shrink method_ids_size to 0 so the first class_data method index is out of range.
        assertRejects(validDex().also { putU32le(it, 0x58, 0) })
    }

    @Test
    fun `over-long uleb128 is rejected (no 32-bit overflow, no runaway)`() {
        val dex = validDex()
        val classDefsOff = u32le(dex, 0x64)
        val classDataOff = u32le(dex, classDefsOff + 24) // class_def[0].class_data_off
        // A run of continuation bytes with no terminator: must stop at the 32-bit overflow guard, not loop/wrap.
        for (i in 0 until 8) dex[classDataOff + i] = 0x80.toByte()
        assertRejects(dex)
    }

    /** A plain class that shares none of the CommandLine shape, present so a locate has a realistic haystack. */
    private fun someOtherClass() = DexWriter.Cls(
        name = "WV.misc",
        superName = "java.lang.Object",
        abstract = false,
        fields = listOf(DexWriter.Fld("f", "java.lang.String", static = false, final = false)),
        methods = listOf(DexWriter.Mtd("run", "void", emptyList(), static = false, abstract = false)),
    )

    // ---- corpus test (env-gated) ----

    @Test
    fun locatesExactlyOnePerCorpusBuild() {
        val dir = System.getProperty("nativewebapis.webview-dex")?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }
        assumeTrue("set -Dnativewebapis.webview-dex=<dir> of <build>/classes*.dex sets to run the corpus matrix", dir != null)
        val builds = dir!!.listFiles { f -> f.isDirectory }?.sortedBy { it.name } ?: emptyList()
        // The property is set (CI, or a local run pointing at a corpus), so a dir with no build dirs, or build
        // dirs that hold no classes*.dex, is a layout or fetcher regression that must fail here rather than skip:
        // the point of the gate is to notice when there is nothing to check.
        assertTrue("the webview-dex dir is set but holds no build dirs", builds.isNotEmpty())

        val failures = mutableListOf<String>()
        var read = 0
        for (build in builds) {
            val dexes = build.listFiles { f -> f.isFile && DEX_NAME.matches(f.name) }?.sortedBy { it.name } ?: emptyList()
            if (dexes.isEmpty()) continue
            read++
            val bytes = dexes.map { it.readBytes() }
            val started = System.nanoTime()
            val classes = bytes.flatMap { DexReader(it).classes() }
            val result = CommandLineLocator.locate(classes)
            val ms = (System.nanoTime() - started) / 1_000_000.0
            val major = build.name.substringBefore('.').toIntOrNull()
            val r = result.resolved
            val eraOk = r != null && major != null && r.era == expectedEra(major)
            // The patch reaches CommandLine through SupportLibReflectionUtil (the one chromium class WebView's
            // filtering classloader exposes). R8 must keep it kept; its disappearance would break the loader route.
            val hasSupportLib = classes.any { it.name == SUPPORT_LIB }
            println("CORPUS ${build.name}: ${r?.let { "${it.className} ${it.era} append=${it.appendMethod} get=${it.getSwitchValueMethod}" } ?: "none(${result.reason})"} supportLib=$hasSupportLib scan=%.0fms".format(ms))
            when {
                r == null -> failures += "${build.name}: CommandLine ${result.reason}"
                major != null && !eraOk -> failures += "${build.name}: era ${r.era} != ${expectedEra(major)} for major $major"
            }
            if (!hasSupportLib) failures += "${build.name}: $SUPPORT_LIB missing from dex"
        }
        assertTrue("the webview-dex dir is set but no <build>/classes*.dex set was read", read > 0)
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun corpusDexAreValidApkExtractsWhenPresent() {
        // Sanity: when an APK corpus is pointed at instead, the same locate works straight from the APKs.
        val apkDir = System.getProperty("nativewebapis.webview-apks")?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }
        assumeTrue("set -Dnativewebapis.webview-apks=<dir> of <build>/wv.apk to run the APK matrix", apkDir != null)
        val builds = apkDir!!.listFiles { f -> f.isDirectory }?.sortedBy { it.name } ?: emptyList()
        val failures = mutableListOf<String>()
        for (build in builds) {
            val apk = File(build, "wv.apk").takeIf { it.isFile } ?: continue
            val classes = ArrayList<ClassModel>()
            ZipFile(apk).use { zip ->
                for (entry in zip.entries()) {
                    if (!entry.isDirectory && DEX_NAME.matches(entry.name)) {
                        classes += DexReader(zip.getInputStream(entry).use { it.readBytes() }).classes()
                    }
                }
            }
            val r = CommandLineLocator.locate(classes).resolved
            if (r == null) failures += "${build.name}: CommandLine not resolved" else assertNotNull(r.className)
            if (classes.none { it.name == SUPPORT_LIB }) failures += "${build.name}: $SUPPORT_LIB missing from dex"
        }
        assertEquals(emptyList<String>(), failures)
    }

    private fun expectedEra(major: Int): CommandLineEra = when {
        major <= 133 -> CommandLineEra.A
        major <= 135 -> CommandLineEra.B
        else -> CommandLineEra.C
    }

    private companion object {
        val DEX_NAME = Regex("""classes\d*\.dex""")

        /** The loader-boundary class the patch reaches CommandLine through; R8 keeps it, so it must stay present. */
        const val SUPPORT_LIB = "org.chromium.support_lib_glue.SupportLibReflectionUtil"
    }
}

/**
 * A minimal DEX writer for tests: emits a dex whose header, string/type/proto/field/method id tables and
 * `class_def`/`class_data` the production [DexReader] parses. Checksums, the map, debug info and code are not
 * written — [DexReader] ignores them — so this stays small. Enough to build the exact class shapes the locate
 * decides on, with no WebView binary in git.
 */
private object DexWriter {

    data class Fld(val name: String, val type: String, val static: Boolean, val final: Boolean)
    data class Mtd(val name: String, val ret: String, val params: List<String>, val static: Boolean, val abstract: Boolean)
    data class Cls(
        val name: String,
        val superName: String,
        val abstract: Boolean,
        val fields: List<Fld>,
        val methods: List<Mtd>,
    )

    private const val ACC_PUBLIC = 0x1
    private const val ACC_STATIC = 0x8
    private const val ACC_FINAL = 0x10
    private const val ACC_ABSTRACT = 0x400

    fun dex(vararg classes: Cls): ByteArray {
        // --- pools ---
        val strings = LinkedHashMap<String, Int>()
        fun str(s: String) = strings.getOrPut(s) { strings.size }
        val types = LinkedHashMap<String, Int>() // descriptor -> type_idx
        fun type(dottedOrPrim: String): Int {
            val desc = descriptor(dottedOrPrim)
            str(desc)
            return types.getOrPut(desc) { types.size }
        }

        data class Proto(val ret: Int, val params: List<Int>)
        val protos = LinkedHashMap<Proto, Int>()
        fun proto(ret: String, params: List<String>): Int {
            val p = Proto(type(ret), params.map { type(it) })
            return protos.getOrPut(p) { protos.size }
        }

        data class FieldId(val cls: Int, val type: Int, val name: Int)
        val fieldIds = ArrayList<FieldId>()
        data class MethodId(val cls: Int, val proto: Int, val name: Int)
        val methodIds = ArrayList<MethodId>()

        // Per class: its own field/method id indices, in class_data order (static then instance / direct then virtual).
        class Built(val cls: Cls, val classTypeIdx: Int, val superTypeIdx: Int) {
            val staticFieldIdx = ArrayList<Int>()
            val instanceFieldIdx = ArrayList<Int>()
            val directMethodIdx = ArrayList<Int>()
            val virtualMethodIdx = ArrayList<Int>()
        }

        val built = classes.map { c ->
            val b = Built(c, type(c.name), type(c.superName))
            for (f in c.fields) {
                val id = fieldIds.size
                fieldIds += FieldId(type(c.name), type(f.type), str(f.name))
                if (f.static) b.staticFieldIdx += id else b.instanceFieldIdx += id
            }
            for (m in c.methods) {
                val id = methodIds.size
                methodIds += MethodId(type(c.name), proto(m.ret, m.params), str(m.name))
                // Direct = static (and would-be constructors); virtual = the rest. Both groups restart index at 0.
                if (m.static) b.directMethodIdx += id else b.virtualMethodIdx += id
            }
            b
        }

        val stringList = strings.keys.toList()
        val typeList = types.entries.sortedBy { it.value }.map { it.key } // descriptor by type_idx
        val protoList = protos.entries.sortedBy { it.value }.map { it.key }

        // --- section offsets ---
        val headerSize = 0x70
        val stringIdsOff = headerSize
        val typeIdsOff = stringIdsOff + 4 * stringList.size
        val protoIdsOff = typeIdsOff + 4 * typeList.size
        val fieldIdsOff = protoIdsOff + 12 * protoList.size
        val methodIdsOff = fieldIdsOff + 8 * fieldIds.size
        val classDefsOff = methodIdsOff + 8 * methodIds.size
        val dataOff = classDefsOff + 32 * built.size

        // --- data blob: string_data, proto type_lists, class_data; record their offsets ---
        val data = ByteArrayOutputStream()
        fun pos() = dataOff + data.size()
        val stringDataOff = IntArray(stringList.size)
        stringList.forEachIndexed { i, s ->
            stringDataOff[i] = pos()
            data.uleb(s.length)
            data.write(s.toByteArray(Charsets.US_ASCII))
            data.write(0)
        }
        val protoParamsOff = IntArray(protoList.size)
        protoList.forEachIndexed { i, p ->
            if (p.params.isEmpty()) {
                protoParamsOff[i] = 0
            } else {
                protoParamsOff[i] = pos()
                data.u32(p.params.size)
                p.params.forEach { data.u16(it) }
            }
        }
        val classDataOff = IntArray(built.size)
        built.forEachIndexed { i, b ->
            classDataOff[i] = pos()
            data.uleb(b.staticFieldIdx.size)
            data.uleb(b.instanceFieldIdx.size)
            data.uleb(b.directMethodIdx.size)
            data.uleb(b.virtualMethodIdx.size)
            fun fields(ids: List<Int>, flagsFor: (Int) -> Int) {
                var prev = 0
                ids.forEachIndexed { k, id ->
                    data.uleb(if (k == 0) id else id - prev)
                    data.uleb(flagsFor(id))
                    prev = id
                }
            }
            // Map a field/method id back to its access flags via the class's declared order.
            val fieldFlags = HashMap<Int, Int>()
            run {
                val statics = b.cls.fields.filter { it.static }
                val instances = b.cls.fields.filter { !it.static }
                b.staticFieldIdx.forEachIndexed { k, id -> fieldFlags[id] = fieldAccess(statics[k]) }
                b.instanceFieldIdx.forEachIndexed { k, id -> fieldFlags[id] = fieldAccess(instances[k]) }
            }
            val methodFlags = HashMap<Int, Int>()
            run {
                val directs = b.cls.methods.filter { it.static }
                val virtuals = b.cls.methods.filter { !it.static }
                b.directMethodIdx.forEachIndexed { k, id -> methodFlags[id] = methodAccess(directs[k]) }
                b.virtualMethodIdx.forEachIndexed { k, id -> methodFlags[id] = methodAccess(virtuals[k]) }
            }
            fields(b.staticFieldIdx) { fieldFlags.getValue(it) }
            fields(b.instanceFieldIdx) { fieldFlags.getValue(it) }
            fun methods(ids: List<Int>) {
                var prev = 0
                ids.forEachIndexed { k, id ->
                    data.uleb(if (k == 0) id else id - prev)
                    data.uleb(methodFlags.getValue(id))
                    data.uleb(0) // code_off
                    prev = id
                }
            }
            methods(b.directMethodIdx)
            methods(b.virtualMethodIdx)
        }

        val dataBytes = data.toByteArray()
        val total = dataOff + dataBytes.size
        val out = ByteArray(total)

        // header
        "dex\n039\u0000".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        out.u32(0x38, stringList.size)
        out.u32(0x3c, stringIdsOff)
        out.u32(0x40, typeList.size)
        out.u32(0x44, typeIdsOff)
        out.u32(0x48, protoList.size)
        out.u32(0x4c, protoIdsOff)
        out.u32(0x50, fieldIds.size)
        out.u32(0x54, fieldIdsOff)
        out.u32(0x58, methodIds.size)
        out.u32(0x5c, methodIdsOff)
        out.u32(0x60, built.size)
        out.u32(0x64, classDefsOff)

        // string_ids
        stringDataOff.forEachIndexed { i, off -> out.u32(stringIdsOff + i * 4, off) }
        // type_ids
        typeList.forEachIndexed { i, desc -> out.u32(typeIdsOff + i * 4, strings.getValue(desc)) }
        // proto_ids
        protoList.forEachIndexed { i, p ->
            val o = protoIdsOff + i * 12
            out.u32(o, 0) // shorty_idx (unread)
            out.u32(o + 4, p.ret)
            out.u32(o + 8, protoParamsOff[i])
        }
        // field_ids
        fieldIds.forEachIndexed { i, f ->
            val o = fieldIdsOff + i * 8
            out.u16(o, f.cls)
            out.u16(o + 2, f.type)
            out.u32(o + 4, f.name)
        }
        // method_ids
        methodIds.forEachIndexed { i, m ->
            val o = methodIdsOff + i * 8
            out.u16(o, m.cls)
            out.u16(o + 2, m.proto)
            out.u32(o + 4, m.name)
        }
        // class_defs
        built.forEachIndexed { i, b ->
            val o = classDefsOff + i * 32
            out.u32(o, b.classTypeIdx)
            out.u32(o + 4, ACC_PUBLIC or (if (b.cls.abstract) ACC_ABSTRACT else 0))
            out.u32(o + 8, b.superTypeIdx)
            out.u32(o + 12, 0) // interfaces_off
            out.u32(o + 16, -1) // source_file_idx = NO_INDEX
            out.u32(o + 20, 0) // annotations_off
            out.u32(o + 24, classDataOff[i])
            out.u32(o + 28, 0) // static_values_off
        }
        dataBytes.copyInto(out, dataOff)
        return out
    }

    private fun fieldAccess(f: Fld) = ACC_PUBLIC or (if (f.static) ACC_STATIC else 0) or (if (f.final) ACC_FINAL else 0)
    private fun methodAccess(m: Mtd) = ACC_PUBLIC or (if (m.static) ACC_STATIC else 0) or (if (m.abstract) ACC_ABSTRACT else 0)

    private fun descriptor(name: String): String = when (name) {
        "void" -> "V"
        "boolean" -> "Z"
        "byte" -> "B"
        "short" -> "S"
        "char" -> "C"
        "int" -> "I"
        "long" -> "J"
        "float" -> "F"
        "double" -> "D"
        else -> "L" + name.replace('.', '/') + ";"
    }

    private fun ByteArray.u16(off: Int, v: Int) {
        this[off] = (v and 0xFF).toByte()
        this[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun ByteArray.u32(off: Int, v: Int) {
        this[off] = (v and 0xFF).toByte()
        this[off + 1] = ((v ushr 8) and 0xFF).toByte()
        this[off + 2] = ((v ushr 16) and 0xFF).toByte()
        this[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun ByteArrayOutputStream.u16(v: Int) {
        write(v and 0xFF)
        write((v ushr 8) and 0xFF)
    }

    private fun ByteArrayOutputStream.u32(v: Int) {
        write(v and 0xFF)
        write((v ushr 8) and 0xFF)
        write((v ushr 16) and 0xFF)
        write((v ushr 24) and 0xFF)
    }

    private fun ByteArrayOutputStream.uleb(value: Int) {
        var v = value
        while (true) {
            val b = v and 0x7f
            v = v ushr 7
            if (v == 0) {
                write(b)
                break
            }
            write(b or 0x80)
        }
    }
}
