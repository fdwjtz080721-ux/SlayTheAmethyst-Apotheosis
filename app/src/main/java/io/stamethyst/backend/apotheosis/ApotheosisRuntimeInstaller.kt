package io.stamethyst.backend.apotheosis

import android.content.Context
import io.stamethyst.config.RuntimePaths
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.util.Properties
import java.util.zip.ZipInputStream

/**
 * Installs the original Apotheosis v1.3.0 Greedy payload and configures
 * CommunicationMod to start its agent through the embedded Android CPython runner.
 */
object ApotheosisRuntimeInstaller {
    private const val ASSET_PATH = "apotheosis/apotheosis-greedy-android-arm64.zip"
    private const val ROOT_NAME = "apotheosis-greedy"
    private const val MAX_UNPACKED_BYTES = 512L * 1024L * 1024L
    private val seedAlphabet = "0123456789ABCDEFGHIJKLMNPQRSTUVWXYZ".toCharArray()

    @JvmStatic
    fun runtimeRoot(context: Context): File = File(context.filesDir, ROOT_NAME)

    @JvmStatic
    fun bridgeModJar(context: Context): File = File(runtimeRoot(context), "mod/SelfStsBridge.jar")

    @JvmStatic
    fun hasBundledPayload(context: Context): Boolean =
        runCatching { context.assets.open(ASSET_PATH).use { true } }.getOrDefault(false)

    @JvmStatic
    fun isInstalled(context: Context): Boolean {
        val root = runtimeRoot(context)
        return File(root, ".installed").isFile &&
            File(root, "GREEDY_ONLY.json").isFile &&
            File(root, "python/prefix/lib/libpython3.14.so").isFile &&
            File(root, "python/prefix/lib/python3.14/site-packages/numpy/__init__.py").isFile &&
            File(root, "python/prefix/lib/python3.14/site-packages/sts_env/_native.so").isFile &&
            File(root, "models/pi3c10/agent.json").isFile &&
            File(root, "models/pi3c10/agent.npz").isFile &&
            bridgeModJar(context).isFile
    }

    @JvmStatic
    @Throws(IOException::class)
    fun ensureInstalled(context: Context) {
        if (!hasBundledPayload(context)) return
        if (isInstalled(context)) return

        val active = runtimeRoot(context)
        val staging = File(context.filesDir, ".$ROOT_NAME-staging")
        val backup = File(context.filesDir, ".$ROOT_NAME-backup")
        deleteTree(staging)
        deleteTree(backup)
        if (!staging.mkdirs() && !staging.isDirectory) {
            throw IOException("Cannot create Apotheosis staging directory")
        }

        var unpacked = 0L
        try {
            ZipInputStream(context.assets.open(ASSET_PATH).buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val target = File(staging, entry.name)
                    val canonicalRoot = staging.canonicalFile.toPath()
                    val canonicalTarget = target.canonicalFile.toPath()
                    if (!canonicalTarget.startsWith(canonicalRoot)) {
                        throw IOException("Unsafe path in Apotheosis runtime archive: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        if (!target.mkdirs() && !target.isDirectory) {
                            throw IOException("Cannot create runtime directory: ${entry.name}")
                        }
                    } else {
                        target.parentFile?.let {
                            if (!it.mkdirs() && !it.isDirectory) throw IOException("Cannot create runtime parent")
                        }
                        FileOutputStream(target).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val count = zip.read(buffer)
                                if (count < 0) break
                                unpacked += count
                                if (unpacked > MAX_UNPACKED_BYTES) {
                                    throw IOException("Apotheosis runtime archive exceeds the safety limit")
                                }
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    zip.closeEntry()
                }
            }

            val manifestFile = File(staging, "GREEDY_ONLY.json")
            if (!manifestFile.isFile) throw IOException("Greedy runtime manifest is missing")
            val manifest = JSONObject(manifestFile.readText())
            if (manifest.optString("mode") != "greedy" || manifest.optString("search") != "off" ||
                manifest.optBoolean("pytorch", true) || manifest.optBoolean("full_search_checkpoints", true)) {
                throw IOException("Runtime payload is not the required Greedy-only build")
            }
            val required = listOf(
                "python/prefix/lib/libpython3.14.so",
                "python/prefix/lib/python3.14/site-packages/numpy/__init__.py",
                "python/prefix/lib/python3.14/site-packages/sts_env/_native.so",
                "python/prefix/lib/python3.14/site-packages/sts_bridge/agent.py",
                "models/pi3c10/agent.json",
                "models/pi3c10/agent.npz",
                "mod/SelfStsBridge.jar"
            )
            required.forEach { if (!File(staging, it).isFile) throw IOException("Greedy runtime file missing: $it") }
            File(staging, ".installed").writeText("apotheosis-v1.3.0-greedy-arm64\n")

            if (active.exists() && !active.renameTo(backup)) {
                throw IOException("Cannot move the previous Apotheosis runtime")
            }
            if (!staging.renameTo(active)) {
                if (backup.exists()) backup.renameTo(active)
                throw IOException("Cannot activate the verified Apotheosis runtime")
            }
            deleteTree(backup)
        } catch (error: Throwable) {
            deleteTree(staging)
            if (!active.exists() && backup.exists()) backup.renameTo(active)
            if (error is IOException) throw error
            throw IOException("Apotheosis runtime installation failed", error)
        }
    }

