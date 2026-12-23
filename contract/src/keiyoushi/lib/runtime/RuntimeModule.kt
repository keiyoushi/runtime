package keiyoushi.lib.runtime

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * A module of the Keiyoushi Runtime extension, needed at API level [api] or higher. Declare it with
 * `keiyoushiRuntime { requires("<module>", api = N) }` and use the generated `RuntimeModules.<module>`.
 */
class RuntimeModule(val name: String, val api: Int) {
    /** The runtime registration this module last resolved against, with its contracts' methods */
    private class Resolved(val registration: Map<*, *>, val entry: Any) {
        val methods = ConcurrentHashMap<Class<*>, Map<Method, Method>>()
    }

    @Volatile
    private var resolved: Resolved? = null
    private val proxies = ConcurrentHashMap<Class<*>, Any>()

    /**
     * [T], implemented by the runtime. Calls go to the newest runtime loaded in this process, so the
     * result can be kept. Exceptions from the runtime reach the caller unwrapped.
     *
     * @throws IOException when the runtime is missing, too old, or no longer serves
     *   [api]: here, or on a later call if the runtime changes. Its message names what to do; the
     *   app's error screen shows it verbatim.
     */
    inline fun <reified T : RuntimeContract> bind(): T = bind(T::class.java)

    fun <T : RuntimeContract> bind(contract: Class<T>): T {
        require(contract.isInterface) { "${contract.name} must be an interface" }
        resolve().methodsFor(contract)
        return contract.cast(proxies.getOrPut(contract) { newProxy(contract) })!!
    }

    /**
     * The error for a [feature] of this module that the installed runtime doesn't know yet, such
     * as a catalog entry a contract function reported back as unknown. Its message names what to
     * do; the app's error screen shows it verbatim.
     */
    fun needsUpdate(feature: String): IOException {
        val installed = Registration.current()?.get(Registration.VERSION_NAME) ?: "none"
        return IOException("Update Keiyoushi Runtime (installed $installed; this source needs $name: $feature).")
    }

    /**
     * Suspends until the Keiyoushi Runtime is registered, or [timeoutMs] passes, then reports whether [bind] would
     * resolve this module at [api]. Mihon builds its sources in parallel at startup and the runtime extension often
     * registers after a source's init has run, so a source that needs the runtime right away can await it instead of
     * failing on a cold read. Returns true once [bind] would resolve, false otherwise (the caller can then [bind] to
     * get the precise reason). Only one runtime version is installed, so this waits for a registration to appear, not
     * for a newer one to replace a too-old one: once something is registered it answers at once.
     *
     * Base [timeoutMs] on the time left since the process started, e.g.
     * `BUDGET - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())`, so the wait is bounded from
     * when the app launched rather than from this call; a zero or negative value returns the current answer without
     * waiting, so a source created long after startup never stalls.
     */
    suspend fun awaitRuntime(timeoutMs: Long): Boolean {
        withTimeoutOrNull(timeoutMs) {
            while (Registration.current() == null) delay(AWAIT_POLL_MS)
        }
        return isAvailable()
    }

    // Whether the runtime is registered AND serves this module now. The cheap null check is the common
    // not-registered-yet case; once something is registered the full resolve reports whether bind would work (it
    // still fails for a too-old runtime). awaitRuntime waits only for the null check to clear, then returns this, so
    // a too-old runtime answers at once instead of waiting out the timeout for a newer one that will not come.
    private fun isAvailable(): Boolean {
        Registration.current() ?: return false
        return try {
            resolve()
            true
        } catch (e: IOException) {
            false
        }
    }

    private fun newProxy(contract: Class<*>): Any {
        val handler = InvocationHandler { proxy, method, args ->
            when {
                method.declaringClass == Any::class.java -> when (method.name) {
                    "equals" -> proxy === args?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    else -> "$this as ${contract.simpleName}"
                }
                else -> {
                    val resolved = resolve()
                    val target = resolved.methodsFor(contract).getValue(method)
                    try {
                        target.invoke(resolved.entry, *args.orEmpty())
                    } catch (e: InvocationTargetException) {
                        throw e.cause ?: e
                    }
                }
            }
        }
        return Proxy.newProxyInstance(contract.classLoader, arrayOf(contract), handler)
    }

    private fun resolve(): Resolved {
        val registration = Registration.current()
            ?: throw IOException("Keiyoushi Runtime isn't installed or didn't load. Install it from https://keiyoushi.github.io/runtime")
        resolved?.takeIf { it.registration === registration }?.let { return it }

        val served = registration.module(Registration.APIS) as? Int
        val entry = registration.module(Registration.ENTRIES)
        if (served == null || served < api || entry == null) {
            throw IOException(
                "Update Keiyoushi Runtime (installed ${registration.versionName}; this source needs $name $api).",
            )
        }
        val minApi = registration.module(Registration.MIN_APIS) as? Int ?: 1
        if (api < minApi) {
            throw IOException(
                "Update this extension: Keiyoushi Runtime ${registration.versionName} no longer serves $name $api.",
            )
        }
        return Resolved(registration, entry).also { resolved = it }
    }

    private fun Map<*, *>.module(key: String): Any? = (get(key) as? Map<*, *>)?.get(name)

    private val Map<*, *>.versionName get() = get(Registration.VERSION_NAME)

    /**
     * Each of [contract]'s methods with the entry's method of the same name, parameter types and
     * return type. Shared types are the same classes on both sides, so a type bundled in the
     * extension never matches.
     */
    private fun Resolved.methodsFor(contract: Class<*>): Map<Method, Method> = methods.getOrPut(contract) {
        // Static methods are Kotlin's default-argument helpers; they call the abstract method
        contract.methods.filterNot { Modifier.isStatic(it.modifiers) }.associateWith { method ->
            val where = "${contract.name}.${method.name}"
            check(!method.isDefault) { "$where: runtime contracts hold only abstract functions" }
            // A proxy wraps checked exceptions its method doesn't declare
            check(method.exceptionTypes.any { it.isAssignableFrom(Exception::class.java) }) {
                "$where: annotate runtime contract functions with @Throws(Exception::class)"
            }
            // Not getMethod: an override can add a bridge with a narrower return type
            val target = entry.javaClass.methods.firstOrNull {
                it.name == method.name &&
                    it.returnType == method.returnType &&
                    it.parameterTypes.contentEquals(method.parameterTypes)
            }
            if (target == null) {
                val types = method.parameterTypes + method.returnType
                val bundled = types.firstOrNull { it.classLoader === contract.classLoader && it.classLoader !== entry.javaClass.classLoader }
                check(bundled == null) {
                    "$where uses ${bundled!!.name}, which each extension bundles separately; use a type the app loads"
                }
                throw IOException(
                    "Keiyoushi Runtime ${registration.versionName} doesn't match this extension. Update both.",
                )
            }
            target.apply { isAccessible = true }
        }
    }

    override fun toString(): String = "RuntimeModule($name, api = $api)"

    companion object {
        private const val AWAIT_POLL_MS = 25L
    }
}
