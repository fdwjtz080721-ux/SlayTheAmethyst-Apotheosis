package io.stamethyst.backend.ai

import android.content.Context
import android.system.Os
import io.stamethyst.backend.mods.ModManager
import io.stamethyst.config.RuntimePaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom

/**
 * Installs the pinned Apotheosis game-side mods and prepares the same job /
 * CommunicationMod command that the upstream desktop launcher writes.
 *
 * CommunicationMod remains unmodified: the packaged Android CPython wrapper
 * execs PRoot, which starts the original Linux ARM64 full-search agent and
 * preserves CommunicationMod's normal stdin/stdout protocol.
 */
internal object ApotheosisIntegrationManager {
    private const val COMMUNICATION_MOD_ID = "communicationmod"
    private const val COMMUNICATION_MOD_VERSION = "1.2.1"
    private const val BRIDGE_MOD_ID = "selfstsbridge"
    private const val BRIDGE_MOD_VERSION = "0.20.0"

    internal val requiredLaunchModIds = listOf(COMMUNICATION_MOD_ID, BRIDGE_MOD_ID)
    private const val COMMUNICATION_MOD_ASSET = "CommunicationMod.jar"
    private const val BRIDGE_MOD_ASSET = "SelfStsBridge.jar"
    private const val COMMUNICATION_MOD_FILE = "Apotheosis-CommunicationMod.jar"
    private const val BRIDGE_MOD_FILE = "Apotheosis-SelfStsBridge.jar"
    private const val SEED_ALPHABET = "0123456789ABCDEFGHIJKLMNPQRSTUVWXYZ"
    private val secureRandom = SecureRandom()

    @Synchronized
    @Throws(IOException::class)
    fun isPrepared(context: Context): Boolean {
        val appContext = context.applicationContext
        if (!ApotheosisLinuxRuntime.isReady(appContext)) return false
        if (!ModManager.listEnabledOptionalModIds(appContext).containsAll(requiredLaunchModIds)) return false
        val config = File(
            RuntimePaths.apotheosisHome(appContext),
            ".config/ModTheSpire/CommunicationMod/config.properties"
        )
        val contents = runCatching { config.takeIf { it.isFile }?.readText() }.getOrNull() ?: return false
        val gameMarker = File(RuntimePaths.apotheosisGameDir(appContext), ".sts-bridge-game")
        return gameMarker.isFile &&
            contents.contains("runAtGameStart=true") &&
            contents.contains("sts_bridge.proot_wrapper")
    }

    fun prepare(context: Context): Boolean {
        val appContext = context.applicationContext
        val bundledMods = appContext.assets.list("apotheosis-python/mods")?.toSet().orEmpty()
        if (COMMUNICATION_MOD_ASSET !in bundledMods || BRIDGE_MOD_ASSET !in bundledMods) {
            throw IOException("Apotheosis AI bridge JAR assets are missing from this APK")
        }

        val pythonHome = ApotheosisPythonRuntime.prepareForAgent(appContext)
        appendNativeLibraryPath(appContext, pythonHome)
        val linuxPaths = ApotheosisLinuxRuntime.prepareForAgent(appContext, pythonHome)
        ApotheosisLinuxRuntime.validateGameJar(
            appContext,
            linuxPaths,
            RuntimePaths.importedStsJar(appContext)
        )
        val isolatedGameDir = RuntimePaths.apotheosisGameDir(appContext)
        ApotheosisLinuxRuntime.prepareIsolatedGameDirectory(appContext, linuxPaths, isolatedGameDir)
        ensureSharedGameDirectory(isolatedGameDir, "mods", File(RuntimePaths.gameDir(appContext), "mods"))
        ensureSharedGameDirectory(isolatedGameDir, "texPacks", File(RuntimePaths.gameDir(appContext), "texPacks"))
        RuntimePaths.apotheosisHome(appContext).mkdirs()
        val communicationMod = ensureBundledMod(
            appContext,
            COMMUNICATION_MOD_ASSET,
            COMMUNICATION_MOD_FILE,
            COMMUNICATION_MOD_ID,
            COMMUNICATION_MOD_VERSION
        )
        val bridgeMod = ensureBundledMod(
            appContext,
            BRIDGE_MOD_ASSET,
            BRIDGE_MOD_FILE,
            BRIDGE_MOD_ID,
            BRIDGE_MOD_VERSION
        )

        ModManager.setOptionalModEnabled(appContext, communicationMod.absolutePath, true)
        ModManager.setOptionalModEnabled(appContext, bridgeMod.absolutePath, true)
        val enabled = ModManager.listEnabledOptionalModIds(appContext)
        if (!enabled.contains(COMMUNICATION_MOD_ID) || !enabled.contains(BRIDGE_MOD_ID)) {
            throw IOException("Apotheosis mods were installed but could not be enabled in ModTheSpire")
        }

        val jobFile = createAgentJob(appContext, linuxPaths)
        // Persist the exact command before the runtime smoke test. CommunicationMod
        // reads SpireConfig once during mod initialization; the config must exist
        // before the game JVM starts even if the smoke test later reports a runtime issue.
        writeCommunicationConfig(appContext, pythonHome, linuxPaths, jobFile)
        ApotheosisPythonRuntime.validateChildProcess(appContext, pythonHome)
        return true
    }

