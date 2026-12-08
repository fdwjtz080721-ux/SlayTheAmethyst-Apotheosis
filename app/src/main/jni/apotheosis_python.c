#include <jni.h>
#include <Python.h>
#include <stdio.h>

static void throw_runtime_exception(JNIEnv *env, const char *message) {
    jclass exception_class = (*env)->FindClass(env, "java/lang/RuntimeException");
    if (exception_class != NULL) {
        (*env)->ThrowNew(env, exception_class, message);
    }
}

static int run_python_smoke(JNIEnv *env) {
    static const char *smoke_code =
        "import encodings, json, os, socket, ssl, sys, threading, time\n"
        "assert sys.version_info[:2] == (3, 14), sys.version\n"
        "assert os.path.isfile(os.path.join(sys.prefix, 'lib', 'python3.14', 'os.py'))\n"
        "assert socket.socket is not None and ssl.OPENSSL_VERSION\n";

    if (!Py_IsInitialized()) {
        throw_runtime_exception(env, "CPython was not initialized");
        return -1;
    }

    if (PyRun_SimpleString(smoke_code) != 0) {
        PyErr_Print();
        throw_runtime_exception(env, "CPython initialized, but standard-library smoke imports failed; see python.stderr in logcat");
        return -1;
    }
    return 0;
}

JNIEXPORT jstring JNICALL
Java_io_stamethyst_backend_ai_ApotheosisPythonRuntime_nativeSmokeTest(
    JNIEnv *env,
    jclass clazz,
    jstring home
) {
    (void)clazz;
    const char *home_utf8 = (*env)->GetStringUTFChars(env, home, NULL);
    if (home_utf8 == NULL) {
        return NULL;
    }

    if (!Py_IsInitialized()) {
        PyConfig config;
        PyConfig_InitPythonConfig(&config);
        config.install_signal_handlers = 0;
        config.use_environment = 0;
        config.user_site_directory = 0;
        config.write_bytecode = 0;

        char *argv[] = {"apotheosis", NULL};
        PyStatus status = PyConfig_SetBytesArgv(&config, 1, argv);
        if (!PyStatus_Exception(status)) {
            status = PyConfig_SetBytesString(&config, &config.home, home_utf8);
        }
        if (!PyStatus_Exception(status)) {
            status = Py_InitializeFromConfig(&config);
        }
        PyConfig_Clear(&config);
        (*env)->ReleaseStringUTFChars(env, home, home_utf8);

        if (PyStatus_Exception(status)) {
            throw_runtime_exception(env, status.err_msg != NULL ? status.err_msg : "CPython initialization failed");
            return NULL;
        }

        if (run_python_smoke(env) != 0) {
            PyEval_SaveThread();
            return NULL;
        }
        PyEval_SaveThread();
    } else {
        (*env)->ReleaseStringUTFChars(env, home, home_utf8);
        PyGILState_STATE gil = PyGILState_Ensure();
        int result = run_python_smoke(env);
        PyGILState_Release(gil);
        if (result != 0) {
            return NULL;
        }
    }

    return (*env)->NewStringUTF(env, Py_GetVersion());
}
