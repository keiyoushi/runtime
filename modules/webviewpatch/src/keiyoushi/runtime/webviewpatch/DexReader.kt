package keiyoushi.runtime.webviewpatch

/**
 * Minimal pure-Kotlin reader for a single Android DEX file, enough to build a [ClassModel] per class: the
 * header, the string/type/proto/field/method id tables, and each `class_def`'s `class_data` (encoded fields and
 * methods). No Android APIs and no third-party dependency, so the same code runs on device (over a WebView APK's
 * `classes*.dex`) and on the JVM (over real or synthetic dex), which is what the [CommandLineLocator] is tested
 * against.
 *
 * Only the tables the locate needs are parsed; code, debug info, annotations, maps and the adler32/sha1 integrity
 * fields are ignored (the APK the bytes come from is already the installed, verified WebView). The layout is
 * identical across dex versions 035-041 — the format only added opcodes and side tables the locate never reads —
 * so both the `038` (<= 146) and `039` (147+) builds in the corpus parse the same way.
 *
 * Fail-fast and bounded: the magic, version and every header count/offset are validated against the buffer before
 * anything is allocated or looped on, and every table index is checked against its table size, so a truncated,
 * corrupt or hostile dex (an OEM/repacked WebView is in scope) throws a plain [IllegalArgumentException] in O(1)
 * extra work rather than allocating huge, looping long, or raising `OutOfMemoryError`. The caller ([NativeWebApis])
 * runs the scan inside a `runCatching`, so a malformed APK dex becomes an `unsupported` status, never a crash.
 */
internal class DexReader(private val b: ByteArray) {

    init {
        // Full magic + version + minimum header size, before any header field is read. `dex\n0NN\0`, versions
        // 035-041 (the only forms shipped in an APK; cdex/vdex live in the ART cache and never reach here).
        require(b.size >= HEADER_SIZE) { "dex too small: ${b.size}" }
        require(
            b[0].toInt() == 'd'.code && b[1].toInt() == 'e'.code && b[2].toInt() == 'x'.code &&
                b[3].toInt() == '\n'.code && b[7].toInt() == 0,
        ) { "not a dex" }
        val version = (0..2).fold(0) { acc, i ->
            val d = b[4 + i].toInt() - '0'.code
            require(d in 0..9) { "bad dex version" }
            acc * 10 + d
        }
        require(version in 35..41) { "unsupported dex version: $version" }
    }

    // Header id-table sizes and offsets (all little-endian uints), identical in every dex version. Each table is
    // validated to lie fully inside the buffer; the sizes then bound every index read against them.
    private val stringIdsSize = u32(0x38)
    private val stringIdsOff = u32(0x3c)
    private val typeIdsSize = u32(0x40)
    private val typeIdsOff = u32(0x44)
    private val protoIdsSize = u32(0x48)
    private val protoIdsOff = u32(0x4c)
    private val fieldIdsSize = u32(0x50)
    private val fieldIdsOff = u32(0x54)
    private val methodIdsSize = u32(0x58)
    private val methodIdsOff = u32(0x5c)
    private val classDefsSize = u32(0x60)
    private val classDefsOff = u32(0x64)

    // type_idx -> dotted type name, resolved on demand (the same type is named by many fields/methods).
    private val typeNameCache = HashMap<Int, String>()

    private fun u16(o: Int): Int = b.readUShortLittleEndian(o)
    private fun u32(o: Int): Int = b.readUIntLittleEndian(o).toInt()

    /** The MUTF-8 string at string-id [idx] (read to the NUL; a real NUL char is 0xC0 0x80 in MUTF-8). */
    private fun string(idx: Int): String {
        require(idx in 0 until stringIdsSize) { "string idx out of range: $idx" }
        var o = u32(stringIdsOff + idx * 4)
        require(o in 0 until b.size) { "string offset out of range: $o" }
        o = skipUleb(o) // utf16_size, unused
        var end = o
        while (end < b.size && b[end].toInt() != 0) end++
        require(end < b.size) { "unterminated string at $o" }
        return String(b, o, end - o, Charsets.UTF_8)
    }

