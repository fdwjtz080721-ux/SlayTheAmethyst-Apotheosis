#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

typedef int (*PyBytesMainFn)(int, char **);
#define TAG "ApotheosisPython"

static void throw_runtime(JNIEnv *env, const char *message) {
    jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (cls != NULL) (*env)->ThrowNew(env, cls, message);
}

static const char *get_utf(JNIEnv *env, jstring value) {
    return value == NULL ? NULL : (*env)->GetStringUTFChars(env, value, NULL);
}

JNIEXPORT jint JNICALL
Java_io_stamethyst_backend_apotheosis_ApotheosisAgentMain_runPython(
        JNIEnv *env, jclass clazz, jstring pythonLib, jstring pythonHome,
        jstring workingDirectory, jstring tempDirectory, jobjectArray arguments) {
    (void) clazz;
    const char *lib_path = get_utf(env, pythonLib);
    const char *home = get_utf(env, pythonHome);
    const char *cwd = get_utf(env, workingDirectory);
    const char *tmp = get_utf(env, tempDirectory);
    if (!lib_path || !home || !cwd || !tmp) {
        throw_runtime(env, "Apotheosis CPython paths are missing");
        return 126;
    }

    char site_packages[PATH_MAX];
    char library_dir[PATH_MAX];
    int site_len = snprintf(site_packages, sizeof(site_packages),
                            "%s/lib/python3.14/site-packages", home);
    int lib_len = snprintf(library_dir, sizeof(library_dir), "%s/lib", home);
    if (site_len < 0 || site_len >= (int) sizeof(site_packages) ||
        lib_len < 0 || lib_len >= (int) sizeof(library_dir)) {
        throw_runtime(env, "Apotheosis Python paths exceed the supported length");
        return 126;
    }

    /*
     * CPython's Android distribution is a relocatable prefix. Set site-packages
     * explicitly: unlike a desktop venv, an embedded app_process invocation
     * must not rely on the caller's PYTHONPATH or working directory.
     */
    if (setenv("PYTHONHOME", home, 1) != 0 ||
        setenv("PYTHONPATH", site_packages, 1) != 0 ||
        setenv("PYTHONUTF8", "1", 1) != 0 ||
        setenv("PYTHONNOUSERSITE", "1", 1) != 0 ||
        setenv("PYTHONDONTWRITEBYTECODE", "1", 1) != 0 ||
        setenv("TMPDIR", tmp, 1) != 0 || chdir(cwd) != 0) {
        char message[512];
        snprintf(message, sizeof(message), "Cannot prepare CPython environment: %s", strerror(errno));
        throw_runtime(env, message);
        return 126;
    }

    __android_log_print(ANDROID_LOG_INFO, TAG,
                        "CPython paths: home=%s site=%s cwd=%s tmp=%s",
                        home, site_packages, cwd, tmp);

    void *python = dlopen(lib_path, RTLD_NOW | RTLD_GLOBAL);
    if (!python) {
        const char *error = dlerror();
        __android_log_print(ANDROID_LOG_ERROR, TAG, "dlopen(%s) failed: %s", lib_path,
                            error ? error : "unknown linker error");
        throw_runtime(env, error ? error : "Cannot load libpython3.14.so");
        return 126;
    }
    dlerror();
    PyBytesMainFn run_main = (PyBytesMainFn) dlsym(python, "Py_BytesMain");
    const char *symbol_error = dlerror();
    if (!run_main || symbol_error) {
        throw_runtime(env, symbol_error ? symbol_error : "Py_BytesMain is unavailable");
        return 126;
    }

    jsize count = (*env)->GetArrayLength(env, arguments);
    char **argv = calloc((size_t) count + 2, sizeof(char *));
    if (!argv) {
        throw_runtime(env, "Cannot allocate CPython arguments");
        return 126;
    }
    argv[0] = strdup("python");
    for (jsize i = 0; i < count; ++i) {
        jstring item = (jstring) (*env)->GetObjectArrayElement(env, arguments, i);
        const char *value = get_utf(env, item);
        if (!value) {
            throw_runtime(env, "Invalid CPython argument");
            for (jsize j = 0; j < i; ++j) free(argv[j + 1]);
            free(argv[0]); free(argv);
            return 126;
        }
        argv[i + 1] = strdup(value);
        (*env)->ReleaseStringUTFChars(env, item, value);
        (*env)->DeleteLocalRef(env, item);
    }
    argv[count + 1] = NULL;

    __android_log_print(ANDROID_LOG_INFO, TAG, "Starting embedded CPython 3.14; cwd=%s", cwd);
    int result = run_main((int) count + 1, argv);
    __android_log_print(ANDROID_LOG_INFO, TAG, "CPython agent exited with status %d", result);
    for (jsize i = 0; i <= count; ++i) free(argv[i]);
    free(argv);

    (*env)->ReleaseStringUTFChars(env, pythonLib, lib_path);
    (*env)->ReleaseStringUTFChars(env, pythonHome, home);
    (*env)->ReleaseStringUTFChars(env, workingDirectory, cwd);
    (*env)->ReleaseStringUTFChars(env, tempDirectory, tmp);
    return result;
}
