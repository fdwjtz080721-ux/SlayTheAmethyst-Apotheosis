package io.stamethyst.backend.ai

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class ApotheosisPythonRuntimeInstrumentedTest {
    @Test
    fun initializesEmbeddedPythonInsideGameProcess() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val connected = CountDownLatch(1)
        val binderRef = AtomicReference<ApotheosisPythonRuntimeTestService.LocalBinder?>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                binderRef.set(service as ApotheosisPythonRuntimeTestService.LocalBinder)
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) = Unit
        }

        val bound = context.bindService(
            Intent(context, ApotheosisPythonRuntimeTestService::class.java),
            connection,
            Context.BIND_AUTO_CREATE,
        )
        assertTrue("Could not bind CPython test service in :game process", bound)
        try {
            assertTrue("Timed out waiting for :game process service", connected.await(60, TimeUnit.SECONDS))
            val version = checkNotNull(binderRef.get()).smokeTest()
            assertTrue("Unexpected CPython version: $version", version.startsWith("3.14."))
            assertTrue("CPython child process did not pass its smoke test: $version", version.contains("|child=3.14."))
        } finally {
            context.unbindService(connection)
        }
    }
}
