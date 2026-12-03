package keiyoushi.runtime.webviewpatch

/**
 * Finds Chromium's `org.chromium.base.CommandLine` class in a production WebView by its STRUCTURE rather than its
 * name. R8 renames the class below WebView 148 (to e.g. `WV.xe`), and the obfuscated name differs between ABI
 * variants of one version, so a name lookup or a per-version table can't reach it; its shape is stable across
 * every build (90-158, both ABIs, standalone/Trichrome/Monochrome).
 *
 * The locate runs over [ClassModel]s — the dex scan feeds it every class of the WebView APK, and the JVM tests
 * feed it the same from real dex — and returns the one class that matches, or a reason. It is self-contained: no
 * reflection, no Android, no I/O. [NativeWebApis] uses only the returned [ResolvedCommandLine.className] and
 * [ResolvedCommandLine.era], then re-resolves the members by signature through reflection for the final confirm.
 *
 * Three source shapes exist (CommandLine.java history); all three forward to the native command line after
 * WebView's startup switch, so the enable-blink-features append reaches every renderer either way:
 *  - **[CommandLineEra.A]** (<= WebView 133): an ABSTRACT base holding the singleton in a static `AtomicReference`,
 *    with a Java subclass (the data-bearing one: HashMap/ArrayList/int fields) and a native subclass. The append
 *    and getter are abstract on the base; invoking them on the instance dispatches to the subclass.
 *  - **[CommandLineEra.B]** (134-135): one concrete class with a NON-final static field of its own type.
 *  - **[CommandLineEra.C]** (136+): the same, with a FINAL static field of its own type (the 148+ shape).
 *
 * Verified against the full corpus: every build yields exactly one confirmed class, the right one, with the era
 * matching the major (A <= 133, B 134-135, C >= 136).
 */
internal enum class CommandLineEra { A, B, C }

/**
 * The located `CommandLine` class and the member names resolved on it. [NativeWebApis] consumes [className] and
 * [era]; the resolved member names ([singletonField], [appendMethod], [getSwitchValueMethod], [hasSwitchMethod])
 * are what makes "exactly one class, all members resolvable" assertable from the dex alone in the JVM tests.
 *
 * - [singletonField]: era B/C the static field of the class's own type; era A the static `AtomicReference` field.
 * - [appendMethod]: the one non-static `void(String, String)` (`appendSwitchWithValue`).
 * - [getSwitchValueMethod]: the one non-static `String(String)` (`getSwitchValue`).
 * - [hasSwitchMethod]: the one non-static `boolean(String)` (`hasSwitch`), or null when absent/ambiguous (optional).
 */
internal data class ResolvedCommandLine(
    val className: String,
    val era: CommandLineEra,
    val singletonField: String,
    val appendMethod: String,
    val getSwitchValueMethod: String,
    val hasSwitchMethod: String?,
)

/** Either the one confirmed [ResolvedCommandLine], or a [reason] when zero or more than one class confirmed. */
internal class CommandLineLocateResult private constructor(
    val resolved: ResolvedCommandLine?,
    val reason: String?,
) {
    companion object {
        fun found(r: ResolvedCommandLine) = CommandLineLocateResult(r, null)
        fun notFound(reason: String) = CommandLineLocateResult(null, reason)
    }
}

internal object CommandLineLocator {

    /**
     * Locates the `CommandLine` class among [classes] (every declared class of the WebView APK). Pass 1 picks
     * structural candidates from field shapes alone; pass 2 confirms each by its method signatures and singleton
     * shape. Exactly one confirmed candidate is the result; zero or more than one is a fail-safe no-match — the
     * caller then appends nothing.
     */
    fun locate(classes: Collection<ClassModel>): CommandLineLocateResult {
        val subclassesWithData = classes
            .filter { it.superName != null && it.hasDataFields() }
            .mapTo(HashSet()) { it.superName }

        val confirmed = classes.mapNotNull { confirm(it, subclassesWithData) }
        return when (confirmed.size) {
            1 -> CommandLineLocateResult.found(confirmed.single())
            0 -> CommandLineLocateResult.notFound("commandline-not-found")
            else -> CommandLineLocateResult.notFound("commandline-ambiguous:${confirmed.size}")
        }
    }

    /**
     * Confirms [c] as `CommandLine`, or null. The era is fixed by the singleton shape: an own-type static field
     * (B/C, era by its finality) or an abstract class with a static `AtomicReference` whose subclass carries the
     * data fields ([subclassSupers] names every class that is some data-bearing class's superclass). Every era
     * also needs exactly one non-static `void(String,String)` and one non-static `String(String)`; a build that
     * passes pass 1 on fields but lacks that unique method pair (e.g. a payments class) is rejected here.
     */
    private fun confirm(c: ClassModel, subclassSupers: Set<String?>): ResolvedCommandLine? {
        val append = c.methods.singleOrNull {
            !it.isStatic && it.returnType == JavaType.VOID && it.params == listOf(JavaType.STRING, JavaType.STRING)
        } ?: return null
        val get = c.methods.singleOrNull {
            !it.isStatic && it.returnType == JavaType.STRING && it.params == listOf(JavaType.STRING)
        } ?: return null
        val has = c.methods.singleOrNull {
            !it.isStatic && it.returnType == JavaType.BOOLEAN && it.params == listOf(JavaType.STRING)
        }

        val ownTypeStatic = c.fields.singleOrNull { it.isStatic && it.type == c.name }
        val atomicRefStatic = c.fields.singleOrNull { it.isStatic && it.type == JavaType.ATOMIC_REFERENCE }

        val singleton: FieldModel
        val era: CommandLineEra
        when {
            // B/C: the one static field of the class's own type holds the singleton (final => C, non-final => B),
            // and the class carries the data fields. The data-field condition rules out a class that only shares
            // the own-type-static + method-pair shape (e.g. org.chromium.ui.base.Clipboard in 147).
            ownTypeStatic != null && c.hasDataFields() -> {
                singleton = ownTypeStatic
                era = if (ownTypeStatic.isFinal) CommandLineEra.C else CommandLineEra.B
            }
            // A: an abstract base with the one static AtomicReference, and a data-bearing subclass to tell it from
            // any other abstract holder of an AtomicReference.
            c.isAbstract && atomicRefStatic != null && c.name in subclassSupers -> {
                singleton = atomicRefStatic
                era = CommandLineEra.A
            }
            else -> return null
        }

        return ResolvedCommandLine(
            className = c.name,
            era = era,
            singletonField = singleton.name,
            appendMethod = append.name,
            getSwitchValueMethod = get.name,
            hasSwitchMethod = has?.name,
        )
    }

    /** The data fields the Java/concrete CommandLine carries: a HashMap, an ArrayList and an int, all instance. */
    private fun ClassModel.hasDataFields(): Boolean {
        val instanceTypes = fields.filter { !it.isStatic }.mapTo(HashSet()) { it.type }
        return JavaType.HASH_MAP in instanceTypes && JavaType.ARRAY_LIST in instanceTypes && JavaType.INT in instanceTypes
    }
}
