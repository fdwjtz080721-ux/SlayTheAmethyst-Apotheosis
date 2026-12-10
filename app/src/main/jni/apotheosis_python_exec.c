/* Keep the embedded CPython runtime process-owned; avoid locale teardown on Android. */
#include <Python.h>

#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>

/*
 * CommunicationMod expects a child process with stdin/stdout pipes. Android
 * only permits execve() of code shipped in the APK's nativeLibraryDir, so
 * this small PIE executable starts the packaged shared CPython runtime.
 *
 * Android's Bionic locale implementation is not a safe input to CPython's
 * byte<->wide argv helpers on every device. In particular, PyConfig_SetBytesArgv
 * and PyConfig_SetBytesString can reach Py_EncodeLocale before the interpreter
 * is initialized (observed as a SIGSEGV in libpython3.14.so on Android 16).
 * Use explicit wide strings, UTF-8 mode, and an explicit module path before
 * PyConfig_Read so CPython never needs locale-based path discovery.
 */

static wchar_t *ascii_to_wide(const char *value) {
    if (value == NULL) {
        return NULL;
    }
    const size_t length = strlen(value);
    if (length > (SIZE_MAX / sizeof(wchar_t)) - 1) {
        return NULL;
    }
    wchar_t *wide = PyMem_RawMalloc((length + 1) * sizeof(wchar_t));
    if (wide == NULL) {
        return NULL;
    }
    for (size_t i = 0; i < length; ++i) {
        const unsigned char ch = (unsigned char)value[i];
        if (ch > 0x7f) {
            PyMem_RawFree(wide);
            return NULL;
        }
        wide[i] = (wchar_t)ch;
    }
    wide[length] = L'\0';
    return wide;
}

static void free_wide_argv(wchar_t **argv, int argc) {
    if (argv == NULL) {
        return;
    }
    for (int i = 0; i < argc; ++i) {
        PyMem_RawFree(argv[i]);
    }
    PyMem_RawFree(argv);
}

static PyStatus append_module_paths(PyConfig *config, const char *home) {
    const char *suffixes[] = {
        "/lib/python3.14",
        "/lib/python3.14/lib-dynload",
        "/site-packages"
    };
    const size_t home_len = strlen(home);
    for (size_t i = 0; i < sizeof(suffixes) / sizeof(suffixes[0]); ++i) {
        const size_t suffix_len = strlen(suffixes[i]);
        if (home_len > SIZE_MAX - suffix_len - 1) {
            return PyStatus_NoMemory();
        }
        char *path = PyMem_RawMalloc(home_len + suffix_len + 1);
        if (path == NULL) {
            return PyStatus_NoMemory();
        }
        memcpy(path, home, home_len);
        memcpy(path + home_len, suffixes[i], suffix_len + 1);
        wchar_t *wide_path = ascii_to_wide(path);
        PyMem_RawFree(path);
        if (wide_path == NULL) {
            return PyStatus_Error("could not convert CPython module search path");
        }
        PyStatus status = PyWideStringList_Append(&config->module_search_paths, wide_path);
        PyMem_RawFree(wide_path);
        if (PyStatus_Exception(status)) {
            return status;
        }
    }
    config->module_search_paths_set = 1;
    return PyStatus_Ok();
}

