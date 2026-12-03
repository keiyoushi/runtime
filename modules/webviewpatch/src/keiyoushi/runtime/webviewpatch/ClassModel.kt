package keiyoushi.runtime.webviewpatch

/**
 * The slice of a class the [CommandLineLocator] reads: its name, superclass, whether it is abstract, and its
 * DECLARED (not inherited) fields and methods. Two implementations produce it from the same shape, so the locate
 * logic is written once and runs on both:
 *  - [DexClassModel] — parsed from a WebView APK's `classes*.dex` with no Android APIs, used for the dex scan on
 *    device and, over real dex files, by the JVM tests;
 *  - a reflection-backed model (`java.lang.Class`) for the device-side final confirm.
 *
 * Type names are the dotted form `java.lang.Class.getName()` returns: `"java.util.HashMap"`, `"int"`, `"void"`,
 * `"boolean"`, `"java.lang.String"`. So a dex descriptor and a reflected type compare equal without a per-side
 * special case.
 */
internal interface ClassModel {
    /** Dotted class name, e.g. `"org.chromium.base.CommandLine"` or the R8-minified `"WV.xe"`. */
    val name: String

    /** Dotted superclass name, or null for `java.lang.Object`-less entries. */
    val superName: String?

    val isAbstract: Boolean

    /** Fields declared on this class (not inherited). */
    val fields: List<FieldModel>

    /** Methods declared on this class (not inherited); includes abstract ones. */
    val methods: List<MethodModel>
}

/** A declared field: its [name], dotted [type], and the two modifiers the locate reads. */
internal data class FieldModel(
    val name: String,
    val type: String,
    val isStatic: Boolean,
    val isFinal: Boolean,
)

/** A declared method: its [name], dotted [returnType] and [params], and the two modifiers the locate reads. */
internal data class MethodModel(
    val name: String,
    val returnType: String,
    val params: List<String>,
    val isStatic: Boolean,
    val isAbstract: Boolean,
)

internal object JavaType {
    const val STRING = "java.lang.String"
    const val VOID = "void"
    const val BOOLEAN = "boolean"
    const val INT = "int"
    const val HASH_MAP = "java.util.HashMap"
    const val ARRAY_LIST = "java.util.ArrayList"
    const val ATOMIC_REFERENCE = "java.util.concurrent.atomic.AtomicReference"
}