    @JvmStatic
    @Throws(IOException::class)
    fun configureCommunicationMod(context: Context) {
        if (!isInstalled(context)) throw IOException("Apotheosis Greedy runtime is not installed")
        val root = runtimeRoot(context)
        val gameDir = RuntimePaths.gameDir(context)
        // The pi3c10 model is a Heart-run policy. Preserve the player's other preferences,
        // but enable the three character Heart routes as the original bridge does.
        val preferencesDir = File(gameDir, "preferences")
        if (!preferencesDir.mkdirs() && !preferencesDir.isDirectory) {
            throw IOException("Cannot create the game's preferences directory")
        }
        val playerPrefsFile = File(preferencesDir, "STSPlayer")
        val playerPrefs = if (playerPrefsFile.isFile) JSONObject(playerPrefsFile.readText()) else JSONObject()
        listOf("IRONCLAD_WIN", "THE_SILENT_WIN", "DEFECT_WIN").forEach {
            playerPrefs.put(it, "true")
        }
        playerPrefsFile.writeText(playerPrefs.toString(2) + "\n")

        val outputDir = File(root, "runs/bridge/android-${System.currentTimeMillis()}")
        if (!outputDir.mkdirs() && !outputDir.isDirectory) {
            throw IOException("Cannot create Apotheosis run directory")
        }

        val seedLong = SecureRandom().nextLong().ushr(1)
        val seed = encodeSeed(seedLong)
        val job = JSONObject()
            .put("mode", "shadow")
            .put("seed", seed)
            .put("seed_long", seedLong)
            .put("ascension", 20)
            .put("policy", "net")
            .put("policy_seed", 0)
            .put("model", File(root, "models/pi3c10").absolutePath)
            .put("fps", 60)
            .put("pause", false)
            .put("delay", 0)
            .put("out", outputDir.absolutePath)
            .put("stop", "none")
            .put("final_act", true)
            .put("take_free_kills", true)
            .put("predict", false)
            .put("search", "off")

        val jobFile = File(outputDir, "job.json")
        jobFile.writeText(job.toString(2) + "\n")

        val shim = File(context.applicationInfo.nativeLibraryDir, "libapotheosis_python.so")
        val pythonLib = File(root, "python/prefix/lib/libpython3.14.so")
        val pythonHome = File(root, "python/prefix")
        if (!shim.isFile || !pythonLib.isFile || !File(pythonHome, "lib/python3.14").isDirectory) {
            throw IOException("Embedded CPython runtime is incomplete")
        }
        val appProcess = File("/system/bin/app_process")
        if (!appProcess.canExecute()) throw IOException("Android app_process is unavailable")
        // CommunicationMod starts this command from the game JVM, whose inherited
        // LD_LIBRARY_PATH may contain the bundled JRE's incompatible libjpeg.so.
        // Clear linker overrides before app_process loads libandroid_runtime.so.
        // Android's /system/bin/env is provided by toybox and accepts repeated -u.
        val command = listOf(
            "/system/bin/env",
            "-u",
            "LD_LIBRARY_PATH",
            "-u",
            "LD_PRELOAD",
            appProcess.absolutePath,
            "/system/bin",
            "-cp",
            context.applicationInfo.sourceDir,
            "io.stamethyst.backend.apotheosis.ApotheosisAgentMain",
            shim.absolutePath,
            pythonLib.absolutePath,
            pythonHome.absolutePath,
            gameDir.absolutePath,
            context.cacheDir.absolutePath,
            "-m",
            "sts_bridge.agent",
            jobFile.absolutePath
        ).joinToString(" ")

        val configFile = File(RuntimePaths.modTheSpireConfigDir(context), "CommunicationMod/config.properties")
        configFile.parentFile?.let {
            if (!it.mkdirs() && !it.isDirectory) throw IOException("Cannot create CommunicationMod config directory")
        }
        val properties = Properties()
        if (configFile.isFile) configFile.inputStream().use(properties::load)
        properties.setProperty("command", command)
        properties.setProperty("runAtGameStart", "true")
        properties.setProperty("verbose", "false")
        properties.setProperty("maxInitializationTimeout", "120")
        configFile.outputStream().use { properties.store(it, "Apotheosis v1.3.0 Greedy agent") }
    }

    private fun encodeSeed(value: Long): String {
        if (value == 0L) return "0"
        var remaining = value
        val result = StringBuilder()
        while (remaining > 0) {
            val digit = (remaining % seedAlphabet.size).toInt()
            result.append(seedAlphabet[digit])
            remaining /= seedAlphabet.size
        }
        return result.reverse().toString()
    }

    private fun deleteTree(file: File) {
        if (!file.exists()) return
        file.walkBottomUp().forEach { if (!it.delete() && it.exists()) throw IOException("Cannot delete ${it.absolutePath}") }
    }
}