    private fun ensureBundledMod(
        context: Context,
        assetName: String,
        managedFileName: String,
        expectedModId: String,
        expectedVersion: String
    ): File {
        fun matches(): List<ModManager.InstalledMod> =
            ModManager.listInstalledMods(context).filter {
                ModManager.normalizeModId(it.modId) == expectedModId ||
                    ModManager.normalizeModId(it.manifestModId) == expectedModId
            }

        var found = matches()
        if (found.size > 1) {
            throw IOException("More than one $expectedModId mod is installed; remove the duplicate before enabling Apotheosis")
        }
        if (found.size == 1) {
            val existing = found.single()
            if (existing.jarFile.name != managedFileName) {
                if (existing.version == expectedVersion) {
                    return existing.jarFile
                }
                throw IOException(
                    "Apotheosis requires $expectedModId $expectedVersion, but " + existing.jarFile.name +
                        " is version " + existing.version + ". Remove or update that mod first."
                )
            }
            // Refresh our own managed copy on app updates so JAR localization
            // and compatibility fixes are not stuck at the first install.
        }

        val library = RuntimePaths.optionalModsLibraryDir(context)
        if (!library.exists() && !library.mkdirs()) {
            throw IOException("Unable to create optional mod library: $library")
        }
        val target = File(library, managedFileName)
        val temporary = File(library, ".$managedFileName.tmp")
        try {
            context.assets.open("apotheosis-python/mods/$assetName").use { input ->
                FileOutputStream(temporary).use { output -> input.copyTo(output) }
            }
            if (target.exists() && !target.delete()) {
                throw IOException("Unable to replace bundled mod: $target")
            }
            if (!temporary.renameTo(target)) {
                throw IOException("Unable to install bundled mod: $target")
            }
        } finally {
            temporary.delete()
        }

        found = matches()
        if (found.size != 1 || found.single().version != expectedVersion) {
            throw IOException(
                "Installed $assetName but ModTheSpire could not verify $expectedModId $expectedVersion"
            )
        }
        return found.single().jarFile
    }

    private fun ensureSharedGameDirectory(gameDirectory: File, name: String, source: File) {
        if (!source.isDirectory) return
        val target = File(gameDirectory, name)
        if (target.exists()) {
            if (runCatching { target.canonicalFile == source.canonicalFile }.getOrDefault(false)) return
            if (target.isDirectory) return
            if (!target.delete()) throw IOException("Unable to replace isolated game path: $target")
        }
        try {
            Os.symlink(source.absolutePath, target.absolutePath)
        } catch (error: Exception) {
            // Some Android external-files providers disallow symlinks. A private copy is safe
            // and keeps ModTheSpire's expected relative mods/texPacks layout intact.
            if (!source.copyRecursively(target, overwrite = true)) {
                throw IOException("Unable to expose $name to the isolated Apotheosis game directory", error)
            }
        }
    }

