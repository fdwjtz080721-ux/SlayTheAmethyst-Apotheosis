package io.stamethyst.backend.ai

import android.content.Context
import android.net.ConnectivityManager
import android.os.StatFs
import android.os.Handler
import android.os.Looper
import io.stamethyst.backend.diag.MemoryDiagnosticsLogger
import io.stamethyst.backend.launch.StartupProgressCallback
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * Hosts the upstream Linux ARM64 runtime inside the launcher with PRoot.
 *
 * The Android process stays Bionic/CPython. PRoot runs a Debian ARM64
 * userspace, where the official Linux ARM64 CPU-only PyTorch wheel and the
 * upstream self-sts-engine wheel can be used without rewriting Lookahead.
 */
internal object ApotheosisLinuxRuntime {
    private const val DISTRO = "debian"
    private const val GUEST_ROOT = "/opt/apotheosis"
    private const val READY_VERSION = "debian-stable-py313-torch-2.13.0-cpu-engine-1.3.0-v1"
    private const val ENGINE_WHEEL_NAME = "self_sts_engine-1.3.0-cp311-abi3-linux_aarch64.whl"
    private const val MIN_FREE_BYTES = 2_000_000_000L
    private const val COMMAND_TIMEOUT_MS = 45L * 60L * 1000L
    private const val MAX_CAPTURED_OUTPUT_CHARS = 64_000
    private const val MAX_SETUP_LOG_BYTES = 10L * 1024L * 1024L
    private val mainHandler = Handler(Looper.getMainLooper())

    private data class Weight(
        val name: String,
        val sha256: String
    )

    internal data class Paths(
        val root: File,
        val prefix: File,
        val home: File,
        val cache: File,
        val data: File,
        val rootfs: File,
        val readyMarker: File
    ) {
        fun guestPath(file: File): String {
            val relative = file.relativeTo(data).invariantSeparatorsPath
            return "$GUEST_ROOT/$relative"
        }
    }

    private val weights = listOf(
        Weight("pi3c10.pt", "3ec882117016018eeeeea115442a5a973cc969128d5da58ee1c38554b14220cc"),
        Weight("Wp3c10.pt", "81527fdc01a23480c0f49d832d6e9b870e46e714c98f35cd564d08b46bb6046b"),
        Weight("vp_c10.pt", "176592addd0844704785ee5c5240b7b5ddd4c0bc223c481c69760b1de214b310")
    )

    @Synchronized
    @Throws(IOException::class)
    fun prepareForAgent(
        context: Context,
        pythonHome: File,
        progressCallback: StartupProgressCallback? = null
    ): Paths {
        val appContext = context.applicationContext
        val paths = paths(appContext)
        ensureNativeBinaries(appContext)
        ensureDirectories(paths)
        val rootfsReady = File(paths.rootfs, "etc/os-release").isFile && File(paths.rootfs, "bin/sh").exists()
        val setupNeeded = !rootfsReady || !paths.readyMarker.isFile || paths.readyMarker.readText() != READY_VERSION
        if (setupNeeded) ensureFreeSpace(appContext)
        stagePythonSources(pythonHome, paths)
        stageEngineWheel(appContext, paths)
        stageRecipe(appContext, paths)
        stageGeneratedCardDefinitions(appContext, paths)
        ensureWeights(paths, progressCallback)

        if (!paths.rootfs.isDirectory) {
            reportProgress(progressCallback, 96, "Installing Debian ARM64 Linux runtime")
            runPrCli(appContext, paths, listOf("install", DISTRO), COMMAND_TIMEOUT_MS)
        }
        if (!paths.rootfs.isDirectory) {
            throw IOException("PRoot installed no Debian rootfs at ${paths.rootfs}")
        }

        val guestMount = File(paths.rootfs, "opt/apotheosis")
        if (!guestMount.exists() && !guestMount.mkdirs()) {
            throw IOException("Unable to create PRoot bind target: $guestMount")
        }

        if (setupNeeded) {
            progressCallback?.onProgress(97, "Installing Python and PyTorch CPU runtime")
            runGuest(
                appContext,
                paths,
                """
                set -euo pipefail
                export DEBIAN_FRONTEND=noninteractive
                export PIP_CACHE_DIR="${'                echo APOTHEOSIS_STAGE:apt-update
                apt-get -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 -o Acquire::Retries=2 update
                echo APOTHEOSIS_STAGE:apt-install
                apt-get -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 -o Acquire::Retries=2 install -y --no-install-recommends python3-venv python3-pip ca-certificates libgomp1
                echo APOTHEOSIS_STAGE:venv
                if [ ! -x ${'$'}GUEST_ROOT/venv/bin/python ]; then python3 -m venv ${'$'}GUEST_ROOT/venv; fi
                echo APOTHEOSIS_STAGE:pip-upgrade
                ${'$'}GUEST_ROOT/venv/bin/python -m pip install --retries 3 --timeout 30 --upgrade pip
                echo APOTHEOSIS_STAGE:numpy
                ${'$'}GUEST_ROOT/venv/bin/python -m pip install --retries 3 --timeout 30 'numpy>=2.0'
                echo APOTHEOSIS_STAGE:torch
                ${'$'}GUEST_ROOT/venv/bin/python -m pip install --retries 3 --timeout 30 'torch==2.13.0+cpu' \
                  --index-url https://download.pytorch.org/whl/cpu \
                  --extra-index-url https://pypi.org/simple
                echo APOTHEOSIS_STAGE:engine
                ${'$'}GUEST_ROOT/venv/bin/python -m pip install --no-deps --retries 3 --timeout 30 ${'$'}GUEST_ROOT/${'$'}ENGINE_WHEEL_NAME
                echo APOTHEOSIS_STAGE:cleanup
                apt-get clean
                rm -rf /var/lib/apt/lists/*
                """.trimIndent(),
                COMMAND_TIMEOUT_MS,
                progressCallback
            )
            progressCallback?.onProgress(99, "Checking full-search models and runtime")
            validateFullSearchRuntime(appContext, paths)
            paths.readyMarker.writeText(READY_VERSION)
        }

        return paths
    }

    fun isReady(context: Context): Boolean {
        val current = paths(context.applicationContext)
        return current.readyMarker.isFile &&
            runCatching { current.readyMarker.readText() == READY_VERSION }.getOrDefault(false) &&
            File(current.rootfs, "etc/os-release").isFile &&
            File(current.rootfs, "bin/sh").exists()
    }

    fun validate(context: Context, paths: Paths) {
        validateFullSearchRuntime(context.applicationContext, paths)
    }

    fun agentCommand(context: Context, pythonHome: File, paths: Paths, jobFile: File): String {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val pythonExec = File(nativeDir, "libapotheosis_python_exec.so")
        if (!pythonExec.isFile) throw IOException("Android CPython executable is missing: $pythonExec")
        val guestJob = paths.guestPath(jobFile)
        val command = mutableListOf(
            pythonExec.absolutePath,
            "--python-home", pythonHome.absolutePath,
            "-m", "sts_bridge.proot_wrapper",
            "--native-lib-dir", nativeDir.absolutePath,
            "--prefix", paths.prefix.absolutePath,
            "--home", paths.home.absolutePath,
            "--cache", paths.cache.absolutePath,
            "--package", context.packageName,
            "--data-root", paths.data.absolutePath
        )
        val dns = dnsServers(context)
        if (dns.isNotBlank()) {
            command += listOf("--dns-servers", dns)
        }
        command += listOf("--job", guestJob)
        return command.joinToString(" ")
    }

