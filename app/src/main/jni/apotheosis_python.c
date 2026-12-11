#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>
#include <unistd.h>

#define TAG "ApotheosisPython"

typedef void (*PySetProgramNameFn)(const wchar_t *);
typedef void (*PySetPythonHomeFn)(const wchar_t *);
typedef void (*PyInitializeExFn)(int);
typedef int (*PyRunSimpleStringFlagsFn)(const char *, void *);

static void throw_runtime(JNIEnv *env, const char *message) {
    jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (cls != NULL) (*env)->ThrowNew(env, cls, message);
}

static const char *get_utf(JNIEnv *env, jstring value) {
    return value == NULL ? NULL : (*env)->GetStringUTFChars(env, value, NULL);
}

/* Android app-private paths are ASCII. Avoid locale-dependent mbstowcs here. */
static int ascii_to_wide(const char *source, wchar_t *target, size_t capacity) {
    size_t i = 0;
    if (source == NULL || target == NULL || capacity == 0) return -1;
    while (source[i] != '\0') {
        unsigned char c = (unsigned char) source[i];
        if (c >= 0x80 || i + 1 >= capacity) return -1;
        target[i] = (wchar_t) c;
        ++i;
    }
    target[i] = L'\0';
    return 0;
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

    jsize count = (*env)->GetArrayLength(env, arguments);
    if (count < 3) {
        throw_runtime(env, "Apotheosis agent arguments are incomplete");
        return 126;
    }
    jstring job_item = (jstring) (*env)->GetObjectArrayElement(env, arguments, 2);
    const char *job_path = get_utf(env, job_item);
    if (job_path == NULL) {
        throw_runtime(env, "Apotheosis job path is missing");
        return 126;
    }

    char site_packages[PATH_MAX];
    char library_dir[PATH_MAX];
    char linker_paths[PATH_MAX * 2];
    char bootstrap_log[PATH_MAX];
    wchar_t wide_home[PATH_MAX];
    wchar_t wide_program[64];
    int site_len = snprintf(site_packages, sizeof(site_packages),
                            "%s/lib/python3.14/site-packages", home);
    int lib_len = snprintf(library_dir, sizeof(library_dir), "%s/lib", home);
    int log_len = snprintf(bootstrap_log, sizeof(bootstrap_log), "%s.bootstrap.log", job_path);
    if (site_len < 0 || site_len >= (int) sizeof(site_packages) ||
        lib_len < 0 || lib_len >= (int) sizeof(library_dir) ||
        log_len < 0 || log_len >= (int) sizeof(bootstrap_log) ||
        ascii_to_wide(home, wide_home, PATH_MAX) != 0 ||
        ascii_to_wide("apotheosis-python", wide_program, 64) != 0) {
        throw_runtime(env, "Apotheosis Python paths are invalid or exceed supported length");
        return 126;
    }

    const char *old_linker_path = getenv("LD_LIBRARY_PATH");
    int linker_len = snprintf(linker_paths, sizeof(linker_paths), "%s:%s/python3.14/lib-dynload%s%s",
                              library_dir, library_dir,
                              old_linker_path && old_linker_path[0] ? ":" : "",
                              old_linker_path && old_linker_path[0] ? old_linker_path : "");
    if (linker_len < 0 || linker_len >= (int) sizeof(linker_paths)) {
        throw_runtime(env, "Apotheosis linker search path is too long");
        return 126;
    }

    if (setenv("PYTHONHOME", home, 1) != 0 ||
        setenv("PYTHONPATH", site_packages, 1) != 0 ||
        setenv("LD_LIBRARY_PATH", linker_paths, 1) != 0 ||
        setenv("APOTHEOSIS_BOOTSTRAP_LOG", bootstrap_log, 1) != 0 ||
        setenv("PYTHONUTF8", "1", 1) != 0 ||
        setenv("PYTHONNOUSERSITE", "1", 1) != 0 ||
        setenv("PYTHONDONTWRITEBYTECODE", "1", 1) != 0 ||
        setenv("TMPDIR", tmp, 1) != 0 ||
        setenv("APOTHEOSIS_JOB_FILE", job_path, 1) != 0 ||
        chdir(cwd) != 0) {
        char message[512];
        snprintf(message, sizeof(message), "Cannot prepare CPython environment: %s", strerror(errno));
        throw_runtime(env, message);
        return 126;
    }

    __android_log_print(ANDROID_LOG_INFO, TAG,
                        "Preparing CPython home=%s site=%s lib=%s linker=%s cwd=%s job=%s log=%s",
                        home, site_packages, library_dir, linker_paths, cwd, job_path, bootstrap_log);

    void *python = dlopen(lib_path, RTLD_NOW | RTLD_GLOBAL);
    if (!python) {
        const char *error = dlerror();
        __android_log_print(ANDROID_LOG_ERROR, TAG, "dlopen(%s) failed: %s", lib_path,
                            error ? error : "unknown linker error");
        throw_runtime(env, error ? error : "Cannot load libpython3.14.so");
        return 126;
    }

    dlerror();
    PySetProgramNameFn set_program_name =
            (PySetProgramNameFn) dlsym(python, "Py_SetProgramName");
    PySetPythonHomeFn set_python_home =
            (PySetPythonHomeFn) dlsym(python, "Py_SetPythonHome");
    PyInitializeExFn initialize =
            (PyInitializeExFn) dlsym(python, "Py_InitializeEx");
    PyRunSimpleStringFlagsFn run_string =
            (PyRunSimpleStringFlagsFn) dlsym(python, "PyRun_SimpleStringFlags");

    if (!set_program_name || !set_python_home || !initialize || !run_string) {
        __android_log_print(ANDROID_LOG_ERROR, TAG,
                            "Missing CPython embedding API: program=%p home=%p init=%p run=%p",
                            set_program_name, set_python_home, initialize, run_string);
        throw_runtime(env, "CPython embedding API symbols are missing");
        return 126;
    }

    /*
     * Do not call Py_BytesMain: its argv/locale conversion path crashed on
     * affected Android builds in Py_EncodeLocale. Initialize CPython through
     * the embedding API and execute the agent with a Unicode-safe bootstrap.
     */
    set_program_name(wide_program);
    set_python_home(wide_home);
    __android_log_print(ANDROID_LOG_INFO, TAG, "CPython embedding API resolved; initializing");
    initialize(0);
    __android_log_print(ANDROID_LOG_INFO, TAG, "CPython initialized; importing agent");

    static const char bootstrap[] =
            "import io, os, runpy, stat, sys, traceback, faulthandler\n"
            "_log = open(os.environ['APOTHEOSIS_BOOTSTRAP_LOG'], 'a', buffering=1)\n"
            "def _stage(message):\n"
            "    print('APOTHEOSIS_PY_STAGE:' + message, file=_log, flush=True)\n"
            "_stage('bootstrap-entered')\n"
            "try:\n"
            "    _fd1 = os.fstat(1)\n"
            "    _stage('stdout-fd1=' + ('fifo' if stat.S_ISFIFO(_fd1.st_mode) else 'mode:' + oct(_fd1.st_mode)))\n"
            "except BaseException as _fd_error:\n"
            "    _stage('stdout-fd1-error=' + repr(_fd_error))\n"
            "try:\n"
            "    _stage('pre-redirect-sys.stdout=' + repr(sys.stdout) + ' fileno=' + str(sys.stdout.fileno()))\n"
            "except BaseException as _stdout_error:\n"
            "    _stage('pre-redirect-sys.stdout-error=' + repr(_stdout_error))\n"
            "def _fd_stream(fd, mode):\n"
            "    return io.TextIOWrapper(io.FileIO(fd, mode, closefd=False), encoding='utf-8', line_buffering=True, write_through=True)\n"
            "_pipe_stdout = _fd_stream(1, 'w')\n"
            "class _TeeStdout:\n"
            "    def __init__(self, stream): self.stream = stream\n"
            "    def write(self, value):\n"
            "        written = self.stream.write(value)\n"
            "        try:\n"
            "            preview = value if len(value) <= 4096 else value[:4096] + '...[write truncated]'\n"
            "            _stage('agent-stdout-write:' + repr(preview))\n"
            "        except BaseException:\n"
            "            pass\n"
            "        return written\n"
            "    def flush(self): return self.stream.flush()\n"
            "    def fileno(self): return self.stream.fileno()\n"
            "    def isatty(self): return False\n"
            "    @property\n"
            "    def encoding(self): return self.stream.encoding\n"
            "sys.stdout = sys.__stdout__ = _TeeStdout(_pipe_stdout)\n"
            "sys.stderr = sys.__stderr__ = _fd_stream(2, 'w')\n"
            "_stage('stdio-restored-to-fds:stdout=1,stderr=2;stdout-tee=bootstrap-log')\n"
            "faulthandler.enable(file=_log, all_threads=True)\n"
            "faulthandler.dump_traceback_later(100, repeat=False, file=_log, exit=False)\n"
            "_stage('faulthandler-armed:100s')\n"
            "sys.argv = ['sts_bridge.agent', os.environ['APOTHEOSIS_JOB_FILE']]\n"
            "try:\n"
            "    _stage('importing-numpy')\n"
            "    import numpy\n"
            "    _stage('numpy-ok:' + numpy.__version__)\n"
            "    _stage('importing-sts-env-native')\n"
            "    import sts_env._native\n"
            "    _stage('sts-env-native-ok')\n"
            "    _stage('running-sts-bridge-agent')\n"
            "    runpy.run_module('sts_bridge.agent', run_name='__main__', alter_sys=True)\n"
            "except SystemExit as _agent_exit:\n"
            "    _agent_code = _agent_exit.code\n"
            "    _stage('agent-system-exit:' + repr(_agent_code))\n"
            "    _stage('agent-system-exit-traceback-begin')\n"
            "    _log.write(traceback.format_exc())\n"
            "    _log.flush()\n"
            "    _stage('agent-system-exit-traceback-end')\n"
            "    if _agent_code not in (None, 0):\n"
            "        raise\n"
            "except BaseException:\n"
            "    _stage('python-bootstrap-exception')\n"
            "    traceback.print_exc(file=_log)\n"
            "    raise\n"
            "finally:\n"
            "    faulthandler.cancel_dump_traceback_later()\n"
            "    _log.flush()\n"
            "    _log.close()\n";

    int result = run_string(bootstrap, NULL);
    __android_log_print(ANDROID_LOG_INFO, TAG,
                        "Apotheosis Python bootstrap finished with status %d", result);

    (*env)->ReleaseStringUTFChars(env, job_item, job_path);
    (*env)->DeleteLocalRef(env, job_item);
    (*env)->ReleaseStringUTFChars(env, pythonLib, lib_path);
    (*env)->ReleaseStringUTFChars(env, pythonHome, home);
    (*env)->ReleaseStringUTFChars(env, workingDirectory, cwd);
    (*env)->ReleaseStringUTFChars(env, tempDirectory, tmp);
    return result == 0 ? 0 : 1;
}