    private fun createAgentJob(context: Context, paths: ApotheosisLinuxRuntime.Paths): File {
        val runRoot = File(paths.data, "runs/apotheosis")
        if (!runRoot.exists() && !runRoot.mkdirs()) {
            throw IOException("Unable to create Apotheosis run directory: $runRoot")
        }
        val runDirectory = File(runRoot, "run_" + System.currentTimeMillis())
        if (!runDirectory.mkdirs()) {
            throw IOException("Unable to create Apotheosis run output: $runDirectory")
        }

        var seedLong = secureRandom.nextLong()
        if (seedLong == 0L) seedLong = 1L
        val seed = encodeSeed(seedLong)
        val modelDirectory = File(paths.data, "models/pi3c10")
        if (!File(modelDirectory, "agent.json").isFile || !File(modelDirectory, "agent.npz").isFile) {
            throw IOException("Apotheosis default model is incomplete: $modelDirectory")
        }
        val job = JSONObject()
            .put("mode", "shadow")
            .put("seed", seed)
            .put("seed_long", seedLong)
            .put("ascension", 20)
            .put("policy", "net")
            .put("policy_seed", 0)
            .put("model", paths.guestPath(modelDirectory))
            .put("search", "off")
            .put("search_trace", paths.guestPath(File(runDirectory, "search_trace.ndjson")))
            .put("predict", false)
            .put("search_procs", 0)
            .put("fps", 60)
            .put("pause", false)
            .put("delay", 0.15)
            .put("actions", JSONArray())
            .put("out", paths.guestPath(runDirectory))
            .put("stop", "none")
            .put("final_act", true)
            .put("open_portal", true)
            .put("take_free_kills", true)

        val jobFile = File(runDirectory, "job.json")
        writeAtomically(jobFile, (job.toString(2) + "\n").toByteArray(StandardCharsets.UTF_8))
        return jobFile
    }

    private fun encodeSeed(seedLong: Long): String {
        var value = seedLong.toULong()
        val encoded = StringBuilder()
        while (value > 0uL) {
            val remainder = (value % SEED_ALPHABET.length.toULong()).toInt()
            encoded.append(SEED_ALPHABET[remainder])
            value /= SEED_ALPHABET.length.toULong()
        }
        return encoded.reverse().toString()
    }

    private fun writeCommunicationConfig(
        context: Context,
        pythonHome: File,
        paths: ApotheosisLinuxRuntime.Paths,
        jobFile: File
    ) {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val pathParts = listOf(
            File(nativeDir, "libapotheosis_python_exec.so").absolutePath,
            pythonHome.absolutePath,
            nativeDir,
            paths.prefix.absolutePath,
            paths.home.absolutePath,
            paths.cache.absolutePath,
            context.packageName,
            paths.data.absolutePath,
            paths.guestPath(jobFile)
        )
        if (pathParts.any { part -> part.any { ch -> ch.isWhitespace() } || part.contains('\\') }) {
            throw IOException("Apotheosis runtime paths contain whitespace or backslashes, which CommunicationMod cannot parse")
        }
        val command = ApotheosisLinuxRuntime.agentCommand(context, pythonHome, paths, jobFile)

        val config = File(
            RuntimePaths.apotheosisHome(context),
            ".config/ModTheSpire/CommunicationMod/config.properties"
        )
        val contents = buildString {
            append("command=").append(command).append('\n')
            append("runAtGameStart=true\n")
            append("verbose=false\n")
            append("maxInitializationTimeout=300\n")
        }
        writeAtomically(config, contents.toByteArray(StandardCharsets.ISO_8859_1))
    }

    private fun appendNativeLibraryPath(context: Context, pythonHome: File) {
        val nativeLibraryDir = context.applicationInfo.nativeLibraryDir
        val current = runCatching { Os.getenv("LD_LIBRARY_PATH") }.getOrNull().orEmpty()
        val numpyLibraries = File(pythonHome, "site-packages/numpy.libs").absolutePath
        val entries = (current.split(File.pathSeparator) + nativeLibraryDir + numpyLibraries)
            .filter { it.isNotBlank() }
            .distinct()
        runCatching {
            Os.setenv("LD_LIBRARY_PATH", entries.joinToString(File.pathSeparator), true)
        }.getOrElse {
            throw IOException("Unable to expose Android native libraries to the Apotheosis child process", it)
        }
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: throw IOException("File has no parent directory: $target")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IOException("Unable to create directory: $parent")
        }
        val temporary = File(parent, "." + target.name + ".tmp")
        try {
            FileOutputStream(temporary).use { output -> output.write(bytes) }
            if (target.exists() && !target.delete()) {
                throw IOException("Unable to replace file: $target")
            }
            if (!temporary.renameTo(target)) {
                throw IOException("Unable to write file atomically: $target")
            }
        } finally {
            temporary.delete()
        }
    }
}
