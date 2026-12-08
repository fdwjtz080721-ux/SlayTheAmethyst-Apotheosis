package io.stamethyst.backend.ai

import android.content.Context
import android.system.Os
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import org.json.JSONObject
import java.util.concurrent.TimeUnit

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
        val version = nativeSmokeTest(pythonHome.absolutePath)
        val childVersion = processSmokeTest(appContext, pythonHome)
        return "$version|child=$childVersion"
    }

    /**
     * Proves the interpreter can also run as a real Android child process.
     * CommunicationMod's protocol is built around Process stdin/stdout pipes;
     * this executable is packaged in nativeLibraryDir because modern Android
     * forbids execve() from the app's writable files directory.
     */
    private fun processSmokeTest(context: Context, pythonHome: File): String {
        val executable = File(context.applicationInfo.nativeLibraryDir, "libapotheosis_python_exec.so")
        if (!executable.isFile) {
            throw IOException("Packaged CPython executable is missing: $executable")
        }

        val workingDirectory = File(pythonHome, "cwd")
        if (!workingDirectory.isDirectory && !workingDirectory.mkdirs()) {
            throw IOException("Unable to create CPython working directory: $workingDirectory")
        }
        val tempDir = File(context.cacheDir, "apotheosis-python-tmp")
        if (!tempDir.exists() && !tempDir.mkdirs()) {
            throw IOException("Unable to create CPython temporary directory: $tempDir")
        }

        val smokeCode = """
            import json, os, sys, numpy as np, sts_env, sts_bridge.agent
            from sts_bridge.net import Net, model_files
            from sts_bridge.shadow import Shadow
            assert np.asarray([1, 2, 3], dtype=np.int64).sum() == 6
            assert sts_env.vocab_names(), 'sts_env native vocabularies are empty'
            assert os.path.isfile(os.path.join(sys.prefix, 'models', 'v_c10', 'agent.npz'))
            assert os.path.isfile(os.path.join(sys.prefix, 'models', 'w_p3c10', 'agent.npz'))
            model = os.path.join(sys.prefix, 'models', 'pi3c10')
            assert os.path.isfile(os.path.join(model, 'agent.npz'))
            net = Net.load(model)
            meta = json.loads(model_files(model)[0].read_text())
            shadow = Shadow(1, 20, env_base=meta['env_config'], stop='none', final_act=True, free_kill=False)
            mask = np.asarray(shadow.mask(), dtype=bool)
            logits, values = net.forward(shadow.observation(), shadow.mask())
            scores = np.asarray(logits)
            assert mask.any(), 'initial game state has no legal actions'
            assert np.isfinite(scores[:, mask]).all(), 'trained policy produced non-finite legal-action scores'
            action = int(np.argmax(np.where(mask, scores[0], -np.inf)))
            assert mask[action], 'trained policy selected an illegal action'
            del shadow
            del net
            print('ready', flush=True)
            message = sys.stdin.readline().strip()
            assert message == 'PIPE_TEST', 'child stdin pipe did not deliver the test message'
            print('APOTHEOSIS_CHILD_OK:' + sys.version.split()[0] + ':' + message)
        """.trimIndent()

        val builder = ProcessBuilder(executable.absolutePath, "--python-home", pythonHome.absolutePath, "-c", smokeCode)
            .directory(workingDirectory)
            .redirectErrorStream(true)
        val environment = builder.environment()
        environment["TMPDIR"] = tempDir.absolutePath
        val nativeLibraryDir = context.applicationInfo.nativeLibraryDir
        val inheritedLibraryPath = environment["LD_LIBRARY_PATH"].orEmpty()
        val numpyLibraries = File(pythonHome, "site-packages/numpy.libs").absolutePath
        environment["LD_LIBRARY_PATH"] = listOf(nativeLibraryDir, numpyLibraries, inheritedLibraryPath)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(File.pathSeparator)

        val process = try {
            builder.start()
        } catch (error: IOException) {
            throw IOException("Unable to start the packaged CPython child process: ${error.message}", error)
        }
        process.outputStream.bufferedWriter().use { writer ->
            writer.write("PIPE_TEST\n")
            writer.flush()
        }
        val completed = process.waitFor(60, TimeUnit.SECONDS)
        if (!completed) {
            process.destroyForcibly()
            process.waitFor()
            throw IOException("Packaged CPython child process timed out after 60 seconds")
        }

        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        if (process.exitValue() != 0) {
            throw IOException(
                "Packaged CPython child process failed with exit ${process.exitValue()}: " +
                    output.takeLast(4000)
            )
        }
        val marker = output.lineSequence().firstOrNull { it.startsWith("APOTHEOSIS_CHILD_OK:") }
            ?.substringAfter(":")?.trim()
        return marker?.takeIf { it.isNotEmpty() }
            ?: throw IOException("CPython child process returned no success marker: ${output.takeLast(4000)}")
    }

    internal fun prepareForAgent(context: Context): File = preparePythonHome(context.applicationContext)

    internal fun validateChildProcess(context: Context, pythonHome: File) {
        val result = processSmokeTest(context.applicationContext, pythonHome)
        if (!result.startsWith("3.14.")) {
            throw IOException("Unexpected CPython child runtime version: $result")
        }
    }

    private fun preparePythonHome(context: Context): File {
        val pythonHome = File(context.filesDir, "apotheosis-python")
        val stdlibMarker = File(pythonHome, "lib/python3.14/os.py")
        val readyMarker = File(pythonHome, ".runtime-ready")
        val runtimeLayoutVersion = "cpython-3.14-apotheosis-ai-v3-proot-wrapper"
        val nativeLibraries = readNativeLibraryMap(context)
        if (!stdlibMarker.isFile || !readyMarker.isFile || readyMarker.readText() != runtimeLayoutVersion) {
            if (pythonHome.exists() && !pythonHome.deleteRecursively()) {
                throw IOException("Unable to clear incomplete CPython runtime at $pythonHome")
            }
            extractAssetTree(context, "apotheosis-python", pythonHome)
            if (!stdlibMarker.isFile) {
                throw IOException("CPython standard library is missing: $stdlibMarker")
            }
            File(pythonHome, "cwd").mkdirs()
        }
        // Extension modules must resolve to signed APK native libraries. A
        // symlink keeps Python's expected import filename while the real ELF
        // lives under nativeLibraryDir, not writable filesDir.
        linkNativeLibraries(context, pythonHome, nativeLibraries)
        readyMarker.writeText(runtimeLayoutVersion)

        val tempDir = File(context.cacheDir, "apotheosis-python-tmp")
        if (!tempDir.exists() && !tempDir.mkdirs()) {
            throw IOException("Unable to create CPython temporary directory: $tempDir")
        }
        Os.setenv("TMPDIR", tempDir.absolutePath, false)
        return pythonHome
    }

    private fun readNativeLibraryMap(context: Context): Map<String, String> {
        val text = context.assets.open("apotheosis-python/native-libraries.json")
            .bufferedReader()
            .use { it.readText() }
        val json = JSONObject(text)
        val result = LinkedHashMap<String, String>()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            result[key] = json.getString(key)
        }
        if (result.isEmpty()) {
            throw IOException("Apotheosis native-library manifest is empty")
        }
        return result
    }

    private fun linkNativeLibraries(context: Context, pythonHome: File, nativeLibraries: Map<String, String>) {
        val nativeLibraryDir = context.applicationInfo.nativeLibraryDir
        for ((relativePath, nativeName) in nativeLibraries) {
            val nativeFile = File(nativeLibraryDir, nativeName)
            if (!nativeFile.isFile) {
                throw IOException("APK native extension is missing: $nativeFile (for $relativePath)")
            }
            val link = File(pythonHome, relativePath)
            val parent = link.parentFile
                ?: throw IOException("Native extension has no parent directory: $link")
            if (!parent.exists() && !parent.mkdirs()) {
                throw IOException("Unable to create Python extension directory: $parent")
            }
            // File.delete() removes the link itself (including a dangling symlink).
            // android.system.Os does not expose unlink() on all supported SDK stubs.
            if (!link.delete() && link.exists()) {
                throw IOException("Unable to remove stale Python extension link: $link")
            }
            try {
                Os.symlink(nativeFile.absolutePath, link.absolutePath)
            } catch (error: Exception) {
                throw IOException("Unable to link Python extension $relativePath to $nativeFile", error)
            }
        }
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
