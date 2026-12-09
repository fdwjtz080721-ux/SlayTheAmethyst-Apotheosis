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
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeoutException
import org.json.JSONObject

/**
 * Hosts the upstream Linux ARM64 runtime inside the launcher with PRoot.
 *
 * The Android process stays Bionic/CPython. PRoot runs a Debian ARM64
 * userspace, where the original NumPy policy and upstream self-sts-engine wheel
 * run without installing the optional PyTorch full-search stack.
 */
internal object ApotheosisLinuxRuntime {
    private const val DISTRO = "debian"
    private const val GUEST_ROOT = "/opt/apotheosis"
    private const val READY_VERSION = "debian-stable-py313-numpy-2.2.6-engine-1.3.0-greedy-v3-cpu-fix"
    private const val ENGINE_WHEEL_NAME = "self_sts_engine-1.3.0-cp311-abi3-linux_aarch64.whl"
    private const val MIN_FREE_BYTES = 2_000_000_000L
    private const val COMMAND_TIMEOUT_MS = 45L * 60L * 1000L
    private const val PROCESS_START_TIMEOUT_MS = 60L * 1000L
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

    @Synchronized
    @Throws(IOException::class)
    fun prepareForAgent(
        context: Context,
        pythonHome: File,
        progressCallback: StartupProgressCallback? = null
    ): Paths {
        val appContext = context.applicationContext
        val paths = paths(appContext)
        logSetupEvent(paths, "prepare_enter")
        logSetupEvent(paths, "native_binaries_check_start")
        ensureNativeBinaries(appContext)
        logSetupEvent(paths, "native_binaries_check_complete")
        logSetupEvent(paths, "directories_prepare_start")
        ensureDirectories(paths)
        logSetupEvent(paths, "directories_prepare_complete")
        val rootfsReady = File(paths.rootfs, "etc/os-release").isFile && File(paths.rootfs, "bin/sh").exists()
        val setupNeeded = !rootfsReady || !paths.readyMarker.isFile || paths.readyMarker.readText() != READY_VERSION
        if (setupNeeded) ensureFreeSpace(appContext)
        logSetupEvent(paths, "python_sources_stage_start")
        stagePythonSources(pythonHome, paths)
        logSetupEvent(paths, "python_sources_stage_complete")
        logSetupEvent(paths, "engine_wheel_stage_start")
        stageEngineWheel(appContext, paths)
        logSetupEvent(paths, "engine_wheel_stage_complete")

        if (!paths.rootfs.isDirectory) {
            logSetupEvent(paths, "proot_distro_install_start")
            reportProgress(progressCallback, 96, "Installing Debian ARM64 Linux runtime")
            runPrCli(appContext, paths, listOf("install", DISTRO), COMMAND_TIMEOUT_MS, progressCallback)
            logSetupEvent(paths, "proot_distro_install_complete")
        }
        if (!paths.rootfs.isDirectory) {
            throw IOException("PRoot installed no Debian rootfs at ${paths.rootfs}")
        }

        val guestMount = File(paths.rootfs, "opt/apotheosis")
        if (!guestMount.exists() && !guestMount.mkdirs()) {
            throw IOException("Unable to create PRoot bind target: $guestMount")
        }

        if (setupNeeded) {
            logSetupEvent(paths, "linux_python_setup_start")
            progressCallback?.onProgress(97, "Installing Python and NumPy runtime")
            runGuest(
                appContext,
                paths,
                """
                set -euo pipefail
                export DEBIAN_FRONTEND=noninteractive
                export PIP_CACHE_DIR="${'$'}GUEST_ROOT/pip-cache"
                export ENGINE_WHEEL_NAME='$ENGINE_WHEEL_NAME'
                mkdir -p "${'$'}PIP_CACHE_DIR"
                echo APOTHEOSIS_STAGE:apt-update
                apt-get -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 -o Acquire::Retries=2 update
                echo APOTHEOSIS_STAGE:apt-install
                apt-get -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 -o Acquire::Retries=2 install -y --no-install-recommends python3-venv python3-pip ca-certificates libgomp1
                echo APOTHEOSIS_STAGE:venv
                if [ ! -x ${'$'}GUEST_ROOT/venv/bin/python ]; then python3 -m venv ${'$'}GUEST_ROOT/venv; fi
                echo APOTHEOSIS_STAGE:pip-upgrade
                ${'$'}GUEST_ROOT/venv/bin/python -m pip install --retries 3 --timeout 30 --upgrade pip
                echo APOTHEOSIS_STAGE:numpy
                ${'$'}GUEST_ROOT/venv/bin/python -m pip install --retries 3 --timeout 30 'numpy==2.2.6'
                echo APOTHEOSIS_STAGE:engine
                ${'$'}GUEST_ROOT/venv/bin/python -m pip install --no-deps --retries 3 --timeout 30 ${'$'}GUEST_ROOT/${'$'}ENGINE_WHEEL_NAME
                echo APOTHEOSIS_STAGE:cleanup
                apt-get clean
                rm -rf /var/lib/apt/lists/*
                """.trimIndent(),
                COMMAND_TIMEOUT_MS,
                progressCallback
            )
            logSetupEvent(paths, "greedy_validation_start")
            progressCallback?.onProgress(99, "Checking Greedy AI runtime")
            validateGreedyRuntime(appContext, paths, progressCallback)
            logSetupEvent(paths, "greedy_validation_complete")
            paths.readyMarker.writeText(READY_VERSION)
            logSetupEvent(paths, "runtime_ready_marker_written")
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
        validateGreedyRuntime(context.applicationContext, paths)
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

    private fun logSetupEvent(paths: Paths, event: String) {
        val logFile = File(paths.root, "setup.log")
        val parent = logFile.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        FileOutputStream(logFile, true).bufferedWriter().use { writer ->
            writer.append(System.currentTimeMillis().toString())
                .append(" ").append(event).append('\n')
            writer.flush()
        }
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
                "The Linux AI runtime needs about 2 GB of free app storage; " +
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
            !File(sourceModel, "agent.npz").isFile ||
            !File(sourceModel, "parity.npz").isFile
        ) {
            throw IOException("The pi3c10 NumPy policy export or official parity fixture is missing from $pythonHome")
        }
        if (!sourceModel.copyRecursively(targetModel, overwrite = true)) {
            throw IOException("Unable to stage the pi3c10 policy export")
        }
        // Verify all policy inputs after copying into the PRoot bind tree.
        for (name in listOf("agent.json", "agent.npz", "parity.npz")) {
            val source = File(sourceModel, name)
            val staged = File(targetModel, name)
            if (!staged.isFile || staged.length() != source.length() ||
                sha256(staged) != sha256(source)
            ) {
                throw IOException("Staged Greedy model asset failed integrity check: $name")
            }
        }
        File(paths.data, "runs").mkdirs()

        val sourceProfile = File(pythonHome, "profile")
        val targetProfile = File(paths.data, "profile")
        for (name in listOf("profile.json", "profile.sha256", "jar.sha256")) {
            if (!File(sourceProfile, name).isFile) {
                throw IOException("Pinned Apotheosis profile asset is missing: ${File(sourceProfile, name)}")
            }
        }
        if (!sourceProfile.copyRecursively(targetProfile, overwrite = true)) {
            throw IOException("Unable to stage the pinned Apotheosis profile")
        }
    }

    fun validateGameJar(context: Context, paths: Paths, gameJar: File) {
        if (!gameJar.isFile) throw IOException("The imported Slay the Spire game JAR is missing: $gameJar")
        val stagedJar = File(paths.data, "game/desktop-1.0.jar")
        val parent = stagedJar.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("Unable to create game JAR staging directory: $parent")
        }
        gameJar.copyTo(stagedJar, overwrite = true)
        val output = runGuest(
            context,
            paths,
            """
            set -euo pipefail
            export PYTHONPATH=$GUEST_ROOT/python
            $GUEST_ROOT/venv/bin/python - <<'PY'
            from pathlib import Path
            from sts_bridge.gamedir import jar_check

            profile = Path("$GUEST_ROOT/profile")
            pinned = (profile / "jar.sha256").read_text(encoding="utf-8").split()[0]
            playable, note = jar_check(
                Path("$GUEST_ROOT/game/desktop-1.0.jar"),
                pinned=pinned,
            )
            if note:
                print("APOTHEOSIS_JAR_CHECK_NOTE:" + note, flush=True)
            if not playable:
                print("APOTHEOSIS_JAR_CHECK_REJECTED", flush=True)
                raise SystemExit(2)
            print("APOTHEOSIS_JAR_CHECK_OK", flush=True)
            PY
            """.trimIndent(),
            COMMAND_TIMEOUT_MS
        )
        if (!output.contains("APOTHEOSIS_JAR_CHECK_OK")) {
            throw IOException("Upstream Apotheosis JAR compatibility check did not complete; see ${File(paths.root, "setup.log")}")
        }
    }

