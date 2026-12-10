#include <Python.h>

#include <limits.h>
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
 * All paths and arguments used by this launcher are ASCII Android paths or
 * ASCII protocol options, so convert them explicitly and use the wide APIs.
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
    wide[length] = L'\\0';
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

int main(int argc, char **argv) {
    fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:main-entered argc=%d\\n", argc);
    fflush(stderr);
    if (argc < 4 || strcmp(argv[1], "--python-home") != 0) {
        fprintf(stderr, "usage: %s --python-home DIR PYTHON_ARGS...\\n", argv[0]);
        return 2;
    }

    const char *home = argv[2];
    const int python_argc = argc - 2;
    wchar_t **python_argv = PyMem_RawCalloc((size_t)python_argc, sizeof(wchar_t *));
    if (python_argv == NULL) {
        fprintf(stderr, "could not allocate CPython argv\\n");
        return 2;
    }
    python_argv[0] = ascii_to_wide("apotheosis-python");
    if (python_argv[0] == NULL) {
        fprintf(stderr, "could not convert CPython argv[0] to wide characters\\n");
        free_wide_argv(python_argv, python_argc);
        return 2;
    }
    for (int i = 3; i < argc; ++i) {
        python_argv[i - 2] = ascii_to_wide(argv[i]);
        if (python_argv[i - 2] == NULL) {
            fprintf(stderr, "could not convert CPython argv[%d] to wide characters\\n", i - 2);
            free_wide_argv(python_argv, python_argc);
            return 2;
        }
    }

    wchar_t *wide_home = ascii_to_wide(home);
    wchar_t *wide_executable = ascii_to_wide(argv[0]);
    if (wide_home == NULL || wide_executable == NULL) {
        fprintf(stderr, "CPython home or executable path is not valid ASCII\\n");
        PyMem_RawFree(wide_home);
        PyMem_RawFree(wide_executable);
        free_wide_argv(python_argv, python_argc);
        return 2;
    }

    PyConfig config;
    PyConfig_InitPythonConfig(&config);
    fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:config-created\\n");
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
        fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:wide-configured\\n");
        fflush(stderr);
        status = PyConfig_Read(&config);
    }
    if (!PyStatus_Exception(status)) {
        fprintf(stderr,
                "APOTHEOSIS_EXEC_CONFIG:parse_argv=%d argc=%zd run_command=%d run_module=%d run_filename=%d site_import=%d module_paths_set=%d\\n",
                config.parse_argv, config.argv.length,
                config.run_command != NULL, config.run_module != NULL,
                config.run_filename != NULL, config.site_import,
                config.module_search_paths_set);
        fflush(stderr);
        fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:config-read-complete\\n");
        fflush(stderr);
    }
    if (!PyStatus_Exception(status)) {
        /*
         * Setting module_search_paths_set disables CPython's automatic path
         * calculation. Supply the standard library, native extension modules,
         * and third-party site-packages explicitly, without locale conversion.
         */
        const char *suffixes[] = {
            "/lib/python3.14",
            "/lib/python3.14/lib-dynload",
            "/site-packages"
        };
        for (size_t i = 0; i < sizeof(suffixes) / sizeof(suffixes[0]); ++i) {
            const size_t home_len = strlen(home);
            const size_t suffix_len = strlen(suffixes[i]);
            if (home_len > SIZE_MAX - suffix_len - 1) {
                status = PyStatus_NoMemory();
                break;
            }
            char *path = PyMem_RawMalloc(home_len + suffix_len + 1);
            if (path == NULL) {
                status = PyStatus_NoMemory();
                break;
            }
            memcpy(path, home, home_len);
            memcpy(path + home_len, suffixes[i], suffix_len + 1);
            wchar_t *wide_path = ascii_to_wide(path);
            PyMem_RawFree(path);
            if (wide_path == NULL) {
                status = PyStatus_Error("could not convert CPython module search path");
                break;
            }
            status = PyWideStringList_Append(&config.module_search_paths, wide_path);
            PyMem_RawFree(wide_path);
            if (PyStatus_Exception(status)) {
                break;
            }
        }
        if (!PyStatus_Exception(status)) {
            config.module_search_paths_set = 1;
            fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:module-paths-configured\\n");
            fflush(stderr);
        }
    }

    if (!PyStatus_Exception(status)) {
        fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:initialize-start\\n");
        fflush(stderr);
        status = Py_InitializeFromConfig(&config);
        fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:initialize-returned exception=%d exit=%d func=%s error=%s\\n",
                PyStatus_Exception(status) ? 1 : 0,
                PyStatus_IsExit(status) ? status.exitcode : -1,
                status.func != NULL ? status.func : "(none)",
                status.err_msg != NULL ? status.err_msg : "(none)");
        fflush(stderr);
    } else {
        fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:pre-initialize-config-failed func=%s error=%s\\n",
                status.func != NULL ? status.func : "(none)",
                status.err_msg != NULL ? status.err_msg : "(none)");
        fflush(stderr);
    }

    if (PyStatus_Exception(status)) {
        fprintf(stderr, "CPython initialization failed: %s\\n",
                status.err_msg != NULL ? status.err_msg : "unknown error");
        fflush(stderr);
        PyConfig_Clear(&config);
        return PyStatus_IsExit(status) ? status.exitcode : 1;
    }
    fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:initialize-complete\\n");
    fflush(stderr);
    PyConfig_Clear(&config);

    fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:runmain-start\\n");
    fflush(stderr);
    const int run_main_status = Py_RunMain();
    fprintf(stderr, "APOTHEOSIS_EXEC_STAGE:runmain-returned exit=%d\\n", run_main_status);
    fflush(stderr);
    return run_main_status;
}