    private fun reportProgress(
        callback: StartupProgressCallback?,
        percent: Int,
        message: String
    ) {
        if (callback == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            callback.onProgress(percent, message)
        } else {
            mainHandler.post { callback.onProgress(percent, message) }
        }
    }

    private fun dnsServers(context: Context): String {
        return try {
            val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return ""
            val network = connectivity.activeNetwork ?: return ""
            connectivity.getLinkProperties(network)?.dnsServers
                ?.mapNotNull { it.hostAddress?.substringBefore('%') }
                ?.filter { it.isNotBlank() }
                ?.distinct()
                ?.joinToString(",")
                .orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    fun paths(context: Context): Paths {
        val root = File(context.filesDir, "apotheosis-proot")
        val prefix = File(root, "usr")
        val home = File(root, "home")
        val cache = File(context.cacheDir, "apotheosis-proot")
        val data = File(root, "data")
        return Paths(
            root = root,
            prefix = prefix,
            home = home,
            cache = cache,
            data = data,
            rootfs = File(prefix, "var/lib/pr/containers/$DISTRO/rootfs"),
            readyMarker = File(data, ".linux-runtime-ready")
        )
    }

    private fun ensureNativeBinaries(context: Context) {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        for (name in listOf("libpr-cli.so", "libproot.so", "libproot-loader.so", "libapotheosis_python_exec.so")) {
            if (!File(nativeDir, name).isFile) {
                throw IOException("Required Android native runtime is missing: ${File(nativeDir, name)}")
            }
        }
    }

    private fun ensureDirectories(paths: Paths) {
        // The bundled PRoot launcher also binds filesDir/cache internally.
        // Android does not guarantee this directory exists, so create it
        // before invoking libpr-cli.so.
        val prootInternalCache = File(paths.root.parentFile, "cache")
        for (directory in listOf(paths.root, paths.prefix, paths.home, paths.cache, paths.data, prootInternalCache)) {
            if (!directory.exists() && !directory.mkdirs()) {
                throw IOException("Unable to create PRoot runtime directory: $directory")
            }
        }
    }

    private fun ensureFreeSpace(context: Context) {
        val available = StatFs(context.filesDir.absolutePath).availableBytes
        if (available < MIN_FREE_BYTES) {
            throw IOException(
                "The full-search Linux runtime needs about 2 GB of free app storage; " +
                    "available: ${available / (1024 * 1024)} MB"
            )
        }
    }

    private fun stagePythonSources(pythonHome: File, paths: Paths) {
        val sitePackages = File(pythonHome, "site-packages")
        for (packageName in listOf("sts_bridge", "sts_train")) {
            val source = File(sitePackages, packageName)
            val target = File(paths.data, "python/$packageName")
            if (!source.isDirectory) {
                throw IOException("Apotheosis Python package is missing: $source")
            }
            if (!source.copyRecursively(target, overwrite = true)) {
                throw IOException("Unable to stage Apotheosis Python package: $packageName")
            }
        }

        val sourceModel = File(pythonHome, "models/pi3c10")
        val targetModel = File(paths.data, "models/pi3c10")
        if (!sourceModel.isDirectory || !File(sourceModel, "agent.json").isFile ||
            !File(sourceModel, "agent.npz").isFile
        ) {
            throw IOException("The pi3c10 NumPy policy export is missing from $pythonHome")
        }
        if (!sourceModel.copyRecursively(targetModel, overwrite = true)) {
            throw IOException("Unable to stage the pi3c10 policy export")
        }
        File(paths.data, "models/torch").mkdirs()
        File(paths.data, "runs").mkdirs()
    }

    private fun stageEngineWheel(context: Context, paths: Paths) {
        copyAsset(context, "apotheosis-linux/$ENGINE_WHEEL_NAME", File(paths.data, ENGINE_WHEEL_NAME))
    }

    private fun stageRecipe(context: Context, paths: Paths) {
        copyAsset(
            context,
            "apotheosis-linux/recipe_full.json",
            File(paths.data, "models/torch/recipe_full.json")
        )
    }

    private fun stageGeneratedCardDefinitions(context: Context, paths: Paths) {
        // sts_train.encoding.card_defs reads this generated upstream source file at runtime.
        // It is not part of the Python wheel, so ship the exact file from the pinned source checkout.
        copyAsset(
            context,
            "apotheosis-linux/crates/sts-generated/src/cards.rs",
            File(paths.data, "crates/sts-generated/src/cards.rs")
        )
    }

    private fun copyAsset(context: Context, assetPath: String, target: File) {
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("Unable to create asset destination: $parent")
        }
        val temporary = File(target.parentFile, target.name + ".tmp")
        try {
            context.assets.open(assetPath).use { input ->
                FileOutputStream(temporary).use { output -> input.copyTo(output) }
            }
            if (target.exists() && !target.delete()) {
                throw IOException("Unable to replace staged asset: $target")
            }
            if (!temporary.renameTo(target)) {
                throw IOException("Unable to move staged asset into place: $target")
            }
        } catch (error: Exception) {
            temporary.delete()
            if (error is IOException) throw error
            throw IOException("Unable to stage APK asset $assetPath: ${error.message}", error)
        }
    }

    private fun ensureWeights(paths: Paths, progressCallback: StartupProgressCallback?) {
        val targetDir = File(paths.data, "models/torch")
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IOException("Unable to create full-search model directory: $targetDir")
        }
        val total = weights.size
        for ((index, weight) in weights.withIndex()) {
            val target = File(targetDir, weight.name)
            if (target.isFile && sha256(target) == weight.sha256) continue
            progressCallback?.onProgress(
                98,
                "Downloading full-search model ${index + 1}/$total: ${weight.name}"
            )
            downloadWeight(weight, target)
        }
    }