    fun prepareIsolatedGameDirectory(
        context: Context,
        paths: Paths,
        gameDirectory: File
    ) {
        if (!gameDirectory.exists() && !gameDirectory.mkdirs()) {
            throw IOException("Unable to create isolated Apotheosis game directory: $gameDirectory")
        }
        val bindTarget = File(paths.data, "isolated-game")
        if (!bindTarget.exists() && !bindTarget.mkdirs()) {
            throw IOException("Unable to create isolated game bind target: $bindTarget")
        }
        val output = runGuest(
            context,
            paths,
            """
            set -euo pipefail
            export PYTHONPATH=$GUEST_ROOT/python
            $GUEST_ROOT/venv/bin/python - <<'PY'
            import json
            import shutil
            from pathlib import Path
            from sts_bridge import gamedir

            profile_dir = Path("$GUEST_ROOT/profile")
            game = Path("$GUEST_ROOT/isolated-game")
            if game.exists() and not (game / gamedir.MARKER).is_file() and any(game.iterdir()):
                raise SystemExit(f"refusing to use unmarked non-empty game directory: {game}")
            game.mkdir(parents=True, exist_ok=True)
            (game / gamedir.MARKER).write_text(
                "Apotheosis isolated game directory; generated by upstream sts_bridge.gamedir.\n",
                encoding="utf-8",
            )
            profile = gamedir.pinned_profile(profile_dir)
            prefs = gamedir.profile_prefs(profile, final_act=True)
            for name in ("saves", "runs", *gamedir.PREFS_DIRS):
                shutil.rmtree(game / name, ignore_errors=True)
            for directory in gamedir.PREFS_DIRS:
                target = game / directory
                target.mkdir(parents=True)
                for name, entries in prefs.items():
                    (target / name).write_text(
                        json.dumps(entries, indent=2), encoding="utf-8"
                    )
            display = [str(value) for value in profile["display_config"]]
            (game / "info.displayconfig").write_text(
                "".join(value + "\n" for value in display), encoding="utf-8"
            )
            (game / "home").mkdir(exist_ok=True)
            print("APOTHEOSIS_ISOLATED_PROFILE_OK", flush=True)
            PY
            """.trimIndent(),
            COMMAND_TIMEOUT_MS,
            extraBinds = listOf(gameDirectory to "$GUEST_ROOT/isolated-game")
        )
        if (!output.contains("APOTHEOSIS_ISOLATED_PROFILE_OK")) {
            throw IOException("Upstream pinned-profile setup did not complete; see ${File(paths.root, "setup.log")}")
        }
    }