int main(int argc, char **argv) {
    fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:main-entered argc=%d\n", argc);
    fflush(stderr);
    if (argc < 4 || strcmp(argv[1], "--python-home") != 0) {
        fprintf(stderr, "usage: %s --python-home DIR PYTHON_ARGS...\n", argv[0]);
        return 2;
    }

    const char *home = argv[2];
    const int python_argc = argc - 2;
    wchar_t **python_argv = PyMem_RawCalloc((size_t)python_argc + 1, sizeof(wchar_t *));
    if (python_argv == NULL) {
        fprintf(stderr, "could not allocate CPython argv\n");
        return 2;
    }
    python_argv[0] = ascii_to_wide("apotheosis-python");
    if (python_argv[0] == NULL) {
        fprintf(stderr, "could not convert CPython argv[0] to wide characters\n");
        free_wide_argv(python_argv, python_argc);
        return 2;
    }
    for (int i = 3; i < argc; ++i) {
        python_argv[i - 2] = ascii_to_wide(argv[i]);
        if (python_argv[i - 2] == NULL) {
            fprintf(stderr, "could not convert CPython argv[%d] to wide characters\n", i - 2);
            free_wide_argv(python_argv, python_argc);
            return 2;
        }
    }

    wchar_t *wide_home = ascii_to_wide(home);
    wchar_t *wide_executable = ascii_to_wide(argv[0]);
    if (wide_home == NULL || wide_executable == NULL) {
        fprintf(stderr, "CPython home or executable path is not valid ASCII\n");
        PyMem_RawFree(wide_home);
        PyMem_RawFree(wide_executable);
        free_wide_argv(python_argv, python_argc);
        return 2;
    }

    PyConfig config;
    PyConfig_InitPythonConfig(&config);
    fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:config-created\n");
    fflush(stderr);
    config.use_environment = 0;
    config.user_site_directory = 0;
    config.install_signal_handlers = 0;
    config.write_bytecode = 0;

    PyStatus status = PyConfig_SetString(&config, &config.program_name, L"apotheosis-python");
    if (!PyStatus_Exception(status)) {
        status = PyConfig_SetString(&config, &config.executable, wide_executable);
    }
    if (!PyStatus_Exception(status)) {
        status = PyConfig_SetString(&config, &config.home, wide_home);
    }
    if (!PyStatus_Exception(status)) {
        status = PyConfig_SetArgv(&config, python_argc, python_argv);
    }
    PyMem_RawFree(wide_home);
    PyMem_RawFree(wide_executable);
    free_wide_argv(python_argv, python_argc);

    if (!PyStatus_Exception(status)) {
        fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:wide-configured\n");
        fflush(stderr);
        status = append_module_paths(&config, home);
    }
    if (!PyStatus_Exception(status)) {
        fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:module-paths-configured\n");
        fflush(stderr);
        fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:config-read-start\n");
        fflush(stderr);
        status = PyConfig_Read(&config);
    }
    if (!PyStatus_Exception(status)) {
        fprintf(stderr,
                "APOTHEOSIS_EXEC_CONFIG:parse_argv=%d argc=%zd run_command=%d run_module=%d run_filename=%d site_import=%d module_paths_set=%d\n",
                config.parse_argv, config.argv.length,
                config.run_command != NULL, config.run_module != NULL,
                config.run_filename != NULL, config.site_import,
                config.module_search_paths_set);
        fflush(stderr);
        fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:config-read-complete\n");
        fflush(stderr);
    } else {
        fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:pre-initialize-config-failed func=%s error=%s\n",
                status.func != NULL ? status.func : "(none)",
                status.err_msg != NULL ? status.err_msg : "(none)");
        fflush(stderr);
    }

    if (!PyStatus_Exception(status)) {
        fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:initialize-start\n");
        fflush(stderr);
        status = Py_InitializeFromConfig(&config);
        fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:initialize-returned exception=%d exit=%d func=%s error=%s\n",
                PyStatus_Exception(status) ? 1 : 0,
                PyStatus_IsExit(status) ? status.exitcode : -1,
                status.func != NULL ? status.func : "(none)",
                status.err_msg != NULL ? status.err_msg : "(none)");
        fflush(stderr);
    }

    if (PyStatus_Exception(status)) {
        fprintf(stderr, "CPython initialization failed: %s\n",
                status.err_msg != NULL ? status.err_msg : "unknown error");
        fflush(stderr);
        PyConfig_Clear(&config);
        return PyStatus_IsExit(status) ? status.exitcode : 1;
    }
    fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:initialize-complete\n");
    fflush(stderr);

    /*
     * Do not call Py_RunMain(): it finalizes CPython on return. On Android 16
     * the finalization path reaches Py_EncodeLocale and can SIGSEGV after the
     * Greedy smoke task has already completed. This executable is a short-lived
     * child process, so leave interpreter finalization to process teardown.
     */
    int run_status = 0;
    if (config.run_command != NULL) {
        PyObject *command = PyUnicode_FromWideChar(config.run_command, -1);
        const char *command_utf8 = command != NULL ? PyUnicode_AsUTF8(command) : NULL;
        if (command_utf8 == NULL || PyRun_SimpleString(command_utf8) != 0) {
            if (PyErr_Occurred()) PyErr_Print();
            run_status = 1;
        }
        Py_XDECREF(command);
    } else if (config.run_module != NULL) {
        PyObject *module_name = PyUnicode_FromWideChar(config.run_module, -1);
        PyObject *runpy = PyImport_ImportModule("runpy");
        PyObject *result = NULL;
        if (module_name != NULL && runpy != NULL) {
            result = PyObject_CallMethod(runpy, "_run_module_as_main", "OO", module_name, Py_True);
        }
        if (result == NULL) {
            if (PyErr_Occurred()) PyErr_Print();
            run_status = 1;
        }
        Py_XDECREF(result);
        Py_XDECREF(runpy);
        Py_XDECREF(module_name);
    } else if (config.run_filename != NULL) {
        PyObject *filename = PyUnicode_FromWideChar(config.run_filename, -1);
        const char *filename_utf8 = filename != NULL ? PyUnicode_AsUTF8(filename) : NULL;
        FILE *script = filename_utf8 != NULL ? fopen(filename_utf8, "rb") : NULL;
        if (script == NULL) {
            if (PyErr_Occurred()) PyErr_Print();
            fprintf(stderr, "could not open Python script file\n");
            run_status = 2;
        } else if (PyRun_SimpleFileExFlags(script, filename_utf8, 1, NULL) != 0) {
            if (PyErr_Occurred()) PyErr_Print();
            run_status = 1;
        }
        Py_XDECREF(filename);
    } else {
        run_status = PyRun_InteractiveLoop(stdin, "<stdin>");
    }

    fflush(stdout);
    fflush(stderr);
    fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:task-complete exit=%d finalization=skipped\n", run_status);
    fflush(stderr);
    PyConfig_Clear(&config);
    return run_status;
}