    private fun downloadWeight(weight: Weight, target: File) {
        val url = URL(
            "https://github.com/StS-Apotheosis/Apotheosis/releases/download/v1.3.0/${weight.name}"
        )
        val temporary = File(target.parentFile, target.name + ".download")
        val connection = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 120_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "SlayTheAmethyst-Apotheosis")
        }
        try {
            connection.connect()
            connection.inputStream.use { input ->
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        if (Thread.currentThread().isInterrupted) {
                            throw IOException("Full-search model download cancelled")
                        }
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }
            val actual = sha256(temporary)
            if (actual != weight.sha256) {
                throw IOException("SHA-256 mismatch for ${weight.name}: $actual")
            }
            if (target.exists() && !target.delete()) {
                throw IOException("Unable to replace incomplete model file: $target")
            }
            if (!temporary.renameTo(target)) {
                throw IOException("Unable to install downloaded model file: $target")
            }
        } catch (error: Exception) {
            temporary.delete()
            if (error is IOException) throw error
            throw IOException("Unable to download ${weight.name}: ${error.message}", error)
        } finally {
            connection.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { byte ->
            "%02x".format(byte.toInt() and 0xff)
        }
    }

    private fun runGuest(
        context: Context,
        paths: Paths,
        script: String,
        timeoutMs: Long,
        progressCallback: StartupProgressCallback? = null
    ): String {
        // PRoot's login environment is not guaranteed to preserve host-side
        // variables. Define the guest mount explicitly for every guest script.
        val guestScript = "export GUEST_ROOT='$GUEST_ROOT'\n" + script
        return runPrCli(
            context,
            paths,
            listOf(
                "login", DISTRO, "--user", "root",
                "--custom-bind", "${paths.data.absolutePath}:$GUEST_ROOT",
                "--", "/bin/bash", "-lc", guestScript
            ),
            timeoutMs,
            progressCallback
        )
    }

    private fun runPrCli(
        context: Context,
        paths: Paths,
        args: List<String>,
        timeoutMs: Long,
        progressCallback: StartupProgressCallback? = null
    ): String {
        val executable = File(context.applicationInfo.nativeLibraryDir, "libpr-cli.so")
        val command = listOf(executable.absolutePath) + args
        val builder = ProcessBuilder(command).redirectErrorStream(true)
        val environment = builder.environment()
        environment["APP_PREFIX"] = paths.prefix.absolutePath
        environment["APP_HOME"] = paths.home.absolutePath
        environment["APP_PACKAGE"] = context.packageName
        environment["PROOT_NO_SECCOMP"] = "1"
        environment["PROOT_TMP_DIR"] = paths.cache.absolutePath
        environment["TMPDIR"] = paths.cache.absolutePath
        environment["HOME"] = paths.home.absolutePath
        environment["PATH"] = "${paths.prefix.absolutePath}/bin:/system/bin:/system/xbin"
        environment["LANG"] = "C.UTF-8"
        environment["TERM"] = "xterm-256color"
        val dns = dnsServers(context)
        if (dns.isNotBlank()) environment["APP_DNS_SERVERS"] = dns
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val existingLibraryPath = environment["LD_LIBRARY_PATH"].orEmpty()
        environment["LD_LIBRARY_PATH"] = (existingLibraryPath.split(File.pathSeparator) + nativeDir)
            .filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)

        val logFile = File(paths.root, "setup.log")
        if (logFile.isFile && logFile.length() > MAX_SETUP_LOG_BYTES) {
            val previous = File(paths.root, "setup.previous.log")
            runCatching { previous.delete() }
            runCatching { logFile.renameTo(previous) }
        }
        val output = StringBuilder()
        val process = try {
            builder.start()
        } catch (error: IOException) {
            throw IOException("Unable to start PRoot command: ${error.message}", error)
        }
        val reader = Thread {
            process.inputStream.bufferedReader().use { input ->
                FileOutputStream(logFile, true).bufferedWriter().use { log ->
                    while (true) {
                        val line = input.readLine() ?: break
                        synchronized(output) {
                            output.append(line).append('\n')
                            if (output.length > MAX_CAPTURED_OUTPUT_CHARS) {
                                output.delete(0, output.length - MAX_CAPTURED_OUTPUT_CHARS)
                            }
                        }
                        runCatching { log.append(line).append('\n'); log.flush() }
                        when (line.trim()) {
                            "APOTHEOSIS_STAGE:apt-update" -> reportProgress(progressCallback, 97, "正在更新 Debian 软件源…")
                            "APOTHEOSIS_STAGE:apt-install" -> reportProgress(progressCallback, 97, "正在安装 Python 系统组件…")
                            "APOTHEOSIS_STAGE:venv" -> reportProgress(progressCallback, 97, "正在创建 Python 环境…")
                            "APOTHEOSIS_STAGE:pip-upgrade" -> reportProgress(progressCallback, 98, "正在准备 Python 包管理器…")
                            "APOTHEOSIS_STAGE:numpy" -> reportProgress(progressCallback, 98, "正在安装 NumPy…")
                            "APOTHEOSIS_STAGE:torch" -> reportProgress(progressCallback, 98, "正在下载并安装 PyTorch CPU（完整搜索必需）…")
                            "APOTHEOSIS_STAGE:engine" -> reportProgress(progressCallback, 98, "正在安装 Apotheosis 搜索引擎…")
                            "APOTHEOSIS_STAGE:cleanup" -> reportProgress(progressCallback, 99, "正在整理运行环境…")
                        }
                    }
                }
            }
        }.apply {
            name = "Apotheosis-PRoot-output"
            isDaemon = true
            start()
        }

        val completed = try {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            throw IOException("PRoot setup was interrupted", error)
        }
        if (!completed) {
            process.destroyForcibly()
            process.waitFor()
            reader.join(5_000)
            throw IOException("PRoot command timed out after ${timeoutMs / 60_000} minutes; live log: ${logFile.absolutePath}")
        }
        reader.join(10_000)
        val text = synchronized(output) { output.toString() }
        val exitCode = process.exitValue()
        MemoryDiagnosticsLogger.logEvent(
            context,
            "apotheosis_proot_command",
            mapOf(
                "command" to args.take(3).joinToString(" "),
                "exitCode" to exitCode.toString(),
                "outputTail" to text.takeLast(3000)
            ),
            includeMemorySnapshot = false
        )
        if (exitCode != 0) {
            throw IOException(
                "PRoot command failed with exit ${process.exitValue()}; see ${logFile.absolutePath}: " +
                    text.takeLast(4_000)
            )
        }
        return text
    }

    fun validateFullSearchRuntime(context: Context, paths: Paths) {
        val validationJob = JSONObject().apply {
            put("search", "full")
            put("search_ckpt", "$GUEST_ROOT/models/torch/pi3c10.pt")
            put("search_recipe", "$GUEST_ROOT/models/torch/recipe_full.json")
            put("search_device", "cpu")
            put("search_seed", 0)
            put(
                "search_nets",
                JSONObject().apply {
                    put("combat_v_net", "$GUEST_ROOT/models/torch/vp_c10.pt")
                    put("combat_w_net", "$GUEST_ROOT/models/torch/Wp3c10.pt")
                    put("macro_w_net", "$GUEST_ROOT/models/torch/Wp3c10.pt")
                }
            )
        }
        File(paths.data, "validate_job.json").writeText(validationJob.toString(2))
        File(paths.data, "validate_full_search.py").writeText(
            """
            import json
            from sts_bridge.search_torch import from_job
            from sts_bridge.shadow import env_config
            root = "$GUEST_ROOT"
            job = json.load(open(root + "/validate_job.json", encoding="utf-8"))
            meta = json.load(open(root + "/models/pi3c10/agent.json", encoding="utf-8"))
            cfg = env_config(20, meta.get("env_config"), "none", True, False)
            player = from_job(job, cfg)
            player.close()
            print("APOTHEOSIS_FULL_SEARCH_RUNTIME_OK", flush=True)
            """.trimIndent()
        )
        val output = runGuest(
            context,
            paths,
            """
            set -euo pipefail
            export PYTHONPATH=$GUEST_ROOT/python
            test -s $GUEST_ROOT/crates/sts-generated/src/cards.rs
            $GUEST_ROOT/venv/bin/python -c 'import torch, sts_env; from sts_train.encoding.card_defs import card_defs; assert torch.version.cuda is None; assert sts_env.vocab_names(); assert card_defs()'
            $GUEST_ROOT/venv/bin/python $GUEST_ROOT/validate_full_search.py
            """.trimIndent(),
            COMMAND_TIMEOUT_MS
        )
        if (!output.contains("APOTHEOSIS_FULL_SEARCH_RUNTIME_OK")) {
            throw IOException("Full-search runtime validation returned no success marker")
        }
    }
}
}GUEST_ROOT/pip-cache"
                export ENGINE_WHEEL_NAME='$ENGINE_WHEEL_NAME'
                mkdir -p "${'                echo APOTHEOSIS_STAGE:apt-update
                apt-get -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 -o Acquire::Retries=2 update
                echo APOTHEOSIS_STAGE:apt-install
                apt-get -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 -o Acquire::Retries=2 install -y --no-install-recommends python3-venv python3-pip ca-certificates libgomp1
                echo APOTHEOSIS_STAGE:venv
                if [ ! -x ${'$'}GUEST_ROOT/venv/bin/python ]; then python3 -m venv ${'$'}GUEST_ROOT/venv; fi
                echo APOTHEOSIS_STAGE:pip-upgrade
                ${'$'}GUEST_ROOT/venv/bin/python -m pip install --retries 3 --timeout 30 --upgrade pip
                echo APOTHEOSIS_STAGE:numpy
                ${'$'}GUEST_ROOT/venv/bin/python -m pip install --retries 3 --timeout 30 'numpy>=2.0'
                echo APOTHEOSIS_STAGE:torch
                ${'$'}GUEST_ROOT/venv/bin/python -m pip install --retries 3 --timeout 30 'torch==2.13.0+cpu' \
                  --index-url https://download.pytorch.org/whl/cpu \
                  --extra-index-url https://pypi.org/simple
                echo APOTHEOSIS_STAGE:engine
                ${'$'}GUEST_ROOT/venv/bin/python -m pip install --no-deps --retries 3 --timeout 30 ${'$'}GUEST_ROOT/${'$'}ENGINE_WHEEL_NAME
                echo APOTHEOSIS_STAGE:cleanup
                apt-get clean
                rm -rf /var/lib/apt/lists/*
                """.trimIndent(),
                COMMAND_TIMEOUT_MS,
                progressCallback
            )
            progressCallback?.onProgress(99, "Checking full-search models and runtime")
            validateFullSearchRuntime(appContext, paths)
            paths.readyMarker.writeText(READY_VERSION)
        }

        return paths
    }

    fun isReady(context: Context): Boolean {
        val current = paths(context.applicationContext)
        return current.readyMarker.isFile &&
            runCatching { current.readyMarker.readText() == READY_VERSION }.getOrDefault(false) &&
            File(current.rootfs, "etc/os-release").isFile &&
            File(current.rootfs, "bin/sh").exists()
    }

    fun validate(context: Context, paths: Paths) {
        validateFullSearchRuntime(context.applicationContext, paths)
    }

    fun agentCommand(context: Context, pythonHome: File, paths: Paths, jobFile: File): String {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val pythonExec = File(nativeDir, "libapotheosis_python_exec.so")
        if (!pythonExec.isFile) throw IOException("Android CPython executable is missing: $pythonExec")
        val guestJob = paths.guestPath(jobFile)
        val command = mutableListOf(
            pythonExec.absolutePath,
            "--python-home", pythonHome.absolutePath,
            "-m", "sts_bridge.proot_wrapper",
            "--native-lib-dir", nativeDir.absolutePath,
            "--prefix", paths.prefix.absolutePath,
            "--home", paths.home.absolutePath,
            "--cache", paths.cache.absolutePath,
            "--package", context.packageName,
            "--data-root", paths.data.absolutePath
        )
        val dns = dnsServers(context)
        if (dns.isNotBlank()) {
            command += listOf("--dns-servers", dns)
        }
        command += listOf("--job", guestJob)
        return command.joinToString(" ")
    }

    private fun reportProgress(
        callback: StartupProgressCallback?,
        percent: Int,
        message: String
    ) {
        if (callback == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            callback.onProgress(percent, message)
        } else {
            mainHandler.post { callback.onProgress(percent, message) }
        }
    }

    private fun dnsServers(context: Context): String {
        return try {
            val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return ""
            val network = connectivity.activeNetwork ?: return ""
            connectivity.getLinkProperties(network)?.dnsServers
                ?.mapNotNull { it.hostAddress?.substringBefore('%') }
                ?.filter { it.isNotBlank() }
                ?.distinct()
                ?.joinToString(",")
                .orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    fun paths(context: Context): Paths {
        val root = File(context.filesDir, "apotheosis-proot")
        val prefix = File(root, "usr")
        val home = File(root, "home")
        val cache = File(context.cacheDir, "apotheosis-proot")
        val data = File(root, "data")
        return Paths(
            root = root,
            prefix = prefix,
            home = home,
            cache = cache,
            data = data,
            rootfs = File(prefix, "var/lib/pr/containers/$DISTRO/rootfs"),
            readyMarker = File(data, ".linux-runtime-ready")
        )
    }

    private fun ensureNativeBinaries(context: Context) {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        for (name in listOf("libpr-cli.so", "libproot.so", "libproot-loader.so", "libapotheosis_python_exec.so")) {
            if (!File(nativeDir, name).isFile) {
                throw IOException("Required Android native runtime is missing: ${File(nativeDir, name)}")
            }
        }
    }

    private fun ensureDirectories(paths: Paths) {
        // The bundled PRoot launcher also binds filesDir/cache internally.
        // Android does not guarantee this directory exists, so create it
        // before invoking libpr-cli.so.
        val prootInternalCache = File(paths.root.parentFile, "cache")
        for (directory in listOf(paths.root, paths.prefix, paths.home, paths.cache, paths.data, prootInternalCache)) {
            if (!directory.exists() && !directory.mkdirs()) {
                throw IOException("Unable to create PRoot runtime directory: $directory")
            }
        }
    }

    private fun ensureFreeSpace(context: Context) {
        val available = StatFs(context.filesDir.absolutePath).availableBytes
        if (available < MIN_FREE_BYTES) {
            throw IOException(
                "The full-search Linux runtime needs about 2 GB of free app storage; " +
                    "available: ${available / (1024 * 1024)} MB"
            )
        }
    }

    private fun stagePythonSources(pythonHome: File, paths: Paths) {
        val sitePackages = File(pythonHome, "site-packages")
        for (packageName in listOf("sts_bridge", "sts_train")) {
            val source = File(sitePackages, packageName)
            val target = File(paths.data, "python/$packageName")
            if (!source.isDirectory) {
                throw IOException("Apotheosis Python package is missing: $source")
            }
            if (!source.copyRecursively(target, overwrite = true)) {
                throw IOException("Unable to stage Apotheosis Python package: $packageName")
            }
        }

        val sourceModel = File(pythonHome, "models/pi3c10")
        val targetModel = File(paths.data, "models/pi3c10")
        if (!sourceModel.isDirectory || !File(sourceModel, "agent.json").isFile ||
            !File(sourceModel, "agent.npz").isFile
        ) {
            throw IOException("The pi3c10 NumPy policy export is missing from $pythonHome")
        }
        if (!sourceModel.copyRecursively(targetModel, overwrite = true)) {
            throw IOException("Unable to stage the pi3c10 policy export")
        }
        File(paths.data, "models/torch").mkdirs()
        File(paths.data, "runs").mkdirs()
    }

    private fun stageEngineWheel(context: Context, paths: Paths) {
        copyAsset(context, "apotheosis-linux/$ENGINE_WHEEL_NAME", File(paths.data, ENGINE_WHEEL_NAME))
    }

    private fun stageRecipe(context: Context, paths: Paths) {
        copyAsset(
            context,
            "apotheosis-linux/recipe_full.json",
            File(paths.data, "models/torch/recipe_full.json")
        )
    }

    private fun stageGeneratedCardDefinitions(context: Context, paths: Paths) {
        // sts_train.encoding.card_defs reads this generated upstream source file at runtime.
        // It is not part of the Python wheel, so ship the exact file from the pinned source checkout.
        copyAsset(
            context,
            "apotheosis-linux/crates/sts-generated/src/cards.rs",
            File(paths.data, "crates/sts-generated/src/cards.rs")
        )
    }

    private fun copyAsset(context: Context, assetPath: String, target: File) {
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("Unable to create asset destination: $parent")
        }
        val temporary = File(target.parentFile, target.name + ".tmp")
        try {
            context.assets.open(assetPath).use { input ->
                FileOutputStream(temporary).use { output -> input.copyTo(output) }
            }
            if (target.exists() && !target.delete()) {
                throw IOException("Unable to replace staged asset: $target")
            }
            if (!temporary.renameTo(target)) {
                throw IOException("Unable to move staged asset into place: $target")
            }
        } catch (error: Exception) {
            temporary.delete()
            if (error is IOException) throw error
            throw IOException("Unable to stage APK asset $assetPath: ${error.message}", error)
        }
    }

    private fun ensureWeights(paths: Paths, progressCallback: StartupProgressCallback?) {
        val targetDir = File(paths.data, "models/torch")
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IOException("Unable to create full-search model directory: $targetDir")
        }
        val total = weights.size
        for ((index, weight) in weights.withIndex()) {
            val target = File(targetDir, weight.name)
            if (target.isFile && sha256(target) == weight.sha256) continue
            progressCallback?.onProgress(
                98,
                "Downloading full-search model ${index + 1}/$total: ${weight.name}"
            )
            downloadWeight(weight, target)
        }
    }

    private fun downloadWeight(weight: Weight, target: File) {
        val url = URL(
            "https://github.com/StS-Apotheosis/Apotheosis/releases/download/v1.3.0/${weight.name}"
        )
        val temporary = File(target.parentFile, target.name + ".download")
        val connection = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 120_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "SlayTheAmethyst-Apotheosis")
        }
        try {
            connection.connect()
            connection.inputStream.use { input ->
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        if (Thread.currentThread().isInterrupted) {
                            throw IOException("Full-search model download cancelled")
                        }
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }
            val actual = sha256(temporary)
            if (actual != weight.sha256) {
                throw IOException("SHA-256 mismatch for ${weight.name}: $actual")
            }
            if (target.exists() && !target.delete()) {
                throw IOException("Unable to replace incomplete model file: $target")
            }
            if (!temporary.renameTo(target)) {
                throw IOException("Unable to install downloaded model file: $target")
            }
        } catch (error: Exception) {
            temporary.delete()
            if (error is IOException) throw error
            throw IOException("Unable to download ${weight.name}: ${error.message}", error)
        } finally {
            connection.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { byte ->
            "%02x".format(byte.toInt() and 0xff)
        }
    }

    private fun runGuest(
        context: Context,
        paths: Paths,
        script: String,
        timeoutMs: Long,
        progressCallback: StartupProgressCallback? = null
    ): String {
        // PRoot's login environment is not guaranteed to preserve host-side
        // variables. Define the guest mount explicitly for every guest script.
        val guestScript = "export GUEST_ROOT='$GUEST_ROOT'\n" + script
        return runPrCli(
            context,
            paths,
            listOf(
                "login", DISTRO, "--user", "root",
                "--custom-bind", "${paths.data.absolutePath}:$GUEST_ROOT",
                "--", "/bin/bash", "-lc", guestScript
            ),
            timeoutMs,
            progressCallback
        )
    }

    private fun runPrCli(
        context: Context,
        paths: Paths,
        args: List<String>,
        timeoutMs: Long,
        progressCallback: StartupProgressCallback? = null
    ): String {
        val executable = File(context.applicationInfo.nativeLibraryDir, "libpr-cli.so")
        val command = listOf(executable.absolutePath) + args
        val builder = ProcessBuilder(command).redirectErrorStream(true)
        val environment = builder.environment()
        environment["APP_PREFIX"] = paths.prefix.absolutePath
        environment["APP_HOME"] = paths.home.absolutePath
        environment["APP_PACKAGE"] = context.packageName
        environment["PROOT_NO_SECCOMP"] = "1"
        environment["PROOT_TMP_DIR"] = paths.cache.absolutePath
        environment["TMPDIR"] = paths.cache.absolutePath
        environment["HOME"] = paths.home.absolutePath
        environment["PATH"] = "${paths.prefix.absolutePath}/bin:/system/bin:/system/xbin"
        environment["LANG"] = "C.UTF-8"
        environment["TERM"] = "xterm-256color"
        val dns = dnsServers(context)
        if (dns.isNotBlank()) environment["APP_DNS_SERVERS"] = dns
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val existingLibraryPath = environment["LD_LIBRARY_PATH"].orEmpty()
        environment["LD_LIBRARY_PATH"] = (existingLibraryPath.split(File.pathSeparator) + nativeDir)
            .filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)

        val logFile = File(paths.root, "setup.log")
        if (logFile.isFile && logFile.length() > MAX_SETUP_LOG_BYTES) {
            val previous = File(paths.root, "setup.previous.log")
            runCatching { previous.delete() }
            runCatching { logFile.renameTo(previous) }
        }
        val output = StringBuilder()
        val process = try {
            builder.start()
        } catch (error: IOException) {
            throw IOException("Unable to start PRoot command: ${error.message}", error)
        }
        val reader = Thread {
            process.inputStream.bufferedReader().use { input ->
                FileOutputStream(logFile, true).bufferedWriter().use { log ->
                    while (true) {
                        val line = input.readLine() ?: break
                        synchronized(output) {
                            output.append(line).append('\n')
                            if (output.length > MAX_CAPTURED_OUTPUT_CHARS) {
                                output.delete(0, output.length - MAX_CAPTURED_OUTPUT_CHARS)
                            }
                        }
                        runCatching { log.append(line).append('\n'); log.flush() }
                        when (line.trim()) {
                            "APOTHEOSIS_STAGE:apt-update" -> reportProgress(progressCallback, 97, "正在更新 Debian 软件源…")
                            "APOTHEOSIS_STAGE:apt-install" -> reportProgress(progressCallback, 97, "正在安装 Python 系统组件…")
                            "APOTHEOSIS_STAGE:venv" -> reportProgress(progressCallback, 97, "正在创建 Python 环境…")
                            "APOTHEOSIS_STAGE:pip-upgrade" -> reportProgress(progressCallback, 98, "正在准备 Python 包管理器…")
                            "APOTHEOSIS_STAGE:numpy" -> reportProgress(progressCallback, 98, "正在安装 NumPy…")
                            "APOTHEOSIS_STAGE:torch" -> reportProgress(progressCallback, 98, "正在下载并安装 PyTorch CPU（完整搜索必需）…")
                            "APOTHEOSIS_STAGE:engine" -> reportProgress(progressCallback, 98, "正在安装 Apotheosis 搜索引擎…")
                            "APOTHEOSIS_STAGE:cleanup" -> reportProgress(progressCallback, 99, "正在整理运行环境…")
                        }
                    }
                }
            }
        }.apply {
            name = "Apotheosis-PRoot-output"
            isDaemon = true
            start()
        }

        val completed = try {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            throw IOException("PRoot setup was interrupted", error)
        }
        if (!completed) {
            process.destroyForcibly()
            process.waitFor()
            reader.join(5_000)
            throw IOException("PRoot command timed out after ${timeoutMs / 60_000} minutes; live log: ${logFile.absolutePath}")
        }
        reader.join(10_000)
        val text = synchronized(output) { output.toString() }
        val exitCode = process.exitValue()
        MemoryDiagnosticsLogger.logEvent(
            context,
            "apotheosis_proot_command",
            mapOf(
                "command" to args.take(3).joinToString(" "),
                "exitCode" to exitCode.toString(),
                "outputTail" to text.takeLast(3000)
            ),
            includeMemorySnapshot = false
        )
        if (exitCode != 0) {
            throw IOException(
                "PRoot command failed with exit ${process.exitValue()}; see ${logFile.absolutePath}: " +
                    text.takeLast(4_000)
            )
        }
        return text
    }

    fun validateFullSearchRuntime(context: Context, paths: Paths) {
        val validationJob = JSONObject().apply {
            put("search", "full")
            put("search_ckpt", "$GUEST_ROOT/models/torch/pi3c10.pt")
            put("search_recipe", "$GUEST_ROOT/models/torch/recipe_full.json")
            put("search_device", "cpu")
            put("search_seed", 0)
            put(
                "search_nets",
                JSONObject().apply {
                    put("combat_v_net", "$GUEST_ROOT/models/torch/vp_c10.pt")
                    put("combat_w_net", "$GUEST_ROOT/models/torch/Wp3c10.pt")
                    put("macro_w_net", "$GUEST_ROOT/models/torch/Wp3c10.pt")
                }
            )
        }
        File(paths.data, "validate_job.json").writeText(validationJob.toString(2))
        File(paths.data, "validate_full_search.py").writeText(
            """
            import json
            from sts_bridge.search_torch import from_job
            from sts_bridge.shadow import env_config
            root = "$GUEST_ROOT"
            job = json.load(open(root + "/validate_job.json", encoding="utf-8"))
            meta = json.load(open(root + "/models/pi3c10/agent.json", encoding="utf-8"))
            cfg = env_config(20, meta.get("env_config"), "none", True, False)
            player = from_job(job, cfg)
            player.close()
            print("APOTHEOSIS_FULL_SEARCH_RUNTIME_OK", flush=True)
            """.trimIndent()
        )
        val output = runGuest(
            context,
            paths,
            """
            set -euo pipefail
            export PYTHONPATH=$GUEST_ROOT/python
            test -s $GUEST_ROOT/crates/sts-generated/src/cards.rs
            $GUEST_ROOT/venv/bin/python -c 'import torch, sts_env; from sts_train.encoding.card_defs import card_defs; assert torch.version.cuda is None; assert sts_env.vocab_names(); assert card_defs()'
            $GUEST_ROOT/venv/bin/python $GUEST_ROOT/validate_full_search.py
            """.trimIndent(),
            COMMAND_TIMEOUT_MS
        )
        if (!output.contains("APOTHEOSIS_FULL_SEARCH_RUNTIME_OK")) {
            throw IOException("Full-search runtime validation returned no success marker")
        }
    }
}
}PIP_CACHE_DIR"
                echo APOTHEOSIS_STAGE:apt-update
                apt-get -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 -o Acquire::Retries=2 update
                echo APOTHEOSIS_STAGE:apt-install
                apt-get -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 -o Acquire::Retries=2 install -y --no-install-recommends python3-venv python3-pip ca-certificates libgomp1
                echo APOTHEOSIS_STAGE:venv
                if [ ! -x ${'$'}GUEST_ROOT/venv/bin/python ]; then python3 -m venv ${'$'}GUEST_ROOT/venv; fi
                echo APOTHEOSIS_STAGE:pip-upgrade
                ${'$'}GUEST_ROOT/venv/bin/python -m pip install --retries 3 --timeout 30 --upgrade pip
                echo APOTHEOSIS_STAGE:numpy
                ${'$'}GUEST_ROOT/venv/bin/python -m pip install --retries 3 --timeout 30 'numpy>=2.0'
                echo APOTHEOSIS_STAGE:torch
                ${'$'}GUEST_ROOT/venv/bin/python -m pip install --retries 3 --timeout 30 'torch==2.13.0+cpu' \
                  --index-url https://download.pytorch.org/whl/cpu \
                  --extra-index-url https://pypi.org/simple
                echo APOTHEOSIS_STAGE:engine
                ${'$'}GUEST_ROOT/venv/bin/python -m pip install --no-deps --retries 3 --timeout 30 ${'$'}GUEST_ROOT/${'$'}ENGINE_WHEEL_NAME
                echo APOTHEOSIS_STAGE:cleanup
                apt-get clean
                rm -rf /var/lib/apt/lists/*
                """.trimIndent(),
                COMMAND_TIMEOUT_MS,
                progressCallback
            )
            progressCallback?.onProgress(99, "Checking full-search models and runtime")
            validateFullSearchRuntime(appContext, paths)
            paths.readyMarker.writeText(READY_VERSION)
        }

        return paths
    }

    fun isReady(context: Context): Boolean {
        val current = paths(context.applicationContext)
        return current.readyMarker.isFile &&
            runCatching { current.readyMarker.readText() == READY_VERSION }.getOrDefault(false) &&
            File(current.rootfs, "etc/os-release").isFile &&
            File(current.rootfs, "bin/sh").exists()
    }

    fun validate(context: Context, paths: Paths) {
        validateFullSearchRuntime(context.applicationContext, paths)
    }

    fun agentCommand(context: Context, pythonHome: File, paths: Paths, jobFile: File): String {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val pythonExec = File(nativeDir, "libapotheosis_python_exec.so")
        if (!pythonExec.isFile) throw IOException("Android CPython executable is missing: $pythonExec")
        val guestJob = paths.guestPath(jobFile)
        val command = mutableListOf(
            pythonExec.absolutePath,
            "--python-home", pythonHome.absolutePath,
            "-m", "sts_bridge.proot_wrapper",
            "--native-lib-dir", nativeDir.absolutePath,
            "--prefix", paths.prefix.absolutePath,
            "--home", paths.home.absolutePath,
            "--cache", paths.cache.absolutePath,
            "--package", context.packageName,
            "--data-root", paths.data.absolutePath
        )
        val dns = dnsServers(context)
        if (dns.isNotBlank()) {
            command += listOf("--dns-servers", dns)
        }
        command += listOf("--job", guestJob)
        return command.joinToString(" ")
    }

    private fun reportProgress(
        callback: StartupProgressCallback?,
        percent: Int,
        message: String
    ) {
        if (callback == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            callback.onProgress(percent, message)
        } else {
            mainHandler.post { callback.onProgress(percent, message) }
        }
    }

    private fun dnsServers(context: Context): String {
        return try {
            val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return ""
            val network = connectivity.activeNetwork ?: return ""
            connectivity.getLinkProperties(network)?.dnsServers
                ?.mapNotNull { it.hostAddress?.substringBefore('%') }
                ?.filter { it.isNotBlank() }
                ?.distinct()
                ?.joinToString(",")
                .orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    fun paths(context: Context): Paths {
        val root = File(context.filesDir, "apotheosis-proot")
        val prefix = File(root, "usr")
        val home = File(root, "home")
        val cache = File(context.cacheDir, "apotheosis-proot")
        val data = File(root, "data")
        return Paths(
            root = root,
            prefix = prefix,
            home = home,
            cache = cache,
            data = data,
            rootfs = File(prefix, "var/lib/pr/containers/$DISTRO/rootfs"),
            readyMarker = File(data, ".linux-runtime-ready")
        )
    }

    private fun ensureNativeBinaries(context: Context) {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        for (name in listOf("libpr-cli.so", "libproot.so", "libproot-loader.so", "libapotheosis_python_exec.so")) {
            if (!File(nativeDir, name).isFile) {
                throw IOException("Required Android native runtime is missing: ${File(nativeDir, name)}")
            }
        }
    }

    private fun ensureDirectories(paths: Paths) {
        // The bundled PRoot launcher also binds filesDir/cache internally.
        // Android does not guarantee this directory exists, so create it
        // before invoking libpr-cli.so.
        val prootInternalCache = File(paths.root.parentFile, "cache")
        for (directory in listOf(paths.root, paths.prefix, paths.home, paths.cache, paths.data, prootInternalCache)) {
            if (!directory.exists() && !directory.mkdirs()) {
                throw IOException("Unable to create PRoot runtime directory: $directory")
            }
        }
    }

    private fun ensureFreeSpace(context: Context) {
        val available = StatFs(context.filesDir.absolutePath).availableBytes
        if (available < MIN_FREE_BYTES) {
            throw IOException(
                "The full-search Linux runtime needs about 2 GB of free app storage; " +
                    "available: ${available / (1024 * 1024)} MB"
            )
        }
    }

    private fun stagePythonSources(pythonHome: File, paths: Paths) {
        val sitePackages = File(pythonHome, "site-packages")
        for (packageName in listOf("sts_bridge", "sts_train")) {
            val source = File(sitePackages, packageName)
            val target = File(paths.data, "python/$packageName")
            if (!source.isDirectory) {
                throw IOException("Apotheosis Python package is missing: $source")
            }
            if (!source.copyRecursively(target, overwrite = true)) {
                throw IOException("Unable to stage Apotheosis Python package: $packageName")
            }
        }

        val sourceModel = File(pythonHome, "models/pi3c10")
        val targetModel = File(paths.data, "models/pi3c10")
        if (!sourceModel.isDirectory || !File(sourceModel, "agent.json").isFile ||
            !File(sourceModel, "agent.npz").isFile
        ) {
            throw IOException("The pi3c10 NumPy policy export is missing from $pythonHome")
        }
        if (!sourceModel.copyRecursively(targetModel, overwrite = true)) {
            throw IOException("Unable to stage the pi3c10 policy export")
        }
        File(paths.data, "models/torch").mkdirs()
        File(paths.data, "runs").mkdirs()
    }

    private fun stageEngineWheel(context: Context, paths: Paths) {
        copyAsset(context, "apotheosis-linux/$ENGINE_WHEEL_NAME", File(paths.data, ENGINE_WHEEL_NAME))
    }

    private fun stageRecipe(context: Context, paths: Paths) {
        copyAsset(
            context,
            "apotheosis-linux/recipe_full.json",
            File(paths.data, "models/torch/recipe_full.json")
        )
    }

    private fun stageGeneratedCardDefinitions(context: Context, paths: Paths) {
        // sts_train.encoding.card_defs reads this generated upstream source file at runtime.
        // It is not part of the Python wheel, so ship the exact file from the pinned source checkout.
        copyAsset(
            context,
            "apotheosis-linux/crates/sts-generated/src/cards.rs",
            File(paths.data, "crates/sts-generated/src/cards.rs")
        )
    }

    private fun copyAsset(context: Context, assetPath: String, target: File) {
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("Unable to create asset destination: $parent")
        }
        val temporary = File(target.parentFile, target.name + ".tmp")
        try {
            context.assets.open(assetPath).use { input ->
                FileOutputStream(temporary).use { output -> input.copyTo(output) }
            }
            if (target.exists() && !target.delete()) {
                throw IOException("Unable to replace staged asset: $target")
            }
            if (!temporary.renameTo(target)) {
                throw IOException("Unable to move staged asset into place: $target")
            }
        } catch (error: Exception) {
            temporary.delete()
            if (error is IOException) throw error
            throw IOException("Unable to stage APK asset $assetPath: ${error.message}", error)
        }
    }

    private fun ensureWeights(paths: Paths, progressCallback: StartupProgressCallback?) {
        val targetDir = File(paths.data, "models/torch")
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IOException("Unable to create full-search model directory: $targetDir")
        }
        val total = weights.size
        for ((index, weight) in weights.withIndex()) {
            val target = File(targetDir, weight.name)
            if (target.isFile && sha256(target) == weight.sha256) continue
            progressCallback?.onProgress(
                98,
                "Downloading full-search model ${index + 1}/$total: ${weight.name}"
            )
            downloadWeight(weight, target)
        }
    }

    private fun downloadWeight(weight: Weight, target: File) {
        val url = URL(
            "https://github.com/StS-Apotheosis/Apotheosis/releases/download/v1.3.0/${weight.name}"
        )
        val temporary = File(target.parentFile, target.name + ".download")
        val connection = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 120_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "SlayTheAmethyst-Apotheosis")
        }
        try {
            connection.connect()
            connection.inputStream.use { input ->
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        if (Thread.currentThread().isInterrupted) {
                            throw IOException("Full-search model download cancelled")
                        }
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }
            val actual = sha256(temporary)
            if (actual != weight.sha256) {
                throw IOException("SHA-256 mismatch for ${weight.name}: $actual")
            }
            if (target.exists() && !target.delete()) {
                throw IOException("Unable to replace incomplete model file: $target")
            }
            if (!temporary.renameTo(target)) {
                throw IOException("Unable to install downloaded model file: $target")
            }
        } catch (error: Exception) {
            temporary.delete()
            if (error is IOException) throw error
            throw IOException("Unable to download ${weight.name}: ${error.message}", error)
        } finally {
            connection.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { byte ->
            "%02x".format(byte.toInt() and 0xff)
        }
    }

    private fun runGuest(
        context: Context,
        paths: Paths,
        script: String,
        timeoutMs: Long,
        progressCallback: StartupProgressCallback? = null
    ): String {
        // PRoot's login environment is not guaranteed to preserve host-side
        // variables. Define the guest mount explicitly for every guest script.
        val guestScript = "export GUEST_ROOT='$GUEST_ROOT'\n" + script
        return runPrCli(
            context,
            paths,
            listOf(
                "login", DISTRO, "--user", "root",
                "--custom-bind", "${paths.data.absolutePath}:$GUEST_ROOT",
                "--", "/bin/bash", "-lc", guestScript
            ),
            timeoutMs,
            progressCallback
        )
    }

    private fun runPrCli(
        context: Context,
        paths: Paths,
        args: List<String>,
        timeoutMs: Long,
        progressCallback: StartupProgressCallback? = null
    ): String {
        val executable = File(context.applicationInfo.nativeLibraryDir, "libpr-cli.so")
        val command = listOf(executable.absolutePath) + args
        val builder = ProcessBuilder(command).redirectErrorStream(true)
        val environment = builder.environment()
        environment["APP_PREFIX"] = paths.prefix.absolutePath
        environment["APP_HOME"] = paths.home.absolutePath
        environment["APP_PACKAGE"] = context.packageName
        environment["PROOT_NO_SECCOMP"] = "1"
        environment["PROOT_TMP_DIR"] = paths.cache.absolutePath
        environment["TMPDIR"] = paths.cache.absolutePath
        environment["HOME"] = paths.home.absolutePath
        environment["PATH"] = "${paths.prefix.absolutePath}/bin:/system/bin:/system/xbin"
        environment["LANG"] = "C.UTF-8"
        environment["TERM"] = "xterm-256color"
        val dns = dnsServers(context)
        if (dns.isNotBlank()) environment["APP_DNS_SERVERS"] = dns
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val existingLibraryPath = environment["LD_LIBRARY_PATH"].orEmpty()
        environment["LD_LIBRARY_PATH"] = (existingLibraryPath.split(File.pathSeparator) + nativeDir)
            .filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)

        val logFile = File(paths.root, "setup.log")
        if (logFile.isFile && logFile.length() > MAX_SETUP_LOG_BYTES) {
            val previous = File(paths.root, "setup.previous.log")
            runCatching { previous.delete() }
            runCatching { logFile.renameTo(previous) }
        }
        val output = StringBuilder()
        val process = try {
            builder.start()
        } catch (error: IOException) {
            throw IOException("Unable to start PRoot command: ${error.message}", error)
        }
        val reader = Thread {
            process.inputStream.bufferedReader().use { input ->
                FileOutputStream(logFile, true).bufferedWriter().use { log ->
                    while (true) {
                        val line = input.readLine() ?: break
                        synchronized(output) {
                            output.append(line).append('\n')
                            if (output.length > MAX_CAPTURED_OUTPUT_CHARS) {
                                output.delete(0, output.length - MAX_CAPTURED_OUTPUT_CHARS)
                            }
                        }
                        runCatching { log.append(line).append('\n'); log.flush() }
                        when (line.trim()) {
                            "APOTHEOSIS_STAGE:apt-update" -> reportProgress(progressCallback, 97, "正在更新 Debian 软件源…")
                            "APOTHEOSIS_STAGE:apt-install" -> reportProgress(progressCallback, 97, "正在安装 Python 系统组件…")
                            "APOTHEOSIS_STAGE:venv" -> reportProgress(progressCallback, 97, "正在创建 Python 环境…")
                            "APOTHEOSIS_STAGE:pip-upgrade" -> reportProgress(progressCallback, 98, "正在准备 Python 包管理器…")
                            "APOTHEOSIS_STAGE:numpy" -> reportProgress(progressCallback, 98, "正在安装 NumPy…")
                            "APOTHEOSIS_STAGE:torch" -> reportProgress(progressCallback, 98, "正在下载并安装 PyTorch CPU（完整搜索必需）…")
                            "APOTHEOSIS_STAGE:engine" -> reportProgress(progressCallback, 98, "正在安装 Apotheosis 搜索引擎…")
                            "APOTHEOSIS_STAGE:cleanup" -> reportProgress(progressCallback, 99, "正在整理运行环境…")
                        }
                    }
                }
            }
        }.apply {
            name = "Apotheosis-PRoot-output"
            isDaemon = true
            start()
        }

        val completed = try {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            throw IOException("PRoot setup was interrupted", error)
        }
        if (!completed) {
            process.destroyForcibly()
            process.waitFor()
            reader.join(5_000)
            throw IOException("PRoot command timed out after ${timeoutMs / 60_000} minutes; live log: ${logFile.absolutePath}")
        }
        reader.join(10_000)
        val text = synchronized(output) { output.toString() }
        val exitCode = process.exitValue()
        MemoryDiagnosticsLogger.logEvent(
            context,
            "apotheosis_proot_command",
            mapOf(
                "command" to args.take(3).joinToString(" "),
                "exitCode" to exitCode.toString(),
                "outputTail" to text.takeLast(3000)
            ),
            includeMemorySnapshot = false
        )
        if (exitCode != 0) {
            throw IOException(
                "PRoot command failed with exit ${process.exitValue()}; see ${logFile.absolutePath}: " +
                    text.takeLast(4_000)
            )
        }
        return text
    }

    fun validateFullSearchRuntime(context: Context, paths: Paths) {
        val validationJob = JSONObject().apply {
            put("search", "full")
            put("search_ckpt", "$GUEST_ROOT/models/torch/pi3c10.pt")
            put("search_recipe", "$GUEST_ROOT/models/torch/recipe_full.json")
            put("search_device", "cpu")
            put("search_seed", 0)
            put(
                "search_nets",
                JSONObject().apply {
                    put("combat_v_net", "$GUEST_ROOT/models/torch/vp_c10.pt")
                    put("combat_w_net", "$GUEST_ROOT/models/torch/Wp3c10.pt")
                    put("macro_w_net", "$GUEST_ROOT/models/torch/Wp3c10.pt")
                }
            )
        }
        File(paths.data, "validate_job.json").writeText(validationJob.toString(2))
        File(paths.data, "validate_full_search.py").writeText(
            """
            import json
            from sts_bridge.search_torch import from_job
            from sts_bridge.shadow import env_config
            root = "$GUEST_ROOT"
            job = json.load(open(root + "/validate_job.json", encoding="utf-8"))
            meta = json.load(open(root + "/models/pi3c10/agent.json", encoding="utf-8"))
            cfg = env_config(20, meta.get("env_config"), "none", True, False)
            player = from_job(job, cfg)
            player.close()
            print("APOTHEOSIS_FULL_SEARCH_RUNTIME_OK", flush=True)
            """.trimIndent()
        )
        val output = runGuest(
            context,
            paths,
            """
            set -euo pipefail
            export PYTHONPATH=$GUEST_ROOT/python
            test -s $GUEST_ROOT/crates/sts-generated/src/cards.rs
            $GUEST_ROOT/venv/bin/python -c 'import torch, sts_env; from sts_train.encoding.card_defs import card_defs; assert torch.version.cuda is None; assert sts_env.vocab_names(); assert card_defs()'
            $GUEST_ROOT/venv/bin/python $GUEST_ROOT/validate_full_search.py
            """.trimIndent(),
            COMMAND_TIMEOUT_MS
        )
        if (!output.contains("APOTHEOSIS_FULL_SEARCH_RUNTIME_OK")) {
            throw IOException("Full-search runtime validation returned no success marker")
        }
    }
}