    private fun stageEngineWheel(context: Context, paths: Paths) {
        copyAsset(context, "apotheosis-linux/$ENGINE_WHEEL_NAME", File(paths.data, ENGINE_WHEEL_NAME))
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
        progressCallback: StartupProgressCallback? = null,
        extraBinds: List<Pair<File, String>> = emptyList()
    ): String {
        // PRoot's login environment is not guaranteed to preserve host-side
        // variables. Define GUEST_ROOT before the caller's strict-mode script.
        // Use a literal guest path so shell expansion never depends on Android
        // ProcessBuilder environment inheritance or Kotlin interpolation.
        val guestScript = "GUEST_ROOT='/opt/apotheosis'\nexport GUEST_ROOT\n" + script
        return runPrCli(
            context,
            paths,
            buildList {
                addAll(
                    listOf(
                        "login", DISTRO, "--user", "root",
                        "--custom-bind", "${paths.data.absolutePath}:$GUEST_ROOT"
                    )
                )
                for ((source, target) in extraBinds) {
                    addAll(listOf("--custom-bind", "${source.absolutePath}:$target"))
                }
                addAll(listOf("--", "/bin/bash", "-lc", guestScript))
            },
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
        // Keep BLAS worker pools bounded on mobile ARM CPUs inside PRoot.
        environment["OPENBLAS_NUM_THREADS"] = "1"
        environment["OMP_NUM_THREADS"] = "1"
        environment["MKL_NUM_THREADS"] = "1"
        environment["NUMEXPR_NUM_THREADS"] = "1"
        environment["TERM"] = "xterm-256color"
        val dns = dnsServers(context)
        if (dns.isNotBlank()) environment["APP_DNS_SERVERS"] = dns
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val existingLibraryPath = environment["LD_LIBRARY_PATH"].orEmpty()
        environment["LD_LIBRARY_PATH"] = (existingLibraryPath.split(File.pathSeparator) + nativeDir)
            .filter { it.isNotBlank() }.distinct().joinToString(File.pathSeparator)

        val logFile = File(paths.root, "setup.log")
        logSetupEvent(paths, "pr_process_start_requested:" + args.take(4).joinToString(" "))
        reportProgress(progressCallback, 97, "正在启动 Apotheosis Linux 环境…")
        if (logFile.isFile && logFile.length() > MAX_SETUP_LOG_BYTES) {
            val previous = File(paths.root, "setup.previous.log")
            runCatching { previous.delete() }
            runCatching { logFile.renameTo(previous) }
        }
        val output = StringBuilder()
        val startTask = FutureTask<Process> { builder.start() }
        Thread(startTask, "Apotheosis-PRoot-process-start").apply {
            isDaemon = true
            start()
        }
        val process = try {
            startTask.get(PROCESS_START_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (error: TimeoutException) {
            startTask.cancel(true)
            logSetupEvent(paths, "pr_process_start_timeout_after_60s")
            throw IOException("PRoot process creation timed out after 60 seconds; see ${logFile.absolutePath}", error)
        } catch (error: Exception) {
            logSetupEvent(paths, "pr_process_start_failed:" + (error.cause?.message ?: error.message.orEmpty()))
            throw IOException("Unable to start PRoot command: ${error.cause?.message ?: error.message}", error)
        }
        logSetupEvent(paths, "pr_process_started")
        logSetupEvent(paths, "pr_output_reader_starting")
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
                        val trimmedLine = line.trim()
                        if (trimmedLine.startsWith("APOTHEOSIS_GREEDY_PARITY_PROGRESS:")) {
                            val completed = trimmedLine.substringAfter(":").substringBefore("/")
                            val total = trimmedLine.substringAfter("/").toIntOrNull()
                            val current = completed.toIntOrNull()
                            if (current != null && total != null && total > 0) {
                                reportProgress(progressCallback, 99, "正在校验模型一致性（$current/$total）…")
                            }
                        }
                        when (trimmedLine) {
                            "APOTHEOSIS_STAGE:apt-update" -> reportProgress(progressCallback, 97, "正在更新 Debian 软件源…")
                            "APOTHEOSIS_STAGE:apt-install" -> reportProgress(progressCallback, 97, "正在安装 Python 系统组件…")
                            "APOTHEOSIS_STAGE:venv" -> reportProgress(progressCallback, 97, "正在创建 Python 环境…")
                            "APOTHEOSIS_STAGE:pip-upgrade" -> reportProgress(progressCallback, 98, "正在准备 Python 包管理器…")
                            "APOTHEOSIS_STAGE:numpy" -> reportProgress(progressCallback, 98, "正在安装 NumPy…")
                            "APOTHEOSIS_STAGE:engine" -> reportProgress(progressCallback, 98, "正在安装 Apotheosis 搜索引擎…")
                            "APOTHEOSIS_STAGE:cleanup" -> reportProgress(progressCallback, 99, "正在整理运行环境…")
                            "APOTHEOSIS_STAGE:greedy-parity" -> reportProgress(progressCallback, 99, "正在校验 Greedy AI 模型…")
                            "APOTHEOSIS_STAGE:greedy-decision" -> reportProgress(progressCallback, 99, "正在测试 Greedy AI 决策…")
                        }
                    }
                }
            }
        }.apply {
            name = "Apotheosis-PRoot-output"
            isDaemon = true
            start()
        }
        logSetupEvent(paths, "pr_output_reader_started")

