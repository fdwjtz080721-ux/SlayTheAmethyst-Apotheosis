package io.stamethyst.backend.ai

import android.content.Context
import android.system.Os
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Embedded CPython runtime smoke test.
 *
 * The standard library is extracted to app-private storage because CPython
 * needs filesystem paths for its module search path and extension modules.
 */
internal object ApotheosisPythonRuntime {
    @Volatile
    private var loaded = false

    @Synchronized
    fun smokeTest(context: Context): String {
        val appContext = context.applicationContext
        val pythonHome = preparePythonHome(appContext)
        if (!loaded) {
            System.loadLibrary("apotheosis_python")
            loaded = true
        }
        return nativeSmokeTest(pythonHome.absolutePath)
    }

    private fun preparePythonHome(context: Context): File {
        val pythonHome = File(context.filesDir, "apotheosis-python")
        val stdlibMarker = File(pythonHome, "lib/python3.14/os.py")
        val readyMarker = File(pythonHome, ".runtime-ready")
        val runtimeLayoutVersion = "cpython-3.14-apotheosis-ai-v1"
        if (!stdlibMarker.isFile || !readyMarker.isFile || readyMarker.readText() != runtimeLayoutVersion) {
            if (pythonHome.exists() && !pythonHome.deleteRecursively()) {
                throw IOException("Unable to clear incomplete CPython runtime at $pythonHome")
            }
            extractAssetTree(context, "apotheosis-python", pythonHome)
            if (!stdlibMarker.isFile) {
                throw IOException("CPython standard library is missing: $stdlibMarker")
            }
            File(pythonHome, "cwd").mkdirs()
            readyMarker.writeText(runtimeLayoutVersion)
        }

        val tempDir = File(context.cacheDir, "apotheosis-python-tmp")
        if (!tempDir.exists() && !tempDir.mkdirs()) {
            throw IOException("Unable to create CPython temporary directory: $tempDir")
        }
        Os.setenv("TMPDIR", tempDir.absolutePath, false)
        return pythonHome
    }

    private fun extractAssetTree(context: Context, assetPath: String, targetDir: File) {
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IOException("Unable to create CPython asset directory: $targetDir")
        }
        val children = context.assets.list(assetPath)
            ?: throw IOException("Unable to list CPython assets: $assetPath")
        for (name in children) {
            val childAsset = "$assetPath/$name"
            val childFile = File(targetDir, name)
            val input = try {
                context.assets.open(childAsset)
            } catch (_: FileNotFoundException) {
                null
            }
            if (input != null) {
                input.use { source ->
                    childFile.outputStream().use { destination ->
                        source.copyTo(destination)
                    }
                }
            } else {
                extractAssetTree(context, childAsset, childFile)
            }
        }
    }

    @JvmStatic
    private external fun nativeSmokeTest(home: String): String
}