    /** The dotted name of type-id [idx] (`Ljava/util/HashMap;` -> `java.util.HashMap`, `I` -> `int`). */
    private fun typeName(idx: Int): String = typeNameCache.getOrPut(idx) {
        require(idx in 0 until typeIdsSize) { "type idx out of range: $idx" }
        descriptorToName(string(u32(typeIdsOff + idx * 4)))
    }

    private fun fieldType(fieldIdx: Int): String {
        require(fieldIdx in 0 until fieldIdsSize) { "field idx out of range: $fieldIdx" }
        return typeName(u16(fieldIdsOff + fieldIdx * 8 + 2))
    }

    private fun fieldName(fieldIdx: Int): String {
        require(fieldIdx in 0 until fieldIdsSize) { "field idx out of range: $fieldIdx" }
        return string(u32(fieldIdsOff + fieldIdx * 8 + 4))
    }

    private fun methodName(methodIdx: Int): String {
        require(methodIdx in 0 until methodIdsSize) { "method idx out of range: $methodIdx" }
        return string(u32(methodIdsOff + methodIdx * 8 + 4))
    }

    private fun methodReturn(methodIdx: Int): String {
        require(methodIdx in 0 until methodIdsSize) { "method idx out of range: $methodIdx" }
        val protoIdx = u16(methodIdsOff + methodIdx * 8 + 2)
        require(protoIdx in 0 until protoIdsSize) { "proto idx out of range: $protoIdx" }
        return typeName(u32(protoIdsOff + protoIdx * 12 + 4))
    }

    private fun methodParams(methodIdx: Int): List<String> {
        require(methodIdx in 0 until methodIdsSize) { "method idx out of range: $methodIdx" }
        val protoIdx = u16(methodIdsOff + methodIdx * 8 + 2)
        require(protoIdx in 0 until protoIdsSize) { "proto idx out of range: $protoIdx" }
        val paramsOff = u32(protoIdsOff + protoIdx * 12 + 8)
        if (paramsOff == 0) return emptyList()
        require(paramsOff in 0 until b.size) { "type_list offset out of range: $paramsOff" }
        val size = u32(paramsOff)
        require(size >= 0 && paramsOff.toLong() + 4 + size.toLong() * 2 <= b.size) { "type_list runs past dex: $size" }
        return (0 until size).map { typeName(u16(paramsOff + 4 + it * 2)) }
    }

    /** Every class defined in this dex, as a [ClassModel]. */
    fun classes(): List<ClassModel> {
        // Each id table must lie fully inside the buffer before any index into it is trusted; this also bounds the
        // class_defs count, so the capacity below cannot trigger an OutOfMemoryError on a corrupt size.
        checkTable(stringIdsOff, stringIdsSize, 4, "string_ids")
        checkTable(typeIdsOff, typeIdsSize, 4, "type_ids")
        checkTable(protoIdsOff, protoIdsSize, 12, "proto_ids")
        checkTable(fieldIdsOff, fieldIdsSize, 8, "field_ids")
        checkTable(methodIdsOff, methodIdsSize, 8, "method_ids")
        checkTable(classDefsOff, classDefsSize, 32, "class_defs")

        val out = ArrayList<ClassModel>(classDefsSize)
        for (i in 0 until classDefsSize) {
            val o = classDefsOff + i * 32
            val classIdx = u32(o)
            val access = u32(o + 4)
            val superIdx = u32(o + 8)
            val classDataOff = u32(o + 24)

            val name = typeName(classIdx)
            val superName = if (superIdx == NO_INDEX) null else typeName(superIdx)
            val isAbstract = access and ACC_ABSTRACT != 0

            val fields = ArrayList<FieldModel>()
            val methods = ArrayList<MethodModel>()
            if (classDataOff != 0) {
                require(classDataOff in 1 until b.size) { "class_data offset out of range: $classDataOff" }
                parseClassData(classDataOff, fields, methods)
            }

            out += DexClassModel(name, superName, isAbstract, fields, methods)
        }
        return out
    }

    /** Require the id table at [off] of [size] entries of [stride] bytes to lie fully inside the buffer. */
    private fun checkTable(off: Int, size: Int, stride: Int, name: String) {
        require(off >= 0 && size >= 0) { "$name header negative (off=$off size=$size)" }
        require(off.toLong() + size.toLong() * stride <= b.size) { "$name runs past dex (off=$off size=$size)" }
    }