        val completed = try {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            throw IOException("PRoot setup was interrupted", error)
        }
        if (!completed) {
            logSetupEvent(paths, "pr_process_command_timeout")
            process.destroyForcibly()
            process.waitFor()
            reader.join(5_000)
            throw IOException("PRoot command timed out after ${timeoutMs / 60_000} minutes; live log: ${logFile.absolutePath}")
        }
        reader.join(10_000)
        val text = synchronized(output) { output.toString() }
        val exitCode = process.exitValue()
        logSetupEvent(paths, "pr_process_exited:$exitCode")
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

    fun validateGreedyRuntime(
        context: Context,
        paths: Paths,
        progressCallback: StartupProgressCallback? = null
    ) {
        logSetupEvent(paths, "greedy_validation_enter")
        reportProgress(progressCallback, 99, "正在校验 Greedy AI 模型…")
        val output = runGuest(
            context,
            paths,
            """
            set -euo pipefail
            export PYTHONPATH=$GUEST_ROOT/python
            echo APOTHEOSIS_STAGE:greedy-parity
            $GUEST_ROOT/venv/bin/python -m sts_bridge.net $GUEST_ROOT/models/pi3c10
            echo APOTHEOSIS_GREEDY_PARITY_OK
            echo APOTHEOSIS_STAGE:greedy-decision
            $GUEST_ROOT/venv/bin/python - <<'PY'
            import json
            from pathlib import Path

            import numpy as np
            import sts_env
            from sts_bridge.net import Net, model_files
            from sts_bridge.shadow import Shadow

            model = Path("$GUEST_ROOT/models/pi3c10")
            assert sts_env.vocab_names(), "sts_env native vocabularies are empty"
            net = Net.load(model)
            meta = json.loads(model_files(model)[0].read_text(encoding="utf-8"))
            shadow = Shadow(
                1, 20, env_base=meta["env_config"], stop="none",
                final_act=True, free_kill=False,
            )
            mask = np.asarray(shadow.mask(), dtype=bool)
            assert mask.any(), "initial game state has no legal actions"
            action = int(net.greedy(shadow.observation(), mask))
            assert 0 <= action < mask.size and mask[action], (
                f"Greedy selected illegal action {action}"
            )
            print(
                "APOTHEOSIS_GREEDY_DECISION_OK:"
                f"action={action}:legal={int(mask.sum())}",
                flush=True,
            )
            PY
            """.trimIndent(),
            COMMAND_TIMEOUT_MS,
            progressCallback
        )
        if (!output.contains("APOTHEOSIS_GREEDY_PARITY_OK")) {
            throw IOException("Official Apotheosis NumPy parity check did not complete; see ${File(paths.root, "setup.log")}")
        }
        if (!output.contains("APOTHEOSIS_GREEDY_DECISION_OK:")) {
            throw IOException("Greedy decision smoke test returned no success marker; see ${File(paths.root, "setup.log")}")
        }
        reportProgress(progressCallback, 99, "Greedy AI 运行环境检查完成")
    }
}
