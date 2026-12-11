package io.stamethyst.backend.diag

import android.content.Context
import io.stamethyst.config.RuntimePaths
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/**
 * Captures the Apotheosis bootstrap tags for the complete JVM/game lifetime.
 *
 * This deliberately does not depend on the package-PID polling capture service: the agent is a
 * short-lived app_process child and its bootstrap output must be captured before it can exit.
 */
internal object ApotheosisLogcatCapture {
    private const val MAX_BYTES_PER_FILE = 2L * 1024L * 1024L
    private const val MAX_FILES = 3

    @Volatile
    private var process: Process? = null

    @Volatile
    private var readerThread: Thread? = null

    @Volatile
    private var writer: RollingTextLogWriter? = null

    @Volatile
    private var stopRequested = false

    @Synchronized
    fun start(context: Context) {
        stop()
        stopRequested = false
        val outputFile = RuntimePaths.apotheosisLogcatCaptureLog(context.applicationContext)
        val logWriter = runCatching {
            RollingTextLogWriter(outputFile, MAX_BYTES_PER_FILE, MAX_FILES)
        }.getOrElse {
            android.util.Log.e("ApotheosisPython", "Cannot create Apotheosis logcat capture: ${it.message}", it)
            return
        }
        writer = logWriter
        logWriter.appendLine("=== Apotheosis logcat capture started; buffers=main,system,crash; tags=ApotheosisAgentMain,ApotheosisPython,libapotheosis_python_exec,libc,DEBUG,AndroidRuntime ===")

        val command = listOf(
            "logcat",
            "-v", "threadtime",
            "-b", "main,system,crash",
            "ApotheosisAgentMain:I",
            "ApotheosisPython:I",
            "libapotheosis_python_exec:I",
            "libc:E",
            "DEBUG:E",
            "AndroidRuntime:E",
            "*:S"
        )
        val started = try {
            ProcessBuilder(command).redirectErrorStream(true).start()
        } catch (error: Throwable) {
            logWriter.appendLine("=== Unable to start logcat: ${error.javaClass.simpleName}: ${error.message} ===")
            logWriter.close()
            writer = null
            return
        }
        process = started
        val thread = Thread({
            try {
                BufferedReader(
                    InputStreamReader(started.inputStream, StandardCharsets.UTF_8)
                ).use { reader ->
                    while (!stopRequested) {
                        val line = reader.readLine() ?: break
                        logWriter.appendLine(line)
                    }
                }
                if (!stopRequested) {
                    val exitCode = runCatching { started.waitFor() }.getOrDefault(-1)
                    logWriter.appendLine("=== logcat exited unexpectedly; exitCode=$exitCode ===")
                }
            } catch (error: Throwable) {
                if (!stopRequested) {
                    logWriter.appendLine("=== logcat reader failed: ${error.javaClass.simpleName}: ${error.message} ===")
                }
            } finally {
                logWriter.appendLine("=== Apotheosis logcat capture ended ===")
                logWriter.close()
                if (process === started) process = null
                if (Thread.currentThread() === readerThread) readerThread = null
                if (writer === logWriter) writer = null
            }
        }, "STS-Apotheosis-Logcat")
        thread.isDaemon = true
        readerThread = thread
        thread.start()
    }

    @Synchronized
    fun stop() {
        stopRequested = true
        val active = process
        process = null
        active?.destroy()
        val thread = readerThread
        readerThread = null
        thread?.interrupt()
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(1_000L) }
        }
        writer?.let { activeWriter ->
            runCatching {
                activeWriter.appendLine("=== Apotheosis logcat capture stopped ===")
                activeWriter.close()
            }
        }
        writer = null
    }
}
