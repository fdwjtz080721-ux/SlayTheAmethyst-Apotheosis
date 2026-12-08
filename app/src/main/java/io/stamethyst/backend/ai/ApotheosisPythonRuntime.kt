package io.stamethyst.backend.ai

/**
 * Thin JNI entry point for the embedded Apotheosis CPython runtime.
 *
 * Loading is intentionally lazy: ordinary launcher builds that do not bundle
 * the optional Python runtime do not try to load this native library.
 */
internal object ApotheosisPythonRuntime {
    @Volatile
    private var loaded = false

    @JvmStatic
    fun loadAndGetVersion(): String {
        if (!loaded) {
            synchronized(this) {
                if (!loaded) {
                    System.loadLibrary("apotheosis_python")
                    loaded = true
                }
            }
        }
        return nativeVersion()
    }

    @JvmStatic
    private external fun nativeVersion(): String
}
