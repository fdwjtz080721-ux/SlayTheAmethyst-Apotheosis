package io.stamethyst.backend.ai

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder

/**
 * A tiny bound service used only by the instrumentation smoke test.
 * The manifest places it in :game, so the test exercises CPython in the
 * same process that hosts the embedded game JVM without launching a game.
 */
class ApotheosisPythonRuntimeTestService : Service() {
    inner class LocalBinder : Binder() {
        fun smokeTest(): String = ApotheosisPythonRuntime.smokeTest(this@ApotheosisPythonRuntimeTestService)
    }

    private val binder = LocalBinder()

    override fun onBind(intent: Intent?): IBinder = binder
}
