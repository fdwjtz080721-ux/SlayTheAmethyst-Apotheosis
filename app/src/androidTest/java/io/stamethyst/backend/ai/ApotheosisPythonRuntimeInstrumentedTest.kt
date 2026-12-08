package io.stamethyst.backend.ai

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ApotheosisPythonRuntimeInstrumentedTest {
    @Test
    fun initializesEmbeddedPythonAndImportsAndroidStandardLibrary() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val version = ApotheosisPythonRuntime.smokeTest(context)
        assertTrue("Unexpected CPython version: $version", version.startsWith("3.14."))
    }
}