    private fun parseClassData(off: Int, fields: MutableList<FieldModel>, methods: MutableList<MethodModel>) {
        cursor = off
        val staticFields = uleb()
        val instanceFields = uleb()
        val directMethods = uleb()
        val virtualMethods = uleb()
        // An encoded field is >= 2 bytes and an encoded method >= 3, so the counts cannot exceed the bytes left;
        // reject before looping so a corrupt count is O(1), not a multi-million-iteration scan off the end.
        require(staticFields >= 0 && instanceFields >= 0 && directMethods >= 0 && virtualMethods >= 0) {
            "negative class_data count"
        }
        require(
            staticFields.toLong() + instanceFields + directMethods + virtualMethods <= b.size - cursor,
        ) { "class_data counts exceed dex" }

        repeat(2) { group ->
            var fieldIdx = 0
            val count = if (group == 0) staticFields else instanceFields
            repeat(count) {
                fieldIdx += uleb()
                val access = uleb()
                fields += FieldModel(
                    name = fieldName(fieldIdx),
                    type = fieldType(fieldIdx),
                    isStatic = access and ACC_STATIC != 0,
                    isFinal = access and ACC_FINAL != 0,
                )
            }
        }
        repeat(2) { group ->
            var methodIdx = 0
            val count = if (group == 0) directMethods else virtualMethods
            repeat(count) {
                methodIdx += uleb()
                val access = uleb()
                uleb() // code_off, unused
                methods += MethodModel(
                    name = methodName(methodIdx),
                    returnType = methodReturn(methodIdx),
                    params = methodParams(methodIdx),
                    isStatic = access and ACC_STATIC != 0,
                    isAbstract = access and ACC_ABSTRACT != 0,
                )
            }
        }
    }

    // The sequential cursor for a single class_data parse; LEB128 fields are stored back-to-back, so one moving
    // position is read-once and never seeks. Set at the start of [parseClassData].
    private var cursor = 0

    private fun uleb(): Int {
        var result = 0
        var shift = 0
        while (true) {
            require(cursor < b.size) { "uleb128 past end of dex" }
            require(shift < 32) { "uleb128 overflows 32 bits" }
            val x = b[cursor].toInt() and 0xFF
            cursor++
            result = result or ((x and 0x7f) shl shift)
            if (x < 0x80) break
            shift += 7
        }
        return result
    }

    /** Skip one uleb128 starting at [o], returning the offset after it (for the one-off string-length prefix). */
    private fun skipUleb(o: Int): Int {
        var i = o
        while (i < b.size && b[i].toInt() and 0x80 != 0) i++
        require(i < b.size) { "uleb128 past end of dex" }
        return i + 1
    }

    private companion object {
        const val HEADER_SIZE = 0x70
        const val NO_INDEX = -1 // 0xffffffff, as read into an Int
        const val ACC_STATIC = 0x0008
        const val ACC_FINAL = 0x0010
        const val ACC_ABSTRACT = 0x0400
    }
}

/** A [ClassModel] parsed from a dex `class_def`. */
private class DexClassModel(
    override val name: String,
    override val superName: String?,
    override val isAbstract: Boolean,
    override val fields: List<FieldModel>,
    override val methods: List<MethodModel>,
) : ClassModel

/** `Ljava/util/HashMap;` -> `java.util.HashMap`, `I` -> `int`, `[I` -> `int[]`; the dotted form `Class.getName()` uses for non-arrays. */
internal fun descriptorToName(descriptor: String): String {
    var d = descriptor
    var suffix = ""
    while (d.startsWith('[')) {
        d = d.substring(1)
        suffix += "[]"
    }
    val base = if (d.startsWith('L')) {
        d.substring(1, d.length - 1).replace('/', '.')
    } else {
        when (d) {
            "V" -> "void"
            "Z" -> "boolean"
            "B" -> "byte"
            "S" -> "short"
            "C" -> "char"
            "I" -> "int"
            "J" -> "long"
            "F" -> "float"
            "D" -> "double"
            else -> d
        }
    }
    return base + suffix
}
