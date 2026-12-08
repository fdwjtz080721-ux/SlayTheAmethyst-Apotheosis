#include <jni.h>
#include <Python.h>

JNIEXPORT jstring JNICALL
Java_io_stamethyst_backend_ai_ApotheosisPythonRuntime_nativeVersion(
    JNIEnv *env,
    jclass clazz
) {
    (void)clazz;
    const char *version = Py_GetVersion();
    if (version == NULL) {
        version = "CPython version unavailable";
    }
    return (*env)->NewStringUTF(env, version);
}
