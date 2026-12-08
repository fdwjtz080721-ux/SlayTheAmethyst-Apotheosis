#include <jni.h>
#include <Python.h>
#include <stdio.h>

static void throw_runtime_exception(JNIEnv *env, const char *message) {
    jclass exception_class = (*env)->FindClass(env, "java/lang/RuntimeException");
    if (exception_class != NULL) {
        (*env)->ThrowNew(env, exception_class, message);
    }
}

static int add_site_packages(JNIEnv *env, const char *home) {
    PyObject *path_list = PySys_GetObject("path"); /* borrowed */
    PyObject *site_path = PyUnicode_FromFormat("%s/site-packages", home);
    if (path_list == NULL || site_path == NULL) {
        Py_XDECREF(site_path);
        PyErr_Print();
        throw_runtime_exception(env, "Unable to construct embedded Python site-packages path");
        return -1;
    }

    int contains = PySequence_Contains(path_list, site_path);
    if (contains < 0 || (contains == 0 && PyList_Insert(path_list, 0, site_path) != 0)) {
        Py_DECREF(site_path);
        PyErr_Print();
        throw_runtime_exception(env, "Unable to add embedded Python site-packages path");
        return -1;
    }
    Py_DECREF(site_path);
    return 0;
}

static int run_python_smoke(JNIEnv *env) {
    static const char *smoke_code =
        "import encodings, json, os, socket, ssl, sys, threading, time\n"
        "assert sys.version_info[:2] == (3, 14), sys.version\n"
        "assert os.path.isfile(os.path.join(sys.prefix, 'lib', 'python3.14', 'os.py'))\n"
        "assert socket.socket is not None and ssl.OPENSSL_VERSION\n"
        "import numpy as np\n"
        "assert np.asarray([1, 2, 3], dtype=np.int64).sum() == 6\n"
        "import sts_env\n"
        "assert sts_env.vocab_names(), 'sts_env native vocabularies are empty'\n"
        "import sts_bridge.agent\n"
        "assert os.path.isfile(os.path.join(sys.prefix, 'models', 'pi3c10', 'agent.npz'))\n"
        "assert os.path.isfile(os.path.join(sys.prefix, 'models', 'v_c10', 'agent.npz'))\n"
        "assert os.path.isfile(os.path.join(sys.prefix, 'models', 'w_p3c10', 'agent.npz'))\n";

    if (!Py_IsInitialized()) {
        throw_runtime_exception(env, "CPython was not initialized");
        return -1;
    }

    if (PyRun_SimpleString(smoke_code) != 0) {
        PyErr_Print();
        throw_runtime_exception(env, "Apotheosis Python dependency smoke test failed; inspect Python stderr in logcat");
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
        char status_message[1024] = "CPython initialization failed";
        if (PyStatus_Exception(status) && status.err_msg != NULL) {
            snprintf(status_message, sizeof(status_message), "%s", status.err_msg);
        }
        PyConfig_Clear(&config);

        if (PyStatus_Exception(status)) {
            throw_runtime_exception(env, status_message);
            (*env)->ReleaseStringUTFChars(env, home, home_utf8);
            return NULL;
        }

        int path_result = add_site_packages(env, home_utf8);
        (*env)->ReleaseStringUTFChars(env, home, home_utf8);
        if (path_result != 0 || run_python_smoke(env) != 0) {
            PyEval_SaveThread();
            return NULL;
        }
        PyEval_SaveThread();
    } else {
        PyGILState_STATE gil = PyGILState_Ensure();
        int path_result = add_site_packages(env, home_utf8);
        (*env)->ReleaseStringUTFChars(env, home, home_utf8);
        int result = path_result == 0 ? run_python_smoke(env) : -1;
        PyGILState_Release(gil);
        if (result != 0) {
            return NULL;
        }
    }

    return (*env)->NewStringUTF(env, Py_GetVersion());
}
